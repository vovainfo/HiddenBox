package dev.hiddenbox

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException

internal data class SaveFolder(val tree: Uri, val label: String, val remembered: Boolean)

internal interface SaveFolders {
    fun previous(): SaveFolder?
    fun select(tree: Uri, grantedFlags: Int): SaveFolder
}

internal class FolderUnavailable : IOException()

// Only the export parent for encrypted videos gets a persistent grant.
// Use Android's grant store so there is no second copy of the path in preferences.
internal class AndroidSaveFolders(private val resolver: ContentResolver) : SaveFolders {
    private val access = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    private fun saved() = resolver.persistedUriPermissions.filter {
        it.isReadPermission && it.isWritePermission && SafParts.supports(it.uri)
    }

    override fun previous(): SaveFolder? {
        val grant = saved().maxByOrNull { it.persistedTime } ?: return null
        return SaveFolder(grant.uri, writableName(grant.uri), true)
    }

    override fun select(tree: Uri, grantedFlags: Int): SaveFolder {
        if (!SafParts.supports(tree) || (grantedFlags and access) != access) throw FolderUnavailable()
        val label = writableName(tree)
        if (grantedFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0) {
            try {
                resolver.takePersistableUriPermission(tree, access)
            } catch (_: SecurityException) {
                // The current activity may still have a usable, temporary grant.
            }
        }
        val grants = saved()
        val persisted = grants.any { it.uri == tree }
        if (persisted) {
            grants.filter { it.uri != tree }.forEach {
                try {
                    resolver.releasePersistableUriPermission(it.uri, access)
                } catch (_: SecurityException) {
                    // The system may already have revoked the previous grant.
                }
            }
        }
        return SaveFolder(tree, label, persisted)
    }

    private fun writableName(tree: Uri): String {
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val fields = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS)
        return resolver.query(root, fields, null, null, null)?.use {
            if (!it.moveToFirst() || it.getString(1) != Document.MIME_TYPE_DIR ||
                it.getInt(2) and Document.FLAG_DIR_SUPPORTS_CREATE == 0) throw FolderUnavailable()
            it.getString(0)
        } ?: throw FolderUnavailable()
    }
}
