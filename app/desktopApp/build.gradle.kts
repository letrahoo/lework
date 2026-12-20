import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import org.gradle.internal.jvm.Jvm
import org.gradle.internal.os.OperatingSystem
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

val repoRootDir = rootDir.parentFile
val macosNativeResourcesDir = layout.buildDirectory.dir("generated/macosNative")
val macosHotkeySource = layout.projectDirectory.file("src/native/macos/LeworkMacHotkey.m")
val macosHotkeyOutput = macosNativeResourcesDir.map { it.file("native/macos/libLeworkMacHotkey.dylib") }
val macosNotificationSource = layout.projectDirectory.file("src/native/macos/LeworkMacNotification.m")
val macosNotificationOutput = macosNativeResourcesDir.map { it.file("native/macos/libLeworkMacNotification.dylib") }

val desktopAppResourcesRootDir = layout.buildDirectory.dir("generated/desktopAppResources")
val repoTsnetBinary = File(repoRootDir, "tsnet-bridge/bin/lework-tsnet")
val stagedMacosTsnetBinary = desktopAppResourcesRootDir.map { it.file("macos/lework-tsnet") }
val skipDesktopTsnet = (
    (findProperty("leworkSkipDesktopTsnet") as String?)
        ?: System.getenv("LEWORK_SKIP_DESKTOP_TSNET")
    )?.trim()?.equals("true", ignoreCase = true) == true
val desktopVariant = (
    (findProperty("leworkDesktopVariant") as String?)
        ?: System.getenv("LEWORK_DESKTOP_VARIANT")
    )?.trim()?.lowercase().orEmpty()
val isDevDesktopVariant = desktopVariant == "dev" || desktopVariant == "beta"
val desktopPackageName = if (isDevDesktopVariant) "Lework Dev" else "Lework"
val desktopBundleId = if (isDevDesktopVariant) "com.letra.lework.desktop.dev" else "com.letra.lework.desktop"

val compileMacosHotkeyBridge by tasks.registering(Exec::class) {
    group = "build"
    description = "Compiles the macOS Carbon global hotkey & AppKit JNI bridge into a bundled dylib."
    onlyIf { OperatingSystem.current().isMacOsX }
    inputs.file(macosHotkeySource)
    outputs.file(macosHotkeyOutput)
    doFirst {
        val outputFile = macosHotkeyOutput.get().asFile
        outputFile.parentFile.mkdirs()
        val javaHome = Jvm.current().javaHome
        val jniInclude = File(javaHome, "include")
        val jniDarwinInclude = File(jniInclude, "darwin")
        commandLine(
            "clang",
            "-shared",
            "-fobjc-arc",
            "-O2",
            "-Wall",
            "-Wextra",
            "-Werror",
            "-Wno-deprecated-declarations",
            "-I${jniInclude.absolutePath}",
            "-I${jniDarwinInclude.absolutePath}",
            "-framework",
            "Carbon",
            "-framework",
            "Cocoa",
            "-o",
            outputFile.absolutePath,
            macosHotkeySource.asFile.absolutePath,
        )
    }
}

val compileMacosNotificationBridge by tasks.registering(Exec::class) {
    group = "build"
    description = "Compiles the macOS UserNotifications JNI bridge into a bundled dylib."
    onlyIf { OperatingSystem.current().isMacOsX }
    inputs.file(macosNotificationSource)
    outputs.file(macosNotificationOutput)
    doFirst {
        val outputFile = macosNotificationOutput.get().asFile
        outputFile.parentFile.mkdirs()
        val javaHome = Jvm.current().javaHome
        val jniInclude = File(javaHome, "include")
        val jniDarwinInclude = File(jniInclude, "darwin")
        commandLine(
            "clang",
            "-shared",
            "-fobjc-arc",
            "-O2",
            "-Wall",
            "-Wextra",
            "-Werror",
            "-Wno-deprecated-declarations",
            "-I${jniInclude.absolutePath}",
            "-I${jniDarwinInclude.absolutePath}",
            "-framework",
            "Cocoa",
            "-framework",
            "UserNotifications",
            "-o",
            outputFile.absolutePath,
            macosNotificationSource.asFile.absolutePath,
        )
    }
}

