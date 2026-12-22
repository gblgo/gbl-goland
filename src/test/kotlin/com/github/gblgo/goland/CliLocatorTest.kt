package com.github.gblgo.goland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CliLocatorTest {
    @get:Rule val temp = TemporaryFolder()
    private val binary = if (File.separatorChar == '\\') "gbl.exe" else "gbl"
    private val root get() = temp.root.toPath().toAbsolutePath()
    private val destination get() = root.resolve("go bin").resolve(binary)
    private val installs = AtomicInteger()
    private val inspections = AtomicInteger()

    private fun executable(path: Path, pkg: String): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, pkg)
        check(path.toFile().setExecutable(true))
        return path
    }

    // Stand in for Go, never for gbl. A file contains its reported Go package path.
    private fun go(args: List<String>, env: Map<String, String>): GoResult {
        val output = when (args.first()) {
            "env" -> {
                assertEquals(listOf("env", "GOBIN", "GOPATH"), args)
                destination.parent.toString() + "\r\n" + root.resolve("workspace") + "\r\n"
            }
            "version" -> {
                assertEquals("-m", args[1])
                inspections.incrementAndGet()
                "gbl: go1.27.5\r\n\tpath\t" + Files.readString(Path.of(args[2])) + "\r\n"
            }
            "install" -> {
                assertEquals(listOf("install", "github.com/gblgo/cli/cmd/gbl@latest"), args)
                assertEquals(mapOf("GOWORK" to "off", "GOFLAGS" to "", "GOBIN" to destination.parent.toString()), env)
                installs.incrementAndGet()
                val staged = executable(root.resolve("staged").resolve(binary), CLI_PACKAGE)
                Files.createDirectories(destination.parent)
                Files.move(staged, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                ""
            }
            else -> error("Unexpected Go command: $args")
        }
        return GoResult(output, "", 0)
    }

    @Test fun verifiedPathWinsAndReplacementsAreRechecked() {
        val first = executable(root.resolve("path bin").resolve(binary), CLI_PACKAGE)
        executable(destination, CLI_PACKAGE)
        val locator = CliLocator("\"" + first.parent + "\"")
        repeat(2) { assertEquals(first, locator.resolve("go", "", ::go)) }
        assertEquals(1, inspections.get())
        executable(first, "example.org/other")
        assertEquals(destination, locator.resolve("go", "", ::go))
        assertEquals(0, installs.get())
    }

    @Test fun usesAllGoWorkspacesAndIgnoresRelativePathEntries() {
        val second = executable(root.resolve("other/bin").resolve(binary), CLI_PACKAGE)
        val locator = CliLocator(".")
        val found = locator.resolve("go", "") { args, env ->
            if (args.first() == "env") GoResult("\n" + root.resolve("first") + File.pathSeparator + root.resolve("other") + "\n", "", 0)
            else go(args, env)
        }
        assertEquals(second, found)
        assertEquals(0, installs.get())
    }

    @Test fun configuredExecutableRequiresVerifiedAbsolutePathAndNeverInstalls() {
        val locator = CliLocator("")
        assertThrows(IllegalArgumentException::class.java) { locator.resolve("go", binary, ::go) }
        assertThrows(IllegalStateException::class.java) { locator.resolve("go", destination.toString(), ::go) }
        val direct = executable(root.resolve("custom").resolve(binary), CLI_PACKAGE)
        assertEquals(direct, locator.resolve("go", direct.toString(), ::go))
        assertEquals(0, installs.get())
    }

    @Test fun rejectsForeignFilesAndDirectoriesAtInstallDestination() {
        val locator = CliLocator("")
        executable(destination, "example.org/gbl")
        assertThrows(IllegalStateException::class.java) { locator.resolve("go", "", ::go) }
        assertEquals("example.org/gbl", Files.readString(destination))
        Files.delete(destination)
        Files.createDirectory(destination)
        assertThrows(IllegalStateException::class.java) { locator.resolve("go", "", ::go) }
        assertEquals(0, installs.get())
    }

    @Test fun sharedDestinationOnlyInstalledOnceAcrossProjects() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = List(4) { pool.submit<Path> { CliLocator("").resolve("go", "", ::go) } }
            futures.forEach { assertEquals(destination, it.get(10, TimeUnit.SECONDS)) }
            assertEquals(1, installs.get())
        } finally { pool.shutdownNow() }
    }

    @Test fun replacesLegacyLauncherAndValidatesInstalledFile() {
        executable(destination, "github.com/gblgo/gbl/cmd/gbl/internal/launcher")
        assertEquals(destination, CliLocator("").resolve("go", "", ::go))
        assertEquals(1, installs.get())
        assertEquals(CLI_PACKAGE, Files.readString(destination))
    }

    @Test fun successfulExitWithoutAnInstalledBinaryIsAnError() {
        val locator = CliLocator("")
        assertThrows(IllegalStateException::class.java) {
            locator.resolve("go", "") { args, env ->
                if (args.first() == "install") GoResult("", "", 0) else go(args, env)
            }
        }
        assertEquals(destination, locator.resolve("go", "", ::go))
    }

    @Test fun failedInstallIsRetryableAndKeepsTheCause() {
        val locator = CliLocator("")
        val failure = assertThrows(IllegalStateException::class.java) {
            locator.resolve("go", "") { args, env ->
                if (args.first() == "install") GoResult("", "proxy offline", 1) else go(args, env)
            }
        }
        assertTrue(failure.message.orEmpty().contains("proxy offline"))
        assertEquals(destination, locator.resolve("go", "", ::go))
    }
}
