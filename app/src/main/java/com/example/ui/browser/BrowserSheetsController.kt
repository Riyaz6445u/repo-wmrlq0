package com.example.ui.browser

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.archive.ArchiveCreateFormat
import com.example.archive.ArchiveIncorrectPasswordException
import com.example.archive.ArchiveManager
import com.example.archive.ArchivePasswordRequiredException
import com.example.archive.ConflictAction
import com.example.archive.ConflictDecision
import com.example.databinding.BottomSheetApkInstallerBinding
import com.example.databinding.BottomSheetFileActionsBinding
import com.example.databinding.BottomSheetFileInfoBinding
import com.example.databinding.BottomSheetOpenWithBinding
import com.example.databinding.DialogArchivePasswordBinding
import com.example.databinding.DialogArchiveProgressBinding
import com.example.databinding.DialogCompressZipBinding
import com.example.databinding.DialogExtractConflictBinding
import com.example.databinding.DialogExtractDestinationBinding
import com.example.databinding.DialogFolderPickerBinding
import com.example.databinding.DialogTextInputBinding
import com.example.databinding.ItemCompatibleAppBinding
import com.example.installer.ApkDetails
import com.example.installer.ApkPackageInspector
import com.example.installer.InstallSessionEvent
import com.example.installer.InstallStatusBus
import com.example.model.BrowserLocation
import com.example.model.FileEntry
import com.example.util.CompatibleApp
import com.example.util.ExternalAppHelper
import com.example.util.ExternalOpenResult
import com.example.util.FileCategory
import com.example.util.FormatUtils
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume

