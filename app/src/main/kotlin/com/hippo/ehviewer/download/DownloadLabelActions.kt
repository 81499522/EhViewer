package com.hippo.ehviewer.download

import com.ehviewer.core.files.delete
import com.ehviewer.core.files.exists
import com.ehviewer.core.files.isDirectory
import com.ehviewer.core.files.list
import com.ehviewer.core.files.mkdirs
import com.ehviewer.core.files.moveInto
import com.ehviewer.core.files.write
import com.ehviewer.core.i18n.R
import com.ehviewer.core.preferences.edit
import com.ehviewer.core.util.logcat
import com.ehviewer.core.util.withIOContext
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.spider.SpiderQueen
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.Path
import splitties.init.appCtx

class DownloadLabelFolderException(val reason: LabelNameError) : IOException(reason.toString())

/**
 * Moves a gallery directory across parents. SAF [android.provider.DocumentsContract.renameDocument]
 * only renames inside the current parent, so this uses [android.provider.DocumentsContract.moveDocument]
 * and falls back to copy and delete. Live [com.hippo.ehviewer.spider.SpiderDen] directories are paused
 * and retargeted around the move.
 */
object DownloadLabelActions {
    private val noMediaLock = Mutex()
    private val fs = OkioLabelFolderFs

    fun reservedLabelNames(): Set<String> = setOf(appCtx.getString(R.string.default_download_label_name))

    /**
     * The new-label and rename dialogs call this on the composition dispatcher.
     * Filesystem work is moved to the IO dispatcher, and it never lists the download root.
     * Label rows are copied first so snapshot state stays on the caller thread.
     */
    suspend fun validate(name: String, renamingFrom: String? = null): LabelNameError? {
        val labels = DownloadManager.labelList.map { it.label }
        val reserved = reservedLabelNames()
        return withIOContext {
            validateLabelChange(
                name = name,
                existingLabels = labels,
                reservedNames = reserved,
                foldersEnabled = Settings.downloadLabelFolders.value,
                root = { downloadLocation },
                fs = fs,
                renamingFrom = renamingFrom,
            )
        }
    }

    suspend fun requireValid(name: String, renamingFrom: String? = null) {
        validate(name, renamingFrom)?.let { throw DownloadLabelFolderException(it) }
    }

    suspend fun createFolder(label: String) {
        val folder = folderNameOrNull(label) ?: return
        ensureFolder(downloadLocation / folder)
    }

    suspend fun migrate(enabled: Boolean, onProgress: (Int, Int) -> Unit): LabelSyncStatus {
        val root = downloadLocation
        val placements = DownloadManager.downloadInfoList.mapNotNull { info ->
            info.dirname?.let { GalleryPlacement(info.gid, it, info.label) }
        }
        val labels = DownloadManager.labelList.map { it.label }
        val plan = if (enabled) {
            planEnable(root, placements, labels, ::classify)
        } else {
            planDisable(root, placements, labels)
        }
        val status = applyPlan(plan, fs, ::around, onProgress, allowMediaScan = Settings.mediaScan.value)
        if (status is LabelSyncStatus.Applied) {
            Settings.edit(blocking = true) { it[Settings.downloadLabelFolders] = enabled }
            runCatching { syncDownloadNoMedia(root, Settings.mediaScan.value) }.onFailure { logcat("DownloadLabel", it) }
        }
        return status
    }

    suspend fun assign(galleries: List<GalleryPlacement>, toLabel: String?): LabelSyncStatus = relocateLabeledGalleries(
        root = downloadLocation,
        galleries = galleries,
        toLabel = toLabel,
        foldersEnabled = Settings.downloadLabelFolders.value,
        fs = fs,
        around = ::around,
        allowMediaScan = Settings.mediaScan.value,
        knownLabels = DownloadManager.labelList.map { it.label },
    ).requireApplied()

    suspend fun rename(from: String, to: String, galleries: List<GalleryPlacement>): LabelSyncStatus = renameLabeledGalleries(
        root = downloadLocation,
        from = from,
        to = to,
        galleries = galleries,
        foldersEnabled = Settings.downloadLabelFolders.value,
        fs = fs,
        around = ::around,
        allowMediaScan = Settings.mediaScan.value,
    ).requireApplied()

