package com.github.gblgo.goland

import com.google.gson.JsonObject
import com.google.gson.JsonStreamParser
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.ide.impl.isTrusted
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.util.messages.Topic
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.util.Alarm
import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.FileVisitResult
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal fun Project.trustedForGbl() = !isDisposed && isTrusted()

internal data class GblApplication(val directory: Path, val moduleRoot: Path, val flags: List<String>) {
    override fun toString() = directory.toString()
}
internal data class RouteLocation(val file: Path, val line: Int, val column: Int)
internal data class RouteProblem(val location: RouteLocation, val message: String, val first: RouteLocation?)
internal data class TestPackage(val application: GblApplication, val directory: Path, val importPath: String, val files: List<String>) {
    override fun toString() = application.directory.relativize(directory).toString().ifEmpty { "." }
}

internal fun within(root: Path, path: Path) = path.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())
internal fun packages(text: String): List<JsonObject> {
    val parser = JsonStreamParser(text)
    return buildList {
        while (parser.hasNext()) {
            val value = parser.next()
            require(value.isJsonObject) { "Unexpected output from go list -json." }
            add(value.asJsonObject)
        }
    }
}
internal fun JsonObject.string(name: String) = get(name)?.takeUnless { it.isJsonNull }?.asString ?: ""

internal interface GblInputsListener { fun changed(saved: Boolean) }

@Service(Service.Level.PROJECT)
internal class GblProjectService(private val project: Project) : Disposable {
    private val generation = AtomicLong()
    private val initializedLaunchers = mutableSetOf<Path>()
    @Volatile private var applications: List<GblApplication>? = null
    private val checks = ConcurrentHashMap<Path, ProgressIndicator>()
    private val problems = ConcurrentHashMap<Path, List<RouteProblem>>()
    private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    @Volatile private var disposed = false

    fun discover(): List<GblApplication> {
        check(project.trustedForGbl()) { "Trust the project before using GBL." }
        applications?.let { return it }
        val version = generation.get()
        val root = Path.of(project.basePath ?: return emptyList()).toAbsolutePath().normalize()
        val settings = project.getService(GblSettings::class.java)
        val configured = settings.state.applicationDirectory
        val directory = root.resolve(configured).normalize()
        require(within(root, directory)) { "GBL application directory must be inside the project." }
        val result = discoverIn(directory, settings.flags(), configured.isNotEmpty())
        if (generation.get() == version) applications = result
        return result
    }

