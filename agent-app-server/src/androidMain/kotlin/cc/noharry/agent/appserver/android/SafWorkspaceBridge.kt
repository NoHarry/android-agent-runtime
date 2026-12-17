package cc.noharry.agent.appserver.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.WorkspaceSelectionState

/** Persisted Android Storage Access Framework (SAF) tree selection metadata. */
@ExperimentalAppServerApi
data class SafWorkspace(val uri: Uri, val label: String)

/**
 * Lean Android SAF bridge persisting `ACTION_OPEN_DOCUMENT_TREE` grants and resolving [DocumentFile] roots
 * cleanly for `:agent-kit` SAF workspaces.
 */
@ExperimentalAppServerApi
object SafWorkspaceBridge {
    private const val PREFS = "app_server_saf_workspace"
    private const val KEY_URI = "tree_uri"

    fun selectedWorkspace(context: Context): SafWorkspace? {
        val prefs = (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_URI, null)?.takeIf { it.isNotBlank() } ?: return null
        val uri = Uri.parse(raw)
        return SafWorkspace(uri = uri, label = uri.lastPathSegment ?: "SAF workspace")
    }

    fun selectionState(context: Context): WorkspaceSelectionState {
        val selected = selectedWorkspace(context)
        return WorkspaceSelectionState(label = selected?.label.orEmpty(), safEnabled = selected != null)
    }

    fun saveWorkspace(context: Context, uri: Uri) {
        val app = context.applicationContext ?: context
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { app.contentResolver.takePersistableUriPermission(uri, flags) }
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_URI, uri.toString()).apply()
    }

    fun clearWorkspace(context: Context) {
        (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_URI)
            .apply()
    }

    fun documentTree(context: Context): DocumentFile? {
        val selected = selectedWorkspace(context) ?: return null
        return DocumentFile.fromTreeUri(context.applicationContext ?: context, selected.uri)
    }
}
