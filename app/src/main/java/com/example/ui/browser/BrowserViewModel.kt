package com.example.ui.browser

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.PreferencesRepository
import com.example.data.StorageRepository
import com.example.model.BrowserLocation
import com.example.model.EditorSettings
import com.example.model.FileEntry
import com.example.model.FileProperties
import com.example.model.SavedFileRef
import com.example.model.SortField
import com.example.model.SortOrder
import com.example.model.StorageStats
import com.example.model.ThemeMode
import com.example.util.ExternalAppHelper
import com.example.util.FileCategory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

enum class BrowserTab {
    FILES,
    RECENT,
    FAVORITES,
    SETTINGS
}

data class PendingFileOperation(
    val entries: List<FileEntry>,
    val isMove: Boolean
)

data class BrowserUiState(
    val activeTab: BrowserTab = BrowserTab.FILES,
    val hasStoragePermission: Boolean = false,
    val storageStats: StorageStats = StorageStats(),
    val currentLocation: BrowserLocation? = null,
    val canNavigateUp: Boolean = false,
    val entries: List<FileEntry> = emptyList(),
    val recentFiles: List<SavedFileRef> = emptyList(),
    val favoriteFiles: List<SavedFileRef> = emptyList(),
    val favoriteIds: Set<String> = emptySet(),
    val pendingOperation: PendingFileOperation? = null,
    val isSelectionMode: Boolean = false,
    val selectedIds: Set<String> = emptySet(),
    val searchQuery: String = "",
    val sortField: SortField = SortField.NAME,
    val sortOrder: SortOrder = SortOrder.ASCENDING,
    val settings: EditorSettings = EditorSettings(),
    val isLoading: Boolean = false
)

sealed class BrowserEvent {
    data class OpenEditor(val entry: FileEntry) : BrowserEvent()
    data class OpenExternalApp(val entry: FileEntry) : BrowserEvent()
    data class OpenApkInstaller(val entry: FileEntry, val isBundle: Boolean) : BrowserEvent()
    data class OpenArchiveManager(val entry: FileEntry) : BrowserEvent()
    data class ShowMessage(val message: String) : BrowserEvent()
    data object RequestFirstTimePermission : BrowserEvent()
    data object ClearSearchUi : BrowserEvent()
}

