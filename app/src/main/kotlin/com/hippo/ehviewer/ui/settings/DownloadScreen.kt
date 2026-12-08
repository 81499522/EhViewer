package com.hippo.ehviewer.ui.settings

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
import android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import arrow.fx.coroutines.parMap
import arrow.fx.coroutines.parMapNotNull
import com.ehviewer.core.database.model.DownloadInfo
import com.ehviewer.core.files.delete
import com.ehviewer.core.files.find
import com.ehviewer.core.files.isDirectory
import com.ehviewer.core.files.metadataOrNull
import com.ehviewer.core.files.mkdirs
import com.ehviewer.core.files.toOkioPath
import com.ehviewer.core.files.toUri
import com.ehviewer.core.i18n.R
import com.ehviewer.core.model.BaseGalleryInfo
import com.ehviewer.core.model.GalleryInfo
import com.ehviewer.core.util.isAtLeastQ
import com.ehviewer.core.util.launch
import com.ehviewer.core.util.launchIO
import com.ehviewer.core.util.logcat
import com.ehviewer.core.util.withIOContext
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.asMutableState
import com.hippo.ehviewer.client.EhEngine.fillGalleryListByApi
import com.hippo.ehviewer.client.EhUrl
import com.hippo.ehviewer.client.parser.GalleryDetailUrlParser
import com.hippo.ehviewer.client.parser.ParserUtils
import com.hippo.ehviewer.download.DownloadLabelActions
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.LabelSyncStatus
import com.hippo.ehviewer.download.RestoreWork
import com.hippo.ehviewer.download.downloadDir
import com.hippo.ehviewer.download.downloadLocation
import com.hippo.ehviewer.download.libraryRelativeName
import com.hippo.ehviewer.download.setDownloadLocation
import com.hippo.ehviewer.spider.COMIC_INFO_FILE
import com.hippo.ehviewer.spider.MIN_SPEED_LEVEL
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.ehviewer.spider.SpiderQueen.Companion.SPIDER_INFO_FILENAME
import com.hippo.ehviewer.spider.readComicInfo
import com.hippo.ehviewer.spider.readCompatFromPath
import com.hippo.ehviewer.spider.speedLevelToSpeed
import com.hippo.ehviewer.ui.Screen
import com.hippo.ehviewer.ui.keepNoMediaFileStatus
import com.hippo.ehviewer.ui.main.NavigationIcon
import com.hippo.ehviewer.ui.tools.DialogState
import com.hippo.ehviewer.ui.tools.awaitConfirmationOrCancel
import com.hippo.ehviewer.ui.tools.dialog
import com.hippo.ehviewer.util.AppConfig
import com.hippo.ehviewer.util.ProgressDialog
import com.hippo.ehviewer.util.bgWork
import com.hippo.ehviewer.util.displayPath
import com.hippo.ehviewer.util.displayString
import com.hippo.ehviewer.util.requestPermission
import com.ramcosta.composedestinations.annotation.Destination
import com.ramcosta.composedestinations.annotation.RootGraph
import com.ramcosta.composedestinations.navigation.DestinationsNavigator
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.ensureActive
import moe.tarsin.coroutines.runSuspendCatching
import moe.tarsin.snackbar
import moe.tarsin.string
import okio.Path
import okio.Path.Companion.toOkioPath
import splitties.init.appCtx

private const val URI_FLAGS = FLAG_GRANT_READ_URI_PERMISSION or FLAG_GRANT_WRITE_URI_PERMISSION

internal fun File.hasDownloadContents(): Boolean = listFiles()?.any { it.name != ".nomedia" || !it.isFile } == true

