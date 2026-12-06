package org.lyaaz.buildlogic

import java.io.File
import java.security.MessageDigest
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Computes the `debug` `versionCode` at task-execution time using the current Unix epoch seconds.
 *
 * Wiring `VariantOutput.versionCode` through this task keeps Gradle's configuration cache valid
 * (the timestamp is never frozen during configuration) and guarantees a strictly increasing
 * `versionCode` on every debug build so libxposed `autoHotReload` always triggers.
 *
 * Note: 32-bit signed `Int` Unix seconds remain valid until 2038-01-19.
 */
@DisableCachingByDefault(because = "Produces a fresh timestamp-based debug versionCode per build")
abstract class ComputeDebugVersionCodeTask : DefaultTask() {

    @get:OutputFile
    abstract val versionCodeFile: RegularFileProperty

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun compute() {
        val code = (System.currentTimeMillis() / 1000L).toInt()
        val out = versionCodeFile.get().asFile
        out.parentFile.mkdirs()
        out.writeText(code.toString())
    }
}

/**
 * Computes the `release` `versionCode` (and optional `-dev.<seq>` `versionName` suffix) using the
 * segmented scheme `commitCount * 1000 + localSeq` (`0 <= localSeq <= 999`).
 *
 * - On CI (`CI` env var set and not `"false"`): always emits `commitCount * 1000` with no local
 *   state file, keeping official releases deterministic.
 * - Locally: tracks a worktree fingerprint (HEAD, tracked diffs, module-local untracked files,
 *   and dirty submodule diffs) in a `.gradle/` state file that survives `./gradlew clean`.
 *   - Clean checkout on a new commit -> `localSeq = 0` (`commitCount * 1000`, matching CI).
 *   - Local edits / dirty state / amended commit / `-PbumpVersionCode` -> increments `localSeq` (`1..999`)
 *     whenever the fingerprint changes, enabling in-place upgrades and libxposed hot reload.
 *   - Repeated builds with no changes -> keeps `localSeq` unchanged so downstream tasks stay UP-TO-DATE.
 *   - Next commit (locally or on CI) -> `(commitCount + 1) * 1000`, cleanly upgrading past any
 *     local dev build (`commitCount * 1000 + seq`).
 */
@DisableCachingByDefault(because = "Tracks live git worktree state and local monotonic sequence")
abstract class ComputeReleaseVersionTask : DefaultTask() {

    @get:Internal
    abstract val repoDir: DirectoryProperty

    @get:Internal
    abstract val moduleDir: DirectoryProperty

    @get:Internal
    abstract val stateFile: RegularFileProperty

    @get:Input
    abstract val ciBuild: Property<Boolean>

    @get:Input
    abstract val forceBump: Property<Boolean>

    @get:OutputFile
    abstract val versionCodeFile: RegularFileProperty

    @get:OutputFile
    abstract val versionNameFile: RegularFileProperty

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun compute() {
        val repo = repoDir.get().asFile
        val module = moduleDir.get().asFile

        val commitCount = runGit(repo, "rev-list", "HEAD", "--count")
            .trim()
            .toIntOrNull()
            ?.coerceAtLeast(1)
            ?: 1
        val baseVersionName = runGit(repo, "describe", "--tag", "--always")
            .trim()
            .removePrefix("v")
            .ifEmpty { "0.0.0" }

        val seq = if (ciBuild.get()) {
            0
        } else {
            computeLocalSeq(repo, module, commitCount, forceBump.get())
        }

        val versionCode = commitCount * RELEASE_SLOT_STRIDE + seq
        val versionName = if (seq > 0) "$baseVersionName-dev.$seq" else baseVersionName

        writeIfChanged(versionCodeFile.get().asFile, versionCode.toString())
        writeIfChanged(versionNameFile.get().asFile, versionName)
    }

