package com.example.archive

import com.github.junrar.Archive
import com.github.junrar.exception.UnsupportedRarV5Exception
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import net.lingala.zip4j.ZipFile as Zip4jFile
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.io.outputstream.ZipOutputStream as Zip4jOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Locale

enum class ArchiveCreateFormat(val extension: String, val label: String) {
    ZIP("zip", "ZIP"),
    SEVEN_Z("7z", "7Z"),
    TAR("tar", "TAR"),
    TAR_GZ("tar.gz", "TAR.GZ")
}

enum class ConflictAction {
    REPLACE,
    SKIP,
    RENAME
}

data class ConflictDecision(
    val action: ConflictAction,
    val applyToAll: Boolean = false
)

class ArchivePasswordRequiredException(message: String) : IllegalStateException(message)
class ArchiveIncorrectPasswordException(message: String) : IllegalStateException(message)

data class ArchiveProgress(
    val currentItem: String,
    val completedItems: Int,
    val totalItems: Int,
    val bytesProcessed: Long,
    val totalBytes: Long
) {
    val percent: Int
        get() = when {
            totalBytes > 0L -> ((bytesProcessed * 100L) / totalBytes).toInt().coerceIn(0, 100)
            totalItems > 0 -> ((completedItems * 100) / totalItems).coerceIn(0, 100)
            else -> 0
        }
}

data class ArchiveSummary(
    val archiveName: String,
    val formatLabel: String,
    val entryCount: Int,
    val uncompressedBytes: Long,
    val sampleEntries: List<String>,
    val isEncrypted: Boolean = false,
    val note: String? = null
)

object ArchiveManager {

    private enum class ArchiveFormat {
        ZIP,
        SEVEN_Z,
        RAR,
        TAR,
        TAR_GZ,
        TAR_BZ2,
        TAR_XZ,
        GZ,
        BZ2,
        XZ,
        UNSUPPORTED
    }

    private fun detectFormat(fileName: String): ArchiveFormat {
        val lower = fileName.lowercase(Locale.US)
        return when {
            lower.endsWith(".zip") || lower.endsWith(".xapk") ||
                lower.endsWith(".apks") || lower.endsWith(".apkm") || lower.endsWith(".jar") -> ArchiveFormat.ZIP
            lower.endsWith(".7z") -> ArchiveFormat.SEVEN_Z
            lower.endsWith(".rar") -> ArchiveFormat.RAR
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> ArchiveFormat.TAR_GZ
            lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") -> ArchiveFormat.TAR_BZ2
            lower.endsWith(".tar.xz") || lower.endsWith(".txz") -> ArchiveFormat.TAR_XZ
            lower.endsWith(".tar") -> ArchiveFormat.TAR
            lower.endsWith(".gz") -> ArchiveFormat.GZ
            lower.endsWith(".bz2") -> ArchiveFormat.BZ2
            lower.endsWith(".xz") -> ArchiveFormat.XZ
            else -> ArchiveFormat.UNSUPPORTED
        }
    }