@Destination<RootGraph>
@Composable
fun AnimatedVisibilityScope.DownloadScreen(navigator: DestinationsNavigator) = Screen(navigator) {
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    fun launchSnackbar(message: String) = launch { snackbar(message) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(id = R.string.settings_download)) },
                navigationIcon = { NavigationIcon() },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { paddingValues ->
        Column(modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection).verticalScroll(rememberScrollState()).padding(paddingValues)) {
            var downloadLocationState by remember { mutableStateOf(runCatching { downloadLocation }.getOrNull()) }
            val cannotGetDownloadLocation = stringResource(id = R.string.settings_download_cant_get_download_location)
            suspend fun saveLocation(path: Path?) {
                val selected = path ?: AppConfig.defaultDownloadDir.toOkioPath()
                check(selected.isDirectory) { "Download location is unavailable" }
                keepNoMediaFileStatus(selected)
                setDownloadLocation(path)
                downloadLocationState = selected
            }
            val selectDownloadDirLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
                treeUri?.run {
                    launchIO {
                        val resolver = contextOf<Context>().contentResolver
                        var addedFlags = 0
                        runSuspendCatching {
                            val document = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
                            val previous = resolver.persistedUriPermissions.firstOrNull { it.uri == treeUri }
                            val read = if (previous?.isReadPermission == true) FLAG_GRANT_READ_URI_PERMISSION else 0
                            val write = if (previous?.isWritePermission == true) FLAG_GRANT_WRITE_URI_PERMISSION else 0
                            resolver.takePersistableUriPermission(treeUri, URI_FLAGS)
                            addedFlags = URI_FLAGS xor (read or write)
                            val writable = resolver.query(document, arrayOf(Document.COLUMN_FLAGS), null, null, null)?.use {
                                it.moveToFirst() && it.getInt(0) and Document.FLAG_DIR_SUPPORTS_CREATE != 0
                            } == true
                            check(writable) { "Download location does not support creating documents" }
                            saveLocation(document.toOkioPath())
                        }.onFailure { failure ->
                            if (addedFlags != 0) {
                                runCatching { resolver.releasePersistableUriPermission(treeUri, addedFlags) }.onFailure { logcat(it) }
                            }
                            logcat(failure)
                            launchSnackbar(cannotGetDownloadLocation)
                        }
                    }
                }
            }
            Preference(
                title = stringResource(id = R.string.settings_download_download_location),
                summary = downloadLocationState?.toUri()?.displayPath,
            ) {
                launchIO {
                    val defaultDownloadDir = AppConfig.defaultDownloadDir
                    val hasDownloads = defaultDownloadDir.hasDownloadContents()
                    val canReset = Settings.snapshot()[Settings.downloadScheme] != null
                    if (hasDownloads || canReset) {
                        val pickNew = dialog { result ->
                            AlertDialog(
                                onDismissRequest = { result.cancel() },
                                title = { Text(stringResource(if (hasDownloads) R.string.waring else R.string.settings_download_download_location)) },
                                text = if (hasDownloads) ({ Text(stringResource(R.string.default_download_dir_not_empty)) }) else null,
                                confirmButton = {
                                    TextButton(onClick = { result.resume(true) }, shapes = ButtonDefaults.shapes()) {
                                        Text(stringResource(R.string.pick_new_download_location))
                                    }
                                },
                                dismissButton = {
                                    TextButton(
                                        onClick = { if (canReset) result.resume(false) else result.cancel() },
                                        shapes = ButtonDefaults.shapes(),
                                    ) {
                                        Text(stringResource(if (canReset) R.string.reset_download_location else android.R.string.cancel))
                                    }
                                },
                            )
                        }
                        if (!pickNew) {
                            runSuspendCatching { saveLocation(null) }.onFailure {
                                logcat(it)
                                launchSnackbar(cannotGetDownloadLocation)
                            }
                            return@launchIO
                        }
                    }
                    try {
                        selectDownloadDirLauncher.launch(null)
                    } catch (_: ActivityNotFoundException) {
                        // Best effort for devices without DocumentsUI
                        if (!isAtLeastQ && requestPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                            runSuspendCatching {
                                val path = Environment.getExternalStorageDirectory().toOkioPath() / AppConfig.APP_DIRNAME
                                path.mkdirs()
                                saveLocation(path)
                                return@launchIO
                            }.onFailure {
                                logcat(it)
                            }
                        }
                        launchSnackbar(cannotGetDownloadLocation)
                    }
                }
            }
            val mediaScan = Settings.mediaScan.asMutableState()
            SwitchPreference(
                title = stringResource(id = R.string.settings_download_media_scan),
                summary = if (mediaScan.value) stringResource(id = R.string.settings_download_media_scan_summary_on) else stringResource(id = R.string.settings_download_media_scan_summary_off),
                state = mediaScan,
            )
            LabelFolderSwitch(launchSnackbar = ::launchSnackbar) { block -> launchIO { block() } }
            val multiThreadDownload = Settings.multiThreadDownload.asMutableState()
            SimpleMenuPreferenceInt(
                title = stringResource(id = R.string.settings_download_concurrency),
                summary = stringResource(id = R.string.settings_download_concurrency_summary, multiThreadDownload.value),
                entry = com.hippo.ehviewer.R.array.multi_thread_download_entries,
                entryValueRes = com.hippo.ehviewer.R.array.multi_thread_download_entry_values,
                state = multiThreadDownload,
            )
            val downloadDelay = Settings.downloadDelay.asMutableState()
            SimpleMenuPreferenceInt(
                title = stringResource(id = R.string.settings_download_download_delay),
                summary = stringResource(id = R.string.settings_download_download_delay_summary, downloadDelay.value),
                entry = com.hippo.ehviewer.R.array.download_delay_entries,
                entryValueRes = com.hippo.ehviewer.R.array.download_delay_entry_values,
                state = downloadDelay,
            )
            IntSliderPreference(
                maxValue = 10,
                minValue = MIN_SPEED_LEVEL,
                title = stringResource(id = R.string.settings_download_timeout_speed),
                state = Settings.timeoutSpeed.asMutableState(),
                display = ::speedLevelToSpeed,
            )
            val preloadImage = Settings.preloadImage.asMutableState()
            SimpleMenuPreferenceInt(
                title = stringResource(id = R.string.settings_download_preload_image),
                summary = stringResource(id = R.string.settings_download_preload_image_summary, preloadImage.value),
                entry = com.hippo.ehviewer.R.array.preload_image_entries,
                entryValueRes = com.hippo.ehviewer.R.array.preload_image_entry_values,
                state = preloadImage,
            )
            SwitchPreference(
                title = stringResource(id = R.string.settings_download_download_origin_image),
                summary = stringResource(id = R.string.settings_download_download_origin_image_summary),
                state = Settings.downloadOriginImage.asMutableState(),
            )
            SwitchPreference(
                title = stringResource(id = R.string.settings_download_save_as_cbz),
                state = Settings.saveAsCbz.asMutableState(),
            )
            SwitchPreference(
                title = stringResource(id = R.string.settings_download_archive_metadata),
                summary = stringResource(id = R.string.settings_download_archive_metadata_summary),
                state = Settings.archiveMetadata.asMutableState(),
            )
            WorkPreference(
                title = stringResource(id = R.string.settings_download_reload_metadata),
                summary = stringResource(id = R.string.settings_download_reload_metadata_summary),
            ) {
                fun DownloadInfo.isStable(): Boolean {
                    val downloadTime = downloadDir?.resolve(COMIC_INFO_FILE)?.metadataOrNull()?.lastModifiedAtMillis ?: return false
                    val postedTime = posted?.let { ParserUtils.parseDate(it) } ?: return false
                    // stable 30 days after posted
                    val stableTime = postedTime + 30L * 24L * 60L * 60L * 1000L
                    return downloadTime > stableTime
                }

                runSuspendCatching {
                    DownloadManager.downloadInfoList.parMapNotNull {
                        if (it.state == DownloadInfo.STATE_FINISH && !it.isStable()) it else null
                    }.apply {
                        fillGalleryListByApi(this, EhUrl.referer)
                        val toUpdate = parMap { di ->
                            di.galleryInfo.also { SpiderDen(it, di.dirname!!).writeComicInfo(false) }
                        }
                        EhDB.updateGalleryInfo(toUpdate)
                        launchSnackbar(string(R.string.settings_download_reload_metadata_successfully, toUpdate.size))
                    }
                }.onFailure {
                    launchSnackbar(string(R.string.settings_download_reload_metadata_failed, it.displayString()))
                }
            }
            val restoreFailed = stringResource(id = R.string.settings_download_restore_failed)
            val defaultLabelName = stringResource(R.string.default_download_label_name)
            Preference(
                title = stringResource(id = R.string.settings_download_restore_download_items),
                summary = stringResource(id = R.string.settings_download_restore_download_items_summary),
            ) {
                launch {
                    restoreDownloadItems(defaultLabelName, restoreFailed, ::launchSnackbar)
                }
            }
            Preference(
                title = stringResource(id = R.string.settings_download_clean_redundancy),
                summary = stringResource(id = R.string.settings_download_clean_redundancy_summary),
            ) {
                launch { cleanRedundantDownloads(::launchSnackbar) }
            }
        }
    }
}

