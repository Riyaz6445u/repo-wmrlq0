package com.example.data

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import com.example.model.BrowserLocation
import com.example.model.EditorDocument
import com.example.model.EditorLanguage
import com.example.model.FileEntry
import com.example.model.FileProperties
import com.example.model.LineEnding
import com.example.model.StorageStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

sealed class LoadedDocument {
    data class EditableText(
        val document: EditorDocument,
        val content: String
    ) : LoadedDocument()

    data class LargeReadOnly(
        val document: EditorDocument,
        val lineIndex: LargeFileLineIndex
    ) : LoadedDocument()

    data class BinaryFile(
        val document: EditorDocument
    ) : LoadedDocument()
}

class StorageRepository(private val context: Context) {

    companion object {
        const val EDITABLE_SOFT_LIMIT_BYTES = 512 * 1024L // 512 KB
        const val EDITABLE_HARD_LIMIT_BYTES = 3 * 1024 * 1024L // 3 MB

        private val KNOWN_BINARY_EXTENSIONS = setOf(
            "png", "jpg", "jpeg", "webp", "gif", "bmp", "ico", "heic", "avif",
            "mp3", "wav", "ogg", "flac", "aac", "m4a",
            "mp4", "mkv", "avi", "mov", "webm", "3gp",
            "zip", "rar", "7z", "tar", "gz", "bz2", "xz",
            "apk", "aab", "dex", "so", "jar", "aar", "class", "o", "a",
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
            "ttf", "otf", "woff", "woff2", "eot",
            "exe", "dll", "bin", "iso", "img", "db", "sqlite"
        )

        private val KNOWN_TEXT_EXTENSIONS = setOf(
            "txt", "text", "log", "md", "markdown", "json", "json5", "geojson",
            "xml", "xsd", "xsl", "svg", "html", "htm", "xhtml", "css", "scss", "less",
            "js", "mjs", "cjs", "ts", "jsx", "tsx", "py", "pyw", "pyi",
            "kt", "kts", "java", "c", "cpp", "cc", "h", "hpp", "cs", "go", "rs",
            "rb", "php", "pl", "swift", "dart", "scala", "groovy", "gradle",
            "sh", "bash", "zsh", "fish", "bat", "cmd", "ps1",
            "yaml", "yml", "toml", "ini", "cfg", "conf", "properties", "env",
            "sql", "csv", "tsv", "gitignore", "dockerfile", "makefile", "cmake"
        )

        fun guessMimeTypeSafe(fileName: String): String {
            val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
            if (ext.isEmpty()) return "text/plain"
            return when (ext) {
                "json", "json5" -> "application/json"
                "xml", "xsd", "xsl" -> "application/xml"
                "html", "htm" -> "text/html"
                "css" -> "text/css"
                "js", "mjs", "ts" -> "application/javascript"
                "md", "markdown" -> "text/markdown"
                "kt", "kts", "java", "py", "sh", "yaml", "yml", "sql", "ini", "conf", "log" -> "text/plain"
                else -> runCatching { MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext) }.getOrNull()
                    ?: "text/plain"
            }
        }

        fun toLocalFileEntry(file: File): FileEntry {
            val ext = if (file.isDirectory) "" else file.name.substringAfterLast('.', "").lowercase(Locale.US)
            val childCount = if (file.isDirectory) {
                runCatching { file.list()?.size?.toLong() ?: 0L }.getOrDefault(0L)
            } else {
                runCatching { file.length() }.getOrDefault(0L)
            }
            return FileEntry(
                id = file.absolutePath,
                name = file.name,
                isDirectory = file.isDirectory,
                sizeBytes = childCount,
                lastModifiedMillis = runCatching { file.lastModified() }.getOrDefault(0L),
                mimeType = if (file.isDirectory) null else guessMimeTypeSafe(file.name),
                extension = ext,
                isWritable = runCatching { file.canWrite() }.getOrDefault(false),
                localPath = file.absolutePath
            )
        }

        fun matchesSearchQuery(fileName: String, query: String): Boolean {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return true
            val normalized = if (trimmed.startsWith("*.")) trimmed.substring(1) else trimmed
            if (normalized.isEmpty()) return true
            return fileName.contains(normalized, ignoreCase = true)
        }

