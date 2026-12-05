package app.nextroom.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import android.widget.Toast

/** Opening, sharing and deleting one transferred file, through the apps the phone already has. */
object FileActions {
    fun mime(context: Context, uri: Uri, name: String): String =
        context.contentResolver.getType(uri)?.takeIf { it != "application/octet-stream" }
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"

    /** The default app for its type (Photos, a video player, a PDF reader…); `choose` always asks which app. */
    fun open(context: Context, uri: Uri, name: String, choose: Boolean = false) {
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime(context, uri, name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        start(context, if (choose) Intent.createChooser(view, "Open with") else view, "No app here can open $name")
    }

    fun share(context: Context, uri: Uri, name: String) {
        val send = Intent(Intent.ACTION_SEND).setType(mime(context, uri, name)).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        start(context, Intent.createChooser(send, null), "Couldn’t share $name")
    }

    /** A received file only: ours in Downloads (MediaStore) or in the chosen folder (a document). */
    fun delete(context: Context, uri: Uri): Boolean = runCatching {
        if (DocumentsContract.isDocumentUri(context, uri)) DocumentsContract.deleteDocument(context.contentResolver, uri)
        else context.contentResolver.delete(uri, null, null) > 0
    }.getOrDefault(false)

    private fun start(context: Context, intent: Intent, failure: String) {
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { Toast.makeText(context, failure, Toast.LENGTH_SHORT).show() }
    }
}
