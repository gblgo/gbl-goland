package com.github.gblgo.goland

import com.intellij.execution.RunContentExecutor
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.util.SystemInfo
import java.nio.file.Path

internal abstract class GblAction(private val operation: String) : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project?.trustedForGbl() == true
    }
    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        start(project, event.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { it.isInLocalFileSystem }?.path?.let(Path::of))
    }

    fun start(project: Project, active: Path?) {
        if (!project.trustedForGbl()) return
        FileDocumentManager.getInstance().saveAllDocuments()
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
        val cli = project.getService(GoCli::class.java)
        when (operation) {
            "Install or Locate CLI", "Create Run Configurations" -> {
                val executable = cli.resolve(application)
                if (operation == "Install or Locate CLI") service.notify("GBL CLI is ready at $executable")
                service.ensureLaunchers(application, explicit = true)
                service.schedule()
            }
            "Check Annotations" -> service.checkRoutes(application, true)
            "Tests" -> ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) ToolWindowManager.getInstance(project).getToolWindow("GBL")?.show()
            }
            "Debug" -> {
                cli.resolve(application)
                GblExecution.runOnUi {
                    if (!project.isDisposed) {
                        try { GblExecution.launch(project, application, true) }
                        catch (error: Exception) { service.notify(error.message ?: "Could not start GBL debugging.", true) }
                    }
                }
            }
            else -> {
                val line = when (operation) {
                    "Run" -> cli.cliCommand(application, "run", listOf("."))
                    "Build" -> cli.cliCommand(application, "build", listOf("-o", if (SystemInfo.isWindows) "app.exe" else "app", "."))
                    "Run Tests" -> cli.cliCommand(application, "test", listOf("./..."))
                    else -> error("Unknown GBL operation.")
                }
                val handler = KillableColoredProcessHandler(line)
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) handler.killProcess()
                    else {
                        val title = launcherName(project.name, Path.of(requireNotNull(project.basePath)), application.directory,
                            if (operation == "Run Tests") "Test" else operation)
                        RunContentExecutor(project, handler).withTitle(title).withActivateToolWindow(true).run()
                    }
                }
            }
        }
    }
}
internal class GblRunAction : GblAction("Run")
internal class GblDebugAction : GblAction("Debug")
internal class GblBuildAction : GblAction("Build")
internal class GblRunTestsAction : GblAction("Run Tests")
internal class GblCheckRoutesAction : GblAction("Check Annotations")
internal class GblCreateLaunchersAction : GblAction("Create Run Configurations")
internal class GblInstallCliAction : GblAction("Install or Locate CLI")
internal class GblTestsAction : GblAction("Tests")
