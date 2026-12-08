package com.ehviewer.core.files

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Int64Ref
import android.system.Os
import android.webkit.MimeTypeMap
import androidx.core.database.getLongOrNull
import kotlinx.io.asSink
import kotlinx.io.asSource
import okio.FileHandle
import okio.FileMetadata
import okio.FileNotFoundException
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Sink
import okio.Source

class AndroidFileSystem(context: Context) : FileSystem() {
    private val contentResolver = context.contentResolver
    private val physicalFileSystem = SYSTEM

    override fun appendingSink(file: Path, mustExist: Boolean): Sink {
        TODO("Not yet implemented")
    }

    override fun atomicMove(source: Path, target: Path) {
        if (source.isPhysicalFile()) {
            return physicalFileSystem.atomicMove(source, target)
        }

        source.runCatching {
            DocumentsContract.renameDocument(contentResolver, toUri(), target.name)
        }.onFailure {
            // ExternalStorageProvider always throw exception when renameDocument on API 28
            // https://android.googlesource.com/platform/frameworks/base/+/7bf90408e36613a84dc2a665905fde2c83cfa797
            if (Build.VERSION.SDK_INT != Build.VERSION_CODES.P) {
                throw FileNotFoundException("Failed to move $source to $target")
            }
        }
    }

    override fun canonicalize(path: Path): Path {
        TODO("Not yet implemented")
    }

