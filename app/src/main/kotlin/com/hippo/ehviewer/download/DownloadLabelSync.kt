package com.hippo.ehviewer.download

import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import okio.Path

interface LabelFolderFs {
    fun exists(path: Path): Boolean
    fun isDirectory(path: Path): Boolean
    fun list(path: Path): List<Path>
    fun mkdirs(path: Path)
    fun move(source: Path, target: Path)
    fun delete(path: Path)
    fun writeEmpty(path: Path)
    fun isGallery(path: Path): Boolean
}

data class ScannedDownload(val directory: Path, val dirname: String, val labelFolder: String?)

data class DownloadInventory(
    val downloads: List<ScannedDownload>,
    val children: List<RootChild>,
    val directoriesInside: Map<String, List<Path>>,
)

/**
 * One pass over the download root for restore and redundant-file cleanup.
 *
 * A gallery with `.ehviewer`, `ComicInfo.xml`, `{gid}.cbz`, or `{gid}.zip` is
 * recognized from that sidecar. Its page files are not listed. A directory is
 * listed only when it has no sidecar: a label folder (few children) or a
 * page-only gallery. [onEach] runs before each directory so a caller can cancel.
 */
fun inventoryDownloadRoot(root: Path, fs: LabelFolderFs, onEach: () -> Unit = {}): DownloadInventory {
    val downloads = mutableListOf<ScannedDownload>()
    val children = mutableListOf<RootChild>()
    val directoriesInside = LinkedHashMap<String, List<Path>>()
    for (child in fs.list(root)) {
        val info = inspectDirectory(child, fs, onEach)
        if (!info.directory) {
            children += RootChild(child.name, directory = false, gallery = false, nestedGallery = false, emptyEnough = true)
            continue
        }
        if (info.gallery) {
            downloads += ScannedDownload(child, child.name, labelFolder = null)
            children += RootChild(child.name, directory = true, gallery = true, nestedGallery = false, emptyEnough = false)
            continue
        }
        val nestedDirs = mutableListOf<Path>()
        var nestedGallery = false
        for (nested in info.entries) {
            if (!fs.isDirectory(nested)) continue
            nestedDirs += nested
            val nestedInfo = inspectDirectory(nested, fs, onEach)
            if (!nestedInfo.gallery) continue
            nestedGallery = true
            downloads += ScannedDownload(nested, nested.name, labelFolder = child.name)
        }
        directoriesInside[child.name] = nestedDirs
        val names = info.entries.map { it.name }
        children += RootChild(
            name = child.name,
            directory = true,
            gallery = false,
            nestedGallery = nestedGallery,
            emptyEnough = names.isEmpty() || names.all { it == DOWNLOAD_NOMEDIA },
        )
    }
    return DownloadInventory(downloads, children, directoriesInside)
}

fun scanDownloads(root: Path, fs: LabelFolderFs): List<ScannedDownload> = inventoryDownloadRoot(root, fs).downloads

fun redundantDownloadDirs(
    root: Path,
    labelFolderNames: Set<String>,
    dirnameOf: (Long) -> String?,
    fs: LabelFolderFs,
    onEach: () -> Unit = {},
): List<Path> {
    val inventory = inventoryDownloadRoot(root, fs, onEach)
    val result = mutableListOf<Path>()
    fun consider(dir: Path) {
        val name = dir.name
        val gid = name.substringBefore('-').toLongOrNull() ?: return
        if (name != dirnameOf(gid)) result += dir
    }
    for (child in inventory.children) {
        if (!child.directory) continue
        val path = root / child.name
        val labelFolder = child.name in labelFolderNames || (child.nestedGallery && !child.gallery)
        if (!labelFolder) {
            consider(path)
            continue
        }
        // A known label directory that is itself a gallery was not opened above.
        val nested = inventory.directoriesInside[child.name] ?: fs.list(path).filter { fs.isDirectory(it) }
        nested.forEach(::consider)
    }
    return result
}