val stageMacosTsnetBinary by tasks.registering {
    group = "build"
    description = "Stages the embedded macOS lework-tsnet helper binary into Compose Desktop app resources."
    onlyIf { OperatingSystem.current().isMacOsX && !skipDesktopTsnet }
    inputs.files(project.files(repoTsnetBinary))
    outputs.file(stagedMacosTsnetBinary)
    doLast {
        if (!repoTsnetBinary.isFile || !repoTsnetBinary.canExecute()) {
            val buildScript = File(repoRootDir, "scripts/build-tsnet.sh")
            if (!buildScript.isFile) {
                throw GradleException(
                    "Embedded lework-tsnet binary not found at ${repoTsnetBinary.absolutePath} " +
                        "and build script is missing at ${buildScript.absolutePath}.",
                )
            }
            logger.lifecycle("==> Building missing macOS lework-tsnet binary via scripts/build-tsnet.sh --host...")
            val proc = ProcessBuilder("bash", buildScript.absolutePath, "--host")
                .directory(repoRootDir)
                .inheritIO()
                .start()
            val exitCode = proc.waitFor()
            if (exitCode != 0) {
                throw GradleException(
                    "Failed to build macOS lework-tsnet binary (exit=$exitCode). " +
                        "Run `./scripts/build-tsnet.sh --host` or install Go toolchain.",
                )
            }
        }
        if (!repoTsnetBinary.isFile || repoTsnetBinary.length() <= 0L) {
            throw GradleException(
                "Embedded lework-tsnet binary is missing or empty at ${repoTsnetBinary.absolutePath}. " +
                    "Run `./scripts/build-tsnet.sh --host` first.",
            )
        }
        val destFile = stagedMacosTsnetBinary.get().asFile
        destFile.parentFile.mkdirs()
        Files.copy(repoTsnetBinary.toPath(), destFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        runCatching {
            Files.setPosixFilePermissions(
                destFile.toPath(),
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ,
                    PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ,
                    PosixFilePermission.OTHERS_EXECUTE,
                ),
            )
        }.onFailure {
            destFile.setExecutable(true, false)
        }
    }
}

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }
    sourceSets {
        val jvmMain by getting {
            resources.srcDir(macosNativeResourcesDir)
            dependencies {
                implementation(project(":shared"))
                implementation(compose.desktop.currentOs)
            }
        }
        val jvmTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}

tasks.named("jvmProcessResources") {
    dependsOn(compileMacosHotkeyBridge, compileMacosNotificationBridge)
}

tasks.matching { it.name == "prepareAppResources" }.configureEach {
    dependsOn(stageMacosTsnetBinary)
}

// jpackage on macOS copies app resources without preserving POSIX execute bits; restore 0755 on the
// bundled lework-tsnet helper inside the generated .app distributable.
tasks.matching { it.name == "createDistributable" }.configureEach {
    doLast {
        if (!OperatingSystem.current().isMacOsX || skipDesktopTsnet) return@doLast
        val bundledTsnet = layout.buildDirectory
            .file("compose/binaries/main/app/$desktopPackageName.app/Contents/app/resources/lework-tsnet")
            .get()
            .asFile
        if (!bundledTsnet.isFile || bundledTsnet.length() <= 0L) {
            throw GradleException(
                "Expected bundled lework-tsnet inside $desktopPackageName.app at ${bundledTsnet.absolutePath}, but it was missing.",
            )
        }
        runCatching {
            Files.setPosixFilePermissions(
                bundledTsnet.toPath(),
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ,
                    PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ,
                    PosixFilePermission.OTHERS_EXECUTE,
                ),
            )
        }.onFailure {
            bundledTsnet.setExecutable(true, false)
        }
    }
}

fun runGitOutput(vararg args: String): String? = runCatching {
    val proc = ProcessBuilder("git", *args)
        .directory(repoRootDir)
        .redirectErrorStream(false)
        .start()
    val out = proc.inputStream.bufferedReader().readText().trim()
    if (proc.waitFor() == 0 && out.isNotEmpty()) out else null
}.getOrNull()