class BrowserSheetsController(
    private val activity: AppCompatActivity,
    private val viewModel: BrowserViewModel,
    private val onShowMessage: (String) -> Unit,
    private val onRenameRequest: (FileEntry) -> Unit,
    private val onDeleteRequest: (List<FileEntry>) -> Unit,
    private val unknownSourcesLauncher: ActivityResultLauncher<Intent>
) {
    private var activeApkSheetRefresh: (() -> Unit)? = null

    fun onActivityResumed() {
        activeApkSheetRefresh?.invoke()
    }

    fun openExternalWithDefaultFlow(entry: FileEntry) {
        when (val result = ExternalAppHelper.openWithDefaultSystemFlow(activity, entry)) {
            is ExternalOpenResult.Launched -> Unit
            is ExternalOpenResult.NoCompatibleApp -> {
                MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.open_with_title)
                    .setMessage(result.message)
                    .setPositiveButton(R.string.btn_ok, null)
                    .setNeutralButton(R.string.open_with_try_any) { _, _ ->
                        val uri = ExternalAppHelper.getShareableUri(activity, entry)
                        if (uri != null) {
                            ExternalAppHelper.openWithSystemChooser(
                                activity,
                                uri,
                                "*/*",
                                activity.getString(R.string.open_with_title)
                            )
                        }
                    }
                    .show()
            }
            is ExternalOpenResult.Error -> onShowMessage(result.message)
        }
    }

    fun shareEntries(entries: List<FileEntry>) {
        when (val res = ExternalAppHelper.shareEntries(activity, entries, activity.getString(R.string.action_share))) {
            is ExternalOpenResult.Launched -> Unit
            is ExternalOpenResult.NoCompatibleApp -> onShowMessage(res.message)
            is ExternalOpenResult.Error -> onShowMessage(res.message)
        }
    }

    fun showFileActionsSheet(entry: FileEntry) {
        val sheet = BottomSheetDialog(activity)
        val b = BottomSheetFileActionsBinding.inflate(LayoutInflater.from(activity))

        b.sheetEntryName.text = entry.name
        val dateStr = FormatUtils.formatDate(entry.lastModifiedMillis)
        b.sheetEntryMeta.text = if (entry.isDirectory) {
            "${activity.getString(R.string.count_items_format, entry.sizeBytes.toInt())}  •  $dateStr"
        } else {
            "${FormatUtils.formatFileSize(entry.sizeBytes)}  •  $dateStr"
        }

        if (entry.isDirectory) {
            b.sheetEntryIcon.setImageResource(R.drawable.ic_folder)
            b.sheetEntryIcon.setColorFilter(ContextCompat.getColor(activity, R.color.badge_folder))
        } else {
            val (iconRes, tintRes) = iconAndColorForCategory(ExternalAppHelper.getFileCategory(entry))
            b.sheetEntryIcon.setImageResource(iconRes)
            b.sheetEntryIcon.setColorFilter(ContextCompat.getColor(activity, tintRes))
        }

        val isFav = entry.id in viewModel.uiState.value.favoriteIds
        b.btnSheetQuickFavorite.setImageResource(
            if (isFav) R.drawable.ic_star else R.drawable.ic_star_outline
        )
        b.iconActionFavorite.setImageResource(
            if (isFav) R.drawable.ic_star else R.drawable.ic_star_outline
        )
        b.textActionFavorite.setText(
            if (isFav) R.string.action_remove_favorite else R.string.action_add_favorite
        )

        b.btnSheetQuickFavorite.setOnClickListener {
            viewModel.toggleFavorite(entry)
            sheet.dismiss()
        }

        val isLocal = entry.localPath != null
        val isArchive = ExternalAppHelper.isArchiveFile(entry)
        val canCopy = !(entry.isDirectory && entry.localPath == null)
        val canMove = entry.localPath != null || (!entry.isDirectory && entry.isWritable)

        b.rowActionOpenWith.visibility = if (!entry.isDirectory) View.VISIBLE else View.GONE
        b.rowActionShare.visibility = if (!entry.isDirectory) View.VISIBLE else View.GONE
        b.rowActionExtractHere.visibility = if (isArchive) View.VISIBLE else View.GONE
        b.rowActionExtractTo.visibility = if (isArchive) View.VISIBLE else View.GONE
        b.rowActionCompressZip.visibility = if (isLocal) View.VISIBLE else View.GONE
        b.rowActionCopy.visibility = if (canCopy) View.VISIBLE else View.GONE
        b.rowActionMove.visibility = if (canMove) View.VISIBLE else View.GONE
        b.rowActionSelectMultiple.visibility =
            if (viewModel.uiState.value.activeTab == BrowserTab.FILES) View.VISIBLE else View.GONE

        b.rowActionOpen.setOnClickListener {
            sheet.dismiss()
            viewModel.openEntry(entry)
        }
        b.rowActionOpenWith.setOnClickListener {
            sheet.dismiss()
            showOpenWithSheet(entry)
        }
        b.rowActionShare.setOnClickListener {
            sheet.dismiss()
            shareEntries(listOf(entry))
        }
        b.rowActionExtractHere.setOnClickListener {
            sheet.dismiss()
            extractHere(entry)
        }
        b.rowActionExtractTo.setOnClickListener {
            sheet.dismiss()
            showExtractDestinationDialog(entry)
        }
        b.rowActionCompressZip.setOnClickListener {
            sheet.dismiss()
            showCompressZipDialog(listOf(entry))
        }
        b.rowActionCopy.setOnClickListener {
            sheet.dismiss()
            viewModel.startCopy(listOf(entry))
        }
        b.rowActionMove.setOnClickListener {
            sheet.dismiss()
            viewModel.startMove(listOf(entry))
        }
        b.rowActionRename.setOnClickListener {
            sheet.dismiss()
            onRenameRequest(entry)
        }
        b.rowActionFavorite.setOnClickListener {
            sheet.dismiss()
            viewModel.toggleFavorite(entry)
        }
        b.rowActionSelectMultiple.setOnClickListener {
            sheet.dismiss()
            viewModel.enterSelectionMode(entry)
        }
        b.rowActionProperties.setOnClickListener {
            sheet.dismiss()
            showFilePropertiesSheet(entry)
        }
        b.rowActionDelete.setOnClickListener {
            sheet.dismiss()
            onDeleteRequest(listOf(entry))
        }

        sheet.setContentView(b.root)
        sheet.show()
    }

    fun showOpenWithSheet(entry: FileEntry) {
        val uri = ExternalAppHelper.getShareableUri(activity, entry)
        if (uri == null) {
            onShowMessage("File cannot be accessed.")
            return
        }
        val mime = ExternalAppHelper.getAccurateMimeType(entry.name, entry.mimeType)
        val includeSelf = ExternalAppHelper.getFileCategory(entry) == FileCategory.TEXT_OR_CODE
        val apps = ExternalAppHelper.queryCompatibleApps(activity, uri, mime, includeSelf = includeSelf)

        val sheet = BottomSheetDialog(activity)
        val b = BottomSheetOpenWithBinding.inflate(LayoutInflater.from(activity))
        b.textOpenWithSubtitle.text = "${entry.name}  •  $mime"

        if (apps.isEmpty()) {
            b.recyclerCompatibleApps.visibility = View.GONE
            b.textNoCompatibleApps.visibility = View.VISIBLE
            b.btnSystemChooser.setText(R.string.open_with_try_any)
        } else {
            b.recyclerCompatibleApps.visibility = View.VISIBLE
            b.textNoCompatibleApps.visibility = View.GONE
            b.recyclerCompatibleApps.layoutManager = LinearLayoutManager(activity)
            b.recyclerCompatibleApps.addItemDecoration(
                DividerItemDecoration(activity, LinearLayoutManager.VERTICAL)
            )
            b.recyclerCompatibleApps.adapter = CompatibleAppsAdapter(apps) { chosenApp ->
                sheet.dismiss()
                if (chosenApp.packageName == activity.packageName) {
                    viewModel.openEntry(entry)
                } else {
                    val res = ExternalAppHelper.openWithSpecificApp(activity, uri, chosenApp)
                    if (res is ExternalOpenResult.Error) onShowMessage(res.message)
                }
            }
        }

        b.btnSystemChooser.setOnClickListener {
            sheet.dismiss()
            val launchMime = if (apps.isEmpty()) "*/*" else mime
            when (val res = ExternalAppHelper.openWithSystemChooser(
                activity,
                uri,
                launchMime,
                activity.getString(R.string.open_with_title)
            )) {
                is ExternalOpenResult.Launched -> Unit
                is ExternalOpenResult.NoCompatibleApp -> onShowMessage(res.message)
                is ExternalOpenResult.Error -> onShowMessage(res.message)
            }
        }

        sheet.setContentView(b.root)
        sheet.show()
    }

    fun showFilePropertiesSheet(entry: FileEntry) {
        val sheet = BottomSheetDialog(activity)
        val b = BottomSheetFileInfoBinding.inflate(LayoutInflater.from(activity))
        b.textFileInfoBody.text = "Loading properties…"
        sheet.setContentView(b.root)
        sheet.show()

        activity.lifecycleScope.launch {
            val props = viewModel.loadDetailedProperties(entry)
            val sizeText = if (props.isDirectory) {
                "${FormatUtils.formatFileSizeDetailed(props.sizeBytes)} (${props.folderItemCount} items)"
            } else {
                FormatUtils.formatFileSizeDetailed(props.sizeBytes)
            }
            val createdText = if (props.createdMillis > 0L) {
                FormatUtils.formatDateWithSeconds(props.createdMillis)
            } else {
                "Not tracked by filesystem"
            }
            val modifiedText = FormatUtils.formatDateWithSeconds(props.modifiedMillis)
            val accessText = activity.getString(
                if (props.isWritable) R.string.access_read_write else R.string.access_read_only
            )

            b.textFileInfoBody.text = buildString {
                appendLine("${activity.getString(R.string.info_name)}: ${props.name}")
                appendLine("${activity.getString(R.string.info_type)}: ${props.fileType}")
                appendLine("${activity.getString(R.string.info_size)}: $sizeText")
                appendLine("${activity.getString(R.string.info_created)}: $createdText")
                appendLine("${activity.getString(R.string.info_modified)}: $modifiedText")
                appendLine("${activity.getString(R.string.info_mime)}: ${props.mimeType}")
                appendLine("${activity.getString(R.string.info_access)}: $accessText")
                append("${activity.getString(R.string.info_location)}:\n${props.location}")
            }
        }
    }

    fun showArchiveManagerSheet(entry: FileEntry) {
        activity.lifecycleScope.launch {
            val fileResult = viewModel.storageRepository.materializeToCacheFile(entry, "arch_")
            fileResult.onFailure {
                onShowMessage(it.message ?: "Unable to read archive")
            }.onSuccess { archiveFile ->
                val summaryResult = ArchiveManager.inspectArchive(archiveFile, entry.name)
                summaryResult.onFailure { err ->
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(R.string.archive_inspect_title)
                        .setMessage(err.message ?: "Unable to open archive.")
                        .setPositiveButton(R.string.action_open_with) { _, _ -> showOpenWithSheet(entry) }
                        .setNegativeButton(R.string.btn_cancel, null)
                        .show()
                }.onSuccess { summary ->
                    val message = buildString {
                        appendLine("${summary.formatLabel}  •  ${FormatUtils.formatFileSize(entry.sizeBytes)}")
                        if (summary.entryCount > 0) {
                            appendLine(
                                activity.getString(
                                    R.string.archive_entries_summary,
                                    summary.entryCount,
                                    FormatUtils.formatFileSize(summary.uncompressedBytes)
                                )
                            )
                        }
                        if (summary.note != null) {
                            appendLine()
                            appendLine(summary.note)
                        }
                        if (summary.sampleEntries.isNotEmpty()) {
                            appendLine()
                            appendLine("Contents:")
                            summary.sampleEntries.forEach { appendLine("• $it") }
                            if (summary.entryCount > summary.sampleEntries.size) {
                                append("… and ${summary.entryCount - summary.sampleEntries.size} more")
                            }
                        }
                    }
                    MaterialAlertDialogBuilder(activity)
                        .setTitle(entry.name)
                        .setMessage(message.trim())
                        .setPositiveButton(R.string.btn_extract) { _, _ ->
                            showExtractDestinationDialog(entry)
                        }
                        .setNegativeButton(R.string.action_open_with) { _, _ ->
                            showOpenWithSheet(entry)
                        }
                        .show()
                }
            }
        }
    }

    fun showCompressZipDialog(entries: List<FileEntry>) {
        if (entries.isEmpty()) return
        val localFiles = entries.mapNotNull { it.localPath?.let(::File) }.filter { it.exists() }
        if (localFiles.isEmpty()) {
            onShowMessage("Only local internal storage files/folders can be compressed.")
            return
        }
        val currentDir = (viewModel.uiState.value.currentLocation as? BrowserLocation.LocalDirectory)?.path
            ?.let(::File)
            ?: localFiles.first().parentFile
            ?: File("/storage/emulated/0")

        val defaultBase = if (localFiles.size == 1) {
            localFiles.first().nameWithoutExtension.ifBlank { localFiles.first().name }
        } else {
            "Archive"
        }

        val dialogBinding = DialogCompressZipBinding.inflate(LayoutInflater.from(activity))
        dialogBinding.editZipName.setText("$defaultBase.zip")
        dialogBinding.editZipName.selectAll()

        fun selectedFormat(): ArchiveCreateFormat {
            return when (dialogBinding.toggleArchiveFormat.checkedButtonId) {
                R.id.btn_format_7z -> ArchiveCreateFormat.SEVEN_Z
                R.id.btn_format_tar -> ArchiveCreateFormat.TAR
                R.id.btn_format_tar_gz -> ArchiveCreateFormat.TAR_GZ
                else -> ArchiveCreateFormat.ZIP
            }
        }

        fun syncPasswordUi(format: ArchiveCreateFormat) {
            val isZip = format == ArchiveCreateFormat.ZIP
            dialogBinding.switchZipPassword.isEnabled = isZip
            dialogBinding.textPasswordFormatNote.visibility = if (isZip) View.GONE else View.VISIBLE
            if (!isZip) {
                dialogBinding.switchZipPassword.isChecked = false
                dialogBinding.layoutZipPasswords.visibility = View.GONE
            } else {
                dialogBinding.layoutZipPasswords.visibility =
                    if (dialogBinding.switchZipPassword.isChecked) View.VISIBLE else View.GONE
            }
        }

        dialogBinding.toggleArchiveFormat.addOnButtonCheckedListener { _, _, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val fmt = selectedFormat()
            val currentName = dialogBinding.editZipName.text?.toString()?.trim().orEmpty()
            val stripped = stripArchiveExtension(currentName.ifBlank { defaultBase })
            dialogBinding.editZipName.setText("$stripped.${fmt.extension}")
            dialogBinding.editZipName.setSelection(stripped.length)
            syncPasswordUi(fmt)
        }

        dialogBinding.switchZipPassword.setOnCheckedChangeListener { _, checked ->
            dialogBinding.layoutZipPasswords.visibility = if (checked) View.VISIBLE else View.GONE
            dialogBinding.tilZipPassword.error = null
            dialogBinding.tilZipConfirmPassword.error = null
        }

        syncPasswordUi(ArchiveCreateFormat.ZIP)

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.dialog_compress_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.btn_compress, null)
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            dialogBinding.tilZipName.error = null
            dialogBinding.tilZipPassword.error = null
            dialogBinding.tilZipConfirmPassword.error = null

            val fmt = selectedFormat()
            var archiveName = dialogBinding.editZipName.text?.toString()?.trim().orEmpty()
            if (archiveName.isEmpty() || archiveName.contains('/') || archiveName.contains('\\')) {
                dialogBinding.tilZipName.error = activity.getString(R.string.msg_invalid_name)
                return@setOnClickListener
            }
            val expectedSuffix = ".${fmt.extension}"
            if (!archiveName.lowercase(Locale.US).endsWith(expectedSuffix)) {
                archiveName = "$archiveName$expectedSuffix"
            }

            var passwordToUse: String? = null
            if (fmt == ArchiveCreateFormat.ZIP && dialogBinding.switchZipPassword.isChecked) {
                val pwd = dialogBinding.editZipPassword.text?.toString().orEmpty()
                val confirm = dialogBinding.editZipConfirmPassword.text?.toString().orEmpty()
                if (pwd.isEmpty()) {
                    dialogBinding.tilZipPassword.error = activity.getString(R.string.error_password_empty)
                    return@setOnClickListener
                }
                if (pwd != confirm) {
                    dialogBinding.tilZipConfirmPassword.error = activity.getString(R.string.error_password_mismatch)
                    return@setOnClickListener
                }
                passwordToUse = pwd
            }

            val outputArchive = resolveUniqueArchiveOutput(currentDir, archiveName, fmt)
            dialog.dismiss()
            runCompressionWithProgress(localFiles, outputArchive, fmt, passwordToUse)
        }
    }

    private fun runCompressionWithProgress(
        sources: List<File>,
        outputFile: File,
        format: ArchiveCreateFormat,
        password: String?
    ) {
        val progressBinding = DialogArchiveProgressBinding.inflate(LayoutInflater.from(activity))
        progressBinding.textArchiveProgressTitle.setText(R.string.archive_progress_compressing)
        progressBinding.progressArchiveBar.progress = 0
        progressBinding.textArchivePercent.text = "0%"
        progressBinding.textArchiveCurrentItem.text = outputFile.name

        var job: Job? = null
        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(progressBinding.root)
            .setCancelable(false)
            .setNegativeButton(R.string.btn_cancel) { _, _ ->
                job?.cancel()
            }
            .create()
        dialog.show()

        job = activity.lifecycleScope.launch {
            val result = ArchiveManager.compressArchive(sources, outputFile, format, password) { progress ->
                activity.runOnUiThread {
                    progressBinding.progressArchiveBar.progress = progress.percent
                    progressBinding.textArchivePercent.text = "${progress.percent}%"
                    progressBinding.textArchiveCurrentItem.text = progress.currentItem
                }
            }
            dialog.dismiss()
            viewModel.exitSelectionMode()
            result.onSuccess { file ->
                viewModel.refreshCurrentDirectory()
                val lockLabel = if (!password.isNullOrEmpty()) " (Password Protected)" else ""
                onShowMessage("Created ${file.name}$lockLabel (${FormatUtils.formatFileSize(file.length())})")
            }.onFailure { err ->
                if (err is CancellationException) {
                    onShowMessage("Compression cancelled")
                } else {
                    onShowMessage(err.message ?: "Compression failed")
                }
            }
        }
    }

    private fun resolveDefaultParentDir(entry: FileEntry): File {
        return entry.localPath?.let { File(it).parentFile }
            ?: (viewModel.uiState.value.currentLocation as? BrowserLocation.LocalDirectory)?.path?.let(::File)
            ?: File(viewModel.storageRepository.getInternalStorageRoot().rootPath)
    }

    private fun extractHere(entry: FileEntry) {
        val parentDir = resolveDefaultParentDir(entry)
        runExtractionWithProgress(entry, parentDir)
    }

    fun showExtractDestinationDialog(entry: FileEntry) {
        val parentDir = resolveDefaultParentDir(entry)
        val b = DialogExtractDestinationBinding.inflate(LayoutInflater.from(activity))
        b.textExtractArchiveName.text = entry.name
        b.textExtractCurrentDir.text = parentDir.absolutePath

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.extract_destination_title)
            .setView(b.root)
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        b.optionExtractHere.setOnClickListener {
            dialog.dismiss()
            runExtractionWithProgress(entry, parentDir)
        }

        b.optionExtractNewFolder.setOnClickListener {
            dialog.dismiss()
            promptNewExtractionFolder(entry, parentDir)
        }

        b.optionExtractExistingFolder.setOnClickListener {
            dialog.dismiss()
            promptExistingSubfolder(entry, parentDir)
        }

        b.optionExtractCustomLocation.setOnClickListener {
            dialog.dismiss()
            showFolderPickerDialog(parentDir) { chosenFolder ->
                runExtractionWithProgress(entry, chosenFolder)
            }
        }

        dialog.show()
    }

    private fun promptNewExtractionFolder(entry: FileEntry, parentDir: File) {
        val inputBinding = DialogTextInputBinding.inflate(LayoutInflater.from(activity))
        val suggested = stripArchiveExtension(entry.name)
        inputBinding.textInputLayout.hint = activity.getString(R.string.dialog_new_folder_hint)
        inputBinding.editDialogInput.setText(suggested)
        inputBinding.editDialogInput.selectAll()

        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.extract_new_folder_dialog_title)
            .setView(inputBinding.root)
            .setPositiveButton(R.string.btn_extract) { _, _ ->
                val name = inputBinding.editDialogInput.text?.toString()?.trim().orEmpty()
                if (name.isEmpty() || name.contains('/') || name.contains('\\')) {
                    onShowMessage(activity.getString(R.string.msg_invalid_name))
                } else {
                    val destDir = File(parentDir, name)
                    if (!destDir.exists() && !destDir.mkdirs()) {
                        onShowMessage("Could not create folder \"$name\"")
                    } else {
                        runExtractionWithProgress(entry, destDir)
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun promptExistingSubfolder(entry: FileEntry, parentDir: File) {
        val subfolders = parentDir.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name.lowercase(Locale.US) }
            .orEmpty()

        if (subfolders.isEmpty()) {
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.extract_existing_folder_dialog_title)
                .setMessage(R.string.extract_no_existing_folders)
                .setPositiveButton(R.string.extract_opt_custom_location) { _, _ ->
                    showFolderPickerDialog(parentDir) { chosenFolder ->
                        runExtractionWithProgress(entry, chosenFolder)
                    }
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
            return
        }

        val names = subfolders.map { it.name }.toTypedArray()
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.extract_existing_folder_dialog_title)
            .setItems(names) { _, which ->
                runExtractionWithProgress(entry, subfolders[which])
            }
            .setNeutralButton(R.string.extract_opt_custom_location) { _, _ ->
                showFolderPickerDialog(parentDir) { chosenFolder ->
                    runExtractionWithProgress(entry, chosenFolder)
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showArchivePasswordDialog(
        entry: FileEntry,
        destDir: File,
        showError: Boolean
    ) {
        val pwdBinding = DialogArchivePasswordBinding.inflate(LayoutInflater.from(activity))
        if (showError) {
            pwdBinding.textPasswordError.visibility = View.VISIBLE
            pwdBinding.textPasswordError.setText(R.string.error_incorrect_password)
        } else {
            pwdBinding.textPasswordError.visibility = View.GONE
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.extract_password_title)
            .setView(pwdBinding.root)
            .setPositiveButton(R.string.btn_extract, null)
            .setNegativeButton(R.string.btn_cancel, null)
            .create()

        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            pwdBinding.tilExtractPassword.error = null
            val entered = pwdBinding.editExtractPassword.text?.toString().orEmpty()
            if (entered.isEmpty()) {
                pwdBinding.tilExtractPassword.error = activity.getString(R.string.error_password_empty)
                return@setOnClickListener
            }
            dialog.dismiss()
            runExtractionWithProgress(entry, destDir, password = entered)
        }
    }

    private suspend fun promptDuplicateConflict(
        existingFile: File,
        relativePath: String
    ): ConflictDecision = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val conflictBinding = DialogExtractConflictBinding.inflate(LayoutInflater.from(activity))
            conflictBinding.textConflictMessage.text = activity.getString(
                R.string.conflict_dialog_message,
                existingFile.name
            )
            conflictBinding.textConflictPath.text = existingFile.absolutePath

            val dialog = MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.conflict_dialog_title)
                .setView(conflictBinding.root)
                .setCancelable(true)
                .create()

            fun finishWith(action: ConflictAction) {
                val applyAll = conflictBinding.checkboxConflictApplyAll.isChecked
                dialog.dismiss()
                if (cont.isActive) {
                    cont.resume(ConflictDecision(action = action, applyToAll = applyAll))
                }
            }

            conflictBinding.btnConflictReplace.setOnClickListener { finishWith(ConflictAction.REPLACE) }
            conflictBinding.btnConflictSkip.setOnClickListener { finishWith(ConflictAction.SKIP) }
            conflictBinding.btnConflictRename.setOnClickListener { finishWith(ConflictAction.RENAME) }

            dialog.setOnCancelListener {
                if (cont.isActive) {
                    cont.cancel(CancellationException("Extraction cancelled"))
                }
            }
            cont.invokeOnCancellation {
                if (dialog.isShowing) {
                    dialog.dismiss()
                }
            }
            dialog.show()
        }
    }

    private fun runExtractionWithProgress(
        entry: FileEntry,
        destDir: File,
        password: String? = null
    ) {
        val progressBinding = DialogArchiveProgressBinding.inflate(LayoutInflater.from(activity))
        progressBinding.textArchiveProgressTitle.setText(R.string.archive_progress_extracting)
        progressBinding.progressArchiveBar.progress = 0
        progressBinding.textArchivePercent.text = "0%"
        progressBinding.textArchiveCurrentItem.text = entry.name

        var job: Job? = null
        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(progressBinding.root)
            .setCancelable(false)
            .setNegativeButton(R.string.btn_cancel) { _, _ ->
                job?.cancel()
            }
            .create()
        dialog.show()

        job = activity.lifecycleScope.launch {
            val tempResult = viewModel.storageRepository.materializeToCacheFile(entry, "extract_")
            val extractResult = tempResult.fold(
                onSuccess = { file ->
                    ArchiveManager.extractArchive(
                        archiveFile = file,
                        displayName = entry.name,
                        destDir = destDir,
                        password = password,
                        onConflict = { existing, relPath ->
                            promptDuplicateConflict(existing, relPath)
                        },
                        onProgress = { progress ->
                            activity.runOnUiThread {
                                progressBinding.progressArchiveBar.progress = progress.percent
                                progressBinding.textArchivePercent.text = "${progress.percent}%"
                                progressBinding.textArchiveCurrentItem.text = progress.currentItem
                            }
                        }
                    )
                },
                onFailure = { Result.failure(it) }
            )
            dialog.dismiss()
            extractResult.onSuccess { count ->
                viewModel.refreshCurrentDirectory()
                onShowMessage("Extracted $count file(s) to ${destDir.name}")
            }.onFailure { err ->
                when (err) {
                    is CancellationException -> onShowMessage("Extraction cancelled")
                    is ArchivePasswordRequiredException ->
                        showArchivePasswordDialog(entry, destDir, showError = false)
                    is ArchiveIncorrectPasswordException ->
                        showArchivePasswordDialog(entry, destDir, showError = true)
                    else -> onShowMessage(err.message ?: "Extraction failed")
                }
            }
        }
    }

    private fun showFolderPickerDialog(startDir: File, onFolderSelected: (File) -> Unit) {
        val rootDir = File(viewModel.storageRepository.getInternalStorageRoot().rootPath)
        var currentDir = if (startDir.exists() && startDir.isDirectory) startDir else rootDir

        val pickerBinding = DialogFolderPickerBinding.inflate(LayoutInflater.from(activity))
        val folderItems = ArrayList<File>()
        lateinit var folderAdapter: PickerFolderAdapter

        fun reload() {
            pickerBinding.textPickerPath.text = currentDir.absolutePath
            val canUp = runCatching {
                currentDir.canonicalPath != rootDir.canonicalPath && currentDir.parentFile != null
            }.getOrDefault(false)
            pickerBinding.btnPickerUp.isEnabled = canUp
            pickerBinding.btnPickerUp.alpha = if (canUp) 1f else 0.35f

            val showHidden = viewModel.uiState.value.settings.showHiddenFiles
            val children = runCatching {
                currentDir.listFiles()
                    ?.filter { it.isDirectory && (showHidden || !it.name.startsWith(".")) }
                    ?.sortedBy { it.name.lowercase(Locale.US) }
                    .orEmpty()
            }.getOrDefault(emptyList())
            folderItems.clear()
            folderItems.addAll(children)
            folderAdapter.notifyDataSetChanged()
        }

        folderAdapter = PickerFolderAdapter(folderItems) { clicked ->
            currentDir = clicked
            reload()
        }
        pickerBinding.recyclerPickerFolders.layoutManager = LinearLayoutManager(activity)
        pickerBinding.recyclerPickerFolders.addItemDecoration(
            DividerItemDecoration(activity, LinearLayoutManager.VERTICAL)
        )
        pickerBinding.recyclerPickerFolders.adapter = folderAdapter
        reload()

        pickerBinding.btnPickerUp.setOnClickListener {
            val parent = currentDir.parentFile
            val isAtRoot = runCatching { currentDir.canonicalPath == rootDir.canonicalPath }.getOrDefault(true)
            if (parent != null && !isAtRoot) {
                currentDir = parent
                reload()
            }
        }

        pickerBinding.btnPickerNewFolder.setOnClickListener {
            val inputBinding = DialogTextInputBinding.inflate(LayoutInflater.from(activity))
            inputBinding.textInputLayout.hint = activity.getString(R.string.dialog_new_folder_hint)
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.dialog_new_folder_title)
                .setView(inputBinding.root)
                .setPositiveButton(R.string.btn_create) { _, _ ->
                    val name = inputBinding.editDialogInput.text?.toString()?.trim().orEmpty()
                    if (name.isEmpty() || name.contains('/') || name.contains('\\')) {
                        onShowMessage(activity.getString(R.string.msg_invalid_name))
                    } else {
                        val newFolder = File(currentDir, name)
                        if (newFolder.mkdir()) {
                            currentDir = newFolder
                            reload()
                        } else {
                            onShowMessage("Could not create folder")
                        }
                    }
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
        }

        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.folder_picker_title)
            .setView(pickerBinding.root)
            .setPositiveButton(R.string.btn_extract_here_dest) { _, _ ->
                onFolderSelected(currentDir)
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    fun showApkInstallerSheet(entry: FileEntry, isBundle: Boolean) {
        val sheet = BottomSheetDialog(activity)
        val b = BottomSheetApkInstallerBinding.inflate(LayoutInflater.from(activity))
        b.textApkSheetHeader.setText(
            if (isBundle) R.string.xapk_installer_title else R.string.apk_installer_title
        )
        b.textApkAppName.text = entry.name
        b.textApkPackageName.text = "Inspecting package…"
        b.btnApkInstall.isEnabled = false
        b.btnApkSecondary.setText(
            if (isBundle) R.string.apk_extract_bundle_button else R.string.apk_system_installer_button
        )

        fun refreshPermissionCard() {
            val allowed = ApkPackageInspector.canRequestPackageInstalls(activity)
            b.cardUnknownAppPermission.visibility = if (allowed) View.GONE else View.VISIBLE
        }
        refreshPermissionCard()
        activeApkSheetRefresh = { refreshPermissionCard() }

        b.btnAllowUnknownApps.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")
                )
                runCatching { unknownSourcesLauncher.launch(intent) }
                    .onFailure { onShowMessage("Open Android Settings to allow installing unknown apps.") }
            }
        }

        sheet.setContentView(b.root)
        sheet.show()

        var loadedDetails: ApkDetails? = null
        var activeSessionId = -1

        val statusCollectorJob = activity.lifecycleScope.launch {
            InstallStatusBus.events.collect { event ->
                when (event) {
                    is InstallSessionEvent.PendingUserAction -> {
                        if (event.sessionId == activeSessionId) {
                            b.progressApkInstall.progress = 100
                            b.textApkInstallStatus.text = "Confirm installation in Android system dialog…"
                            runCatching { activity.startActivity(event.confirmIntent) }
                                .onFailure { err ->
                                    b.btnApkInstall.isEnabled = true
                                    b.textApkInstallStatus.text = err.message ?: "Unable to show system confirmation."
                                }
                        }
                    }

                    is InstallSessionEvent.Completed -> {
                        if (event.sessionId == activeSessionId) {
                            b.progressApkInstall.progress = if (event.success) 100 else 0
                            b.textApkInstallStatus.text = event.message
                            b.btnApkInstall.isEnabled = true
                            onShowMessage(event.message)
                        }
                    }
                }
            }
        }
        sheet.setOnDismissListener {
            activeApkSheetRefresh = null
            statusCollectorJob.cancel()
        }

        activity.lifecycleScope.launch {
            val tempRes = viewModel.storageRepository.materializeToCacheFile(entry, "pkg_")
            tempRes.onFailure { err ->
                b.textApkPackageName.text = err.message ?: "Unable to read package file"
            }.onSuccess { file ->
                val details = if (isBundle) {
                    ApkPackageInspector.inspectXapkBundle(activity, file, entry.name)
                } else {
                    ApkPackageInspector.inspectApk(activity, file, entry.name)
                }
                loadedDetails = details

                b.textApkAppName.text = details.appName
                b.textApkPackageName.text = details.packageName
                b.textApkVersion.text = activity.getString(
                    R.string.apk_version_format,
                    details.versionName,
                    details.versionCode
                )
                val minSdkLabel = details.minSdk?.toString() ?: "?"
                val targetSdkLabel = details.targetSdk?.toString() ?: "?"
                val sizeLabel = FormatUtils.formatFileSize(details.fileSizeBytes)
                b.textApkSdkAndSize.text =
                    "${activity.getString(R.string.apk_sdk_format, minSdkLabel, targetSdkLabel)}  •  $sizeLabel"

                if (details.icon != null) {
                    b.imageApkIcon.setImageDrawable(details.icon)
                } else {
                    b.imageApkIcon.setImageResource(R.drawable.ic_apk)
                    b.imageApkIcon.setColorFilter(ContextCompat.getColor(activity, R.color.badge_data))
                }

                if (details.isBundle) {
                    b.textApkBundleInfo.visibility = View.VISIBLE
                    b.textApkBundleInfo.text = activity.getString(
                        R.string.xapk_bundle_summary,
                        details.splitApkNames.size,
                        details.obbEntries.size
                    )
                } else {
                    b.textApkBundleInfo.visibility = View.GONE
                }

                if (details.parseError != null) {
                    b.textApkPermissions.text = details.parseError
                    b.btnApkInstall.isEnabled = false
                } else {
                    val permNames = details.permissions.take(6).map { it.substringAfterLast('.') }
                    b.textApkPermissions.text = if (permNames.isEmpty()) {
                        "No special permissions declared"
                    } else {
                        val suffix = if (details.permissions.size > 6) " +${details.permissions.size - 6} more" else ""
                        "Permissions: ${permNames.joinToString(", ")}$suffix"
                    }
                    b.btnApkInstall.isEnabled = true
                }
            }
        }

        b.btnApkSecondary.setOnClickListener {
            if (isBundle) {
                sheet.dismiss()
                showExtractDestinationDialog(entry)
            } else {
                sheet.dismiss()
                openExternalWithDefaultFlow(entry)
            }
        }

        b.btnApkInstall.setOnClickListener {
            val details = loadedDetails ?: return@setOnClickListener
            if (!ApkPackageInspector.canRequestPackageInstalls(activity)) {
                refreshPermissionCard()
                onShowMessage("Please allow \"Install unknown apps\" permission first.")
                return@setOnClickListener
            }
            b.btnApkInstall.isEnabled = false
            b.layoutApkProgress.visibility = View.VISIBLE
            b.progressApkInstall.progress = 5
            b.textApkInstallStatus.text = "Preparing installation…"

            activity.lifecycleScope.launch {
                val res = ApkPackageInspector.installPackage(
                    context = activity,
                    details = details,
                    onSessionCreated = { sessionId ->
                        activeSessionId = sessionId
                    },
                    onProgress = { msg, pct ->
                        activity.runOnUiThread {
                            b.progressApkInstall.progress = pct
                            b.textApkInstallStatus.text = msg
                        }
                    }
                )
                res.onSuccess { prep ->
                    activeSessionId = prep.sessionId
                    if (prep.obbMessage != null) {
                        onShowMessage(prep.obbMessage)
                    }
                }.onFailure { err ->
                    b.btnApkInstall.isEnabled = true
                    b.progressApkInstall.progress = 0
                    val msg = err.message ?: "Failed to start installation"
                    b.textApkInstallStatus.text = msg
                    onShowMessage(msg)
                }
            }
        }
    }

    private fun stripArchiveExtension(name: String): String {
        val lower = name.lowercase(Locale.US)
        return when {
            lower.endsWith(".tar.gz") -> name.dropLast(7)
            lower.endsWith(".tar.bz2") -> name.dropLast(8)
            lower.endsWith(".tar.xz") -> name.dropLast(7)
            else -> name.substringBeforeLast('.', name)
        }.ifBlank { "Extracted" }
    }

    private fun resolveUniqueArchiveOutput(
        parent: File,
        archiveName: String,
        format: ArchiveCreateFormat
    ): File {
        var candidate = File(parent, archiveName)
        if (!candidate.exists()) return candidate
        val ext = ".${format.extension}"
        val base = if (archiveName.lowercase(Locale.US).endsWith(ext)) {
            archiveName.dropLast(ext.length)
        } else {
            archiveName.substringBeforeLast('.')
        }
        var counter = 1
        while (candidate.exists()) {
            candidate = File(parent, "$base ($counter)$ext")
            counter++
        }
        return candidate
    }

    private fun iconAndColorForCategory(category: FileCategory): Pair<Int, Int> {
        return when (category) {
            FileCategory.PDF -> R.drawable.ic_pdf to R.color.badge_unsaved
            FileCategory.AUDIO -> R.drawable.ic_audio to R.color.accent_recent
            FileCategory.IMAGE -> R.drawable.ic_image to R.color.badge_data
            FileCategory.VIDEO -> R.drawable.ic_video to R.color.badge_code
            FileCategory.APK, FileCategory.XAPK_BUNDLE -> R.drawable.ic_apk to R.color.badge_data
            FileCategory.ARCHIVE -> R.drawable.ic_archive to R.color.accent_favorite
            FileCategory.TEXT_OR_CODE -> R.drawable.ic_file_code to R.color.badge_code
            else -> R.drawable.ic_file_text to R.color.badge_text
        }
    }

    private class CompatibleAppsAdapter(
        private val items: List<CompatibleApp>,
        private val onClick: (CompatibleApp) -> Unit
    ) : RecyclerView.Adapter<CompatibleAppsAdapter.VH>() {

        class VH(val binding: ItemCompatibleAppBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val binding = ItemCompatibleAppBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return VH(binding)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.binding.imageAppIcon.setImageDrawable(item.icon)
            holder.binding.textAppLabel.text = item.label
            holder.binding.textAppPackage.text = item.packageName
            holder.binding.root.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size
    }

    private class PickerFolderAdapter(
        private val folders: List<File>,
        private val onClick: (File) -> Unit
    ) : RecyclerView.Adapter<PickerFolderAdapter.VH>() {

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(android.R.id.icon)
            val title: TextView = view.findViewById(android.R.id.text1)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx: Context = parent.context
            val row = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                minimumHeight = (48 * ctx.resources.displayMetrics.density).toInt()
                val pad = (12 * ctx.resources.displayMetrics.density).toInt()
                setPadding(pad, pad / 2, pad, pad / 2)
                val outValue = android.util.TypedValue()
                ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                if (outValue.resourceId != 0) {
                    setBackgroundResource(outValue.resourceId)
                }
            }
            val iconView = ImageView(ctx).apply {
                id = android.R.id.icon
                val size = (24 * ctx.resources.displayMetrics.density).toInt()
                layoutParams = android.widget.LinearLayout.LayoutParams(size, size)
                setImageResource(R.drawable.ic_folder)
                setColorFilter(ContextCompat.getColor(ctx, R.color.badge_folder))
            }
            val textView = TextView(ctx).apply {
                id = android.R.id.text1
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    marginStart = (12 * ctx.resources.displayMetrics.density).toInt()
                }
                textSize = 14f
                setTextColor(ContextCompat.getColor(ctx, R.color.md_on_surface))
            }
            row.addView(iconView)
            row.addView(textView)
            return VH(row)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val dir = folders[position]
            holder.title.text = dir.name
            holder.itemView.setOnClickListener { onClick(dir) }
        }

        override fun getItemCount(): Int = folders.size
    }
}