    override fun copy(source: Path, target: Path) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && copyWithSendfile(source, target)) return
        // sendfile and a single transferTo both stop early on some provider descriptors
        // and report success. A gallery move would then delete the only complete copy.
        copyWithStreams(source, target)
    }

    private fun copyWithSendfile(source: Path, target: Path): Boolean {
        try {
            source.openFileDescriptor("r").use { src ->
                val size = Os.fstat(src.fileDescriptor).st_size
                // A content descriptor can report st_size 0 for a file that has bytes.
                // Treating that as a finished copy would delete the only complete source.
                if (size <= 0) return false
                target.openFileDescriptor("wt").use { dst ->
                    val copied = Os.sendfile(dst.fileDescriptor, src.fileDescriptor, Int64Ref(0), size)
                    return copied == size
                }
            }
        } catch (_: ErrnoException) {
            return false
        } catch (_: IOException) {
            return false
        }
    }

    private fun copyWithStreams(source: Path, target: Path) {
        source.inputStream().use { input ->
            target.outputStream().use { output ->
                val buffer = ByteArray(STREAM_COPY_BUFFER)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) throw IOException("Copy made no progress: $source")
                    output.write(buffer, 0, count)
                }
                output.flush()
            }
        }
    }

    override fun createDirectory(dir: Path, mustCreate: Boolean) {
        if (dir.isPhysicalFile()) {
            return physicalFileSystem.createDirectory(dir, mustCreate)
        }

        val alreadyExist = metadataOrNull(dir)?.isDirectory == true
        if (alreadyExist) {
            if (mustCreate) {
                throw IOException("$dir already exist")
            } else {
                return
            }
        }

        val created = dir.parent?.runCatching {
            DocumentsContract.createDocument(contentResolver, toUri(), Document.MIME_TYPE_DIR, dir.name)
        }?.getOrNull()
        // A provider can report the directory as missing and then reject create because it
        // already exists. Recheck before failing the label move that needed this parent.
        if (created == null && metadataOrNull(dir)?.isDirectory != true) {
            throw IOException("Failed to create directory: $dir")
        }
    }

    override fun createSymlink(source: Path, target: Path) {
        TODO("Not yet implemented")
    }

    override fun delete(path: Path, mustExist: Boolean) {
        if (path.isPhysicalFile()) {
            return physicalFileSystem.delete(path, mustExist)
        }

        val metadata = metadataOrNull(path)

        if (metadata != null) {
            var uri = path.toUri()
            if (uri.isCifsDocument() && metadata.isDirectory) {
                uri = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getDocumentId(uri) + '/')
            }

            val deleted = runCatching {
                DocumentsContract.deleteDocument(contentResolver, uri)
            }.getOrDefault(false)
            if (!deleted) {
                throw IOException("Failed to delete $path")
            }
        } else if (mustExist) {
            throw FileNotFoundException("$path does not exist")
        }
    }

    override fun deleteRecursively(fileOrDirectory: Path, mustExist: Boolean) {
        if (fileOrDirectory.isPhysicalFile()) {
            if (metadataOrNull(fileOrDirectory)?.isDirectory == true) {
                physicalFileSystem.deleteRecursively(fileOrDirectory, mustExist)
            } else {
                physicalFileSystem.delete(fileOrDirectory, mustExist)
            }
        } else {
            deleteSafTree(fileOrDirectory, mustExist)
        }
    }

    /**
     * Some providers refuse to delete a non-empty directory in one call. Remove
     * the children first so a copied gallery can be deleted after a cross-folder move.
     */
    private fun deleteSafTree(path: Path, mustExist: Boolean) {
        if (metadataOrNull(path) == null) {
            if (mustExist) throw FileNotFoundException("$path does not exist")
            return
        }
        if (deleteDocument(path)) return
        listOrNull(path)?.forEach { child -> deleteSafTree(child, mustExist = false) }
        if (!deleteDocument(path)) throw IOException("Failed to delete $path")
    }

    private fun deleteDocument(path: Path): Boolean {
        var uri = path.toUri()
        if (uri.isCifsDocument() && metadataOrNull(path)?.isDirectory == true) {
            uri = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getDocumentId(uri) + '/')
        }
        return runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }.getOrDefault(false)
    }

    override fun list(dir: Path): List<Path> = list(dir, throwOnFailure = true)
        ?: throw FileNotFoundException("Failed to list $dir")

    override fun listOrNull(dir: Path): List<Path>? = list(dir, throwOnFailure = false)

    private fun list(dir: Path, throwOnFailure: Boolean): List<Path>? {
        if (dir.isPhysicalFile()) {
            return if (throwOnFailure) {
                physicalFileSystem.list(dir)
            } else {
                physicalFileSystem.listOrNull(dir)
            }
        }

        return runCatching {
            val uri = dir.toUri()
            var documentId = DocumentsContract.getDocumentId(uri)
            if (uri.isCifsDocument()) {
                documentId += '/'
            }
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(uri, documentId)

            contentResolver.query(childrenUri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                List(c.count) {
                    c.moveToNext()
                    val displayName = c.getString(0)
                    dir / displayName
                }
            }
        }.getOrElse { if (throwOnFailure) throw FileNotFoundException("Failed to list $dir") else null }
    }

    override fun metadataOrNull(path: Path): FileMetadata? {
        if (path.isPhysicalFile()) {
            return physicalFileSystem.metadataOrNull(path)
        }

        return runCatching {
            val uri = path.toUri()
            val isMediaUri = uri.authority == MediaStore.AUTHORITY
            val projection = if (isMediaUri) {
                arrayOf(MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DATE_MODIFIED)
            } else {
                arrayOf(Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED)
            }

            contentResolver.query(uri, projection, null, null, null)?.use { c ->
                if (!c.moveToNext()) return null

                val mimeType = c.getString(0)
                val lastModified = c.getLongOrNull(1)?.let { if (isMediaUri) it * 1000 else it }
                val isDirectory = mimeType == Document.MIME_TYPE_DIR

                FileMetadata(
                    isRegularFile = !isDirectory,
                    isDirectory = isDirectory,
                    lastModifiedAtMillis = lastModified,
                )
            }
        }.getOrNull()
    }

    override fun openReadOnly(file: Path): FileHandle {
        TODO("Not yet implemented")
    }

    override fun openReadWrite(file: Path, mustCreate: Boolean, mustExist: Boolean): FileHandle {
        TODO("Not yet implemented")
    }

    override fun sink(file: Path, mustCreate: Boolean): Sink {
        TODO("Not yet implemented")
    }

    override fun source(file: Path): Source {
        TODO("Not yet implemented")
    }

    fun rawSink(file: Path) = file.outputStream().asSink()

    fun rawSource(file: Path) = file.inputStream().asSource()

    fun openFileDescriptor(path: Path, mode: String, create: Boolean = true): ParcelFileDescriptor {
        if (path.isPhysicalFile()) {
            return ParcelFileDescriptor.open(path.toFile(), ParcelFileDescriptor.parseMode(mode))
        }

        return runCatching {
            val uri = if (create && 'w' in mode && !exists(path)) {
                val parent = path.parent ?: return@runCatching null
                val displayName = path.name
                val extension = displayName.substringAfterLast('.', "").ifEmpty { null }?.lowercase()
                val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
                DocumentsContract.createDocument(contentResolver, parent.toUri(), mimeType, displayName)
                    ?: return@runCatching null
            } else {
                path.toUri()
            }
            contentResolver.openFileDescriptor(uri, mode)
        }.getOrElse { failure ->
            throw FileNotFoundException("Failed to open file: $path").apply { initCause(failure) }
        } ?: throw FileNotFoundException("Failed to open file: $path")
    }

    /**
     * Move [source] to [target], including across directories.
     * [atomicMove] renames a SAF document inside its current parent and ignores [target]'s parent.
     * Cross-directory SAF moves use [DocumentsContract.moveDocument], then copy and delete if the
     * provider cannot move the document.
     */
    fun move(source: Path, target: Path) {
        if (source == target) return
        val parent = target.parent ?: throw IOException("Missing parent for $target")
        createDirectories(parent)
        if (metadataOrNull(target) != null) throw IOException("Target already exists: $target")
        if (source.isPhysicalFile()) {
            try {
                physicalFileSystem.atomicMove(source, target)
                return
            } catch (first: IOException) {
                if (metadataOrNull(source) == null && metadataOrNull(target) != null) return
                if (metadataOrNull(target) != null) throw first
            }
        } else {
            val sourceParent = source.parent ?: throw IOException("Missing parent for $source")
            if (sourceParent == parent) {
                atomicMove(source, target)
                return
            }
            val moved = runCatching {
                DocumentsContract.moveDocument(contentResolver, source.toUri(), sourceParent.toUri(), parent.toUri())
            }.getOrNull()
            if (moved != null) {
                if (source.name != target.name) {
                    val renamed = runCatching { DocumentsContract.renameDocument(contentResolver, moved, target.name) }.getOrNull()
                    if (renamed == null && Build.VERSION.SDK_INT != Build.VERSION_CODES.P) {
                        throw IOException("Moved $source into $parent but could not rename it to ${target.name}")
                    }
                }
                return
            }
        }
        // moveDocument returns null when the provider cannot rename the directory, which
        // Samsung's external storage provider does for a gallery folder. Copy, then delete
        // the source. A failed copy removes its own partial destination. A failed source
        // delete keeps the destination: it holds the bytes the source may already have lost.
        copyRecursively(source, target)
        deleteRecursively(source)
    }

    private fun copyRecursively(source: Path, target: Path) {
        val metadata = metadataOrNull(source) ?: throw IOException("Missing $source")
        try {
            if (metadata.isDirectory == true) {
                createDirectories(target)
                for (child in list(source)) copyRecursively(child, target / child.name)
            } else {
                copy(source, target)
            }
        } catch (failure: IOException) {
            runCatching { deleteRecursively(target) }
            throw failure
        }
    }

    private fun Path.inputStream() = ParcelFileDescriptor.AutoCloseInputStream(openFileDescriptor(this, "r"))

    private fun Path.outputStream() = ParcelFileDescriptor.AutoCloseOutputStream(openFileDescriptor(this, "wt"))
}

private fun Path.isPhysicalFile() = toString().startsWith('/')

private fun Uri.isCifsDocument() = authority == "com.wa2c.android.cifsdocumentsprovider.documents"

private const val STREAM_COPY_BUFFER = 64 * 1024
