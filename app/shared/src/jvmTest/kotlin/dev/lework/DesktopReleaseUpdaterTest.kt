package dev.lework

import com.sun.net.httpserver.HttpServer
import dev.lework.platform.DesktopReleaseUpdater
import dev.lework.platform.ResumableDownloadConfig
import dev.lework.platform.ResumableReleaseDownloader
import dev.lework.store.ContentRangeBounds
import dev.lework.store.ReleaseByteChunk
import dev.lework.store.TransferRateEstimator
import dev.lework.store.formatDownloadProgressLabel
import dev.lework.store.formatTransferSpeed
import dev.lework.store.parseContentRangeBounds
import dev.lework.store.planReleaseDownloadChunks
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class DesktopReleaseUpdaterTest {

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { b ->
            val v = b.toInt() and 0xff
            "${"0123456789abcdef"[v ushr 4]}${"0123456789abcdef"[v and 0x0f]}"
        }

    private fun createTempBaseDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile()

    private fun testConfig(
        chunkSizeBytes: Long = 32 * 1024L,
        concurrency: Int = 4,
        maxRetries: Int = 5,
        urlValidator: (String) -> Boolean = { it.startsWith("http://127.0.0.1:") },
    ): ResumableDownloadConfig = ResumableDownloadConfig(
        userAgent = "Lework-Test/1.0",
        maxBytes = 32L * 1024L * 1024L,
        concurrency = concurrency,
        chunkSizeBytes = chunkSizeBytes,
        connectTimeoutMs = 5_000,
        probeReadTimeoutMs = 5_000,
        chunkReadTimeoutMs = 5_000,
        singleStreamReadTimeoutMs = 5_000,
        maxRetriesPerChunk = maxRetries,
        maxSingleStreamRetries = maxRetries,
        retryBaseDelayMs = 25L,
        progressIntervalMs = 0L,
        urlValidator = urlValidator,
        allowPlainHttpForTests = true,
    )

    @Test
    fun chunkPlanningRangeParsingAndProgressFormattingWorkDeterministically() {
        assertEquals(emptyList(), planReleaseDownloadChunks(0L, 1024L))
        assertEquals(emptyList(), planReleaseDownloadChunks(1024L, 0L))
        assertEquals(
            listOf(
                ReleaseByteChunk(0, 0L, 99L),
                ReleaseByteChunk(1, 100L, 199L),
                ReleaseByteChunk(2, 200L, 249L),
            ),
            planReleaseDownloadChunks(250L, 100L),
        )

        assertEquals(
            ContentRangeBounds(0L, 1023L, 4096L),
            parseContentRangeBounds("bytes 0-1023/4096"),
        )
        assertEquals(
            ContentRangeBounds(512L, 1023L, null),
            parseContentRangeBounds("BYTES 512-1023/*"),
        )
        assertNull(parseContentRangeBounds("bytes 100-50/4096"))
        assertNull(parseContentRangeBounds("bytes 0-4096/4096"))
        assertNull(parseContentRangeBounds("invalid"))

        assertNull(formatTransferSpeed(0L))
        assertEquals("1 KB/s", formatTransferSpeed(512L))
        assertEquals("512 KB/s", formatTransferSpeed(512L * 1024L))
        assertEquals("3.5 MB/s", formatTransferSpeed((3.5 * 1024 * 1024).toLong()))

        val label = formatDownloadProgressLabel(
            fileName = "Lework-v0.10.19-macos-arm64.dmg",
            downloadedBytes = 64L * 1024L * 1024L,
            totalBytes = 128L * 1024L * 1024L,
            bytesPerSecond = (3.2 * 1024 * 1024).toLong(),
        )
        assertEquals(
            "正在下载 Lework-v0.10.19-macos-arm64.dmg (50% · 64.0 / 128.0 MB · 3.2 MB/s)…",
            label,
        )

        val unknownTotalLabel = formatDownloadProgressLabel(
            fileName = "Lework.dmg",
            downloadedBytes = 10L * 1024L * 1024L,
            totalBytes = -1L,
            bytesPerSecond = 256L * 1024L,
        )
        assertEquals("正在下载 Lework.dmg (10.0 MB · 256 KB/s)…", unknownTotalLabel)

        val estimator = TransferRateEstimator(windowMs = 3_000L, minElapsedMs = 250L)
        assertEquals(0L, estimator.currentBytesPerSecond(1_000L))
        // 1 MiB over 1s -> 1 MiB/s
        estimator.record(512L * 1024L, 1_000L)
        val rateAt2s = estimator.record(512L * 1024L, 2_000L)
        assertEquals(1024L * 1024L, rateAt2s)
        // After > 3s idle window prunes all samples
        assertEquals(0L, estimator.currentBytesPerSecond(6_000L))

        assertEquals("Lework-v0.10.19-macos-arm64.dmg", DesktopReleaseUpdater.sanitizeDmgFileName("Lework-v0.10.19-macos-arm64.dmg"))
        assertEquals("evil.dmg", DesktopReleaseUpdater.sanitizeDmgFileName("../../etc/evil.dmg"))
        assertEquals("Lework-update.dmg", DesktopReleaseUpdater.sanitizeDmgFileName("..."))
    }

    @Test
    fun parallelRangeDownloadFollowsRedirectsVerifiesSha256AndReusesCache() = runBlocking {
        val payload = Random(42).nextBytes(200 * 1024 + 777) // ~200 KiB -> 7 chunks at 32 KiB
        val expectedSha = sha256Hex(payload)
        val rangeRequests = AtomicInteger(0)
        val totalRequests = AtomicInteger(0)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newFixedThreadPool(8)
        server.createContext("/releases/download/v1.0.0/Lework.dmg") { ex ->
            totalRequests.incrementAndGet()
            ex.responseHeaders.add("Location", "/cdn/blob-v1")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/cdn/blob-v1") { ex ->
            totalRequests.incrementAndGet()
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("ETag", "\"etag-v1\"")
            if (ex.requestMethod == "HEAD") {
                ex.responseHeaders.add("Content-Length", payload.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
                return@createContext
            }
            val range = ex.requestHeaders.getFirst("Range")
            val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range.orEmpty())
            if (match != null) {
                rangeRequests.incrementAndGet()
                val start = match.groupValues[1].toInt()
                val end = match.groupValues[2].toInt().coerceAtMost(payload.lastIndex)
                val slice = payload.copyOfRange(start, end + 1)
                ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
            } else {
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            ex.close()
        }
        server.start()
        val baseDir = createTempBaseDir("lework-dl-parallel-")
        try {
            // Seed an older version artifact to confirm obsolete cache cleanup works
            val staleCache = File(baseDir, "cache/Lework-v0.10.14.dmg").apply {
                parentFile.mkdirs()
                writeText("stale")
            }
            val stalePartial = File(baseDir, "partial/Lework-v0.10.14.dmg.parts/chunk-0000.part").apply {
                parentFile.mkdirs()
                writeText("stale-part")
            }

            val progressLogs = CopyOnWriteArrayList<String>()
            val url = "http://127.0.0.1:${server.address.port}/releases/download/v1.0.0/Lework.dmg"
            val outcome = ResumableReleaseDownloader.downloadVerifiedFile(
                downloadUrl = url,
                baseDir = baseDir,
                safeFileName = "Lework-v1.0.0.dmg",
                expectedSha256 = expectedSha,
                config = testConfig(chunkSizeBytes = 32 * 1024L, concurrency = 4),
            ) { _, status ->
                progressLogs.add(status)
            }

            assertTrue(outcome.usedParallelRange)
            assertFalse(outcome.reusedCompletedCache)
            assertFalse(outcome.resumedFromPartial)
            assertEquals(expectedSha, outcome.sha256)
            assertEquals(payload.size.toLong(), outcome.totalBytes)
            assertContentEquals(payload, outcome.file.readBytes())
            assertTrue(rangeRequests.get() >= 7, "Expected >=7 Range chunk requests, got ${rangeRequests.get()}")
            assertTrue(progressLogs.any { it.contains("正在下载 Lework-v1.0.0.dmg") && it.contains("%") })
            assertFalse(staleCache.exists(), "Stale DMG cache should be cleaned up")
            assertFalse(stalePartial.parentFile.exists(), "Stale partial dir should be cleaned up")

            // Second invocation with same SHA-256 reuses verified cache with zero network requests!
            val reqsBeforeCacheHit = totalRequests.get()
            val cachedOutcome = ResumableReleaseDownloader.downloadVerifiedFile(
                downloadUrl = url,
                baseDir = baseDir,
                safeFileName = "Lework-v1.0.0.dmg",
                expectedSha256 = expectedSha,
                config = testConfig(chunkSizeBytes = 32 * 1024L, concurrency = 4),
            ) { _, _ -> }

            assertTrue(cachedOutcome.reusedCompletedCache)
            assertEquals(expectedSha, cachedOutcome.sha256)
            assertEquals(reqsBeforeCacheHit, totalRequests.get(), "Cache hit must issue 0 network requests")
        } finally {
            server.stop(0)
            baseDir.deleteRecursively()
        }
    }

    @Test
    fun prematureEofMidChunkResumesRemainingBytesInsteadOfFalseSha256Failure() = runBlocking {
        val payload = Random(99).nextBytes(128 * 1024) // 4 chunks x 32 KiB
        val expectedSha = sha256Hex(payload)
        val chunk1Hits = AtomicInteger(0)
        val seenRangeStarts = CopyOnWriteArrayList<Int>()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newFixedThreadPool(8)
        server.createContext("/asset.dmg") { ex ->
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            if (ex.requestMethod == "HEAD") {
                ex.responseHeaders.add("Content-Length", payload.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
                return@createContext
            }
            val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(ex.requestHeaders.getFirst("Range").orEmpty())
            val start = match?.groupValues?.get(1)?.toInt() ?: 0
            val end = (match?.groupValues?.get(2)?.toInt() ?: payload.lastIndex).coerceAtMost(payload.lastIndex)
            seenRangeStarts.add(start)
            val fullSlice = payload.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            // Deliberately truncate chunk 1 (bytes 32768..65535) twice to simulate proxy drop!
            if (start in 32768..65535 && chunk1Hits.incrementAndGet() <= 2) {
                val partialLen = minOf(8 * 1024, fullSlice.size)
                ex.sendResponseHeaders(206, fullSlice.size.toLong())
                ex.responseBody.write(fullSlice, 0, partialLen)
                ex.responseBody.flush()
                ex.close() // Premature EOF before Content-Length completes
                return@createContext
            }
            ex.sendResponseHeaders(206, fullSlice.size.toLong())
            ex.responseBody.use { it.write(fullSlice) }
            ex.close()
        }
        server.start()
        val baseDir = createTempBaseDir("lework-dl-eof-")
        try {
            val url = "http://127.0.0.1:${server.address.port}/asset.dmg"
            val outcome = ResumableReleaseDownloader.downloadVerifiedFile(
                downloadUrl = url,
                baseDir = baseDir,
                safeFileName = "Lework-eof.dmg",
                expectedSha256 = expectedSha,
                config = testConfig(chunkSizeBytes = 32 * 1024L, concurrency = 4, maxRetries = 4),
            ) { _, _ -> }

            assertEquals(expectedSha, outcome.sha256)
            assertContentEquals(payload, outcome.file.readBytes())
            assertTrue(
                seenRangeStarts.contains(32768 + 8 * 1024),
                "Expected chunk 1 to resume from byte offset ${32768 + 8 * 1024}, seen=$seenRangeStarts",
            )
            assertTrue(
                seenRangeStarts.contains(32768 + 16 * 1024),
                "Expected second resume from byte offset ${32768 + 16 * 1024}, seen=$seenRangeStarts",
            )
        } finally {
            server.stop(0)
            baseDir.deleteRecursively()
        }
    }

    @Test
    fun interruptedDownloadPreservesPartialChunksAndResumesAcrossInvocations() = runBlocking {
        val payload = Random(123).nextBytes(128 * 1024) // 4 chunks x 32 KiB
        val expectedSha = sha256Hex(payload)
        val failChunk3 = AtomicBoolean(true)
        val requestedOffsetsSecondRun = CopyOnWriteArrayList<Int>()
        val isSecondRun = AtomicBoolean(false)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newFixedThreadPool(8)
        server.createContext("/resume.dmg") { ex ->
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("ETag", "\"etag-resume\"")
            if (ex.requestMethod == "HEAD") {
                ex.responseHeaders.add("Content-Length", payload.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
                return@createContext
            }
            val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(ex.requestHeaders.getFirst("Range").orEmpty())
            val start = match?.groupValues?.get(1)?.toInt() ?: 0
            val end = (match?.groupValues?.get(2)?.toInt() ?: payload.lastIndex).coerceAtMost(payload.lastIndex)
            if (isSecondRun.get()) {
                requestedOffsetsSecondRun.add(start)
            }
            if (failChunk3.get() && start >= 96 * 1024) {
                ex.sendResponseHeaders(503, -1)
                ex.close()
                return@createContext
            }
            val slice = payload.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
            ex.close()
        }
        server.start()
        val baseDir = createTempBaseDir("lework-dl-resume-")
        try {
            val url = "http://127.0.0.1:${server.address.port}/resume.dmg"
            // First attempt fails on chunk 3, leaving chunks 0..2 preserved on disk
            assertFailsWith<Exception> {
                ResumableReleaseDownloader.downloadVerifiedFile(
                    downloadUrl = url,
                    baseDir = baseDir,
                    safeFileName = "Lework-resume.dmg",
                    expectedSha256 = expectedSha,
                    config = testConfig(chunkSizeBytes = 32 * 1024L, concurrency = 4, maxRetries = 2),
                ) { _, _ -> }
            }

            // Second attempt succeeds and only fetches the missing chunk(s)
            failChunk3.set(false)
            isSecondRun.set(true)
            val outcome = ResumableReleaseDownloader.downloadVerifiedFile(
                downloadUrl = url,
                baseDir = baseDir,
                safeFileName = "Lework-resume.dmg",
                expectedSha256 = expectedSha,
                config = testConfig(chunkSizeBytes = 32 * 1024L, concurrency = 4, maxRetries = 3),
            ) { _, _ -> }

            assertTrue(outcome.resumedFromPartial, "Expected second attempt to resume from preserved partial chunks")
            assertEquals(expectedSha, outcome.sha256)
            assertContentEquals(payload, outcome.file.readBytes())
            assertTrue(
                requestedOffsetsSecondRun.size < 4,
                "Expected completed chunks to be skipped on resume, requested=$requestedOffsetsSecondRun",
            )
        } finally {
            server.stop(0)
            baseDir.deleteRecursively()
        }
    }

    @Test
    fun fallsBackToSingleStreamAndRetriesPrematureEofWhenServerDoesNotSupportRanges() = runBlocking {
        val payload = Random(77).nextBytes(96 * 1024)
        val expectedSha = sha256Hex(payload)
        val getAttempts = AtomicInteger(0)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newFixedThreadPool(4)
        server.createContext("/no-range.dmg") { ex ->
            if (ex.requestMethod == "HEAD") {
                ex.responseHeaders.add("Content-Length", payload.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
                return@createContext
            }
            val attempt = getAttempts.incrementAndGet()
            // Ignore Range header: always return 200 OK
            ex.sendResponseHeaders(200, payload.size.toLong())
            if (attempt == 1) {
                // First GET is the 1-byte Range probe; server replies 200 (handled by probe)
                ex.responseBody.use { it.write(payload, 0, 1024) }
            } else if (attempt == 2) {
                // First real download attempt truncates halfway -> must NOT pass to SHA-256!
                ex.responseBody.write(payload, 0, payload.size / 2)
                ex.responseBody.flush()
            } else {
                ex.responseBody.use { it.write(payload) }
            }
            ex.close()
        }
        server.start()
        val baseDir = createTempBaseDir("lework-dl-single-")
        try {
            val url = "http://127.0.0.1:${server.address.port}/no-range.dmg"
            val outcome = ResumableReleaseDownloader.downloadVerifiedFile(
                downloadUrl = url,
                baseDir = baseDir,
                safeFileName = "Lework-single.dmg",
                expectedSha256 = expectedSha,
                config = testConfig(chunkSizeBytes = 32 * 1024L, concurrency = 4, maxRetries = 4),
            ) { _, _ -> }

            assertFalse(outcome.usedParallelRange)
            assertEquals(expectedSha, outcome.sha256)
            assertContentEquals(payload, outcome.file.readBytes())
            assertTrue(getAttempts.get() >= 3, "Expected single-stream retry after premature EOF")
        } finally {
            server.stop(0)
            baseDir.deleteRecursively()
        }
    }

    @Test
    fun refreshesExpiredSignedUrlOnHttp403AndWipesPoisonedCacheOnSha256Mismatch() = runBlocking {
        val payload = Random(2026).nextBytes(128 * 1024)
        val expectedSha = sha256Hex(payload)
        val redirectGeneration = AtomicInteger(0)
        val oldTokenExpired = AtomicBoolean(false)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newFixedThreadPool(8)
        server.createContext("/entry.dmg") { ex ->
            val gen = redirectGeneration.incrementAndGet()
            val target = if (gen == 1) "/signed-expired" else "/signed-fresh"
            ex.responseHeaders.add("Location", target)
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/signed-expired") { ex ->
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            if (ex.requestMethod == "HEAD") {
                ex.responseHeaders.add("Content-Length", payload.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
                return@createContext
            }
            // Expire immediately on GET to verify automatic redirect refresh!
            oldTokenExpired.set(true)
            ex.sendResponseHeaders(403, -1)
            ex.close()
        }
        server.createContext("/signed-fresh") { ex ->
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            if (ex.requestMethod == "HEAD") {
                ex.responseHeaders.add("Content-Length", payload.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
                return@createContext
            }
            val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(ex.requestHeaders.getFirst("Range").orEmpty())
            val start = match?.groupValues?.get(1)?.toInt() ?: 0
            val end = (match?.groupValues?.get(2)?.toInt() ?: payload.lastIndex).coerceAtMost(payload.lastIndex)
            val slice = payload.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
            ex.close()
        }
        server.start()
        val baseDir = createTempBaseDir("lework-dl-refresh-")
        try {
            val url = "http://127.0.0.1:${server.address.port}/entry.dmg"
            val outcome = ResumableReleaseDownloader.downloadVerifiedFile(
                downloadUrl = url,
                baseDir = baseDir,
                safeFileName = "Lework-refresh.dmg",
                expectedSha256 = expectedSha,
                config = testConfig(chunkSizeBytes = 32 * 1024L, concurrency = 4, maxRetries = 4),
            ) { _, _ -> }

            assertTrue(oldTokenExpired.get(), "Expected initial signed URL to return 403 and trigger refresh")
            assertEquals(expectedSha, outcome.sha256)
            assertContentEquals(payload, outcome.file.readBytes())

            // Now verify SHA-256 mismatch rejects AND wipes partial cache
            val badSha = "0".repeat(64)
            val err = assertFailsWith<IllegalStateException> {
                ResumableReleaseDownloader.downloadVerifiedFile(
                    downloadUrl = url,
                    baseDir = baseDir,
                    safeFileName = "Lework-badsha.dmg",
                    expectedSha256 = badSha,
                    config = testConfig(chunkSizeBytes = 32 * 1024L, concurrency = 4, maxRetries = 2),
                ) { _, _ -> }
            }
            assertTrue(err.message.orEmpty().contains("SHA-256"))
            assertFalse(File(baseDir, "cache/Lework-badsha.dmg").exists())
            assertFalse(File(baseDir, "partial/Lework-badsha.dmg.parts").exists())
        } finally {
            server.stop(0)
            baseDir.deleteRecursively()
        }
    }

    @Test
    fun rejectsUntrustedRedirectTargets() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/evil-redirect.dmg") { ex ->
            ex.responseHeaders.add("Location", "https://evil.example/malware.dmg")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.start()
        val baseDir = createTempBaseDir("lework-dl-untrusted-")
        try {
            val url = "http://127.0.0.1:${server.address.port}/evil-redirect.dmg"
            val err = assertFailsWith<Exception> {
                ResumableReleaseDownloader.downloadVerifiedFile(
                    downloadUrl = url,
                    baseDir = baseDir,
                    safeFileName = "Lework-untrusted.dmg",
                    expectedSha256 = null,
                    config = testConfig(maxRetries = 1),
                ) { _, _ -> }
            }
            assertTrue(
                err.message.orEmpty().contains("不受信任"),
                "Expected untrusted redirect rejection, got: ${err.message}",
            )
        } finally {
            server.stop(0)
            baseDir.deleteRecursively()
        }
    }
}
