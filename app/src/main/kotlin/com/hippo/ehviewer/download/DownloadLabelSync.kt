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

fun scanDownloads(root: Path, fs: LabelFolderFs): List<ScannedDownload> {
    val found = mutableListOf<ScannedDownload>()
    for (child in fs.list(root)) {
        if (!fs.isDirectory(child)) continue
        if (fs.isGallery(child)) {
            found += ScannedDownload(child, child.name, labelFolder = null)
        } else {
            for (nested in fs.list(child)) {
                if (fs.isDirectory(nested) && fs.isGallery(nested)) {
                    found += ScannedDownload(nested, nested.name, labelFolder = child.name)
                }
            }
        }
    }
    return found
}

fun redundantDownloadDirs(
    root: Path,
    labelFolderNames: Set<String>,
    dirnameOf: (Long) -> String?,
    fs: LabelFolderFs,
): List<Path> {
    val result = mutableListOf<Path>()
    fun consider(dir: Path) {
        val name = dir.name
        val gid = name.substringBefore('-').toLongOrNull() ?: return
        if (name != dirnameOf(gid)) result += dir
    }
    for (child in fs.list(root)) {
        if (!fs.isDirectory(child)) continue
        val nestedGalleries = fs.list(child).filter { fs.isDirectory(it) && fs.isGallery(it) }
        val labelFolder = child.name in labelFolderNames || (nestedGalleries.isNotEmpty() && !fs.isGallery(child))
        if (labelFolder) {
            fs.list(child).filter { fs.isDirectory(it) }.forEach(::consider)
        } else {
            consider(child)
        }
    }
    return result
}

fun rootChildren(root: Path, fs: LabelFolderFs): List<RootChild> = fs.list(root).map { child ->
    val directory = fs.isDirectory(child)
    val nested = if (directory) fs.list(child) else emptyList()
    val names = nested.map { it.name }
    RootChild(
        name = child.name,
        directory = directory,
        gallery = directory && fs.isGallery(child),
        nestedGallery = nested.any { fs.isDirectory(it) && fs.isGallery(it) },
        emptyEnough = names.isEmpty() || names.all { it == DOWNLOAD_NOMEDIA },
    )
}

/**
 * Whether a label folder named [folder] cannot be placed directly under [root].
 *
 * This stats that one path. It does not list [root]. [rootChildren] is the full
 * inventory used by restore.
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
): LabelSyncStatus = relocateLabeledGalleries(root, galleries, toLabel, foldersEnabled, fs, ::moveInPlace, allowMediaScan)

suspend fun relocateLabeledGalleries(
    root: Path,
    galleries: List<GalleryPlacement>,
    toLabel: String?,
    foldersEnabled: Boolean,
    fs: LabelFolderFs,
    around: suspend (gid: Long?, destination: Path, body: suspend () -> Unit) -> Unit,
    allowMediaScan: Boolean? = null,
): LabelSyncStatus {
    if (!foldersEnabled) return LabelSyncStatus.Applied(0)
    val ensure = toLabel?.let(::folderNameOrNull)?.let { listOf(root / it) }.orEmpty()
    val primary = galleries.mapNotNull { placementMove(root, it, toLabel, foldersEnabled = true) }
    val fallback = galleries.mapNotNull { item ->
        if (toLabel.isNullOrBlank() || item.dirname.isEmpty()) return@mapNotNull null
        val folder = folderNameOrNull(toLabel) ?: return@mapNotNull null
        val move = PlannedMove(item.gid, root / item.dirname, root / folder / item.dirname)
        move.takeIf { it.source != it.target }
    }
    return applyPlan(
        LabelLayoutPlan(moves = (primary + fallback).distinct(), ensureDirectories = ensure),
        fs,
        around,
        allowMediaScan = allowMediaScan,
    )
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
): List<RestoreWork> = scanned.map { item ->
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
        when {
            !fs.exists(move.source) && fs.exists(move.target) -> return false
            !fs.exists(move.source) -> return false
            fs.exists(move.target) -> throw IOException("Both '${move.source}' and '${move.target}' exist")
            else -> {
                move.target.parent?.let { fs.mkdirs(it) }
                fs.move(move.source, move.target)
                moved = true
                return true
            }
        }
    } catch (cancel: CancellationException) {
        throw TransferException(moved, move, cancel)
    } catch (error: Exception) {
        throw TransferException(moved, move, error)
    }
}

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
