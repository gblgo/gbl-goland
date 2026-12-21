package com.github.gblgo.goland

import com.goide.execution.GoBuildingRunConfiguration
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.vfs.LocalFileSystem
import com.goide.execution.application.GoApplicationRunConfigurationType
import com.goide.execution.testing.GoTestRunConfiguration
import com.goide.execution.testing.GoTestRunConfigurationType
import com.google.gson.Gson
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
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal class GblPrepareTask : BeforeRunTask<GblPrepareTask>(ID) {
    var application = ""
    var program = ""
    var originalGoFlags: String? = null
    var injectedGoFlags = ""
    var overlayOption = ""
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun readExternal(element: Element) {
        super.readExternal(element)
        application = element.getAttributeValue("application") ?: ""
        program = element.getAttributeValue("program") ?: ""
        originalGoFlags = element.getAttributeValue("originalGoFlags")
        injectedGoFlags = element.getAttributeValue("injectedGoFlags") ?: ""
        overlayOption = element.getAttributeValue("overlayOption") ?: ""
    }
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun writeExternal(element: Element) {
        super.writeExternal(element)
        element.setAttribute("application", application)
        element.setAttribute("program", program)
        if (originalGoFlags == null) element.removeAttribute("originalGoFlags")
        else element.setAttribute("originalGoFlags", originalGoFlags!!)
        element.setAttribute("injectedGoFlags", injectedGoFlags)
        element.setAttribute("overlayOption", overlayOption)
    }
    companion object { val ID: Key<GblPrepareTask> = Key.create("GblPrepareRoutes") }
}

internal class GblPrepareTaskProvider(private val project: Project) : BeforeRunTaskProvider<GblPrepareTask>() {
    override fun getId() = GblPrepareTask.ID
    override fun getName() = "Prepare GBL routes"
    override fun getDescription(task: GblPrepareTask) = "Generate annotated routes using the project's GBL CLI"
    override fun isConfigurable() = false
    override fun createTask(runConfiguration: RunConfiguration): GblPrepareTask? =
        if (runConfiguration is GoBuildingRunConfiguration<*>) GblPrepareTask().apply { isEnabled = true } else null

    override fun executeTask(context: DataContext, configuration: RunConfiguration, environment: ExecutionEnvironment, task: GblPrepareTask): Boolean {
        val config = configuration as? GoBuildingRunConfiguration<*> ?: return false
        val service = project.getService(GblProjectService::class.java)
        try {
            val program = Path.of(task.program.ifEmpty { config.directoryPath.ifEmpty { config.workingDirectory } })
            val application = service.discover().firstOrNull {
                if (task.application.isEmpty()) within(it.directory, program) else it.directory == Path.of(task.application)
            } ?: error("Select a GBL main package for this run configuration.")
            val cli = project.getService(GoCli::class.java)
            val flags = ParametersListUtil.parse(config.goToolParams).filterNot { task.overlayOption.isNotEmpty() && it == task.overlayOption }
            require(flags.none { it == "-overlay" || it.startsWith("-overlay=") || it == "-C" || it.startsWith("-C=") }) {
                "GBL configurations require package directories without a custom overlay."
            }
            val env = config.customEnvironment.toMutableMap()
            if (task.injectedGoFlags.isNotEmpty() && env["GOFLAGS"] == task.injectedGoFlags) {
                if (task.originalGoFlags == null) env.remove("GOFLAGS") else env["GOFLAGS"] = task.originalGoFlags!!
            }
            task.originalGoFlags = env["GOFLAGS"]
            task.injectedGoFlags = ""
            task.overlayOption = ""
            config.goToolParams = ParametersListUtil.join(flags)
            config.customEnvironment = env
            if (config is GoTestRunConfiguration && environment.executor.id != DefaultDebugExecutor.EXECUTOR_ID) {
                val source = cli.cli(application.copy(flags = flags), "test-source", environment = env, inherit = config.isPassParentEnvironment).checked()
                if (source.isNotEmpty()) {
                    task.overlayOption = "-overlay=${testManifest(application.directory, source)}"
                    config.goToolParams = ParametersListUtil.join(flags + task.overlayOption)
                }
            } else {
                val generated = cli.cli(application.copy(flags = flags), "debug-flags", listOf("--", program.toString()), env, config.isPassParentEnvironment).checked().trim()
                if (generated.isNotEmpty()) {
                    env["GOFLAGS"] = generated
                    task.injectedGoFlags = generated
                    config.customEnvironment = env
                }
            }
            return true
        } catch (cancelled: ProcessCanceledException) { throw cancelled }
        catch (error: Exception) { service.notify(error.message ?: "Could not prepare GBL routes.", true); return false }
    }

