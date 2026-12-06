package com.codebasenotes.jetbrains

import com.codebasenotes.core.CommitResult
import com.codebasenotes.core.CONFIG_FILE_NAME
import com.codebasenotes.core.ConfigRepository
import com.codebasenotes.core.ConfigSnapshot
import com.codebasenotes.core.DirectoryTopology
import com.codebasenotes.core.LoadResult
import com.codebasenotes.core.PathPolicy
import com.codebasenotes.core.NoteStyle
import com.codebasenotes.core.noteStyle
import com.codebasenotes.core.noteWithStyle
import com.codebasenotes.core.noteWithText
import com.fasterxml.jackson.databind.node.ObjectNode
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.util.Alarm
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiDirectoryContainer
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.refactoring.listeners.RefactoringEventData
import com.intellij.refactoring.listeners.RefactoringEventListener
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

@Service(Service.Level.PROJECT)
class CodebaseNotesProjectService(private val project: Project) : Disposable {
    private val projectRoot: Path? = project.basePath?.let(Path::of)?.toAbsolutePath()?.normalize()
    private val configPath: Path? = projectRoot?.resolve(CONFIG_FILE_NAME)
    private val repository = ConfigRepository(localizer = CodebaseNotesBundle.coreLocalizer)
    private val snapshot = AtomicReference<ConfigSnapshot?>()
    private val topologyAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    private val stylePreviews = ConcurrentHashMap<String, NoteStyle>()
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "codebase-notes-${project.locationHash}").apply { isDaemon = true }
    }
    private val projectViewRefreshCoordinator = ProjectViewRefreshCoordinator(
        dispatcher = IntelliJProjectViewRefreshDispatcher(),
        target = IntelliJProjectViewRefreshTarget(project),
    )
    private var directoryMove: DirectoryMove? = null

    init {
        val connection = project.messageBus.connect(this)
        connection.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                onVfsEvents(events)
            }
        })
        connection.subscribe(RefactoringEventListener.REFACTORING_EVENT_TOPIC, object : RefactoringEventListener {
            override fun refactoringStarted(refactoringId: String, beforeData: RefactoringEventData?) {
                if (refactoringId != MOVE_REFACTORING_ID) return
                val sources = beforeData?.getUserData(RefactoringEventData.PSI_ELEMENT_ARRAY_KEY).orEmpty()
                    .flatMap { element ->
                        when (element) {
                            is PsiDirectory -> listOf(element)
                            is PsiDirectoryContainer ->
                                element.getDirectories(GlobalSearchScope.projectScope(project)).asList()
                            else -> emptyList()
                        }
                    }
                    .map(PsiDirectory::getVirtualFile)
                    .filter { it.isValid && keyFor(it)?.let { key -> key != "." } == true }
                    .associateWith(VirtualFile::getPath)
                directoryMove = sources.takeIf { it.isNotEmpty() }?.let(::DirectoryMove)
            }

            override fun refactoringDone(refactoringId: String, afterData: RefactoringEventData?) {
                if (refactoringId != MOVE_REFACTORING_ID) return
                val move = directoryMove ?: return
                directoryMove = null
                val parents = afterData?.getUserData(RefactoringEventData.PSI_ELEMENT_ARRAY_KEY).orEmpty().asList() +
                    listOfNotNull(afterData?.getUserData(RefactoringEventData.PSI_ELEMENT_KEY))
                val directories = recreatedDirectories(move, parents.filterIsInstance<PsiDirectory>())
                if (migrateNotes(move.vfsMoves + directories)) scheduleNormalize()
            }
        })
        connection.subscribe(FileDocumentManagerListener.TOPIC, object : FileDocumentManagerListener {
            override fun afterDocumentSaved(document: Document) {
                val path = configPath ?: return
                val file = FileDocumentManager.getInstance().getFile(document) ?: return
                if (!file.isInLocalFileSystem || file.toNioPath() != path) return
                topologyAlarm.cancelAllRequests()
                submit { normalizeConfig(pruneMissing = true) }
            }
        })
        refreshAsync()
    }

    fun keyFor(file: VirtualFile): String? = keyForPath(file.path)

    fun noteFor(file: VirtualFile): ObjectNode? {
        val key = keyFor(file) ?: return null
        return snapshot.get()?.document?.notes?.get(key) as? ObjectNode
    }

    fun noteStyleFor(file: VirtualFile): NoteStyle? {
        val key = keyFor(file) ?: return null
        val note = snapshot.get()?.document?.notes?.get(key) as? ObjectNode ?: return null
        return stylePreviews[key] ?: noteStyle(note)
    }

    fun previewNoteStyle(key: String, style: NoteStyle?) {
        require(PathPolicy.isValidKey(key)) { CodebaseNotesBundle.message("path.invalid", key) }
        if (style == null) stylePreviews.remove(key) else stylePreviews[key] = style
        projectViewRefreshCoordinator.requestRefresh(setOf(key))
    }

    fun setNote(key: String, text: String): CompletableFuture<CommitResult> = submit {
        if (isConfigDocumentDirty()) {
            return@submit CommitResult.Failed(CodebaseNotesBundle.message("config.dirty"))
        }
        require(PathPolicy.isValidKey(key)) { CodebaseNotesBundle.message("path.invalid", key) }
        val base = ensureWritableSnapshot()
            ?: return@submit CommitResult.Failed(CodebaseNotesBundle.message("config.createOrRead.failed"))
        val existing = base.document.notes.get(key) as? ObjectNode
        val note = noteWithText(existing, text)
        repository.setNote(base, key, note).also(::acceptResult)
    }

    fun setNoteStyle(key: String, style: NoteStyle): CompletableFuture<CommitResult> = submit {
        if (isConfigDocumentDirty()) {
            return@submit CommitResult.Failed(CodebaseNotesBundle.message("config.dirty"))
        }
        require(PathPolicy.isValidKey(key)) { CodebaseNotesBundle.message("path.invalid", key) }
        val base = snapshot.get()
            ?: return@submit CommitResult.Failed(CodebaseNotesBundle.message("config.notLoaded"))
        val existing = base.document.notes.get(key) as? ObjectNode
            ?: return@submit CommitResult.Failed(CodebaseNotesBundle.message("note.missing", key))
        repository.setNote(base, key, noteWithStyle(existing, style)).also(::acceptResult)
    }

    fun removeNote(key: String): CompletableFuture<CommitResult> = submit {
        if (isConfigDocumentDirty()) {
            return@submit CommitResult.Failed(CodebaseNotesBundle.message("config.dirty"))
        }
        val base = snapshot.get()
            ?: return@submit CommitResult.Failed(CodebaseNotesBundle.message("config.notLoaded"))
        repository.setNote(base, key, null).also(::acceptResult)
    }

    fun refreshAsync(): CompletableFuture<Unit> = submit {
        refreshNow()
    }

    fun isConfigDocumentDirty(): Boolean {
        val path = configPath ?: return false
        val file = LocalFileSystem.getInstance().findFileByNioFile(path) ?: return false
        val manager = FileDocumentManager.getInstance()
        val document = manager.getCachedDocument(file) ?: return false
        return manager.isDocumentUnsaved(document)
    }

    fun showResult(result: CommitResult) {
        val message = when (result) {
            is CommitResult.Committed -> null
            is CommitResult.NoChange -> null
            is CommitResult.Conflict -> CodebaseNotesBundle.message(
                "config.write.conflict",
                result.paths.joinToString(),
            )
            is CommitResult.Readonly -> result.reason
            is CommitResult.Failed -> result.message
        } ?: return
        ApplicationManager.getApplication().invokeLater {
            if (!project.isDisposed) {
                NotificationGroupManager.getInstance()
                    .getNotificationGroup("Codebase Notes")
                    .createNotification(message, NotificationType.ERROR)
                    .notify(project)
            }
        }
    }

    private fun ensureWritableSnapshot(): ConfigSnapshot? {
        snapshot.get()?.let { return it }
        val path = configPath ?: return null
        return when (val created = repository.create(path)) {
            is CommitResult.Committed -> created.snapshot.also(snapshot::set)
            is CommitResult.NoChange -> created.snapshot.also(snapshot::set)
            else -> {
                showResult(created)
                null
            }
        }
    }

    private fun onVfsEvents(events: List<VFileEvent>) {
        val path = configPath ?: return
        val configChanged = events.any { event ->
            runCatching { Path.of(event.path).toAbsolutePath().normalize() == path }.getOrDefault(false)
        }
        val moves = events.mapNotNull(::movePaths)
        val refactoring = directoryMove
        val migrationQueued = if (refactoring == null) {
            migrateNotes(moves)
        } else {
            refactoring.vfsMoves.addAll(moves)
            false
        }
        if (configChanged && !migrationQueued) refreshAsync()
        val keys = snapshot.get()?.document?.notes?.fieldNames()?.asSequence()?.toList().orEmpty()
        val topologyChanged = events.any { event ->
            val structural = event is VFileCreateEvent || event is VFileDeleteEvent ||
                event is VFileCopyEvent || event is VFileMoveEvent ||
                (event is VFilePropertyChangeEvent && event.propertyName == VirtualFile.PROP_NAME)
            structural && keyForPath(event.path)?.let { DirectoryTopology.affects(keys, it) } == true
        }
        if (configChanged || topologyChanged || migrationQueued) scheduleNormalize()
    }

    private fun recreatedDirectories(move: DirectoryMove, targetParents: List<PsiDirectory>): List<Pair<String, String>> =
        move.sources.mapNotNull { (source, oldPath) ->
            // IntelliJ can recreate a package directory and move its files individually.
            // The refactoring supplies the target parents, and child moves disambiguate split packages.
            if (source.isValid) return@mapNotNull null
            val name = oldPath.substringAfterLast('/')
            val children = move.vfsMoves.filter { (from, _) -> from.startsWith("$oldPath/") }
            val target = targetParents.asSequence()
                .filter { it.isValid }
                .mapNotNull { it.findSubdirectory(name)?.virtualFile?.path }
                .distinct()
                .filter { candidate ->
                    children.all { (from, to) -> to == candidate + from.removePrefix(oldPath) }
                }
                .singleOrNull() ?: return@mapNotNull null
            oldPath to target
        }

    private fun migrateNotes(paths: List<Pair<String, String>>): Boolean {
        val keys = paths.mapNotNull { (from, to) ->
            val oldKey = keyForPath(from) ?: return@mapNotNull null
            val newKey = keyForPath(to) ?: return@mapNotNull null
            (oldKey to newKey).takeIf { oldKey != newKey }
        }
        if (keys.isEmpty()) return false
        submit {
            if (isConfigDocumentDirty()) return@submit
            val base = snapshot.get() ?: return@submit
            val result = repository.move(base, keys)
            acceptResult(result)
            showResult(result)
        }
        return true
    }

    private fun scheduleNormalize() {
        topologyAlarm.cancelAllRequests()
        topologyAlarm.addRequest({
            if (!project.isDisposed) submit { normalizeConfig(pruneMissing = false) }
        }, 150)
    }

    private fun normalizeConfig(pruneMissing: Boolean) {
        val path = configPath ?: return
        if ((!pruneMissing && snapshot.get() == null) || isConfigDocumentDirty()) return
        repository.normalize(path, pruneMissing) { !isConfigDocumentDirty() }?.let(::acceptResult)
    }

    private fun movePaths(event: VFileEvent): Pair<String, String>? =
        when (event) {
            is VFileMoveEvent -> event.oldPath to event.newPath
            is VFilePropertyChangeEvent -> if (event.isRename) event.oldPath to event.newPath else null
            else -> null
        }

    private fun keyForPath(rawPath: String): String? {
        val root = projectRoot ?: return null
        val candidate = runCatching { Path.of(rawPath).toAbsolutePath().normalize() }.getOrNull() ?: return null
        if (!candidate.startsWith(root)) return null
        val relative = root.relativize(candidate).joinToString("/") { it.toString() }
        val key = relative.ifEmpty { "." }
        return key.takeIf(PathPolicy::isValidKey)
    }

    private fun refreshNow() {
        val path = configPath ?: return
        val nextSnapshot = when (val loaded = repository.load(path)) {
            is LoadResult.Loaded -> loaded.snapshot
            LoadResult.Missing -> null
            is LoadResult.Invalid -> {
                notifyError(CodebaseNotesBundle.message("config.invalid", loaded.message))
                null
            }
            is LoadResult.ReadonlyFuture -> {
                notifyError(CodebaseNotesBundle.message("config.futureVersion", loaded.version))
                null
            }
        }
        val previous = snapshot.getAndSet(nextSnapshot)
        val changedKeys = changedNoteKeys(previous?.document?.notes, nextSnapshot?.document?.notes)
        if (changedKeys.isNotEmpty()) projectViewRefreshCoordinator.requestRefresh(changedKeys)
    }

    private fun acceptResult(result: CommitResult) {
        val acceptedSnapshot = when (result) {
            is CommitResult.Committed -> result.snapshot
            is CommitResult.NoChange -> result.snapshot
            else -> return
        }
        // The decorator reads this atomic snapshot while Project View presentations are rebuilt.
        // Publish state first; targeted invalidation will consequently read only this newer state.
        val previous = snapshot.getAndSet(acceptedSnapshot)
        val changedKeys = changedNoteKeys(previous?.document?.notes, acceptedSnapshot.document.notes)
        if (result is CommitResult.Committed) refreshConfigFileInVfs()
        if (changedKeys.isNotEmpty()) projectViewRefreshCoordinator.requestRefresh(changedKeys)
    }

    private fun refreshConfigFileInVfs() {
        val path = configPath ?: return
        // ConfigRepository commits through an NIO atomic replace. Synchronize only that file with
        // IntelliJ's VFS; a global asyncRefresh scans unrelated project and SDK roots unnecessarily.
        LocalFileSystem.getInstance().refreshNioFiles(
            listOf(path),
            true,
            false,
            null,
        )
    }

    private fun notifyError(message: String) {
        ApplicationManager.getApplication().invokeLater {
            if (!project.isDisposed) {
                NotificationGroupManager.getInstance()
                    .getNotificationGroup("Codebase Notes")
                    .createNotification(message, NotificationType.ERROR)
                    .notify(project)
            }
        }
    }

    private fun <T> submit(action: () -> T): CompletableFuture<T> =
        CompletableFuture.supplyAsync(action, executor)

    override fun dispose() {
        stylePreviews.clear()
        projectViewRefreshCoordinator.dispose()
        executor.shutdownNow()
    }

    private class DirectoryMove(val sources: Map<VirtualFile, String>) {
        val vfsMoves = mutableListOf<Pair<String, String>>()
    }

    private companion object {
        const val MOVE_REFACTORING_ID = "refactoring.move"
    }
}

internal class CodebaseNotesStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        project.service<CodebaseNotesProjectService>()
    }
}

internal fun changedNoteKeys(before: ObjectNode?, after: ObjectNode?): Set<String> {
    val candidates = linkedSetOf<String>()
    before?.fieldNames()?.forEachRemaining(candidates::add)
    after?.fieldNames()?.forEachRemaining(candidates::add)
    return candidates.filterTo(linkedSetOf()) { key -> before?.get(key) != after?.get(key) }
}
