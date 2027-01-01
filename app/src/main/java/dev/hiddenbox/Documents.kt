package dev.hiddenbox

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import android.util.AtomicFile
import android.webkit.MimeTypeMap
import java.io.*
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.CancellationException

private const val AUTH = "com.android.externalstorage.documents"
internal const val RW = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
internal fun Uri.directory(): Uri {
    if (!SafParts.supports(this)) throw UnsupportedStorage()
    return Docs.buildDocumentUriUsingTree(this, Docs.getTreeDocumentId(this))
}

internal fun overlaps(a: Uri, b: Uri): Boolean {
    if (a.authority != b.authority) return false
    val one = Docs.getDocumentId(a).trimEnd('/').lowercase() + "/"
    val two = Docs.getDocumentId(b).trimEnd('/').lowercase() + "/"
    return one.startsWith(two) || two.startsWith(one)
}

internal class FolderDisk(private val app: Context, val folder: Uri) : Bucket {
    private val resolver = app.contentResolver
    @Volatile private var index = java.util.concurrent.ConcurrentHashMap<String, Uri>()

    init {
        if (!SafParts.supports(folder)) throw UnsupportedStorage()
        names()
    }

    override fun names(): Set<String> {
        val result = java.util.concurrent.ConcurrentHashMap<String, Uri>()
        val children = Docs.buildChildDocumentsUriUsingTree(folder, Docs.getDocumentId(folder))
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME)
        val cursor = resolver.query(children, columns, null, null, null) ?: throw FolderUnavailable()
        cursor.use {
            if (it.extras.getBoolean(Docs.EXTRA_LOADING) || it.extras.containsKey(Docs.EXTRA_ERROR))
                throw FolderUnavailable()
            while (it.moveToNext()) {
                val name = it.getString(1) ?: continue
                val uri = Docs.buildDocumentUriUsingTree(folder, it.getString(0))
                checkBox(result.put(name, uri) == null)
            }
        }
        index = result
        return result.keys.toSet()
    }

    override fun open(name: String): SeekableByteChannel {
        val uri = index[name] ?: throw InvalidBox()
        val input = ParcelFileDescriptor.AutoCloseInputStream(
            resolver.openFileDescriptor(uri, "r") ?: throw FolderUnavailable())
        try {
            val channel = input.channel
            if (channel.position(0).size() > 0) return channel
        } catch (_: IOException) {
            // A provider may return a pipe. Stage at most one encrypted object per open channel.
        } catch (e: Throwable) {
            input.close()
            throw e
        }
        input.close()
        val tmp = File.createTempFile("hb-cipher-", null, app.cacheDir)
        try {
            val file = RandomAccessFile(tmp, "rw")
            try {
                checkBox(tmp.delete())
                (resolver.openInputStream(uri) ?: throw IOException()).use { raw ->
                    val b = ByteArray(128 * 1024)
                    while (true) {
                        val n = raw.read(b)
                        if (n < 0) break
                        checkBox(n > 0 && file.length() + n <= CHUNK + MIB)
                        file.write(b, 0, n)
                    }
                }
                file.seek(0)
                return file.channel
            } catch (e: Throwable) { file.close(); throw e }
        } finally { tmp.delete() }
    }

    override fun create(name: String): OutputStream {
        checkBox(!index.containsKey(name) && name.matches(Regex("[a-z0-9.-]+")))
        val uri = Docs.createDocument(resolver, folder, "application/octet-stream", name)
            ?: throw FolderUnavailable()
        val actual = resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
        if (actual != name) throw UnsupportedStorage()
        index[name] = uri
        return resolver.openOutputStream(uri, "w") ?: throw IOException()
    }

    override fun remove(name: String) {
        val uri = index[name] ?: return
        if (!Docs.deleteDocument(resolver, uri)) throw IOException()
        index.remove(name)
    }

    companion object {
        fun fresh(app: Context, parent: Uri, copy: Boolean = false): FolderDisk {
            val name = (if (copy) "HB-Backup-" else "HiddenBox-") + newId().take(10)
            val folder = Docs.createDocument(app.contentResolver, parent, Document.MIME_TYPE_DIR, name)
                ?: throw FolderUnavailable()
            return FolderDisk(app, folder)
        }
    }
}

internal fun binding(folder: Uri) = sha().digest(folder.toString().toByteArray()).joinToString("") { "%02x".format(it) }

internal class LocalJournal(app: Context, folder: Uri) : Journal {
    private val file = AtomicFile(File(app.noBackupFilesDir, "pending-" + binding(folder)))
    override fun read(): ByteArray? = try { file.readFully() } catch (_: FileNotFoundException) { null }
    override fun write(data: ByteArray?) {
        if (data == null) { file.delete(); return }
        val stream = file.startWrite()
        try {
            stream.write(data)
            file.finishWrite(stream)
        } catch (e: Exception) { file.failWrite(stream); throw e }
    }
}

internal fun Context.sourceInfo(uri: Uri): Pair<String, String> {
    val raw = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null }
    val name = raw?.takeIf(::validName) ?: "Файл-" + newId().take(8)
    val supplied = contentResolver.getType(uri)
    val type = supplied?.takeUnless { it == "application/octet-stream" || it.isBlank() }
        ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: "application/octet-stream"
    return name to type.take(255)
}

internal fun Context.sourceStream(uri: Uri) = contentResolver.openInputStream(uri) ?: throw IOException()

internal fun Context.mayDelete(uri: Uri, folder: Uri): Boolean {
    if (uri.authority != AUTH || !Docs.isDocumentUri(this, uri) || overlaps(uri, folder)) return false
    if (checkCallingOrSelfUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED)
        return false
    val columns = arrayOf(Document.COLUMN_FLAGS, Document.COLUMN_MIME_TYPE, Document.COLUMN_DOCUMENT_ID)
    return contentResolver.query(uri, columns, null, null, null)?.use {
        it.moveToFirst() && it.getInt(0) and Document.FLAG_SUPPORTS_DELETE != 0 &&
            it.getString(1) != Document.MIME_TYPE_DIR && it.getString(2) == Docs.getDocumentId(uri)
    } == true
}

internal fun Context.removeOriginal(uri: Uri, vault: Vault, entry: Entry, check: () -> Unit, tick: Tick): Boolean {
    return try {
        val location = (vault.disk as FolderDisk).folder
        if (!mayDelete(uri, location)) return false
        vault.unchanged()
        checkBox(vault.entries.any { it.id == entry.id })
        vault.reader(entry).use { it.verify(check) { pos -> tick("Проверка перед удалением", pos, entry.size) } }
        val digest = sourceStream(uri).use { stream ->
            fingerprint(stream, check) { tick("Сверка оригинала", it, entry.size) }
        }
        if (!entry.same(digest) || !mayDelete(uri, location)) return false
        vault.requirePublished(entry)
        check(); vault.checkOpen()
        Docs.deleteDocument(contentResolver, uri)
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { false }
}
