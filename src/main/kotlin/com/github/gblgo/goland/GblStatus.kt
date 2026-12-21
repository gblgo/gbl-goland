package com.github.gblgo.goland

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.util.Consumer
import com.intellij.util.Alarm
import java.awt.event.MouseEvent
import java.nio.file.Path

internal class GblStatusWidgetFactory : StatusBarWidgetFactory {
    override fun getId() = "GblStatus"
    override fun getDisplayName() = "GBL launcher"
    override fun createWidget(project: Project): StatusBarWidget = GblStatusWidget(project)
}

internal class GblStatusWidget(private val project: Project) : StatusBarWidget, StatusBarWidget.TextPresentation {
    private var bar: StatusBar? = null
    private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    @Volatile private var text = "GBL"
    @Volatile private var ready = false
    @Volatile private var disposed = false
    private var revision = 0L
    override fun ID() = "GblStatus"
    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this
    override fun getText() = text
    override fun getAlignment() = 0.5f
    override fun getTooltipText() = if (ready) "GBL launcher is ready. Open GBL tests and commands." else "Initialize or update the project's GBL launcher."
    override fun getClickConsumer() = Consumer<MouseEvent> {
        if (ready) ToolWindowManager.getInstance(project).getToolWindow("GBL")?.show()
        else GblInitializeAction().actionPerformed(com.intellij.openapi.actionSystem.AnActionEvent.createEvent(
            com.intellij.openapi.actionSystem.DataContext { key ->
                if (com.intellij.openapi.actionSystem.CommonDataKeys.PROJECT.`is`(key)) project else null
            }, null, "GblStatus", com.intellij.openapi.actionSystem.ActionUiKind.NONE, null))
    }
    override fun install(statusBar: StatusBar) {
        bar = statusBar
        val connection = project.messageBus.connect(this)
        connection.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun selectionChanged(event: FileEditorManagerEvent) { refresh() }
        })
        connection.subscribe(GblProjectService.INPUTS_CHANGED, object : GblInputsListener {
            override fun changed(saved: Boolean) { if (saved) refresh() }
        })
        refresh()
    }
    private fun refresh() {
        val request = ++revision
        alarm.cancelAllRequests()
        if (!TrustedProjects.isProjectTrusted(project)) { text = "GBL: Untrusted"; bar?.updateWidget(ID()); return }
        text = "GBL: Checking"; bar?.updateWidget(ID())
        val file = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()?.path?.let(Path::of)
        alarm.addRequest({
            var value = "GBL"
            var current = false
            try {
                val applications = project.getService(GblProjectService::class.java).discover()
                val application = file?.let { path -> applications.filter { within(it.directory, path) }.maxByOrNull { it.directory.nameCount } }
                    ?: applications.firstOrNull()
                if (application != null) {
                    current = project.getService(GoCli::class.java).cli(application, "check-launcher").checked().trim() == "up-to-date"
                    value = if (current) "GBL: Ready" else "GBL: Initialize launcher"
                }
            } catch (error: Exception) { value = "GBL: Unavailable" }
            ApplicationManager.getApplication().invokeLater {
                if (!disposed && !project.isDisposed && request == revision) { ready = current; text = value; bar?.updateWidget(ID()) }
            }
        }, 200)
    }
    override fun dispose() { disposed = true; alarm.cancelAllRequests(); bar = null }
}