    private fun computeLocalSeq(
        repo: File,
        module: File,
        commitCount: Int,
        force: Boolean,
    ): Int {
        val headSha = runGit(repo, "rev-parse", "HEAD").trim()
        val trackedStatus = runGit(repo, "status", "--porcelain=v1", "-uno")
        val moduleRelPath = module.relativeToOrNull(repo)?.path?.takeIf { it.isNotEmpty() && !it.startsWith("..") }
        val moduleStatus = if (moduleRelPath != null) {
            runGit(repo, "status", "--porcelain=v1", "-uall", "--", moduleRelPath)
        } else {
            ""
        }

        val isDirty = trackedStatus.isNotBlank() || moduleStatus.isNotBlank()
        val fingerprint = computeFingerprint(repo, headSha, trackedStatus, moduleStatus)

        val state = stateFile.get().asFile
        val props = Properties()
        if (state.isFile) {
            state.inputStream().use(props::load)
        }

        val prevCommitCount = props.getProperty("commitCount")?.toIntOrNull()
        val prevSeq = props.getProperty("seq")?.toIntOrNull() ?: 0
        val prevFingerprint = props.getProperty("fingerprint").orEmpty()

        val nextSeq = when {
            prevCommitCount != commitCount -> if (isDirty || force) 1 else 0
            force -> (prevSeq + 1).coerceAtMost(MAX_LOCAL_SEQ)
            fingerprint != prevFingerprint -> (prevSeq + 1).coerceAtMost(MAX_LOCAL_SEQ)
            else -> prevSeq.coerceIn(0, MAX_LOCAL_SEQ)
        }

        if (nextSeq == MAX_LOCAL_SEQ && (force || (prevCommitCount == commitCount && fingerprint != prevFingerprint && prevSeq == MAX_LOCAL_SEQ))) {
            logger.warn(
                "fuck: local release versionCode sequence reached max ($MAX_LOCAL_SEQ) for commit count $commitCount; " +
                    "commit your changes to advance to ${(commitCount + 1) * RELEASE_SLOT_STRIDE}"
            )
        }

        if (prevCommitCount != commitCount || prevSeq != nextSeq || prevFingerprint != fingerprint) {
            props.setProperty("commitCount", commitCount.toString())
            props.setProperty("seq", nextSeq.toString())
            props.setProperty("fingerprint", fingerprint)
            state.parentFile.mkdirs()
            state.outputStream().use { props.store(it, "Local release versionCode state") }
        }

        return nextSeq
    }

    private fun computeFingerprint(
        repo: File,
        headSha: String,
        trackedStatus: String,
        moduleStatus: String,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun updateStr(label: String, value: String) {
            digest.update(label.toByteArray())
            digest.update(0)
            digest.update(value.toByteArray())
            digest.update(0)
        }

        updateStr("head", headSha)
        updateStr("trackedStatus", trackedStatus)
        updateStr("moduleStatus", moduleStatus)

        if (trackedStatus.isNotBlank()) {
            updateStr("diffHead", runGit(repo, "diff", "HEAD"))
            // Also include working-tree changes inside dirty submodules (e.g. `ui`, `build-logic`).
            if (File(repo, ".gitmodules").isFile) {
                val subPaths = runGit(
                    repo,
                    "config",
                    "--file",
                    ".gitmodules",
                    "--get-regexp",
                    "^submodule\\..*\\.path$",
                )
                    .lineSequence()
                    .mapNotNull { line -> line.substringAfter(' ', "").trim().takeIf { it.isNotEmpty() } }
                    .toList()
                for (subPath in subPaths) {
                    val subDir = File(repo, subPath)
                    if (subDir.isDirectory) {
                        val subStatus = runGit(subDir, "status", "--porcelain=v1", "-uall")
                        if (subStatus.isNotBlank()) {
                            updateStr("sub:$subPath:head", runGit(subDir, "rev-parse", "HEAD").trim())
                            updateStr("sub:$subPath:status", subStatus)
                            updateStr("sub:$subPath:diff", runGit(subDir, "diff", "HEAD"))
                            hashUntrackedFiles(digest, subDir, subStatus)
                        }
                    }
                }
            }
        }

        if (moduleStatus.isNotBlank()) {
            hashUntrackedFiles(digest, repo, moduleStatus)
        }

        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun hashUntrackedFiles(digest: MessageDigest, baseDir: File, porcelainStatus: String) {
        val untrackedPaths = porcelainStatus.lineSequence()
            .filter { it.startsWith("?? ") }
            .map { it.removePrefix("?? ").trim().removeSurrounding("\"") }
            .sorted()
            .toList()

        val buffer = ByteArray(8192)
        for (relPath in untrackedPaths) {
            val file = File(baseDir, relPath)
            if (!file.isFile) continue
            digest.update("untracked:$relPath".toByteArray())
            digest.update(0)
            file.inputStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.update(0)
        }
    }

    private fun runGit(workingDir: File, vararg args: String): String {
        return try {
            val process = ProcessBuilder(listOf("git", "-c", "core.quotepath=false", *args))
                .directory(workingDir)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            val stdout = process.inputStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            if (exitCode == 0) stdout else ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun writeIfChanged(file: File, content: String) {
        if (file.isFile && file.readText() == content) return
        file.parentFile.mkdirs()
        file.writeText(content)
    }

    companion object {
        const val RELEASE_SLOT_STRIDE = 1000
        const val MAX_LOCAL_SEQ = RELEASE_SLOT_STRIDE - 1
    }
}
