package com.github.gblgo.goland

import com.intellij.execution.RunContentExecutor
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.wm.ToolWindowManager
import java.nio.file.Path

internal object GblLaunchers {
    private val locks = java.util.concurrent.ConcurrentHashMap<Path, Any>()
    fun ensure(project: Project, application: GblApplication, explicit: Boolean = false): Boolean = synchronized(locks.computeIfAbsent(application.directory) { Any() }) {
        val cli = project.getService(GoCli::class.java)
        fun current(): Boolean = when (val status = cli.cli(application, "check-launcher").checked().trim()) {
            "up-to-date" -> true
            "outdated" -> false
            else -> error("Unexpected GBL launcher status: $status")
        }
        if (current()) return true
        if (!cli.cli(application, "help").checked().contains("--goland")) {
            if (explicit) project.getService(GblProjectService::class.java).notify("Update the project's GBL dependency to install the launcher without creating GoLand files.")
            return false
        }
        val output = cli.cli(application, "init").checked()
        check(current()) { "GBL launcher was not updated successfully." }
        if (output.contains("Open a new terminal")) project.getService(GblProjectService::class.java)
            .notify("GBL launcher is ready. Restart external terminals to pick up PATH changes.")
        project.getService(GblProjectService::class.java).publishInputs(true)
        true
    }
}

internal abstract class GblAction(private val operation: String) : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project?.let { !it.isDisposed && TrustedProjects.isProjectTrusted(it) } == true
    }
    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        FileDocumentManager.getInstance().saveAllDocuments()
        val active = event.getData(CommonDataKeys.VIRTUAL_FILE)?.path?.let(Path::of)
        val service = project.getService(GblProjectService::class.java)
        service.background("GBL: $operation") {
            val applications = service.discover()
            val preferred = active?.let { file -> applications.filter { within(it.directory, file) }.maxByOrNull { it.directory.nameCount } }
            val chosen = preferred ?: applications.singleOrNull()
            if (chosen != null) execute(project, chosen)
            else {
                check(applications.isNotEmpty()) { "Open a Go module that depends on GBL and contains a main package." }
                ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed) JBPopupFactory.getInstance().createPopupChooserBuilder(applications)
                        .setTitle("Select GBL application").setItemChosenCallback { application ->
                            service.background("GBL: $operation") { execute(project, application) }
                        }.createPopup().showCenteredInCurrentWindow(project)
                }
            }
        }
    }

    private fun execute(project: Project, application: GblApplication) {
        val service = project.getService(GblProjectService::class.java)
        when (operation) {
            "Initialize Launcher" -> GblLaunchers.ensure(project, application, true)
            "Check Routes" -> service.checkRoutes(application, true)
            "Tests" -> ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) ToolWindowManager.getInstance(project).getToolWindow("GBL")?.show()
            }
            "Debug" -> {
                GblLaunchers.ensure(project, application)
                GblExecution.runOnUi {
                    if (!project.isDisposed) {
                        try { GblExecution.launch(project, application, true) }
                        catch (error: Exception) { service.notify(error.message ?: "Could not start GBL debugging.", true) }
                    }
                }
            }
            else -> {
                GblLaunchers.ensure(project, application)
                val arguments = when (operation) {
                    "Run" -> listOf("run", CLI, "run") + application.flags + "."
                    "Build" -> listOf("run", CLI, "build") + application.flags + listOf("-o", if (com.intellij.openapi.util.SystemInfo.isWindows) "app.exe" else "app", ".")
                    else -> error("Unknown GBL operation.")
                }
                val handler = KillableColoredProcessHandler(project.getService(GoCli::class.java).command(application.directory, arguments))
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) handler.killProcess()
                    else RunContentExecutor(project, handler).withTitle("GBL $operation").withActivateToolWindow(true).run()
                }
            }
        }
    }
}
internal class GblRunAction : GblAction("Run")
internal class GblDebugAction : GblAction("Debug")
internal class GblBuildAction : GblAction("Build")
internal class GblCheckRoutesAction : GblAction("Check Routes")
internal class GblInitializeAction : GblAction("Initialize Launcher")
internal class GblTestsAction : GblAction("Tests")
