package dev.hiddenbox

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract as Documents
import android.provider.DocumentsContract.Document
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.SeekableByteChannel
import java.util.UUID

internal class UnsupportedStorage : IOException()

// The prototype deliberately requires a local, seekable tree. It never falls
// back to a plaintext file or asks for broad filesystem access.
internal class SafParts private constructor(
    private val resolver: ContentResolver,
    val folder: Uri,
    val label: String,
    private val fresh: Boolean
) : PartStore {
    private val files = mutableMapOf<String, Uri>()
    private val created = mutableListOf<Uri>()

    companion object {
        private const val AUTHORITY = "com.android.externalstorage.documents"
        val documentsHint: Uri get() = Documents.buildDocumentUri(AUTHORITY, "primary:Documents")

        fun supports(tree: Uri) = tree.authority == AUTHORITY && Documents.isTreeUri(tree)

        private fun localTree(tree: Uri): Uri {
            if (!supports(tree)) throw UnsupportedStorage()
            return Documents.buildDocumentUriUsingTree(tree, Documents.getTreeDocumentId(tree))
        }

        fun createFolder(resolver: ContentResolver, tree: Uri): SafParts {
            val parent = localTree(tree)
            val name = "HB-" + UUID.randomUUID().toString().take(12)
            val folder = Documents.createDocument(resolver, parent, Document.MIME_TYPE_DIR, name)
                ?: throw IOException()
            return SafParts(resolver, folder, name, true)
        }

        fun selected(resolver: ContentResolver, tree: Uri): SafParts =
            reopen(resolver, localTree(tree))

        fun reopen(resolver: ContentResolver, folder: Uri): SafParts {
            val name = resolver.query(folder, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: throw IOException()
            return SafParts(resolver, folder, name, false).apply {
                val children = Documents.buildChildDocumentsUriUsingTree(folder, Documents.getDocumentId(folder))
                val columns = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID)
                val rows = resolver.query(children, columns, null, null, null) ?: throw IOException()
                rows.use {
                    if (it.extras.getBoolean(Documents.EXTRA_LOADING)) throw IOException()
                    val part = Regex("p[0-9a-f]{8,16}")
                    while (it.moveToNext()) {
                        val key = it.getString(0) ?: continue
                        if (key == VideoBox.HEADER || part.matches(key)) {
                            val uri = Documents.buildDocumentUriUsingTree(folder, it.getString(1))
                            if (files.put(key, uri) != null) throw InvalidBox()
                        }
                    }
                }
                if (VideoBox.HEADER !in files) throw InvalidBox()
            }
        }
    }

    override fun create(name: String): OutputStream {
        check(fresh && name !in files)
        val uri = Documents.createDocument(resolver, folder, "application/octet-stream", name)
            ?: throw IOException()
        created.add(uri)
        val actualName = resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
        if (actualName != name) throw UnsupportedStorage()
        files[name] = uri
        return resolver.openOutputStream(uri, "w") ?: throw IOException()
    }

    override fun open(name: String): SeekableByteChannel {
        val uri = files[name] ?: throw InvalidBox()
        val pfd = resolver.openFileDescriptor(uri, "r") ?: throw IOException()
        val stream = ParcelFileDescriptor.AutoCloseInputStream(pfd)
        try {
            val channel = stream.channel
            channel.position(0)
            if (channel.size() <= 0) throw InvalidBox()
            return channel
        } catch (e: Exception) {
            stream.close()
            if (e is InvalidBox) throw e
            throw UnsupportedStorage()
        }
    }

    // Never delete a tree recursively, including a tree another app may have modified.
    fun discardUnfinished() {
        if (fresh) created.asReversed().forEach { uri ->
            runCatching { Documents.deleteDocument(resolver, uri) }
        }
    }
}