context(_: DialogState)
private suspend fun restoreDownloadItems(defaultLabelName: String, restoreFailed: String, launchSnackbar: (String) -> Unit) {
    val foldersEnabled = Settings.downloadLabelFolders.value
    var restoreDirCount = 0
    suspend fun getRestoreItem(item: RestoreWork): RestoreItem? {
        if (item.failed || !item.directory.isDirectory) return null
        val file = item.directory
        return runSuspendCatching {
            val (gid, token) = file.find(SPIDER_INFO_FILENAME)?.let {
                readCompatFromPath(it)?.run {
                    GalleryDetailUrlParser.Result(gid, token)
                }
            } ?: file.find(COMIC_INFO_FILE)?.let {
                readComicInfo(it)?.run {
                    GalleryDetailUrlParser.parse(web)
                }
            } ?: return null
            val dirname = file.name
            if (DownloadManager.containDownloadInfo(gid)) {
                // Restore download dir to avoid redownload
                val dbdirname = EhDB.getDownloadDirname(gid)
                if (null == dbdirname || dirname != dbdirname) {
                    EhDB.putDownloadDirname(gid, dirname)
                    restoreDirCount++
                }
                val info = DownloadManager.getDownloadInfo(gid)
                if (info != null && item.fromLabelFolder && info.label != item.label) {
                    runSuspendCatching { DownloadManager.changeLabel(listOf(info), item.label) }
                        .onSuccess { restoreDirCount++ }
                        .onFailure { logcat("DownloadScreen", it) }
                }
                return null
            }
            RestoreItem(dirname, gid, token, item.label)
        }.onFailure {
            logcat("DownloadScreen", it)
        }.getOrNull()
    }
    runSuspendCatching {
        bgWork {
            withIOContext {
                // downloadLocation blocks on a settings read. Keep that, and the tree walk, off the UI thread.
                val prepared = DownloadLabelActions.prepareRestore(
                    root = downloadLocation,
                    foldersEnabled = foldersEnabled,
                    reservedNames = setOf(defaultLabelName),
                )
                val failedLabels = mutableSetOf<String>()
                prepared.filter { it.recreateLabel }.mapNotNull { it.label }.distinct().forEach { label ->
                    coroutineContext.ensureActive()
                    runSuspendCatching { DownloadManager.addLabel(label) }.onFailure {
                        logcat("DownloadScreen", it)
                        failedLabels += label
                    }
                }
                val restorable = prepared.filter { !it.failed && it.label !in failedLabels }
                val moveFailures = prepared.size - restorable.size
                val result = restorable.parMapNotNull { getRestoreItem(it) }.also {
                    fillGalleryListByApi(it, EhUrl.referer)
                }
                if (result.isEmpty()) {
                    launchSnackbar(RESTORE_COUNT_MSG(restoreDirCount))
                } else {
                    val count = result.parMap {
                        coroutineContext.ensureActive()
                        if (it.pages != 0) {
                            EhDB.putDownloadDirname(it.gid, it.dirname)
                            DownloadManager.restoreDownload(it.galleryInfo, it.dirname, it.label)
                            SpiderDen(it.galleryInfo, it.dirname).writeComicInfo(false)
                        }
                    }.size
                    launchSnackbar(RESTORE_COUNT_MSG(count + restoreDirCount))
                }
                if (moveFailures > 0) launchSnackbar(appCtx.getString(R.string.settings_download_restore_move_failed, moveFailures))
            }
        }
    }.onFailure {
        logcat("DownloadScreen", it)
        launchSnackbar(restoreFailed)
    }
}