    suspend fun inspectArchive(
        archiveFile: File,
        displayName: String = archiveFile.name
    ): Result<ArchiveSummary> = withContext(Dispatchers.IO) {
        runCatching {
            when (val fmt = detectFormat(displayName)) {
                ArchiveFormat.ZIP -> {
                    val zip = Zip4jFile(archiveFile)
                    val headers = zip.fileHeaders
                    val isEncrypted = zip.isEncrypted || headers.any { it.isEncrypted }
                    var size = 0L
                    val samples = ArrayList<String>(12)
                    for (header in headers) {
                        if (header.uncompressedSize > 0L) size += header.uncompressedSize
                        if (samples.size < 10) samples.add(header.fileName)
                    }
                    ArchiveSummary(
                        archiveName = displayName,
                        formatLabel = if (isEncrypted) "ZIP Archive (Password Protected)" else "ZIP Archive",
                        entryCount = headers.size,
                        uncompressedBytes = size,
                        sampleEntries = samples,
                        isEncrypted = isEncrypted,
                        note = if (isEncrypted) "Password required to extract this ZIP archive." else null
                    )
                }

                ArchiveFormat.SEVEN_Z -> {
                    RandomAccessFile(archiveFile, "r").use { raf ->
                        SevenZFile(raf.channel).use { sz ->
                            var count = 0
                            var size = 0L
                            val samples = ArrayList<String>(12)
                            var entry = sz.nextEntry
                            while (entry != null) {
                                count++
                                size += entry.size.coerceAtLeast(0L)
                                if (samples.size < 10) samples.add(entry.name)
                                entry = sz.nextEntry
                            }
                            ArchiveSummary(displayName, "7Z Archive", count, size, samples)
                        }
                    }
                }

                ArchiveFormat.RAR -> {
                    try {
                        Archive(archiveFile).use { rar ->
                            if (rar.isEncrypted) {
                                ArchiveSummary(
                                    displayName,
                                    "RAR Archive (Encrypted)",
                                    0,
                                    archiveFile.length(),
                                    emptyList(),
                                    isEncrypted = true,
                                    note = "Encrypted RAR archives cannot be extracted directly."
                                )
                            } else {
                                var count = 0
                                var size = 0L
                                val samples = ArrayList<String>(12)
                                for (fh in rar.fileHeaders) {
                                    count++
                                    size += fh.fullUnpackSize.coerceAtLeast(0L)
                                    if (samples.size < 10) samples.add(fh.fileName)
                                }
                                ArchiveSummary(displayName, "RAR Archive", count, size, samples)
                            }
                        }
                    } catch (_: UnsupportedRarV5Exception) {
                        ArchiveSummary(
                            displayName,
                            "RAR5 Archive",
                            0,
                            archiveFile.length(),
                            emptyList(),
                            note = "RAR5 compression is not supported for built-in extraction. Tap \"Open With\" to use an external archive app."
                        )
                    }
                }

                ArchiveFormat.TAR, ArchiveFormat.TAR_GZ, ArchiveFormat.TAR_BZ2, ArchiveFormat.TAR_XZ -> {
                    openTarStream(archiveFile, fmt).use { tar ->
                        var count = 0
                        var size = 0L
                        val samples = ArrayList<String>(12)
                        var entry = tar.nextTarEntry
                        while (entry != null) {
                            count++
                            size += entry.size.coerceAtLeast(0L)
                            if (samples.size < 10) samples.add(entry.name)
                            entry = tar.nextTarEntry
                        }
                        ArchiveSummary(displayName, "${fmt.name.replace('_', '.')} Archive", count, size, samples)
                    }
                }

                ArchiveFormat.GZ, ArchiveFormat.BZ2, ArchiveFormat.XZ -> {
                    val outName = displayName.substringBeforeLast('.', displayName)
                    ArchiveSummary(displayName, "${fmt.name} Compressed File", 1, archiveFile.length(), listOf(outName))
                }

                ArchiveFormat.UNSUPPORTED -> {
                    throw IllegalStateException("Unsupported archive format: $displayName")
                }
            }
        }
    }

