package com.hippo.ehviewer.download

import com.hippo.ehviewer.util.FileUtils
import okio.Path

/**
 * Download label folders.
 *
 * `DOWNLOAD_DIRNAME` stays the leaf gallery directory (`{gid}-{title}`).
 * When [labelFolders] is on and the item has a custom label, the gallery lives at
 * `downloadRoot / sanitize(label) / dirname`. The unlabeled 「默认」 / Default item stays
 * directly under the download root.
 *
 * Restore policy: a gallery found inside a label folder keeps that label. If the label
 * row was deleted, it is recreated from the sanitized folder name so the files and the
 * database agree. A folder that cannot be a label (reserved name, or it collides with a
 * gallery directory) is treated as unlabeled and the gallery is moved back to the root.
 * While label folders are off, nested galleries are moved back to the root during restore
 * so the legacy flat path still finds them; the label row is still recreated.
 */
const val DOWNLOAD_NOMEDIA = ".nomedia"

private const val SPIDER_INFO = ".ehviewer"
private const val COMIC_INFO = "ComicInfo.xml"
private val PAGE_FILE = Regex("""\d{8}\.\w{3,4}""")

fun folderNameOrNull(label: String): String? {
    if (label.isBlank()) return null
    val sanitized = try {
        FileUtils.sanitizeFilename(label)
    } catch (_: IllegalStateException) {
        return null
    }
    if (sanitized.isEmpty() || sanitized == "." || sanitized == ".." || sanitized == DOWNLOAD_NOMEDIA) return null
    return sanitized
}

fun resolveGalleryDownloadDir(root: Path, dirname: String, label: String?, labelFolders: Boolean): Path {
    if (!labelFolders || label.isNullOrBlank()) return root / dirname
    val folder = folderNameOrNull(label) ?: return root / dirname
    return root / folder / dirname
}

fun namesLookLikeGallery(names: Collection<String>): Boolean = names.any { name ->
    name == SPIDER_INFO ||
        name == COMIC_INFO ||
        PAGE_FILE.matches(name) ||
        name.endsWith(".cbz", ignoreCase = true) ||
        (name.endsWith(".zip", ignoreCase = true) && name.substringBeforeLast('.').toLongOrNull() != null)
}

/**
 * Sidecar files that identify a gallery without reading its page list.
 * Page-only directories still need one listing; [namesLookLikeGallery] covers those.
 */
fun galleryMarkerCandidates(dirname: String): List<String> {
    val gid = dirname.substringBefore('-')
    return if (gid.toLongOrNull() != null) {
        listOf(SPIDER_INFO, COMIC_INFO, "$gid.cbz", "$gid.zip")
    } else {
        listOf(SPIDER_INFO, COMIC_INFO)
    }
}

fun LabelFolderFs.hasGalleryMarker(path: Path): Boolean = galleryMarkerCandidates(path.name).any { name ->
    exists(path / name)
}

enum class RootKind { Missing, File, Gallery, Directory }

data class RootChild(
    val name: String,
    val directory: Boolean,
    val gallery: Boolean,
    val nestedGallery: Boolean,
    val emptyEnough: Boolean,
)

fun blockedFolderNames(children: List<RootChild>, labelFolders: Set<String>): Set<String> = children.mapNotNull { child ->
    if (child.name in labelFolders) return@mapNotNull null
    if (!child.directory || child.gallery) return@mapNotNull child.name
    if (child.nestedGallery || child.emptyEnough) return@mapNotNull null
    child.name
}.toSet()

sealed interface LabelNameError {
    data object Blank : LabelNameError
    data object Reserved : LabelNameError
    data object Exists : LabelNameError
    data object Invalid : LabelNameError
    data class SanitizedCollision(val folder: String) : LabelNameError
    data class GalleryCollision(val folder: String) : LabelNameError
}

/**
 * Accept or reject a new or renamed download label.
 *
 * Blank, reserved, duplicate, and sanitized-folder checks are in memory. When
 * label folders are off, nothing touches the download directory: the label is
 * only a database row. When they are on, only the candidate folder is inspected
 * via [folderBlocksLabel]. A name that does not exist is a single exists check.
 * Restore inventories the tree separately, on a background dispatcher, and does
 * not list page files when a gallery sidecar is present. Accepting a name does
 * not migrate the library.
 * A filesystem failure is treated as "not blocked" so a temporarily unreadable
 * download location can still accept a name that is otherwise valid.
 */
fun validateLabelChange(
    name: String,
    existingLabels: Collection<String>,
    reservedNames: Set<String>,
    foldersEnabled: Boolean,
    root: () -> Path,
    fs: LabelFolderFs,
    renamingFrom: String? = null,
): LabelNameError? {
    val inMemory = validateLabelName(
        name = name,
        existingLabels = existingLabels,
        reservedNames = reservedNames,
        blockedRootNames = emptySet(),
        renamingFrom = renamingFrom,
    )
    if (inMemory != null || !foldersEnabled) return inMemory
    val folder = folderNameOrNull(name) ?: return LabelNameError.Invalid
    // Renaming "Foo" to "Foo " keeps the same directory, which already exists.
    if (renamingFrom != null && folderNameOrNull(renamingFrom) == folder) return null
    val blocked = runCatching { folderBlocksLabel(root(), folder, fs) }.getOrDefault(false)
    return if (blocked) LabelNameError.GalleryCollision(folder) else null
}