class BrowserViewModel(
    val storageRepository: StorageRepository,
    private val preferencesRepository: PreferencesRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(BrowserUiState())
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<BrowserEvent>()
    val events: SharedFlow<BrowserEvent> = _events.asSharedFlow()

    private var rawEntries: List<FileEntry> = emptyList()
    private var searchResults: List<FileEntry>? = null
    private var searchJob: Job? = null

    init {
        val root = storageRepository.getInternalStorageRoot()
        val permitted = storageRepository.hasInternalStoragePermission()
        _uiState.update {
            it.copy(
                currentLocation = root,
                hasStoragePermission = permitted,
                storageStats = storageRepository.getInternalStorageStats()
            )
        }

        viewModelScope.launch {
            val promptedBefore = preferencesRepository.wasFirstPermissionPrompted()
            if (!permitted && !promptedBefore) {
                preferencesRepository.markFirstPermissionPrompted()
                _events.emit(BrowserEvent.RequestFirstTimePermission)
            } else if (permitted) {
                loadLocation(root)
            }
        }

        viewModelScope.launch {
            combine(
                preferencesRepository.sortPreferences,
                preferencesRepository.editorSettings,
                preferencesRepository.recentFiles,
                preferencesRepository.favoriteFiles
            ) { sortPair, editorSettings, recents, favorites ->
                CombinedPrefs(sortPair.first, sortPair.second, editorSettings, recents, favorites)
            }.collect { prefs ->
                val previousHidden = _uiState.value.settings.showHiddenFiles
                _uiState.update { state ->
                    val baseList = if (state.searchQuery.isNotBlank() && searchResults != null) {
                        searchResults.orEmpty()
                    } else {
                        rawEntries
                    }
                    state.copy(
                        sortField = prefs.sortField,
                        sortOrder = prefs.sortOrder,
                        settings = prefs.settings,
                        recentFiles = prefs.recents,
                        favoriteFiles = prefs.favorites,
                        favoriteIds = prefs.favorites.map { it.id }.toSet(),
                        entries = applyFilterAndSort(
                            baseList,
                            state.searchQuery,
                            prefs.sortField,
                            prefs.sortOrder,
                            prefs.settings.showHiddenFiles
                        )
                    )
                }
                val activeQuery = _uiState.value.searchQuery
                if (activeQuery.isNotBlank() && previousHidden != prefs.settings.showHiddenFiles) {
                    setSearchQuery(activeQuery, forceRefresh = true)
                }
            }
        }
    }

    private data class CombinedPrefs(
        val sortField: SortField,
        val sortOrder: SortOrder,
        val settings: EditorSettings,
        val recents: List<SavedFileRef>,
        val favorites: List<SavedFileRef>
    )

    fun setActiveTab(tab: BrowserTab) {
        _uiState.update {
            if (tab != BrowserTab.FILES && it.isSelectionMode) {
                it.copy(activeTab = tab, isSelectionMode = false, selectedIds = emptySet())
            } else {
                it.copy(activeTab = tab)
            }
        }
    }

    fun onPermissionStatusChanged() {
        val permitted = storageRepository.hasInternalStoragePermission()
        val stats = storageRepository.getInternalStorageStats()
        val current = _uiState.value.currentLocation ?: storageRepository.getInternalStorageRoot()
        _uiState.update {
            it.copy(
                hasStoragePermission = permitted,
                storageStats = stats,
                currentLocation = current
            )
        }
        if (permitted) {
            loadLocation(current)
        }
    }

    fun refreshCurrentDirectory() {
        val current = _uiState.value.currentLocation ?: return
        if (storageRepository.hasInternalStoragePermission()) {
            loadLocation(current)
        }
    }

    fun navigateToInternalRoot() {
        searchJob?.cancel()
        searchResults = null
        val root = storageRepository.getInternalStorageRoot()
        _uiState.update {
            it.copy(
                activeTab = BrowserTab.FILES,
                searchQuery = "",
                isSelectionMode = false,
                selectedIds = emptySet()
            )
        }
        viewModelScope.launch { _events.emit(BrowserEvent.ClearSearchUi) }
        if (storageRepository.hasInternalStoragePermission()) {
            loadLocation(root)
        }
    }

    fun openEntry(entry: FileEntry) {
        if (entry.isDirectory) {
            val current = _uiState.value.currentLocation ?: storageRepository.getInternalStorageRoot()
            if (current is BrowserLocation.LocalDirectory) {
                val path = entry.localPath ?: return
                val hadSearch = _uiState.value.searchQuery.isNotBlank()
                searchJob?.cancel()
                searchResults = null
                _uiState.update {
                    it.copy(
                        activeTab = BrowserTab.FILES,
                        searchQuery = "",
                        isSelectionMode = false,
                        selectedIds = emptySet()
                    )
                }
                if (hadSearch) {
                    viewModelScope.launch { _events.emit(BrowserEvent.ClearSearchUi) }
                }
                loadLocation(current.copy(path = path))
            }
            return
        }

        viewModelScope.launch {
            val category = ExternalAppHelper.getFileCategory(entry)
            when (category) {
                FileCategory.PDF,
                FileCategory.AUDIO,
                FileCategory.IMAGE,
                FileCategory.VIDEO -> {
                    _events.emit(BrowserEvent.OpenExternalApp(entry))
                }

                FileCategory.APK -> {
                    _events.emit(BrowserEvent.OpenApkInstaller(entry, isBundle = false))
                }

                FileCategory.XAPK_BUNDLE -> {
                    _events.emit(BrowserEvent.OpenApkInstaller(entry, isBundle = true))
                }

                FileCategory.ARCHIVE -> {
                    _events.emit(BrowserEvent.OpenArchiveManager(entry))
                }

                FileCategory.OTHER_BINARY -> {
                    _events.emit(BrowserEvent.OpenExternalApp(entry))
                }

                FileCategory.TEXT_OR_CODE,
                FileCategory.FOLDER -> {
                    preferencesRepository.addRecentFile(
                        SavedFileRef(
                            id = entry.id,
                            name = entry.name,
                            isDirectory = false,
                            sizeBytes = entry.sizeBytes,
                            lastModifiedMillis = entry.lastModifiedMillis,
                            localPath = entry.localPath,
                            contentUriString = entry.contentUri?.toString()
                        )
                    )
                    _events.emit(BrowserEvent.OpenEditor(entry))
                }
            }
        }
    }

    fun navigateUp(): Boolean {
        val current = _uiState.value.currentLocation ?: return false
        return when (current) {
            is BrowserLocation.LocalDirectory -> {
                if (current.path == current.rootPath) {
                    false
                } else {
                    val parent = File(current.path).parentFile?.absolutePath ?: return false
                    _uiState.update { it.copy(isSelectionMode = false, selectedIds = emptySet()) }
                    loadLocation(current.copy(path = parent))
                    true
                }
            }

            is BrowserLocation.SafDirectory -> false
        }
    }

    fun setSearchQuery(query: String, forceRefresh: Boolean = false) {
        val prevQuery = _uiState.value.searchQuery
        if (!forceRefresh && query == prevQuery && (query.isBlank() || searchJob?.isActive == true)) {
            return
        }

        searchJob?.cancel()

        if (query.isBlank()) {
            searchResults = null
            _uiState.update { state ->
                state.copy(
                    searchQuery = query,
                    isLoading = false,
                    entries = applyFilterAndSort(
                        rawEntries,
                        "",
                        state.sortField,
                        state.sortOrder,
                        state.settings.showHiddenFiles
                    )
                )
            }
            return
        }

        if (!storageRepository.hasInternalStoragePermission()) {
            searchResults = emptyList()
            _uiState.update { state ->
                state.copy(
                    searchQuery = query,
                    isLoading = false,
                    entries = emptyList()
                )
            }
            return
        }

        // Immediately show shallow matches from the current directory while deep scan runs in background
        val immediateLocal = applyFilterAndSort(
            rawEntries,
            query,
            _uiState.value.sortField,
            _uiState.value.sortOrder,
            _uiState.value.settings.showHiddenFiles
        )
        searchResults = immediateLocal
        _uiState.update { state ->
            state.copy(
                searchQuery = query,
                isLoading = true,
                entries = immediateLocal
            )
        }

        val targetLocation = _uiState.value.currentLocation ?: storageRepository.getInternalStorageRoot()
        val showHidden = _uiState.value.settings.showHiddenFiles

        searchJob = viewModelScope.launch {
            try {
                delay(160L)
                val result = storageRepository.searchDirectoryRecursively(
                    location = targetLocation,
                    query = query,
                    showHiddenFiles = showHidden,
                    onPartialResults = { partial ->
                        searchResults = partial
                        _uiState.update { state ->
                            if (state.searchQuery == query) {
                                state.copy(
                                    entries = applyFilterAndSort(
                                        partial,
                                        query,
                                        state.sortField,
                                        state.sortOrder,
                                        state.settings.showHiddenFiles
                                    )
                                )
                            } else {
                                state
                            }
                        }
                    }
                )
                result.onSuccess { full ->
                    searchResults = full
                    _uiState.update { state ->
                        if (state.searchQuery == query) {
                            state.copy(
                                isLoading = false,
                                entries = applyFilterAndSort(
                                    full,
                                    query,
                                    state.sortField,
                                    state.sortOrder,
                                    state.settings.showHiddenFiles
                                )
                            )
                        } else {
                            state
                        }
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    _uiState.update { it.copy(isLoading = false) }
                    _events.emit(
                        BrowserEvent.ShowMessage(err.message ?: "Search failed")
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _uiState.update { it.copy(isLoading = false) }
                _events.emit(
                    BrowserEvent.ShowMessage(t.message ?: "Search failed")
                )
            }
        }
    }

    fun setSort(field: SortField, order: SortOrder) {
        viewModelScope.launch {
            preferencesRepository.setSortPreferences(field, order)
        }
    }

    fun toggleFavorite(entry: FileEntry) {
        viewModelScope.launch {
            val added = preferencesRepository.toggleFavorite(entry)
            _events.emit(
                BrowserEvent.ShowMessage(
                    if (added) "Added to Favorites" else "Removed from Favorites"
                )
            )
        }
    }

    fun clearRecentFiles() {
        viewModelScope.launch {
            preferencesRepository.clearRecentFiles()
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { preferencesRepository.setThemeMode(mode) }
    }

    fun setFontSizeSp(sizeSp: Float) {
        viewModelScope.launch { preferencesRepository.setFontSize(sizeSp) }
    }

    fun setShowLineNumbers(show: Boolean) {
        viewModelScope.launch { preferencesRepository.setShowLineNumbers(show) }
    }

    fun setWordWrap(wrap: Boolean) {
        viewModelScope.launch { preferencesRepository.setWordWrap(wrap) }
    }

    fun setAutoIndent(autoIndent: Boolean) {
        viewModelScope.launch { preferencesRepository.setAutoIndent(autoIndent) }
    }

    fun setAutoSave(autoSave: Boolean) {
        viewModelScope.launch { preferencesRepository.setAutoSave(autoSave) }
    }

    fun setBackupBeforeSave(backup: Boolean) {
        viewModelScope.launch { preferencesRepository.setBackupBeforeSave(backup) }
    }

    fun setShowHiddenFiles(show: Boolean) {
        viewModelScope.launch { preferencesRepository.setShowHiddenFiles(show) }
    }

    // Multi-Select Actions
    fun enterSelectionMode(initialEntry: FileEntry) {
        _uiState.update {
            it.copy(
                activeTab = BrowserTab.FILES,
                isSelectionMode = true,
                selectedIds = setOf(initialEntry.id)
            )
        }
    }

    fun toggleSelection(entry: FileEntry) {
        _uiState.update { state ->
            val next = state.selectedIds.toMutableSet()
            if (!next.add(entry.id)) {
                next.remove(entry.id)
            }
            if (next.isEmpty()) {
                state.copy(isSelectionMode = false, selectedIds = emptySet())
            } else {
                state.copy(selectedIds = next)
            }
        }
    }

    fun selectAllOrClear() {
        _uiState.update { state ->
            val allIds = state.entries.map { it.id }.toSet()
            if (allIds.isEmpty()) {
                state
            } else if (state.selectedIds.size == allIds.size) {
                state.copy(selectedIds = emptySet(), isSelectionMode = false)
            } else {
                state.copy(selectedIds = allIds, isSelectionMode = true)
            }
        }
    }

    fun exitSelectionMode() {
        _uiState.update { it.copy(isSelectionMode = false, selectedIds = emptySet()) }
    }

    fun getSelectedEntries(): List<FileEntry> {
        val state = _uiState.value
        return state.entries.filter { it.id in state.selectedIds }
    }

    fun createNewTextFile(fileName: String) {
        val location = _uiState.value.currentLocation ?: return
        if (!storageRepository.hasInternalStoragePermission()) {
            viewModelScope.launch {
                _events.emit(BrowserEvent.ShowMessage("Please grant Internal Storage permission first"))
            }
            return
        }
        viewModelScope.launch {
            storageRepository.createTextFile(location, fileName)
                .onSuccess { created ->
                    loadLocation(location)
                    preferencesRepository.addRecentFile(
                        SavedFileRef(
                            id = created.id,
                            name = created.name,
                            isDirectory = false,
                            sizeBytes = created.sizeBytes,
                            lastModifiedMillis = created.lastModifiedMillis,
                            localPath = created.localPath
                        )
                    )
                    _events.emit(BrowserEvent.OpenEditor(created))
                }
                .onFailure { err ->
                    _events.emit(BrowserEvent.ShowMessage(err.message ?: "Failed to create file"))
                }
        }
    }

    fun createNewFolder(folderName: String) {
        val location = _uiState.value.currentLocation ?: return
        if (!storageRepository.hasInternalStoragePermission()) {
            viewModelScope.launch {
                _events.emit(BrowserEvent.ShowMessage("Please grant Internal Storage permission first"))
            }
            return
        }
        viewModelScope.launch {
            storageRepository.createFolder(location, folderName)
                .onSuccess { loadLocation(location) }
                .onFailure { err ->
                    _events.emit(BrowserEvent.ShowMessage(err.message ?: "Failed to create folder"))
                }
        }
    }

    fun renameEntry(entry: FileEntry, newName: String) {
        val location = _uiState.value.currentLocation ?: return
        viewModelScope.launch {
            storageRepository.renameEntry(entry, newName)
                .onSuccess { loadLocation(location) }
                .onFailure { err ->
                    _events.emit(BrowserEvent.ShowMessage(err.message ?: "Rename failed"))
                }
        }
    }

    fun deleteEntries(entries: List<FileEntry>) {
        if (entries.isEmpty()) return
        val location = _uiState.value.currentLocation ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            var successCount = 0
            var lastError: String? = null
            for (entry in entries) {
                storageRepository.deleteEntry(entry)
                    .onSuccess {
                        successCount++
                        preferencesRepository.removeFavorite(entry.id)
                    }
                    .onFailure { err ->
                        lastError = err.message
                    }
            }
            _uiState.update { state ->
                val deletedIds = entries.map { it.id }.toSet()
                val remainingPending = state.pendingOperation?.let { pending ->
                    val filtered = pending.entries.filterNot { it.id in deletedIds }
                    if (filtered.isEmpty()) null else pending.copy(entries = filtered)
                }
                state.copy(
                    isSelectionMode = false,
                    selectedIds = emptySet(),
                    pendingOperation = remainingPending
                )
            }
            loadLocation(location)
            if (lastError != null && successCount == 0) {
                _events.emit(BrowserEvent.ShowMessage(lastError ?: "Delete failed"))
            } else if (successCount > 0) {
                _events.emit(BrowserEvent.ShowMessage("Deleted $successCount item(s)"))
            }
        }
    }

    fun startCopy(entries: List<FileEntry>) {
        if (entries.isEmpty()) return
        _uiState.update {
            it.copy(
                pendingOperation = PendingFileOperation(entries = entries, isMove = false),
                activeTab = BrowserTab.FILES,
                isSelectionMode = false,
                selectedIds = emptySet()
            )
        }
    }

    fun startMove(entries: List<FileEntry>) {
        if (entries.isEmpty()) return
        _uiState.update {
            it.copy(
                pendingOperation = PendingFileOperation(entries = entries, isMove = true),
                activeTab = BrowserTab.FILES,
                isSelectionMode = false,
                selectedIds = emptySet()
            )
        }
    }

    fun cancelPendingOperation() {
        _uiState.update { it.copy(pendingOperation = null) }
    }

    fun pastePendingOperation() {
        val pending = _uiState.value.pendingOperation ?: return
        val destination = _uiState.value.currentLocation ?: return
        if (!storageRepository.hasInternalStoragePermission()) {
            viewModelScope.launch {
                _events.emit(BrowserEvent.ShowMessage("Please grant Internal Storage permission first"))
            }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            var successCount = 0
            var lastError: String? = null
            var lastResultName = ""
            for (entry in pending.entries) {
                storageRepository.copyOrMoveEntry(entry, destination, pending.isMove)
                    .onSuccess { res ->
                        successCount++
                        lastResultName = res.name
                    }
                    .onFailure { err ->
                        lastError = err.message
                    }
            }
            _uiState.update { it.copy(pendingOperation = null) }
            loadLocation(destination)
            val verb = if (pending.isMove) "Moved" else "Copied"
            when {
                successCount == 1 && pending.entries.size == 1 ->
                    _events.emit(BrowserEvent.ShowMessage("$verb \"$lastResultName\""))
                successCount > 0 ->
                    _events.emit(BrowserEvent.ShowMessage("$verb $successCount item(s)"))
                else ->
                    _events.emit(BrowserEvent.ShowMessage(lastError ?: "Paste failed"))
            }
        }
    }

    suspend fun loadDetailedProperties(entry: FileEntry): FileProperties {
        return storageRepository.getDetailedProperties(entry)
    }

    fun emitMessage(message: String) {
        viewModelScope.launch {
            _events.emit(BrowserEvent.ShowMessage(message))
        }
    }

    private fun loadLocation(location: BrowserLocation) {
        val canUp = when (location) {
            is BrowserLocation.LocalDirectory -> location.path != location.rootPath
            is BrowserLocation.SafDirectory -> false
        }
        _uiState.update {
            it.copy(
                currentLocation = location,
                canNavigateUp = canUp,
                isLoading = true
            )
        }
        viewModelScope.launch {
            val result = storageRepository.listDirectory(location)
            result.onSuccess { list ->
                rawEntries = list
                val activeQuery = _uiState.value.searchQuery
                if (activeQuery.isNotBlank()) {
                    _uiState.update { state ->
                        state.copy(
                            isLoading = false,
                            storageStats = storageRepository.getInternalStorageStats()
                        )
                    }
                    setSearchQuery(activeQuery, forceRefresh = true)
                } else {
                    searchResults = null
                    _uiState.update { state ->
                        state.copy(
                            isLoading = false,
                            storageStats = storageRepository.getInternalStorageStats(),
                            entries = applyFilterAndSort(
                                list,
                                "",
                                state.sortField,
                                state.sortOrder,
                                state.settings.showHiddenFiles
                            )
                        )
                    }
                }
            }.onFailure { err ->
                rawEntries = emptyList()
                searchResults = null
                _uiState.update { it.copy(isLoading = false, entries = emptyList()) }
                _events.emit(BrowserEvent.ShowMessage(err.message ?: "Unable to read folder"))
            }
        }
    }

    private fun applyFilterAndSort(
        list: List<FileEntry>,
        query: String,
        field: SortField,
        order: SortOrder,
        showHiddenFiles: Boolean
    ): List<FileEntry> {
        val visibilityFiltered = if (showHiddenFiles) {
            list
        } else {
            list.filterNot { it.name.startsWith(".") }
        }
        val filtered = if (query.isBlank()) {
            visibilityFiltered
        } else {
            visibilityFiltered.filter { storageRepository.matchesSearchQuery(it.name, query) }
        }

        val baseComparator = when (field) {
            SortField.NAME -> compareBy<FileEntry> { it.name.lowercase() }
            SortField.DATE -> compareBy<FileEntry> { it.lastModifiedMillis }.thenBy { it.name.lowercase() }
            SortField.SIZE -> compareBy<FileEntry> { it.sizeBytes }.thenBy { it.name.lowercase() }
        }

        val orderedComparator = if (order == SortOrder.ASCENDING) {
            baseComparator
        } else {
            baseComparator.reversed()
        }

        return filtered.sortedWith(
            compareByDescending<FileEntry> { it.isDirectory }.then(orderedComparator)
        )
    }

    class Factory(
        private val storageRepository: StorageRepository,
        private val preferencesRepository: PreferencesRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return BrowserViewModel(storageRepository, preferencesRepository) as T
        }
    }
}
