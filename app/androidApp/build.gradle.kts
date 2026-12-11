import java.io.FileInputStream
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.kotlinAndroid)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

val localReleaseSigningProps = Properties().apply {
    val propFile = File(System.getProperty("user.home"), ".lework/android-release.properties")
    if (propFile.isFile) {
        FileInputStream(propFile).use { load(it) }
    }
}

fun resolveSigningProp(envKey: String, propKey: String): String? =
    System.getenv(envKey)?.trim()?.takeIf { it.isNotEmpty() }
        ?: localReleaseSigningProps.getProperty(propKey)?.trim()?.takeIf { it.isNotEmpty() }

val releaseKeystorePath = resolveSigningProp("LEWORK_KEYSTORE_FILE", "storeFile")
    ?: File(System.getProperty("user.home"), ".lework/android-release.jks")
        .takeIf { it.isFile }
        ?.absolutePath
val releaseStorePassword = resolveSigningProp("LEWORK_KEYSTORE_PASSWORD", "storePassword")
val releaseKeyAlias = resolveSigningProp("LEWORK_KEY_ALIAS", "keyAlias")
val releaseKeyPassword = resolveSigningProp("LEWORK_KEY_PASSWORD", "keyPassword") ?: releaseStorePassword
val hasReleaseSigning =
    !releaseKeystorePath.isNullOrBlank() &&
        File(releaseKeystorePath).isFile &&
        !releaseStorePassword.isNullOrBlank() &&
        !releaseKeyAlias.isNullOrBlank()
val useDefaultDebugSigning =
    (findProperty("leworkDebugDefaultSigning") as String?)?.equals("true", ignoreCase = true) == true ||
        System.getenv("LEWORK_DEBUG_DEFAULT_SIGNING")?.trim() in setOf("1", "true", "TRUE")

val repoRootDir = rootDir.parentFile
val explicitAndroidVersion = (findProperty("leworkVersion") as String?)?.trim()?.takeIf { it.isNotEmpty() }
    ?: System.getenv("LEWORK_VERSION")?.trim()?.takeIf { it.isNotEmpty() }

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

fun resolveRepoVersion(): String {
    if (explicitAndroidVersion != null) return explicitAndroidVersion.removePrefix("v")
    var baseStr = "0.7.0"
    val rootPkg = File(repoRootDir, "package.json")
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
    return if (headTag != null || shortSha.isNullOrBlank()) {
        bestFormatted
    } else {
        "$bestFormatted-dev+$shortSha"
    }
}

fun computeAndroidVersionCode(semver: String): Int {
    val cleanCore = semver.removePrefix("v").substringBefore('-').substringBefore('+')
    val parts = cleanCore.split(".")
    val major = parts.getOrNull(0)?.toIntOrNull() ?: 0
    val minor = parts.getOrNull(1)?.toIntOrNull() ?: 7
    val patch = parts.getOrNull(2)?.toIntOrNull() ?: 0
    return major * 1_000_000 + minor * 10_000 + patch * 100
}

val resolvedVersionName = resolveRepoVersion()
val resolvedVersionCode = (findProperty("leworkVersionCode") as String?)?.trim()?.toIntOrNull()
    ?: System.getenv("LEWORK_VERSION_CODE")?.trim()?.toIntOrNull()
    ?: computeAndroidVersionCode(resolvedVersionName)
val resolvedBuildChannel = (findProperty("leworkBuildChannel") as String?)?.trim()?.takeIf { it.isNotEmpty() }
    ?: System.getenv("LEWORK_BUILD_CHANNEL")?.trim()?.takeIf { it.isNotEmpty() }
    ?: if (explicitAndroidVersion != null && !resolvedVersionName.contains("-dev")) "release" else "local"

android {
    namespace = "dev.lework.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.lework.app"
        minSdk = 24
        targetSdk = 36
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName
        resValue("string", "lework_build_channel", resolvedBuildChannel)
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = File(releaseKeystorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
            if (hasReleaseSigning && !useDefaultDebugSigning) {
                // Keep local debug builds on the same pinned signing certificate as Release APKs
                // whenever a local/env release keystore is configured, so in-place upgrades preserve
                // app data (embedded tsnet identity & paired hubs) without uninstalling.
                signingConfig = signingConfigs.getByName("release")
            }
        }
        getByName("release") {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

val ensureTsnetJniLibs by tasks.registering(Exec::class) {
    val repoRoot = rootDir.parentFile
    val arm64So = file("src/main/jniLibs/arm64-v8a/libtsnetbridge.so")
    val x64So = file("src/main/jniLibs/x86_64/libtsnetbridge.so")
    onlyIf { !arm64So.isFile || !x64So.isFile }
    workingDir = repoRoot
    commandLine("bash", File(repoRoot, "scripts/build-tsnet.sh").absolutePath, "--android")
}

tasks.named("preBuild") {
    dependsOn(ensureTsnetJniLibs)
}

dependencies {
    implementation(project(":shared"))
    implementation(compose.runtime)
    implementation(compose.foundation)
    implementation(compose.material3)
    implementation(compose.ui)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)
}
