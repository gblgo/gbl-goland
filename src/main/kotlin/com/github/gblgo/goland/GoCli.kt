package com.github.gblgo.goland

import com.goide.sdk.GoSdkService
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessOutputType
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

@Service(Service.Level.PROJECT)
internal class GoCli(private val project: Project) : Disposable {
    private val active = ConcurrentHashMap.newKeySet<KillableColoredProcessHandler>()
    @Volatile private var disposed = false

    private fun executable(directory: Path): String {
        val configured = project.getService(GblSettings::class.java).state.goExecutable
        if (configured.isNotEmpty()) return configured
        val home = com.intellij.openapi.application.ReadAction.compute<String?, RuntimeException> {
            val module = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByNioFile(directory)?.let {
                com.intellij.openapi.module.ModuleUtilCore.findModuleForFile(it, project)
            }
            GoSdkService.getInstance(project).getSdk(module).sdkRoot?.path
        }
        return if (home.isNullOrEmpty()) "go" else Path.of(home, "bin", if (SystemInfo.isWindows) "go.exe" else "go").toString()
    }

    private val locator by lazy {
        CliLocator(EnvironmentUtil.getEnvironmentMap()["PATH"].orEmpty(), ::configureUserPath) { checkActive() }
    }

    private fun configureUserPath(bin: Path) {
        checkActive()
        val service = project.getService(GblProjectService::class.java)
        try {
            val resource = if (SystemInfo.isWindows) "/user-path.ps1" else "/user-path.sh"
            val script = checkNotNull(javaClass.getResourceAsStream(resource)).bufferedReader().use { it.readText() }
            val shell: String
            val args: List<String>
            if (SystemInfo.isWindows) {
                val root = Path.of(checkNotNull(System.getenv("SystemRoot")))
                require(root.isAbsolute)
                shell = root.resolve("System32/WindowsPowerShell/v1.0/powershell.exe").toString()
                val encoded = Base64.getEncoder().encodeToString(script.toByteArray(StandardCharsets.UTF_16LE))
                args = listOf("-NoLogo", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded)
            } else {
                shell = "/bin/sh"
                args = listOf("-c", script.replace("\r\n", "\n"))
            }
            // Keep the install directory out of the script and run outside the application checkout.
            val line = command(Path.of(System.getProperty("user.home")), shell, args, mapOf("GBL_INSTALL_BIN" to bin.toString()), true)
            if (execute(line).checked().trim() == "updated") {
                service.notify("Added $bin to your PATH. Restart your terminal or IDE and run gbl -v.")
            }
        } catch (cancelled: ProcessCanceledException) {
            throw cancelled
        } catch (error: Exception) {
            service.notify("GBL CLI is available in GoLand. Could not update PATH. Add $bin to your user PATH manually. ${error.message}", true)
        }
    }

    private fun checkActive() {
        ProgressManager.checkCanceled()
        check(!disposed && !project.isDisposed) { "GBL project is closed." }
        check(project.trustedForGbl()) { "Trust the project before running GBL commands." }
    }

    fun run(directory: Path, arguments: List<String>): GoResult =
        execute(command(directory, executable(directory), arguments, emptyMap(), true))

    fun resolve(application: GblApplication): Path = resolve(application.directory, executable(application.directory))

    private fun resolve(directory: Path, go: String): Path {
        checkActive()
        val configured = project.getService(GblSettings::class.java).state.cliExecutable
        return locator.resolve(go, configured) { arguments, env ->
            val indicator = ProgressManager.getInstance().progressIndicator
            val previous = indicator?.text
            val installing = arguments.first() == "install"
            try {
                if (installing) indicator?.text = "Installing the standalone GBL CLI"
                execute(command(directory, go, arguments, env, true))
            } finally {
                if (installing) indicator?.text = previous
            }
        }
    }

    fun cliCommand(application: GblApplication, action: String, arguments: List<String> = emptyList(),
                   environment: Map<String, String> = emptyMap(), inherit: Boolean = true): GeneralCommandLine {
        val go = executable(application.directory)
        val file = resolve(application.directory, go)
        checkActive()
        return standaloneCommand(application, file, go, action, arguments, environment, inherit)
    }

    fun cli(application: GblApplication, action: String, arguments: List<String> = emptyList(),
            environment: Map<String, String> = emptyMap(), inherit: Boolean = true, captureStdout: Boolean = true): GoResult =
        execute(cliCommand(application, action, arguments, environment, inherit), captureStdout)

    private fun execute(command: GeneralCommandLine, captureStdout: Boolean = true): GoResult {
        checkActive()
        val handler = KillableColoredProcessHandler(command)
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val lock = Any()
        var failure: String? = null
        handler.addProcessListener(object : ProcessListener {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                val error = ProcessOutputType.isStderr(outputType)
                if (!error && (!captureStdout || !ProcessOutputType.isStdout(outputType))) return
                synchronized(lock) {
                    val output = if (error) stderr else stdout
                    val limit = if (output === stderr) 1024 * 1024 else 32 * 1024 * 1024
                    if (output.length + event.text.length > limit) {
                        failure = "GBL command output exceeded its ${limit / 1024 / 1024} MiB limit."
                        handler.killProcess()
                    } else output.append(event.text)
                }
            }
        })
        active.add(handler)
        if (disposed) handler.killProcess()
        try {
            handler.startNotify()
            while (!handler.waitFor(50)) ProgressManager.checkCanceled()
            synchronized(lock) {
                failure?.let { throw IllegalStateException(it) }
                return GoResult(stdout.toString(), stderr.toString(), handler.exitCode ?: -1)
            }
        } catch (cancelled: ProcessCanceledException) {
            handler.killProcess()
            throw cancelled
        } finally {
            active.remove(handler)
            if (!handler.isProcessTerminated) handler.killProcess()
        }
    }

    override fun dispose() {
        disposed = true
        active.forEach { it.killProcess() }
    }
}

/** Match the SDK used by go list even when GoLand starts without a shell PATH. */
internal fun standaloneCommand(application: GblApplication, file: Path, go: String, action: String,
                               arguments: List<String>, environment: Map<String, String>, inherit: Boolean): GeneralCommandLine {
    val line = command(application.directory, file.toString(), listOf(action) + application.flags + arguments, environment, inherit)
    val sdk = Path.of(go)
    if (sdk.isAbsolute) {
        val path = line.environment["PATH"] ?: if (inherit) EnvironmentUtil.getEnvironmentMap()["PATH"] else null
        line.withEnvironment("PATH", listOfNotNull(sdk.parent.toString(), path?.takeIf { it.isNotEmpty() }).joinToString(File.pathSeparator))
    }
    return line
}

private fun command(directory: Path, program: String, arguments: List<String>,
                    environment: Map<String, String>, inherit: Boolean): GeneralCommandLine =
    GeneralCommandLine(program).withParameters(arguments).withWorkDirectory(directory.toFile())
        .withCharset(StandardCharsets.UTF_8).withEnvironment(environment)
        .withParentEnvironmentType(if (inherit) GeneralCommandLine.ParentEnvironmentType.CONSOLE else GeneralCommandLine.ParentEnvironmentType.NONE)
