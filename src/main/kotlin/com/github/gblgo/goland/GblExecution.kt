package com.github.gblgo.goland

import com.goide.execution.GoBuildingRunConfiguration
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.vfs.LocalFileSystem
import com.goide.execution.application.GoApplicationRunConfigurationType
import com.goide.execution.testing.GoTestRunConfiguration
import com.goide.execution.testing.GoTestRunConfigurationType
import com.intellij.execution.BeforeRunTask
import com.intellij.execution.BeforeRunTaskProvider
import com.intellij.execution.RunManager
import com.intellij.execution.RunManagerEx
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.util.execution.ParametersListUtil
import org.jdom.Element
import java.nio.file.Path

internal class GblPrepareTask : BeforeRunTask<GblPrepareTask>(ID) {
    var application = ""
    var program = ""
    var overlayKey = ""
    // Read-only migration metadata. New configurations never mutate GOFLAGS.
    var injectedGoFlags = ""
    var originalGoFlags: String? = null
    var overlayOption = ""
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun readExternal(element: Element) {
        super.readExternal(element)
        injectedGoFlags = element.getAttributeValue("injectedGoFlags").orEmpty()
        originalGoFlags = element.getAttributeValue("originalGoFlags")
        overlayOption = element.getAttributeValue("overlayOption").orEmpty()
        application = element.getAttributeValue("application") ?: ""
        program = element.getAttributeValue("program") ?: ""
        overlayKey = element.getAttributeValue("overlayKey") ?: ""
    }
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun writeExternal(element: Element) {
        super.writeExternal(element)
        element.setAttribute("application", application)
        element.setAttribute("program", program)
        element.setAttribute("overlayKey", overlayKey)
    }
    companion object { val ID: Key<GblPrepareTask> = Key.create("GblPrepareRoutes") }
}

internal class GblPrepareTaskProvider(private val project: Project) : BeforeRunTaskProvider<GblPrepareTask>() {
    override fun getId() = GblPrepareTask.ID
    override fun getName() = "Prepare GBL routes"
    override fun getDescription(task: GblPrepareTask) = "Generate annotated routes using the standalone GBL CLI"
    override fun isConfigurable() = false
    // A task returned as enabled here would be inherited by ordinary Go run templates.
    override fun createTask(runConfiguration: RunConfiguration): GblPrepareTask? =
        if (runConfiguration is GoBuildingRunConfiguration<*>) GblPrepareTask().apply { isEnabled = false } else null

    override fun executeTask(context: DataContext, configuration: RunConfiguration, environment: ExecutionEnvironment, task: GblPrepareTask): Boolean {
        // Version 0.1.0 could attach an empty task to a regular Go configuration.
        if (task.application.isEmpty()) return true
        val config = configuration as? GoBuildingRunConfiguration<*> ?: return false
        val service = project.getService(GblProjectService::class.java)
        try {
            val application = service.discover().firstOrNull { it.directory == Path.of(task.application) }
                ?: error("Select a GBL main package for this run configuration.")
            val overlay = GblOverlay(application.directory, config is GoTestRunConfiguration, task.overlayKey)
            val flags = overlay.buildFlags(ParametersListUtil.parse(config.getGoToolParams()))
            val cli = project.getService(GoCli::class.java)
            val source = cli.cli(application.copy(flags = flags), "test-source",
                environment = config.getCustomEnvironment(), inherit = config.isPassParentEnvironment()).checked()
            overlay.publish(source)
            return true
        } catch (cancelled: ProcessCanceledException) { throw cancelled }
        catch (error: Exception) { service.notify(error.message ?: "Could not prepare GBL routes.", true); return false }
    }
}

internal object GblExecution {
    fun launch(project: Project, application: GblApplication, debug: Boolean, testing: Boolean = false,
               directory: Path = application.directory, names: Collection<String> = emptyList()) {
        val selected = names.distinct().filter { name -> names.none { parent -> parent != name && name.startsWith("$parent/") } }
        if (selected.size > 1 && selected.any { '/' in it }) {
            selected.forEach { launch(project, application, debug, testing, directory, listOf(it)) }
            return
        }
        val manager = RunManager.getInstance(project)
        val operation = if (testing) "Test" else if (debug) "Debug" else "Run"
        val label = launcherName(project.name, Path.of(requireNotNull(project.basePath)), directory, operation)
        val title = if (selected.isEmpty()) label else "$label - ${selected.joinToString()}"
        val settings = configuration(project, application, testing, directory, selected,
            availableName(title, manager.allSettings.mapTo(mutableSetOf()) { it.name }), temporary = true)
        manager.setTemporaryConfiguration(settings)
        manager.selectedConfiguration = settings
        val executor = if (debug) DefaultDebugExecutor.getDebugExecutorInstance() else DefaultRunExecutor.getRunExecutorInstance()
        ExecutionEnvironmentBuilder.create(executor, settings).buildAndExecute()
    }

    fun configuration(project: Project, application: GblApplication, testing: Boolean, directory: Path,
                      names: Collection<String>, title: String, temporary: Boolean = false): com.intellij.execution.RunnerAndConfigurationSettings {
        val manager = RunManager.getInstance(project)
        val factory = if (testing) GoTestRunConfigurationType.getInstance().factory else GoApplicationRunConfigurationType.getInstance().factory
        val settings = manager.createConfiguration(title, factory)
        val config = settings.configuration as GoBuildingRunConfiguration<*>
        config.setAllowRunningInParallel(false)
        config.setKind(if (testing && temporary) GoBuildingRunConfiguration.Kind.PACKAGE else GoBuildingRunConfiguration.Kind.DIRECTORY)
        val module = ReadAction.compute<com.intellij.openapi.module.Module?, RuntimeException> {
            LocalFileSystem.getInstance().findFileByNioFile(directory)?.let { ModuleUtilCore.findModuleForFile(it, project) }
        }
        if (module != null) config.setModule(module)
        config.setDirectoryPath(directory.toString())
        config.setRootDirectory(application.directory.toString())
        config.setPackage(if (directory == application.directory) "." else "./" + application.directory.relativize(directory).toString().replace('\\', '/'))
        config.setWorkingDirectory(application.directory.toString())
        config.setUseCustomBuildTags(true)
        if (config is GoTestRunConfiguration && names.isNotEmpty()) {
            config.setPattern(GoSource.testFilter(names))
        }
        val task = GblPrepareTask().apply {
            isEnabled = true
            this.application = application.directory.toString()
            this.program = directory.toString()
            overlayKey = (listOf(title) + application.flags).joinToString("|")
        }
        val overlay = GblOverlay(application.directory, testing, task.overlayKey)
        config.setGoToolParams(ParametersListUtil.join(application.flags + overlay.option))
        RunManagerEx.getInstanceEx(project).setBeforeRunTasks(config, listOf(task))
        return settings
    }

    fun runOnUi(work: () -> Unit) {
        ApplicationManager.getApplication().invokeLater(work)
    }
}
