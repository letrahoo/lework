package dev.lework.platform

import dev.lework.store.ReleaseByteChunk
import dev.lework.store.TransferRateEstimator
import dev.lework.store.formatDownloadProgressLabel
import dev.lework.store.isTrustedGitHubReleaseUrl
import dev.lework.store.parseContentRangeBounds
import dev.lework.store.planReleaseDownloadChunks
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class ResumableDownloadConfig(
    val userAgent: String,
    val maxBytes: Long,
    val concurrency: Int = DEFAULT_CONCURRENCY,
    val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES,
    val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    val probeReadTimeoutMs: Int = DEFAULT_PROBE_READ_TIMEOUT_MS,
    val chunkReadTimeoutMs: Int = DEFAULT_CHUNK_READ_TIMEOUT_MS,
    val singleStreamReadTimeoutMs: Int = DEFAULT_SINGLE_STREAM_READ_TIMEOUT_MS,
    val maxRetriesPerChunk: Int = DEFAULT_MAX_RETRIES_PER_CHUNK,
    val maxSingleStreamRetries: Int = DEFAULT_MAX_SINGLE_RETRIES,
    val retryBaseDelayMs: Long = DEFAULT_RETRY_BASE_DELAY_MS,
    val progressIntervalMs: Long = DEFAULT_PROGRESS_INTERVAL_MS,
    val urlValidator: (String) -> Boolean = ::isTrustedGitHubReleaseUrl,
    val allowPlainHttpForTests: Boolean = false,
) {
    companion object {
        const val DEFAULT_CONCURRENCY = 4
        const val DEFAULT_CHUNK_SIZE_BYTES = 2L * 1024L * 1024L
        const val DEFAULT_CONNECT_TIMEOUT_MS = 12_000
        const val DEFAULT_PROBE_READ_TIMEOUT_MS = 15_000
        const val DEFAULT_CHUNK_READ_TIMEOUT_MS = 25_000
        const val DEFAULT_SINGLE_STREAM_READ_TIMEOUT_MS = 45_000
        const val DEFAULT_MAX_RETRIES_PER_CHUNK = 5
        const val DEFAULT_MAX_SINGLE_RETRIES = 5
        const val DEFAULT_RETRY_BASE_DELAY_MS = 600L
        const val DEFAULT_PROGRESS_INTERVAL_MS = 200L
    }
}

internal data class ResumableDownloadOutcome(
    val file: File,
    val sha256: String,
    val totalBytes: Long,
    val reusedCompletedCache: Boolean,
    val resumedFromPartial: Boolean,
    val usedParallelRange: Boolean,
)

/**
 * Multi-connection HTTP Range release downloader with chunk-level resume, automatic retry on
 * stalls / premature EOF, strict byte-count validation, and SHA-256 verification.
 */
internal object ResumableReleaseDownloader {
    private const val MAX_REDIRECTS = 6
    private const val STREAM_BUFFER_BYTES = 64 * 1024
    private const val PARTIAL_SUBDIR_NAME = "partial"
    private const val CACHE_SUBDIR_NAME = "cache"
    private const val META_FILE_NAME = "meta.txt"

    private class RangeUnsupportedException(message: String) : IOException(message)
    private class NonRetryableDownloadException(message: String) : IOException(message)

    private data class RemoteAssetProbe(
        val directUrl: String,
        val totalBytes: Long,
        val acceptRanges: Boolean,
        val etag: String?,
        val lastModified: String?,
    )

    private data class PartialMeta(
        val totalBytes: Long,
        val chunkSizeBytes: Long,
        val expectedSha256: String,
        val etag: String,
    )

