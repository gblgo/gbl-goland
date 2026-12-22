package com.github.gblgo.goland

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
import com.intellij.openapi.progress.ProcessCanceledException
import java.nio.file.Path

internal class GblStatusWidgetFactory : StatusBarWidgetFactory {
    override fun getId() = "GblStatus"
    override fun getDisplayName() = "GBL CLI"
    override fun createWidget(project: Project): StatusBarWidget = GblStatusWidget(project)
}

internal class GblStatusWidget(private val project: Project) : StatusBarWidget, StatusBarWidget.TextPresentation {
    private var bar: StatusBar? = null
    private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    @Volatile private var text = "GBL"
    @Volatile private var ready = false
    @Volatile private var tooltip = "Locate the standalone GBL CLI"
    @Volatile private var disposed = false
    private var revision = 0L
    override fun ID() = "GblStatus"
    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this
    override fun getText() = text
    override fun getAlignment() = 0.5f
    private fun selectedFile() = FileEditorManager.getInstance(project).selectedFiles.firstOrNull { it.isInLocalFileSystem }?.path?.let(Path::of)
    override fun getTooltipText() = tooltip
    override fun getClickConsumer() = Consumer<MouseEvent> {
        if (ready) ToolWindowManager.getInstance(project).getToolWindow("GBL")?.show()
        else GblInstallCliAction().start(project, selectedFile())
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
        ready = false
        if (!project.trustedForGbl()) {
            text = "GBL: Untrusted"
            tooltip = "Trust the project before using the GBL CLI."
            bar?.updateWidget(ID())
            return
        }
        text = "GBL: Checking"
        tooltip = "Checking the application and standalone GBL CLI"
        bar?.updateWidget(ID())
        val file = selectedFile()
        alarm.addRequest({
            var value = "GBL"
            var detail = "Open an application module that depends on GBL."
            var current = false
            try {
                val applications = project.getService(GblProjectService::class.java).discover()
                val application = file?.let { path -> applications.filter { within(it.directory, path) }.maxByOrNull { it.directory.nameCount } }
                    ?: applications.firstOrNull()
                if (application != null) {
                    val executable = project.getService(GoCli::class.java).resolve(application)
                    current = true
                    value = "GBL: Ready"
                    detail = "GBL CLI: $executable. Open Test Explorer."
                }
            } catch (cancelled: ProcessCanceledException) { throw cancelled }
            catch (error: Exception) {
                value = "GBL: Retry setup"
                detail = error.message ?: "Could not locate the GBL CLI."
            }
            ApplicationManager.getApplication().invokeLater {
                if (!disposed && !project.isDisposed && request == revision) {
                    ready = current
                    text = value
                    tooltip = detail
                    bar?.updateWidget(ID())
                }
            }
        }, 200)
    }
    override fun dispose() { disposed = true; alarm.cancelAllRequests(); bar = null }
}
