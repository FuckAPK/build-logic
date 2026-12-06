# build-logic

Shared Gradle convention plugins for every FuckAPK project (the ten modules plus `ui`).

The point of this repository is that the Android/Kotlin/Compose configuration, the signing
setup and the dependency versions exist **once**. A project module file should only describe
what makes it different.

## Convention plugins

| plugin id | applies to | provides |
|---|---|---|
| `fuck.android.application` | `:app` of an application project | AGP application + Kotlin, compileSdk 37 / targetSdk 37 / minSdk 26, Java 21, hot-reload-friendly `versionCode`/`versionName` (`release`: `commitCount * 1000 + localSeq`, `debug`: Unix epoch seconds), release build type (R8 + shrink + shared ProGuard rules + signing when available), debug `.debug` suffix, `buildConfig`, `vectorDrawables.useSupportLibrary`, `localeFilters = [en]` |
| `fuck.android.library` | library modules such as `:ui` | AGP library + Kotlin, compileSdk 37, minSdk 24, Java 21, optional `consumer-rules.pro` / `proguard-rules.pro`, non-minified release |
| `fuck.compose` | any module using Compose | Compose compiler plugin, `buildFeatures.compose = true` and the whole Compose dependency stack pinned by the Compose BOM |
| `fuck.xposed.legacy` | classic Xposed modules | `compileOnly(de.robv.android.xposed:api)` and shared legacy Xposed ProGuard keep rules |
| `fuck.xposed.modern` | libxposed modules | `compileOnly(io.github.libxposed:api)`, `implementation(io.github.libxposed:service)`, `META-INF/xposed/*` merge rule |

Anything a plugin sets can be overridden in the module's own `android { }` block, which always
runs after the plugin.

## How a project consumes it

`build-logic` is a git submodule at `<project>/build-logic`. The project's `settings.gradle.kts`
wires it up and imports the version catalog from it:

```kotlin
pluginManagement {
    includeBuild("build-logic")
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() /* + project specific repositories */ }
    versionCatalogs {
        create("libs") { from(files("build-logic/gradle/libs.versions.toml")) }
    }
}
```

A module then looks like this:

```kotlin
plugins {
    id("fuck.android.application")
    id("fuck.compose")
    id("fuck.xposed.modern")
}

android {
    namespace = "org.lyaaz.fuckclip"
    defaultConfig { minSdk = 34 }
}

dependencies {
    implementation(libs.material)
}
```

## Versions

`gradle/libs.versions.toml` is the single source of truth for AGP, Kotlin, the Compose compiler
plugin, the Compose BOM and every library the projects depend on. Bump it here and all projects
follow on their next build.

Because the Kotlin Gradle Plugin and `org.jetbrains.kotlin.plugin.compose` are both declared
here, they can no longer drift apart - the failure mode where Dependabot bumped only
`org.jetbrains.kotlin.android` and left the Compose compiler behind is gone.

## Versioning

`fuck.android.application` computes `versionCode` / `versionName` via task-backed AGP Variant API
outputs (configuration-cache safe) so local builds work smoothly with libxposed `autoHotReload`:

- **`release`**: `commitCount * 1000 + localSeq` (`0 <= localSeq <= 999`).
  - On CI (`CI` environment variable set) or a clean local commit, `localSeq = 0`
    (`commitCount * 1000`, `versionName = git describe --tag --always` without `v`).
  - Locally, uncommitted changes, amended commits, or `-PbumpVersionCode` bump `localSeq` whenever
    the worktree fingerprint changes (state persisted in `.gradle/` so it survives `clean`), and
    append `-dev.<localSeq>` to `versionName`. Repeated builds with no changes keep `localSeq`
    stable so incremental tasks remain `UP-TO-DATE`.
  - The next commit advances to `(commitCount + 1) * 1000`, cleanly upgrading past any local
    `release` test build.
- **`debug`**: current Unix epoch seconds (`System.currentTimeMillis() / 1000`), computed at
  task-execution time so every `assembleDebug` produces a strictly increasing `versionCode` even
  with the Gradle configuration cache enabled.

## ProGuard rules

`fuck.android.application` applies `proguard/default-rules.pro` by default (and `fuck.xposed.legacy`
appends `proguard/xposed-legacy.pro`). If a module has its own `proguard-rules.pro`, it is appended
automatically. To replace the shared rules completely (for example, to re-enable obfuscation), call
`setProguardFiles(...)` inside the module's `android { buildTypes { release { ... } } }` block.

## Signing

`fuck.android.application` reads `<repository-root>/signing.properties`. When the file is
missing the build still succeeds and `assembleRelease` produces an **unsigned** APK, which is
what lets CI verify every pull request without access to the release secrets.

## Local verification

```bash
# from a project repository, after `git submodule update --init --recursive`
./gradlew assembleDebug
```