    companion object {
        fun testManifest(application: Path, source: String,
                         root: Path = Path.of(System.getProperty("user.home"), ".gbl", "overlays", "goland-plugin")): Path {
            val hash = MessageDigest.getInstance("SHA-256").digest((application.toAbsolutePath().toString() + "\u0000" + source).toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val cache = root.resolve(hash)
            Files.createDirectories(cache)
            val generated = cache.resolve("zz_gbl_routes_test.go")
            val manifest = cache.resolve("overlay.json")
            val mapping = Gson().toJson(mapOf("Replace" to mapOf(application.resolve("zz_gbl_routes_test.go").toString() to generated.toString())))
            for ((file, content) in listOf(generated to source, manifest to mapping)) {
                if (Files.exists(file)) continue
                val staged = Files.createTempFile(cache, "gbl-", ".tmp")
                try {
                    Files.writeString(staged, content)
                    Files.move(staged, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                } finally { Files.deleteIfExists(staged) }
            }
            return manifest
        }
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
        val settings = configuration(project, application, testing, directory, selected)
        manager.setTemporaryConfiguration(settings)
        manager.selectedConfiguration = settings
        val executor = if (debug) DefaultDebugExecutor.getDebugExecutorInstance() else DefaultRunExecutor.getRunExecutorInstance()
        ExecutionEnvironmentBuilder.create(executor, settings).buildAndExecute()
    }

    fun configuration(project: Project, application: GblApplication, testing: Boolean, directory: Path,
                      names: Collection<String>): com.intellij.execution.RunnerAndConfigurationSettings {
        val manager = RunManager.getInstance(project)
        val title = if (testing) "GBL Tests: ${directory.fileName}" else "GBL: ${application.directory.fileName}"
        val factory = if (testing) GoTestRunConfigurationType.getInstance().factory else GoApplicationRunConfigurationType.getInstance().factory
        val settings = manager.createConfiguration(title, factory)
        val config = settings.configuration as GoBuildingRunConfiguration<*>
        config.isAllowRunningInParallel = false
        config.kind = if (testing) GoBuildingRunConfiguration.Kind.PACKAGE else GoBuildingRunConfiguration.Kind.DIRECTORY
        val module = ReadAction.computeBlocking<com.intellij.openapi.module.Module?, RuntimeException> {
            LocalFileSystem.getInstance().findFileByNioFile(directory)?.let { ModuleUtilCore.findModuleForFile(it, project) }
        }
        if (module != null) config.setModule(module)
        config.directoryPath = directory.toString()
        config.rootDirectory = application.directory.toString()
        config.`package` = if (directory == application.directory) "." else "./" + application.directory.relativize(directory).toString().replace('\\', '/')
        config.workingDirectory = application.directory.toString()
        config.isUseCustomBuildTags = true
        config.goToolParams = ParametersListUtil.join(application.flags)
        if (config is GoTestRunConfiguration && names.isNotEmpty()) {
            config.pattern = GoSource.testFilter(names)
        }
        val task = GblPrepareTask().apply {
            isEnabled = true
            this.application = application.directory.toString()
            this.program = directory.toString()
        }
        RunManagerEx.getInstanceEx(project).setBeforeRunTasks(config, listOf(task))
        return settings
    }

    fun runOnUi(work: () -> Unit) {
        ApplicationManager.getApplication().invokeLater(work)
    }
}
