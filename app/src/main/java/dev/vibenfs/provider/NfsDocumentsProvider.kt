package dev.vibenfs.provider

import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.graphics.Point
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import android.webkit.MimeTypeMap
import dev.vibenfs.R
import dev.vibenfs.data.Volume
import dev.vibenfs.mount.MountManager
import dev.vibenfs.mount.MountManager.Companion.AUTHORITY
import dev.vibenfs.mount.MountState
import dev.vibenfs.mounts
import dev.vibenfs.nfs.LostMountException
import dev.vibenfs.nfs.NfsClient
import dev.vibenfs.nfs.NfsEntry
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exposes every mounted volume as a root in the system Files app. Document ids are `volumeId:/path`. */
class NfsDocumentsProvider : DocumentsProvider() {

    private val mounts: MountManager get() = context!!.mounts

    override fun onCreate() = true

    override fun queryRoots(projection: Array<String>?) = MatrixCursor(projection ?: ROOT_COLUMNS).apply {
        val states = mounts.states.value
        mounts.volumesNow().filter { it.mounted }.forEach { v ->
            newRow().apply {
                add(Root.COLUMN_ROOT_ID, v.id)
                add(Root.COLUMN_DOCUMENT_ID, DocId(v.id, "/").toString())
                add(Root.COLUMN_TITLE, v.name)
                add(Root.COLUMN_SUMMARY, "${v.host}:${v.export}")
                add(Root.COLUMN_ICON, R.drawable.ic_root_nfs)
                add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_IS_CHILD or if (v.readOnly) 0 else Root.FLAG_SUPPORTS_CREATE)
                (states[v.id] as? MountState.Mounted)?.freeBytes?.let { add(Root.COLUMN_AVAILABLE_BYTES, it) }
            }
        }
        setNotificationUri(context!!.contentResolver, DocumentsContract.buildRootsUri(AUTHORITY))
    }

    override fun queryDocument(documentId: String, projection: Array<String>?): Cursor = io {
        awaitSave(documentId)
        val doc = DocId.parse(documentId)
        val entry = retrying(doc) { it.stat(doc.path) }.copy(name = doc.name)
        MatrixCursor(projection ?: DOC_COLUMNS).also { it.addEntry(doc, entry, volume(doc)) }
    }

    override fun queryChildDocuments(parentId: String, projection: Array<String>?, sortOrder: String?): Cursor = io {
        val parent = DocId.parse(parentId)
        MatrixCursor(projection ?: DOC_COLUMNS).apply {
            val volume = volume(parent)
            retrying(parent) { it.list(parent.path) }.forEach { addEntry(parent.child(it.name), it, volume) }
            setNotificationUri(context!!.contentResolver, DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentId))
        }
    }

    override fun isChildDocument(parentId: String, documentId: String): Boolean {
        val parent = DocId.parse(parentId)
        val doc = DocId.parse(documentId)
        return parent.volume == doc.volume && (parent.path == "/" || doc.path.startsWith(parent.path + "/"))
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor = io {
        awaitSave(documentId)
        val doc = DocId.parse(documentId)
        val nfs = client(doc)
        val pfdMode = ParcelFileDescriptor.parseMode(mode)
        // MODE_READ_WRITE includes the MODE_READ_ONLY bit, so test the write bit.
        val writes = pfdMode and ParcelFileDescriptor.MODE_WRITE_ONLY != 0
        if (writes) requireWritable(doc)
        val flags = when {
            pfdMode and ParcelFileDescriptor.MODE_READ_WRITE == ParcelFileDescriptor.MODE_READ_WRITE -> OsConstants.O_RDWR
            writes -> OsConstants.O_WRONLY
            else -> OsConstants.O_RDONLY
        }
        // A full rewrite goes to a hidden file that replaces the original only once the app closes it
        // without an error: a dropped connection or a crash mid-save never leaves half a document.
        // Links are rewritten in place: replacing one would cut it from its target or its other names.
        // "rt" only needs a read grant, so it must never truncate.
        val original = if (writes && pfdMode and ParcelFileDescriptor.MODE_TRUNCATE != 0) nfs.stat(doc.path, follow = false) else null
        val rewrite = if (original != null && original.isRegularFile && original.links == 1) {
            val hidden = doc.parent().child(".${doc.name}.vibenfs-${System.nanoTime()}")
            openTemp(nfs, hidden.path, original, flags)?.let { hidden to it }
        } else null
        val temp = rewrite?.first
        val entry = if (original == null) nfs.stat(doc.path) else null
        val fh = rewrite?.second ?: nfs.open(doc.path, flags or if (original != null) OsConstants.O_TRUNC else 0)
        // One thread per open file so parallel reads (e.g. video + thumbnailer) don't queue behind each other.
        val thread = HandlerThread("nfs-io").apply { start() }
        val saved = temp?.let { CountDownLatch(1).also { saving[documentId] = it } }
        fun finish(failed: Boolean) {
            if (temp == null) return
            // The connection may have been replaced meanwhile (network change, stale root): retry on the current one.
            fun settle(on: NfsClient) = if (failed) on.delete(temp.path, false) else on.rename(temp.path, doc.path)
            runCatching { settle(nfs) }
                .recoverCatching { settle(client(doc)) }
                .onFailure { Log.w("VibeNFS", "saving ${doc.path} via ${temp.name} failed", it) }
            saving.remove(documentId, saved)
            saved?.countDown()
        }
        val reader = BlockReader(nfs, fh, entry?.size ?: 0L, reopen = if (writes) null else ({
            // A file being read outlives its connection, unless its content is no longer the same.
            retrying(doc) {
                val now = it.stat(doc.path)
                if (now.size != entry!!.size || now.lastModified != entry.lastModified) throw IOException("${doc.name} changed while open")
                it to it.open(doc.path, flags)
            }
        }))
        val callback = ProxyCallback(reader, thread) { failed, closed ->
            // Every write went through but the connection was replaced before the close: keep the save if the
            // server holds all of it. A close refused on a live connection (disk full) is a failed save.
            fun arrived() = temp != null && runCatching {
                client(doc).let { it !== nfs && it.stat(temp.path).size == reader.size }
            }.getOrDefault(false)
            finish(failed || !closed && !arrived())
            if (temp != null) notifyChildren(doc.parent())
        }
        try {
            context!!.getSystemService(StorageManager::class.java).openProxyFileDescriptor(pfdMode, callback, Handler(thread.looper))
        } catch (e: Exception) {
            runCatching { nfs.close(fh) }
            finish(failed = true)
            thread.quitSafely()
            throw e
        }
    }

    override fun createDocument(parentId: String, mimeType: String, displayName: String): String = io {
        val parent = DocId.parse(parentId)
        requireWritable(parent)
        requireName(displayName)
        val nfs = client(parent)
        // Exclusive create on "name", "name (1)", ... so a collision costs one round trip, not a directory listing.
        val doc = (0..999).asSequence().map { parent.child(candidateName(displayName, it)) }.first { doc ->
            try {
                if (mimeType == Document.MIME_TYPE_DIR) nfs.mkdir(doc.path)
                else nfs.close(nfs.open(doc.path, OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL))
                true
            } catch (_: FileAlreadyExistsException) {
                false
            }
        }
        notifyChildren(parent)
        doc.toString()
    }

    override fun deleteDocument(documentId: String) = io {
        awaitSave(documentId) // a save landing afterwards would bring the file back
        val doc = DocId.parse(documentId)
        requireWritable(doc)
        val nfs = client(doc)
        // Not followed: deleting a link to a folder removes the link, never what it points to.
        deleteRecursive(nfs, doc.path, nfs.stat(doc.path, follow = false).isDirectory)
        notifyChildren(doc.parent())
    }

    override fun renameDocument(documentId: String, displayName: String): String = io {
        awaitSave(documentId) // a save landing afterwards would bring the old name back
        val doc = DocId.parse(documentId)
        requireWritable(doc)
        requireName(displayName)
        val renamed = doc.parent().child(displayName)
        val nfs = client(doc)
        if (displayName == doc.name) return@io documentId
        if (!displayName.equals(doc.name, ignoreCase = true)) requireAbsent(nfs, renamed)
        // Only the case changes: on a case-insensitive server stat finds the file itself, so look for the exact name.
        else if (nfs.list(doc.parent().path).any { it.name == displayName }) throw FileNotFoundException("$displayName already exists")
        nfs.rename(doc.path, renamed.path)
        notifyChildren(doc.parent())
        renamed.toString()
    }

    override fun moveDocument(sourceId: String, sourceParentId: String, targetParentId: String): String = io {
        awaitSave(sourceId)
        val doc = DocId.parse(sourceId)
        val target = DocId.parse(targetParentId)
        if (doc.volume != target.volume) throw UnsupportedOperationException("Cross-volume move")
        requireWritable(doc)
        val moved = target.child(doc.name)
        val nfs = client(doc)
        requireAbsent(nfs, moved)
        nfs.rename(doc.path, moved.path)
        notifyChildren(doc.parent())
        notifyChildren(target)
        moved.toString()
    }

    override fun openDocumentThumbnail(documentId: String, sizeHint: Point, signal: CancellationSignal?): AssetFileDescriptor = io {
        awaitSave(documentId)
        val doc = DocId.parse(documentId)
        if (volume(doc)?.thumbnails == false) throw FileNotFoundException("Thumbnails are off for this folder")
        val entry = client(doc).stat(doc.path)
        // Keyed by content identity, so an edited file gets a fresh thumbnail.
        val key = "$documentId|${entry.size}|${entry.lastModified}|${sizeHint.x}"
        // Read straight over NFS, never through our own proxy fd: a thread of this process blocked on
        // a FUSE file this process serves can't be killed and leaves a zombie until reboot.
        val nfs = client(doc)
        val file = Thumbnails.cached(File(context!!.cacheDir, "thumbs"), key, mimeOf(entry.name), sizeHint, signal) {
            BlockReader(nfs, nfs.open(doc.path, OsConstants.O_RDONLY), entry.size)
        } ?: throw FileNotFoundException("No thumbnail for ${doc.name}")
        AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, file.length())
    }

    /**
     * New file at [path] to stand in for [original], or null when it can't: the folder isn't writable, the
     * name gets too long, or it would change the file's owner or group. The caller then rewrites in place.
     */
    private fun openTemp(nfs: NfsClient, path: String, original: NfsEntry, flags: Int): Long? {
        val fh = try {
            nfs.open(path, flags or OsConstants.O_CREAT or OsConstants.O_EXCL, original.mode and "7777".toInt(8)) // the original's permissions
        } catch (e: IOException) {
            // Anything else, like a full disk, must fail here: truncating the original would lose it.
            if (!e.message.orEmpty().contains(Regex("ACCES|PERM|NAMETOOLONG|permi|name too long", RegexOption.IGNORE_CASE))) throw e
            Log.i("VibeNFS", "no temporary file next to the original, rewriting in place", e)
            return null
        }
        if (runCatching { nfs.stat(path, follow = false) }.getOrNull()?.let { it.uid == original.uid && it.gid == original.gid } == true) return fh
        runCatching { nfs.close(fh) }
        runCatching { nfs.delete(path, false) }
        return null
    }

    // Saves whose new content is still on its way into place: an app closes its file before
    // onRelease runs, so a quick reopen would otherwise read the old content. Briefly, as a writer
    // still open holds the latch too, and a reader then gets the old content rather than a hang.
    private val saving = ConcurrentHashMap<String, CountDownLatch>()
    private fun awaitSave(documentId: String) = saving[documentId]?.await(2, TimeUnit.SECONDS)

    private fun client(doc: DocId): NfsClient = mounts.client(doc.volume)

    /** Runs [block], once more on a new mount if the current one turns out lost. Only for calls that change nothing. */
    private inline fun <T> retrying(doc: DocId, block: (NfsClient) -> T): T {
        val nfs = client(doc) // outside the try: a mount that fails has already waited for its timeout
        return try {
            block(nfs)
        } catch (_: LostMountException) {
            block(client(doc))
        }
    }

    private fun deleteRecursive(nfs: NfsClient, path: String, isDirectory: Boolean) {
        if (isDirectory) nfs.list(path).forEach { deleteRecursive(nfs, "$path/${it.name}", it.isDirectory) }
        nfs.delete(path, isDirectory)
    }

    private fun notifyChildren(parent: DocId) =
        context!!.contentResolver.notifyChange(DocumentsContract.buildChildDocumentsUri(AUTHORITY, parent.toString()), null)

    private fun volume(doc: DocId) = mounts.volumesNow().firstOrNull { it.id == doc.volume }
    private fun writable(doc: DocId) = volume(doc)?.readOnly == false

    private fun requireWritable(doc: DocId) {
        if (!writable(doc)) throw FileNotFoundException("Volume is read only")
    }

    /** Display names come from other apps: refuse anything that would escape the parent folder. */
    private fun requireName(name: String) {
        if (name.isEmpty() || '/' in name || name == "." || name == "..") throw FileNotFoundException("Invalid name: $name")
    }

    /** NFS RENAME silently replaces an existing target, so refuse instead of losing the other file. */
    private fun requireAbsent(nfs: NfsClient, doc: DocId) {
        val exists = try {
            nfs.stat(doc.path); true
        } catch (_: FileNotFoundException) {
            false
        }
        if (exists) throw FileNotFoundException("${doc.name} already exists")
    }

    private fun MatrixCursor.addEntry(doc: DocId, entry: NfsEntry, volume: Volume?) {
        val writable = volume?.readOnly == false
        val mime = if (entry.isDirectory) Document.MIME_TYPE_DIR else mimeOf(entry.name)
        val thumb = if (volume?.thumbnails != false && Thumbnails.supports(mime)) Document.FLAG_SUPPORTS_THUMBNAIL else 0
        val flags = thumb or if (!writable) 0 else
            Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_MOVE or
                if (entry.isDirectory) Document.FLAG_DIR_SUPPORTS_CREATE else Document.FLAG_SUPPORTS_WRITE
        newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, doc.toString())
            add(Document.COLUMN_DISPLAY_NAME, entry.name)
            add(Document.COLUMN_MIME_TYPE, mime)
            add(Document.COLUMN_SIZE, entry.size)
            add(Document.COLUMN_LAST_MODIFIED, entry.lastModified)
            add(Document.COLUMN_FLAGS, flags)
        }
    }

    /**
     * Callbacks run on the per-file [thread]; errors surface to the reader as EIO. A volume unmounted
     * mid-read closes [nfs], which then fails calls cleanly instead of touching freed native state.
     */
    private class ProxyCallback(
        private val reader: BlockReader,
        private val thread: HandlerThread,
        private val onClosed: (failed: Boolean, closed: Boolean) -> Unit,
    ) : ProxyFileDescriptorCallback() {
        private var failed = false
        override fun onGetSize() = reader.size
        override fun onRead(offset: Long, size: Int, data: ByteArray) = errno { reader.read(offset, data, 0, size) }
        override fun onWrite(offset: Long, size: Int, data: ByteArray) = errno { reader.write(offset, data, size) }
        override fun onFsync() = Unit
        override fun onRelease() {
            val closed = runCatching { reader.close() }.isSuccess
            onClosed(failed, closed)
            thread.quitSafely()
        }

        private inline fun <T> errno(block: () -> T): T = try {
            block()
        } catch (e: Exception) {
            failed = true
            throw ErrnoException(e.message, OsConstants.EIO)
        }
    }

    companion object {

        private val ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY,
            Root.COLUMN_ICON, Root.COLUMN_FLAGS, Root.COLUMN_AVAILABLE_BYTES,
        )
        private val DOC_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
        )

        private fun mimeOf(name: String): String =
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"

        /** Attempt [n] at a free name: "a.txt", "a (1).txt", ... like the system providers. */
        fun candidateName(name: String, n: Int): String {
            if (n == 0) return name
            val dot = name.lastIndexOf('.')
            val (stem, ext) = if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
            return "$stem ($n)$ext"
        }

        /** SAF wants FileNotFoundException for anything that goes wrong reaching the file. */
        private inline fun <T> io(block: () -> T): T = try {
            block()
        } catch (e: FileNotFoundException) {
            throw e
        } catch (e: IOException) {
            throw FileNotFoundException(e.message).apply { initCause(e) }
        }
    }
}

/** `volumeId:/abs/path` */
data class DocId(val volume: String, val path: String) {
    val name: String get() = if (path == "/") "/" else path.substringAfterLast('/')
    fun child(name: String) = DocId(volume, if (path == "/") "/$name" else "$path/$name")
    fun parent() = DocId(volume, path.substringBeforeLast('/').ifEmpty { "/" })
    override fun toString() = "$volume:$path"

    companion object {
        fun parse(id: String) = DocId(id.substringBefore(':'), id.substringAfter(':'))
    }
}
