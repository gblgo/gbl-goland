package com.github.gblgo.goland

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

internal const val FRAMEWORK = "github.com/gblgo/gbl"
internal const val CLI_PACKAGE = "github.com/gblgo/cli/cmd/gbl"
private const val OLD_CLI = "$FRAMEWORK/cmd/gbl"

internal data class GoResult(val stdout: String, val stderr: String, val exitCode: Int) {
    fun checked(): String {
        check(exitCode == 0) { stderr.trim().ifEmpty { "Command failed (exit code $exitCode)." } }
        return stdout
    }
}

internal typealias GoCommand = (List<String>, Map<String, String>) -> GoResult

/** Locate by Go build metadata. Never run an unverified candidate, including for version checks. */
internal class CliLocator(
    searchPath: String,
    private val configurePath: (Path) -> Unit = {},
    private val checkCanceled: () -> Unit = {}
) {
    private val binary = if (File.separatorChar == '\\') "gbl.exe" else "gbl"
    private val onPath = directories(searchPath).toSet()
    private val lock = ReentrantLock()
    private data class Selection(val go: String, val configured: String, val file: Path, val info: BasicFileAttributes)
    private var selected: Selection? = null

    fun resolve(go: String, configured: String, command: GoCommand): Path = locked(lock) {
        selected?.takeIf { it.go == go && it.configured == configured }?.let { previous ->
            val now = attributes(previous.file)
            if (now != null && unchanged(now, previous.info) && Files.isExecutable(previous.file)) return@locked previous.file
        }
        selected = null

        fun inspect(file: Path, destination: Boolean = false): Path? {
            val info = attributes(file) ?: return null
            if (info.isRegularFile) {
                val result = command(listOf("version", "-m", file.toString()), emptyMap())
                val pkg = if (result.exitCode == 0) result.stdout.lineSequence()
                    .map { it.trimStart() }.firstOrNull { it.startsWith("path\t") }?.substringAfter('\t') else null
                if (pkg == CLI_PACKAGE) {
                    check(Files.isExecutable(file)) { "GBL CLI is not executable: $file" }
                    check(attributes(file)?.let { unchanged(it, info) } == true) { "GBL CLI changed during inspection: $file" }
                    // Only persist an auto-discovered Go bin directory, never a project-specific override.
                    if (configured.isBlank() && file.parent !in onPath) configurePath(file.parent)
                    selected = Selection(go, configured, file, info)
                    return file
                }
                if (pkg == OLD_CLI || pkg == "$OLD_CLI/internal/launcher") return null
            }
            check(!destination) { "Cannot install GBL CLI over an unrelated file or link at $file." }
            return null
        }

        if (configured.isNotBlank()) {
            val file = Path.of(configured).normalize()
            require(file.isAbsolute) { "Set an absolute path for the GBL executable." }
            return@locked inspect(file) ?: error("Expected a standalone $CLI_PACKAGE executable at $file.")
        }

        // Go prints one line per named variable, including an empty line for an unset GOBIN.
        val env = command(listOf("env", "GOBIN", "GOPATH"), emptyMap()).checked().lines()
        val bins = directories(env.getOrNull(1).orEmpty()).map { it.resolve("bin") }
        val target = env.first().takeIf { it.isNotBlank() }?.let { Path.of(it).normalize() } ?: bins.firstOrNull()
        check(target != null && target.isAbsolute) { "Go did not report an absolute installation directory." }
        val destination = target.resolve(binary)
        for (dir in onPath + listOf(target) + bins) {
            checkCanceled()
            val file = dir.resolve(binary)
            try {
                inspect(file)?.let { return@locked it }
            } catch (failure: IOException) {
                // A stale PATH entry must not block discovery. Never ignore an unreadable install target.
                if (file == destination) throw failure
            }
        }

        // Other projects can share GOBIN. Recheck the destination after obtaining the install lock.
        locked(installLock) {
            inspect(destination, destination = true) ?: run {
                val result = command(listOf("install", "$CLI_PACKAGE@latest"),
                    mapOf("GOWORK" to "off", "GOFLAGS" to "", "GOBIN" to target.toString()))
                check(result.exitCode == 0) {
                    "Could not install GBL CLI with go install $CLI_PACKAGE@latest. " + result.stderr.trim()
                }
                inspect(destination) ?: error("Go finished installation but no standalone GBL CLI was found at $destination.")
            }
        }
    }

    private fun directories(value: String): List<Path> = value.split(File.pathSeparatorChar).mapNotNull {
        try { Path.of(it.removeSurrounding("\"")).takeIf(Path::isAbsolute)?.normalize() }
        catch (_: InvalidPathException) { null }
    }

    private fun attributes(file: Path): BasicFileAttributes? = try {
        Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) { null }

    private fun unchanged(a: BasicFileAttributes, b: BasicFileAttributes) =
        a.isRegularFile && a.fileKey() == b.fileKey() && a.size() == b.size() &&
            a.creationTime() == b.creationTime() && a.lastModifiedTime() == b.lastModifiedTime()

    private inline fun <T> locked(mutex: ReentrantLock, action: () -> T): T {
        while (!mutex.tryLock(100, TimeUnit.MILLISECONDS)) checkCanceled()
        try { checkCanceled(); return action() } finally { mutex.unlock() }
    }

    private companion object {
        val installLock = ReentrantLock()
    }
}
