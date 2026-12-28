package dev.vibenfs.nfs

import android.system.OsConstants
import android.util.Log
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** File or directory as reported by the server. Built from JNI, keep the constructor in sync with nfs_jni.c. */
data class NfsEntry(
    val name: String,
    val size: Long,
    val lastModified: Long,
    /** st_mode: file type and permission bits. */
    val mode: Int,
    val links: Int,
    /** Numeric owner and group; both -1 when an NFSv4 server sends names libnfs cannot map. */
    val uid: Int,
    val gid: Int,
) {
    val isDirectory: Boolean get() = OsConstants.S_ISDIR(mode)
    val isRegularFile: Boolean get() = OsConstants.S_ISREG(mode)
}

/** This mount may be of no more use: the same call can work on a new one. */
sealed class LostMountException(message: String) : IOException(message)

/** The server no longer knows a handle: for a path call, the export's root changed under us. */
class StaleHandleException(message: String) : LostMountException(message)

/** No answer from the server. libnfs stops reconnecting after a few tries, and then never recovers. */
class ConnectionLostException(message: String) : LostMountException(message)

/** [wire] is libnfs' dialect: NFS_V3, NFS_V4 (4.0), NFS_V4_1, NFS_V4_2. */
@Serializable
enum class NfsVersion(val wire: Int) {
    // Before 4.1 and 4.2 could be picked, "V4" meant "the best NFSv4 the server has": AUTO still tries exactly that first.
    @OptIn(ExperimentalSerializationApi::class) @JsonNames("V4") AUTO(0),
    V3(3), V4_0(4), V4_1(41), V4_2(42),
}

/** One mounted export. Thread-safe: libnfs runs its own service thread per context. */
class NfsClient private constructor(private var handle: Long) : Closeable {
    // Calls share the read lock; close() takes the write lock so it never frees the context under a running call.
    private val lock = ReentrantReadWriteLock()

    /** Set when only a new mount helps: the connection is gone, or the server's root changed (restart, new export). */
    @Volatile var lost = false
        private set

    private inline fun <T> call(block: (ctx: Long) -> T): T = try {
        lock.read {
            if (handle == 0L) throw ConnectionLostException("NFS connection closed")
            block(handle)
        }
    } catch (e: ConnectionLostException) {
        lost = true
        throw e
    }

    private inline fun <T> pathCall(block: (ctx: Long) -> T): T = try {
        call(block)
    } catch (e: StaleHandleException) {
        lost = true
        throw e
    }

    fun list(path: String): List<NfsEntry> = pathCall { nList(it, path).asList() }
    /** [follow] false describes a symlink itself, so a link to a folder isn't a folder. */
    fun stat(path: String, follow: Boolean = true): NfsEntry = pathCall { nStat(it, path, follow) }
    /** Total and available bytes of the export. */
    fun space(): Pair<Long, Long> = pathCall { nStatVfs(it) }.let { it[0] to it[1] }
    /** [mode] sets the permissions of a file that O_CREAT makes. */
    fun open(path: String, flags: Int, mode: Int = "644".toInt(8)): Long =
        pathCall { ctx -> nOpen(ctx, path, flags, mode).also { openFiles.incrementAndGet() } }
    fun read(fh: Long, buf: ByteArray, size: Int, offset: Long): Int = call { nPread(it, fh, buf, size, offset) }
    fun write(fh: Long, buf: ByteArray, size: Int, offset: Long): Int = call { nPwrite(it, fh, buf, size, offset) }
    fun close(fh: Long) = try {
        call { nClose(it, fh) }
    } finally {
        if (openFiles.decrementAndGet() == 0 && retired) close()
    }
    fun mkdir(path: String) = pathCall { nMkdir(it, path) }
    fun delete(path: String, isDirectory: Boolean) = pathCall { nDelete(it, path, isDirectory) }
    fun rename(from: String, to: String) = pathCall { nRename(it, from, to) }

    private val openFiles = AtomicInteger()
    @Volatile private var retired = false

    /** Closes once the last open file does: a lost mount must not cut off files that still read fine. */
    fun retire() {
        retired = true
        if (openFiles.get() == 0) close()
    }

    override fun close() = lock.write {
        if (handle != 0L) {
            nUmount(handle)
            handle = 0L
        }
    }

