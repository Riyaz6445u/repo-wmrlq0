package com.example.model

import android.net.Uri

enum class SortField {
    NAME,
    DATE,
    SIZE
}

enum class SortOrder {
    ASCENDING,
    DESCENDING
}

enum class ThemeMode(val value: Int) {
    SYSTEM(0),
    LIGHT(1),
    DARK(2);

    companion object {
        fun fromValue(value: Int): ThemeMode =
            entries.firstOrNull { it.value == value } ?: SYSTEM
    }
}

sealed class BrowserLocation {
    abstract val title: String
    abstract val displayPath: String

    data class LocalDirectory(
        val path: String,
        val rootPath: String,
        val rootTitle: String
    ) : BrowserLocation() {
        override val title: String
            get() = path.substringAfterLast('/').ifEmpty { rootTitle }

        override val displayPath: String
            get() = path
    }

    data class SafDirectory(
        val uriString: String,
        val treeUriString: String,
        val folderName: String,
        val pathSegments: List<String>
    ) : BrowserLocation() {
        override val title: String
            get() = folderName

        override val displayPath: String
            get() = pathSegments.joinToString("/")
    }
}

data class StorageStats(
    val usedBytes: Long = 0L,
    val totalBytes: Long = 0L
)

data class SavedFileRef(
    val id: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedMillis: Long,
    val localPath: String? = null,
    val contentUriString: String? = null,
    val openedAtMillis: Long = System.currentTimeMillis()
) {
    fun toFileEntry(): FileEntry {
        val ext = if (isDirectory) "" else name.substringAfterLast('.', "").lowercase()
        return FileEntry(
            id = id,
            name = name,
            isDirectory = isDirectory,
            sizeBytes = sizeBytes,
            lastModifiedMillis = lastModifiedMillis,
            mimeType = null,
            extension = ext,
            isWritable = true,
            localPath = localPath,
            contentUri = contentUriString?.let { Uri.parse(it) }
        )
    }
}

data class FileEntry(
    val id: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedMillis: Long,
    val mimeType: String?,
    val extension: String,
    val isWritable: Boolean,
    val localPath: String? = null,
    val contentUri: Uri? = null,
    val parentTreeUri: Uri? = null
)

data class FileProperties(
    val name: String,
    val fileType: String,
    val sizeBytes: Long,
    val folderItemCount: Int = 0,
    val createdMillis: Long = 0L,
    val modifiedMillis: Long = 0L,
    val location: String,
    val mimeType: String,
    val isDirectory: Boolean,
    val isWritable: Boolean
)

enum class EditorLanguage(val displayName: String) {
    PLAIN_TEXT("Plain Text"),
    JSON("JSON"),
    XML("XML"),
    HTML("HTML"),
    CSS("CSS"),
    JAVASCRIPT("JavaScript"),
    PYTHON("Python"),
    KOTLIN("Kotlin"),
    JAVA("Java"),
    MARKDOWN("Markdown"),
    SHELL("Shell"),
    SQL("SQL"),
    YAML("YAML");

    companion object {
        fun fromFileName(name: String): EditorLanguage {
            val ext = name.substringAfterLast('.', "").lowercase()
            return when (ext) {
                "json", "json5", "geojson" -> JSON
                "xml", "xsd", "xsl", "svg", "plist", "manifest" -> XML
                "html", "htm", "xhtml" -> HTML
                "css", "scss", "less" -> CSS
                "js", "mjs", "cjs", "ts", "jsx", "tsx" -> JAVASCRIPT
                "py", "pyw", "pyi" -> PYTHON
                "kt", "kts" -> KOTLIN
                "java" -> JAVA
                "md", "markdown" -> MARKDOWN
                "sh", "bash", "zsh", "fish" -> SHELL
                "sql" -> SQL
                "yml", "yaml" -> YAML
                else -> PLAIN_TEXT
            }
        }
    }
}

enum class LineEnding(val sequence: String, val label: String) {
    LF("\n", "LF (Unix)"),
    CRLF("\r\n", "CRLF (Windows)")
}

data class EditorDocument(
    val displayName: String,
    val locationLabel: String,
    val localPath: String? = null,
    val contentUri: Uri? = null,
    val encoding: String = "UTF-8",
    val hasUtf8Bom: Boolean = false,
    val lineEnding: LineEnding = LineEnding.LF,
    val language: EditorLanguage = EditorLanguage.PLAIN_TEXT,
    val sizeBytes: Long = 0L,
    val lastModifiedMillis: Long = 0L,
    val mimeType: String = "text/plain",
    val isWritable: Boolean = true,
    val isReadOnly: Boolean = false,
    val isLargeFile: Boolean = false,
    val isBinary: Boolean = false,
    val lineCount: Int = 1,
    val charCount: Int = 0,
    val isDirty: Boolean = false,
    val isNewUntitled: Boolean = false
)

data class EditorSettings(
    val fontSizeSp: Float = 14f,
    val wordWrap: Boolean = false,
    val autoIndent: Boolean = true,
    val showLineNumbers: Boolean = true,
    val autoSave: Boolean = false,
    val backupBeforeSave: Boolean = false,
    val showHiddenFiles: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.SYSTEM
)
