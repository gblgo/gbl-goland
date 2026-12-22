package com.github.gblgo.goland

import com.goide.execution.GoBuildingRunConfiguration
import com.goide.execution.application.GoApplicationConfiguration
import com.goide.execution.testing.GoTestRunConfiguration
import com.goide.execution.application.GoApplicationRunConfigurationType
import com.goide.execution.testing.GoTestRunConfigurationType
import com.intellij.util.execution.ParametersListUtil
import com.intellij.execution.RunManagerEx
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.openapi.project.Project
import java.nio.file.Path

internal fun launcherName(projectName: String, root: Path, directory: Path, operation: String): String {
    val relative = root.relativize(directory).toString().replace('\\', '/')
    val suffix = if (relative.isEmpty()) "" else " ($relative)"
    return "gbl $operation $projectName$suffix"
}

internal fun availableName(title: String, used: Set<String>): String {
    if (title !in used) return title
    return generateSequence(2) { it + 1 }.map { "$title ($it)" }.first { it !in used }
}

/** Only touch RunManager on the UI thread. Never edit an existing user configuration. */
internal object GblLaunchers {
    /** Remove only tasks inherited from 0.1.0. Preserve custom flags and all other steps. */
    fun cleanLegacyTasks(project: Project) {
        if (!project.trustedForGbl()) return
        val manager = RunManagerEx.getInstanceEx(project)
        val templates = listOf(GoApplicationRunConfigurationType.getInstance().factory,
            GoTestRunConfigurationType.getInstance().factory).map { manager.getConfigurationTemplate(it) }
        // Read the saved configurations first because they can inherit their template's steps.
        for (settings in manager.allSettings + templates) {
            val config = settings.configuration as? GoBuildingRunConfiguration<*> ?: continue
            val tasks = manager.getBeforeRunTasks(config)
            val inherited = tasks.filterIsInstance<GblPrepareTask>().filter { it.application.isEmpty() && it.program.isEmpty() }
            if (inherited.isEmpty()) continue
            for (task in inherited) {
                val env = config.getCustomEnvironment().toMutableMap()
                val flags = task.injectedGoFlags
                if (flags.isNotEmpty() && flags == env["GOFLAGS"] && flags.isPluginOverlay()) {
                    val original = task.originalGoFlags
                    if (original == null) env.remove("GOFLAGS") else env["GOFLAGS"] = original
                    config.setCustomEnvironment(env)
                }
                val option = task.overlayOption
                if (option.isPluginOverlay()) {
                    val args = ParametersListUtil.parse(config.getGoToolParams())
                    if (option in args) config.setGoToolParams(ParametersListUtil.join(args - option))
                }
            }
            manager.setBeforeRunTasks(config, tasks.filterNot { it in inherited })
        }
    }

    private fun String.isPluginOverlay() = contains("-overlay=") && replace('\\', '/').contains("/.gbl/overlays/")

    fun ensure(project: Project, application: GblApplication, explicit: Boolean = false) {
        if (!project.trustedForGbl()) return
        val root = Path.of(project.basePath ?: return).toAbsolutePath().normalize()
        val manager = RunManagerEx.getInstanceEx(project)
        val previous = manager.selectedConfiguration
        val selected = previous?.configuration as? GoApplicationConfiguration
        val select = explicit || previous == null || (selected != null && selected.isGeneratedName &&
            selected.getWorkingDirectory().matchesDirectory(application.directory) &&
            selected.getDirectoryPath().matchesDirectory(application.directory) &&
            selected.getGoToolParams().isBlank())
        fun findOrCreate(testing: Boolean): RunnerAndConfigurationSettings {
            val existing = manager.allSettings.firstOrNull { settings ->
                val config = settings.configuration as? GoBuildingRunConfiguration<*> ?: return@firstOrNull false
                if (settings.isTemporary || (if (testing) config !is GoTestRunConfiguration else config !is GoApplicationConfiguration))
                    return@firstOrNull false
                val task = manager.getBeforeRunTasks(config, GblPrepareTask.ID).firstOrNull()
                if (task != null && task.overlayKey.isNotEmpty() && task.application.matchesDirectory(application.directory) &&
                    task.program.matchesDirectory(application.directory)) return@firstOrNull true
                // "gbl init --goland" already installed a working shared configuration.
                config.getWorkingDirectory().matchesDirectory(application.directory) &&
                    config.getDirectoryPath().matchesDirectory(application.directory) &&
                    config.getGoToolParams().replace('\\', '/').contains("/.gbl/overlays/") &&
                    manager.getBeforeRunTasks(config).any { it.providerId.toString() == "GoBeforeRunTask" }
            }
            if (existing != null) return existing
            val title = launcherName(project.name, root, application.directory, if (testing) "Test" else "Run")
            val name = availableName(title, manager.allSettings.mapTo(mutableSetOf()) { it.name })
            val settings = GblExecution.configuration(project, application, testing, application.directory, emptyList(), name)
            manager.addConfiguration(settings)
            return settings
        }
        val run = findOrCreate(false)
        val test = findOrCreate(true)
        if (select) manager.selectedConfiguration = run
        if (explicit) project.getService(GblProjectService::class.java)
            .notify("Run and debug with '${run.name}'. Run tests with '${test.name}'.")
    }

    private fun String?.matchesDirectory(directory: Path): Boolean =
        !isNullOrBlank() && runCatching { Path.of(this).normalize() == directory }.getOrDefault(false)
}