fun rootChildren(root: Path, fs: LabelFolderFs): List<RootChild> = inventoryDownloadRoot(root, fs).children

private class InspectedDir(val directory: Boolean, val gallery: Boolean, val entries: List<Path>)

private fun inspectDirectory(path: Path, fs: LabelFolderFs, onEach: () -> Unit): InspectedDir {
    onEach()
    if (!fs.isDirectory(path)) return InspectedDir(directory = false, gallery = false, entries = emptyList())
    if (fs.hasGalleryMarker(path)) return InspectedDir(directory = true, gallery = true, entries = emptyList())
    val entries = fs.list(path)
    return InspectedDir(directory = true, gallery = namesLookLikeGallery(entries.map { it.name }), entries = entries)
}

/**
 * Whether a label folder named [folder] cannot be placed directly under [root].
 *
 * This stats that one path. It does not list [root]. Restore uses
 * [inventoryDownloadRoot], which does not list page files inside a gallery that
 * has a sidecar.
 */
fun folderBlocksLabel(root: Path, folder: String, fs: LabelFolderFs): Boolean {
    val path = root / folder
    if (!fs.exists(path)) return false
    if (!fs.isDirectory(path)) return true
    val children = fs.list(path)
    val names = children.map { it.name }
    if (namesLookLikeGallery(names)) return true
    if (names.isEmpty() || names.all { it == DOWNLOAD_NOMEDIA }) return false
    return children.none { child -> fs.isDirectory(child) && fs.isGallery(child) }
}

fun applyNoMedia(dir: Path, allowMediaScan: Boolean, fs: LabelFolderFs) {
    val marker = dir / DOWNLOAD_NOMEDIA
    if (allowMediaScan) {
        if (fs.exists(marker)) fs.delete(marker)
    } else if (!fs.exists(marker)) {
        fs.writeEmpty(marker)
    }
}

fun deleteIfVacant(dir: Path, fs: LabelFolderFs): Boolean {
    if (!fs.isDirectory(dir)) return false
    val leftovers = fs.list(dir).map { it.name }.filter { it != DOWNLOAD_NOMEDIA }
    if (leftovers.isNotEmpty()) return false
    fs.delete(dir)
    return true
}

sealed interface LabelSyncStatus {
    data class Applied(val moved: Int) : LabelSyncStatus
    data class Conflict(val conflict: LabelFolderConflict) : LabelSyncStatus
    data class Failed(val moved: Int, val rollbackFailed: Boolean) : LabelSyncStatus
}

private class TransferException(val moved: Boolean, val move: PlannedMove, cause: Exception) : Exception(cause)

suspend fun applyPlan(
    plan: LabelLayoutPlan,
    fs: LabelFolderFs,
    onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    allowMediaScan: Boolean? = null,
): LabelSyncStatus = applyPlan(plan, fs, ::moveInPlace, onProgress, allowMediaScan)

suspend fun applyPlan(
    plan: LabelLayoutPlan,
    fs: LabelFolderFs,
    around: suspend (gid: Long?, destination: Path, body: suspend () -> Unit) -> Unit,
    onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    allowMediaScan: Boolean? = null,
): LabelSyncStatus {
    plan.conflict?.let { return LabelSyncStatus.Conflict(it) }
    val created = mutableListOf<Path>()
    try {
        for (dir in plan.ensureDirectories) {
            if (!fs.exists(dir)) {
                fs.mkdirs(dir)
                created += dir
            } else if (!fs.isDirectory(dir)) {
                throw IOException("Label folder is not a directory: $dir")
            }
            if (allowMediaScan != null) applyNoMedia(dir, allowMediaScan, fs)
        }
    } catch (cancel: CancellationException) {
        created.forEach { runCatching { deleteIfVacant(it, fs) } }
        throw cancel
    } catch (_: Exception) {
        created.forEach { runCatching { deleteIfVacant(it, fs) } }
        return LabelSyncStatus.Failed(moved = 0, rollbackFailed = false)
    }
    val outcome = applyMoves(plan.moves, fs, around, onProgress)
    if (outcome !is LabelSyncStatus.Applied) {
        created.forEach { runCatching { deleteIfVacant(it, fs) } }
        return outcome
    }
    plan.deleteDirectories.forEach { dir -> runCatching { deleteIfVacant(dir, fs) } }
    return outcome
}

