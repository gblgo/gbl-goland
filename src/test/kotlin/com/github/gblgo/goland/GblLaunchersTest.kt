package com.github.gblgo.goland

import com.goide.execution.GoBuildingRunConfiguration
import com.goide.execution.application.GoApplicationConfiguration
import com.goide.execution.application.GoApplicationRunConfigurationType
import com.goide.execution.testing.GoTestRunConfiguration
import com.intellij.execution.RunManagerEx
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.util.execution.ParametersListUtil
import java.nio.file.Files
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import java.nio.file.Path

class GblLaunchersTest : HeavyPlatformTestCase() {
    fun testFirstOpenAndRepeatedSetup() {
        val root = Path.of(requireNotNull(project.basePath))
        val app = GblApplication(root, root, listOf("-tags=demo"))
        val manager = RunManagerEx.getInstanceEx(project)
        assertTrue(manager.allSettings.isEmpty())
        val service = project.getService(GblProjectService::class.java)
        service.ensureLaunchers(app)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals("gbl Run ${project.name}", manager.selectedConfiguration?.name)
        val run = manager.findConfigurationByName("gbl Run ${project.name}")!!
        val test = manager.findConfigurationByName("gbl Test ${project.name}")!!
        assertTrue(run.configuration is GoApplicationConfiguration)
        assertTrue(test.configuration is GoTestRunConfiguration)
        for (settings in listOf(run, test)) {
            assertFalse(settings.isTemporary)
            val config = settings.configuration as GoBuildingRunConfiguration<*>
            val task = manager.getBeforeRunTasks(config, GblPrepareTask.ID).single()
            assertTrue(task.isEnabled)
            assertEquals(root, Path.of(task.application))
            assertTrue(config.getGoToolParams().contains("-overlay="))
            assertTrue(config.getGoToolParams().contains("-tags=demo"))
        }
        manager.selectedConfiguration = test
        GblLaunchers.ensure(project, app)
        assertEquals(2, manager.allSettings.size)
        assertEquals(test, manager.selectedConfiguration)
    }

    fun testOrdinaryGoBuildHasNoGblStepAndOldTemplatesAreCleaned() {
        val manager = RunManagerEx.getInstanceEx(project)
        val factory = GoApplicationRunConfigurationType.getInstance().factory
        val settings = manager.createConfiguration("go build ordinary", factory)
        val config = settings.configuration as GoApplicationConfiguration
        manager.addConfiguration(settings)
        assertFalse(GblPrepareTaskProvider(project).createTask(config)!!.isEnabled)
        assertTrue(manager.getBeforeRunTasks(config, GblPrepareTask.ID).none { it.isEnabled })
        val injected = "-race -overlay=C:/.gbl/overlays/old/debug/overlay.json"
        config.setCustomEnvironment(mapOf("GOFLAGS" to injected, "CUSTOM" to "yes"))
        val task = GblPrepareTask().apply {
            isEnabled = true
            originalGoFlags = "-race"
            injectedGoFlags = injected
        }
        manager.setBeforeRunTasks(config, listOf(task))
        val template = manager.getConfigurationTemplate(factory).configuration
        manager.setBeforeRunTasks(template, listOf(GblPrepareTask().apply { isEnabled = true }))
        GblLaunchers.cleanLegacyTasks(project)
        assertTrue(manager.getBeforeRunTasks(config, GblPrepareTask.ID).isEmpty())
        assertTrue(manager.getBeforeRunTasks(template, GblPrepareTask.ID).isEmpty())
        assertEquals(mapOf("GOFLAGS" to "-race", "CUSTOM" to "yes"), config.getCustomEnvironment())
        assertEquals(1, manager.allSettings.size)
    }

    // Exercise discovery and the actual before-run provider with the optional local CLI fixture.
    fun testRealGoProjectSwitchesFromPlainGoToGbl() {
        val cli = System.getenv("GBL_TEST_CLI") ?: return
        val framework = System.getenv("GBL_TEST_FRAMEWORK") ?: return
        val root = Path.of(requireNotNull(project.basePath))
        // The platform fixture may initially have a virtual project root only.
        val directory = Files.createDirectories(root)
        val settings = project.getService(GblSettings::class.java).state
        settings.applicationDirectory = root.relativize(directory).toString()
        settings.goExecutable = "go"
        settings.cliExecutable = cli
        val service = project.getService(GblProjectService::class.java)
        val manager = RunManagerEx.getInstanceEx(project)
        fun <T> background(work: () -> T): T {
            val future = ApplicationManager.getApplication().executeOnPooledThread(java.util.concurrent.Callable { work() })
            return PlatformTestUtil.waitForFuture(future, 30000)
        }

        Files.writeString(directory.resolve("go.mod"), "module shop\n\ngo 1.27\n")
        Files.writeString(directory.resolve("main.go"), "package main\nfunc main() {}\n")
        assertTrue(background { service.discover() }.isEmpty())
        assertTrue(manager.allSettings.isEmpty())
        Files.writeString(directory.resolve("go.mod"), """
            module shop

            go 1.27
            require github.com/gblgo/gbl v0.0.0
            replace github.com/gblgo/gbl => "${framework.replace('\\', '/')}"
        """.trimIndent() + "\n")
        Files.writeString(directory.resolve("main.go"), """
            package main
            import "github.com/gblgo/gbl"
            // @Get("/check")
            func Check() string { return "ok" }
            func main() { gbl.Run() }
        """.trimIndent())
        service.invalidate()
        val app = background { service.discover().single() }
        service.ensureLaunchers(app)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals(2, manager.allSettings.size)
        val provider = GblPrepareTaskProvider(project)
        for (launcher in manager.allSettings) {
            val config = launcher.configuration as GoBuildingRunConfiguration<*>
            val task = manager.getBeforeRunTasks(config, GblPrepareTask.ID).single()
            val env = ExecutionEnvironmentBuilder.create(DefaultRunExecutor.getRunExecutorInstance(), launcher).build()
            val options = config.getGoToolParams()
            assertTrue(background { provider.executeTask(DataContext.EMPTY_CONTEXT, config, env, task) })
            assertEquals(options, config.getGoToolParams())
            val flags = ParametersListUtil.parse(options)
            val command = if (config is GoTestRunConfiguration) listOf("test") + flags + "."
                else listOf("build") + flags + listOf("-o", directory.resolve("demo-app").toString(), ".")
            background { project.getService(GoCli::class.java).run(directory, command).checked() }
        }
    }

    fun testCustomConfigurationWithSameNameIsPreserved() {
        val root = Path.of(requireNotNull(project.basePath))
        val app = GblApplication(root, root, emptyList())
        val manager = RunManagerEx.getInstanceEx(project)
        val custom = manager.createConfiguration("gbl Run ${project.name}", GoApplicationRunConfigurationType.getInstance().factory)
        val config = custom.configuration as GoApplicationConfiguration
        config.setGoToolParams("-race")
        manager.addConfiguration(custom)
        manager.selectedConfiguration = custom
        GblLaunchers.ensure(project, app)
        assertEquals(custom, manager.selectedConfiguration)
        assertEquals("-race", config.getGoToolParams())
        assertTrue(manager.getBeforeRunTasks(config, GblPrepareTask.ID).none { it.isEnabled })
        assertNotNull(manager.findConfigurationByName("gbl Run ${project.name} (2)"))
        assertEquals(3, manager.allSettings.size)
    }
}
