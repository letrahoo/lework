package dev.lework.platform

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class DesktopTsnetDaemonTest {

    private fun createExecutableStub(file: File): File {
        file.parentFile?.mkdirs()
        file.writeText("#!/bin/sh\nexit 0\n")
        file.setExecutable(true, false)
        return file
    }

    @Test
    fun `resolveBinary honors env override then bundled app resources then repo and user bin fallbacks`() {
        val root = Files.createTempDirectory("desktop-tsnet-resolve-").toFile()
        try {
            val envBin = createExecutableStub(File(root, "env/custom-tsnet"))
            val appResDir = File(root, "app/Contents/app/resources")
            val bundledBin = createExecutableStub(File(appResDir, "lework-tsnet"))
            val repoRoot = File(root, "repo")
            val repoBin = createExecutableStub(File(repoRoot, "tsnet-bridge/bin/lework-tsnet"))
            val repoAppDir = File(repoRoot, "app").apply { mkdirs() }
            val userHome = File(root, "home")
            val userBin = createExecutableStub(File(userHome, ".lework/bin/lework-tsnet"))
            val sysDir = File(root, "homebrew/bin")
            val sysBin = createExecutableStub(File(sysDir, "lework-tsnet"))

            // 1. Env override wins over everything
            assertEquals(
                envBin.canonicalPath,
                DesktopTsnetDaemon.resolveBinary(
                    envBin = envBin.absolutePath,
                    appResourcesDir = appResDir.absolutePath,
                    userDir = repoAppDir,
                    userHome = userHome,
                    systemBinDirs = listOf(sysDir),
                )?.canonicalPath,
            )

            // 2. Bundled appResourcesDir/lework-tsnet wins over repo & user/system fallbacks
            assertEquals(
                bundledBin.canonicalPath,
                DesktopTsnetDaemon.resolveBinary(
                    envBin = null,
                    appResourcesDir = appResDir.absolutePath,
                    userDir = repoAppDir,
                    userHome = userHome,
                    systemBinDirs = listOf(sysDir),
                )?.canonicalPath,
            )

            // 3. Repo parent tsnet-bridge/bin/lework-tsnet works when running from ./app without appResourcesDir
            assertEquals(
                repoBin.canonicalPath,
                DesktopTsnetDaemon.resolveBinary(
                    envBin = null,
                    appResourcesDir = null,
                    userDir = repoAppDir,
                    userHome = userHome,
                    systemBinDirs = listOf(sysDir),
                )?.canonicalPath,
            )

            // 4. ~/.lework/bin/lework-tsnet works when outside repo
            val outsideDir = File(root, "outside").apply { mkdirs() }
            assertEquals(
                userBin.canonicalPath,
                DesktopTsnetDaemon.resolveBinary(
                    envBin = null,
                    appResourcesDir = null,
                    userDir = outsideDir,
                    userHome = userHome,
                    systemBinDirs = listOf(sysDir),
                )?.canonicalPath,
            )

            // 5. System PATH fallback works when ~/.lework/bin is absent
            userBin.delete()
            assertEquals(
                sysBin.canonicalPath,
                DesktopTsnetDaemon.resolveBinary(
                    envBin = null,
                    appResourcesDir = null,
                    userDir = outsideDir,
                    userHome = userHome,
                    systemBinDirs = listOf(sysDir),
                )?.canonicalPath,
            )

            // 6. Returns null when nothing exists
            sysBin.delete()
            assertNull(
                DesktopTsnetDaemon.resolveBinary(
                    envBin = null,
                    appResourcesDir = null,
                    userDir = outsideDir,
                    userHome = userHome,
                    systemBinDirs = listOf(sysDir),
                ),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `resolveBinary restores executable bit on bundled app resources binary if stripped`() {
        val root = Files.createTempDirectory("desktop-tsnet-chmod-").toFile()
        try {
            val appResDir = File(root, "Lework.app/Contents/app/resources").apply { mkdirs() }
            val bundledBin = File(appResDir, "lework-tsnet").apply {
                writeText("#!/bin/sh\nexit 0\n")
                setExecutable(false, false)
            }
            assertFalse(bundledBin.canExecute())

            val resolved = DesktopTsnetDaemon.resolveBinary(
                envBin = null,
                appResourcesDir = appResDir.absolutePath,
                userDir = root,
                userHome = root,
                systemBinDirs = emptyList(),
            )
            assertNotNull(resolved)
            assertEquals(bundledBin.canonicalPath, resolved.canonicalPath)
            assertTrue(resolved.canExecute())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `resolveBinary materializes executable copy when bundled binary is in read-only dir without execute bit`() {
        val root = Files.createTempDirectory("desktop-tsnet-ro-").toFile()
        val roResDir = File(root, "readonly/Lework.app/Contents/app/resources").apply { mkdirs() }
        val bundledBin = File(roResDir, "lework-tsnet").apply {
            writeText("#!/bin/sh\necho v1\n")
            setExecutable(false, false)
        }
        val cacheDir = File(root, "desktop-state/bin")
        try {
            // Make both file and directory read-only so in-place chmod fails when non-root,
            // and verify extraction to cacheDir succeeds and refreshes on content changes.
            bundledBin.setWritable(false, false)
            roResDir.setWritable(false, false)

            val resolved = DesktopTsnetDaemon.resolveBinary(
                envBin = null,
                appResourcesDir = roResDir.absolutePath,
                userDir = root,
                userHome = root,
                systemBinDirs = emptyList(),
                extractedBinDir = cacheDir,
            )
            assertNotNull(resolved)
            assertTrue(resolved.canExecute())
            assertTrue(resolved.readText().contains("echo v1"))

            // Upgrade bundled binary content and verify cache invalidates by SHA-256
            roResDir.setWritable(true, false)
            bundledBin.setWritable(true, false)
            bundledBin.writeText("#!/bin/sh\necho v2-upgraded\n")
            bundledBin.setExecutable(false, false)
            bundledBin.setWritable(false, false)
            roResDir.setWritable(false, false)

            val refreshed = DesktopTsnetDaemon.resolveBinary(
                envBin = null,
                appResourcesDir = roResDir.absolutePath,
                userDir = root,
                userHome = root,
                systemBinDirs = emptyList(),
                extractedBinDir = cacheDir,
            )
            assertNotNull(refreshed)
            assertTrue(refreshed.canExecute())
            assertTrue(refreshed.readText().contains("echo v2-upgraded"))
        } finally {
            roResDir.setWritable(true, false)
            bundledBin.setWritable(true, false)
            root.deleteRecursively()
        }
    }

    @Test
    fun `live embedded lework-tsnet binary starts in client-only mode and responds to status when present`() = runBlocking {
        val userDir = File(System.getProperty("user.dir"))
        val repoBinary = listOfNotNull(
            File(userDir, "tsnet-bridge/bin/lework-tsnet"),
            userDir.parentFile?.let { File(it, "tsnet-bridge/bin/lework-tsnet") },
            userDir.parentFile?.parentFile?.let { File(it, "tsnet-bridge/bin/lework-tsnet") },
        ).firstOrNull { it.isFile && it.canExecute() } ?: return@runBlocking

        val isolatedStateDir = Files.createTempDirectory("desktop-tsnet-live-").toFile()
        try {
            val started = DesktopTsnetDaemon.ensureStarted(
                controlUrl = null,
                customBinary = repoBinary,
                customStateDir = isolatedStateDir,
            )
            assertTrue(started, "Expected lework-tsnet --client-only to start and report ready controlPort")

            val status = DesktopTsnetDaemon.callControl("/v1/status")
            assertTrue(status.available)
            assertTrue(
                status.backendState.isNotBlank() && status.backendState != "Error" && status.backendState != "Unavailable",
                "Expected healthy backendState from live tsnet daemon, got: $status",
            )
        } finally {
            DesktopTsnetDaemon.stopAndPurgeState(customStateDir = isolatedStateDir)
            assertFalse(isolatedStateDir.exists(), "stopAndPurgeState should delete the isolated state directory")
        }
    }
}