suspend fun applyMoves(
    moves: List<PlannedMove>,
    fs: LabelFolderFs,
    around: suspend (gid: Long?, destination: Path, body: suspend () -> Unit) -> Unit,
    onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
): LabelSyncStatus {
    val done = mutableListOf<PlannedMove>()
    onProgress(0, moves.size)
    val groups = LinkedHashMap<Long, MutableList<PlannedMove>>()
    for (move in moves) {
        groups.getOrPut(move.gid) { mutableListOf() }.add(move)
    }
    var finished = 0
    for ((gid, group) in groups) {
        val completed = mutableListOf<PlannedMove>()
        try {
            // One pause for every candidate location of this gallery. Retarget only after the
            // last move, so an earlier miss cannot create the destination and block the fallback.
            around(gid, group.last().target) {
                for (move in group) {
                    if (relocateFile(move, fs)) completed += move
                    finished += 1
                    onProgress(finished, moves.size)
                }
            }
            done += completed
        } catch (cancel: CancellationException) {
            undo(done + completed, fs, around)
            throw cancel
        } catch (error: TransferException) {
            val partial = if (error.moved) completed + error.move else completed
            if (error.cause is CancellationException) {
                undo(done + partial, fs, around)
                throw error.cause as CancellationException
            }
            return LabelSyncStatus.Failed(done.size + partial.size, rollbackFailed = undo(done + partial, fs, around))
        } catch (_: Exception) {
            return LabelSyncStatus.Failed(done.size + completed.size, rollbackFailed = undo(done + completed, fs, around))
        }
    }
    return LabelSyncStatus.Applied(done.size)
}

data class RestoreWork(
    val directory: Path,
    val dirname: String,
    val label: String?,
    val recreateLabel: Boolean,
    val failed: Boolean,
    val fromLabelFolder: Boolean,
)

suspend fun relocateLabeledGalleries(
    root: Path,
    galleries: List<GalleryPlacement>,
    toLabel: String?,
    foldersEnabled: Boolean,
    fs: LabelFolderFs,
    allowMediaScan: Boolean? = null,
    knownLabels: Collection<String> = emptyList(),
): LabelSyncStatus = relocateLabeledGalleries(
    root,
    galleries,
    toLabel,
    foldersEnabled,
    fs,
    ::moveInPlace,
    allowMediaScan,
    knownLabels,
)

suspend fun relocateLabeledGalleries(
    root: Path,
    galleries: List<GalleryPlacement>,
    toLabel: String?,
    foldersEnabled: Boolean,
    fs: LabelFolderFs,
    around: suspend (gid: Long?, destination: Path, body: suspend () -> Unit) -> Unit,
    allowMediaScan: Boolean? = null,
    knownLabels: Collection<String> = emptyList(),
): LabelSyncStatus {
    if (!foldersEnabled) return LabelSyncStatus.Applied(0)
    val ensure = toLabel?.let(::folderNameOrNull)?.let { listOf(root / it) }.orEmpty()
    val moves = galleries.mapNotNull { item ->
        val target = resolveGalleryDownloadDir(root, item.dirname, toLabel, true)
        val source = locateDownloadDir(root, item, target, knownLabels, fs) ?: return@mapNotNull null
        PlannedMove(item.gid, source, target)
    }
    return applyPlan(
        LabelLayoutPlan(moves = moves, ensureDirectories = ensure),
        fs,
        around,
        allowMediaScan = allowMediaScan,
    )
}

/**
 * Directory that should move for [item].
 *
 * An in-app download is stored from the label it had when the first file was
 * written. That can disagree with the database after a failed move, so look at
 * the recorded label, the download root, then the other label folders. One
 * gallery produces one move; a second candidate is not attempted after the
 * first succeeds, which used to leave the destination in place and fail the retry.
 */
