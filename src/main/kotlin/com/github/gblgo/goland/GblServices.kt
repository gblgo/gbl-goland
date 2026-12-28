package com.github.gblgo.goland

import com.intellij.execution.ExecutionListener
import com.intellij.execution.ExecutionManager
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import java.nio.file.Path
import java.util.IdentityHashMap
import javax.swing.ListSelectionModel

/** Each service keeps its native Go debugger, working directory and GBL overlay. */
internal class GblDebugServicesAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(event: AnActionEvent) {
        val project = event.project
        event.presentation.isEnabled = project?.trustedForGbl() == true &&
            project.getService(GblServices::class.java).active.not()
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        if (!project.trustedForGbl()) return
        FileDocumentManager.getInstance().saveAllDocuments()
        val service = project.getService(GblProjectService::class.java)
        service.background("Finding GBL services") {
            val applications = service.discoverServices()
            check(applications.size >= 2) { "Open at least two GBL application main packages." }
            GblExecution.runOnUi {
                if (!project.trustedForGbl()) return@runOnUi
                JBPopupFactory.getInstance().createPopupChooserBuilder(applications)
                    .setTitle("Select services with distinct ports (Ctrl/Cmd or Shift, then Enter)")
                    .setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
                    .setItemsChosenCallback { chosen ->
                        if (chosen.size < 2) service.notify("Select at least two GBL services.", true)
                        else service.background("Preparing GBL services") {
                            val cli = project.getService(GoCli::class.java)
                            chosen.forEach { cli.resolve(it) }
                            GblExecution.runOnUi {
                                if (project.trustedForGbl()) project.getService(GblServices::class.java).launch(chosen.toList())
                            }
                        }
                    }.createPopup().showCenteredInCurrentWindow(project)
            }
        }
    }
}

internal class GblStopServicesAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project?.getServiceIfCreated(GblServices::class.java)?.active == true
    }
    override fun actionPerformed(event: AnActionEvent) {
        event.project?.getServiceIfCreated(GblServices::class.java)?.stop()
    }
}

/**
 * Track only configurations created by the current group. Comparing object
 * identity protects independently launched configurations with the same name.
 * Execution events may arrive on background threads, so all mutations use EDT.
 */
@Service(Service.Level.PROJECT)
internal class GblServices(private val project: Project) : Disposable {
    private val pending = IdentityHashMap<RunProfile, ProcessHandler?>()
    private var stopping = false
    @Volatile var active = false
        private set

    init {
        project.messageBus.connect(this).subscribe(ExecutionManager.EXECUTION_TOPIC, object : ExecutionListener {
            override fun processStarted(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler) {
                GblExecution.runOnUi {
                    if (!pending.containsKey(env.runProfile)) return@runOnUi
                    pending[env.runProfile] = handler
                    if (stopping && !handler.isProcessTerminated) handler.destroyProcess()
                }
            }

            override fun processNotStarted(executorId: String, env: ExecutionEnvironment) {
                GblExecution.runOnUi { finished(env.runProfile, true) }
            }

            override fun processTerminated(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler, exitCode: Int) {
                GblExecution.runOnUi { finished(env.runProfile, exitCode != 0) }
            }
        })
    }

    /** Build the launchers before starting any process. Do not persist or edit user configurations. */
    fun launch(applications: List<GblApplication>) {
        if (active || !project.trustedForGbl()) return
        val service = project.getService(GblProjectService::class.java)
        val root = Path.of(requireNotNull(project.basePath))
        try {
            val launches = applications.distinctBy { it.directory }.map { app ->
                val title = launcherName(project.name, root, app.directory, "Debug Services")
                val settings = GblExecution.configuration(project, app, false, app.directory, emptyList(), title)
                settings.configuration.isAllowRunningInParallel = true
                val executor = DefaultDebugExecutor.getDebugExecutorInstance()
                settings.configuration to ExecutionEnvironmentBuilder.create(executor, settings)
            }
            require(launches.size >= 2) { "Select at least two GBL services." }
            stopping = false
            active = true
            for ((profile, builder) in launches) {
                pending[profile] = null
                try { builder.buildAndExecute() }
                catch (error: Exception) { pending.remove(profile); throw error }
            }
        } catch (error: Exception) {
            stop()
            service.notify(error.message ?: "Could not start GBL services.", true)
        }
    }

    private fun finished(profile: RunProfile, failed: Boolean) {
        if (!pending.containsKey(profile)) return
        pending.remove(profile)
        active = pending.isNotEmpty()
        if (failed && !stopping) {
            stop()
            project.getService(GblProjectService::class.java).notify("GBL service stopped unexpectedly: ${profile.name}", true)
        }
    }

    /** Pending launches are stopped as soon as their process handler becomes available. */
    fun stop() {
        stopping = true
        active = pending.isNotEmpty()
        for (handler in pending.values.filterNotNull()) {
            if (!handler.isProcessTerminated && !handler.isProcessTerminating) handler.destroyProcess()
        }
    }

    override fun dispose() { active = false }
}