    suspend fun compressArchive(
        sources: List<File>,
        outputFile: File,
        format: ArchiveCreateFormat,
        password: String? = null,
        onProgress: (ArchiveProgress) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            require(sources.isNotEmpty()) { "No files selected to compress" }
            val cleanPassword = password?.takeIf { it.isNotEmpty() }
            if (cleanPassword != null && format != ArchiveCreateFormat.ZIP) {
                throw IllegalArgumentException("Password protection is only supported for ZIP archives.")
            }

            outputFile.parentFile?.mkdirs()

            val items = ArrayList<Pair<File, String>>()
            val outputCanonical = outputFile.canonicalPath
            var totalBytes = 0L

            for (source in sources) {
                if (!source.exists()) continue
                collectArchiveItems(source, source.name, outputCanonical, items) { fileSize ->
                    totalBytes += fileSize
                }
            }

            require(items.isNotEmpty()) { "Nothing to compress" }

            try {
                when (format) {
                    ArchiveCreateFormat.ZIP -> {
                        compressZipItems(items, outputFile, cleanPassword, totalBytes, onProgress)
                    }

                    ArchiveCreateFormat.SEVEN_Z -> {
                        compressSevenZItems(items, outputFile, totalBytes, onProgress)
                    }

                    ArchiveCreateFormat.TAR, ArchiveCreateFormat.TAR_GZ -> {
                        compressTarItems(
                            items = items,
                            outputFile = outputFile,
                            gzip = (format == ArchiveCreateFormat.TAR_GZ),
                            totalBytes = totalBytes,
                            onProgress = onProgress
                        )
                    }
                }
            } catch (t: Throwable) {
                runCatching { outputFile.delete() }
                throw t
            }
            outputFile
        }
    }

    private suspend fun compressZipItems(
        items: List<Pair<File, String>>,
        outputZipFile: File,
        password: String?,
        totalBytes: Long,
        onProgress: (ArchiveProgress) -> Unit
    ) {
        var bytesWritten = 0L
        val buffer = ByteArray(64 * 1024)
        var completed = 0
        val useEncryption = !password.isNullOrEmpty()

        val baseOut = BufferedOutputStream(FileOutputStream(outputZipFile))
        val zos = if (useEncryption) {
            Zip4jOutputStream(baseOut, password!!.toCharArray())
        } else {
            Zip4jOutputStream(baseOut)
        }

        zos.use { out ->
            for ((file, entryPath) in items) {
                currentCoroutineContext().ensureActive()
                if (file.isDirectory) {
                    val dirEntry = if (entryPath.endsWith("/")) entryPath else "$entryPath/"
                    val params = ZipParameters().apply {
                        fileNameInZip = dirEntry
                        compressionMethod = CompressionMethod.STORE
                        lastModifiedFileTime = file.lastModified()
                        isEncryptFiles = false
                    }
                    out.putNextEntry(params)
                    out.closeEntry()
                    completed++
                    onProgress(ArchiveProgress(dirEntry, completed, items.size, bytesWritten, totalBytes))
                } else {
                    val params = ZipParameters().apply {
                        fileNameInZip = entryPath
                        compressionMethod = CompressionMethod.DEFLATE
                        compressionLevel = CompressionLevel.NORMAL
                        lastModifiedFileTime = file.lastModified()
                        if (useEncryption) {
                            isEncryptFiles = true
                            encryptionMethod = EncryptionMethod.AES
                            aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                        } else {
                            isEncryptFiles = false
                        }
                    }
                    out.putNextEntry(params)
                    BufferedInputStream(FileInputStream(file)).use { bis ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = bis.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            bytesWritten += read
                            onProgress(
                                ArchiveProgress(
                                    currentItem = entryPath,
                                    completedItems = completed,
                                    totalItems = items.size,
                                    bytesProcessed = bytesWritten,
                                    totalBytes = totalBytes
                                )
                            )
                        }
                    }
                    out.closeEntry()
                    completed++
                    onProgress(ArchiveProgress(entryPath, completed, items.size, bytesWritten, totalBytes))
                }
            }
        }
    }

    private suspend fun compressSevenZItems(
        items: List<Pair<File, String>>,
        outputFile: File,
        totalBytes: Long,
        onProgress: (ArchiveProgress) -> Unit
    ) {
        var bytesWritten = 0L
        val buffer = ByteArray(64 * 1024)
        var completed = 0

        RandomAccessFile(outputFile, "rw").use { raf ->
            raf.setLength(0L)
            SevenZOutputFile(raf.channel).use { sz ->
                for ((file, rawPath) in items) {
                    currentCoroutineContext().ensureActive()
                    val cleanPath = rawPath.trimEnd('/')
                    val entry = sz.createArchiveEntry(file, cleanPath)
                    sz.putArchiveEntry(entry)
                    if (!file.isDirectory) {
                        BufferedInputStream(FileInputStream(file)).use { bis ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = bis.read(buffer)
                                if (read <= 0) break
                                sz.write(buffer, 0, read)
                                bytesWritten += read
                                onProgress(
                                    ArchiveProgress(cleanPath, completed, items.size, bytesWritten, totalBytes)
                                )
                            }
                        }
                    }
                    sz.closeArchiveEntry()
                    completed++
                    onProgress(ArchiveProgress(cleanPath, completed, items.size, bytesWritten, totalBytes))
                }
                sz.finish()
            }
        }
    }

    private suspend fun compressTarItems(
        items: List<Pair<File, String>>,
        outputFile: File,
        gzip: Boolean,
        totalBytes: Long,
        onProgress: (ArchiveProgress) -> Unit
    ) {
        var bytesWritten = 0L
        val buffer = ByteArray(64 * 1024)
        var completed = 0

        val fileStream = BufferedOutputStream(FileOutputStream(outputFile))
        val targetStream = if (gzip) GzipCompressorOutputStream(fileStream) else fileStream
        TarArchiveOutputStream(targetStream).use { tos ->
            tos.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            tos.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)

            for ((file, rawPath) in items) {
                currentCoroutineContext().ensureActive()
                val entryName = if (file.isDirectory) {
                    if (rawPath.endsWith("/")) rawPath else "$rawPath/"
                } else {
                    rawPath.trimEnd('/')
                }
                val entry = TarArchiveEntry(file, entryName)
                if (!file.isDirectory) {
                    entry.size = file.length()
                }
                tos.putArchiveEntry(entry)
                if (!file.isDirectory) {
                    BufferedInputStream(FileInputStream(file)).use { bis ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = bis.read(buffer)
                            if (read <= 0) break
                            tos.write(buffer, 0, read)
                            bytesWritten += read
                            onProgress(
                                ArchiveProgress(entryName, completed, items.size, bytesWritten, totalBytes)
                            )
                        }
                    }
                }
                tos.closeArchiveEntry()
                completed++
                onProgress(ArchiveProgress(entryName, completed, items.size, bytesWritten, totalBytes))
            }
            tos.finish()
        }
    }

    private fun collectArchiveItems(
        file: File,
        entryName: String,
        outputCanonicalPath: String,
        outItems: MutableList<Pair<File, String>>,
        onFileSize: (Long) -> Unit
    ) {
        if (file.canonicalPath == outputCanonicalPath) return
        if (file.isDirectory) {
            outItems.add(file to "$entryName/")
            val children = file.listFiles()?.sortedBy { it.name.lowercase(Locale.US) } ?: return
            for (child in children) {
                collectArchiveItems(child, "$entryName/${child.name}", outputCanonicalPath, outItems, onFileSize)
            }
        } else {
            outItems.add(file to entryName)
            onFileSize(file.length().coerceAtLeast(0L))
        }
    }

    suspend fun extractArchive(
        archiveFile: File,
        displayName: String,
        destDir: File,
        password: String? = null,
        onConflict: (suspend (existingFile: File, entryPath: String) -> ConflictDecision)? = null,
        onProgress: (ArchiveProgress) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            if (!destDir.exists() && !destDir.mkdirs()) {
                throw IllegalStateException("Cannot create destination folder: ${destDir.absolutePath}")
            }
            val conflictResolver = ConflictState(onConflict)
            when (val fmt = detectFormat(displayName)) {
                ArchiveFormat.ZIP -> extractZip(archiveFile, destDir, password, conflictResolver, onProgress)
                ArchiveFormat.SEVEN_Z -> extractSevenZ(archiveFile, destDir, conflictResolver, onProgress)
                ArchiveFormat.RAR -> extractRar(archiveFile, destDir, conflictResolver, onProgress)
                ArchiveFormat.TAR, ArchiveFormat.TAR_GZ, ArchiveFormat.TAR_BZ2, ArchiveFormat.TAR_XZ ->
                    extractTar(archiveFile, fmt, destDir, conflictResolver, onProgress)
                ArchiveFormat.GZ, ArchiveFormat.BZ2, ArchiveFormat.XZ ->
                    extractSingleCompressed(archiveFile, displayName, fmt, destDir, conflictResolver, onProgress)
                ArchiveFormat.UNSUPPORTED ->
                    throw IllegalStateException("Unsupported archive format: $displayName")
            }
        }
    }

    private class ConflictState(
        private val callback: (suspend (existingFile: File, entryPath: String) -> ConflictDecision)?
    ) {
        private var applyToAllAction: ConflictAction? = null

        suspend fun resolveTarget(
            destDir: File,
            destCanonical: String,
            entryPath: String
        ): File? {
            val candidate = resolveSafeTarget(destDir, destCanonical, entryPath)
            if (!candidate.exists() || candidate.isDirectory) {
                return candidate
            }

            val chosenAction = applyToAllAction ?: run {
                val cb = callback ?: return candidate // Default overwrite if no interactive handler supplied
                val decision = cb(candidate, entryPath)
                if (decision.applyToAll) {
                    applyToAllAction = decision.action
                }
                decision.action
            }

            return when (chosenAction) {
                ConflictAction.REPLACE -> candidate
                ConflictAction.SKIP -> null
                ConflictAction.RENAME -> resolveUniqueFile(candidate)
            }
        }

        private fun resolveUniqueFile(existing: File): File {
            val parent = existing.parentFile ?: return existing
            val name = existing.name
            val dotIndex = name.lastIndexOf('.')
            val base = if (dotIndex > 0) name.substring(0, dotIndex) else name
            val ext = if (dotIndex > 0) name.substring(dotIndex) else ""

            var counter = 1
            var candidate = File(parent, "$base ($counter)$ext")
            while (candidate.exists()) {
                counter++
                candidate = File(parent, "$base ($counter)$ext")
            }
            return candidate
        }
    }

    private suspend fun extractZip(
        archiveFile: File,
        destDir: File,
        password: String?,
        conflictState: ConflictState,
        onProgress: (ArchiveProgress) -> Unit
    ): Int {
        val destCanonical = destDir.canonicalPath
        val buffer = ByteArray(64 * 1024)
        val zip = Zip4jFile(archiveFile)
        val allEntries = zip.fileHeaders
        val requiresPassword = zip.isEncrypted || allEntries.any { it.isEncrypted }

        if (requiresPassword) {
            if (password.isNullOrEmpty()) {
                throw ArchivePasswordRequiredException("Password required to extract this encrypted ZIP archive.")
            }
            zip.setPassword(password.toCharArray())
        }

        val totalItems = allEntries.size.coerceAtLeast(1)
        val totalBytes = allEntries.sumOf { it.uncompressedSize.coerceAtLeast(0L) }
        var completed = 0
        var bytesProcessed = 0L
        var extractedFiles = 0

        for (header in allEntries) {
            currentCoroutineContext().ensureActive()
            val entryName = header.fileName
            if (header.isDirectory) {
                val dirTarget = resolveSafeTarget(destDir, destCanonical, entryName)
                dirTarget.mkdirs()
                completed++
                onProgress(ArchiveProgress(entryName, completed, totalItems, bytesProcessed, totalBytes))
                continue
            }

            val resolvedTarget = conflictState.resolveTarget(destDir, destCanonical, entryName)
            if (resolvedTarget == null) {
                completed++
                onProgress(ArchiveProgress(entryName, completed, totalItems, bytesProcessed, totalBytes))
                continue
            }

            resolvedTarget.parentFile?.mkdirs()
            val tempPart = File(resolvedTarget.parentFile, ".tmp_extract_${System.nanoTime()}")
            try {
                zip.getInputStream(header).use { input ->
                    BufferedOutputStream(FileOutputStream(tempPart)).use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            bytesProcessed += read
                            onProgress(
                                ArchiveProgress(entryName, completed, totalItems, bytesProcessed, totalBytes)
                            )
                        }
                    }
                }
                if (resolvedTarget.exists()) {
                    resolvedTarget.delete()
                }
                if (!tempPart.renameTo(resolvedTarget)) {
                    tempPart.copyTo(resolvedTarget, overwrite = true)
                    tempPart.delete()
                }
                extractedFiles++
            } catch (ze: ZipException) {
                runCatching { tempPart.delete() }
                if (isWrongPasswordError(ze)) {
                    throw ArchiveIncorrectPasswordException("Incorrect password. Please try again.")
                }
                throw ze
            } catch (t: Throwable) {
                runCatching { tempPart.delete() }
                throw t
            }
            completed++
            onProgress(ArchiveProgress(entryName, completed, totalItems, bytesProcessed, totalBytes))
        }
        return extractedFiles
    }

    private fun isWrongPasswordError(ze: ZipException): Boolean {
        if (ze.type == ZipException.Type.WRONG_PASSWORD) return true
        val msg = ze.message?.lowercase(Locale.US).orEmpty()
        return msg.contains("wrong password") ||
            msg.contains("incorrect password") ||
            msg.contains("empty or null password") ||
            msg.contains("mac") ||
            msg.contains("crc")
    }

    private suspend fun extractSevenZ(
        archiveFile: File,
        destDir: File,
        conflictState: ConflictState,
        onProgress: (ArchiveProgress) -> Unit
    ): Int {
        val destCanonical = destDir.canonicalPath
        val buffer = ByteArray(64 * 1024)
        var extractedFiles = 0
        var completed = 0
        var bytesProcessed = 0L

        RandomAccessFile(archiveFile, "r").use { raf ->
            SevenZFile(raf.channel).use { sz ->
                var totalItems = 0
                var totalBytes = 0L
                for (e in sz.entries) {
                    totalItems++
                    totalBytes += e.size.coerceAtLeast(0L)
                }
                totalItems = totalItems.coerceAtLeast(1)

                var entry = sz.nextEntry
                while (entry != null) {
                    currentCoroutineContext().ensureActive()
                    if (entry.isDirectory) {
                        resolveSafeTarget(destDir, destCanonical, entry.name).mkdirs()
                    } else {
                        val target = conflictState.resolveTarget(destDir, destCanonical, entry.name)
                        if (target == null) {
                            // Must drain 7z stream to advance to next entry cleanly
                            while (sz.read(buffer) > 0) {
                                currentCoroutineContext().ensureActive()
                            }
                        } else {
                            target.parentFile?.mkdirs()
                            BufferedOutputStream(FileOutputStream(target)).use { output ->
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val read = sz.read(buffer)
                                    if (read <= 0) break
                                    output.write(buffer, 0, read)
                                    bytesProcessed += read
                                    onProgress(
                                        ArchiveProgress(entry.name, completed, totalItems, bytesProcessed, totalBytes)
                                    )
                                }
                            }
                            extractedFiles++
                        }
                    }
                    completed++
                    onProgress(ArchiveProgress(entry.name, completed, totalItems, bytesProcessed, totalBytes))
                    entry = sz.nextEntry
                }
            }
        }
        return extractedFiles
    }

    private suspend fun extractRar(
        archiveFile: File,
        destDir: File,
        conflictState: ConflictState,
        onProgress: (ArchiveProgress) -> Unit
    ): Int {
        val destCanonical = destDir.canonicalPath
        try {
            Archive(archiveFile).use { rar ->
                if (rar.isEncrypted) {
                    throw IllegalStateException("Encrypted RAR archives are not supported")
                }
                val headers = rar.fileHeaders
                val totalItems = headers.size.coerceAtLeast(1)
                val totalBytes = headers.sumOf { it.fullUnpackSize.coerceAtLeast(0L) }
                var completed = 0
                var bytesProcessed = 0L
                var extractedFiles = 0

                for (fh in headers) {
                    currentCoroutineContext().ensureActive()
                    val name = fh.fileName.replace('\\', '/')
                    if (fh.isDirectory) {
                        resolveSafeTarget(destDir, destCanonical, name).mkdirs()
                    } else {
                        val target = conflictState.resolveTarget(destDir, destCanonical, name)
                        if (target != null) {
                            target.parentFile?.mkdirs()
                            BufferedOutputStream(FileOutputStream(target)).use { output ->
                                rar.extractFile(fh, output)
                            }
                            bytesProcessed += fh.fullUnpackSize.coerceAtLeast(0L)
                            extractedFiles++
                        }
                    }
                    completed++
                    onProgress(ArchiveProgress(name, completed, totalItems, bytesProcessed, totalBytes))
                }
                return extractedFiles
            }
        } catch (_: UnsupportedRarV5Exception) {
            throw IllegalStateException(
                "RAR5 format is not supported by the built-in extractor. Tap \"Open With\" to open with an external archive app."
            )
        }
    }

    private suspend fun extractTar(
        archiveFile: File,
        fmt: ArchiveFormat,
        destDir: File,
        conflictState: ConflictState,
        onProgress: (ArchiveProgress) -> Unit
    ): Int {
        val destCanonical = destDir.canonicalPath
        val buffer = ByteArray(64 * 1024)
        var count = 0
        var bytesProcessed = 0L
        val approxTotalBytes = archiveFile.length().coerceAtLeast(1L)

        openTarStream(archiveFile, fmt).use { tar ->
            var entry = tar.nextTarEntry
            while (entry != null) {
                currentCoroutineContext().ensureActive()
                if (entry.isDirectory) {
                    resolveSafeTarget(destDir, destCanonical, entry.name).mkdirs()
                } else {
                    val target = conflictState.resolveTarget(destDir, destCanonical, entry.name)
                    if (target != null) {
                        target.parentFile?.mkdirs()
                        BufferedOutputStream(FileOutputStream(target)).use { output ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = tar.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                                bytesProcessed += read
                            }
                        }
                        count++
                    }
                }
                onProgress(
                    ArchiveProgress(
                        currentItem = entry.name,
                        completedItems = count,
                        totalItems = count + 1,
                        bytesProcessed = bytesProcessed.coerceAtMost(approxTotalBytes),
                        totalBytes = approxTotalBytes
                    )
                )
                entry = tar.nextTarEntry
            }
        }
        return count
    }

    private suspend fun extractSingleCompressed(
        archiveFile: File,
        displayName: String,
        fmt: ArchiveFormat,
        destDir: File,
        conflictState: ConflictState,
        onProgress: (ArchiveProgress) -> Unit
    ): Int {
        val destCanonical = destDir.canonicalPath
        val outName = displayName.substringBeforeLast('.', "${displayName}.out")
        val target = conflictState.resolveTarget(destDir, destCanonical, outName) ?: return 0
        target.parentFile?.mkdirs()
        val buffer = ByteArray(64 * 1024)
        var bytesProcessed = 0L
        val total = archiveFile.length().coerceAtLeast(1L)

        openCompressedInput(archiveFile, fmt).use { input ->
            BufferedOutputStream(FileOutputStream(target)).use { output ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    bytesProcessed += read
                    onProgress(ArchiveProgress(outName, 0, 1, bytesProcessed.coerceAtMost(total), total))
                }
            }
        }
        onProgress(ArchiveProgress(outName, 1, 1, total, total))
        return 1
    }

    private fun openTarStream(file: File, fmt: ArchiveFormat): TarArchiveInputStream {
        val base = BufferedInputStream(FileInputStream(file))
        val inner: InputStream = when (fmt) {
            ArchiveFormat.TAR_GZ -> GzipCompressorInputStream(base)
            ArchiveFormat.TAR_BZ2 -> BZip2CompressorInputStream(base)
            ArchiveFormat.TAR_XZ -> XZCompressorInputStream(base)
            else -> base
        }
        return TarArchiveInputStream(inner)
    }

    private fun openCompressedInput(file: File, fmt: ArchiveFormat): InputStream {
        val base = BufferedInputStream(FileInputStream(file))
        return when (fmt) {
            ArchiveFormat.GZ -> GzipCompressorInputStream(base)
            ArchiveFormat.BZ2 -> BZip2CompressorInputStream(base)
            ArchiveFormat.XZ -> XZCompressorInputStream(base)
            else -> base
        }
    }

    private fun resolveSafeTarget(destDir: File, destCanonical: String, entryName: String): File {
        val sanitized = entryName.replace('\\', '/').trimStart('/')
        val candidate = File(destDir, sanitized)
        val canonical = candidate.canonicalPath
        if (canonical != destCanonical && !canonical.startsWith("$destCanonical${File.separator}")) {
            throw SecurityException("Blocked unsafe archive entry path: $entryName")
        }
        return candidate
    }
}
