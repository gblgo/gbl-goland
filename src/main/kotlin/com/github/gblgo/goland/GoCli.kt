package com.github.gblgo.goland

import com.goide.sdk.GoSdkService
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessOutputType
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.SystemInfo
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

internal const val FRAMEWORK = "github.com/gblgo/gbl"
internal const val CLI = "$FRAMEWORK/cmd/gbl"
internal data class GoResult(val stdout: String, val stderr: String, val exitCode: Int) {
    fun checked(): String {
        if (exitCode != 0) throw IllegalStateException(GoCli.frameworkMessage(stderr).trim().ifEmpty { "Go command failed ($exitCode)." })
        return stdout
    }
}

@Service(Service.Level.PROJECT)
internal class GoCli(private val project: Project) : Disposable {
    private val active = ConcurrentHashMap.newKeySet<KillableColoredProcessHandler>()
    @Volatile private var disposed = false

    fun executable(directory: Path): String {
        val configured = project.getService(GblSettings::class.java).state.goExecutable
        if (configured.isNotEmpty()) return configured
        val home = com.intellij.openapi.application.ReadAction.computeBlocking<String?, RuntimeException> {
            val module = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByNioFile(directory)?.let {
                com.intellij.openapi.module.ModuleUtilCore.findModuleForFile(it, project)
            }
            GoSdkService.getInstance(project).getSdk(module).sdkRoot?.path
        }
        return if (home.isNullOrEmpty()) "go" else Path.of(home, "bin", if (SystemInfo.isWindows) "go.exe" else "go").toString()
    }

    fun command(directory: Path, arguments: List<String>, environment: Map<String, String> = emptyMap(), inherit: Boolean = true): GeneralCommandLine {
        check(!disposed && !project.isDisposed) { "GBL project is closed." }
        check(TrustedProjects.isProjectTrusted(project)) { "Trust the project before running GBL commands." }
        return GeneralCommandLine(executable(directory)).withParameters(arguments).withWorkDirectory(directory.toFile())
            .withCharset(StandardCharsets.UTF_8).withEnvironment(environment)
            .withParentEnvironmentType(if (inherit) GeneralCommandLine.ParentEnvironmentType.CONSOLE else GeneralCommandLine.ParentEnvironmentType.NONE)
    }

    fun run(directory: Path, arguments: List<String>, environment: Map<String, String> = emptyMap(), inherit: Boolean = true,
            captureStdout: Boolean = true): GoResult {
        ProgressManager.checkCanceled()
        val handler = KillableColoredProcessHandler(command(directory, arguments, environment, inherit))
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

    fun cli(application: GblApplication, action: String, arguments: List<String> = emptyList(), environment: Map<String, String> = emptyMap(),
            inherit: Boolean = true, captureStdout: Boolean = true): GoResult {
        val flags = if (action in setOf("run", "build", "test", "test-source", "debug-flags")) application.flags else emptyList()
        return run(application.directory, listOf("run", CLI, action) + flags + arguments, environment, inherit, captureStdout)
    }

    override fun dispose() {
        disposed = true
        active.forEach { it.killProcess() }
    }

    companion object {
        fun frameworkMessage(text: String): String {
            val diagnostic = "no required module provides package $CLI; to add it:\n\tgo get $CLI"
            val hint = "WARN GBL framework dependency is missing or does not include the CLI.\nTo add it: go get $FRAMEWORK"
            return text.replace(diagnostic, hint).replace(diagnostic.replace("\n", "\r\n"), hint)
        }
    }
}
