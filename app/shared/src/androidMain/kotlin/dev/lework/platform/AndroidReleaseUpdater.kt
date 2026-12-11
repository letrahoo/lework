package dev.lework.platform

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import dev.lework.store.TransferRateEstimator
import dev.lework.store.formatDownloadProgressLabel
import dev.lework.store.formatTransferMegabytesValue
import dev.lework.store.isTrustedGitHubReleaseUrl
import dev.lework.store.normalizeSha256Digest
import dev.lework.store.parseContentRangeBounds
import dev.lework.store.resolveApkCandidateFromSha256Sums
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

internal sealed interface ApkCompatibilityResult {
    data object Compatible : ApkCompatibilityResult
    data class Incompatible(val reason: String) : ApkCompatibilityResult
}

internal fun sanitizeApkFileName(raw: String): String {
    val base = raw.trim().substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
        .trimStart('.')
        .ifEmpty { "lework-update.apk" }
    return if (base.lowercase().endsWith(".apk")) base else "$base.apk"
}

internal fun rewriteReleaseAssetDownloadUrl(
    originalUrl: String,
    resolvedFileName: String,
): String? {
    val cleanFile = sanitizeApkFileName(resolvedFileName)
    val base = originalUrl.trim().substringBefore('?').substringBefore('#')
    val slashIdx = base.lastIndexOf('/')
    if (slashIdx <= "https://".length) return null
    val candidate = "${base.substring(0, slashIdx + 1)}$cleanFile"
    return candidate.takeIf { isTrustedGitHubReleaseUrl(it) }
}

internal fun formatTransferMegabytes(bytes: Long): String = formatTransferMegabytesValue(bytes)

internal fun sha256HexOfBytes(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { byte ->
        val v = byte.toInt() and 0xff
        val hi = "0123456789abcdef"[v ushr 4]
        val lo = "0123456789abcdef"[v and 0x0f]
        "$hi$lo"
    }
}

internal fun sha256HexOfFile(
    file: File,
    checkCancelled: () -> Unit = {},
): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(32 * 1024)
    FileInputStream(file).use { input ->
        while (true) {
            checkCancelled()
            val read = input.read(buf)
            if (read <= 0) break
            digest.update(buf, 0, read)
        }
    }
    return digest.digest().joinToString("") { byte ->
        val v = byte.toInt() and 0xff
        val hi = "0123456789abcdef"[v ushr 4]
        val lo = "0123456789abcdef"[v and 0x0f]
        "$hi$lo"
    }
}

internal fun evaluateApkCompatibility(
    expectedPackageName: String,
    currentVersionCode: Long,
    installedSignerCerts: Set<String>,
    archivePackageName: String?,
    archiveVersionCode: Long,
    archiveSignerCerts: Set<String>,
): ApkCompatibilityResult {
    val pkg = archivePackageName?.trim().orEmpty()
    if (pkg.isEmpty()) {
        return ApkCompatibilityResult.Incompatible("安装包解析失败，文件可能已损坏，请重试下载")
    }
    if (pkg != expectedPackageName) {
        return ApkCompatibilityResult.Incompatible("安装包应用标识不匹配（$pkg），已终止安装")
    }
    if (currentVersionCode > 0L && archiveVersionCode > 0L && archiveVersionCode < currentVersionCode) {
        return ApkCompatibilityResult.Incompatible(
            "安装包版本号（$archiveVersionCode）低于当前已安装版本（$currentVersionCode），无法覆盖安装",
        )
    }
    if (installedSignerCerts.isNotEmpty() &&
        archiveSignerCerts.isNotEmpty() &&
        installedSignerCerts.intersect(archiveSignerCerts).isEmpty()
    ) {
        return ApkCompatibilityResult.Incompatible(
            "新版本签名证书与当前安装版本不一致，无法直接覆盖更新。请点击「GitHub 发布页」下载并在卸载旧版后安装（首次切换到统一正式签名后即可无缝自更新）。",
        )
    }
    return ApkCompatibilityResult.Compatible
}

/**
 * Fetches GitHub Releases over Android's system TLS/proxy stack and provides SHA-256 & APK
 * archive verified one-click in-app self-update with unknown-sources permission handoff.
 */
