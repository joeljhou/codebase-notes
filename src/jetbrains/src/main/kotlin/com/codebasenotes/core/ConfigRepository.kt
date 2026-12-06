package com.codebasenotes.core

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

class ConfigRepository(
    private val localizer: CoreLocalizer = DefaultCoreLocalizer,
    private val fileStore: AtomicFileStore = AtomicFileStore(localizer = localizer),
) {
    fun load(configPath: Path): LoadResult {
        val bytes = try {
            Files.readAllBytes(configPath)
        } catch (_: NoSuchFileException) {
            return LoadResult.Missing
        } catch (error: Throwable) {
            return LoadResult.Invalid(localizer.message("config.read.failed", error.message.orEmpty()))
        }

        return when (val parsed = ConfigParser.parse(bytes, localizer)) {
            is ParseResult.Writable -> LoadResult.Loaded(
                ConfigSnapshot(configPath, parsed.document, bytes),
            )
            is ParseResult.ReadonlyFuture -> LoadResult.ReadonlyFuture(parsed.version)
            is ParseResult.Invalid -> LoadResult.Invalid(parsed.message)
        }
    }

    fun create(configPath: Path): CommitResult = safely {
        fileStore.withLock(configPath) {
            when (val current = load(configPath)) {
                is LoadResult.Loaded -> CommitResult.NoChange(current.snapshot)
                is LoadResult.ReadonlyFuture -> CommitResult.Readonly(
                    localizer.message("config.version.unsupported", current.version),
                )
                is LoadResult.Invalid -> CommitResult.Failed(current.message)
                LoadResult.Missing -> {
                    val root = ConfigParser.mapper.createObjectNode().apply {
                        put("version", CONFIG_VERSION)
                        set<ObjectNode>("notes", ConfigParser.mapper.createObjectNode())
                    }
                    write(configPath, ConfigDocument(root, root.withObject("notes")))
                }
            }
        }
    }

    fun setNote(base: ConfigSnapshot, key: String, note: ObjectNode?): CommitResult {
        require(PathPolicy.isValidKey(key)) { localizer.message("path.key.invalid", key) }
        return commit(base, mapOf(key to note))
    }

    fun commit(base: ConfigSnapshot, intent: Map<String, JsonNode?>): CommitResult = safely {
        fileStore.withLock(base.configPath) {
            when (val disk = load(base.configPath)) {
                is LoadResult.Loaded -> {
                    val merged = Merge.threeWay(base.document.notes, disk.snapshot.document.notes, intent)
                    when (merged) {
                        is MergeResult.Conflict -> CommitResult.Conflict(merged.paths)
                        is MergeResult.Merged -> {
                            // 未被本次操作触及的根字段，以锁内刚读到的磁盘版本为准。
                            val root = disk.snapshot.document.root.deepCopy()
                            root.set<ObjectNode>("notes", merged.notes)
                            write(base.configPath, ConfigDocument(root, merged.notes), disk.snapshot)
                        }
                    }
                }
                is LoadResult.ReadonlyFuture -> CommitResult.Readonly(
                    localizer.message("config.version.unsupported", disk.version),
                )
                is LoadResult.Invalid -> CommitResult.Failed(disk.message)
                LoadResult.Missing -> CommitResult.Failed(localizer.message("config.deleted"))
            }
        }
    }

    fun move(base: ConfigSnapshot, oldPrefix: String, newPrefix: String): CommitResult =
        move(base, listOf(oldPrefix to newPrefix))

    fun move(base: ConfigSnapshot, moves: List<Pair<String, String>>): CommitResult {
        var moved = base.document.notes
        for ((oldPrefix, newPrefix) in moves) {
            when (val plan = Move.plan(moved, oldPrefix, newPrefix, localizer)) {
                is MovePlan.Conflict -> return CommitResult.Conflict(plan.paths)
                is MovePlan.Planned -> moved = Move.apply(moved, plan)
            }
        }
        val intent = linkedMapOf<String, JsonNode?>()
        val keys = (base.document.notes.fieldNames().asSequence().toSet() +
            moved.fieldNames().asSequence().toSet())
        keys.forEach { key ->
            val before = base.document.notes.get(key)
            val after = moved.get(key)
            if (before != after) intent[key] = after
        }
        return commit(base, intent)
    }

    fun normalize(configPath: Path, canWrite: () -> Boolean = { true }): CommitResult? =
        normalize(configPath, pruneMissing = false, canWrite = canWrite)

    fun normalize(
        configPath: Path,
        pruneMissing: Boolean,
        canWrite: () -> Boolean = { true },
    ): CommitResult? = try {
        fileStore.withLock(configPath) {
            val current = load(configPath)
            if (current !is LoadResult.Loaded || !canWrite()) return@withLock null
            val document = current.snapshot.document
            val normalized = if (pruneMissing) {
                val root = configPath.toAbsolutePath().parent
                val missing = document.notes.fieldNames().asSequence()
                    .filter { it != "." && isMissing(root, it) }
                    .toList()
                document.copy(notes = document.notes.deepCopy().remove(missing))
            } else {
                document
            }
            write(configPath, normalized, current.snapshot, canWrite)
        }
    } catch (error: Throwable) {
        CommitResult.Failed(error.message ?: localizer.message("config.write.failed"))
    }

    private fun isMissing(root: Path, key: String): Boolean {
        val target = try {
            root.resolve(key)
        } catch (_: InvalidPathException) {
            return false
        }
        if (!target.startsWith(root)) return false
        return try {
            Files.readAttributes(target, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            false
        } catch (_: NoSuchFileException) {
            true
        } catch (_: IOException) {
            // A path below a regular file cannot exist. Other I/O errors leave the note intact.
            generateSequence(target.parent) { it.parent }.takeWhile { it != root }.any(Files::isRegularFile)
        }
    }

    private fun write(
        path: Path,
        document: ConfigDocument,
        previous: ConfigSnapshot? = null,
        canWrite: () -> Boolean = { true },
    ): CommitResult {
        val links = DirectoryTopology.read(path.parent, document.notes.fieldNames().asSequence().asIterable())
        val bytes = ConfigSerializer.serialize(document, links)
        // Repository 是所有写入口的最后一道边界，不能依赖 Action 或未来调用者永远传合法对象。
        val validation = ConfigParser.parse(bytes, localizer)
        check(validation is ParseResult.Writable) {
            localizer.message("config.write.invalid")
        }
        if (previous != null && (bytes.contentEquals(previous.serialized) || !canWrite())) {
            return CommitResult.NoChange(previous)
        }
        fileStore.atomicReplace(path, bytes)
        return CommitResult.Committed(ConfigSnapshot(path, validation.document, bytes))
    }

    private inline fun safely(action: () -> CommitResult): CommitResult = try {
        action()
    } catch (error: Throwable) {
        CommitResult.Failed(error.message ?: localizer.message("config.write.failed"))
    }
}
