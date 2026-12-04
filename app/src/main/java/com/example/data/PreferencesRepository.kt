package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.EditorSettings
import com.example.model.FileEntry
import com.example.model.SavedFileRef
import com.example.model.SortField
import com.example.model.SortOrder
import com.example.model.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "textpad_prefs")

class PreferencesRepository(private val context: Context) {

    private object Keys {
        val FONT_SIZE = floatPreferencesKey("editor_font_size")
        val WORD_WRAP = booleanPreferencesKey("editor_word_wrap")
        val AUTO_INDENT = booleanPreferencesKey("editor_auto_indent")
        val SHOW_LINE_NUMBERS = booleanPreferencesKey("editor_line_numbers")
        val AUTO_SAVE = booleanPreferencesKey("editor_auto_save")
        val BACKUP_BEFORE_SAVE = booleanPreferencesKey("editor_backup_before_save")
        val SHOW_HIDDEN_FILES = booleanPreferencesKey("browser_show_hidden_files")
        val THEME_MODE = intPreferencesKey("app_theme_mode")
        val SORT_FIELD = stringPreferencesKey("browser_sort_field")
        val SORT_ORDER = stringPreferencesKey("browser_sort_order")
        val SAF_TREE_URIS = stringSetPreferencesKey("saf_tree_uris")
        val RECENT_FILES_JSON = stringPreferencesKey("recent_files_json")
        val FAVORITES_JSON = stringPreferencesKey("favorites_json")
        val FIRST_PERMISSION_PROMPTED = booleanPreferencesKey("first_permission_prompted")
    }

    val editorSettings: Flow<EditorSettings> = context.dataStore.data.map { prefs ->
        EditorSettings(
            fontSizeSp = prefs[Keys.FONT_SIZE] ?: 14f,
            wordWrap = prefs[Keys.WORD_WRAP] ?: false,
            autoIndent = prefs[Keys.AUTO_INDENT] ?: true,
            showLineNumbers = prefs[Keys.SHOW_LINE_NUMBERS] ?: true,
            autoSave = prefs[Keys.AUTO_SAVE] ?: false,
            backupBeforeSave = prefs[Keys.BACKUP_BEFORE_SAVE] ?: false,
            showHiddenFiles = prefs[Keys.SHOW_HIDDEN_FILES] ?: false,
            themeMode = ThemeMode.fromValue(prefs[Keys.THEME_MODE] ?: ThemeMode.SYSTEM.value)
        )
    }

    val sortPreferences: Flow<Pair<SortField, SortOrder>> = context.dataStore.data.map { prefs ->
        val field = runCatching {
            SortField.valueOf(prefs[Keys.SORT_FIELD] ?: SortField.NAME.name)
        }.getOrDefault(SortField.NAME)
        val order = runCatching {
            SortOrder.valueOf(prefs[Keys.SORT_ORDER] ?: SortOrder.ASCENDING.name)
        }.getOrDefault(SortOrder.ASCENDING)
        field to order
    }

    val recentFiles: Flow<List<SavedFileRef>> = context.dataStore.data.map { prefs ->
        decodeFileRefs(prefs[Keys.RECENT_FILES_JSON])
    }

    val favoriteFiles: Flow<List<SavedFileRef>> = context.dataStore.data.map { prefs ->
        decodeFileRefs(prefs[Keys.FAVORITES_JSON])
    }

    val mountedSafTrees: Flow<Set<String>> = context.dataStore.data.map { prefs ->
        prefs[Keys.SAF_TREE_URIS] ?: emptySet()
    }

    suspend fun getThemeModeSync(): ThemeMode {
        val value = context.dataStore.data.first()[Keys.THEME_MODE] ?: ThemeMode.SYSTEM.value
        return ThemeMode.fromValue(value)
    }

    suspend fun wasFirstPermissionPrompted(): Boolean {
        return context.dataStore.data.first()[Keys.FIRST_PERMISSION_PROMPTED] ?: false
    }

    suspend fun markFirstPermissionPrompted() {
        context.dataStore.edit { it[Keys.FIRST_PERMISSION_PROMPTED] = true }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.dataStore.edit { it[Keys.THEME_MODE] = mode.value }
    }