internal fun locateDownloadDir(
    root: Path,
    item: GalleryPlacement,
    target: Path,
    knownLabels: Collection<String>,
    fs: LabelFolderFs,
): Path? {
    if (item.dirname.isEmpty()) return null
    val expected = resolveGalleryDownloadDir(root, item.dirname, item.label, true)
    if (expected == target) return null
    if (fs.exists(expected)) return expected
    val flat = root / item.dirname
    if (flat != target && flat != expected && fs.exists(flat)) return flat
    for (label in knownLabels) {
        if (label == item.label) continue
        val folder = folderNameOrNull(label) ?: continue
        val nested = root / folder / item.dirname
        if (nested == target || nested == expected || nested == flat) continue
        if (fs.exists(nested)) return nested
    }
    return null
}

suspend fun renameLabeledGalleries(
    root: Path,
    from: String,
    to: String,
    galleries: List<GalleryPlacement>,
    foldersEnabled: Boolean,
    fs: LabelFolderFs,
    allowMediaScan: Boolean? = null,
): LabelSyncStatus = renameLabeledGalleries(root, from, to, galleries, foldersEnabled, fs, ::moveInPlace, allowMediaScan)

suspend fun renameLabeledGalleries(
    root: Path,
    from: String,
    to: String,
    galleries: List<GalleryPlacement>,
    foldersEnabled: Boolean,
    fs: LabelFolderFs,
    around: suspend (gid: Long?, destination: Path, body: suspend () -> Unit) -> Unit,
    allowMediaScan: Boolean? = null,
): LabelSyncStatus {
    val oldName = folderNameOrNull(from) ?: return LabelSyncStatus.Failed(moved = 0, rollbackFailed = false)
    val newName = folderNameOrNull(to) ?: return LabelSyncStatus.Failed(moved = 0, rollbackFailed = false)
    val oldDir = root / oldName
    val newDir = root / newName
    if (!foldersEnabled) {
        return dissolveLabelFolder(root, from, galleries, fs, around)
    }
    val moves = galleries.flatMap { item ->
        if (item.dirname.isEmpty()) return@flatMap emptyList()
        listOf(
            PlannedMove(item.gid, oldDir / item.dirname, newDir / item.dirname),
            PlannedMove(item.gid, root / item.dirname, newDir / item.dirname),
        )
    }.distinct()
    val deleteOld = if (oldDir == newDir) emptyList() else listOf(oldDir)
    return applyPlan(
        LabelLayoutPlan(moves = moves, ensureDirectories = listOf(newDir), deleteDirectories = deleteOld),
        fs,
        around,
        allowMediaScan = allowMediaScan,
    )
}

suspend fun dissolveLabelFolder(
    root: Path,
    label: String,
    galleries: List<GalleryPlacement>,
    fs: LabelFolderFs,
): LabelSyncStatus = dissolveLabelFolder(root, label, galleries, fs, ::moveInPlace)

suspend fun dissolveLabelFolder(
    root: Path,
    label: String,
    galleries: List<GalleryPlacement>,
    fs: LabelFolderFs,
    around: suspend (gid: Long?, destination: Path, body: suspend () -> Unit) -> Unit,
): LabelSyncStatus {
    val folder = folderNameOrNull(label) ?: return LabelSyncStatus.Applied(0)
    val folderPath = root / folder
    val moves = galleries.mapNotNull { item ->
        if (item.dirname.isEmpty()) return@mapNotNull null
        PlannedMove(item.gid, folderPath / item.dirname, root / item.dirname).takeIf { it.source != it.target }
    }
    return applyPlan(LabelLayoutPlan(moves = moves, deleteDirectories = listOf(folderPath)), fs, around)
}