fun parseSemverTriple(raw: String): Triple<Int, Int, Int>? {
    val m = Regex("""^v?(\d+)\.(\d+)\.(\d+)""").find(raw.trim()) ?: return null
    return Triple(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
}

fun compareSemverTriple(a: Triple<Int, Int, Int>, b: Triple<Int, Int, Int>): Int =
    compareValuesBy(a, b, { it.first }, { it.second }, { it.third })

val explicitLeworkVersion = (findProperty("leworkVersion") as String?)?.trim()?.takeIf { it.isNotEmpty() }
    ?: System.getenv("LEWORK_VERSION")?.trim()?.takeIf { it.isNotEmpty() }

fun resolveRepoVersion(): String {
    if (explicitLeworkVersion != null) return explicitLeworkVersion.removePrefix("v")
    var baseStr = "0.7.0"
    val rootPkg = File(rootDir.parentFile, "package.json")
    if (rootPkg.isFile) {
        val m = Regex(""""version"\s*:\s*"([^"]+)"""").find(rootPkg.readText())
        if (m != null) baseStr = m.groupValues[1].trim().removePrefix("v")
    }
    var best = parseSemverTriple(baseStr) ?: Triple(0, 7, 0)
    val latestTag = runGitOutput("tag", "--merged", "HEAD", "--list", "v[0-9]*.[0-9]*.[0-9]*", "--sort=-v:refname")
        ?.lineSequence()
        ?.map { it.trim() }
        ?.firstOrNull { parseSemverTriple(it) != null }
    if (latestTag != null) {
        val parsedTag = parseSemverTriple(latestTag)
        if (parsedTag != null && compareSemverTriple(parsedTag, best) > 0) {
            best = parsedTag
        }
    }
    val bestFormatted = "${best.first}.${best.second}.${best.third}"
    val headTag = runGitOutput("tag", "--points-at", "HEAD", "--list", "v[0-9]*.[0-9]*.[0-9]*")
        ?.lineSequence()
        ?.map { it.trim() }
        ?.firstOrNull { parseSemverTriple(it) != null }
    val shortSha = runGitOutput("rev-parse", "--short=7", "HEAD")
    return if (!isDevDesktopVariant && headTag != null) {
        bestFormatted
    } else if (!shortSha.isNullOrBlank()) {
        "$bestFormatted-dev+$shortSha"
    } else {
        bestFormatted
    }
}

fun computeDesktopPackageVersion(semver: String): String {
    val cleanCore = semver.removePrefix("v").substringBefore('-').substringBefore('+')
    val parts = cleanCore.split(".")
    val major = parts.getOrNull(0)?.toIntOrNull() ?: 0
    val minor = parts.getOrNull(1)?.toIntOrNull() ?: 7
    val patch = parts.getOrNull(2)?.toIntOrNull() ?: 0
    // macOS jpackage requires MAJOR >= 1; shifting major by +1 keeps bundle versions strictly monotonic across 0.x -> 1.0
    return "${major + 1}.$minor.$patch"
}

val leworkVersion = resolveRepoVersion()
val leworkBuildChannel = (findProperty("leworkBuildChannel") as String?)?.trim()?.takeIf { it.isNotEmpty() }
    ?: System.getenv("LEWORK_BUILD_CHANNEL")?.trim()?.takeIf { it.isNotEmpty() }
    ?: when {
        isDevDesktopVariant -> "dev"
        explicitLeworkVersion != null && !leworkVersion.contains("-dev") -> "release"
        else -> "local"
    }
val desktopPackageVersion = (findProperty("leworkDesktopPackageVersion") as String?)?.trim()?.takeIf { it.isNotEmpty() }
    ?: System.getenv("LEWORK_DESKTOP_PACKAGE_VERSION")?.trim()?.takeIf { it.isNotEmpty() }
    ?: computeDesktopPackageVersion(leworkVersion)

compose.desktop {
    application {
        mainClass = "dev.lework.desktop.MainKt"
        jvmArgs(
            *(
                buildList {
                    add("-Dapple.awt.application.name=$desktopPackageName")
                    add("-Dapple.awt.application.appearance=NSAppearanceNameDarkAqua")
                    add("-Djava.net.useSystemProxies=true")
                    add("-Dlework.app.version=$leworkVersion")
                    add("-Dlework.build.channel=$leworkBuildChannel")
                    if (isDevDesktopVariant) {
                        add("-Dlework.desktop.dev=true")
                    }
                }.toTypedArray()
            ),
        )
        nativeDistributions {
            targetFormats(TargetFormat.Dmg)
            appResourcesRootDir.set(desktopAppResourcesRootDir)
            modules("java.naming", "jdk.crypto.ec", "jdk.unsupported", "java.management")
            packageName = desktopPackageName
            packageVersion = desktopPackageVersion
            description = "Lework Desktop Workstation — Multi-Engine & Remote Devbox Console"
            vendor = "Lework"
            macOS {
                bundleID = desktopBundleId
                dockName = desktopPackageName
                iconFile.set(project.file("src/jvmMain/resources/Lework.icns"))
                infoPlist {
                    extraKeysRawXml = """
                        <key>CFBundleURLTypes</key>
                        <array>
                            <dict>
                                <key>CFBundleURLName</key>
                                <string>dev.lework.desktop</string>
                                <key>CFBundleURLSchemes</key>
                                <array>
                                    <string>lework</string>
                                </array>
                            </dict>
                        </array>
                    """.trimIndent()
                }
            }
        }
    }
}