    fun sha256HexOfFile(file: File, checkCancelled: () -> Unit = {}): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        FileInputStream(file).use { input ->
            while (true) {
                checkCancelled()
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digestBytesToHex(digest.digest())
    }

    fun cleanupObsoleteArtifacts(baseDir: File, keepFileName: String) {
        val cacheDir = File(baseDir, CACHE_SUBDIR_NAME)
        if (cacheDir.isDirectory) {
            cacheDir.listFiles().orEmpty().forEach { entry ->
                if (entry.name != keepFileName) {
                    runCatching { entry.deleteRecursively() }
                }
            }
        }
        val partialDir = File(baseDir, PARTIAL_SUBDIR_NAME)
        val keepPartialName = "$keepFileName.parts"
        if (partialDir.isDirectory) {
            partialDir.listFiles().orEmpty().forEach { entry ->
                if (entry.name != keepPartialName) {
                    runCatching { entry.deleteRecursively() }
                }
            }
        }
    }

    suspend fun downloadVerifiedFile(
        downloadUrl: String,
        baseDir: File,
        safeFileName: String,
        expectedSha256: String?,
        config: ResumableDownloadConfig,
        onProgress: (fraction: Float?, statusText: String) -> Unit,
    ): ResumableDownloadOutcome {
        require(isAllowedUrl(downloadUrl, config)) { "安装包下载地址不受信任" }

        val cacheDir = File(baseDir, CACHE_SUBDIR_NAME).apply { mkdirs() }
        val partialRoot = File(baseDir, PARTIAL_SUBDIR_NAME).apply { mkdirs() }
        cleanupObsoleteArtifacts(baseDir, keepFileName = safeFileName)

        val completedFile = File(cacheDir, safeFileName)
        val partialDir = File(partialRoot, "$safeFileName.parts")

        val activeConnections = CopyOnWriteArraySet<HttpURLConnection>()
        val parentJob = currentCoroutineContext()[Job]
        val cancelHandle = parentJob?.invokeOnCompletion { cause ->
            if (cause != null) {
                disconnectAll(activeConnections)
            }
        }

        try {
            return withContext(Dispatchers.IO) {
                val ioContext = currentCoroutineContext()
                val checkCancelled = { ioContext.ensureActive() }

                // 1. Reuse already-verified completed cache if present on disk
                if (completedFile.isFile && completedFile.length() > 0L && expectedSha256 != null) {
                    onProgress(null, "正在核验已缓存安装包…")
                    val cachedSha = runCatching { sha256HexOfFile(completedFile, checkCancelled) }.getOrNull()
                    checkCancelled()
                    if (cachedSha != null && cachedSha.equals(expectedSha256, ignoreCase = true)) {
                        runCatching { partialDir.deleteRecursively() }
                        onProgress(1f, "已复用本地缓存安装包，准备安装…")
                        return@withContext ResumableDownloadOutcome(
                            file = completedFile,
                            sha256 = cachedSha,
                            totalBytes = completedFile.length(),
                            reusedCompletedCache = true,
                            resumedFromPartial = false,
                            usedParallelRange = false,
                        )
                    }
                    runCatching { completedFile.delete() }
                }

                // 2. Probe remote asset (redirects, Content-Length, Accept-Ranges, ETag)
                onProgress(0f, "正在连接更新源并准备下载 $safeFileName…")
                val probe = probeRemoteAsset(
                    startUrl = downloadUrl,
                    config = config,
                    activeConnections = activeConnections,
                    checkCancelled = checkCancelled,
                )
                if (probe.totalBytes > 0L) {
                    check(probe.totalBytes <= config.maxBytes) { "安装包体积异常，已取消下载" }
                }

                val canUseParallel =
                    probe.acceptRanges &&
                        probe.totalBytes >= config.chunkSizeBytes * 2L &&
                        config.concurrency > 1

                if (canUseParallel) {
                    try {
                        return@withContext downloadParallelChunked(
                            originalUrl = downloadUrl,
                            probe = probe,
                            partialDir = partialDir,
                            completedFile = completedFile,
                            safeFileName = safeFileName,
                            expectedSha256 = expectedSha256,
                            config = config,
                            activeConnections = activeConnections,
                            onProgress = onProgress,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: RangeUnsupportedException) {
                        // Gracefully fall back to single-stream download if server rejects Range mid-way.
                        runCatching { partialDir.deleteRecursively() }
                    }
                }

                downloadSingleStreamResumable(
                    originalUrl = downloadUrl,
                    probe = probe,
                    partialDir = partialDir,
                    completedFile = completedFile,
                    safeFileName = safeFileName,
                    expectedSha256 = expectedSha256,
                    config = config,
                    activeConnections = activeConnections,
                    onProgress = onProgress,
                )
            }
        } finally {
            cancelHandle?.dispose()
            disconnectAll(activeConnections)
        }
    }

    private suspend fun downloadParallelChunked(
        originalUrl: String,
        probe: RemoteAssetProbe,
        partialDir: File,
        completedFile: File,
        safeFileName: String,
        expectedSha256: String?,
        config: ResumableDownloadConfig,
        activeConnections: CopyOnWriteArraySet<HttpURLConnection>,
        onProgress: (fraction: Float?, statusText: String) -> Unit,
    ): ResumableDownloadOutcome {
        val ioContext = currentCoroutineContext()
        val checkCancelled = { ioContext.ensureActive() }
        val totalBytes = probe.totalBytes
        val chunks = planReleaseDownloadChunks(totalBytes, config.chunkSizeBytes)
        check(chunks.isNotEmpty()) { "安装包分片计划异常，请重试" }

        val targetMeta = PartialMeta(
            totalBytes = totalBytes,
            chunkSizeBytes = config.chunkSizeBytes,
            expectedSha256 = expectedSha256.orEmpty(),
            etag = probe.etag.orEmpty(),
        )
        val resumedFromPartial = preparePartialWorkspace(partialDir, targetMeta)

        var preCachedBytes = 0L
        val incompleteChunks = ArrayList<ReleaseByteChunk>(chunks.size)
        for (chunk in chunks) {
            val partFile = chunkPartFile(partialDir, chunk.index)
            val existing = if (partFile.isFile) partFile.length() else 0L
            if (existing > chunk.length) {
                runCatching { partFile.delete() }
                incompleteChunks.add(chunk)
            } else if (existing == chunk.length) {
                preCachedBytes += existing
            } else {
                preCachedBytes += existing
                incompleteChunks.add(chunk)
            }
        }

        val downloadedCounter = AtomicLong(preCachedBytes)
        val rateLock = Any()
        val rateEstimator = TransferRateEstimator()
        val lastProgressEmitNs = AtomicLong(0L)

        fun reportTransferProgress(deltaBytes: Long, force: Boolean = false) {
            val nowNs = System.nanoTime()
            val nowMs = nowNs / 1_000_000L
            val speed = synchronized(rateLock) {
                if (deltaBytes > 0L) {
                    rateEstimator.record(deltaBytes, nowMs)
                } else {
                    rateEstimator.currentBytesPerSecond(nowMs)
                }
            }
            val currentDone = downloadedCounter.get().coerceIn(0L, totalBytes)
            val prevNs = lastProgressEmitNs.get()
            val elapsedMs = (nowNs - prevNs) / 1_000_000L
            if ((force || currentDone == totalBytes || elapsedMs >= config.progressIntervalMs) &&
                (force || lastProgressEmitNs.compareAndSet(prevNs, nowNs))
            ) {
                val frac = (currentDone.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                onProgress(
                    frac,
                    formatDownloadProgressLabel(
                        fileName = safeFileName,
                        downloadedBytes = currentDone,
                        totalBytes = totalBytes,
                        bytesPerSecond = speed,
                    ),
                )
            }
        }

        // Emit immediate progress (shows restored percentage immediately when resuming)
        reportTransferProgress(deltaBytes = 0L, force = true)

        if (incompleteChunks.isNotEmpty()) {
            val directUrlRef = AtomicReference(probe.directUrl)
            val refreshMutex = Mutex()
            val workChannel = Channel<ReleaseByteChunk>(Channel.UNLIMITED)
            for (chunk in incompleteChunks) {
                workChannel.trySend(chunk)
            }
            workChannel.close()

            val workerCount = minOf(config.concurrency, incompleteChunks.size)
            coroutineScope {
                repeat(workerCount) {
                    launch(Dispatchers.IO) {
                        for (chunk in workChannel) {
                            downloadChunkWithRetries(
                                originalUrl = originalUrl,
                                directUrlRef = directUrlRef,
                                refreshMutex = refreshMutex,
                                chunk = chunk,
                                partFile = chunkPartFile(partialDir, chunk.index),
                                totalBytes = totalBytes,
                                config = config,
                                activeConnections = activeConnections,
                                downloadedCounter = downloadedCounter,
                                onBytesAdded = { delta -> reportTransferProgress(deltaBytes = delta) },
                            )
                        }
                    }
                }
            }
        }

        checkCancelled()
        onProgress(1f, "正在校验安装包完整性…")

        val tempTarget = File(completedFile.parentFile, "${completedFile.name}.assembling.tmp")
        val actualSha256 = try {
            assembleChunksAndComputeSha256(
                chunks = chunks,
                partialDir = partialDir,
                outputFile = tempTarget,
                expectedTotalBytes = totalBytes,
                checkCancelled = checkCancelled,
            )
        } catch (ce: CancellationException) {
            runCatching { tempTarget.delete() }
            throw ce
        } catch (e: Exception) {
            runCatching { tempTarget.delete() }
            throw e
        }

        if (expectedSha256 != null && !actualSha256.equals(expectedSha256, ignoreCase = true)) {
            runCatching { tempTarget.delete() }
            runCatching { partialDir.deleteRecursively() }
            error("安装包 SHA-256 校验失败，已清理缓存并终止更新，请重试")
        }

        promoteTempFile(tempTarget, completedFile)
        runCatching { partialDir.deleteRecursively() }

        return ResumableDownloadOutcome(
            file = completedFile,
            sha256 = actualSha256,
            totalBytes = totalBytes,
            reusedCompletedCache = false,
            resumedFromPartial = resumedFromPartial && preCachedBytes > 0L,
            usedParallelRange = true,
        )
    }

    private suspend fun downloadChunkWithRetries(
        originalUrl: String,
        directUrlRef: AtomicReference<String>,
        refreshMutex: Mutex,
        chunk: ReleaseByteChunk,
        partFile: File,
        totalBytes: Long,
        config: ResumableDownloadConfig,
        activeConnections: CopyOnWriteArraySet<HttpURLConnection>,
        downloadedCounter: AtomicLong,
        onBytesAdded: (Long) -> Unit,
    ) {
        val ioContext = currentCoroutineContext()
        val checkCancelled = { ioContext.ensureActive() }
        val maxTotalAttempts = (config.maxRetriesPerChunk * 5).coerceAtLeast(config.maxRetriesPerChunk)
        var noProgressFailures = 0
        var totalAttempts = 0
        var lastError: Exception? = null

        while (totalAttempts < maxTotalAttempts) {
            totalAttempts += 1
            checkCancelled()
            var existing = if (partFile.isFile) partFile.length() else 0L
            if (existing == chunk.length) return
            if (existing > chunk.length) {
                runCatching { partFile.delete() }
                downloadedCounter.addAndGet(-existing)
                existing = 0L
            }

            val reqStart = chunk.start + existing
            val reqEnd = chunk.endInclusive
            val currentUrl = directUrlRef.get()
            var shouldRefreshUrl = false
            var writtenThisAttempt = 0L

            try {
                val (conn, _) = openConnectionFollowingRedirects(
                    startUrl = currentUrl,
                    method = "GET",
                    accept = "application/octet-stream",
                    readTimeoutMs = config.chunkReadTimeoutMs,
                    extraHeaders = mapOf(
                        "Range" to "bytes=$reqStart-$reqEnd",
                        "Accept-Encoding" to "identity",
                        "Connection" to "close",
                    ),
                    config = config,
                    activeConnections = activeConnections,
                    checkCancelled = checkCancelled,
                )
                try {
                    val code = conn.responseCode
                    when {
                        code == HttpURLConnection.HTTP_PARTIAL -> {
                            val rangeHeader = conn.getHeaderField("Content-Range")
                            val parsedRange = parseContentRangeBounds(rangeHeader)
                            if (parsedRange != null) {
                                if (parsedRange.start != reqStart || parsedRange.endInclusive != reqEnd) {
                                    throw RangeUnsupportedException(
                                        "服务端返回了非预期字节区间（$rangeHeader）",
                                    )
                                }
                                if (parsedRange.totalLength != null && parsedRange.totalLength != totalBytes) {
                                    throw NonRetryableDownloadException("安装包内容在下载过程中已变更，请重试")
                                }
                            }
                            val remainingExpected = chunk.length - existing
                            val buf = ByteArray(STREAM_BUFFER_BYTES)
                            conn.inputStream.use { input ->
                                FileOutputStream(partFile, existing > 0L).use { out ->
                                    while (true) {
                                        checkCancelled()
                                        val read = input.read(buf)
                                        if (read <= 0) break
                                        if (writtenThisAttempt + read > remainingExpected) {
                                            throw RangeUnsupportedException("服务端返回的分片超出预期范围")
                                        }
                                        out.write(buf, 0, read)
                                        writtenThisAttempt += read
                                        downloadedCounter.addAndGet(read.toLong())
                                        onBytesAdded(read.toLong())
                                    }
                                }
                            }
                            val newSize = partFile.length()
                            if (newSize == chunk.length) {
                                return
                            }
                            // Premature EOF: keep written bytes and continue from newSize on next attempt
                            lastError = IOException("分片连接提前中断（已收 $newSize/${chunk.length} 字节）")
                        }
                        code == HttpURLConnection.HTTP_OK -> {
                            throw RangeUnsupportedException("更新源未响应分片请求（HTTP 200）")
                        }
                        code == HttpURLConnection.HTTP_UNAUTHORIZED ||
                            code == HttpURLConnection.HTTP_FORBIDDEN ||
                            code == HttpURLConnection.HTTP_GONE -> {
                            shouldRefreshUrl = true
                            lastError = IOException("下载签名链接已失效（HTTP $code），正在刷新重试")
                        }
                        code == 429 || code in 500..599 -> {
                            lastError = IOException("更新源暂时繁忙（HTTP $code）")
                        }
                        else -> {
                            throw NonRetryableDownloadException("下载安装包失败（HTTP $code）")
                        }
                    }
                } finally {
                    activeConnections.remove(conn)
                    conn.disconnect()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: RangeUnsupportedException) {
                throw e
            } catch (e: NonRetryableDownloadException) {
                throw e
            } catch (e: IOException) {
                checkCancelled()
                lastError = e
            }

            if (writtenThisAttempt > 0L) {
                // Forward progress resets the consecutive stall counter so throttled links keep advancing
                noProgressFailures = 0
                if (totalAttempts < maxTotalAttempts) {
                    delay(minOf(config.retryBaseDelayMs / 4L, 150L))
                }
            } else {
                noProgressFailures += 1
                if (noProgressFailures >= config.maxRetriesPerChunk) {
                    break
                }
                if (shouldRefreshUrl || noProgressFailures >= 2) {
                    refreshDirectUrl(
                        originalUrl = originalUrl,
                        failedUrl = currentUrl,
                        directUrlRef = directUrlRef,
                        refreshMutex = refreshMutex,
                        config = config,
                        activeConnections = activeConnections,
                        checkCancelled = checkCancelled,
                    )
                }
                if (totalAttempts < maxTotalAttempts) {
                    delay(computeRetryDelayMs(config.retryBaseDelayMs, noProgressFailures))
                }
            }
        }

        val detail = lastError?.message?.takeIf { it.isNotBlank() } ?: "网络连接超时"
        throw IOException("网络波动导致下载中断，已保留已下载进度，重新点击更新可继续下载（$detail）", lastError)
    }

    private suspend fun downloadSingleStreamResumable(
        originalUrl: String,
        probe: RemoteAssetProbe,
        partialDir: File,
        completedFile: File,
        safeFileName: String,
        expectedSha256: String?,
        config: ResumableDownloadConfig,
        activeConnections: CopyOnWriteArraySet<HttpURLConnection>,
        onProgress: (fraction: Float?, statusText: String) -> Unit,
    ): ResumableDownloadOutcome {
        val ioContext = currentCoroutineContext()
        val checkCancelled = { ioContext.ensureActive() }
        val knownTotal = probe.totalBytes

        val targetMeta = PartialMeta(
            totalBytes = knownTotal,
            chunkSizeBytes = 0L,
            expectedSha256 = expectedSha256.orEmpty(),
            etag = probe.etag.orEmpty(),
        )
        val resumedMeta = if (knownTotal > 0L && probe.acceptRanges) {
            preparePartialWorkspace(partialDir, targetMeta)
        } else {
            runCatching { partialDir.deleteRecursively() }
            partialDir.mkdirs()
            false
        }

        val streamPart = File(partialDir, "stream.part")
        val initialBytes = if (resumedMeta && streamPart.isFile) streamPart.length() else 0L
        var lastError: Exception? = null
        var currentUrl = probe.directUrl

        val rateEstimator = TransferRateEstimator()
        val maxTotalAttempts = (config.maxSingleStreamRetries * 5).coerceAtLeast(config.maxSingleStreamRetries)
        var noProgressFailures = 0
        var totalAttempts = 0

        while (totalAttempts < maxTotalAttempts) {
            totalAttempts += 1
            checkCancelled()
            var existing = if (probe.acceptRanges && knownTotal > 0L && streamPart.isFile) {
                streamPart.length().coerceAtMost(knownTotal)
            } else {
                0L
            }
            if (existing > 0L && existing == knownTotal) {
                lastError = null
                break
            }
            if (existing == 0L && streamPart.exists()) {
                runCatching { streamPart.delete() }
            }

            val headers = buildMap {
                put("Accept-Encoding", "identity")
                put("Connection", "close")
                if (existing > 0L) {
                    put("Range", "bytes=$existing-")
                }
            }
            var writtenThisAttempt = 0L

            try {
                val (conn, resolvedUrl) = openConnectionFollowingRedirects(
                    startUrl = currentUrl,
                    method = "GET",
                    accept = "application/octet-stream",
                    readTimeoutMs = config.singleStreamReadTimeoutMs,
                    extraHeaders = headers,
                    config = config,
                    activeConnections = activeConnections,
                    checkCancelled = checkCancelled,
                )
                currentUrl = resolvedUrl
                try {
                    val code = conn.responseCode
                    if (code == HttpURLConnection.HTTP_UNAUTHORIZED ||
                        code == HttpURLConnection.HTTP_FORBIDDEN ||
                        code == HttpURLConnection.HTTP_GONE
                    ) {
                        currentUrl = originalUrl
                        lastError = IOException("下载签名链接已失效（HTTP $code）")
                    } else if (code == 429 || code in 500..599) {
                        lastError = IOException("更新源暂时繁忙（HTTP $code）")
                    } else if (code !in 200..299) {
                        throw NonRetryableDownloadException("下载安装包失败（HTTP $code）")
                    } else {
                        val isAppend = existing > 0L && code == HttpURLConnection.HTTP_PARTIAL
                        if (!isAppend && existing > 0L) {
                            runCatching { streamPart.delete() }
                            existing = 0L
                        }
                        val contentLen = conn.contentLengthLong
                        val expectedTotal = when {
                            isAppend -> parseContentRangeBounds(conn.getHeaderField("Content-Range"))?.totalLength
                                ?: if (contentLen > 0L) existing + contentLen else knownTotal
                            contentLen > 0L -> contentLen
                            else -> knownTotal
                        }
                        if (expectedTotal > 0L) {
                            check(expectedTotal <= config.maxBytes) { "安装包体积异常，已取消下载" }
                        }

                        var downloaded = existing
                        var lastEmitNs = 0L
                        val buf = ByteArray(STREAM_BUFFER_BYTES)

                        // Emit initial state before blocking on network read
                        val initFrac = if (expectedTotal > 0L) {
                            (downloaded.toFloat() / expectedTotal.toFloat()).coerceIn(0f, 1f)
                        } else {
                            null
                        }
                        onProgress(
                            initFrac,
                            formatDownloadProgressLabel(
                                fileName = safeFileName,
                                downloadedBytes = downloaded,
                                totalBytes = expectedTotal,
                            ),
                        )

                        conn.inputStream.use { input ->
                            FileOutputStream(streamPart, isAppend).use { out ->
                                while (true) {
                                    checkCancelled()
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    downloaded += read
                                    writtenThisAttempt += read
                                    check(downloaded <= config.maxBytes) { "安装包体积超出安全限制，已终止下载" }
                                    out.write(buf, 0, read)
                                    val nowNs = System.nanoTime()
                                    val speed = rateEstimator.record(read.toLong(), nowNs / 1_000_000L)
                                    val elapsedMs = (nowNs - lastEmitNs) / 1_000_000L
                                    if (elapsedMs >= config.progressIntervalMs ||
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
                                                fileName = safeFileName,
                                                downloadedBytes = downloaded,
                                                totalBytes = expectedTotal,
                                                bytesPerSecond = speed,
                                            ),
                                        )
                                    }
                                }
                            }
                        }

                        val actualSize = streamPart.length()
                        if (actualSize <= 0L) {
                            lastError = IOException("下载的安装包内容为空")
                        } else if (expectedTotal > 0L && actualSize != expectedTotal) {
                            lastError = IOException("连接提前中断（已收 $actualSize/$expectedTotal 字节）")
                        } else {
                            // Stream completed cleanly with full expected size!
                            lastError = null
                            break
                        }
                    }
                } finally {
                    activeConnections.remove(conn)
                    conn.disconnect()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: NonRetryableDownloadException) {
                throw e
            } catch (e: IOException) {
                checkCancelled()
                lastError = e
            }

            if (writtenThisAttempt > 0L && probe.acceptRanges) {
                noProgressFailures = 0
                if (totalAttempts < maxTotalAttempts) {
                    delay(minOf(config.retryBaseDelayMs / 4L, 150L))
                }
            } else {
                noProgressFailures += 1
                if (noProgressFailures >= config.maxSingleStreamRetries) {
                    break
                }
                if (noProgressFailures >= 2) {
                    currentUrl = originalUrl
                }
                if (totalAttempts < maxTotalAttempts) {
                    delay(computeRetryDelayMs(config.retryBaseDelayMs, noProgressFailures))
                }
            }
        }

        if (lastError != null) {
            val detail = lastError.message?.takeIf { it.isNotBlank() } ?: "网络连接超时"
            val hint = if (probe.acceptRanges && streamPart.isFile && streamPart.length() > 0L) {
                "网络波动导致下载中断，已保留已下载进度，重新点击更新可继续下载（$detail）"
            } else {
                "下载安装包中断，请稍后重试（$detail）"
            }
            throw IOException(hint, lastError)
        }

        checkCancelled()
        onProgress(1f, "正在校验安装包完整性…")
        val actualSha256 = sha256HexOfFile(streamPart, checkCancelled)
        if (expectedSha256 != null && !actualSha256.equals(expectedSha256, ignoreCase = true)) {
            runCatching { partialDir.deleteRecursively() }
            error("安装包 SHA-256 校验失败，已清理缓存并终止更新，请重试")
        }

        val totalWritten = streamPart.length()
        promoteTempFile(streamPart, completedFile)
        runCatching { partialDir.deleteRecursively() }

        return ResumableDownloadOutcome(
            file = completedFile,
            sha256 = actualSha256,
            totalBytes = totalWritten,
            reusedCompletedCache = false,
            resumedFromPartial = resumedMeta && initialBytes > 0L,
            usedParallelRange = false,
        )
    }

    private fun probeRemoteAsset(
        startUrl: String,
        config: ResumableDownloadConfig,
        activeConnections: CopyOnWriteArraySet<HttpURLConnection>,
        checkCancelled: () -> Unit,
    ): RemoteAssetProbe {
        var directUrl = startUrl
        var contentLength = -1L
        var acceptRanges = false
        var etag: String? = null
        var lastModified: String? = null

        val headAttempt = runCatching {
            val (conn, resolvedUrl) = openConnectionFollowingRedirects(
                startUrl = startUrl,
                method = "HEAD",
                accept = "application/octet-stream",
                readTimeoutMs = config.probeReadTimeoutMs,
                extraHeaders = mapOf("Accept-Encoding" to "identity"),
                config = config,
                activeConnections = activeConnections,
                checkCancelled = checkCancelled,
            )
            try {
                val code = conn.responseCode
                if (code in 200..299) {
                    directUrl = resolvedUrl
                    contentLength = conn.contentLengthLong
                    acceptRanges = conn.getHeaderField("Accept-Ranges")
                        ?.contains("bytes", ignoreCase = true) == true
                    etag = conn.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() }
                    lastModified = conn.getHeaderField("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }
                }
            } finally {
                activeConnections.remove(conn)
                conn.disconnect()
            }
        }
        headAttempt.exceptionOrNull()?.let { err ->
            if (err is CancellationException) throw err
        }

        if (acceptRanges && contentLength > 0L) {
            return RemoteAssetProbe(
                directUrl = directUrl,
                totalBytes = contentLength,
                acceptRanges = true,
                etag = etag,
                lastModified = lastModified,
            )
        }

        // Probe with a 1-byte Range GET when HEAD omitted Accept-Ranges / Content-Length or returned 405
        val rangeAttempt = runCatching {
            val (conn, resolvedUrl) = openConnectionFollowingRedirects(
                startUrl = directUrl,
                method = "GET",
                accept = "application/octet-stream",
                readTimeoutMs = config.probeReadTimeoutMs,
                extraHeaders = mapOf(
                    "Range" to "bytes=0-0",
                    "Accept-Encoding" to "identity",
                    "Connection" to "close",
                ),
                config = config,
                activeConnections = activeConnections,
                checkCancelled = checkCancelled,
            )
            try {
                val code = conn.responseCode
                directUrl = resolvedUrl
                if (etag == null) {
                    etag = conn.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (lastModified == null) {
                    lastModified = conn.getHeaderField("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (code == HttpURLConnection.HTTP_PARTIAL) {
                    acceptRanges = true
                    val bounds = parseContentRangeBounds(conn.getHeaderField("Content-Range"))
                    if (bounds?.totalLength != null && bounds.totalLength > 0L) {
                        contentLength = bounds.totalLength
                    }
                    runCatching { conn.inputStream.use { it.read() } }
                } else if (code in 200..299) {
                    acceptRanges = false
                    if (conn.contentLengthLong > 0L) {
                        contentLength = conn.contentLengthLong
                    }
                }
            } finally {
                activeConnections.remove(conn)
                conn.disconnect()
            }
        }
        rangeAttempt.exceptionOrNull()?.let { err ->
            if (err is CancellationException) throw err
        }

        return RemoteAssetProbe(
            directUrl = directUrl,
            totalBytes = contentLength,
            acceptRanges = acceptRanges,
            etag = etag,
            lastModified = lastModified,
        )
    }

    private suspend fun refreshDirectUrl(
        originalUrl: String,
        failedUrl: String,
        directUrlRef: AtomicReference<String>,
        refreshMutex: Mutex,
        config: ResumableDownloadConfig,
        activeConnections: CopyOnWriteArraySet<HttpURLConnection>,
        checkCancelled: () -> Unit,
    ) {
        refreshMutex.withLock {
            if (directUrlRef.get() != failedUrl) return
            val refreshed = runCatching {
                val (conn, resolvedUrl) = openConnectionFollowingRedirects(
                    startUrl = originalUrl,
                    method = "HEAD",
                    accept = "application/octet-stream",
                    readTimeoutMs = config.probeReadTimeoutMs,
                    extraHeaders = mapOf("Accept-Encoding" to "identity"),
                    config = config,
                    activeConnections = activeConnections,
                    checkCancelled = checkCancelled,
                )
                try {
                    resolvedUrl
                } finally {
                    activeConnections.remove(conn)
                    conn.disconnect()
                }
            }.getOrNull()
            if (!refreshed.isNullOrBlank() && isAllowedUrl(refreshed, config)) {
                directUrlRef.set(refreshed)
            }
        }
    }

    private fun openConnectionFollowingRedirects(
        startUrl: String,
        method: String,
        accept: String,
        readTimeoutMs: Int,
        extraHeaders: Map<String, String>,
        config: ResumableDownloadConfig,
        activeConnections: CopyOnWriteArraySet<HttpURLConnection>,
        checkCancelled: () -> Unit,
    ): Pair<HttpURLConnection, String> {
        var currentUrl = startUrl
        repeat(MAX_REDIRECTS) {
            checkCancelled()
            check(isAllowedUrl(currentUrl, config)) { "仅允许通过受信任的 HTTPS 地址访问更新源" }
            val conn = (URI(currentUrl).toURL().openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = method
                connectTimeout = config.connectTimeoutMs
                readTimeout = readTimeoutMs
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", config.userAgent)
                for ((k, v) in extraHeaders) {
                    setRequestProperty(k, v)
                }
            }
            activeConnections.add(conn)
            val code = try {
                conn.responseCode
            } catch (e: Exception) {
                activeConnections.remove(conn)
                conn.disconnect()
                throw e
            }
            if (code in setOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                activeConnections.remove(conn)
                conn.disconnect()
                check(loc.isNotEmpty()) { "更新源重定向缺少目标地址" }
                val resolved = URI(currentUrl).resolve(loc).toString()
                check(isAllowedUrl(resolved, config)) { "更新源重定向目标不受信任" }
                currentUrl = resolved
            } else {
                return conn to currentUrl
            }
        }
        error("更新源重定向次数过多")
    }

    private fun isAllowedUrl(url: String, config: ResumableDownloadConfig): Boolean {
        val clean = url.trim()
        val schemeOk = clean.startsWith("https://", ignoreCase = true) ||
            (config.allowPlainHttpForTests && clean.startsWith("http://", ignoreCase = true))
        return schemeOk && config.urlValidator(clean)
    }

    private fun preparePartialWorkspace(partialDir: File, targetMeta: PartialMeta): Boolean {
        val metaFile = File(partialDir, META_FILE_NAME)
        val existingMeta = readPartialMeta(metaFile)
        val compatible = existingMeta != null &&
            existingMeta.totalBytes == targetMeta.totalBytes &&
            existingMeta.chunkSizeBytes == targetMeta.chunkSizeBytes &&
            (targetMeta.expectedSha256.isEmpty() ||
                existingMeta.expectedSha256.isEmpty() ||
                existingMeta.expectedSha256.equals(targetMeta.expectedSha256, ignoreCase = true)) &&
            (targetMeta.etag.isEmpty() ||
                existingMeta.etag.isEmpty() ||
                existingMeta.etag == targetMeta.etag)
        if (!compatible) {
            runCatching { partialDir.deleteRecursively() }
        }
        partialDir.mkdirs()
        writePartialMeta(metaFile, targetMeta)
        return compatible
    }

    private fun readPartialMeta(metaFile: File): PartialMeta? {
        if (!metaFile.isFile) return null
        return runCatching {
            val map = HashMap<String, String>()
            metaFile.readLines(Charsets.UTF_8).forEach { line ->
                val idx = line.indexOf('=')
                if (idx > 0) {
                    map[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
                }
            }
            val total = map["totalBytes"]?.toLongOrNull() ?: return null
            val chunkSize = map["chunkSizeBytes"]?.toLongOrNull() ?: return null
            PartialMeta(
                totalBytes = total,
                chunkSizeBytes = chunkSize,
                expectedSha256 = map["expectedSha256"].orEmpty(),
                etag = map["etag"].orEmpty(),
            )
        }.getOrNull()
    }

    private fun writePartialMeta(metaFile: File, meta: PartialMeta) {
        val body = buildString {
            appendLine("totalBytes=${meta.totalBytes}")
            appendLine("chunkSizeBytes=${meta.chunkSizeBytes}")
            appendLine("expectedSha256=${meta.expectedSha256}")
            appendLine("etag=${meta.etag}")
        }
        metaFile.writeText(body, Charsets.UTF_8)
    }

    private fun chunkPartFile(partialDir: File, index: Int): File =
        File(partialDir, "chunk-${index.toString().padStart(4, '0')}.part")

    private fun assembleChunksAndComputeSha256(
        chunks: List<ReleaseByteChunk>,
        partialDir: File,
        outputFile: File,
        expectedTotalBytes: Long,
        checkCancelled: () -> Unit,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var totalWritten = 0L
        FileOutputStream(outputFile).use { out ->
            for (chunk in chunks) {
                checkCancelled()
                val partFile = chunkPartFile(partialDir, chunk.index)
                check(partFile.isFile && partFile.length() == chunk.length) {
                    "安装包分片 ${chunk.index} 不完整，请重试"
                }
                FileInputStream(partFile).use { input ->
                    while (true) {
                        checkCancelled()
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        totalWritten += read
                    }
                }
            }
        }
        check(totalWritten == expectedTotalBytes) {
            "整合后的安装包体积不匹配（预期 $expectedTotalBytes，实际 $totalWritten）"
        }
        return digestBytesToHex(digest.digest())
    }

    private fun promoteTempFile(tempFile: File, finalFile: File) {
        if (finalFile.exists()) {
            runCatching { finalFile.delete() }
        }
        if (!tempFile.renameTo(finalFile)) {
            tempFile.copyTo(finalFile, overwrite = true)
            runCatching { tempFile.delete() }
        }
    }

    private fun computeRetryDelayMs(baseDelayMs: Long, attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 4)
        return (baseDelayMs * (1L shl shift)).coerceAtMost(4_000L)
    }

    private fun disconnectAll(connections: CopyOnWriteArraySet<HttpURLConnection>) {
        val snapshot = connections.toList()
        connections.clear()
        for (conn in snapshot) {
            runCatching { conn.disconnect() }
        }
    }

    private fun digestBytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { byte ->
            val v = byte.toInt() and 0xff
            val hi = "0123456789abcdef"[v ushr 4]
            val lo = "0123456789abcdef"[v and 0x0f]
            "$hi$lo"
        }
}