fun validateLabelName(
    name: String,
    existingLabels: Collection<String>,
    reservedNames: Set<String>,
    blockedRootNames: Set<String>,
    renamingFrom: String? = null,
): LabelNameError? {
    if (name.isBlank()) return LabelNameError.Blank
    if (name in reservedNames) return LabelNameError.Reserved
    val others = existingLabels.filter { it != renamingFrom }
    if (name in others) return LabelNameError.Exists
    val folder = folderNameOrNull(name) ?: return LabelNameError.Invalid
    val reservedFolders = reservedNames.mapNotNull(::folderNameOrNull).toSet()
    if (folder in reservedNames || folder in reservedFolders) return LabelNameError.Reserved
    val otherFolders = others.mapNotNull(::folderNameOrNull)
    if (folder in otherFolders) return LabelNameError.SanitizedCollision(folder)
    if (renamingFrom != null && folderNameOrNull(renamingFrom) == folder) return null
    if (folder in blockedRootNames) return LabelNameError.GalleryCollision(folder)
    return null
}

data class GalleryPlacement(val gid: Long, val dirname: String, val label: String?)

data class PlannedMove(val gid: Long, val source: Path, val target: Path)

data class LabelFolderConflict(val labels: List<String>, val folder: String, val clashesWithGallery: Boolean)

data class LabelLayoutPlan(
    val conflict: LabelFolderConflict? = null,
    val moves: List<PlannedMove> = emptyList(),
    val ensureDirectories: List<Path> = emptyList(),
    val deleteDirectories: List<Path> = emptyList(),
)

fun planEnable(
    root: Path,
    placements: List<GalleryPlacement>,
    labels: Collection<String>,
    classify: (Path) -> RootKind,
): LabelLayoutPlan {
    val names = (labels + placements.mapNotNull { it.label?.takeIf(String::isNotBlank) }).distinct()
    val folders = LinkedHashMap<String, String>()
    for (label in names) {
        val folder = folderNameOrNull(label) ?: return LabelLayoutPlan(
            conflict = LabelFolderConflict(listOf(label), label, clashesWithGallery = false),
        )
        folders[label] = folder
    }
    val duplicate = folders.entries.groupBy { it.value }.entries.firstOrNull { it.value.size > 1 }
    if (duplicate != null) {
        return LabelLayoutPlan(
            conflict = LabelFolderConflict(duplicate.value.map { it.key }, duplicate.key, clashesWithGallery = false),
        )
    }
    for ((label, folder) in folders) {
        val path = root / folder
        val kind = classify(path)
        val occupiesGallery = kind == RootKind.Gallery || kind == RootKind.File || placements.any { it.dirname == folder }
        if (occupiesGallery) {
            return LabelLayoutPlan(conflict = LabelFolderConflict(listOf(label), folder, clashesWithGallery = true))
        }
    }
    // Files are still in the legacy flat layout. Move each labeled gallery from the download root
    // into its label folder. Items already in that folder are a no-op at transfer time.
    val moves = placements.mapNotNull { item ->
        val label = item.label?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val folder = folders[label] ?: return@mapNotNull null
        val flat = root / item.dirname
        val nested = root / folder / item.dirname
        if (item.dirname.isEmpty() || flat == nested) return@mapNotNull null
        PlannedMove(item.gid, flat, nested)
    }
    return LabelLayoutPlan(moves = moves, ensureDirectories = folders.values.distinct().map { root / it })
}

fun planDisable(root: Path, placements: List<GalleryPlacement>, labels: Collection<String>): LabelLayoutPlan {
    val names = (labels + placements.mapNotNull { it.label?.takeIf(String::isNotBlank) }).distinct()
    val moves = placements.mapNotNull { item ->
        val label = item.label?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val folder = folderNameOrNull(label) ?: return@mapNotNull null
        val nested = root / folder / item.dirname
        val flat = root / item.dirname
        if (nested == flat) return@mapNotNull null
        PlannedMove(item.gid, nested, flat)
    }
    val deleteDirectories = names.mapNotNull { folderNameOrNull(it)?.let { folder -> root / folder } }
    return LabelLayoutPlan(moves = moves, deleteDirectories = deleteDirectories)
}

fun placementMove(root: Path, item: GalleryPlacement, toLabel: String?, foldersEnabled: Boolean): PlannedMove? {
    if (!foldersEnabled || item.dirname.isEmpty()) return null
    val source = resolveGalleryDownloadDir(root, item.dirname, item.label, true)
    val target = resolveGalleryDownloadDir(root, item.dirname, toLabel, true)
    if (source == target) return null
    return PlannedMove(item.gid, source, target)
}

data class RestoreDecision(val label: String?, val recreateLabel: Boolean, val moveToRoot: Boolean)

fun decideRestore(
    labelFolder: String?,
    foldersEnabled: Boolean,
    existingLabels: Collection<String>,
    reservedNames: Set<String>,
    blockedRootNames: Set<String>,
): RestoreDecision {
    if (labelFolder == null) return RestoreDecision(label = null, recreateLabel = false, moveToRoot = false)
    val match = existingLabels.firstOrNull { folderNameOrNull(it) == labelFolder }
    if (match != null) {
        return RestoreDecision(label = match, recreateLabel = false, moveToRoot = !foldersEnabled)
    }
    val rejection = validateLabelName(
        name = labelFolder,
        existingLabels = existingLabels,
        reservedNames = reservedNames,
        blockedRootNames = blockedRootNames,
    )
    if (rejection == null) {
        return RestoreDecision(label = labelFolder, recreateLabel = true, moveToRoot = !foldersEnabled)
    }
    return RestoreDecision(label = null, recreateLabel = false, moveToRoot = true)
}

fun libraryRelativeName(path: Path, root: Path): String {
    val parent = path.parent
    return if (parent == null || parent == root) path.name else "${parent.name}/${path.name}"
}