    suspend fun dissolve(label: String, galleries: List<GalleryPlacement>): LabelSyncStatus = dissolveLabelFolder(
        root = downloadLocation,
        label = label,
        galleries = galleries,
        fs = fs,
        around = ::around,
    ).requireApplied()

    suspend fun scan(root: Path): List<ScannedDownload> {
        val job = coroutineContext
        return withIOContext { inventoryDownloadRoot(root, fs) { job.ensureActive() }.downloads }
    }

    /**
     * Copies the label list, then walks the download tree on the IO dispatcher.
     * The walk stops when the caller is cancelled.
     */
    suspend fun prepareRestore(root: Path, foldersEnabled: Boolean, reservedNames: Set<String>): List<RestoreWork> {
        val labels = DownloadManager.labelList.map { it.label }
        val folders = labels.mapNotNull(::folderNameOrNull).toSet()
        val job = coroutineContext
        return withIOContext {
            val inventory = inventoryDownloadRoot(root, fs) { job.ensureActive() }
            prepareRestoreFiles(
                root = root,
                scanned = inventory.downloads,
                foldersEnabled = foldersEnabled,
                existingLabels = labels,
                reservedNames = reservedNames,
                blockedRootNames = blockedFolderNames(inventory.children, folders),
                fs = fs,
                onEach = { job.ensureActive() },
            )
        }
    }

    suspend fun blockedRootNames(): Set<String> {
        val folders = DownloadManager.labelList.mapNotNull { folderNameOrNull(it.label) }.toSet()
        val job = coroutineContext
        return withIOContext {
            blockedFolderNames(inventoryDownloadRoot(downloadLocation, fs) { job.ensureActive() }.children, folders)
        }
    }

    suspend fun redundant(root: Path): List<Path> {
        val labelFolderNames = DownloadManager.labelList.mapNotNull { folderNameOrNull(it.label) }.toSet()
        val job = coroutineContext
        return withIOContext {
            redundantDownloadDirs(
                root = root,
                labelFolderNames = labelFolderNames,
                dirnameOf = { gid -> DownloadManager.getDownloadInfo(gid)?.dirname },
                fs = fs,
                onEach = { job.ensureActive() },
            )
        }
    }

    suspend fun syncDownloadNoMedia(root: Path, allowMediaScan: Boolean) {
        if (!fs.isDirectory(root)) return
        noMediaLock.withLock {
            applyNoMedia(root, allowMediaScan, fs)
            DownloadManager.labelList.forEach { label ->
                val folder = folderNameOrNull(label.label)?.let { root / it } ?: return@forEach
                if (fs.isDirectory(folder)) applyNoMedia(folder, allowMediaScan, fs)
            }
        }
    }

    private suspend fun ensureFolder(dir: Path) {
        noMediaLock.withLock {
            fs.mkdirs(dir)
            applyNoMedia(dir, Settings.mediaScan.value, fs)
        }
    }

    private fun classify(path: Path): RootKind = when {
        !fs.exists(path) -> RootKind.Missing
        !fs.isDirectory(path) -> RootKind.File
        fs.isGallery(path) -> RootKind.Gallery
        else -> RootKind.Directory
    }

    private suspend fun around(gid: Long?, destination: Path, body: suspend () -> Unit) {
        if (gid == null) {
            body()
            return
        }
        SpiderQueen.withLiveDownload(gid) { den ->
            body()
            den?.retargetDownloadDir(destination)
        }
    }
}

private fun LabelSyncStatus.requireApplied(): LabelSyncStatus {
    if (this !is LabelSyncStatus.Applied) throw IOException("Download label folder change failed: $this")
    return this
}

private object OkioLabelFolderFs : LabelFolderFs {
    override fun exists(path: Path) = path.exists()

    override fun isDirectory(path: Path) = path.isDirectory

    override fun list(path: Path) = path.list()

    override fun mkdirs(path: Path) = path.mkdirs()

    override fun move(source: Path, target: Path) = source.moveInto(target)

    override fun delete(path: Path) = path.delete()

    override fun writeEmpty(path: Path) {
        path.write { }
    }

    override fun isGallery(path: Path): Boolean {
        if (!isDirectory(path)) return false
        if (hasGalleryMarker(path)) return true
        return namesLookLikeGallery(list(path).map { it.name })
    }
}