context(_: DialogState)
private suspend fun cleanRedundantDownloads(launchSnackbar: (String) -> Unit) {
    val (root, list) = bgWork {
        withIOContext {
            val root = downloadLocation
            root to DownloadLabelActions.redundant(root)
        }
    }
    if (list.isEmpty()) {
        launchSnackbar(FINAL_CLEAR_REDUNDANCY_MSG(0))
        return
    }
    // The progress dialog is gone, so this confirmation can take input.
    awaitConfirmationOrCancel(
        confirmText = R.string.delete,
        title = R.string.settings_download_clean_redundancy,
    ) {
        LazyColumn {
            items(list) {
                Text(libraryRelativeName(it, root), modifier = Modifier.padding(vertical = 8.dp))
            }
        }
    }
    val cnt = bgWork {
        withIOContext {
            var deleted = 0
            for (path in list) {
                coroutineContext.ensureActive()
                if (runCatching { path.delete() }.isSuccess) deleted++
            }
            deleted
        }
    }
    launchSnackbar(FINAL_CLEAR_REDUNDANCY_MSG(cnt))
}

private class RestoreItem(
    val dirname: String,
    gid: Long,
    token: String,
    val label: String?,
    val galleryInfo: BaseGalleryInfo = BaseGalleryInfo(gid, token),
) : GalleryInfo by galleryInfo

