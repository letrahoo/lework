package dev.lework.store

import dev.lework.platform.AppUpdateDestinationKind
import dev.lework.platform.AppleAppStoreLookupPayload
import dev.lework.platform.GitHubReleaseFetchPayload
import dev.lework.platform.IosAppUpdateLaunchRequest
import dev.lework.platform.IosInstallChannel
import dev.lework.platform.appVersionLabel
import dev.lework.protocol.ProtocolJson
import dev.lework.security.isSafeExternalLink
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

internal const val LEWORK_GITHUB_REPO = "letrahoo/lework"
internal const val LEWORK_RELEASES_API_URL = "https://api.github.com/repos/$LEWORK_GITHUB_REPO/releases/latest"
internal const val LEWORK_RELEASES_LATEST_WEB_URL = "https://github.com/$LEWORK_GITHUB_REPO/releases/latest"
internal const val APPLE_ITUNES_LOOKUP_BASE_URL = "https://itunes.apple.com/lookup"
internal const val APPLE_TESTFLIGHT_APP_STORE_URL = "https://apps.apple.com/app/id899247664"
internal const val APPLE_TESTFLIGHT_SCHEME_URL = "itms-beta://"

private val SEMVER_REGEX = Regex("""(?<![0-9.])v?(\d+)\.(\d+)\.(\d+)(?![0-9.])""")
private val RELEASE_TAG_URL_REGEX = Regex("""/releases/tag/(v?\d+\.\d+\.\d+)(?:[/?#]|$)""")
private val SHA256_HEX_REGEX = Regex("""^[0-9a-f]{64}$""")
private val CONTENT_RANGE_REGEX = Regex("""^bytes\s+(\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)
private val APPLE_APP_ID_REGEX = Regex("""^[1-9]\d{5,19}$""")
private val TRUSTED_GITHUB_HOSTS = setOf(
    "github.com",
    "api.github.com",
    "objects.githubusercontent.com",
    "release-assets.githubusercontent.com",
)
private val TRUSTED_APPLE_STORE_HOSTS = setOf(
    "apps.apple.com",
    "itunes.apple.com",
)
private val TRUSTED_TESTFLIGHT_HTTPS_HOSTS = setOf(
    "testflight.apple.com",
    "beta.itunes.apple.com",
)

data class SemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
) : Comparable<SemVer> {
    val label: String
        get() = "$major.$minor.$patch"

    val tagName: String
        get() = "v$label"

    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        return patch.compareTo(other.patch)
    }

    override fun toString(): String = label
}

data class ReleaseAssetInfo(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long = 0L,
    val sha256: String? = null,
)

data class AppReleaseInfo(
    val tagName: String,
    val version: SemVer,
    val title: String,
    val htmlUrl: String,
    val publishedAt: String? = null,
    val releaseNotes: String = "",
    val macDmgAsset: ReleaseAssetInfo? = null,
    val androidApkAsset: ReleaseAssetInfo? = null,
    val checksumsUrl: String? = null,
    val destinationKind: AppUpdateDestinationKind = AppUpdateDestinationKind.GITHUB_RELEASE,
    val appStoreUrl: String? = null,
    val testFlightUrl: String? = null,
    val appleAppId: String? = null,
    val appStoreListed: Boolean? = null,
    val iosInstallChannel: IosInstallChannel = IosInstallChannel.NONE,
)

data class AppleAppStoreListing(
    val bundleId: String,
    val version: SemVer,
    val rawVersion: String,
    val storeUrl: String,
    val trackId: Long? = null,
    val appName: String? = null,
    val releaseNotes: String = "",
    val releasedAt: String? = null,
)

internal data class ResolvedUpdateCheck(
    val release: AppReleaseInfo?,
    val hasUpdate: Boolean,
    val errorMessage: String? = null,
    val sourceSummary: String = "github",
)

data class AppUpdateState(
    val currentVersion: String = currentAppVersionString(),
    val checking: Boolean = false,
    val latestRelease: AppReleaseInfo? = null,
    val hasUpdate: Boolean = false,
    val dismissedTag: String? = null,
    val lastCheckedAtMs: Long = 0L,
    val manualCheckSeq: Int = 0,
    val checkError: String? = null,
    val installing: Boolean = false,
    val installProgressFraction: Float? = null,
    val installStatusText: String? = null,
    val installError: String? = null,
    val showUpdateDialog: Boolean = false,
    val installMinimized: Boolean = false,
) {
    val hasVisibleBanner: Boolean
        get() = hasUpdate && latestRelease != null && dismissedTag != latestRelease.tagName

    val showMinimizedProgress: Boolean
        get() = !showUpdateDialog && (
            installing ||
                (installMinimized && (!installStatusText.isNullOrBlank() || !installError.isNullOrBlank()))
            )
}

internal fun parseSemVer(raw: String?): SemVer? {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return null
    val match = SEMVER_REGEX.find(text) ?: return null
    val major = match.groupValues[1].toIntOrNull() ?: return null
    val minor = match.groupValues[2].toIntOrNull() ?: return null
    val patch = match.groupValues[3].toIntOrNull() ?: return null
    return SemVer(major, minor, patch)
}

internal fun currentAppSemVer(): SemVer? = parseSemVer(appVersionLabel())

internal fun currentAppVersionString(): String = currentAppSemVer()?.tagName ?: appVersionLabel()

internal fun isTrustedGitHubReleaseUrl(url: String?): Boolean {
    val clean = url?.trim().orEmpty()
    if (!clean.startsWith("https://", ignoreCase = true)) return false
    val authority = clean.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isEmpty() || authority.contains('@')) return false
    val host = authority.substringBefore(':').lowercase()
    return host in TRUSTED_GITHUB_HOSTS
}

private fun extractHttpsHost(url: String): String? {
    if (!url.startsWith("https://", ignoreCase = true)) return null
    val authority = url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isEmpty() || authority.contains('@')) return null
    return authority.substringBefore(':').lowercase().takeIf { it.isNotEmpty() }
}

internal fun isTrustedAppleAppStoreUrl(url: String?): Boolean {
    val clean = url?.trim().orEmpty()
    if (clean.isEmpty() || clean.startsWith("$(")) return false
    val host = extractHttpsHost(clean) ?: return false
    return host in TRUSTED_APPLE_STORE_HOSTS
}

internal fun normalizeAppleAppId(raw: String?): String? {
    val clean = raw?.trim().orEmpty()
    if (clean.isEmpty() || clean.startsWith("$(")) return null
    val stripped = clean.removePrefix("id").removePrefix("ID")
    return stripped.takeIf { APPLE_APP_ID_REGEX.matches(it) }
}

internal fun normalizeTrustedTestFlightUrl(raw: String?): String? {
    val clean = raw?.trim().orEmpty()
    if (clean.isEmpty() || clean.startsWith("$(")) return null
    val lower = clean.lowercase()
    if (lower == APPLE_TESTFLIGHT_SCHEME_URL) return APPLE_TESTFLIGHT_SCHEME_URL
    if (lower.startsWith(APPLE_TESTFLIGHT_SCHEME_URL)) {
        val rest = clean.substring(APPLE_TESTFLIGHT_SCHEME_URL.length)
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || authority.contains('@')) return null
        val host = authority.substringBefore(':').lowercase()
        return clean.takeIf { host in TRUSTED_TESTFLIGHT_HTTPS_HOSTS }
    }
    val host = extractHttpsHost(clean) ?: return null
    return clean.takeIf { host in TRUSTED_TESTFLIGHT_HTTPS_HOSTS }
}

internal fun normalizeSha256Digest(raw: String?): String? {
    val clean = raw?.trim()?.removePrefix("sha256:")?.removePrefix("SHA256:")?.trim()?.lowercase().orEmpty()
    return clean.takeIf { SHA256_HEX_REGEX.matches(it) }
}

internal fun parseSha256Sums(content: String, fileName: String): String? {
    val targetName = fileName.trim()
    if (targetName.isEmpty()) return null
    for (rawLine in content.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#")) continue
        val sep = line.indexOfFirst { it.isWhitespace() }
        if (sep <= 0) continue
        val hash = normalizeSha256Digest(line.substring(0, sep)) ?: continue
        val name = line.substring(sep).trim().removePrefix("*").substringAfterLast('/')
        if (name == targetName) {
            return hash
        }
    }
    return null
}

internal fun resolveApkCandidateFromSha256Sums(
    content: String,
    preferredFileName: String,
): Pair<String, String>? {
    val preferred = preferredFileName.trim()
    val entries = mutableListOf<Pair<String, String>>()
    for (rawLine in content.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#")) continue
        val sep = line.indexOfFirst { it.isWhitespace() }
        if (sep <= 0) continue
        val hash = normalizeSha256Digest(line.substring(0, sep)) ?: continue
        val name = line.substring(sep).trim().removePrefix("*").substringAfterLast('/')
        if (name.isEmpty()) continue
        if (preferred.isNotEmpty() && name == preferred) {
            return name to hash
        }
        if (name.lowercase().endsWith(".apk")) {
            entries.add(name to hash)
        }
    }
    return entries.firstOrNull { it.first.lowercase().contains("release") } ?: entries.firstOrNull()
}

internal fun formatReleaseSizeMb(sizeBytes: Long): String? {
    if (sizeBytes <= 0L) return null
    val tenths = ((sizeBytes * 10L) / (1024L * 1024L)).coerceAtLeast(1L)
    return "${tenths / 10L}.${tenths % 10L} MB"
}

internal fun formatTransferMegabytesValue(bytes: Long): String {
    if (bytes <= 0L) return "0.0"
    val tenths = ((bytes * 10L) / (1024L * 1024L)).coerceAtLeast(1L)
    return "${tenths / 10L}.${tenths % 10L}"
}

internal fun formatTransferSpeed(bytesPerSecond: Long): String? {
    if (bytesPerSecond <= 0L) return null
    return if (bytesPerSecond < 1024L * 1024L) {
        val kb = (bytesPerSecond / 1024L).coerceAtLeast(1L)
        "$kb KB/s"
    } else {
        val tenths = ((bytesPerSecond * 10L + 512L * 1024L) / (1024L * 1024L)).coerceAtLeast(10L)
        "${tenths / 10L}.${tenths % 10L} MB/s"
    }
}

internal fun formatDownloadProgressLabel(
    fileName: String,
    downloadedBytes: Long,
    totalBytes: Long,
    bytesPerSecond: Long = 0L,
): String {
    val speedSuffix = formatTransferSpeed(bytesPerSecond)?.let { " · $it" }.orEmpty()
    return if (totalBytes > 0L) {
        val clamped = downloadedBytes.coerceIn(0L, totalBytes)
        val pct = ((clamped * 100L) / totalBytes).toInt().coerceIn(0, 100)
        "正在下载 $fileName ($pct% · ${formatTransferMegabytesValue(clamped)} / ${formatTransferMegabytesValue(totalBytes)} MB$speedSuffix)…"
    } else {
        "正在下载 $fileName (${formatTransferMegabytesValue(downloadedBytes.coerceAtLeast(0L))} MB$speedSuffix)…"
    }
}

internal data class ReleaseByteChunk(
    val index: Int,
    val start: Long,
    val endInclusive: Long,
) {
    val length: Long
        get() = endInclusive - start + 1L
}

internal data class ContentRangeBounds(
    val start: Long,
    val endInclusive: Long,
    val totalLength: Long?,
)

internal fun planReleaseDownloadChunks(
    totalBytes: Long,
    chunkSizeBytes: Long,
): List<ReleaseByteChunk> {
    if (totalBytes <= 0L || chunkSizeBytes <= 0L) return emptyList()
    val chunks = ArrayList<ReleaseByteChunk>()
    var offset = 0L
    var idx = 0
    while (offset < totalBytes) {
        val end = minOf(offset + chunkSizeBytes - 1L, totalBytes - 1L)
        chunks.add(ReleaseByteChunk(index = idx, start = offset, endInclusive = end))
        offset = end + 1L
        idx += 1
    }
    return chunks
}

internal fun parseContentRangeBounds(rawHeader: String?): ContentRangeBounds? {
    val clean = rawHeader?.trim().orEmpty()
    if (clean.isEmpty()) return null
    val match = CONTENT_RANGE_REGEX.matchEntire(clean) ?: return null
    val start = match.groupValues[1].toLongOrNull() ?: return null
    val end = match.groupValues[2].toLongOrNull() ?: return null
    if (end < start) return null
    val totalRaw = match.groupValues[3]
    val total = if (totalRaw == "*") null else totalRaw.toLongOrNull()
    if (total != null && end >= total) return null
    return ContentRangeBounds(start = start, endInclusive = end, totalLength = total)
}

/**
 * Pure-Kotlin sliding-window throughput estimator (caller provides monotonic milliseconds and
 * synchronization). Records only freshly transferred bytes so resumed cache bytes never skew speed.
 */
internal class TransferRateEstimator(
    private val windowMs: Long = 3_000L,
    private val minElapsedMs: Long = 250L,
) {
    private data class Sample(val timestampMs: Long, val deltaBytes: Long)

    private val samples = ArrayDeque<Sample>()
    private var windowBytes = 0L
    private var startedAtMs = -1L

    fun record(deltaBytes: Long, nowMs: Long): Long {
        if (startedAtMs < 0L) {
            startedAtMs = nowMs
        }
        if (deltaBytes > 0L) {
            samples.addLast(Sample(timestampMs = nowMs, deltaBytes = deltaBytes))
            windowBytes += deltaBytes
        }
        prune(nowMs)
        return currentBytesPerSecond(nowMs)
    }

    fun currentBytesPerSecond(nowMs: Long): Long {
        prune(nowMs)
        if (windowBytes <= 0L || startedAtMs < 0L) return 0L
        val spanMs = (nowMs - startedAtMs).coerceIn(minElapsedMs, windowMs)
        return (windowBytes * 1_000L) / spanMs
    }

    private fun prune(nowMs: Long) {
        val cutoff = nowMs - windowMs
        while (samples.isNotEmpty() && samples.first().timestampMs < cutoff) {
            windowBytes -= samples.removeFirst().deltaBytes
        }
        if (windowBytes < 0L) {
            windowBytes = 0L
        }
    }
}

internal fun parseGitHubLatestReleaseJson(jsonBody: String): AppReleaseInfo? {
    val root = runCatching { ProtocolJson.parseToJsonElement(jsonBody).jsonObject }.getOrNull() ?: return null
    if (root["draft"]?.jsonPrimitive?.booleanOrNull == true) return null
    if (root["prerelease"]?.jsonPrimitive?.booleanOrNull == true) return null

    val tagName = root["tag_name"]?.jsonPrimitive?.content?.trim().orEmpty()
    val semVer = parseSemVer(tagName) ?: return null
    val normalizedTag = semVer.tagName
    val htmlUrl = root["html_url"]?.jsonPrimitive?.content?.trim()
        ?.takeIf { isTrustedGitHubReleaseUrl(it) }
        ?: "https://github.com/$LEWORK_GITHUB_REPO/releases/tag/$normalizedTag"
    val title = root["name"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() } ?: "Lework $normalizedTag"
    val publishedAt = root["published_at"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
    val releaseNotes = root["body"]?.jsonPrimitive?.content?.trim().orEmpty()

    val assets = root["assets"]?.jsonArray.orEmpty().mapNotNull { el ->
        val obj = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
        val name = obj["name"]?.jsonPrimitive?.content?.trim().orEmpty()
        val downloadUrl = obj["browser_download_url"]?.jsonPrimitive?.content?.trim().orEmpty()
        if (name.isEmpty() || !isTrustedGitHubReleaseUrl(downloadUrl)) return@mapNotNull null
        val sizeBytes = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
        val sha256 = normalizeSha256Digest(obj["digest"]?.jsonPrimitive?.content)
        ReleaseAssetInfo(
            name = name,
            downloadUrl = downloadUrl,
            sizeBytes = sizeBytes,
            sha256 = sha256,
        )
    }

    val macDmgAsset = assets.firstOrNull {
        val lower = it.name.lowercase()
        lower.endsWith(".dmg") && (lower.contains("arm64") || lower.contains("macos"))
    } ?: assets.firstOrNull { it.name.lowercase().endsWith(".dmg") }

    val androidApkAsset = assets.firstOrNull {
        val lower = it.name.lowercase()
        lower.endsWith(".apk") && lower.contains("release")
    } ?: assets.firstOrNull { it.name.lowercase().endsWith(".apk") }

    val checksumsUrl = assets.firstOrNull {
        it.name.equals("SHA256SUMS.txt", ignoreCase = true)
    }?.downloadUrl

    return AppReleaseInfo(
        tagName = normalizedTag,
        version = semVer,
        title = title,
        htmlUrl = htmlUrl,
        publishedAt = publishedAt,
        releaseNotes = releaseNotes,
        macDmgAsset = macDmgAsset,
        androidApkAsset = androidApkAsset,
        checksumsUrl = checksumsUrl,
    )
}

internal fun parseGitHubRedirectReleaseTag(finalUrl: String): AppReleaseInfo? {
    val cleanUrl = finalUrl.trim()
    if (!isTrustedGitHubReleaseUrl(cleanUrl)) return null
    val match = RELEASE_TAG_URL_REGEX.find(cleanUrl) ?: return null
    val semVer = parseSemVer(match.groupValues[1]) ?: return null
    val tag = semVer.tagName
    val dmgName = "Lework-$tag-macos-arm64.dmg"
    val apkName = "lework-$tag-android-release.apk"
    val baseDownload = "https://github.com/$LEWORK_GITHUB_REPO/releases/download/$tag"
    return AppReleaseInfo(
        tagName = tag,
        version = semVer,
        title = "Lework $tag",
        htmlUrl = "https://github.com/$LEWORK_GITHUB_REPO/releases/tag/$tag",
        publishedAt = null,
        releaseNotes = "已检测到最新正式版本 **$tag**。点击下方按钮可直接下载安装包或前往 GitHub 查看完整变更说明。",
        macDmgAsset = ReleaseAssetInfo(
            name = dmgName,
            downloadUrl = "$baseDownload/$dmgName",
        ),
        androidApkAsset = ReleaseAssetInfo(
            name = apkName,
            downloadUrl = "$baseDownload/$apkName",
        ),
        checksumsUrl = "$baseDownload/SHA256SUMS.txt",
    )
}

internal fun resolveGitHubReleasePayload(payload: GitHubReleaseFetchPayload): AppReleaseInfo? {
    payload.jsonBody?.takeIf { it.isNotBlank() }?.let { json ->
        parseGitHubLatestReleaseJson(json)?.let { return it }
    }
    payload.resolvedWebUrl?.takeIf { it.isNotBlank() }?.let { url ->
        parseGitHubRedirectReleaseTag(url)?.let { return it }
    }
    return null
}

internal fun formatReleasePublishedDate(publishedAt: String?): String? {
    val clean = publishedAt?.trim().orEmpty()
    if (clean.length < 10) return null
    return clean.substring(0, 10)
}

internal fun extractReleaseHighlightSummary(releaseNotes: String): String? {
    val lines = releaseNotes.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith("* ") || it.startsWith("- ") }
        .map { line ->
            line.removePrefix("* ").removePrefix("- ")
                .substringBefore(" by @")
                .trim()
        }
        .filter { it.isNotBlank() }
        .toList()
    return lines.firstOrNull()?.take(96)
}

internal fun isAppStoreLookupEmptyResult(jsonBody: String): Boolean {
    val root = runCatching { ProtocolJson.parseToJsonElement(jsonBody).jsonObject }.getOrNull() ?: return false
    val count = root["resultCount"]?.jsonPrimitive?.intOrNull
    val results = root["results"]?.jsonArray
    return count == 0 || (count == null && results != null && results.isEmpty())
}

internal fun parseAppStoreLookupJson(
    jsonBody: String,
    expectedBundleId: String? = null,
): AppleAppStoreListing? {
    val root = runCatching { ProtocolJson.parseToJsonElement(jsonBody).jsonObject }.getOrNull() ?: return null
    val results = root["results"]?.jsonArray ?: return null
    val wantedBundle = expectedBundleId?.trim()?.takeIf { it.isNotEmpty() }

    for (el in results) {
        val obj = runCatching { el.jsonObject }.getOrNull() ?: continue
        val bundleId = obj["bundleId"]?.jsonPrimitive?.content?.trim().orEmpty()
        if (bundleId.isEmpty()) continue
        if (wantedBundle != null && !bundleId.equals(wantedBundle, ignoreCase = true)) continue

        val rawVersion = obj["version"]?.jsonPrimitive?.content?.trim().orEmpty()
        val semVer = parseSemVer(rawVersion) ?: continue
        val trackId = obj["trackId"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0L }
        val trackViewUrl = obj["trackViewUrl"]?.jsonPrimitive?.content?.trim()
            ?.takeIf(::isTrustedAppleAppStoreUrl)
        val fallbackStoreUrl = trackId?.let { "https://apps.apple.com/app/id$it" }
        val storeUrl = trackViewUrl ?: fallbackStoreUrl ?: continue

        val appName = obj["trackName"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
        val releaseNotes = obj["releaseNotes"]?.jsonPrimitive?.content?.trim().orEmpty()
        val releasedAt = obj["currentVersionReleaseDate"]?.jsonPrimitive?.content?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: obj["releaseDate"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }

        return AppleAppStoreListing(
            bundleId = bundleId,
            version = semVer,
            rawVersion = rawVersion,
            storeUrl = storeUrl,
            trackId = trackId,
            appName = appName,
            releaseNotes = releaseNotes,
            releasedAt = releasedAt,
        )
    }
    return null
}

private fun AppleAppStoreListing.toAppReleaseInfo(
    installChannel: IosInstallChannel,
    testFlightUrl: String?,
    appleAppId: String?,
    supplementalNotes: String = "",
): AppReleaseInfo {
    val resolvedId = normalizeAppleAppId(appleAppId) ?: trackId?.toString()
    val notes = releaseNotes.ifBlank { supplementalNotes }.ifBlank {
        "App Store 已发布新版本 **${version.tagName}**，点击下方按钮前往 App Store 更新。"
    }
    return AppReleaseInfo(
        tagName = version.tagName,
        version = version,
        title = "${appName ?: "Lework"} ${version.tagName}",
        htmlUrl = storeUrl,
        publishedAt = releasedAt,
        releaseNotes = notes,
        destinationKind = AppUpdateDestinationKind.APPLE_APP_STORE,
        appStoreUrl = storeUrl,
        testFlightUrl = testFlightUrl,
        appleAppId = resolvedId,
        appStoreListed = true,
        iosInstallChannel = installChannel,
    )
}

internal fun resolveAppUpdateCheck(
    currentVersion: SemVer?,
    githubResult: Result<GitHubReleaseFetchPayload>?,
    appleStorePayload: AppleAppStoreLookupPayload?,
): ResolvedUpdateCheck {
    val githubRelease = githubResult?.getOrNull()?.let(::resolveGitHubReleasePayload)

    if (appleStorePayload?.supported == true) {
        val cleanTestFlightUrl = normalizeTrustedTestFlightUrl(appleStorePayload.testFlightUrl)
        val cleanAppleAppId = normalizeAppleAppId(appleStorePayload.appleAppId)
        val storeListing = appleStorePayload.jsonBody?.let {
            parseAppStoreLookupJson(it, expectedBundleId = appleStorePayload.bundleId)
        }
        val storeNotFound = appleStorePayload.jsonBody != null &&
            isAppStoreLookupEmptyResult(appleStorePayload.jsonBody)

        if (storeListing != null) {
            val storeHasUpdate = currentVersion != null && storeListing.version > currentVersion
            if (storeHasUpdate) {
                val supplementalNotes = if (githubRelease?.version == storeListing.version) {
                    githubRelease.releaseNotes
                } else {
                    ""
                }
                return ResolvedUpdateCheck(
                    release = storeListing.toAppReleaseInfo(
                        installChannel = appleStorePayload.installChannel,
                        testFlightUrl = cleanTestFlightUrl,
                        appleAppId = cleanAppleAppId,
                        supplementalNotes = supplementalNotes,
                    ),
                    hasUpdate = true,
                    sourceSummary = "app_store",
                )
            }

            // App Store production builds always use App Store as the single source of truth.
            if (appleStorePayload.installChannel == IosInstallChannel.APP_STORE) {
                return ResolvedUpdateCheck(
                    release = storeListing.toAppReleaseInfo(
                        installChannel = appleStorePayload.installChannel,
                        testFlightUrl = cleanTestFlightUrl,
                        appleAppId = cleanAppleAppId,
                    ),
                    hasUpdate = false,
                    sourceSummary = "app_store",
                )
            }

            // TestFlight / local development builds can be ahead of App Store; check GitHub for newer beta releases.
            if (githubRelease != null && currentVersion != null && githubRelease.version > currentVersion) {
                return ResolvedUpdateCheck(
                    release = githubRelease.copy(
                        destinationKind = AppUpdateDestinationKind.APPLE_TESTFLIGHT,
                        appStoreUrl = storeListing.storeUrl,
                        testFlightUrl = cleanTestFlightUrl,
                        appleAppId = cleanAppleAppId ?: storeListing.trackId?.toString(),
                        appStoreListed = true,
                        iosInstallChannel = appleStorePayload.installChannel,
                    ),
                    hasUpdate = true,
                    sourceSummary = "testflight",
                )
            }

            val upToDateRelease = if (githubRelease != null && githubRelease.version > storeListing.version) {
                githubRelease.copy(
                    destinationKind = AppUpdateDestinationKind.APPLE_TESTFLIGHT,
                    appStoreUrl = storeListing.storeUrl,
                    testFlightUrl = cleanTestFlightUrl,
                    appleAppId = cleanAppleAppId ?: storeListing.trackId?.toString(),
                    appStoreListed = true,
                    iosInstallChannel = appleStorePayload.installChannel,
                )
            } else {
                storeListing.toAppReleaseInfo(
                    installChannel = appleStorePayload.installChannel,
                    testFlightUrl = cleanTestFlightUrl,
                    appleAppId = cleanAppleAppId,
                )
            }
            return ResolvedUpdateCheck(
                release = upToDateRelease,
                hasUpdate = false,
                sourceSummary = "app_store",
            )
        }

        // Production App Store builds stay strictly on the App Store channel and never route to TestFlight/GitHub.
        if (appleStorePayload.installChannel == IosInstallChannel.APP_STORE) {
            if (storeNotFound) {
                return ResolvedUpdateCheck(
                    release = null,
                    hasUpdate = false,
                    sourceSummary = "app_store_not_found",
                )
            }
            val rawErr = appleStorePayload.lookupError?.takeIf { it.isNotBlank() }
            return ResolvedUpdateCheck(
                release = null,
                hasUpdate = false,
                errorMessage = "检查更新失败：${rawErr ?: "无法获取 App Store 版本信息，请检查网络连接"}",
                sourceSummary = "error",
            )
        }

        // Not yet listed on the App Store (or App Store lookup unavailable): use GitHub release info and route to TestFlight.
        if (githubRelease != null) {
            val hasUpdate = currentVersion != null && githubRelease.version > currentVersion
            return ResolvedUpdateCheck(
                release = githubRelease.copy(
                    destinationKind = AppUpdateDestinationKind.APPLE_TESTFLIGHT,
                    testFlightUrl = cleanTestFlightUrl,
                    appleAppId = cleanAppleAppId,
                    appStoreListed = if (storeNotFound) false else null,
                    iosInstallChannel = appleStorePayload.installChannel,
                ),
                hasUpdate = hasUpdate,
                sourceSummary = if (storeNotFound) "testflight" else "testflight_fallback",
            )
        }

        val rawErr = githubResult?.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
            ?: appleStorePayload.lookupError?.takeIf { it.isNotBlank() }
        return ResolvedUpdateCheck(
            release = null,
            hasUpdate = false,
            errorMessage = "检查更新失败：${rawErr ?: "无法获取 App Store 或最新版本信息，请检查网络连接"}",
            sourceSummary = "error",
        )
    }

    if (githubRelease != null) {
        val hasUpdate = currentVersion != null && githubRelease.version > currentVersion
        return ResolvedUpdateCheck(
            release = githubRelease,
            hasUpdate = hasUpdate,
            sourceSummary = "github",
        )
    }
    val rawErr = githubResult?.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
    return ResolvedUpdateCheck(
        release = null,
        hasUpdate = false,
        errorMessage = "检查更新失败：${rawErr ?: "无法解析 GitHub Release 信息，请检查网络连接"}",
        sourceSummary = "error",
    )
}

internal fun buildIosUpdateLaunchCandidates(
    request: IosAppUpdateLaunchRequest,
    testFlightAppInstalled: Boolean,
): List<String> {
    val cleanAppleAppId = normalizeAppleAppId(request.appleAppId)
    val cleanTestFlightUrl = normalizeTrustedTestFlightUrl(request.testFlightUrl)
    val cleanFallbackWebUrl = request.fallbackWebUrl?.trim()?.takeIf(::isSafeExternalLink)

    return when (request.destination) {
        AppUpdateDestinationKind.APPLE_APP_STORE -> buildList {
            request.appStoreUrl?.trim()?.takeIf(::isTrustedAppleAppStoreUrl)?.let(::add)
            if (isEmpty() && cleanAppleAppId != null) {
                add("https://apps.apple.com/app/id$cleanAppleAppId")
            }
            if (isEmpty() && cleanFallbackWebUrl != null) {
                add(cleanFallbackWebUrl)
            }
        }.distinct()

        AppUpdateDestinationKind.APPLE_TESTFLIGHT -> buildList {
            if (cleanTestFlightUrl != null) {
                if (cleanTestFlightUrl.startsWith("https://", ignoreCase = true)) {
                    // Official TestFlight Universal Link: opens TestFlight straight to the app page when installed,
                    // or Apple's official join page in Safari when TestFlight is not installed.
                    add(cleanTestFlightUrl)
                    if (testFlightAppInstalled) {
                        add(APPLE_TESTFLIGHT_SCHEME_URL)
                    }
                } else {
                    // Custom `itms-beta://` URL
                    if (testFlightAppInstalled) {
                        add(cleanTestFlightUrl)
                        add(APPLE_TESTFLIGHT_SCHEME_URL)
                    } else {
                        add(APPLE_TESTFLIGHT_APP_STORE_URL)
                    }
                }
            } else if (cleanAppleAppId != null) {
                if (testFlightAppInstalled) {
                    add("itms-beta://testflight.apple.com/v1/app/$cleanAppleAppId")
                    add("itms-beta://beta.itunes.apple.com/v1/app/$cleanAppleAppId")
                    add(APPLE_TESTFLIGHT_SCHEME_URL)
                } else {
                    add(APPLE_TESTFLIGHT_APP_STORE_URL)
                }
            } else {
                if (testFlightAppInstalled) {
                    add(APPLE_TESTFLIGHT_SCHEME_URL)
                } else {
                    add(APPLE_TESTFLIGHT_APP_STORE_URL)
                }
            }
        }.distinct()

        AppUpdateDestinationKind.GITHUB_RELEASE -> listOfNotNull(cleanFallbackWebUrl)
    }
}
