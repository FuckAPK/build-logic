import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension
import org.lyaaz.buildlogic.ComputeDebugVersionCodeTask
import org.lyaaz.buildlogic.ComputeReleaseVersionTask

/**
 * Shared configuration for every FuckAPK *application* module.
 *
 * Provided defaults (override them in the module's own `android { }` block, which always runs
 * after this plugin):
 *
 *  - compileSdk 37 / targetSdk 37 / minSdk 26
 *  - Java 21 + Kotlin jvmTarget 21
 *  - `versionCode` / `versionName` derived from the git history, with hot-reload-friendly local
 *    overrides: `release` uses `commitCount * 1000 + localSeq` (`localSeq` stays `0` on CI and
 *    clean builds, increments `1..999` on local changes or `-PbumpVersionCode`), while `debug` uses
 *    current Unix epoch seconds computed at task-execution time
 *  - release build type: R8 + resource shrinking + shared default ProGuard rules (plus optional
 *    module-local `proguard-rules.pro`; override completely with `setProguardFiles(...)`) +
 *    release signing when available
 *  - debug build type: `.debug` application id suffix
 *  - `buildConfig = true`, `vectorDrawables.useSupportLibrary = true`
 *  - `localeFilters` starts at `en`
 *
 * Release signing is only wired up when `signing.properties` exists in the repository root.
 * A missing file (fresh clone, CI verification run, Dependabot) therefore no longer breaks
 * the whole build: `assembleRelease` simply produces an unsigned APK.
 */
plugins {
    id("com.android.application")
}

/** Runs `git` in the repository root and returns its trimmed stdout ("" when it fails). */
fun gitOutput(vararg args: String) = providers.exec {
    commandLine("git", *args)
    isIgnoreExitValue = true
    workingDir = rootProject.projectDir
}.standardOutput.asText.map { it.trim() }

val computedCommitCount = gitOutput("rev-list", "HEAD", "--count")
    .map { it.toIntOrNull()?.coerceAtLeast(1) ?: 1 }
    .orElse(1)

val computedVersionCode = computedCommitCount.map {
    it * ComputeReleaseVersionTask.RELEASE_SLOT_STRIDE
}

val computedVersionName = gitOutput("describe", "--tag", "--always")
    .map { it.removePrefix("v").ifEmpty { "0.0.0" } }
    .orElse("0.0.0")

val signingPropertiesFile = rootProject.file("signing.properties")
val signingProperties = Properties()
val hasReleaseSigning = signingPropertiesFile.isFile
if (hasReleaseSigning) {
    signingPropertiesFile.inputStream().use(signingProperties::load)
} else {
    logger.lifecycle(
        "fuck: ${rootProject.name}: signing.properties not found - " +
            "release builds produce an unsigned APK"
    )
}

val sharedProguardRules = rootProject.file("build-logic/proguard/default-rules.pro")
val localProguardRules = file("proguard-rules.pro")

extensions.configure<ApplicationExtension> {
    compileSdk {
        version = release(37) {
            minorApiLevel = 0
        }
    }

    defaultConfig {
        targetSdk = 37
        minSdk = 26
        versionCode = computedVersionCode.get()
        versionName = computedVersionName.get()
        vectorDrawables.useSupportLibrary = true
    }

    androidResources {
        localeFilters.add("en")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    val releaseSigningConfig = if (hasReleaseSigning) {
        signingConfigs.create("release") {
            storeFile = rootProject.file(signingProperties.getProperty("storeFilePath"))
            storePassword = signingProperties.getProperty("storePassword")
            keyPassword = signingProperties.getProperty("keyPassword")
            keyAlias = signingProperties.getProperty("keyAlias")
        }
    } else {
        null
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                sharedProguardRules,
            )
            if (localProguardRules.isFile) {
                proguardFiles(localProguardRules)
            }
            if (releaseSigningConfig != null) {
                signingConfig = releaseSigningConfig
            }
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }
}

extensions.configure<KotlinAndroidProjectExtension> {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

val isCiBuild = providers.environmentVariable("CI")
    .map { it.isNotBlank() && !it.equals("false", ignoreCase = true) }
    .orElse(false)

val bumpVersionCode = providers.gradleProperty("bumpVersionCode")
    .map { !it.equals("false", ignoreCase = true) }
    .orElse(false)

val moduleStateKey = project.path.trim(':').replace(':', '_').ifEmpty { project.name }

extensions.configure<ApplicationAndroidComponentsExtension> {
    onVariants(selector().withBuildType("debug")) { variant ->
        val taskName = "compute${variant.name.replaceFirstChar { it.uppercaseChar() }}VersionCode"
        val versionTask = tasks.register<ComputeDebugVersionCodeTask>(taskName) {
            versionCodeFile.set(
                layout.buildDirectory.file("generated/version-code/${variant.name}/version-code.txt")
            )
        }
        val debugVersionCode = versionTask.flatMap { task ->
            task.versionCodeFile.map { it.asFile.readText().trim().toInt() }
        }
        variant.outputs.forEach { output ->
            output.versionCode.set(debugVersionCode)
        }
    }

    onVariants(selector().withBuildType("release")) { variant ->
        val taskName = "compute${variant.name.replaceFirstChar { it.uppercaseChar() }}Version"
        val versionTask = tasks.register<ComputeReleaseVersionTask>(taskName) {
            repoDir.set(rootProject.layout.projectDirectory)
            moduleDir.set(layout.projectDirectory)
            stateFile.set(
                rootProject.layout.projectDirectory.file(
                    ".gradle/fuck-release-version-$moduleStateKey.properties"
                )
            )
            ciBuild.set(isCiBuild)
            forceBump.set(bumpVersionCode)
            versionCodeFile.set(
                layout.buildDirectory.file("generated/version-code/${variant.name}/version-code.txt")
            )
            versionNameFile.set(
                layout.buildDirectory.file("generated/version-code/${variant.name}/version-name.txt")
            )
        }
        val releaseVersionCode = versionTask.flatMap { task ->
            task.versionCodeFile.map { it.asFile.readText().trim().toInt() }
        }
        val releaseVersionName = versionTask.flatMap { task ->
            task.versionNameFile.map { it.asFile.readText().trim() }
        }
        variant.outputs.forEach { output ->
            output.versionCode.set(releaseVersionCode)
            output.versionName.set(releaseVersionName)
        }
    }
}