@Composable
private fun LabelFolderSwitch(launchSnackbar: (String) -> Unit, launchWork: (suspend () -> Unit) -> Unit) {
    val displayed = remember { mutableStateOf(Settings.downloadLabelFolders.value) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<String?>(null) }
    val toggle = remember { mutableStateOf<(Boolean) -> Unit>({ }) }
    toggle.value = toggle@{ target ->
        if (busy || target == displayed.value) return@toggle
        busy = true
        progress = null
        launchWork {
            val outcome = runSuspendCatching {
                DownloadManager.setLabelFoldersEnabled(target) { done, total ->
                    progress = if (total > 0) appCtx.getString(R.string.settings_download_label_folders_progress, done, total) else null
                }
            }
            outcome.onSuccess { status -> launchSnackbar(labelFolderMessage(target, status)) }
                .onFailure {
                    logcat("DownloadScreen", it)
                    launchSnackbar(appCtx.getString(R.string.settings_download_label_folders_rollback_failed))
                }
            if (outcome.getOrNull() is LabelSyncStatus.Applied) displayed.value = target
            progress = null
            busy = false
        }
    }
    if (busy) ProgressDialog(progress)
    val state = remember {
        object : MutableState<Boolean> {
            override var value: Boolean
                get() = displayed.value
                set(value) = toggle.value(value)
            override fun component1() = value
            override fun component2(): (Boolean) -> Unit = { value = it }
        }
    }
    SwitchPreference(
        title = stringResource(R.string.settings_download_label_folders),
        summary = stringResource(R.string.settings_download_label_folders_summary),
        state = state,
        enabled = !busy,
    )
}

private fun labelFolderMessage(enabled: Boolean, status: LabelSyncStatus): String = when (status) {
    is LabelSyncStatus.Applied -> appCtx.getString(
        if (enabled) R.string.settings_download_label_folders_enabled else R.string.settings_download_label_folders_disabled,
        status.moved,
    )
    is LabelSyncStatus.Conflict -> if (status.conflict.clashesWithGallery) {
        appCtx.getString(R.string.settings_download_label_folders_conflict_gallery, status.conflict.labels.firstOrNull().orEmpty())
    } else {
        appCtx.getString(
            R.string.settings_download_label_folders_conflict_name,
            status.conflict.labels.joinToString(),
            status.conflict.folder,
        )
    }
    is LabelSyncStatus.Failed -> appCtx.getString(
        if (status.rollbackFailed) R.string.settings_download_label_folders_rollback_failed else R.string.settings_download_label_folders_failed,
    )
}
private val RESTORE_NOT_FOUND = appCtx.getString(R.string.settings_download_restore_not_found)
private val RESTORE_COUNT_MSG = { cnt: Int -> if (cnt == 0) RESTORE_NOT_FOUND else appCtx.getString(R.string.settings_download_restore_successfully, cnt) }
private val NO_REDUNDANCY = appCtx.getString(R.string.settings_download_clean_redundancy_no_redundancy)
private val CLEAR_REDUNDANCY_DONE = { cnt: Int -> appCtx.getString(R.string.settings_download_clean_redundancy_done, cnt) }
private val FINAL_CLEAR_REDUNDANCY_MSG = { cnt: Int -> if (cnt == 0) NO_REDUNDANCY else CLEAR_REDUNDANCY_DONE(cnt) }
