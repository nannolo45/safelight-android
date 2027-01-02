package dev.spektracam

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/** The shared folder ([WorkFolder]) as the phone sees it. Paths are relative to it, with "/". Everything may throw. */
interface Nas : Closeable {
    /** Names of the folders in [path]; none if it isn't there. */
    fun folders(path: String): List<String>
    fun isFolder(path: String): Boolean
    fun makeFolders(path: String)
    fun write(path: String, from: InputStream)
    fun read(path: String, to: OutputStream)
    /** Renames a folder in one step; false if that isn't possible now (already taken, or [to] exists). */
    fun move(from: String, to: String): Boolean
    /** Deletes a file or a folder with all in it; nothing there is fine. */
    fun delete(path: String)
    override fun close() {}

    fun text(path: String): String = java.io.ByteArrayOutputStream().also { read(path, it) }.toString("UTF-8")
}

/** Where the shared folder is: [host], [share] (the NAS's shared folder) and the [path] in it. */
data class NasPlace(val host: String, val port: Int, val share: String, val path: String) {
    companion object {
        /** From the two fields in Settings; an address pasted whole (smb://nas/photos/Safelight, \\nas\photos) also works. null = not complete. */
        fun of(address: String, folder: String): NasPlace? {
            val a = address.trim().replace('\\', '/').removePrefix("smb:").trim('/')
            val parts = (a.split('/') + folder.trim().replace('\\', '/').split('/')).map { it.trim() }.filter { it.isNotEmpty() && it != "." && it != ".." }
            if (a.isEmpty() || parts.size < 2) return null
            val (host, port) = parts[0].split(':').let { if (it.size == 2 && it[1].toIntOrNull() != null) it[0] to it[1].toInt() else parts[0] to 445 }
            return NasPlace(host, port, parts[1], parts.drop(2).joinToString("/"))
        }
    }
}

/** The shared folder over the network (SMB 2 or 3, what every NAS, Windows and Mac offers). One connection, one thread. */
class SmbNas(private val at: NasPlace, user: String, password: String) : Nas {
    private val client = SMBClient(SmbConfig.builder().withTimeout(20, TimeUnit.SECONDS).withSoTimeout(30, TimeUnit.SECONDS).build())
    private val share: DiskShare

    init {
        try {
            val login = if (user.isBlank()) AuthenticationContext.guest()
                else user.split('\\', limit = 2).let { AuthenticationContext(it.last(), password.toCharArray(), if (it.size == 2) it[0] else "") }
            share = client.connect(at.host, at.port).authenticate(login).connectShare(at.share) as DiskShare
        } catch (e: Throwable) { runCatching { client.close() }; throw e }
    }

    private fun full(path: String) = listOf(at.path, path).filter { it.isNotEmpty() }.joinToString("/").replace('/', '\\')

    override fun folders(path: String): List<String> = try {
        share.list(full(path)).filter { it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L && it.fileName != "." && it.fileName != ".." }.map { it.fileName }
    } catch (e: SMBApiException) { if (missing(e)) emptyList() else throw e }

    private fun there(look: () -> Boolean) = try { look() } catch (e: SMBApiException) { if (missing(e)) false else throw e }
    override fun isFolder(path: String) = full(path).let { it.isEmpty() || there { share.folderExists(it) } }

    override fun makeFolders(path: String) {
        var p = ""
        for (x in full(path).split('\\').filter { it.isNotEmpty() }) {
            p = if (p.isEmpty()) x else "$p\\$x"
            if (!there { share.folderExists(p) }) share.mkdir(p)
        }
    }

    override fun write(path: String, from: InputStream) {
        share.openFile(full(path), EnumSet.of(AccessMask.GENERIC_WRITE), null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OVERWRITE_IF, null).use { f ->
            f.outputStream.use { from.copyTo(it, 1 shl 20) }
        }
    }

    override fun read(path: String, to: OutputStream) {
        share.openFile(full(path), EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null).use { f ->
            // Exactly the file's length: servers differ in how they answer a read past the end.
            val size = f.fileInformation.standardInformation.endOfFile; val buf = ByteArray(1 shl 18); var at = 0L
            while (at < size) {
                val n = f.read(buf, at, 0, minOf(buf.size.toLong(), size - at).toInt())
                if (n <= 0) throw java.io.EOFException("$path ends at $at of $size")
                to.write(buf, 0, n); at += n
            }
        }
    }

    override fun move(from: String, to: String): Boolean = try {
        share.openDirectory(full(from), EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES), null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null)
            .use { it.rename(full(to), false) }
        true
    } catch (e: SMBApiException) {
        if (missing(e) || e.status in listOf(NtStatus.STATUS_OBJECT_NAME_COLLISION, NtStatus.STATUS_SHARING_VIOLATION, NtStatus.STATUS_ACCESS_DENIED)) false else throw e
    }

    override fun delete(path: String) {
        val p = full(path)
        there { if (share.folderExists(p)) { share.rmdir(p, true); true } else false } || there { if (share.fileExists(p)) share.rm(p); true }
    }

    override fun close() { runCatching { share.close() }; runCatching { client.close() } }

    companion object {
        private fun missing(e: SMBApiException) =
            e.status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND || e.status == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND || e.status == NtStatus.STATUS_NO_SUCH_FILE

        /** What went wrong, for the settings page. */
        fun why(e: Throwable): String {
            val api = generateSequence(e) { it.cause }.filterIsInstance<SMBApiException>().firstOrNull()
            return when (api?.status) {
                null -> if (generateSequence(e) { it.cause }.any { it is java.io.IOException || it is java.util.concurrent.TimeoutException }) "Can’t reach the NAS. Is the phone on the same network?" else "The NAS answered with an error"
                NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_ACCOUNT_DISABLED, NtStatus.STATUS_PASSWORD_EXPIRED -> "The name or password is wrong"
                NtStatus.STATUS_BAD_NETWORK_NAME -> "The NAS has no shared folder with this name"
                NtStatus.STATUS_ACCESS_DENIED -> "This name may not write in that folder"
                NtStatus.STATUS_DISK_FULL -> "The NAS is full"
                else -> "The NAS answered with an error"
            }
        }
    }
}