fun prepareRestoreFiles(
    root: Path,
    scanned: List<ScannedDownload>,
    foldersEnabled: Boolean,
    existingLabels: Collection<String>,
    reservedNames: Set<String>,
    blockedRootNames: Set<String>,
    fs: LabelFolderFs,
    onEach: () -> Unit = {},
): List<RestoreWork> = scanned.map { item ->
    onEach()
    val decision = decideRestore(item.labelFolder, foldersEnabled, existingLabels, reservedNames, blockedRootNames)
    if (!decision.moveToRoot) {
        return@map RestoreWork(
            directory = item.directory,
            dirname = item.dirname,
            label = decision.label,
            recreateLabel = decision.recreateLabel,
            failed = false,
            fromLabelFolder = item.labelFolder != null,
        )
    }
    val target = root / item.dirname
    val failed = try {
        when {
            item.directory == target -> false
            fs.exists(target) -> true
            else -> {
                target.parent?.let { fs.mkdirs(it) }
                fs.move(item.directory, target)
                false
            }
        }
    } catch (_: Exception) {
        true
    }
    RestoreWork(
        directory = if (failed) item.directory else target,
        dirname = item.dirname,
        label = decision.label,
        recreateLabel = decision.recreateLabel && !failed,
        failed = failed,
        fromLabelFolder = true,
    )
}

@Suppress("UNUSED_PARAMETER")
private suspend fun moveInPlace(gid: Long?, destination: Path, body: suspend () -> Unit) {
    // A suspend lambda `{ _, _, body -> body() }` crashes the Kotlin/JVM backend.
    body()
}

private fun relocateFile(move: PlannedMove, fs: LabelFolderFs): Boolean {
    if (move.source == move.target) return false
    var moved = false
    try {
        if (!fs.exists(move.source)) return false
        prepareMoveTarget(move.source, move.target, fs)
        move.target.parent?.let { fs.mkdirs(it) }
        fs.move(move.source, move.target)
        moved = true
        return true
    } catch (cancel: CancellationException) {
        throw TransferException(moved, move, cancel)
    } catch (error: Exception) {
        throw TransferException(moved, move, error)
    }
}

/**
 * Make [target] absent so [source] can take its place.
 *
 * A failed copy leaves the destination beside the original. When every file at
 * the destination is also in the source, that destination is removed and the
 * source is moved again. A destination that has a file the source does not is
 * left untouched and the move fails, so those files are not deleted.
 */
private fun prepareMoveTarget(source: Path, target: Path, fs: LabelFolderFs) {
    if (!fs.exists(target)) return
    if (!fs.isDirectory(target)) throw IOException("Both '$source' and '$target' exist")
    if (deleteIfVacant(target, fs)) return
    val sourceNames = entryNames(source, fs)
    val targetNames = entryNames(target, fs)
    if (targetNames.all { it in sourceNames }) {
        fs.delete(target)
        return
    }
    throw IOException("Both '$source' and '$target' exist")
}

private fun entryNames(dir: Path, fs: LabelFolderFs): Set<String> = fs.list(dir).map { it.name }.filter { it != DOWNLOAD_NOMEDIA }.toSet()

private suspend fun transfer(
    source: Path,
    target: Path,
    gid: Long?,
    fs: LabelFolderFs,
    around: suspend (gid: Long?, destination: Path, body: suspend () -> Unit) -> Unit,
): Boolean {
    val move = PlannedMove(gid ?: 0, source, target)
    var moved = false
    try {
        around(gid, target) {
            moved = relocateFile(move, fs)
        }
    } catch (cancel: CancellationException) {
        if (moved) throw TransferException(moved = true, move, cancel)
        throw cancel
    } catch (error: TransferException) {
        throw error
    } catch (error: Exception) {
        throw TransferException(moved, move, error)
    }
    return moved
}

private suspend fun undo(
    done: List<PlannedMove>,
    fs: LabelFolderFs,
    around: suspend (gid: Long?, destination: Path, body: suspend () -> Unit) -> Unit,
): Boolean {
    var failed = false
    for (move in done.asReversed()) {
        try {
            transfer(move.target, move.source, move.gid, fs, around)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        }
    }
    return failed
}