object AndroidReleaseUpdater {
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 35_000
    private const val MAX_REDIRECTS = 6
    private const val MAX_DOWNLOAD_RETRIES = 5
    private const val RETRY_BASE_DELAY_MS = 600L
    private const val PROGRESS_EMIT_INTERVAL_MS = 200L
    private const val MAX_APK_BYTES = 256L * 1024L * 1024L
    private const val STREAM_BUFFER_BYTES = 64 * 1024
    private const val UPDATES_CACHE_SUBDIR = "app_updates"
    private const val PREF_PENDING_APK_NAME = "pending_update_apk_name"
    private const val PREF_PENDING_APK_TS = "pending_update_apk_ts"
    private const val PENDING_INSTALL_TTL_MS = 10L * 60L * 1000L

    private fun userAgent(): String = "Lework-Android/${appVersionLabel()}"

    internal fun updatesDir(context: Context): File =
        File(context.cacheDir, UPDATES_CACHE_SUBDIR).apply { mkdirs() }

    internal fun canInstallAndroidApk(): Boolean = AndroidPlatformRuntime.appContext != null

    fun recordPendingInstall(context: Context, apkFile: File) {
        val safeName = sanitizeApkFileName(apkFile.name)
        context.applicationContext
            .getSharedPreferences("lework_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_PENDING_APK_NAME, safeName)
            .putLong(PREF_PENDING_APK_TS, System.currentTimeMillis())
            .apply()
    }

    fun clearPendingInstall(context: Context) {
        context.applicationContext
            .getSharedPreferences("lework_prefs", Context.MODE_PRIVATE)
            .edit()
            .remove(PREF_PENDING_APK_NAME)
            .remove(PREF_PENDING_APK_TS)
            .apply()
    }

    /**
     * Called from MainActivity.onResume() to resume installing a verified APK if Android 11+
     * restarted the app process immediately after the user enabled "Allow from this source".
     */
    fun consumeResumablePendingApk(context: Context): File? {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences("lework_prefs", Context.MODE_PRIVATE)
        val pendingName = prefs.getString(PREF_PENDING_APK_NAME, null)?.trim().orEmpty()
        val recordedAt = prefs.getLong(PREF_PENDING_APK_TS, 0L)
        if (pendingName.isEmpty()) return null
        clearPendingInstall(appCtx)

        val ageMs = System.currentTimeMillis() - recordedAt
        if (ageMs < 0L || ageMs > PENDING_INSTALL_TTL_MS) return null

        val canInstall = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            appCtx.packageManager.canRequestPackageInstalls()
        if (!canInstall) return null

        val candidate = File(updatesDir(appCtx), sanitizeApkFileName(pendingName))
        if (!candidate.isFile || candidate.length() <= 0L) return null

        val installedInfo = getInstalledPackageInfoCompat(appCtx.packageManager, appCtx.packageName)
        val currentVersionCode = packageVersionCode(installedInfo)
        val archiveInfo = readPackageArchiveInfo(appCtx.packageManager, candidate)
        val archiveVersionCode = packageVersionCode(archiveInfo)
        if (currentVersionCode > 0L && archiveVersionCode in 1L..currentVersionCode) {
            runCatching { candidate.delete() }
            return null
        }
        val compat = validateApkArchive(appCtx, candidate)
        if (compat is ApkCompatibilityResult.Incompatible) {
            runCatching { candidate.delete() }
            return null
        }
        logRuntimeEvent("UPDATE", "resuming pending apk install after permission restart file=${candidate.name}")
        return candidate
    }

    fun cleanupObsoleteApks(context: Context, keepFileName: String? = null) {
        val appCtx = context.applicationContext
        val dir = File(appCtx.cacheDir, UPDATES_CACHE_SUBDIR)
        if (!dir.isDirectory) return
        val prefs = appCtx.getSharedPreferences("lework_prefs", Context.MODE_PRIVATE)
        val pendingName = prefs.getString(PREF_PENDING_APK_NAME, null)?.trim()
        val pendingTs = prefs.getLong(PREF_PENDING_APK_TS, 0L)
        val pendingFresh = !pendingName.isNullOrEmpty() &&
            (System.currentTimeMillis() - pendingTs) in 0L..PENDING_INSTALL_TTL_MS
        val currentVersionCode = packageVersionCode(
            getInstalledPackageInfoCompat(appCtx.packageManager, appCtx.packageName),
        )
        val children = dir.listFiles().orEmpty()
        val keepPartName = keepFileName?.let { "$it.part" }
        for (file in children) {
            if (!file.isFile) continue
            val name = file.name
            if (keepFileName != null && (name == keepFileName || name == keepPartName)) continue
            if (pendingFresh && name == pendingName) {
                val archiveCode = packageVersionCode(readPackageArchiveInfo(appCtx.packageManager, file))
                if (archiveCode <= 0L || currentVersionCode <= 0L || archiveCode > currentVersionCode) {
                    continue
                }
            }
            if (name.endsWith(".part") || name.endsWith(".apk")) {
                runCatching { file.delete() }
            }
        }
    }

    internal suspend fun fetchLatestReleasePayload(
        apiUrl: String,
        fallbackWebUrl: String,
    ): Result<GitHubReleaseFetchPayload> = withContext(Dispatchers.IO) {
        try {
            if (!isTrustedGitHubReleaseUrl(apiUrl) || !isTrustedGitHubReleaseUrl(fallbackWebUrl)) {
                return@withContext Result.failure(IllegalArgumentException("更新源地址不受信任"))
            }
            val apiResult = runCatching { fetchTextHttps(apiUrl, accept = "application/vnd.github+json") }
            apiResult.getOrNull()?.let { resp ->
                if (resp.code in 200..299 && resp.body.isNotBlank()) {
                    return@withContext Result.success(GitHubReleaseFetchPayload(jsonBody = resp.body))
                }
            }

            val redirectUrl = resolveHttpsRedirectTarget(fallbackWebUrl)
            if (redirectUrl != null && isTrustedGitHubReleaseUrl(redirectUrl)) {
                return@withContext Result.success(GitHubReleaseFetchPayload(resolvedWebUrl = redirectUrl))
            }

            val err = apiResult.exceptionOrNull()
            Result.failure(err ?: IllegalStateException("无法获取最新 Release 信息，请检查网络连接"))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    internal suspend fun installApkUpdate(
        downloadUrl: String,
        expectedFileName: String,
        expectedSha256: String?,
        checksumsUrl: String?,
        onProgress: (fraction: Float?, statusText: String) -> Unit,
    ): Result<String> {
        val ctx = AndroidPlatformRuntime.appContext
            ?: return Result.failure(IllegalStateException("Android 应用上下文尚未就绪，请重试"))
        if (!isTrustedGitHubReleaseUrl(downloadUrl)) {
            return Result.failure(IllegalArgumentException("安装包下载地址不受信任"))
        }

        val activeConn = AtomicReference<HttpURLConnection?>(null)
        val parentJob = currentCoroutineContext()[Job]
        val cancelHandle = parentJob?.invokeOnCompletion { cause ->
            if (cause != null) {
                activeConn.getAndSet(null)?.disconnect()
            }
        }

        try {
            val stagedApk = withContext(Dispatchers.IO) {
                val ioContext = currentCoroutineContext()
                try {
                    stageAndVerifyApk(
                        context = ctx,
                        downloadUrl = downloadUrl,
                        expectedFileName = expectedFileName,
                        expectedSha256 = normalizeSha256Digest(expectedSha256),
                        checksumsUrl = checksumsUrl?.takeIf { isTrustedGitHubReleaseUrl(it) },
                        activeConn = activeConn,
                        checkCancelled = { ioContext.ensureActive() },
                        onProgress = onProgress,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }

            val apkFile = stagedApk.getOrElse { return Result.failure(it) }
            val delegate = AndroidPlatformRuntime.nativeDelegate
                ?: return Result.failure(IllegalStateException("无法打开系统安装界面，请返回应用主界面后重试"))

            val needsUnknownSourcesGrant =
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ctx.packageManager.canRequestPackageInstalls()
            if (needsUnknownSourcesGrant) {
                onProgress(1f, "请在系统设置中开启「允许安装未知应用」，返回后将自动继续安装…")
            } else {
                onProgress(1f, "校验通过，正在打开系统安装界面…")
            }

            val launchResult = suspendCancellableCoroutine<AndroidApkInstallLaunchResult> { cont ->
                cont.invokeOnCancellation {
                    delegate.cancelPendingUpdateInstall()
                }
                delegate.installUpdateApk(apkFile) { result ->
                    if (cont.isActive) {
                        cont.resume(result)
                    }
                }
            }

            return when (launchResult.status) {
                AndroidApkInstallStatus.LAUNCHED_INSTALLER -> {
                    logRuntimeEvent("UPDATE", "android installer launched file=${apkFile.name}")
                    Result.success("已校验安装包并打开系统安装界面，请点击「更新」完成升级")
                }
                AndroidApkInstallStatus.PERMISSION_DENIED -> {
                    Result.failure(
                        IllegalStateException(
                            "尚未开启「允许安装未知应用」权限。开启后再次点击按钮即可直接安装（安装包已缓存，无需重新下载）。",
                        ),
                    )
                }
                AndroidApkInstallStatus.FAILED -> {
                    Result.failure(
                        IllegalStateException(
                            launchResult.detail?.takeIf { it.isNotBlank() }
                                ?: "无法打开系统安装界面，可点击「GitHub 发布页」手动下载安装",
                        ),
                    )
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return Result.failure(e)
        } finally {
            cancelHandle?.dispose()
            activeConn.getAndSet(null)?.disconnect()
        }
    }

    private suspend fun stageAndVerifyApk(
        context: Context,
        downloadUrl: String,
        expectedFileName: String,
        expectedSha256: String?,
        checksumsUrl: String?,
        activeConn: AtomicReference<HttpURLConnection?>,
        checkCancelled: () -> Unit,
        onProgress: (fraction: Float?, statusText: String) -> Unit,
    ): Result<File> {
        checkCancelled()
        var effectiveFileName = sanitizeApkFileName(expectedFileName)
        var effectiveDownloadUrl = downloadUrl
        var resolvedSha256 = expectedSha256

        if (resolvedSha256 == null && checksumsUrl != null) {
            onProgress(null, "正在获取安装包校验摘要…")
            val sumsRes = runCatching {
                fetchTextHttps(checksumsUrl, accept = "text/plain", activeConn = activeConn)
            }.getOrNull()
            checkCancelled()
            if (sumsRes != null && sumsRes.code in 200..299) {
                val candidate = resolveApkCandidateFromSha256Sums(sumsRes.body, effectiveFileName)
                if (candidate != null) {
                    val (matchedName, matchedSha) = candidate
                    resolvedSha256 = matchedSha
                    val sanitizedMatch = sanitizeApkFileName(matchedName)
                    if (sanitizedMatch != effectiveFileName) {
                        val rewritten = rewriteReleaseAssetDownloadUrl(effectiveDownloadUrl, sanitizedMatch)
                        if (rewritten != null) {
                            effectiveFileName = sanitizedMatch
                            effectiveDownloadUrl = rewritten
                        }
                    }
                }
            }
        }

        val dir = updatesDir(context)
        val targetFile = File(dir, effectiveFileName)
        cleanupObsoleteApks(context, keepFileName = effectiveFileName)

        // Reuse an already-downloaded APK on disk when its SHA-256 matches the expected release digest.
        if (targetFile.isFile && targetFile.length() > 0L && resolvedSha256 != null) {
            onProgress(null, "正在核验已缓存安装包…")
            val cachedSha = runCatching { sha256HexOfFile(targetFile, checkCancelled) }.getOrNull()
            checkCancelled()
            if (cachedSha != null && cachedSha.equals(resolvedSha256, ignoreCase = true)) {
                val compat = validateApkArchive(context, targetFile)
                if (compat is ApkCompatibilityResult.Compatible) {
                    logRuntimeEvent("UPDATE", "reusing verified cached apk file=${targetFile.name}")
                    onProgress(1f, "已核验本地缓存安装包，正在准备安装…")
                    return Result.success(targetFile)
                }
                if (compat is ApkCompatibilityResult.Incompatible) {
                    runCatching { targetFile.delete() }
                    return Result.failure(IllegalStateException(compat.reason))
                }
            }
            runCatching { targetFile.delete() }
        }

        val tempFile = File(dir, "$effectiveFileName.part")
        onProgress(0f, "正在下载 $effectiveFileName…")
        val actualSha256 = try {
            downloadFileHttpsResumable(
                url = effectiveDownloadUrl,
                target = tempFile,
                fileName = effectiveFileName,
                activeConn = activeConn,
                checkCancelled = checkCancelled,
                onProgress = onProgress,
            )
        } catch (ce: CancellationException) {
            // Preserve partial .part file so retrying resumes instead of restarting from 0%.
            throw ce
        } catch (e: Exception) {
            return Result.failure(e)
        }

        checkCancelled()
        if (resolvedSha256 != null && !actualSha256.equals(resolvedSha256, ignoreCase = true)) {
            runCatching { tempFile.delete() }
            return Result.failure(IllegalStateException("安装包 SHA-256 校验失败，已终止更新"))
        }

        if (targetFile.exists()) {
            runCatching { targetFile.delete() }
        }
        val moved = tempFile.renameTo(targetFile)
        if (!moved) {
            try {
                tempFile.copyTo(targetFile, overwrite = true)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                runCatching { tempFile.delete() }
                runCatching { targetFile.delete() }
                return Result.failure(e)
            }
            runCatching { tempFile.delete() }
        }

        onProgress(1f, "校验通过，正在检查安装包兼容性…")
        val compat = validateApkArchive(context, targetFile)
        if (compat is ApkCompatibilityResult.Incompatible) {
            runCatching { targetFile.delete() }
            return Result.failure(IllegalStateException(compat.reason))
        }
        return Result.success(targetFile)
    }

    private fun validateApkArchive(context: Context, apkFile: File): ApkCompatibilityResult {
        val pm = context.packageManager
        val installedInfo = getInstalledPackageInfoCompat(pm, context.packageName)
        val archiveInfo = readPackageArchiveInfo(pm, apkFile)
        return evaluateApkCompatibility(
            expectedPackageName = context.packageName,
            currentVersionCode = packageVersionCode(installedInfo),
            installedSignerCerts = extractSignerSha256Set(installedInfo),
            archivePackageName = archiveInfo?.packageName,
            archiveVersionCode = packageVersionCode(archiveInfo),
            archiveSignerCerts = extractSignerSha256Set(archiveInfo),
        )
    }

    private fun readPackageArchiveInfo(pm: PackageManager, apkFile: File): PackageInfo? =
        getPackageArchiveInfoCompat(pm, apkFile.absolutePath, includeSigners = true)
            ?: getPackageArchiveInfoCompat(pm, apkFile.absolutePath, includeSigners = false)

    private fun getInstalledPackageInfoCompat(pm: PackageManager, packageName: String): PackageInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(
                packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
        }
    }.getOrNull()

    private fun getPackageArchiveInfoCompat(
        pm: PackageManager,
        archivePath: String,
        includeSigners: Boolean,
    ): PackageInfo? = runCatching {
        val flags = if (!includeSigners) {
            0
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(archivePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(archivePath, flags)
        }
    }.getOrNull()

    private fun packageVersionCode(info: PackageInfo?): Long {
        if (info == null) return 0L
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun extractSignerSha256Set(info: PackageInfo?): Set<String> {
        if (info == null) return emptySet()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo
            val signers = if (signingInfo != null) {
                if (signingInfo.hasMultipleSigners()) {
                    signingInfo.apkContentsSigners
                } else {
                    signingInfo.signingCertificateHistory ?: signingInfo.apkContentsSigners
                }
            } else {
                null
            }
            if (!signers.isNullOrEmpty()) {
                return signers.map { sha256HexOfBytes(it.toByteArray()) }.toSet()
            }
        }
        @Suppress("DEPRECATION")
        val legacySigners = info.signatures
        if (!legacySigners.isNullOrEmpty()) {
            return legacySigners.map { sha256HexOfBytes(it.toByteArray()) }.toSet()
        }
        return emptySet()
    }

    private data class HttpsResponse(
        val code: Int,
        val body: String,
        val finalUrl: String,
    )

    private fun fetchTextHttps(
        url: String,
        accept: String,
        activeConn: AtomicReference<HttpURLConnection?>? = null,
    ): HttpsResponse {
        val (conn, finalUrl) = openHttpsFollowingRedirects(
            startUrl = url,
            accept = accept,
            readTimeoutMs = READ_TIMEOUT_MS,
            activeConn = activeConn,
        )
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return HttpsResponse(code = code, body = text, finalUrl = finalUrl)
        } finally {
            activeConn?.compareAndSet(conn, null)
            conn.disconnect()
        }
    }

    private fun resolveHttpsRedirectTarget(url: String): String? {
        val (conn, finalUrl) = openHttpsFollowingRedirects(
            startUrl = url,
            accept = "text/html",
            readTimeoutMs = READ_TIMEOUT_MS,
            method = "HEAD",
        )
        return try {
            val code = conn.responseCode
            if (code in 200..399) finalUrl else null
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun downloadFileHttpsResumable(
        url: String,
        target: File,
        fileName: String,
        activeConn: AtomicReference<HttpURLConnection?>,
        checkCancelled: () -> Unit,
        onProgress: (fraction: Float?, statusText: String) -> Unit,
    ): String {
        val rateEstimator = TransferRateEstimator()
        val maxTotalAttempts = MAX_DOWNLOAD_RETRIES * 4
        var noProgressFailures = 0
        var totalAttempts = 0
        var currentUrl = url
        var lastError: Exception? = null

        while (totalAttempts < maxTotalAttempts) {
            totalAttempts += 1
            checkCancelled()
            var existing = if (target.isFile) target.length() else 0L
            if (existing > MAX_APK_BYTES) {
                runCatching { target.delete() }
                existing = 0L
            }
            var writtenThisAttempt = 0L

            try {
                val extraHeaders = buildMap {
                    put("Accept-Encoding", "identity")
                    put("Connection", "close")
                    if (existing > 0L) {
                        put("Range", "bytes=$existing-")
                    }
                }
                val (conn, resolvedUrl) = openHttpsFollowingRedirects(
                    startUrl = currentUrl,
                    accept = "application/octet-stream",
                    readTimeoutMs = DOWNLOAD_READ_TIMEOUT_MS,
                    extraHeaders = extraHeaders,
                    activeConn = activeConn,
                    checkCancelled = checkCancelled,
                )
                currentUrl = resolvedUrl
                try {
                    val code = conn.responseCode
                    if (code == HttpURLConnection.HTTP_UNAUTHORIZED ||
                        code == HttpURLConnection.HTTP_FORBIDDEN ||
                        code == HttpURLConnection.HTTP_GONE
                    ) {
                        currentUrl = url
                        lastError = IOException("下载签名链接已失效（HTTP $code）")
                    } else if (code == 416) {
                        // Cached partial length no longer matches remote asset; reset and retry cleanly.
                        runCatching { target.delete() }
                        currentUrl = url
                        lastError = IOException("安装包缓存偏移已失效，正在重新下载")
                    } else if (code == 429 || code in 500..599) {
                        lastError = IOException("更新源暂时繁忙（HTTP $code）")
                    } else if (code !in 200..299) {
                        error("下载安装包失败（HTTP $code）")
                    } else {
                        val isAppend = existing > 0L && code == HttpURLConnection.HTTP_PARTIAL
                        if (!isAppend && existing > 0L) {
                            runCatching { target.delete() }
                            existing = 0L
                        }
                        val contentLen = conn.contentLengthLong
                        val expectedTotal = when {
                            isAppend -> parseContentRangeBounds(conn.getHeaderField("Content-Range"))?.totalLength
                                ?: if (contentLen > 0L) existing + contentLen else -1L
                            else -> contentLen
                        }
                        check(expectedTotal <= 0L || expectedTotal <= MAX_APK_BYTES) { "安装包体积异常，已取消下载" }

                        var downloaded = existing
                        var lastEmitNs = 0L
                        val buf = ByteArray(STREAM_BUFFER_BYTES)
                        val initFrac = if (expectedTotal > 0L) {
                            (downloaded.toFloat() / expectedTotal.toFloat()).coerceIn(0f, 1f)
                        } else {
                            null
                        }
                        onProgress(
                            initFrac,
                            formatDownloadProgressLabel(
                                fileName = fileName,
                                downloadedBytes = downloaded,
                                totalBytes = expectedTotal,
                            ),
                        )

                        conn.inputStream.use { input ->
                            FileOutputStream(target, isAppend).use { out ->
                                while (true) {
                                    checkCancelled()
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    downloaded += read
                                    writtenThisAttempt += read
                                    check(downloaded <= MAX_APK_BYTES) { "安装包体积超出安全限制，已终止下载" }
                                    out.write(buf, 0, read)
                                    val nowNs = System.nanoTime()
                                    val speed = rateEstimator.record(read.toLong(), nowNs / 1_000_000L)
                                    val elapsedMs = (nowNs - lastEmitNs) / 1_000_000L
                                    if (elapsedMs >= PROGRESS_EMIT_INTERVAL_MS ||
                                        (expectedTotal > 0L && downloaded == expectedTotal)
                                    ) {
                                        lastEmitNs = nowNs
                                        val frac = if (expectedTotal > 0L) {
                                            (downloaded.toFloat() / expectedTotal.toFloat()).coerceIn(0f, 1f)
                                        } else {
                                            null
                                        }
                                        onProgress(
                                            frac,
                                            formatDownloadProgressLabel(
                                                fileName = fileName,
                                                downloadedBytes = downloaded,
                                                totalBytes = expectedTotal,
                                                bytesPerSecond = speed,
                                            ),
                                        )
                                    }
                                }
                            }
                        }

                        val actualSize = target.length()
                        if (actualSize <= 0L) {
                            lastError = IOException("下载的安装包内容为空")
                        } else if (expectedTotal > 0L && actualSize != expectedTotal) {
                            lastError = IOException("连接提前中断（已收 $actualSize/$expectedTotal 字节）")
                        } else {
                            lastError = null
                            break
                        }
                    }
                } finally {
                    activeConn.compareAndSet(conn, null)
                    conn.disconnect()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: IOException) {
                checkCancelled()
                lastError = e
            }

            if (writtenThisAttempt > 0L) {
                noProgressFailures = 0
                if (totalAttempts < maxTotalAttempts) {
                    delay(150L)
                }
            } else {
                noProgressFailures += 1
                if (noProgressFailures >= MAX_DOWNLOAD_RETRIES) {
                    break
                }
                if (noProgressFailures >= 2) {
                    currentUrl = url
                }
                if (totalAttempts < maxTotalAttempts) {
                    val shift = (noProgressFailures - 1).coerceIn(0, 4)
                    delay((RETRY_BASE_DELAY_MS * (1L shl shift)).coerceAtMost(4_000L))
                }
            }
        }

        if (lastError != null) {
            val detail = lastError.message?.takeIf { it.isNotBlank() } ?: "网络连接超时"
            val hint = if (target.isFile && target.length() > 0L) {
                "网络波动导致下载中断，已保留已下载进度，重新点击更新可继续下载（$detail）"
            } else {
                "下载安装包中断，请稍后重试（$detail）"
            }
            throw IOException(hint, lastError)
        }

        checkCancelled()
        onProgress(1f, "正在校验安装包完整性…")
        return sha256HexOfFile(target, checkCancelled)
    }

    private fun openHttpsFollowingRedirects(
        startUrl: String,
        accept: String,
        readTimeoutMs: Int,
        method: String = "GET",
        extraHeaders: Map<String, String> = emptyMap(),
        activeConn: AtomicReference<HttpURLConnection?>? = null,
        checkCancelled: () -> Unit = {},
    ): Pair<HttpURLConnection, String> {
        var currentUrl = startUrl
        repeat(MAX_REDIRECTS) {
            checkCancelled()
            check(currentUrl.startsWith("https://", ignoreCase = true)) { "仅允许通过 HTTPS 访问更新源" }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = readTimeoutMs
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", userAgent())
                for ((k, v) in extraHeaders) {
                    setRequestProperty(k, v)
                }
            }
            activeConn?.set(conn)
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                activeConn?.compareAndSet(conn, null)
                conn.disconnect()
                check(loc.isNotEmpty()) { "更新源重定向缺少目标地址" }
                val resolved = URL(URL(currentUrl), loc).toString()
                check(isTrustedGitHubReleaseUrl(resolved)) { "更新源重定向目标不受信任" }
                currentUrl = resolved
            } else {
                return conn to currentUrl
            }
        }
        error("更新源重定向次数过多")
    }
}