        /**
         * Iterative, cancellation-safe, symlink-safe directory search for files and folders.
         * Supports partial names, exact extensions (.apk), and wildcard patterns (*.txt).
         */
        suspend fun searchLocalTree(
            rootDir: File,
            query: String,
            showHiddenFiles: Boolean,
            maxResults: Int = 500,
            maxVisitedDirs: Int = 6000,
            onPartialResults: (suspend (List<FileEntry>) -> Unit)? = null
        ): List<FileEntry> {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return emptyList()
            if (!rootDir.exists() || !rootDir.isDirectory) {
                throw IllegalStateException("Directory does not exist")
            }
            if (!rootDir.canRead()) {
                throw SecurityException("Permission denied for ${rootDir.absolutePath}")
            }

            val results = ArrayList<FileEntry>(64)
            val seenIds = HashSet<String>(128)
            val visitedDirs = HashSet<String>(256)
            val queue = ArrayDeque<File>()

            runCatching { rootDir.canonicalPath }.getOrNull()?.let { visitedDirs.add(it) }
            queue.add(rootDir)

            var dirsVisited = 0
            var lastEmitTime = System.currentTimeMillis()
            var lastEmittedSize = 0

            while (queue.isNotEmpty() && results.size < maxResults && dirsVisited < maxVisitedDirs) {
                currentCoroutineContext().ensureActive()
                val dir = queue.removeFirst()
                dirsVisited++

                val children = runCatching { dir.listFiles() }.getOrNull() ?: continue
                for (child in children) {
                    currentCoroutineContext().ensureActive()
                    val childName = child.name
                    if (!showHiddenFiles && childName.startsWith(".")) continue

                    if (matchesSearchQuery(childName, trimmed)) {
                        val entry = runCatching { toLocalFileEntry(child) }.getOrNull()
                        if (entry != null && seenIds.add(entry.id)) {
                            results.add(entry)
                            val now = System.currentTimeMillis()
                            if (onPartialResults != null &&
                                (results.size - lastEmittedSize >= 25 || now - lastEmitTime >= 140L)
                            ) {
                                lastEmittedSize = results.size
                                lastEmitTime = now
                                onPartialResults(results.toList())
                            }
                            if (results.size >= maxResults) break
                        }
                    }

                    if (child.isDirectory) {
                        val canonical = runCatching { child.canonicalPath }.getOrNull()
                        if (canonical != null && visitedDirs.add(canonical)) {
                            queue.addLast(child)
                        }
                    }
                }
            }
            return results
        }
    }

    fun hasInternalStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            val readGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            val writeGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            readGranted && writeGranted
        }
    }

    @Suppress("DEPRECATION")
    fun getInternalStorageRoot(): BrowserLocation.LocalDirectory {
        val extDir = Environment.getExternalStorageDirectory()
        val path = extDir?.absolutePath ?: "/storage/emulated/0"
        return BrowserLocation.LocalDirectory(
            path = path,
            rootPath = path,
            rootTitle = path
        )
    }

    @Suppress("DEPRECATION")
    fun getInternalStorageStats(): StorageStats {
        return runCatching {
            val path = Environment.getExternalStorageDirectory()?.path ?: "/storage/emulated/0"
            val stat = StatFs(path)
            val total = stat.totalBytes
            val avail = stat.availableBytes
            StorageStats(
                usedBytes = (total - avail).coerceAtLeast(0L),
                totalBytes = total.coerceAtLeast(0L)
            )
        }.getOrDefault(StorageStats())
    }

    suspend fun listDirectory(location: BrowserLocation): Result<List<FileEntry>> =
        withContext(Dispatchers.IO) {
            runCatching {
                when (location) {
                    is BrowserLocation.LocalDirectory -> listLocalDirectory(File(location.path))
                    is BrowserLocation.SafDirectory -> listSafDirectory(
                        dirUri = Uri.parse(location.uriString),
                        treeUri = Uri.parse(location.treeUriString)
                    )
                }
            }
        }

    private fun listLocalDirectory(dir: File): List<FileEntry> {
        if (!dir.exists() || !dir.isDirectory) {
            throw IllegalStateException("Directory does not exist")
        }
        val files = dir.listFiles() ?: throw IllegalStateException("Internal storage permission required")
        return files.map { file -> toLocalFileEntry(file) }
    }

    suspend fun searchDirectoryRecursively(
        location: BrowserLocation,
        query: String,
        showHiddenFiles: Boolean,
        maxResults: Int = 500,
        maxVisitedDirs: Int = 6000,
        onPartialResults: (suspend (List<FileEntry>) -> Unit)? = null
    ): Result<List<FileEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            if (!hasInternalStoragePermission()) {
                throw SecurityException("Internal storage permission required")
            }
            when (location) {
                is BrowserLocation.LocalDirectory -> {
                    searchLocalTree(
                        rootDir = File(location.path),
                        query = query,
                        showHiddenFiles = showHiddenFiles,
                        maxResults = maxResults,
                        maxVisitedDirs = maxVisitedDirs,
                        onPartialResults = onPartialResults
                    )
                }

                is BrowserLocation.SafDirectory -> {
                    listSafDirectory(
                        dirUri = Uri.parse(location.uriString),
                        treeUri = Uri.parse(location.treeUriString)
                    ).filter { entry ->
                        (showHiddenFiles || !entry.name.startsWith(".")) &&
                            matchesSearchQuery(entry.name, query)
                    }
                }
            }
        }
    }

    fun matchesSearchQuery(fileName: String, query: String): Boolean {
        return Companion.matchesSearchQuery(fileName, query)
    }

    private fun listSafDirectory(dirUri: Uri, treeUri: Uri): List<FileEntry> {
        val docId = DocumentsContract.getDocumentId(dirUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS
        )

        val entries = ArrayList<FileEntry>()
        val resolver = context.contentResolver
        try {
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                val flagsIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)

                while (cursor.moveToNext()) {
                    val childId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: "Unnamed" else "Unnamed"
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    val size = if (!isDir && sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                    val modified = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                    val flags = if (flagsIdx >= 0 && !cursor.isNull(flagsIdx)) cursor.getInt(flagsIdx) else 0
                    val writable = (flags and DocumentsContract.Document.FLAG_SUPPORTS_WRITE) != 0
                    val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    val ext = if (isDir) "" else name.substringAfterLast('.', "").lowercase(Locale.US)

                    entries.add(
                        FileEntry(
                            id = childUri.toString(),
                            name = name,
                            isDirectory = isDir,
                            sizeBytes = size,
                            lastModifiedMillis = modified,
                            mimeType = if (isDir) null else mime,
                            extension = ext,
                            isWritable = writable,
                            contentUri = childUri,
                            parentTreeUri = treeUri
                        )
                    )
                }
                return entries
            }
        } catch (_: Exception) {
            // Fall through to DocumentFile
        }

        val docDir = DocumentFile.fromTreeUri(context, dirUri)
            ?: throw IllegalStateException("Unable to access folder")
        return docDir.listFiles().map { doc ->
            val name = doc.name ?: "Unnamed"
            val isDir = doc.isDirectory
            val ext = if (isDir) "" else name.substringAfterLast('.', "").lowercase(Locale.US)
            FileEntry(
                id = doc.uri.toString(),
                name = name,
                isDirectory = isDir,
                sizeBytes = if (isDir) 0L else doc.length(),
                lastModifiedMillis = doc.lastModified(),
                mimeType = if (isDir) null else doc.type,
                extension = ext,
                isWritable = doc.canWrite(),
                contentUri = doc.uri,
                parentTreeUri = treeUri
            )
        }
    }

    suspend fun createTextFile(
        location: BrowserLocation,
        fileName: String
    ): Result<FileEntry> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanName = fileName.trim()
            require(cleanName.isNotEmpty() && !cleanName.contains('/') && !cleanName.contains('\\')) {
                "Invalid file name"
            }
            when (location) {
                is BrowserLocation.LocalDirectory -> {
                    val target = File(location.path, cleanName)
                    if (target.exists()) throw IllegalStateException("File already exists")
                    if (!target.createNewFile()) throw IllegalStateException("Could not create file")
                    val ext = cleanName.substringAfterLast('.', "").lowercase(Locale.US)
                    FileEntry(
                        id = target.absolutePath,
                        name = target.name,
                        isDirectory = false,
                        sizeBytes = 0L,
                        lastModifiedMillis = target.lastModified(),
                        mimeType = guessMimeType(cleanName),
                        extension = ext,
                        isWritable = target.canWrite(),
                        localPath = target.absolutePath
                    )
                }

                is BrowserLocation.SafDirectory -> {
                    val parentUri = Uri.parse(location.uriString)
                    val mime = guessMimeType(cleanName)
                    val createdUri = DocumentsContract.createDocument(
                        context.contentResolver,
                        parentUri,
                        mime,
                        cleanName
                    ) ?: throw IllegalStateException("Could not create file")
                    val ext = cleanName.substringAfterLast('.', "").lowercase(Locale.US)
                    FileEntry(
                        id = createdUri.toString(),
                        name = cleanName,
                        isDirectory = false,
                        sizeBytes = 0L,
                        lastModifiedMillis = System.currentTimeMillis(),
                        mimeType = mime,
                        extension = ext,
                        isWritable = true,
                        contentUri = createdUri,
                        parentTreeUri = Uri.parse(location.treeUriString)
                    )
                }
            }
        }
    }

    suspend fun createFolder(
        location: BrowserLocation,
        folderName: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanName = folderName.trim()
            require(cleanName.isNotEmpty() && !cleanName.contains('/') && !cleanName.contains('\\')) {
                "Invalid folder name"
            }
            when (location) {
                is BrowserLocation.LocalDirectory -> {
                    val target = File(location.path, cleanName)
                    if (target.exists()) throw IllegalStateException("Folder already exists")
                    if (!target.mkdir()) throw IllegalStateException("Could not create folder")
                }

                is BrowserLocation.SafDirectory -> {
                    val parentUri = Uri.parse(location.uriString)
                    DocumentsContract.createDocument(
                        context.contentResolver,
                        parentUri,
                        DocumentsContract.Document.MIME_TYPE_DIR,
                        cleanName
                    ) ?: throw IllegalStateException("Could not create folder")
                }
            }
            Unit
        }
    }

    suspend fun renameEntry(entry: FileEntry, newName: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val cleanName = newName.trim()
                require(cleanName.isNotEmpty() && !cleanName.contains('/') && !cleanName.contains('\\')) {
                    "Invalid name"
                }
                if (entry.localPath != null) {
                    val src = File(entry.localPath)
                    val dst = File(src.parentFile, cleanName)
                    if (dst.exists()) throw IllegalStateException("A file with that name already exists")
                    if (!src.renameTo(dst)) throw IllegalStateException("Rename failed")
                } else if (entry.contentUri != null) {
                    DocumentsContract.renameDocument(
                        context.contentResolver,
                        entry.contentUri,
                        cleanName
                    ) ?: throw IllegalStateException("Rename failed")
                } else {
                    throw IllegalStateException("Unsupported file target")
                }
                Unit
            }
        }

    suspend fun deleteEntry(entry: FileEntry): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (entry.localPath != null) {
                    val file = File(entry.localPath)
                    val deleted = if (file.isDirectory) file.deleteRecursively() else file.delete()
                    if (!deleted) throw IllegalStateException("Delete failed")
                } else if (entry.contentUri != null) {
                    val deleted = DocumentsContract.deleteDocument(context.contentResolver, entry.contentUri)
                    if (!deleted) throw IllegalStateException("Delete failed")
                } else {
                    throw IllegalStateException("Unsupported file target")
                }
                Unit
            }
        }

    suspend fun copyOrMoveEntry(
        entry: FileEntry,
        destinationLocation: BrowserLocation,
        move: Boolean
    ): Result<FileEntry> = withContext(Dispatchers.IO) {
        runCatching {
            val localDest = destinationLocation as? BrowserLocation.LocalDirectory
                ?: throw IllegalStateException("Destination must be an internal storage folder")
            val destDir = File(localDest.path)
            if (!destDir.exists() || !destDir.isDirectory) {
                throw IllegalStateException("Destination folder does not exist")
            }

            val destFile: File = when {
                entry.localPath != null -> {
                    val src = File(entry.localPath)
                    if (!src.exists()) {
                        throw IllegalStateException("Source no longer exists")
                    }
                    val srcCanonical = src.canonicalPath
                    val destDirCanonical = destDir.canonicalPath
                    if (src.isDirectory &&
                        (destDirCanonical == srcCanonical ||
                            destDirCanonical.startsWith(srcCanonical + File.separator))
                    ) {
                        throw IllegalStateException("Cannot place a folder inside itself")
                    }

                    if (move) {
                        if (src.parentFile?.canonicalPath == destDirCanonical) {
                            throw IllegalStateException("Already in this folder")
                        }
                        val target = File(destDir, src.name)
                        if (target.exists()) {
                            throw IllegalStateException("\"${src.name}\" already exists in destination")
                        }
                        if (!src.renameTo(target)) {
                            if (src.isDirectory) {
                                if (!src.copyRecursively(target, overwrite = false)) {
                                    throw IllegalStateException("Failed to copy folder")
                                }
                                if (!src.deleteRecursively()) {
                                    throw IllegalStateException("Copied folder, but failed to remove original")
                                }
                            } else {
                                src.copyTo(target, overwrite = false)
                                if (!src.delete()) {
                                    throw IllegalStateException("Copied file, but failed to remove original")
                                }
                            }
                        }
                        target
                    } else {
                        val target = resolveUniqueTarget(destDir, src.name, src.isDirectory)
                        if (src.isDirectory) {
                            if (!src.copyRecursively(target, overwrite = false)) {
                                throw IllegalStateException("Failed to copy folder")
                            }
                        } else {
                            src.copyTo(target, overwrite = false)
                        }
                        target
                    }
                }

                entry.contentUri != null -> {
                    if (entry.isDirectory) {
                        throw IllegalStateException("External folder copy is not supported")
                    }
                    val target = resolveUniqueTarget(destDir, entry.name, isDirectory = false)
                    openInputStream(null, entry.contentUri).use { input ->
                        FileOutputStream(target).use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                        }
                    }
                    if (move) {
                        val deleted = runCatching {
                            DocumentsContract.deleteDocument(context.contentResolver, entry.contentUri)
                        }.getOrDefault(false)
                        if (!deleted) {
                            throw IllegalStateException("Copied file, but source document could not be deleted")
                        }
                    }
                    target
                }

                else -> throw IllegalStateException("Unsupported source item")
            }

            val ext = if (destFile.isDirectory) "" else destFile.name.substringAfterLast('.', "").lowercase(Locale.US)
            val sizeOrCount = if (destFile.isDirectory) destFile.list()?.size?.toLong() ?: 0L else destFile.length()
            FileEntry(
                id = destFile.absolutePath,
                name = destFile.name,
                isDirectory = destFile.isDirectory,
                sizeBytes = sizeOrCount,
                lastModifiedMillis = destFile.lastModified(),
                mimeType = if (destFile.isDirectory) null else guessMimeType(destFile.name),
                extension = ext,
                isWritable = destFile.canWrite(),
                localPath = destFile.absolutePath
            )
        }
    }

    private fun resolveUniqueTarget(destDir: File, originalName: String, isDirectory: Boolean): File {
        var candidate = File(destDir, originalName)
        if (!candidate.exists()) return candidate

        val dotIndex = if (isDirectory) -1 else originalName.lastIndexOf('.')
        val base = if (dotIndex > 0) originalName.substring(0, dotIndex) else originalName
        val suffix = if (dotIndex > 0) originalName.substring(dotIndex) else ""

        var counter = 1
        while (candidate.exists()) {
            candidate = File(destDir, "$base ($counter)$suffix")
            counter++
        }
        return candidate
    }

    suspend fun getDetailedProperties(entry: FileEntry): FileProperties = withContext(Dispatchers.IO) {
        val typeLabel = com.example.util.ExternalAppHelper.describeFileType(entry)
        val mime = if (entry.isDirectory) {
            "inode/directory"
        } else {
            com.example.util.ExternalAppHelper.getAccurateMimeType(entry.name, entry.mimeType)
        }
        val location = entry.localPath ?: entry.contentUri?.toString() ?: "—"

        if (entry.localPath != null) {
            val file = File(entry.localPath)
            var createdMillis = 0L
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && file.exists()) {
                createdMillis = runCatching {
                    val attrs = java.nio.file.Files.readAttributes(
                        file.toPath(),
                        java.nio.file.attribute.BasicFileAttributes::class.java
                    )
                    attrs.creationTime().toMillis()
                }.getOrDefault(0L)
            }
            var totalBytes = if (file.isFile) file.length() else 0L
            var itemCount = 0
            if (file.isDirectory) {
                val stats = measureDirectoryStats(file)
                totalBytes = stats.first
                itemCount = stats.second
            }
            FileProperties(
                name = entry.name,
                fileType = typeLabel,
                sizeBytes = totalBytes,
                folderItemCount = itemCount,
                createdMillis = createdMillis,
                modifiedMillis = if (file.exists()) file.lastModified() else entry.lastModifiedMillis,
                location = file.absolutePath,
                mimeType = mime,
                isDirectory = entry.isDirectory,
                isWritable = file.canWrite()
            )
        } else {
            FileProperties(
                name = entry.name,
                fileType = typeLabel,
                sizeBytes = entry.sizeBytes,
                folderItemCount = if (entry.isDirectory) entry.sizeBytes.toInt() else 0,
                createdMillis = 0L,
                modifiedMillis = entry.lastModifiedMillis,
                location = location,
                mimeType = mime,
                isDirectory = entry.isDirectory,
                isWritable = entry.isWritable
            )
        }
    }

    private fun measureDirectoryStats(dir: File): Pair<Long, Int> {
        var totalSize = 0L
        var count = 0
        val stack = ArrayDeque<File>()
        stack.add(dir)
        var visitedDirs = 0
        while (stack.isNotEmpty() && visitedDirs < 4000) {
            val current = stack.removeFirst()
            visitedDirs++
            val children = current.listFiles() ?: continue
            for (child in children) {
                count++
                if (child.isDirectory) {
                    stack.add(child)
                } else {
                    totalSize += child.length()
                }
            }
        }
        return totalSize to count
    }

    suspend fun materializeToCacheFile(entry: FileEntry, prefix: String = "cache_"): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (entry.localPath != null) {
                    val local = File(entry.localPath)
                    if (!local.exists()) throw IllegalStateException("File does not exist")
                    return@runCatching local
                }
                val uri = entry.contentUri ?: throw IllegalStateException("No file source")
                val safeExt = entry.extension.takeIf { it.isNotEmpty() }?.let { ".$it" } ?: ".tmp"
                val cacheDir = File(context.cacheDir, "temp_files").apply { mkdirs() }
                val temp = File.createTempFile(prefix, safeExt, cacheDir)
                openInputStream(null, uri).use { input ->
                    FileOutputStream(temp).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
                temp
            }
        }

    suspend fun loadDocument(
        localPath: String?,
        contentUri: Uri?,
        forceEditable: Boolean = false
    ): Result<LoadedDocument> = withContext(Dispatchers.IO) {
        runCatching {
            val meta = resolveMetadata(localPath, contentUri)
            val ext = meta.displayName.substringAfterLast('.', "").lowercase(Locale.US)

            if (ext in KNOWN_BINARY_EXTENSIONS && ext !in KNOWN_TEXT_EXTENSIONS) {
                return@runCatching LoadedDocument.BinaryFile(meta.copy(isBinary = true, isReadOnly = true))
            }

            val isBinary = openInputStream(localPath, contentUri).use { stream ->
                isLikelyBinary(stream)
            }
            if (isBinary) {
                return@runCatching LoadedDocument.BinaryFile(meta.copy(isBinary = true, isReadOnly = true))
            }

            val size = meta.sizeBytes
            if (!forceEditable && size > EDITABLE_SOFT_LIMIT_BYTES) {
                val lineIndex = buildLargeFileIndex(localPath, contentUri)
                return@runCatching LoadedDocument.LargeReadOnly(
                    document = meta.copy(
                        isLargeFile = true,
                        isReadOnly = true,
                        lineCount = lineIndex.lineCount,
                        sizeBytes = lineIndex.fileSizeBytes
                    ),
                    lineIndex = lineIndex
                )
            }

            if (forceEditable && size > EDITABLE_HARD_LIMIT_BYTES) {
                throw IllegalStateException("File is too large for full edit buffer (> 3 MB)")
            }

            val rawBytes = openInputStream(localPath, contentUri).use { it.readBytes() }
            val hasBom = rawBytes.size >= 3 &&
                rawBytes[0] == 0xEF.toByte() &&
                rawBytes[1] == 0xBB.toByte() &&
                rawBytes[2] == 0xBF.toByte()
            val offset = if (hasBom) 3 else 0
            val rawString = String(rawBytes, offset, rawBytes.size - offset, StandardCharsets.UTF_8)
            val lineEnding = if (rawString.contains("\r\n")) LineEnding.CRLF else LineEnding.LF
            val normalized = if (lineEnding == LineEnding.CRLF) {
                rawString.replace("\r\n", "\n")
            } else {
                rawString
            }
            val lines = if (normalized.isEmpty()) 1 else normalized.count { it == '\n' } + 1

            LoadedDocument.EditableText(
                document = meta.copy(
                    hasUtf8Bom = hasBom,
                    lineEnding = lineEnding,
                    sizeBytes = rawBytes.size.toLong(),
                    lineCount = lines,
                    charCount = normalized.length,
                    isReadOnly = !meta.isWritable,
                    isLargeFile = size > EDITABLE_SOFT_LIMIT_BYTES
                ),
                content = normalized
            )
        }
    }

    suspend fun saveDocument(
        document: EditorDocument,
        text: String,
        createBackup: Boolean = false
    ): Result<EditorDocument> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildOutputBytes(text, document.lineEnding, document.hasUtf8Bom)
            when {
                document.localPath != null -> {
                    val file = File(document.localPath)
                    if (createBackup && file.exists() && file.length() > 0L) {
                        val backupFile = File(file.parentFile, "${file.name}.bak")
                        runCatching { file.copyTo(backupFile, overwrite = true) }
                    }
                    FileOutputStream(file, false).use { out ->
                        BufferedOutputStream(out).use { bos ->
                            bos.write(payload)
                            bos.flush()
                        }
                    }
                    document.copy(
                        sizeBytes = payload.size.toLong(),
                        lastModifiedMillis = file.lastModified(),
                        charCount = text.length,
                        lineCount = if (text.isEmpty()) 1 else text.count { it == '\n' } + 1,
                        isDirty = false,
                        isNewUntitled = false
                    )
                }

                document.contentUri != null -> {
                    openOutputStreamSafely(context.contentResolver, document.contentUri).use { out ->
                        BufferedOutputStream(out).use { bos ->
                            bos.write(payload)
                            bos.flush()
                        }
                    }
                    val refreshed = resolveMetadata(null, document.contentUri)
                    document.copy(
                        displayName = refreshed.displayName,
                        locationLabel = refreshed.locationLabel,
                        sizeBytes = payload.size.toLong(),
                        lastModifiedMillis = System.currentTimeMillis(),
                        charCount = text.length,
                        lineCount = if (text.isEmpty()) 1 else text.count { it == '\n' } + 1,
                        isWritable = true,
                        isDirty = false,
                        isNewUntitled = false
                    )
                }

                else -> throw IllegalStateException("No save destination selected")
            }
        }
    }

    suspend fun saveAsUri(
        targetUri: Uri,
        document: EditorDocument,
        text: String
    ): Result<EditorDocument> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildOutputBytes(text, document.lineEnding, document.hasUtf8Bom)
            openOutputStreamSafely(context.contentResolver, targetUri).use { out ->
                BufferedOutputStream(out).use { bos ->
                    bos.write(payload)
                    bos.flush()
                }
            }
            val meta = resolveMetadata(null, targetUri)
            meta.copy(
                hasUtf8Bom = document.hasUtf8Bom,
                lineEnding = document.lineEnding,
                sizeBytes = payload.size.toLong(),
                lastModifiedMillis = System.currentTimeMillis(),
                charCount = text.length,
                lineCount = if (text.isEmpty()) 1 else text.count { it == '\n' } + 1,
                isWritable = true,
                isReadOnly = false,
                isDirty = false,
                isNewUntitled = false
            )
        }
    }

    private fun buildOutputBytes(
        text: String,
        lineEnding: LineEnding,
        hasUtf8Bom: Boolean
    ): ByteArray {
        val normalized = if (lineEnding == LineEnding.CRLF) {
            text.replace("\n", "\r\n")
        } else {
            text
        }
        val contentBytes = normalized.toByteArray(StandardCharsets.UTF_8)
        if (!hasUtf8Bom) return contentBytes
        val out = ByteArrayOutputStream(contentBytes.size + 3)
        out.write(0xEF)
        out.write(0xBB)
        out.write(0xBF)
        out.write(contentBytes)
        return out.toByteArray()
    }

    private fun buildLargeFileIndex(localPath: String?, contentUri: Uri?): LargeFileLineIndex {
        if (localPath != null) {
            val file = File(localPath)
            return LargeFileLineIndex.build(file, deleteBackingOnClose = false)
        }
        requireNotNull(contentUri)
        val tempFile = File.createTempFile("textpad_view_", ".tmp", context.cacheDir)
        openInputStream(null, contentUri).use { input ->
            FileOutputStream(tempFile).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        }
        return LargeFileLineIndex.build(tempFile, deleteBackingOnClose = true)
    }

    private fun resolveMetadata(localPath: String?, contentUri: Uri?): EditorDocument {
        if (localPath != null) {
            val file = File(localPath)
            val name = file.name
            return EditorDocument(
                displayName = name,
                locationLabel = file.absolutePath,
                localPath = file.absolutePath,
                language = EditorLanguage.fromFileName(name),
                sizeBytes = file.length(),
                lastModifiedMillis = file.lastModified(),
                mimeType = guessMimeType(name),
                isWritable = file.canWrite()
            )
        }

        requireNotNull(contentUri)
        var name = "Document.txt"
        var size = 0L
        var modified = 0L
        val mime = context.contentResolver.getType(contentUri) ?: "text/plain"

        context.contentResolver.query(contentUri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    name = cursor.getString(nameIdx)
                }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    size = cursor.getLong(sizeIdx)
                }
                if (modIdx >= 0 && !cursor.isNull(modIdx)) {
                    modified = cursor.getLong(modIdx)
                }
            }
        }

        val doc = DocumentFile.fromSingleUri(context, contentUri)
        if (size == 0L && doc != null) {
            size = doc.length()
        }
        if (modified == 0L && doc != null) {
            modified = doc.lastModified()
        }
        val canWrite = doc?.canWrite() ?: true

        return EditorDocument(
            displayName = name,
            locationLabel = contentUri.toString(),
            contentUri = contentUri,
            language = EditorLanguage.fromFileName(name),
            sizeBytes = size,
            lastModifiedMillis = modified,
            mimeType = mime,
            isWritable = canWrite
        )
    }

    private fun openInputStream(localPath: String?, contentUri: Uri?): InputStream {
        return when {
            localPath != null -> File(localPath).inputStream()
            contentUri != null -> context.contentResolver.openInputStream(contentUri)
                ?: throw IllegalStateException("Cannot open input stream")
            else -> throw IllegalStateException("No file source")
        }
    }

    private fun openOutputStreamSafely(resolver: ContentResolver, uri: Uri): OutputStream {
        val modes = listOf("wt", "rwt", "w")
        var lastError: Exception? = null
        for (mode in modes) {
            try {
                val stream = resolver.openOutputStream(uri, mode)
                if (stream != null) return stream
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("Unable to open output stream")
    }

    private fun isLikelyBinary(inputStream: InputStream): Boolean {
        val sample = ByteArray(8192)
        val bis = BufferedInputStream(inputStream)
        val read = bis.read(sample)
        if (read <= 0) return false

        var start = 0
        if (read >= 3 &&
            sample[0] == 0xEF.toByte() &&
            sample[1] == 0xBB.toByte() &&
            sample[2] == 0xBF.toByte()
        ) {
            start = 3
        }

        var suspiciousControlCount = 0
        val checked = read - start
        if (checked <= 0) return false

        for (i in start until read) {
            val b = sample[i].toInt() and 0xFF
            if (b == 0) return true
            val isAllowedControl = b == 0x09 || b == 0x0A || b == 0x0D || b == 0x0C
            if (b < 0x20 && !isAllowedControl) {
                suspiciousControlCount++
            }
        }
        return suspiciousControlCount.toFloat() / checked > 0.15f
    }

    fun guessMimeType(fileName: String): String = guessMimeTypeSafe(fileName)
}