    suspend fun setFontSize(sizeSp: Float) {
        context.dataStore.edit { it[Keys.FONT_SIZE] = sizeSp.coerceIn(8f, 32f) }
    }

    suspend fun setWordWrap(enabled: Boolean) {
        context.dataStore.edit { it[Keys.WORD_WRAP] = enabled }
    }

    suspend fun setAutoIndent(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_INDENT] = enabled }
    }

    suspend fun setShowLineNumbers(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SHOW_LINE_NUMBERS] = enabled }
    }

    suspend fun setAutoSave(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_SAVE] = enabled }
    }

    suspend fun setBackupBeforeSave(enabled: Boolean) {
        context.dataStore.edit { it[Keys.BACKUP_BEFORE_SAVE] = enabled }
    }

    suspend fun setShowHiddenFiles(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SHOW_HIDDEN_FILES] = enabled }
    }

    suspend fun setSortPreferences(field: SortField, order: SortOrder) {
        context.dataStore.edit {
            it[Keys.SORT_FIELD] = field.name
            it[Keys.SORT_ORDER] = order.name
        }
    }

    suspend fun addRecentFile(ref: SavedFileRef) {
        context.dataStore.edit { prefs ->
            val current = decodeFileRefs(prefs[Keys.RECENT_FILES_JSON]).toMutableList()
            current.removeAll { it.id == ref.id }
            current.add(0, ref.copy(openedAtMillis = System.currentTimeMillis()))
            val trimmed = current.take(30)
            prefs[Keys.RECENT_FILES_JSON] = encodeFileRefs(trimmed)
        }
    }

    suspend fun clearRecentFiles() {
        context.dataStore.edit { prefs ->
            prefs[Keys.RECENT_FILES_JSON] = "[]"
        }
    }

    suspend fun toggleFavorite(entry: FileEntry): Boolean {
        var added = false
        context.dataStore.edit { prefs ->
            val current = decodeFileRefs(prefs[Keys.FAVORITES_JSON]).toMutableList()
            val existingIdx = current.indexOfFirst { it.id == entry.id }
            if (existingIdx >= 0) {
                current.removeAt(existingIdx)
                added = false
            } else {
                current.add(
                    0,
                    SavedFileRef(
                        id = entry.id,
                        name = entry.name,
                        isDirectory = entry.isDirectory,
                        sizeBytes = entry.sizeBytes,
                        lastModifiedMillis = entry.lastModifiedMillis,
                        localPath = entry.localPath,
                        contentUriString = entry.contentUri?.toString()
                    )
                )
                added = true
            }
            prefs[Keys.FAVORITES_JSON] = encodeFileRefs(current)
        }
        return added
    }

    suspend fun removeFavorite(id: String) {
        context.dataStore.edit { prefs ->
            val current = decodeFileRefs(prefs[Keys.FAVORITES_JSON]).toMutableList()
            current.removeAll { it.id == id }
            prefs[Keys.FAVORITES_JSON] = encodeFileRefs(current)
        }
    }

    private fun encodeFileRefs(items: List<SavedFileRef>): String {
        val arr = JSONArray()
        for (item in items) {
            val obj = JSONObject()
            obj.put("id", item.id)
            obj.put("name", item.name)
            obj.put("isDir", item.isDirectory)
            obj.put("size", item.sizeBytes)
            obj.put("mod", item.lastModifiedMillis)
            if (item.localPath != null) obj.put("path", item.localPath)
            if (item.contentUriString != null) obj.put("uri", item.contentUriString)
            obj.put("opened", item.openedAtMillis)
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun decodeFileRefs(json: String?): List<SavedFileRef> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            val result = ArrayList<SavedFileRef>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                result.add(
                    SavedFileRef(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        isDirectory = obj.optBoolean("isDir", false),
                        sizeBytes = obj.optLong("size", 0L),
                        lastModifiedMillis = obj.optLong("mod", 0L),
                        localPath = obj.optString("path").takeIf { it.isNotEmpty() },
                        contentUriString = obj.optString("uri").takeIf { it.isNotEmpty() },
                        openedAtMillis = obj.optLong("opened", 0L)
                    )
                )
            }
            result
        }.getOrDefault(emptyList())
    }
}
