package dev.vibenfs.provider

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.vibenfs.data.Volume
import dev.vibenfs.mount.MountManager.Companion.AUTHORITY
import dev.vibenfs.mounts
import dev.vibenfs.nfs.NfsVersion
import java.io.FileInputStream
import java.nio.ByteBuffer
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Drives the provider through ContentResolver like the Files app does. Needs the host server from NfsClientTest. */
@RunWith(AndroidJUnit4::class)
class NfsDocumentsProviderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver = context.contentResolver
    private val volume = Volume(name = "Test", host = "10.0.2.2", export = "/", version = NfsVersion.V3, port = 20490, mounted = true)

    @Before
    fun mount() = runBlocking {
        if (android.os.Build.VERSION.SDK_INT >= 37) InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
        context.mounts.save(volume)
    }

    @After
    fun cleanup() = runBlocking { context.mounts.delete(listOf(volume.id)) }

    @Test
    fun browseCreateReadDelete() {
        val roots = column(DocumentsContract.buildRootsUri(AUTHORITY), Root.COLUMN_ROOT_ID)
        assertTrue(volume.id in roots)

        val rootDoc = "${volume.id}:/"
        val name = "provider-${System.nanoTime()}.txt"
        val created = DocumentsContract.createDocument(
            resolver, DocumentsContract.buildDocumentUri(AUTHORITY, rootDoc), "text/plain", name,
        )!!
        resolver.openOutputStream(created, "wt")!!.use { it.write("hello vibe".toByteArray()) }
        assertEquals("hello vibe", resolver.openInputStream(created)!!.use { it.readBytes().decodeToString() })

        // Second create with the same name must not clobber the first.
        val twin = DocumentsContract.createDocument(resolver, DocumentsContract.buildDocumentUri(AUTHORITY, rootDoc), "text/plain", name)!!
        val children = column(DocumentsContract.buildChildDocumentsUri(AUTHORITY, rootDoc), Document.COLUMN_DISPLAY_NAME)
        assertTrue(name in children && name.replace(".txt", " (1).txt") in children)
        assertTrue(DocumentsContract.deleteDocument(resolver, twin))

        assertTrue(DocumentsContract.deleteDocument(resolver, created))
    }

    @Test
    fun readAheadServesSequentialAndRandomReads() {
        val rootDoc = "${volume.id}:/"
        val doc = DocumentsContract.createDocument(
            resolver, DocumentsContract.buildDocumentUri(AUTHORITY, rootDoc), "application/octet-stream", "blocks-${System.nanoTime()}.bin",
        )!!
        // Enough blocks for the read-ahead window to grow, plus a ragged tail, so block edges and
        // the end of file are both crossed.
        val bytes = Random(7).nextBytes(24 * BlockReader.BLOCK + 12_345)
        resolver.openOutputStream(doc, "wt")!!.use { it.write(bytes) }
        try {
            assertArrayEquals(bytes, resolver.openInputStream(doc)!!.use { it.readBytes() })
            resolver.openFileDescriptor(doc, "r")!!.use { pfd ->
                FileInputStream(pfd.fileDescriptor).channel.use { ch ->
                    for (offset in listOf(bytes.size - 100L, 0L, 524_288L - 7, 1_700_000L, 3L)) {
                        val buf = ByteBuffer.allocate(4096)
                        ch.read(buf, offset)
                        val n = buf.position()
                        assertEquals(minOf(4096L, bytes.size - offset).toInt(), n)
                        assertArrayEquals(bytes.copyOfRange(offset.toInt(), offset.toInt() + n), buf.array().copyOf(n))
                    }
                }
            }
        } finally {
            DocumentsContract.deleteDocument(resolver, doc)
        }
    }

    @Test
    fun thumbnailDecodesOverNfs() {
        val rootDoc = "${volume.id}:/"
        val doc = DocumentsContract.createDocument(
            resolver, DocumentsContract.buildDocumentUri(AUTHORITY, rootDoc), "image/jpeg", "thumb-${System.nanoTime()}.jpg",
        )!!
        try {
            val photo = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
            resolver.openOutputStream(doc, "wt")!!.use { photo.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            val thumb = DocumentsContract.getDocumentThumbnail(resolver, doc, Point(200, 200), null)!!
            assertTrue(thumb.width in 200..400 && thumb.height >= 150)
        } finally {
            DocumentsContract.deleteDocument(resolver, doc)
        }
    }

    @Test
    fun rewriteReplacesOnCloseAndCaseOnlyRenameWorks() {
        val rootDoc = "${volume.id}:/"
        val name = "save-${System.nanoTime()}.txt"
        var doc = DocumentsContract.createDocument(resolver, DocumentsContract.buildDocumentUri(AUTHORITY, rootDoc), "text/plain", name)!!
        try {
            resolver.openOutputStream(doc, "wt")!!.use { it.write("first draft, long".toByteArray()) }
            resolver.openOutputStream(doc, "wt")!!.use { it.write("second".toByteArray()) }
            assertEquals("second", resolver.openInputStream(doc)!!.use { it.readBytes().decodeToString() })
            val children = { column(DocumentsContract.buildChildDocumentsUri(AUTHORITY, rootDoc), Document.COLUMN_DISPLAY_NAME) }
            assertTrue(children().none { ".vibenfs-" in it })

            doc = DocumentsContract.renameDocument(resolver, doc, name.uppercase())!!
            assertTrue(name.uppercase() in children() && name !in children())
        } finally {
            DocumentsContract.deleteDocument(resolver, doc)
        }
    }

    @Test
    fun renameRightAfterSaveKeepsTheNewContent() {
        val doc = DocumentsContract.createDocument(resolver, DocumentsContract.buildDocumentUri(AUTHORITY, "${volume.id}:/"), "text/plain", "quick-${System.nanoTime()}.txt")!!
        val old = DocumentsContract.getDocumentId(doc).substringAfterLast('/')
        resolver.openOutputStream(doc, "wt")!!.use { it.write("new".toByteArray()) }
        val renamed = DocumentsContract.renameDocument(resolver, doc, "renamed-$old")!!
        try {
            assertEquals("new", resolver.openInputStream(renamed)!!.use { it.readBytes().decodeToString() })
            assertTrue(old !in column(DocumentsContract.buildChildDocumentsUri(AUTHORITY, "${volume.id}:/"), Document.COLUMN_DISPLAY_NAME))
        } finally {
            DocumentsContract.deleteDocument(resolver, renamed)
        }
    }

    @Test
    fun folderAndOpenFileOutliveTheirConnection() {
        val rootDoc = "${volume.id}:/"
        val doc = DocumentsContract.createDocument(resolver, DocumentsContract.buildDocumentUri(AUTHORITY, rootDoc), "application/octet-stream", "lost-${System.nanoTime()}.bin")!!
        val bytes = Random(3).nextBytes(12 * BlockReader.BLOCK + 99)
        resolver.openOutputStream(doc, "wt")!!.use { it.write(bytes) }
        try {
            resolver.openInputStream(doc)!!.use { input ->
                val head = ByteArray(1000).also { java.io.DataInputStream(input).readFully(it) }
                context.mounts.client(volume.id).close()
                assertArrayEquals(bytes, head + input.readBytes())
            }
            context.mounts.client(volume.id).close()
            assertTrue(DocumentsContract.getDocumentId(doc) in column(DocumentsContract.buildChildDocumentsUri(AUTHORITY, rootDoc), Document.COLUMN_DOCUMENT_ID))
        } finally {
            DocumentsContract.deleteDocument(resolver, doc)
        }
    }

    @Test
    fun readOnlyModesNeverChangeTheFile() = runBlocking {
        val doc = DocumentsContract.createDocument(resolver, DocumentsContract.buildDocumentUri(AUTHORITY, "${volume.id}:/"), "text/plain", "ro-${System.nanoTime()}.txt")!!
        try {
            resolver.openOutputStream(doc, "wt")!!.use { it.write("keep".toByteArray()) }
            resolver.openFileDescriptor(doc, "rt")!!.close()
            context.mounts.save(volume.copy(readOnly = true))
            for (mode in listOf("w", "rw", "rwt")) assertTrue(mode, runCatching { resolver.openFileDescriptor(doc, mode)!!.close() }.isFailure)
            assertEquals("keep", resolver.openInputStream(doc)!!.use { it.readBytes().decodeToString() })
        } finally {
            context.mounts.save(volume)
            DocumentsContract.deleteDocument(resolver, doc)
        }
        Unit
    }

    /** Issue #3: Files stats the root before listing it, so that must work with thumbnails off. */
    @Test
    fun rootOpensWithThumbnailsOff() = runBlocking {
        context.mounts.save(volume.copy(thumbnails = false))
        assertEquals(listOf("${volume.id}:/"), column(DocumentsContract.buildDocumentUri(AUTHORITY, "${volume.id}:/"), Document.COLUMN_DOCUMENT_ID))
    }

    private fun column(uri: android.net.Uri, name: String) = resolver.query(uri, null, null, null, null)!!.use { c ->
        generateSequence { if (c.moveToNext()) c.getString(c.getColumnIndexOrThrow(name)) else null }.toList()
    }
}
