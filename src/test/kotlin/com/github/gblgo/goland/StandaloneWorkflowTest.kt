package com.github.gblgo.goland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class StandaloneWorkflowTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun projectCommandsUseAbsoluteBinaryAndSdkWithoutDroppingCustomEnvironment() {
        val dir = temp.newFolder("project with spaces").toPath()
        val app = GblApplication(dir, dir, listOf("-tags=web,demo"))
        val go = dir.resolve("sdk/bin/go")
        val cli = dir.resolve("tools/gbl")
        for ((action, args) in mapOf(
            "run" to listOf("."), "build" to listOf("-o", "app", "."), "test" to listOf("./..."),
            "test-source" to emptyList(), "debug-flags" to listOf("--", dir.toString())
        )) {
            val env = mapOf("GOFLAGS" to "-trimpath", "PATH" to "custom")
            val command = standaloneCommand(app, cli, go.toString(), action, args, env, false)
            assertEquals(cli.toString(), command.exePath)
            assertEquals(dir.toFile(), command.workDirectory)
            assertEquals(listOf(action, "-tags=web,demo") + args, command.parametersList.list)
            assertEquals("-trimpath", command.environment["GOFLAGS"])
            assertEquals(go.parent.toString() + File.pathSeparator + "custom", command.environment["PATH"])
        }
    }

    @Test fun annotationsAndTestFiltersStillWorkWithBothLineEndings() {
        for (eol in listOf("\n", "\r\n")) {
            val text = "//@G" + eol + "func hello() {}"
            assertEquals(listOf("Get"), GoSource.completion(text, 4, "main.go")?.names)
            assertEquals(listOf("Scan"), GoSource.completion("// @" + eol + "func main() {}", 4, "main.go")?.names)
            assertEquals(listOf("Group"), GoSource.completion("// @" + eol + "package main", 4, "main.go")?.names)
            assertTrue(GoSource.highlights("// @Get(\"/hello\")" + eol).size == 2)
            assertEquals(null, GoSource.completion(text, 4, "main_test.go"))
        }
        assertEquals("^TestApp$/^a\\.b$", GoSource.testFilter(listOf("TestApp/a.b")))
    }

    @Test fun sourceDiagnosticsRespectTheApplicationDirectory() {
        val dir = temp.newFolder("app").toPath()
        val diagnostic = "gbl: main.go:4:1: duplicate @Scan (first declared at main.go:3:1)"
        val error = GblProjectService.parseDiagnostics(dir, diagnostic + "\n../other.go:2:1: unrelated").single()
        assertEquals(RouteLocation(dir.resolve("main.go"), 4, 1), error.location)
        assertEquals(RouteLocation(dir.resolve("main.go"), 3, 1), error.first)
    }

    // Opt in with real local checkouts. No CLI installation, network access or HTTP listener required.
    @Test fun offlineStandaloneWorkflow() {
        val binary = System.getenv("GBL_TEST_CLI")
        val framework = System.getenv("GBL_TEST_FRAMEWORK")
        assumeTrue("Requires GBL_TEST_CLI and GBL_TEST_FRAMEWORK", binary != null && framework != null)
        val appDir = temp.newFolder("sample app").toPath()
        val app = GblApplication(appDir, appDir, listOf("-tags=demo"))
        val home = temp.newFolder("user home").absolutePath
        val environment = mapOf("GOPROXY" to "off", "GOWORK" to "off", "GOFLAGS" to "",
            "HOME" to home, "USERPROFILE" to home, "GOTOOLCHAIN" to "local")
        Files.writeString(appDir.resolve("go.mod"), """
            module example.com/demo

            go 1.27
            require github.com/gblgo/gbl v0.0.0
            replace github.com/gblgo/gbl => "${framework!!.replace('\\', '/')}"
        """.trimIndent() + "\n")
        Files.writeString(appDir.resolve("main.go"), """
            package main
            import "fmt"
            func main() { fmt.Println("GBL smoke test") }
        """.trimIndent())
        val handlers = appDir.resolve("handlers.go")
        Files.writeString(handlers, """
            //go:build demo

            package main
            // @Get("/hello")
            func Hello() string { return "ok" }
        """.trimIndent())
        Files.writeString(appDir.resolve("main_test.go"), """
            package main
            import "testing"
            func TestHello(t *testing.T) { if Hello() != "ok" { t.Fatal("handler") } }
        """.trimIndent())
        fun execute(args: List<String>, env: Map<String, String> = emptyMap()): GoResult {
            val out = temp.newFile()
            val err = temp.newFile()
            val process = ProcessBuilder(args).directory(appDir.toFile()).apply {
                environment().putAll(environment)
                environment().putAll(env)
            }.redirectOutput(out).redirectError(err).start()
            try {
                check(process.waitFor(90, TimeUnit.SECONDS)) { "Timed out: $args" }
                return GoResult(out.readText(), err.readText(), process.exitValue())
            } finally { if (process.isAlive) process.destroyForcibly() }
        }
        val cli = CliLocator("").resolve("go", binary!!) { args, env -> execute(listOf("go") + args, env) }
        fun run(action: String, vararg args: String): GoResult {
            val line = standaloneCommand(app, cli, "go", action, args.toList(), environment, true)
            return execute(listOf(line.exePath) + line.parametersList.list, line.environment)
        }
        val source = run("test-source").checked()
        assertTrue(source.contains("/hello"))
        val cache = temp.newFolder("overlay cache").toPath()
        val runOverlay = GblOverlay(appDir, false, "sample", cache)
        val testOverlay = GblOverlay(appDir, true, "sample", cache)
        runOverlay.publish(source)
        testOverlay.publish(source)
        execute(listOf("go", "build", "-tags=demo", runOverlay.option, "-o", "native-app", ".")).checked()
        val manifest = testOverlay.manifest
        execute(listOf("go", "test", "-tags=demo", "-overlay=$manifest", ".")).checked()
        val flags = run("debug-flags", "--", appDir.toString()).checked().trim()
        assertTrue(flags.contains("-overlay="))
        execute(listOf("go", "build", "-tags=demo", "-o", "debug-app", "."), mapOf("GOFLAGS" to flags)).checked()
        assertTrue(run("run", ".").checked().contains("GBL smoke test"))
        run("test", "./...").checked()
        run("build", "-o", "app", ".").checked()
        assertTrue(Files.isRegularFile(appDir.resolve("app")))
        assertFalse(Files.exists(appDir.resolve("zz_gbl_routes.go")))
        assertFalse(Files.exists(appDir.resolve("zz_gbl_routes_test.go")))
        Files.writeString(handlers, Files.readString(handlers).replace("@Get", "@get"))
        val result = run("test-source")
        assertTrue(result.exitCode != 0)
        assertEquals(handlers, GblProjectService.parseDiagnostics(appDir, result.stderr).single().location.file)
    }
}
