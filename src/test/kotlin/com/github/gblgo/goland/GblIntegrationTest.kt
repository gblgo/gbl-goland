package com.github.gblgo.goland

import com.goide.execution.GoBuildingRunConfiguration
import com.goide.execution.testing.GoTestRunConfiguration
import com.goide.sdk.GoSdk
import com.goide.sdk.GoSdkService
import com.intellij.execution.RunManagerEx
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.registerOrReplaceServiceInstance
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit

class GblIntegrationTest : BasePlatformTestCase() {
    override fun createTempDirTestFixture() = com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl()

    override fun setUp() {
        super.setUp()
        val processService = Class.forName("com.intellij.execution.process.LocalProcessServiceImpl").getDeclaredConstructor().newInstance()
            as com.intellij.execution.process.LocalProcessService
        ApplicationManager.getApplication().registerOrReplaceServiceInstance(
            com.intellij.execution.process.LocalProcessService::class.java, processService, ApplicationManager.getApplication())
        val root = myFixture.tempDirFixture.getFile("")!!
        com.intellij.testFramework.PsiTestUtil.addContentRoot(module, root)
        com.intellij.testFramework.PsiTestUtil.addSourceRoot(module, root)
    }

    fun testCliAndNativeConfigurationPreparation() {
        val root = Path.of(myFixture.tempDirFixture.tempDirPath).toAbsolutePath()
        val framework = Path.of(System.getProperty("gbl.framework.path")).toAbsolutePath().toString().replace('\\', '/')
        val go = System.getProperty("gbl.go.path", "go")
        Files.writeString(root.resolve("go.mod"), "module example.com/gbl-plugin-check\n\ngo 1.27\n\nrequire github.com/gblgo/gbl v0.0.0\nreplace github.com/gblgo/gbl => $framework\n")
        Files.writeString(root.resolve("main.go"), "package main\nimport \"github.com/gblgo/gbl\"\nfunc main() { gbl.Run() }\n// @Get(\"/hello\")\nfunc hello(name string) string { return name }\n")
        Files.writeString(root.resolve("main_test.go"), "package main\nimport \"testing\"\nfunc TestHello(t *testing.T) { t.Run(\"one.two\", func(t *testing.T) {}) }\n")
        TrustedProjects.setProjectTrusted(project, true)
        project.getService(GblSettings::class.java).loadState(GblSettings.Options(goExecutable = go))
        val cli = project.getService(GoCli::class.java)
        val application = GblApplication(root, root, emptyList())
        val sdk = background { cli.run(root, listOf("env", "GOROOT")).checked().trim() }
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, sdk)
        GoSdkService.getInstance(project).setSdk(GoSdk.fromHomePath(sdk))
        project.getService(GblSettings::class.java).loadState(GblSettings.Options())
        assertEquals(Path.of(sdk, "bin", if (com.intellij.openapi.util.SystemInfo.isWindows) "go.exe" else "go").toString(),
            background { cli.executable(root) })
        val source = background { cli.cli(application, "test-source").checked() }
        assertTrue(source.contains("RegisterRoutes"))
        val listed = background { cli.run(root, listOf("list", "-e", "-json=Dir,ImportPath,TestGoFiles,XTestGoFiles,Error", "./...")).checked() }
        assertTrue(listed, listed.trimStart().startsWith("{"))
        assertTrue(listed, listed.trimEnd().endsWith("}"))
        assertEquals(listOf("main_test.go"), background { project.getService(GblProjectService::class.java).testPackages(application).single().files })
        val output = background { cli.cli(application, "test", listOf("-json", "-count=1", "-run", "^TestHello$/^one\\.two$", ".")).checked() }
        assertTrue(output.contains("\"Action\":\"pass\""))
        background { cli.cli(application, "build", listOf("-o", root.resolve("app.exe").toString(), ".")).checked() }
        assertTrue(Files.exists(root.resolve("app.exe")))
        val generated = background { cli.cli(application, "debug-flags", listOf("--", root.toString())).checked().trim() }
        assertTrue(generated.contains("-overlay="))
        val settings = GblExecution.configuration(project, application, true, root, listOf("TestHello/one.two"))
        val config = settings.configuration as GoTestRunConfiguration
        assertEquals(GoBuildingRunConfiguration.Kind.PACKAGE, config.kind)
        assertEquals("^TestHello$/^one\\.two$", config.pattern)
        assertEquals(".", config.`package`)
        val task = RunManagerEx.getInstanceEx(project).getBeforeRunTasks(config, GblPrepareTask.ID).single()
        assertEquals(root.toString(), task.application)
        assertEquals(root.toString(), task.program)
        val manifest = GblPrepareTaskProvider.testManifest(root, source, root.resolve("overlays"))
        assertEquals(manifest, GblPrepareTaskProvider.testManifest(root, source, root.resolve("overlays")))
        assertTrue(Files.readString(manifest).contains("zz_gbl_routes_test.go"))
        val nativeTest = background { cli.run(root, listOf("test", "-json", "-count=1", "-overlay=$manifest", ".")).checked() }
        assertTrue(nativeTest.contains("\"Action\":\"pass\""))
        Files.writeString(root.resolve("duplicate.go"), "package main\n// @Get(\"/hello\")\nfunc duplicate(name string) string { return name }\n")
        val duplicate = background { cli.cli(application, "test-source") }
        assertNotNull(GblProjectService.parseDiagnostics(root, duplicate.stderr).single().first)
    }

    fun testAnnotationCompletionAndHighlighting() {
        myFixture.configureByText("main.go", "package main\n// @P<caret>\nfunc hello() {}")
        myFixture.completeBasic()
        assertContainsElements(myFixture.lookupElementStrings.orEmpty(), "Post", "Put", "Patch")
        myFixture.configureByText("main.go", "// @<caret>\npackage main")
        myFixture.completeBasic()
        assertContainsElements(myFixture.lookupElementStrings.orEmpty(), "Group")
        myFixture.configureByText("main.go", "package main\n// @Get(\"/hello\")\nfunc hello() {}")
        val highlights = myFixture.doHighlighting()
        val offset = myFixture.file.text.indexOf("@Get")
        assertTrue(highlights.any { it.startOffset == offset && it.endOffset == offset + 4 })
    }

    fun testCompletionInsertsPathAndPreservesExistingArguments() {
        myFixture.configureByText("main.go", "package main\n// @P<caret>\nfunc hello() {}")
        val items = myFixture.completeBasic()!!
        myFixture.lookup.currentItem = items.first { it.lookupString == "Post" }
        myFixture.finishLookup(com.intellij.codeInsight.lookup.Lookup.NORMAL_SELECT_CHAR)
        assertTrue(myFixture.file.text.contains("// @Post(\"/path\")"))
        myFixture.configureByText("main.go", "package main\n// @Po<caret>st(\"/kept\")\nfunc hello() {}")
        val existing = myFixture.completeBasic()!!
        myFixture.lookup.currentItem = existing.first { it.lookupString == "Post" }
        myFixture.finishLookup(com.intellij.codeInsight.lookup.Lookup.NORMAL_SELECT_CHAR)
        assertTrue(myFixture.file.text.contains("// @Post(\"/kept\")"))
        myFixture.configureByText("main.go", "package main\n// @Po<caret>st(\"/tab\")\nfunc hello() {}")
        val replacing = myFixture.completeBasic()!!
        myFixture.lookup.currentItem = replacing.first { it.lookupString == "Post" }
        myFixture.finishLookup(com.intellij.codeInsight.lookup.Lookup.REPLACE_SELECT_CHAR)
        assertTrue(myFixture.file.text.contains("// @Post(\"/tab\")"))
    }

    fun testTypingUniqueDirectiveSelectsPathAtCaret() {
        myFixture.configureByText("main.go", "package main\n// @<caret>\nfunc hello() {}")
        myFixture.type("G")
        com.intellij.testFramework.PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertTrue(myFixture.file.text.contains("// @Get(\"/path\")"))
        assertEquals("/path", myFixture.editor.selectionModel.selectedText)
        assertEquals(myFixture.editor.selectionModel.selectionEnd, myFixture.editor.caretModel.offset)
        myFixture.type("/hello")
        val text = myFixture.editor.document.text
        assertTrue(text, text.contains("// @Get(\"/hello\")"))
    }

    fun testIndependentNativeSessionsRemainTracked() {
        val directory = Path.of(myFixture.tempDirFixture.tempDirPath)
        val application = GblApplication(directory, directory, emptyList())
        val first = GblExecution.configuration(project, application, true, directory, listOf("TestHello/one"))
            .configuration as GoTestRunConfiguration
        val second = GblExecution.configuration(project, application, true, directory, listOf("TestHello/two"))
            .configuration as GoTestRunConfiguration
        val panel = GblTestsPanel(project)
        com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        fun root(config: GoTestRunConfiguration) = com.intellij.execution.testframework.sm.runner.SMTestProxy.SMRootTestProxy().apply {
            setTestConsoleProperties(com.goide.execution.testing.GoTestConsoleProperties(config, "GoTest",
                com.intellij.execution.executors.DefaultRunExecutor.getRunExecutorInstance(), com.intellij.psi.search.GlobalSearchScope.projectScope(project)))
        }
        val events = project.messageBus.syncPublisher(com.intellij.execution.testframework.sm.runner.SMTRunnerEventsListener.TEST_STATUS)
        val firstRoot = root(first)
        val secondRoot = root(second)
        events.onTestingStarted(firstRoot)
        events.onTestingStarted(secondRoot)
        val sessions = GblTestsPanel::class.java.getDeclaredField("sessions").apply { isAccessible = true }.get(panel) as Map<*, *>
        assertEquals(2, sessions.size)
        assertSame(firstRoot, sessions[first])
        assertSame(secondRoot, sessions[second])
        val restarted = root(first)
        events.onTestingStarted(restarted)
        assertEquals(2, sessions.size)
        assertSame(restarted, sessions[first])
        events.onTestingFinished(firstRoot)
        events.onTestingFinished(secondRoot)
        com.intellij.testFramework.PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals(1, sessions.size)
        assertSame(restarted, sessions[first])
        events.onTestingFinished(restarted)
        com.intellij.testFramework.PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertTrue(sessions.isEmpty())
    }

    private fun <T> background(work: () -> T): T = ApplicationManager.getApplication().executeOnPooledThread(Callable(work)).get(120, TimeUnit.SECONDS)
}