    /** Explicit joint debugging also finds sibling modules under a workspace root. */
    fun discoverServices(): List<GblApplication> {
        check(project.trustedForGbl()) { "Trust the project before using GBL." }
        val root = Path.of(requireNotNull(project.basePath)).toAbsolutePath().normalize()
        val flags = project.getService(GblSettings::class.java).flags()
        val roots = mutableListOf<Path>()
        val skip = setOf("vendor", "node_modules", "testdata")
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                ProgressManager.checkCanceled()
                val name = dir.fileName?.toString().orEmpty()
                if (dir != root && (name.startsWith('.') || name in skip)) return FileVisitResult.SKIP_SUBTREE
                if (Files.isRegularFile(dir.resolve("go.mod"))) roots.add(dir)
                return FileVisitResult.CONTINUE
            }
        })
        val errors = mutableListOf<String>()
        val result = roots.ifEmpty { listOf(root) }.flatMap { directory ->
            ProgressManager.checkCanceled()
            try { discoverIn(directory, flags, false) }
            catch (cancelled: ProcessCanceledException) { throw cancelled }
            catch (error: Exception) {
                errors.add("$directory: ${error.message}")
                emptyList()
            }
        }.distinctBy { it.directory }.sortedBy { it.directory }
        if (errors.isNotEmpty()) notify(errors.take(3).joinToString("\n"), true)
        return result
    }

    /** Revalidate an individual target before generating an overlay for its native launcher. */
    fun applicationFor(directory: Path): GblApplication? {
        if (!project.trustedForGbl() || !within(Path.of(project.basePath ?: return null), directory)) return null
        return applications?.firstOrNull { it.directory == directory }
            ?: discoverIn(directory, project.getService(GblSettings::class.java).flags(), true).singleOrNull()
    }

    private fun discoverIn(directory: Path, flags: List<String>, single: Boolean): List<GblApplication> {
        val cli = project.getService(GoCli::class.java)
        val dependency = cli.run(directory, listOf("list", "-m", "-json", FRAMEWORK))
        if (dependency.exitCode != 0) {
            if (Regex("not a known dependency|cannot find main module|go.mod file not found").containsMatchIn(dependency.stderr)) return emptyList()
            dependency.checked()
        }
        if (packages(dependency.stdout).singleOrNull()?.string("Path") != FRAMEWORK) return emptyList()
        // go.work and multi-command modules may also contain unrelated main packages.
        val listed = cli.run(directory, listOf("list", "-e", "-json=Dir,Name,Module,Error,Deps") + flags +
            if (single) listOf(".") else listOf("./...")).checked()
        val result = packages(listed).filter { it.string("Name") == "main" && it.string("Dir").isNotEmpty() &&
            it.getAsJsonArray("Deps")?.any { dep -> dep.asString == FRAMEWORK } == true }.mapNotNull {
            val main = Path.of(it.string("Dir")).normalize()
            if (!within(directory, main)) null else GblApplication(main,
                it.getAsJsonObject("Module")?.string("Dir")?.takeIf(String::isNotEmpty)?.let(Path::of) ?: directory, flags)
        }
        if (single && result.isEmpty()) error("GBL application directory must contain a main package.")
        return result
    }

    // Gutter rendering runs under a read lock and must never start a Go process.
    fun hasApplication(file: Path) = applications?.any { within(it.directory, file) } == true

    fun invalidate() {
        generation.incrementAndGet()
        applications = null
        checks.values.forEach { it.cancel() }
        if (problems.isNotEmpty()) { problems.clear(); restartHighlighting() }
        publishInputs(false)
    }

    fun publishInputs(saved: Boolean) {
        ApplicationManager.getApplication().invokeLater {
            if (!disposed && !project.isDisposed) project.messageBus.syncPublisher(INPUTS_CHANGED).changed(saved)
        }
    }

    fun diagnostics(file: Path) = problems.values.flatten().filter { it.location.file == file.toAbsolutePath().normalize() }

    fun schedule() {
        if (disposed || !project.trustedForGbl()) return
        invalidate()
        publishInputs(true)
        alarm.cancelAllRequests()
        alarm.addRequest({
            if (!disposed && !project.isDisposed) background("Checking GBL routes") {
                val apps = discover()
                apps.forEach { checkRoutes(it) }
                apps.singleOrNull()?.let { ensureLaunchers(it) }
            }
        }, 500)
    }

    fun ensureLaunchers(application: GblApplication, explicit: Boolean = false) {
        val revision = generation.get()
        GblExecution.runOnUi {
            if (disposed || !project.trustedForGbl()) return@runOnUi
            if (!explicit && (generation.get() != revision || application.directory in initializedLaunchers)) return@runOnUi
            try {
                GblLaunchers.ensure(project, application, explicit)
                initializedLaunchers.add(application.directory)
            } catch (cancelled: ProcessCanceledException) { throw cancelled }
            catch (error: Exception) { notify(error.message ?: "Could not create GBL run configurations.", true) }
        }
    }

    fun checkRoutes(application: GblApplication, explicit: Boolean = false) {
        val revision = generation.get()
        val hasUnsavedInputs = ReadAction.compute<Boolean, RuntimeException> {
            FileDocumentManager.getInstance().unsavedDocuments.any { document ->
                FileDocumentManager.getInstance().getFile(document)?.let { file ->
                    file.isInLocalFileSystem && isInput(file.path) && within(application.moduleRoot, Path.of(file.path))
                } == true
            }
        }
        if (hasUnsavedInputs) return
        val indicator = ProgressManager.getInstance().progressIndicator
        if (indicator != null) checks.put(application.directory, indicator)?.takeUnless { it === indicator }?.cancel()
        try {
            val result = project.getService(GoCli::class.java).cli(application, "test-source", captureStdout = false)
            val entries = parseDiagnostics(application.directory, result.stderr)
            if (generation.get() == revision && indicator?.isCanceled != true) {
                problems[application.directory] = entries
                restartHighlighting()
                if (explicit) notify(if (result.exitCode == 0) "GBL annotations passed. The application checks route conflicts at startup." else result.stderr.trim(), result.exitCode != 0)
                else if (result.exitCode != 0 && entries.isEmpty()) notify(result.stderr.trim(), true)
            }
        } finally {
            if (indicator != null) checks.remove(application.directory, indicator)
        }
    }

    fun testPackages(application: GblApplication): List<TestPackage> {
        val text = project.getService(GoCli::class.java).run(application.directory,
            listOf("list", "-e", "-json=Dir,ImportPath,TestGoFiles,XTestGoFiles,Error") + application.flags + "./...").checked()
        return packages(text).mapNotNull { pkg ->
            val dir = pkg.string("Dir").takeIf(String::isNotEmpty)?.let(Path::of) ?: return@mapNotNull null
            if (!within(application.directory, dir)) return@mapNotNull null
            val files = listOf("TestGoFiles", "XTestGoFiles").flatMap { key -> pkg.getAsJsonArray(key)?.map { it.asString } ?: emptyList() }.distinct()
            if (files.isEmpty()) null else TestPackage(application, dir, pkg.string("ImportPath"), files)
        }
    }

    fun background(title: String, work: () -> Unit) {
        object : Task.Backgroundable(project, title, true) {
            override fun run(indicator: ProgressIndicator) {
                try { work() }
                catch (cancelled: ProcessCanceledException) { throw cancelled }
                catch (error: Exception) { notify(error.message ?: error.javaClass.simpleName, true) }
            }
        }.queue()
    }

    fun notify(message: String, error: Boolean = false) {
        if (!disposed && !project.isDisposed) NotificationGroupManager.getInstance().getNotificationGroup("GBL")
            .createNotification(com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(message),
                if (error) NotificationType.ERROR else NotificationType.INFORMATION).notify(project)
    }

    private fun restartHighlighting() {
        ApplicationManager.getApplication().invokeLater {
            if (!disposed && !project.isDisposed) DaemonCodeAnalyzer.getInstance(project).restart()
        }
    }

    override fun dispose() {
        disposed = true
        checks.values.forEach { it.cancel() }
        alarm.cancelAllRequests()
    }

    companion object {
        val INPUTS_CHANGED: Topic<GblInputsListener> = Topic.create("GBL inputs changed", GblInputsListener::class.java)
        fun isInput(path: String) = path.endsWith(".go") || path.substringAfterLast('/').substringAfterLast('\\') in
            setOf("go.mod", "go.sum", "go.work", "go.work.sum")

        fun parseDiagnostics(root: Path, text: String): List<RouteProblem> {
            fun location(file: String, line: String, column: String): RouteLocation? {
                val path = root.resolve(file).toAbsolutePath().normalize()
                if (!within(root, path)) return null
                return RouteLocation(path, line.toIntOrNull()?.takeIf { it > 0 } ?: return null,
                    column.toIntOrNull()?.takeIf { it > 0 } ?: return null)
            }
            return text.lineSequence().mapNotNull { line ->
                val match = Regex("^(?:gbl:\\s*)?(.+?\\.go):(\\d+):(\\d+):\\s*(.+)$").find(line) ?: return@mapNotNull null
                val current = location(match.groupValues[1], match.groupValues[2], match.groupValues[3]) ?: return@mapNotNull null
                val previous = Regex("\\(first declared at (.+?\\.go):(\\d+):(\\d+)\\)").find(match.groupValues[4])
                RouteProblem(current, match.groupValues[4], previous?.let { location(it.groupValues[1], it.groupValues[2], it.groupValues[3]) })
            }.toList()
        }
    }
}

internal class GblStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        val service = project.getService(GblProjectService::class.java)
        GblExecution.runOnUi { GblLaunchers.cleanLegacyTasks(project) }
        val connection = project.messageBus.connect(service)
        connection.subscribe(FileDocumentManagerListener.TOPIC, object : FileDocumentManagerListener {
            override fun beforeDocumentSaving(document: Document) {
                val file = FileDocumentManager.getInstance().getFile(document) ?: return
                val root = project.basePath?.let(Path::of) ?: return
                if (file.isInLocalFileSystem && GblProjectService.isInput(file.path) && within(root, Path.of(file.path))) service.schedule()
            }
        })
        connection.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                val root = project.basePath?.let(Path::of) ?: return
                if (events.any { GblProjectService.isInput(it.path) && within(root, Path.of(it.path)) }) service.schedule()
            }
        })
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val root = project.basePath?.let(Path::of) ?: return
                val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
                if (file.isInLocalFileSystem && GblProjectService.isInput(file.path) && within(root, Path.of(file.path))) service.invalidate()
            }
        }, service)
        service.schedule()
    }
}
