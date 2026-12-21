package com.github.gblgo.goland

import com.goide.psi.GoFunctionDeclaration
import com.intellij.execution.lineMarker.RunLineMarkerContributor
import com.intellij.icons.AllIcons
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.psi.PsiElement
import java.nio.file.Path

internal class GblRunLineMarker : RunLineMarkerContributor() {
    override fun getInfo(element: PsiElement): Info? {
        val function = element.parent as? GoFunctionDeclaration ?: return null
        if (function.identifier !== element) return null
        val file = function.containingFile
        val name = function.name ?: return null
        val testing = file.name.endsWith("_test.go") && GoSource.tests(file.text).any { it.name == name }
        if (name != "main" && !testing) return null
        return Info(AllIcons.RunConfigurations.TestState.Run, arrayOf(action(element, name, testing, false), action(element, name, testing, true)))
    }

    private fun action(element: PsiElement, name: String, testing: Boolean, debug: Boolean): AnAction =
        object : AnAction(if (debug) "Debug with GBL" else "Run with GBL") {
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
            override fun update(event: AnActionEvent) {
                event.presentation.isEnabled = element.isValid && TrustedProjects.isProjectTrusted(element.project)
            }
            override fun actionPerformed(event: AnActionEvent) {
                val project = event.project ?: return
                val path = element.containingFile.virtualFile?.path?.let(Path::of) ?: return
                FileDocumentManager.getInstance().saveAllDocuments()
                val service = project.getService(GblProjectService::class.java)
                service.background(if (debug) "Preparing GBL debugging" else "Preparing GBL run") {
                    val application = service.discover().filter { within(it.directory, path) }.maxByOrNull { it.directory.nameCount }
                        ?: error("This file does not belong to a GBL application main package.")
                    GblLaunchers.ensure(project, application)
                    ApplicationManager.getApplication().invokeLater {
                        if (!project.isDisposed) {
                            try { GblExecution.launch(project, application, debug, testing, if (testing) path.parent else application.directory,
                                if (testing) listOf(name) else emptyList()) }
                            catch (error: Exception) { service.notify(error.message ?: "Could not launch GBL.", true) }
                        }
                    }
                }
            }
        }
}