    companion object {
        init {
            System.loadLibrary("vibenfs")
        }

        /**
         * @param port 0 = discover via portmapper, otherwise NFS and MOUNT on this port.
         * @param uid/gid AUTH_SYS identity, -1 keeps libnfs' default. Throws IOException on failure.
         * @param options libnfs URL arguments ("timeo=150&dircache=0"), applied last so they win.
         */
        fun mount(host: String, export: String, version: NfsVersion, port: Int = 0, uid: Int = -1, gid: Int = -1, options: String = "", timeoutMs: Int = 10_000): NfsClient {
            fun attemptWire(wire: Int, path: String) = try {
                NfsClient(nMount(host, path, wire, port, true, uid, gid, timeoutMs, options))
            } catch (e: IOException) {
                // Servers without MOUNT EXPORT (common for userspace ones) can't do nested-export
                // traversal; mount them flat instead of failing.
                if (e.message.orEmpty().contains("Procedure not available")) {
                    NfsClient(nMount(host, path, wire, port, false, uid, gid, timeoutMs, options))
                } else throw e
            }

            // NFSv4 minor versions in the order to offer them: servers without one answer
            // MINOR_VERS_MISMATCH, so drop to the next; older and some userspace servers only speak 4.0.
            // A refused minor version is dropped for good: the answer doesn't depend on the path.
            fun attemptPath(versions: MutableList<NfsVersion>, path: String): NfsClient {
                while (versions.size > 1) {
                    try {
                        return attemptWire(versions.first().wire, path)
                    } catch (e: IOException) {
                        if ("MINOR_VERS_MISMATCH" !in e.message.orEmpty()) throw e
                        Log.i("VibeNFS", "${versions.removeAt(0)} refused, trying an older NFSv4")
                    }
                }
                return attemptWire(versions.single().wire, path)
            }

            fun attempt(vararg order: NfsVersion): NfsClient {
                val versions = order.toMutableList()
                if (versions.first() == NfsVersion.V3) return attemptPath(versions, export)
                // NFSv4 paths are relative to the server's pseudo-root: with Linux's fsid=0 export at
                // /srv/nfs4, the v3 path /srv/nfs4/HDD is /HDD over v4. Strip leading components until
                // the server finds it; any error other than "not found" ends the search.
                var first: IOException? = null
                for (path in v4Candidates(export)) {
                    try {
                        return attemptPath(versions, path).also {
                            if (path != export) Log.i("VibeNFS", "NFSv4 serves $export as $path")
                        }
                    } catch (e: IOException) {
                        if (first == null) first = e
                        if (e !is FileNotFoundException && !e.message.orEmpty().contains(Regex("NOENT|No such file", RegexOption.IGNORE_CASE))) throw e
                    }
                }
                throw first!!
            }
            if (version != NfsVersion.AUTO) return attempt(version)
            // AUTO prefers v4 (single port, firewall friendly) and falls back to v3,
            // except when the server is simply unreachable: then v3 would just time out again.
            return try {
                attempt(NfsVersion.V4_2, NfsVersion.V4_1, NfsVersion.V4_0)
            } catch (v4: IOException) {
                if (v4.message.orEmpty().contains(Regex("timed out|unreachable", RegexOption.IGNORE_CASE))) throw v4
                try {
                    attempt(NfsVersion.V3)
                } catch (v3: IOException) {
                    throw v3.apply { addSuppressed(v4) }
                }
            }
        }

        /** Exports advertised by the server's MOUNT service (NFSv3); empty if none or unreachable. */
        fun exports(host: String, port: Int = 0): List<String> = nExports(host, port).asList()

        @JvmStatic private external fun nMount(host: String, export: String, version: Int, port: Int, traverse: Boolean, uid: Int, gid: Int, timeoutMs: Int, options: String): Long
        @JvmStatic private external fun nUmount(ctx: Long)
        @JvmStatic private external fun nExports(host: String, port: Int): Array<String>
        @JvmStatic private external fun nList(ctx: Long, path: String): Array<NfsEntry>
        @JvmStatic private external fun nStat(ctx: Long, path: String, follow: Boolean): NfsEntry
        @JvmStatic private external fun nStatVfs(ctx: Long): LongArray
        @JvmStatic private external fun nOpen(ctx: Long, path: String, flags: Int, mode: Int): Long
        @JvmStatic private external fun nPread(ctx: Long, fh: Long, buf: ByteArray, size: Int, offset: Long): Int
        @JvmStatic private external fun nPwrite(ctx: Long, fh: Long, buf: ByteArray, size: Int, offset: Long): Int
        @JvmStatic private external fun nClose(ctx: Long, fh: Long)
        @JvmStatic private external fun nMkdir(ctx: Long, path: String)
        @JvmStatic private external fun nDelete(ctx: Long, path: String, isDir: Boolean)
        @JvmStatic private external fun nRename(ctx: Long, from: String, to: String)
    }
}

/** NFSv4 paths to try for a v3-style export: "/srv/nfs4/HDD" -> "/srv/nfs4/HDD", "/nfs4/HDD", "/HDD". */
internal fun v4Candidates(export: String): List<String> {
    val parts = export.trim('/').split('/').filter { it.isNotEmpty() }
    return parts.indices.map { "/" + parts.drop(it).joinToString("/") }.ifEmpty { listOf("/") }
}
