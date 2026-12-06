package com.codebasenotes.jetbrains

import com.codebasenotes.core.CONFIG_FILE_NAME
import com.codebasenotes.core.CommitResult
import com.codebasenotes.core.ConfigParser
import com.codebasenotes.core.ParseResult
import com.fasterxml.jackson.databind.node.ObjectNode
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.AsyncEventSupport
import com.intellij.psi.PsiManager
import com.intellij.refactoring.move.moveClassesOrPackages.MoveDirectoryWithClassesProcessor
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import java.nio.file.Files
import java.util.concurrent.CompletableFuture

class CompactDirectoryMaintenanceTest : HeavyPlatformTestCase() {
    fun testVfsCreateDeleteAndRenameMaintainCompression() {
        val directory = addDirectory("src/main/java/cn/example/app/integration")
        addDirectory("src/main/java/cn/example/app/unit")
        val service = project.getService(CodebaseNotesProjectService::class.java)
        PlatformTestUtil.waitForFuture(service.refreshAsync())
        assertTrue(PlatformTestUtil.waitForFuture(service.setNote("src/main/java/cn/example/app/integration", "集成测试")) is CommitResult.Committed)
        waitForNotes { it.has("src/main/java/cn/example/app") }

        val parent = requireNotNull(getOrCreateProjectBaseDir().findFileByRelativePath("src/main"))
        val branch = WriteCommandAction.writeCommandAction(project).compute<VirtualFile, RuntimeException> {
            parent.createChildData(this, "README.md")
        }
        waitForNotes { it.path("src/main").has("java/cn/example/app") }
        WriteCommandAction.runWriteCommandAction(project) { branch.delete(this) }
        waitForNotes { it.has("src/main/java/cn/example/app") }

        WriteCommandAction.runWriteCommandAction(project) { directory.rename(this, "integration-new") }
        waitForNotes { it.path("src/main/java/cn/example/app").has("integration-new") }
        assertEquals("集成测试", service.noteFor(directory)?.path("text")?.textValue())
        val config = Files.readAllBytes(getOrCreateProjectBaseDir().toNioPath().resolve(CONFIG_FILE_NAME))
        val parsed = ConfigParser.parse(config) as ParseResult.Writable
        assertEquals("集成测试", parsed.document.notes.path("src/main/java/cn/example/app/integration-new").path("text").textValue())
    }

    fun testDirectoryRefactoringMovesNotesForTheRecreatedDirectoryAndItsContents() {
        // Directory deletion otherwise starts the bundled Vue/TypeScript services in the test IDE.
        val listeners = AsyncEventSupport.EP_NAME
        ExtensionTestUtil.maskExtensions(listeners, listeners.extensionList.filterNot {
            it.javaClass.simpleName == "TypeScriptCompilerServiceVfsListener"
        }, testRootDisposable)
        val source = addDirectory("webflux/common/exception")
        val nested = addDirectory("webflux/common/exception/nested")
        val targetParent = addDirectory("webflux")
        WriteCommandAction.runWriteCommandAction(project) { nested.createChildData(this, "handler.txt") }
        val service = project.getService(CodebaseNotesProjectService::class.java)
        val oldKey = "webflux/common/exception"
        val newKey = "webflux/exception"
        val notes = mapOf(
            "" to "四、统一异常处理",
            "/nested" to "子目录备注",
            "/nested/handler.txt" to "文件备注",
        )
        for ((suffix, note) in notes) {
            assertTrue(PlatformTestUtil.waitForFuture(service.setNote(oldKey + suffix, note)) is CommitResult.Committed)
        }

        val psi = PsiManager.getInstance(project)
        val processor = MoveDirectoryWithClassesProcessor(
            project,
            arrayOf(requireNotNull(psi.findDirectory(source))),
            requireNotNull(psi.findDirectory(targetParent)),
            false,
            false,
            true,
            null,
        )
        ProgressManager.getInstance().runProcess({ processor.run() }, EmptyProgressIndicator())

        assertFalse(source.isValid)
        assertNotNull(targetParent.findFileByRelativePath("exception/nested/handler.txt"))
        PlatformTestUtil.waitForFuture(service.refreshAsync())
        val config = Files.readAllBytes(getOrCreateProjectBaseDir().toNioPath().resolve(CONFIG_FILE_NAME))
        val moved = (ConfigParser.parse(config) as ParseResult.Writable).document.notes
        for ((suffix, note) in notes) {
            assertFalse("Old note still exists at $oldKey$suffix", moved.has(oldKey + suffix))
            assertEquals(note, moved.path(newKey + suffix).path("text").textValue())
        }
    }

    fun testDirtyConfigurationIsNotOverwrittenAndSaveRemovesMissingNotes() {
        addDirectory("src/main/java/cn/example/app/integration")
        addDirectory("src/main/java/cn/example/app/unit")
        val service = project.getService(CodebaseNotesProjectService::class.java)
        PlatformTestUtil.waitForFuture(service.refreshAsync())
        PlatformTestUtil.waitForFuture(service.setNote("src/main/java/cn/example/app/integration", "集成测试"))
        PlatformTestUtil.waitForFuture(service.setNote("src/main/java/cn/example/app/deleted/Old.java", "失联备注"))
        waitForNotes { it.path("src/main/java/cn/example/app").path("deleted").has("Old.java") }
        val path = getOrCreateProjectBaseDir().toNioPath().resolve(CONFIG_FILE_NAME)
        val original = Files.readString(path)
        val config = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        val documents = FileDocumentManager.getInstance()
        val document = requireNotNull(documents.getDocument(config))
        WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, " ") }
        assertTrue(service.isConfigDocumentDirty())
        val main = requireNotNull(getOrCreateProjectBaseDir().findFileByRelativePath("src/main"))
        WriteCommandAction.runWriteCommandAction(project) { main.createChildData(this, "README.md") }
        PlatformTestUtil.waitForAlarm(400)
        assertEquals(original, Files.readString(path))
        documents.saveDocument(document)
        waitForNotes {
            val app = it.path("src/main").path("java/cn/example/app")
            app.path("integration").textValue() == "集成测试" && !app.has("deleted")
        }
    }

    private fun waitForNotes(condition: (ObjectNode) -> Boolean) {
        val path = getOrCreateProjectBaseDir().toNioPath().resolve(CONFIG_FILE_NAME)
        PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            val deadline = System.nanoTime() + 10_000_000_000L
            while (System.nanoTime() < deadline) {
                val notes = runCatching { ConfigParser.mapper.readTree(Files.readAllBytes(path)).path("notes") as ObjectNode }.getOrNull()
                if (notes != null && condition(notes)) return@supplyAsync
                Thread.sleep(25)
            }
            error("Timed out waiting for directory layout: ${Files.readString(path)}")
        })
    }

    private fun addDirectory(relative: String): VirtualFile {
        var parent = getOrCreateProjectBaseDir()
        for (segment in relative.split('/')) {
            parent = parent.findChild(segment) ?: createChildDirectory(parent, segment)
        }
        return parent
    }
}
