package com.github.gblgo.goland

import com.goide.execution.testing.GoTestConsoleProperties
import com.goide.execution.testing.GoTestRunConfiguration
import com.intellij.execution.RunManagerEx
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.testframework.sm.runner.SMTRunnerEventsAdapter
import com.intellij.execution.testframework.sm.runner.SMTRunnerEventsListener
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeWillExpandListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

internal data class GblTestCase(val pkg: TestPackage, val name: String, val file: Path?, val offset: Int, var verdict: String = "") {
    override fun toString() = name.substringAfterLast('/') + if (verdict.isEmpty()) "" else " — $verdict"
}
internal class GblTestsToolWindow : ToolWindowFactory {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = GblTestsPanel(project)
        val content = ContentFactory.getInstance().createContent(panel, "Tests", false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
        panel.refresh()
    }
}

internal class GblTestsPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {
    private val root = DefaultMutableTreeNode("GBL Tests")
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model)
    private val status = JBLabel("Discovering saved Go tests…")
    private var disposed = false
    private val loading = mutableSetOf<TestPackage>()
    private val alarm = com.intellij.util.Alarm(com.intellij.util.Alarm.ThreadToUse.SWING_THREAD, this)
    private var revision = 0L
    private val sessions = java.util.concurrent.ConcurrentHashMap<GoTestRunConfiguration, SMTestProxy.SMRootTestProxy>()
    private val excluded = mutableSetOf<Pair<Path, String>>()

    init {
        val toolbar = JPanel(FlowLayout(FlowLayout.LEFT))
        fun button(title: String, work: () -> Unit) { toolbar.add(JButton(title).apply { addActionListener { work() } }) }
        button("Refresh") { refresh() }
        button("Run") { runSelected(false) }
        button("Debug") { runSelected(true) }
        button("Run All") { tree.clearSelection(); runSelected(false) }
        button("Exclude/Include") {
            for (path in tree.selectionPaths.orEmpty()) {
                val node = path.lastPathComponent as DefaultMutableTreeNode
                val test = node.userObject as? GblTestCase ?: continue
                val key = test.pkg.directory to test.name
                if (!excluded.remove(key)) excluded.add(key)
            }
            status.text = "${excluded.size} tests excluded. Exclusions use discovered leaf tests."
        }
        add(toolbar, BorderLayout.NORTH)
        add(JBScrollPane(tree), BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)
        tree.addTreeWillExpandListener(object : TreeWillExpandListener {
            override fun treeWillExpand(event: TreeExpansionEvent) {
                val node = event.path.lastPathComponent as DefaultMutableTreeNode
                if (node.userObject is TestPackage && node.childCount == 1 &&
                    (node.firstChild as DefaultMutableTreeNode).userObject == "Load tests…") load(node)
            }
            override fun treeWillCollapse(event: TreeExpansionEvent) {}
        })
        val connection = project.messageBus.connect(this)
        connection.subscribe(GblProjectService.INPUTS_CHANGED, object : GblInputsListener {
            override fun changed(saved: Boolean) {
                sessions.clear()
                revision++
                if (saved) {
                    alarm.cancelAllRequests()
                    alarm.addRequest({ refresh(false) }, 500)
                }
            }
        })
        connection.subscribe(SMTRunnerEventsListener.TEST_STATUS, object : SMTRunnerEventsAdapter() {
            override fun onTestingStarted(root: SMTestProxy.SMRootTestProxy) {
                val config = (root.testConsoleProperties as? GoTestConsoleProperties)?.configuration as? GoTestRunConfiguration ?: return
                task(root) ?: return
                sessions[config] = root
            }
            override fun onTestingFinished(root: SMTestProxy.SMRootTestProxy) {
                val config = (root.testConsoleProperties as? GoTestConsoleProperties)?.configuration as? GoTestRunConfiguration ?: return
                ApplicationManager.getApplication().invokeLater { sessions.remove(config, root) }
            }
            override fun onTestStarted(test: SMTestProxy) { runtimeTest(test, "Running") }
            override fun onTestFinished(test: SMTestProxy) {
                val properties = test.root.testConsoleProperties as? GoTestConsoleProperties ?: return
                val verdict = when {
                    properties.executor.id == DefaultDebugExecutor.EXECUTOR_ID -> "Debugged (no verdict)"
                    test.isIgnored -> "Skipped"
                    test.isDefect -> "Failed"
                    test.isPassed -> "Passed"
                    else -> "Stopped"
                }
                runtimeTest(test, verdict)
            }
            override fun onTestFailed(test: SMTestProxy) { runtimeTest(test, "Failed") }
            override fun onTestIgnored(test: SMTestProxy) { runtimeTest(test, "Skipped") }
        })
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (event.clickCount != 2) return
                val test = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? GblTestCase ?: return
                val file = LocalFileSystem.getInstance().findFileByNioFile(test.file ?: return) ?: return
                OpenFileDescriptor(project, file, test.offset).navigate(true)
            }
        })
    }

    fun refresh(save: Boolean = true) {
        if (save) FileDocumentManager.getInstance().saveAllDocuments()
        val request = ++revision
        sessions.clear()
        val service = project.getService(GblProjectService::class.java)
        status.text = "Discovering saved Go tests…"
        service.background("Discovering GBL tests") {
            val applications = service.discover()
            val found = applications.associateWith { service.testPackages(it) }
            ApplicationManager.getApplication().invokeLater {
                if (!disposed && !project.isDisposed && request == revision) {
                    root.removeAllChildren()
                    excluded.clear()
                    for ((application, packages) in found) {
                        val app = DefaultMutableTreeNode(application)
                        root.add(app)
                        for (pkg in packages) {
                            app.add(DefaultMutableTreeNode(pkg).apply { add(DefaultMutableTreeNode("Load tests…")) })
                        }
                    }
                    model.reload()
                    status.text = "${applications.size} applications, ${found.values.sumOf { it.size }} test packages. Results open in GoLand's Run window."
                }
            }
        }
    }

    private fun task(root: SMTestProxy.SMRootTestProxy): GblPrepareTask? {
        val properties = root.testConsoleProperties as? GoTestConsoleProperties ?: return null
        val config = properties.configuration as? GoTestRunConfiguration ?: return null
        return RunManagerEx.getInstanceEx(project).getBeforeRunTasks(config, GblPrepareTask.ID).singleOrNull()
    }

    private fun runtimeTest(test: SMTestProxy, verdict: String) {
        val config = (test.root.testConsoleProperties as? GoTestConsoleProperties)?.configuration as? GoTestRunConfiguration ?: return
        val task = task(test.root) ?: return
        if (sessions[config] !== test.root) return
        val request = revision
        val ancestors = generateSequence(test) { it.parent }.toList().asReversed()
        val first = ancestors.indexOfFirst { it.name.startsWith("Test") }
        if (first < 0) return
        val name = if (test.name.startsWith("Test")) test.name else ancestors.drop(first).joinToString("/") { it.name }
        ApplicationManager.getApplication().invokeLater {
            if (disposed || request != revision || sessions[config] !== test.root) return@invokeLater
            val applicationNode = (0 until root.childCount).map { root.getChildAt(it) as DefaultMutableTreeNode }
                .firstOrNull { (it.userObject as? GblApplication)?.directory?.toString() == task.application } ?: return@invokeLater
            val packageNode = (0 until applicationNode.childCount).map { applicationNode.getChildAt(it) as DefaultMutableTreeNode }
                .firstOrNull { (it.userObject as? TestPackage)?.directory?.toString() == task.program } ?: return@invokeLater
            val pkg = packageNode.userObject as TestPackage
            if (packageNode.childCount == 1 && (packageNode.firstChild as DefaultMutableTreeNode).userObject is String) packageNode.removeAllChildren()
            var parent = packageNode
            var full = ""
            for (part in name.split('/')) {
                full = if (full.isEmpty()) part else "$full/$part"
                var child = (0 until parent.childCount).map { parent.getChildAt(it) as DefaultMutableTreeNode }
                    .firstOrNull { (it.userObject as? GblTestCase)?.name == full }
                if (child == null) {
                    val origin = parent.userObject as? GblTestCase
                    child = DefaultMutableTreeNode(GblTestCase(pkg, full, origin?.file, origin?.offset ?: 0))
                    parent.add(child)
                }
                parent = child
            }
            (parent.userObject as GblTestCase).verdict = verdict
            model.nodeStructureChanged(packageNode)
        }
    }

    private fun load(node: DefaultMutableTreeNode) {
        val pkg = node.userObject as TestPackage
        if (!loading.add(pkg)) return
        val request = revision
        project.getService(GblProjectService::class.java).background("Loading GBL tests") {
            try {
                val tests = pkg.files.flatMap { name ->
                    val file = pkg.directory.resolve(name).normalize()
                    require(within(pkg.directory, file) && file.parent == pkg.directory) { "Test file must be inside its package." }
                    GoSource.tests(Files.readString(file)).map { GblTestCase(pkg, it.name, file, it.offset) }
                }.distinctBy { it.name }
                ApplicationManager.getApplication().invokeLater {
                    if (!disposed && request == revision && node.root === root) {
                        node.removeAllChildren()
                        tests.forEach { node.add(DefaultMutableTreeNode(it)) }
                        model.nodeStructureChanged(node)
                    }
                }
            } finally { ApplicationManager.getApplication().invokeLater { loading.remove(pkg) } }
        }
    }

    private fun runSelected(debug: Boolean) {
        FileDocumentManager.getInstance().saveAllDocuments()
        val plans = linkedMapOf<TestPackage, MutableSet<String>>()
        val entirePackages = mutableSetOf<TestPackage>()
        fun omitted(test: GblTestCase) = excluded.any { (directory, name) -> directory == test.pkg.directory &&
            (test.name == name || test.name.startsWith("$name/")) }
        fun leaves(node: DefaultMutableTreeNode) {
            val test = node.userObject as? GblTestCase ?: return
            if (omitted(test)) return
            if (node.childCount == 0) plans.getOrPut(test.pkg) { linkedSetOf() }.add(test.name)
            else for (i in 0 until node.childCount) leaves(node.getChildAt(i) as DefaultMutableTreeNode)
        }
        fun collect(node: DefaultMutableTreeNode) {
            when (val value = node.userObject) {
                is TestPackage -> {
                    if (excluded.any { it.first == value.directory }) {
                        for (i in 0 until node.childCount) leaves(node.getChildAt(i) as DefaultMutableTreeNode)
                    } else { entirePackages.add(value); plans.getOrPut(value) { linkedSetOf() }.clear() }
                }
                is GblTestCase -> if (value.pkg !in entirePackages && !omitted(value)) {
                    if (excluded.any { it.first == value.pkg.directory && it.second.startsWith("${value.name}/") }) leaves(node)
                    else plans.getOrPut(value.pkg) { linkedSetOf() }.add(value.name)
                }
                else -> for (i in 0 until node.childCount) collect(node.getChildAt(i) as DefaultMutableTreeNode)
            }
        }
        val selected = tree.selectionPaths?.map { it.lastPathComponent as DefaultMutableTreeNode } ?: listOf(root)
        selected.forEach(::collect)
        if (plans.isEmpty()) { status.text = "No tests selected after exclusions."; return }
        val service = project.getService(GblProjectService::class.java)
        service.background(if (debug) "Debugging GBL tests" else "Running GBL tests") {
            val cli = project.getService(GoCli::class.java)
            plans.keys.map { it.application }.distinct().forEach { cli.resolve(it) }
            ApplicationManager.getApplication().invokeLater {
                if (!disposed && !project.isDisposed) plans.forEach { (pkg, names) ->
                    try { GblExecution.launch(project, pkg.application, debug, true, pkg.directory, names) }
                    catch (error: Exception) { service.notify(error.message ?: "Could not start GBL tests.", true) }
                }
            }
        }
    }

    override fun dispose() { disposed = true; alarm.cancelAllRequests(); sessions.clear() }
}
