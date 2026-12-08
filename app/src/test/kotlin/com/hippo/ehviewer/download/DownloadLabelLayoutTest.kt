package com.hippo.ehviewer.download

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.runBlocking
import okio.Path
import okio.Path.Companion.toOkioPath
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloadLabelLayoutTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun resolvesLeafDirnameUnderLabelFolderOnlyWhenEnabled() {
        val root = folder.root.toOkioPath()
        val dirname = "42-My Title"
        assertEquals(root / dirname, resolveGalleryDownloadDir(root, dirname, "Finished", labelFolders = false))
        assertEquals(root / dirname, resolveGalleryDownloadDir(root, dirname, null, labelFolders = true))
        assertEquals(root / dirname, resolveGalleryDownloadDir(root, dirname, "", labelFolders = true))
        val nested = resolveGalleryDownloadDir(root, dirname, "已读/完", labelFolders = true)
        assertEquals(dirname, nested.name)
        assertEquals("已读_完", nested.parent?.name)
        assertEquals(root, nested.parent?.parent)
    }

    @Test
    fun rejectsReservedBlankAndSanitizedCollisions() {
        val reserved = setOf("Default", "默认")
        assertEquals(LabelNameError.Blank, validateLabelName("  ", emptyList(), reserved, emptySet()))
        assertEquals(LabelNameError.Reserved, validateLabelName("默认", emptyList(), reserved, emptySet()))
        assertEquals(LabelNameError.Reserved, validateLabelName("Default", emptyList(), reserved, emptySet()))
        assertEquals(LabelNameError.Invalid, validateLabelName(".", emptyList(), reserved, emptySet()))
        assertEquals(LabelNameError.Invalid, validateLabelName(".nomedia", emptyList(), reserved, emptySet()))
        assertEquals(
            LabelNameError.SanitizedCollision("A_B"),
            validateLabelName("A/B", listOf("A_B"), reserved, emptySet()),
        )
        assertEquals(
            LabelNameError.GalleryCollision("12-title"),
            validateLabelName("12-title", emptyList(), reserved, setOf("12-title")),
        )
        assertNull(validateLabelName("Finished", listOf("Other"), reserved, emptySet()))
        assertNull(validateLabelName("Foo ", listOf("Foo"), reserved, setOf("Foo"), renamingFrom = "Foo"))
    }

    @Test
    fun enablingMovesLabeledGalleriesAndLeavesDefaultAtRoot() = runBlocking {
        val fs = hostFs()
        val root = fs.root
        fs.gallery(root / "1-one")
        fs.gallery(root / "2-two")
        fs.file(root / "2-two" / "00000001.jpg")
        val placements = listOf(
            GalleryPlacement(1, "1-one", null),
            GalleryPlacement(2, "2-two", "Read"),
        )
        val status = applyPlan(planEnable(root, placements, listOf("Read")) { fs.kind(it) }, fs, allowMediaScan = false)
        assertTrue(status is LabelSyncStatus.Applied)
        assertEquals(1, (status as LabelSyncStatus.Applied).moved)
        assertTrue(fs.isGallery(root / "1-one"))
        assertTrue(fs.isGallery(root / "Read" / "2-two"))
        assertTrue(fs.exists(root / "Read" / "2-two" / "00000001.jpg"))
        assertTrue(fs.exists(root / "Read" / DOWNLOAD_NOMEDIA))
        assertFalse(fs.exists(root / "2-two"))
    }

    @Test
    fun disablingMovesGalleriesBackAndRemovesEmptyLabelFolder() = runBlocking {
        val fs = hostFs()
        val root = fs.root
        fs.gallery(root / "Read" / "2-two")
        val placements = listOf(GalleryPlacement(2, "2-two", "Read"))
        val status = applyPlan(planDisable(root, placements, listOf("Read")), fs)
        assertEquals(LabelSyncStatus.Applied(1), status)
        assertTrue(fs.isGallery(root / "2-two"))
        assertFalse(fs.exists(root / "Read"))
    }

    @Test
    fun failedMoveRollsBackAndKeepsThePreviousLayout() = runBlocking {
        val fs = hostFs()
        val root = fs.root
        fs.gallery(root / "2-two")
        fs.gallery(root / "3-three")
        val placements = listOf(
            GalleryPlacement(2, "2-two", "Read"),
            GalleryPlacement(3, "3-three", "Read"),
        )
        val flaky = object : LabelFolderFs by fs {
            var moves = 0
            override fun move(source: Path, target: Path) {
                if (++moves == 2) error("disk full")
                fs.move(source, target)
            }
        }
        val status = applyPlan(planEnable(root, placements, listOf("Read")) { fs.kind(it) }, flaky)
        assertTrue(status is LabelSyncStatus.Failed)
        assertFalse((status as LabelSyncStatus.Failed).rollbackFailed)
        assertTrue(fs.isGallery(root / "2-two"))
        assertTrue(fs.isGallery(root / "3-three"))
        assertFalse(fs.isGallery(root / "Read" / "2-two"))
    }

    @Test
    fun relabelFallsBackToTheRootCopyWithoutLettingAnEmptyTargetBlockIt() = runBlocking {
        val fs = hostFs()
        val root = fs.root
        fs.gallery(root / "8-book")
        var pauses = 0
        val around: suspend (Long?, Path, suspend () -> Unit) -> Unit = { gid, destination, body ->
            pauses += if (gid == null) 0 else 1
            body()
            if (!fs.exists(destination)) fs.mkdirs(destination)
        }
        val status = relocateLabeledGalleries(
            root = root,
            galleries = listOf(GalleryPlacement(8, "8-book", "Read")),
            toLabel = "Done",
            foldersEnabled = true,
            fs = fs,
            around = around,
        )
        assertTrue(status is LabelSyncStatus.Applied)
        assertEquals(1, pauses)
        assertTrue(fs.isGallery(root / "Done" / "8-book"))
        assertFalse(fs.exists(root / "8-book"))
    }

    @Test
    fun relabelWithFoldersOffLeavesTheDownloadWhereItIs() = runBlocking {
        val fs = hostFs()
        val root = fs.root
        fs.gallery(root / "8-book")
        val status = relocateLabeledGalleries(
            root,
            listOf(GalleryPlacement(8, "8-book", null)),
            "Done",
            foldersEnabled = false,
            fs,
        )
        assertEquals(LabelSyncStatus.Applied(0), status)
        assertTrue(fs.isGallery(root / "8-book"))
        assertFalse(fs.exists(root / "Done"))
    }

    @Test
    fun relabelFindsADownloadStoredUnderADifferentLabel() = runBlocking {
        val fs = hostFs()
        val root = fs.root
        fs.gallery(root / "Old" / "8-book")
        fs.file(root / "Old" / "8-book" / "00000001.jpg", "page")
        val status = relocateLabeledGalleries(
            root = root,
            galleries = listOf(GalleryPlacement(8, "8-book", null)),
            toLabel = "New",
            foldersEnabled = true,
            fs = fs,
            knownLabels = listOf("Old", "New"),
        )
        assertTrue(status is LabelSyncStatus.Applied)
        assertEquals("page", fs.read(root / "New" / "8-book" / "00000001.jpg"))
        assertFalse(fs.exists(root / "Old" / "8-book"))
        assertFalse(fs.exists(root / "8-book"))
    }

    @Test
    fun relabelReplacesALeftoverTargetAndRefusesOneWithExtraFiles() = runBlocking {
        val fs = hostFs()
        val root = fs.root
        fs.gallery(root / "8-book")
        fs.file(root / "8-book" / "00000001.jpg", "page")
        fs.mkdirs(root / "Done" / "8-book")
        fs.writeEmpty(root / "Done" / "8-book" / DOWNLOAD_NOMEDIA)
        val vacant = relocateLabeledGalleries(root, listOf(GalleryPlacement(8, "8-book", null)), "Done", true, fs)
        assertTrue(vacant is LabelSyncStatus.Applied)
        assertEquals("page", fs.read(root / "Done" / "8-book" / "00000001.jpg"))
        assertFalse(fs.exists(root / "8-book"))

        fs.gallery(root / "9-book")
        fs.file(root / "9-book" / "00000001.jpg", "full")
        fs.gallery(root / "Later" / "9-book")
        val duplicate = relocateLabeledGalleries(root, listOf(GalleryPlacement(9, "9-book", null)), "Later", true, fs)
        assertTrue(duplicate is LabelSyncStatus.Applied)
        assertEquals("full", fs.read(root / "Later" / "9-book" / "00000001.jpg"))
        assertFalse(fs.exists(root / "9-book"))

        fs.gallery(root / "10-book")
        fs.gallery(root / "Keep" / "10-book")
        fs.file(root / "Keep" / "10-book" / "note.txt", "keep")
        val blocked = relocateLabeledGalleries(root, listOf(GalleryPlacement(10, "10-book", null)), "Keep", true, fs)
        assertTrue(blocked is LabelSyncStatus.Failed)
        assertFalse((blocked as LabelSyncStatus.Failed).rollbackFailed)
        assertTrue(fs.isGallery(root / "10-book"))
        assertEquals("keep", fs.read(root / "Keep" / "10-book" / "note.txt"))
    }

    @Test
    fun renameDeleteAndRelabelMoveGalleryDirectories() = runBlocking {
        val fs = hostFs()
        val root = fs.root
        fs.gallery(root / "Read" / "8-book")
        val galleries = listOf(GalleryPlacement(8, "8-book", "Read"))
        assertTrue(renameLabeledGalleries(root, "Read", "Done", galleries, true, fs) is LabelSyncStatus.Applied)
        assertTrue(fs.isGallery(root / "Done" / "8-book"))
        assertFalse(fs.exists(root / "Read"))

        assertTrue(
            relocateLabeledGalleries(root, listOf(GalleryPlacement(8, "8-book", "Done")), null, true, fs) is LabelSyncStatus.Applied,
        )
        assertTrue(fs.isGallery(root / "8-book"))

        fs.gallery(root / "Done" / "9-other")
        assertTrue(dissolveLabelFolder(root, "Done", listOf(GalleryPlacement(9, "9-other", "Done")), fs) is LabelSyncStatus.Applied)
        assertTrue(fs.isGallery(root / "9-other"))
        assertFalse(fs.exists(root / "Done"))
    }

    @Test
    fun scanAndCleanupSeeNestedGalleriesButNotLabelFolders() = runBlocking {
        val fs = hostFs()
        val root = fs.root
        fs.gallery(root / "1-flat")
        fs.gallery(root / "Read" / "2-nested")
        fs.gallery(root / "Read" / "99-orphan")
        fs.mkdirs(root / "12-stray")
        val scanned = scanDownloads(root, fs)
        assertEquals(setOf("1-flat", "2-nested", "99-orphan"), scanned.map { it.dirname }.toSet())
        assertEquals(setOf(null, "Read"), scanned.map { it.labelFolder }.toSet())
        assertTrue(scanned.none { it.dirname == "Read" || it.dirname == "12-stray" })

        val redundant = redundantDownloadDirs(root, labelFolderNames = setOf("Read"), dirnameOf = { gid ->
            when (gid) {
                1L -> "1-flat"
                2L -> "2-nested"
                else -> null
            }
        }, fs)
        assertEquals(setOf("99-orphan", "12-stray"), redundant.map { it.name }.toSet())
        assertTrue(redundant.none { it.name == "Read" })
    }

    @Test
    fun restoreRecreatesDeletedLabelAndFlattensWhenFoldersAreOff() {
        val fs = hostFs()
        val root = fs.root
        fs.gallery(root / "Read" / "4-book")
        fs.gallery(root / "7-loose")
        val scanned = scanDownloads(root, fs)
        val on = prepareRestoreFiles(root, scanned, foldersEnabled = true, existingLabels = emptyList(), reservedNames = setOf("默认"), blockedRootNames = emptySet(), fs)
        val recreated = on.single { it.dirname == "4-book" }
        assertEquals("Read", recreated.label)
        assertTrue(recreated.recreateLabel)
        assertFalse(recreated.failed)
        assertEquals(root / "Read" / "4-book", recreated.directory)
        assertEquals(RestoreDecision(null, false, false), decideRestore(null, true, emptyList(), setOf("默认"), emptySet()))

        fs.gallery(root / "默认" / "5-hidden")
        val reserved = prepareRestoreFiles(
            root,
            scanDownloads(root, fs),
            foldersEnabled = true,
            existingLabels = emptyList(),
            reservedNames = setOf("默认"),
            blockedRootNames = emptySet(),
            fs,
        ).single { it.dirname == "5-hidden" }
        assertNull(reserved.label)
        assertFalse(reserved.recreateLabel)
        assertTrue(fs.isGallery(root / "5-hidden"))

        fs.gallery(root / "Later" / "6-later")
        val off = prepareRestoreFiles(
            root,
            scanDownloads(root, fs).filter { it.dirname == "6-later" },
            foldersEnabled = false,
            existingLabels = emptyList(),
            reservedNames = setOf("默认"),
            blockedRootNames = emptySet(),
            fs,
        ).single()
        assertEquals("Later", off.label)
        assertTrue(off.recreateLabel)
        assertTrue(fs.isGallery(root / "6-later"))
    }

    @Test
    fun nomediaIsWrittenAndRemovedForADirectory() {
        val fs = hostFs()
        val dir = fs.root / "Read"
        fs.mkdirs(dir)
        applyNoMedia(dir, allowMediaScan = false, fs)
        assertTrue(fs.exists(dir / DOWNLOAD_NOMEDIA))
        applyNoMedia(dir, allowMediaScan = true, fs)
        assertFalse(fs.exists(dir / DOWNLOAD_NOMEDIA))
    }

    @Test
    fun candidateFolderCheckMatchesRootInventory() {
        val fs = hostFs()
        val root = fs.root
        fs.gallery(root / "12-title")
        fs.file(root / "notes")
        fs.mkdirs(root / "Empty")
        fs.mkdirs(root / "Quiet")
        fs.writeEmpty(root / "Quiet" / DOWNLOAD_NOMEDIA)
        fs.gallery(root / "Read" / "1-book")
        fs.file(root / "Messy" / "readme.txt")
        fs.mkdirs(root / "Kept")
        fs.writeEmpty(root / "Kept" / DOWNLOAD_NOMEDIA)
        fs.gallery(root / "Kept" / "2-book")
        val blocked = blockedFolderNames(rootChildren(root, fs), emptySet())
        for (name in listOf("12-title", "notes", "Empty", "Quiet", "Read", "Messy", "Kept", "Missing")) {
            assertEquals("$name is blocked", name in blocked, folderBlocksLabel(root, name, fs))
        }
    }

    @Test
    fun newAndRenamedLabelsDoNotInventoryALargeDownloadTree() {
        val fs = FakeFs(rootChildCount = 5_000)
        val reserved = setOf("默认", "Default")

        fun accept(
            name: String,
            foldersEnabled: Boolean,
            existing: List<String> = emptyList(),
            renamingFrom: String? = null,
        ): Pair<LabelNameError?, Int> {
            fs.reset()
            var rootReads = 0
            val error = validateLabelChange(
                name = name,
                existingLabels = existing,
                reservedNames = reserved,
                foldersEnabled = foldersEnabled,
                root = {
                    rootReads += 1
                    fs.root
                },
                fs = fs,
                renamingFrom = renamingFrom,
            )
            assertFalse(fs.walkedRoot)
            assertTrue(fs.touches.size <= 32)
            assertTrue(fs.touches.none { it.op == "mkdirs" || it.op == "move" || it.op == "delete" || it.op == "writeEmpty" })
            return error to rootReads
        }

        val off = accept("item-1234", foldersEnabled = false)
        assertNull(off.first)
        assertEquals(0, off.second)
        assertTrue(fs.touches.isEmpty())

        val fresh = accept("Fresh", foldersEnabled = true)
        assertNull(fresh.first)
        assertEquals(1, fresh.second)
        assertEquals(listOf("exists"), fs.touches.map { it.op })
        assertEquals(fs.root / "Fresh", fs.touches.single().path)

        val gallery = accept("item-1234", foldersEnabled = true)
        assertEquals(LabelNameError.GalleryCollision("item-1234"), gallery.first)
        assertEquals(1, gallery.second)
        assertTrue(fs.touches.size <= 8)
        assertTrue(fs.touches.all { it.path == fs.root / "item-1234" || it.path.parent == fs.root / "item-1234" })

        val file = accept("notes", foldersEnabled = true)
        assertEquals(LabelNameError.GalleryCollision("notes"), file.first)
        assertTrue(fs.touches.none { it.op == "list" })

        val empty = accept("Empty", foldersEnabled = true)
        assertNull(empty.first)
        val quiet = accept("Quiet", foldersEnabled = true)
        assertNull(quiet.first)
        val nested = accept("Read", foldersEnabled = true)
        assertNull(nested.first)
        val messy = accept("Messy", foldersEnabled = true)
        assertEquals(LabelNameError.GalleryCollision("Messy"), messy.first)
        assertTrue(fs.touches.all { it.path == fs.root / "Messy" || it.path.parent == fs.root / "Messy" })

        val sameFolder = accept("Keep ", foldersEnabled = true, existing = listOf("Keep"), renamingFrom = "Keep")
        assertNull(sameFolder.first)
        assertEquals(0, sameFolder.second)
        assertTrue(fs.touches.isEmpty())

        val renamed = accept("Next", foldersEnabled = true, existing = listOf("Keep"), renamingFrom = "Keep")
        assertNull(renamed.first)
        assertEquals(listOf("exists"), fs.touches.map { it.op })
        assertEquals(fs.root / "Next", fs.touches.single().path)

        assertEquals(LabelNameError.Blank, accept("  ", foldersEnabled = true).first)
        assertTrue(fs.touches.isEmpty())
        assertEquals(LabelNameError.Reserved, accept("默认", foldersEnabled = true).first)
        assertTrue(fs.touches.isEmpty())
        assertEquals(LabelNameError.Exists, accept("Read", foldersEnabled = true, existing = listOf("Read")).first)
        assertTrue(fs.touches.isEmpty())
        assertEquals(
            LabelNameError.SanitizedCollision("A_B"),
            accept("A/B", foldersEnabled = true, existing = listOf("A_B")).first,
        )
        assertTrue(fs.touches.isEmpty())

        fs.failExists = true
        val unreadable = accept("Fresh", foldersEnabled = true)
        assertNull(unreadable.first)
        assertFalse(fs.walkedRoot)
        assertTrue(fs.touches.none { it.op == "list" || it.op == "mkdirs" || it.op == "move" })
    }

    @Test
    fun enableConflictsWhenLabelFolderMatchesAGalleryDirectory() = runBlocking {
        val fs = hostFs()
        val root = fs.root
        fs.gallery(root / "Read")
        val status = applyPlan(
            planEnable(root, listOf(GalleryPlacement(1, "Read", null)), listOf("Read")) { fs.kind(it) },
            fs,
        )
        assertTrue(status is LabelSyncStatus.Conflict)
        assertTrue((status as LabelSyncStatus.Conflict).conflict.clashesWithGallery)
        assertTrue(fs.isGallery(root / "Read"))
    }

    private fun hostFs() = HostFolderFs(folder.newFolder("downloads"))

    private class HostFolderFs(val directory: File) : LabelFolderFs {
        val root = directory.toOkioPath()

        override fun exists(path: Path) = asFile(path).exists()

        override fun isDirectory(path: Path) = asFile(path).isDirectory

        override fun list(path: Path) = asFile(path).listFiles()?.map { it.toOkioPath() }.orEmpty()

        override fun mkdirs(path: Path) {
            asFile(path).mkdirs()
        }

        override fun move(source: Path, target: Path) {
            asFile(target).parentFile?.mkdirs()
            Files.move(asFile(source).toPath(), asFile(target).toPath(), StandardCopyOption.REPLACE_EXISTING)
        }

        override fun delete(path: Path) {
            asFile(path).deleteRecursively()
        }

        override fun writeEmpty(path: Path) {
            asFile(path).parentFile?.mkdirs()
            check(asFile(path).createNewFile() || asFile(path).isFile)
        }

        override fun isGallery(path: Path): Boolean {
            if (!isDirectory(path)) return false
            return namesLookLikeGallery(list(path).map { it.name })
        }

        fun kind(path: Path): RootKind = when {
            !exists(path) -> RootKind.Missing
            !isDirectory(path) -> RootKind.File
            isGallery(path) -> RootKind.Gallery
            else -> RootKind.Directory
        }

        fun gallery(path: Path) {
            mkdirs(path)
            asFile(path / ".ehviewer").writeText("pages 1")
        }

        fun file(path: Path, text: String = "x") {
            asFile(path).parentFile?.mkdirs()
            asFile(path).writeText(text)
        }

        fun read(path: Path) = asFile(path).readText()

        private fun asFile(path: Path) = File(path.toString())
    }

    /**
     * Download root with [rootChildCount] gallery directories named `item-0` … plus a few
     * explicit entries. Listing the root throws, so a full-tree validator cannot pass.
     */
    private class FakeFs(private val rootChildCount: Int) : LabelFolderFs {
        val root = "/downloads".toPath()
        val touches = mutableListOf<Touch>()
        var walkedRoot = false
        var failExists = false

        data class Touch(val op: String, val path: Path)

        private sealed interface Node {
            data object File : Node
            data class Dir(val entries: Map<String, Node>) : Node
        }

        private val gallery = Node.Dir(mapOf(".ehviewer" to Node.File, "00000001.jpg" to Node.File))
        private val explicit = mapOf(
            "notes" to Node.File,
            "Empty" to Node.Dir(emptyMap()),
            "Quiet" to Node.Dir(mapOf(DOWNLOAD_NOMEDIA to Node.File)),
            "Read" to Node.Dir(mapOf("1-book" to gallery)),
            "Messy" to Node.Dir(mapOf("readme.txt" to Node.File)),
            "Keep" to gallery,
        )

        fun reset() {
            touches.clear()
            walkedRoot = false
        }

        private fun note(op: String, path: Path) {
            touches += Touch(op, path)
            check(touches.size <= 32) {
                "validation made ${touches.size} filesystem calls; a $rootChildCount-child library must not be walked"
            }
        }

        private fun direct(name: String): Node? {
            explicit[name]?.let { return it }
            val index = name.removePrefix("item-").toIntOrNull() ?: return null
            return if (name.startsWith("item-") && index in 0 until rootChildCount) gallery else null
        }

        private fun node(path: Path): Node? {
            if (path.parent == root) return direct(path.name)
            val parent = node(path.parent ?: return null) as? Node.Dir ?: return null
            return parent.entries[path.name]
        }

        override fun exists(path: Path): Boolean {
            note("exists", path)
            if (failExists) throw IOException("unreadable download location")
            return node(path) != null
        }

        override fun isDirectory(path: Path): Boolean {
            note("isDirectory", path)
            return node(path) is Node.Dir
        }

        override fun list(path: Path): List<Path> {
            note("list", path)
            if (path == root) {
                walkedRoot = true
                error("refusing to list $rootChildCount children of the download root")
            }
            val dir = node(path) as? Node.Dir ?: return emptyList()
            return dir.entries.keys.map { path / it }
        }

        override fun isGallery(path: Path): Boolean {
            note("isGallery", path)
            val dir = node(path) as? Node.Dir ?: return false
            return namesLookLikeGallery(dir.entries.keys)
        }

        override fun mkdirs(path: Path) {
            note("mkdirs", path)
        }

        override fun move(source: Path, target: Path) {
            note("move", source)
        }

        override fun delete(path: Path) {
            note("delete", path)
        }

        override fun writeEmpty(path: Path) {
            note("writeEmpty", path)
        }
    }
}
