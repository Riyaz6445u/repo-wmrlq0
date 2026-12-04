package com.example

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.databinding.ActivityBrowserBinding
import com.example.databinding.DialogTextInputBinding
import com.example.model.FileEntry
import com.example.model.SortField
import com.example.model.SortOrder
import com.example.model.ThemeMode
import com.example.ui.browser.BrowserEvent
import com.example.ui.browser.BrowserSheetsController
import com.example.ui.browser.BrowserTab
import com.example.ui.browser.BrowserUiState
import com.example.ui.browser.BrowserViewModel
import com.example.ui.browser.FileListAdapter
import com.example.ui.editor.EditorActivity
import com.example.util.FormatUtils
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBrowserBinding
    private val app by lazy { application as TextPadApp }

    private val viewModel: BrowserViewModel by viewModels {
        BrowserViewModel.Factory(app.storageRepository, app.preferencesRepository)
    }

    private lateinit var filesAdapter: FileListAdapter
    private lateinit var recentAdapter: FileListAdapter
    private lateinit var favoritesAdapter: FileListAdapter
    private lateinit var sheetsController: BrowserSheetsController
    private var isUpdatingSettingsUi = false
    private var isUpdatingSearchText = false

    private val openSafFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            startActivity(EditorActivity.createIntent(this, contentUri = uri))
        }
    }

    private val requestLegacyStorageLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.onPermissionStatusChanged()
    }

    private val requestManageAllFilesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.onPermissionStatusChanged()
    }

    private val requestUnknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        sheetsController.onActivityResumed()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)

        sheetsController = BrowserSheetsController(
            activity = this,
            viewModel = viewModel,
            onShowMessage = { msg -> showMessage(msg) },
            onRenameRequest = { entry -> showRenameDialog(entry) },
            onDeleteRequest = { entries -> showDeleteConfirmDialog(entries) },
            unknownSourcesLauncher = requestUnknownSourcesLauncher
        )

        applyEdgeToEdgeInsets()
        setupHeaderAndSearch()
        setupSummaryCards()
        setupLists()
        setupSettingsPage()
        setupBottomNavigationAndFab()
        setupBackNavigation()
        observeState()
    }

    override fun onResume() {
        super.onResume()
        viewModel.onPermissionStatusChanged()
        sheetsController.onActivityResumed()
    }

    private var systemBarBottomInset = 0
    private var systemBarRightInset = 0

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.browserRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            systemBarBottomInset = bars.bottom
            systemBarRightInset = bars.right
            binding.appBarLayout.updatePadding(
                left = bars.left,
                top = bars.top,
                right = bars.right
            )
            binding.bottomNavigation.updatePadding(
                left = bars.left,
                right = bars.right,
                bottom = bars.bottom
            )
            updateFabPosition()
            insets
        }

        binding.bottomNavContainer.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if ((bottom - top) != (oldBottom - oldTop)) {
                binding.fabCreate.post { updateFabPosition() }
            }
        }
    }

    private fun updateFabPosition() {
        val density = resources.displayMetrics.density
        val baseMarginPx = (16f * density).toInt()
        val fallbackBottomNavHeight = (81f * density).toInt() + systemBarBottomInset
        val navHeight = binding.bottomNavContainer.height.takeIf { it > 0 } ?: fallbackBottomNavHeight
        val desiredBottomMargin = maxOf(navHeight, fallbackBottomNavHeight) + baseMarginPx
        val desiredEndMargin = baseMarginPx + systemBarRightInset

        val lp = binding.fabCreate.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        if (lp.bottomMargin != desiredBottomMargin || lp.marginEnd != desiredEndMargin) {
            lp.bottomMargin = desiredBottomMargin
            lp.marginEnd = desiredEndMargin
            binding.fabCreate.layoutParams = lp
        }
    }

    private fun setupHeaderAndSearch() {
        binding.btnHeaderSearch.setOnClickListener { toggleSearchBar() }
        binding.btnHeaderMore.setOnClickListener { anchor -> showHeaderMenu(anchor) }

        binding.btnClearSearch.setOnClickListener {
            closeSearchBar()
        }

        binding.editSearchFiles.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (isUpdatingSearchText) return
                viewModel.setSearchQuery(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.btnHomeRoot.setOnClickListener { viewModel.navigateToInternalRoot() }
        binding.btnUpFolder.setOnClickListener { viewModel.navigateUp() }
        binding.btnGrantStoragePermission.setOnClickListener { requestInternalStoragePermission() }
        binding.btnClearRecent.setOnClickListener { viewModel.clearRecentFiles() }
        binding.btnPasteHere.setOnClickListener { viewModel.pastePendingOperation() }
        binding.btnCancelClipboard.setOnClickListener { viewModel.cancelPendingOperation() }

        binding.btnMultiClose.setOnClickListener { viewModel.exitSelectionMode() }
        binding.btnMultiSelectAll.setOnClickListener { viewModel.selectAllOrClear() }
        binding.btnMultiCopy.setOnClickListener {
            viewModel.startCopy(viewModel.getSelectedEntries())
        }
        binding.btnMultiMove.setOnClickListener {
            viewModel.startMove(viewModel.getSelectedEntries())
        }
        binding.btnMultiZip.setOnClickListener {
            sheetsController.showCompressZipDialog(viewModel.getSelectedEntries())
        }
        binding.btnMultiShare.setOnClickListener {
            sheetsController.shareEntries(viewModel.getSelectedEntries())
        }
        binding.btnMultiDelete.setOnClickListener {
            val selected = viewModel.getSelectedEntries()
            if (selected.isNotEmpty()) {
                showDeleteConfirmDialog(selected)
            }
        }
    }

    private fun setupSummaryCards() {
        binding.cardInternalStorage.setOnClickListener {
            viewModel.navigateToInternalRoot()
        }
        binding.cardRecentFiles.setOnClickListener {
            binding.bottomNavigation.selectedItemId = R.id.tab_recent
        }
        binding.cardFavorites.setOnClickListener {
            binding.bottomNavigation.selectedItemId = R.id.tab_favorites
        }
    }

    private fun setupLists() {
        filesAdapter = FileListAdapter(
            onEntryClick = { entry -> viewModel.openEntry(entry) },
            onEntryMoreClick = { entry, _ -> sheetsController.showFileActionsSheet(entry) },
            onToggleSelect = { entry -> viewModel.toggleSelection(entry) }
        )
        recentAdapter = FileListAdapter(
            onEntryClick = { entry -> viewModel.openEntry(entry) },
            onEntryMoreClick = { entry, _ -> sheetsController.showFileActionsSheet(entry) }
        )
        favoritesAdapter = FileListAdapter(
            onEntryClick = { entry -> viewModel.openEntry(entry) },
            onEntryMoreClick = { entry, _ -> sheetsController.showFileActionsSheet(entry) }
        )

        configureRecycler(binding.recyclerFiles, filesAdapter)
        configureRecycler(binding.recyclerRecent, recentAdapter)
        configureRecycler(binding.recyclerFavorites, favoritesAdapter)

        binding.scrollbarFiles.attachToRecyclerView(binding.recyclerFiles)
        binding.scrollbarRecent.attachToRecyclerView(binding.recyclerRecent)
        binding.scrollbarFavorites.attachToRecyclerView(binding.recyclerFavorites)
    }

    private fun configureRecycler(
        recycler: androidx.recyclerview.widget.RecyclerView,
        adapter: FileListAdapter
    ) {
        val lm = LinearLayoutManager(this)
        recycler.layoutManager = lm
        recycler.adapter = adapter
        recycler.itemAnimator = null
        recycler.addItemDecoration(DividerItemDecoration(this, lm.orientation))
    }

    private fun setupSettingsPage() {
        binding.btnThemeLight.setOnClickListener {
            viewModel.setThemeMode(ThemeMode.LIGHT)
            TextPadApp.applyThemeMode(ThemeMode.LIGHT)
        }
        binding.btnThemeDark.setOnClickListener {
            viewModel.setThemeMode(ThemeMode.DARK)
            TextPadApp.applyThemeMode(ThemeMode.DARK)
        }
        binding.btnThemeAuto.setOnClickListener {
            viewModel.setThemeMode(ThemeMode.SYSTEM)
            TextPadApp.applyThemeMode(ThemeMode.SYSTEM)
        }

        binding.sliderSettingsFontSize.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                binding.textSettingsFontSize.text = "${value.toInt()}sp"
                viewModel.setFontSizeSp(value)
            }
        }
        binding.btnFontMinus.setOnClickListener {
            val next = (viewModel.uiState.value.settings.fontSizeSp - 1f).coerceAtLeast(8f)
            viewModel.setFontSizeSp(next)
        }
        binding.btnFontPlus.setOnClickListener {
            val next = (viewModel.uiState.value.settings.fontSizeSp + 1f).coerceAtMost(32f)
            viewModel.setFontSizeSp(next)
        }

        binding.switchLineNumbers.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSettingsUi) viewModel.setShowLineNumbers(checked)
        }
        binding.switchWordWrap.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSettingsUi) viewModel.setWordWrap(checked)
        }
        binding.switchAutoIndent.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSettingsUi) viewModel.setAutoIndent(checked)
        }
        binding.switchAutoSave.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSettingsUi) viewModel.setAutoSave(checked)
        }
        binding.switchBackupSave.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSettingsUi) viewModel.setBackupBeforeSave(checked)
        }
        binding.switchHiddenFiles.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSettingsUi) viewModel.setShowHiddenFiles(checked)
        }
    }

    private fun setupBottomNavigationAndFab() {
        binding.bottomNavigation.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.tab_files -> {
                    viewModel.setActiveTab(BrowserTab.FILES)
                    true
                }

                R.id.tab_recent -> {
                    viewModel.setActiveTab(BrowserTab.RECENT)
                    true
                }

                R.id.tab_favorites -> {
                    viewModel.setActiveTab(BrowserTab.FAVORITES)
                    true
                }

                R.id.tab_settings -> {
                    viewModel.setActiveTab(BrowserTab.SETTINGS)
                    true
                }

                else -> false
            }
        }

        binding.fabCreate.setOnClickListener {
            showCreateActionsSheet()
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (viewModel.uiState.value.isSelectionMode) {
                    viewModel.exitSelectionMode()
                    return
                }
                if (binding.searchBarContainer.visibility == View.VISIBLE) {
                    closeSearchBar()
                    return
                }
                if (viewModel.uiState.value.activeTab != BrowserTab.FILES) {
                    binding.bottomNavigation.selectedItemId = R.id.tab_files
                    return
                }
                if (!viewModel.navigateUp()) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { renderState(it) }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is BrowserEvent.OpenEditor -> {
                                startActivity(
                                    EditorActivity.createIntent(
                                        context = this@MainActivity,
                                        localPath = event.entry.localPath,
                                        contentUri = event.entry.contentUri
                                    )
                                )
                            }

                            is BrowserEvent.OpenExternalApp -> {
                                sheetsController.openExternalWithDefaultFlow(event.entry)
                            }

                            is BrowserEvent.OpenApkInstaller -> {
                                sheetsController.showApkInstallerSheet(event.entry, event.isBundle)
                            }

                            is BrowserEvent.OpenArchiveManager -> {
                                sheetsController.showArchiveManagerSheet(event.entry)
                            }

                            is BrowserEvent.ShowMessage -> showMessage(event.message)

                            is BrowserEvent.RequestFirstTimePermission -> {
                                showFirstTimeStoragePermissionDialog()
                            }

                            is BrowserEvent.ClearSearchUi -> {
                                closeSearchBar(clearViewModel = false)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun renderState(state: BrowserUiState) {
        // Tab pages
        if (state.activeTab == BrowserTab.FILES &&
            binding.bottomNavigation.selectedItemId != R.id.tab_files
        ) {
            binding.bottomNavigation.selectedItemId = R.id.tab_files
        }
        binding.pageFiles.visibility = if (state.activeTab == BrowserTab.FILES) View.VISIBLE else View.GONE
        binding.pageRecent.visibility = if (state.activeTab == BrowserTab.RECENT) View.VISIBLE else View.GONE
        binding.pageFavorites.visibility = if (state.activeTab == BrowserTab.FAVORITES) View.VISIBLE else View.GONE
        binding.pageSettings.visibility = if (state.activeTab == BrowserTab.SETTINGS) View.VISIBLE else View.GONE
        binding.fabCreate.visibility =
            if (state.activeTab == BrowserTab.FILES && !state.isSelectionMode) View.VISIBLE else View.GONE
        binding.btnHeaderSearch.visibility = if (state.activeTab == BrowserTab.FILES) View.VISIBLE else View.INVISIBLE

        // Path & Up button
        binding.textCurrentPath.text = state.currentLocation?.displayPath ?: "/storage/emulated/0"
        binding.btnUpFolder.isEnabled = state.canNavigateUp
        binding.btnUpFolder.alpha = if (state.canNavigateUp) 1f else 0.35f

        // 3 Summary Cards
        val stats = state.storageStats
        binding.textStorageStats.text = if (stats.totalBytes > 0L) {
            "${FormatUtils.formatFileSize(stats.usedBytes)} / ${FormatUtils.formatFileSize(stats.totalBytes)}"
        } else {
            "—"
        }
        binding.textRecentCount.text = getString(R.string.count_files_format, state.recentFiles.size)
        binding.textFavoritesCount.text = getString(R.string.count_files_format, state.favoriteFiles.size)

        // Multi-Select bar
        binding.multiSelectBar.visibility =
            if (state.isSelectionMode && state.hasStoragePermission) View.VISIBLE else View.GONE
        if (state.isSelectionMode) {
            binding.textMultiCount.text = getString(R.string.selected_count_format, state.selectedIds.size)
        }

        // Copy / Move clipboard bar
        val pending = state.pendingOperation
        binding.clipboardActionBar.visibility =
            if (pending != null && !state.isSelectionMode && state.hasStoragePermission) View.VISIBLE else View.GONE
        if (pending != null) {
            binding.imageClipboardMode.setImageResource(
                if (pending.isMove) R.drawable.ic_swap_horiz else R.drawable.ic_content_copy
            )
            val label = if (pending.entries.size == 1) {
                pending.entries.first().name
            } else {
                "${pending.entries.size} items"
            }
            binding.textClipboardTitle.text = getString(
                if (pending.isMove) R.string.clipboard_move_label else R.string.clipboard_copy_label,
                label
            )
        }

        // Internal Storage permission gate
        val hasPerm = state.hasStoragePermission
        binding.cardStoragePermission.visibility = if (!hasPerm) View.VISIBLE else View.GONE
        binding.recyclerFiles.visibility = if (hasPerm) View.VISIBLE else View.GONE
        binding.scrollbarFiles.visibility = if (hasPerm) View.VISIBLE else View.GONE

        binding.progressBrowser.visibility = if (hasPerm && state.isLoading) View.VISIBLE else View.GONE
        filesAdapter.setSearchBasePath(
            if (state.searchQuery.isNotBlank()) state.currentLocation?.displayPath else null
        )
        filesAdapter.updateSelectionState(state.isSelectionMode, state.selectedIds)
        filesAdapter.submitList(state.entries) {
            binding.scrollbarFiles.notifyContentChanged()
        }

        val isFilesEmpty = hasPerm && !state.isLoading && state.entries.isEmpty()
        binding.emptyStateContainer.visibility = if (isFilesEmpty) View.VISIBLE else View.GONE
        if (isFilesEmpty) {
            val isSearching = state.searchQuery.isNotBlank()
            binding.textEmptyTitle.text = getString(
                if (isSearching) R.string.empty_search_title else R.string.empty_folder_title
            )
            binding.textEmptySubtitle.text = getString(
                if (isSearching) R.string.empty_search_subtitle else R.string.empty_folder_subtitle
            )
        }

        // Recent & Favorites lists
        val recentEntries = state.recentFiles.map { it.toFileEntry() }
        recentAdapter.submitList(recentEntries) {
            binding.scrollbarRecent.notifyContentChanged()
        }
        binding.emptyRecentContainer.visibility = if (recentEntries.isEmpty()) View.VISIBLE else View.GONE

        val favoriteEntries = state.favoriteFiles.map { it.toFileEntry() }
        favoritesAdapter.submitList(favoriteEntries) {
            binding.scrollbarFavorites.notifyContentChanged()
        }
        binding.emptyFavoritesContainer.visibility = if (favoriteEntries.isEmpty()) View.VISIBLE else View.GONE

        // Settings state sync
        isUpdatingSettingsUi = true
        val s = state.settings
        binding.textSettingsFontSize.text = "${s.fontSizeSp.toInt()}sp"
        binding.sliderSettingsFontSize.value = kotlin.math.round(s.fontSizeSp).coerceIn(8f, 32f)
        binding.switchLineNumbers.isChecked = s.showLineNumbers
        binding.switchWordWrap.isChecked = s.wordWrap
        binding.switchAutoIndent.isChecked = s.autoIndent
        binding.switchAutoSave.isChecked = s.autoSave
        binding.switchBackupSave.isChecked = s.backupBeforeSave
        binding.switchHiddenFiles.isChecked = s.showHiddenFiles
        updateThemeChipHighlight(s.themeMode)
        isUpdatingSettingsUi = false
    }

    private fun updateThemeChipHighlight(mode: ThemeMode) {
        val activeStroke = 4
        val inactiveStroke = 1
        binding.btnThemeLight.strokeWidth = if (mode == ThemeMode.LIGHT) activeStroke else inactiveStroke
        binding.btnThemeDark.strokeWidth = if (mode == ThemeMode.DARK) activeStroke else inactiveStroke
        binding.btnThemeAuto.strokeWidth = if (mode == ThemeMode.SYSTEM) activeStroke else inactiveStroke
    }

    private fun showFirstTimeStoragePermissionDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.permission_title)
            .setMessage(R.string.permission_subtitle)
            .setCancelable(false)
            .setPositiveButton(R.string.permission_button) { _, _ ->
                requestInternalStoragePermission()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun requestInternalStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")
            )
            runCatching {
                requestManageAllFilesLauncher.launch(intent)
            }.onFailure {
                requestManageAllFilesLauncher.launch(
                    Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                )
            }
        } else {
            requestLegacyStorageLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            )
        }
    }

    private fun showHeaderMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.menu_browser, popup.menu)
        popup.menu.findItem(R.id.menu_search)?.isVisible = false
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_sort -> {
                    showSortDialog()
                    true
                }

                R.id.menu_open_file -> {
                    openSafFileLauncher.launch(arrayOf("*/*"))
                    true
                }

                R.id.menu_theme -> {
                    showThemeDialog()
                    true
                }

                else -> false
            }
        }
        popup.show()
    }

    private fun showCreateActionsSheet() {
        val options = arrayOf(
            getString(R.string.action_new_file),
            getString(R.string.action_new_folder),
            getString(R.string.action_open_file_saf)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.app_name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showNewFileDialog()
                    1 -> showNewFolderDialog()
                    2 -> openSafFileLauncher.launch(arrayOf("*/*"))
                }
            }
            .show()
    }

    private fun toggleSearchBar() {
        val show = binding.searchBarContainer.visibility != View.VISIBLE
        if (show) {
            if (!viewModel.uiState.value.hasStoragePermission) {
                showMessage(getString(R.string.permission_title))
            }
            binding.searchBarContainer.visibility = View.VISIBLE
            binding.editSearchFiles.requestFocus()
            binding.editSearchFiles.post {
                val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                    as? android.view.inputmethod.InputMethodManager
                imm?.showSoftInput(
                    binding.editSearchFiles,
                    android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT
                )
            }
        } else {
            closeSearchBar()
        }
    }

    private fun closeSearchBar(clearViewModel: Boolean = true) {
        isUpdatingSearchText = true
        binding.editSearchFiles.setText("")
        isUpdatingSearchText = false
        binding.editSearchFiles.clearFocus()
        val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
            as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(binding.editSearchFiles.windowToken, 0)
        binding.searchBarContainer.visibility = View.GONE
        if (clearViewModel) {
            viewModel.setSearchQuery("")
        }
    }

    private fun showNewFileDialog() {
        val dialogBinding = DialogTextInputBinding.inflate(LayoutInflater.from(this))
        dialogBinding.textInputLayout.hint = getString(R.string.dialog_new_file_hint)
        dialogBinding.editDialogInput.setText("untitled.txt")
        dialogBinding.editDialogInput.selectAll()

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_new_file_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.btn_create) { _, _ ->
                val name = dialogBinding.editDialogInput.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    showMessage(getString(R.string.msg_invalid_name))
                } else {
                    viewModel.createNewTextFile(name)
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showNewFolderDialog() {
        val dialogBinding = DialogTextInputBinding.inflate(LayoutInflater.from(this))
        dialogBinding.textInputLayout.hint = getString(R.string.dialog_new_folder_hint)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_new_folder_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.btn_create) { _, _ ->
                val name = dialogBinding.editDialogInput.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    showMessage(getString(R.string.msg_invalid_name))
                } else {
                    viewModel.createNewFolder(name)
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showRenameDialog(entry: FileEntry) {
        val dialogBinding = DialogTextInputBinding.inflate(LayoutInflater.from(this))
        dialogBinding.textInputLayout.hint = getString(R.string.dialog_rename_hint)
        dialogBinding.editDialogInput.setText(entry.name)
        dialogBinding.editDialogInput.selectAll()

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_rename_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.btn_rename) { _, _ ->
                val name = dialogBinding.editDialogInput.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    showMessage(getString(R.string.msg_invalid_name))
                } else {
                    viewModel.renameEntry(entry, name)
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showDeleteConfirmDialog(entries: List<FileEntry>) {
        if (entries.isEmpty()) return
        val message = if (entries.size == 1) {
            val single = entries.first()
            val msgRes = if (single.isDirectory) {
                R.string.dialog_delete_folder_message
            } else {
                R.string.dialog_delete_message
            }
            getString(msgRes, single.name)
        } else {
            "Permanently delete ${entries.size} selected items?"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_delete_title)
            .setMessage(message)
            .setPositiveButton(R.string.btn_delete) { _, _ ->
                viewModel.deleteEntries(entries)
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showSortDialog() {
        val state = viewModel.uiState.value
        val options = arrayOf(
            getString(R.string.sort_name_asc),
            getString(R.string.sort_name_desc),
            getString(R.string.sort_date_desc),
            getString(R.string.sort_date_asc),
            getString(R.string.sort_size_desc),
            getString(R.string.sort_size_asc)
        )
        val pairs = arrayOf(
            SortField.NAME to SortOrder.ASCENDING,
            SortField.NAME to SortOrder.DESCENDING,
            SortField.DATE to SortOrder.DESCENDING,
            SortField.DATE to SortOrder.ASCENDING,
            SortField.SIZE to SortOrder.DESCENDING,
            SortField.SIZE to SortOrder.ASCENDING
        )
        val checkedIndex = pairs.indexOfFirst {
            it.first == state.sortField && it.second == state.sortOrder
        }.coerceAtLeast(0)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sort_title)
            .setSingleChoiceItems(options, checkedIndex) { dialog, which ->
                val chosen = pairs[which]
                viewModel.setSort(chosen.first, chosen.second)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showThemeDialog() {
        val current = viewModel.uiState.value.settings.themeMode
        val options = arrayOf(
            getString(R.string.theme_system),
            getString(R.string.theme_light),
            getString(R.string.theme_dark)
        )
        val modes = arrayOf(ThemeMode.SYSTEM, ThemeMode.LIGHT, ThemeMode.DARK)
        val checkedIndex = modes.indexOf(current).coerceAtLeast(0)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.theme_title)
            .setSingleChoiceItems(options, checkedIndex) { dialog, which ->
                val selected = modes[which]
                viewModel.setThemeMode(selected)
                TextPadApp.applyThemeMode(selected)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showMessage(msg: String) {
        Snackbar.make(binding.browserRoot, msg, Snackbar.LENGTH_SHORT)
            .setAnchorView(binding.bottomNavigation)
            .show()
    }
}
