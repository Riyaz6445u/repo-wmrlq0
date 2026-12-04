package com.example

import com.example.archive.ArchiveCreateFormat
import com.example.archive.ArchiveIncorrectPasswordException
import com.example.archive.ArchiveManager
import com.example.archive.ArchivePasswordRequiredException
import com.example.archive.ConflictAction
import com.example.archive.ConflictDecision
import com.example.data.StorageRepository
import com.example.installer.ApkPackageInspector
import com.example.model.FileEntry
import com.example.util.ExternalAppHelper
import com.example.util.FileCategory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchiveAndFileTypeUnitTest {

    @Test
    fun `compress and extract multi-format archives preserve folder structure`() = runBlocking {
        val tempRoot = createTempDirCompat("multi_fmt_test")
        try {
            val srcDir = File(tempRoot, "project").apply { mkdirs() }
            val subDir = File(srcDir, "nested/deep").apply { mkdirs() }
            File(srcDir, "readme.txt").writeText("hello textpad")
            File(subDir, "config.json").writeText("{\"ok\":true}")

            for (format in ArchiveCreateFormat.values()) {
                val archiveFile = File(tempRoot, "backup.${format.extension}")
                val compressRes = ArchiveManager.compressArchive(
                    sources = listOf(srcDir),
                    outputFile = archiveFile,
                    format = format,
                    password = null,
                    onProgress = {}
                )
                assertTrue("Failed compress for $format: ${compressRes.exceptionOrNull()}", compressRes.isSuccess)
                assertTrue(archiveFile.exists() && archiveFile.length() > 0L)

                val summary = ArchiveManager.inspectArchive(archiveFile, archiveFile.name).getOrThrow()
                assertTrue("Expected entries for $format", summary.entryCount >= 2)

                val outDir = File(tempRoot, "extracted_${format.name}").apply { mkdirs() }
                val extractCount = ArchiveManager.extractArchive(
                    archiveFile = archiveFile,
                    displayName = archiveFile.name,
                    destDir = outDir,
                    password = null,
                    onConflict = null,
                    onProgress = {}
                ).getOrThrow()
                assertEquals("Extracted file count mismatch for $format", 2, extractCount)
                assertEquals("hello textpad", File(outDir, "project/readme.txt").readText())
                assertEquals("{\"ok\":true}", File(outDir, "project/nested/deep/config.json").readText())
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `password protected zip enforces password validation and extraction`() = runBlocking {
        val tempRoot = createTempDirCompat("zip_crypto_test")
        try {
            val srcFile = File(tempRoot, "secret.txt").apply {
                writeText("classified payload")
            }
            val encryptedZip = File(tempRoot, "vault.zip")
            val createRes = ArchiveManager.compressArchive(
                sources = listOf(srcFile),
                outputFile = encryptedZip,
                format = ArchiveCreateFormat.ZIP,
                password = "MyStrongPassword!",
                onProgress = {}
            )
            assertTrue(createRes.isSuccess)

            val summary = ArchiveManager.inspectArchive(encryptedZip, encryptedZip.name).getOrThrow()
            assertTrue(summary.isEncrypted)

            val outDir = File(tempRoot, "out").apply { mkdirs() }

            // 1. Missing password throws ArchivePasswordRequiredException
            val missingPwRes = ArchiveManager.extractArchive(
                archiveFile = encryptedZip,
                displayName = encryptedZip.name,
                destDir = outDir,
                password = null,
                onConflict = null,
                onProgress = {}
            )
            assertTrue(missingPwRes.exceptionOrNull() is ArchivePasswordRequiredException)

            // 2. Wrong password throws ArchiveIncorrectPasswordException
            val wrongPwRes = ArchiveManager.extractArchive(
                archiveFile = encryptedZip,
                displayName = encryptedZip.name,
                destDir = outDir,
                password = "WrongPassword",
                onConflict = null,
                onProgress = {}
            )
            assertTrue(wrongPwRes.exceptionOrNull() is ArchiveIncorrectPasswordException)
            assertFalse(File(outDir, "secret.txt").exists())

            // 3. Correct password succeeds
            val okRes = ArchiveManager.extractArchive(
                archiveFile = encryptedZip,
                displayName = encryptedZip.name,
                destDir = outDir,
                password = "MyStrongPassword!",
                onConflict = null,
                onProgress = {}
            )
            assertTrue(okRes.isSuccess)
            assertEquals("classified payload", File(outDir, "secret.txt").readText())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `extract conflict resolution handles skip rename replace and apply to all`() = runBlocking {
        val tempRoot = createTempDirCompat("conflict_test")
        try {
            val srcDir = File(tempRoot, "bundle").apply { mkdirs() }
            File(srcDir, "a.txt").writeText("new_a")
            File(srcDir, "b.txt").writeText("new_b")
            val archive = File(tempRoot, "bundle.zip")
            ArchiveManager.compressArchive(
                sources = listOf(srcDir),
                outputFile = archive,
                format = ArchiveCreateFormat.ZIP,
                onProgress = {}
            ).getOrThrow()

            // Skip with applyToAll preserves existing files
            val skipOut = File(tempRoot, "skip_out").apply { mkdirs() }
            File(skipOut, "bundle").mkdirs()
            File(skipOut, "bundle/a.txt").writeText("old_a")
            File(skipOut, "bundle/b.txt").writeText("old_b")
            var prompts = 0
            val skippedCount = ArchiveManager.extractArchive(
                archiveFile = archive,
                displayName = archive.name,
                destDir = skipOut,
                onConflict = { _, _ ->
                    prompts++
                    ConflictDecision(ConflictAction.SKIP, applyToAll = true)
                },
                onProgress = {}
            ).getOrThrow()
            assertEquals(1, prompts)
            assertEquals(0, skippedCount)
            assertEquals("old_a", File(skipOut, "bundle/a.txt").readText())
            assertEquals("old_b", File(skipOut, "bundle/b.txt").readText())

            // Rename keeps original and writes numbered copy
            val renameOut = File(tempRoot, "rename_out").apply { mkdirs() }
            File(renameOut, "bundle").mkdirs()
            File(renameOut, "bundle/a.txt").writeText("old_a")
            File(renameOut, "bundle/b.txt").writeText("old_b")
            val renamedCount = ArchiveManager.extractArchive(
                archiveFile = archive,
                displayName = archive.name,
                destDir = renameOut,
                onConflict = { _, _ ->
                    ConflictDecision(ConflictAction.RENAME, applyToAll = true)
                },
                onProgress = {}
            ).getOrThrow()
            assertEquals(2, renamedCount)
            assertEquals("old_a", File(renameOut, "bundle/a.txt").readText())
            assertEquals("new_a", File(renameOut, "bundle/a (1).txt").readText())
            assertEquals("new_b", File(renameOut, "bundle/b (1).txt").readText())

            // Replace overwrites existing files
            val replaceOut = File(tempRoot, "replace_out").apply { mkdirs() }
            File(replaceOut, "bundle").mkdirs()
            File(replaceOut, "bundle/a.txt").writeText("old_a")
            val replacedCount = ArchiveManager.extractArchive(
                archiveFile = archive,
                displayName = archive.name,
                destDir = replaceOut,
                onConflict = { _, _ ->
                    ConflictDecision(ConflictAction.REPLACE, applyToAll = false)
                },
                onProgress = {}
            ).getOrThrow()
            assertEquals(2, replacedCount)
            assertEquals("new_a", File(replaceOut, "bundle/a.txt").readText())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `extract zip blocks path traversal entry`() = runBlocking {
        val tempRoot = createTempDirCompat("zip_slip_test")
        try {
            val maliciousZip = File(tempRoot, "evil.zip")
            ZipOutputStream(FileOutputStream(maliciousZip)).use { zos ->
                zos.putNextEntry(ZipEntry("../../escaped.txt"))
                zos.write("bad".toByteArray())
                zos.closeEntry()
            }
            val destDir = File(tempRoot, "safe_out").apply { mkdirs() }
            val res = ArchiveManager.extractArchive(maliciousZip, "evil.zip", destDir) {}
            assertTrue(res.isFailure)
            assertFalse(File(tempRoot, "escaped.txt").exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `select compatible split apks filters conflicting abis and puts base first`() {
        val entries = listOf(
            "config.armeabi_v7a.apk",
            "config.arm64_v8a.apk",
            "config.en.apk",
            "com.example.game.apk",
            "config.xxhdpi.apk"
        )
        val selected = ApkPackageInspector.selectCompatibleSplitApks(
            allApkEntries = entries,
            baseApkHint = "com.example.game.apk",
            supportedAbis = arrayOf("arm64-v8a", "armeabi-v7a")
        )
        assertEquals("com.example.game.apk", selected.first())
        assertTrue("config.arm64_v8a.apk" in selected)
        assertFalse("config.armeabi_v7a.apk" in selected)
        assertTrue("config.en.apk" in selected)
        assertTrue("config.xxhdpi.apk" in selected)
    }

    @Test
    fun `recursive storage search finds nested files folders extensions and respects hidden toggle`() = runBlocking {
        val tempRoot = createTempDirCompat("search_test")
        try {
            val docs = File(tempRoot, "Documents/Notes").apply { mkdirs() }
            val hidden = File(tempRoot, ".secret_folder").apply { mkdirs() }
            File(docs, "todo_list.txt").writeText("a")
            File(docs, "build.apk").writeText("b")
            File(hidden, ".hidden_todo.txt").writeText("c")

            val extMatches = StorageRepository.searchLocalTree(
                rootDir = tempRoot,
                query = "*.txt",
                showHiddenFiles = false
            )
            assertEquals(listOf("todo_list.txt"), extMatches.map { it.name })

            val hiddenMatches = StorageRepository.searchLocalTree(
                rootDir = tempRoot,
                query = "todo",
                showHiddenFiles = true
            )
            assertEquals(setOf("todo_list.txt", ".hidden_todo.txt"), hiddenMatches.map { it.name }.toSet())

            val folderMatch = StorageRepository.searchLocalTree(
                rootDir = tempRoot,
                query = "Notes",
                showHiddenFiles = false
            )
            assertTrue(folderMatch.any { it.name == "Notes" && it.isDirectory })
            assertTrue(StorageRepository.matchesSearchQuery("installer_v2.apk", ".apk"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `file category and mime detection cover media pdf apk xapk archives`() {
        fun entry(name: String): FileEntry = FileEntry(
            id = name,
            name = name,
            isDirectory = false,
            sizeBytes = 100L,
            lastModifiedMillis = 0L,
            mimeType = null,
            extension = name.substringAfterLast('.', ""),
            isWritable = true
        )

        assertEquals(FileCategory.PDF, ExternalAppHelper.getFileCategory(entry("doc.pdf")))
        assertEquals("application/pdf", ExternalAppHelper.getAccurateMimeType("doc.pdf"))
        assertEquals(FileCategory.AUDIO, ExternalAppHelper.getFileCategory(entry("song.mp3")))
        assertEquals(FileCategory.IMAGE, ExternalAppHelper.getFileCategory(entry("photo.jpg")))
        assertEquals(FileCategory.VIDEO, ExternalAppHelper.getFileCategory(entry("clip.mp4")))
        assertEquals(FileCategory.APK, ExternalAppHelper.getFileCategory(entry("app.apk")))
        assertEquals(FileCategory.XAPK_BUNDLE, ExternalAppHelper.getFileCategory(entry("game.xapk")))
        assertEquals(FileCategory.ARCHIVE, ExternalAppHelper.getFileCategory(entry("data.7z")))
        assertEquals(FileCategory.ARCHIVE, ExternalAppHelper.getFileCategory(entry("bundle.tar.gz")))
        assertEquals(FileCategory.TEXT_OR_CODE, ExternalAppHelper.getFileCategory(entry("Main.kt")))
    }

    private fun createTempDirCompat(prefix: String): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "${prefix}_${System.nanoTime()}")
        dir.mkdirs()
        return dir
    }
}
