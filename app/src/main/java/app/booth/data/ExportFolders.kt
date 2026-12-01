package app.booth.data

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import app.booth.export.FileSink
import java.io.IOException
import java.io.OutputStream

/**
 * Folder exports through Android's folder picker (Storage Access Framework): the musician picks a folder once (Music,
 * Documents, a synced folder…), rec_booth keeps permission to write there and creates one new project folder in it per
 * export. Nothing existing is ever overwritten: a name already taken gets " (2)", " (3)", ….
 */
object ExportFolders {
    private const val FILE_MIME = "application/octet-stream" // providers keep the name exactly as given for this type

    /** Keep write access to [tree] across restarts (the picker grants it once). False if Android refused. */
    fun remember(context: Context, tree: Uri): Boolean = runCatching {
        context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        true
    }.getOrDefault(false)

    /** Whether rec_booth may still write into [tree] and the folder is still there. */
    fun usable(context: Context, tree: Uri): Boolean = runCatching {
        val granted = context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }
        granted && name(context.contentResolver, root(tree)) != null
    }.getOrDefault(false)

    /** The picked folder itself, as a document. */
    fun root(tree: Uri): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    /** What to call the picked folder on screen: "Music", or "Music › REAPER" for a subfolder of shared storage. */
    fun label(context: Context, tree: Uri): String {
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
        // ExternalStorageProvider ids are "primary:Music/REAPER"; others are opaque, so fall back to the display name
        val path = id?.substringAfter(':', "")?.takeIf { tree.authority == "com.android.externalstorage.documents" && it.isNotEmpty() }
        return path?.replace("/", " › ") ?: runCatching { name(context.contentResolver, root(tree)) }.getOrNull() ?: "the chosen folder"
    }

    fun name(resolver: ContentResolver, doc: Uri): String? = runCatching {
        resolver.query(doc, arrayOf(Document.COLUMN_DISPLAY_NAME), null as Bundle?, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    private fun children(resolver: ContentResolver, tree: Uri, parent: Uri): Set<String> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        val out = HashSet<String>()
        resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null as Bundle?, null)?.use { c -> while (c.moveToNext()) c.getString(0)?.let { out += it.lowercase() } }
        return out
    }

    /** A name not yet used in [taken] (compared ignoring case, as on FAT/sdcardfs): `name`, `name (2)`, …. */
    fun unique(name: String, taken: Set<String>): String {
        var n = name; var k = 2
        while (n.lowercase() in taken) n = "$name (${k++})"
        return n
    }

    /** Make a new, empty folder for one export inside the picked [tree]. Returns its document and the name it got. */
    fun newFolder(resolver: ContentResolver, tree: Uri, name: String): Pair<Uri, String> {
        val parent = root(tree)
        val want = unique(name, children(resolver, tree, parent))
        return create(resolver, parent, Document.MIME_TYPE_DIR, want) to want
    }

    /** Delete an export folder again (after a failed or cancelled export), with everything in it. */
    fun delete(resolver: ContentResolver, doc: Uri) { runCatching { DocumentsContract.deleteDocument(resolver, doc) } }

    internal fun create(resolver: ContentResolver, parent: Uri, mime: String, name: String): Uri {
        val uri = DocumentsContract.createDocument(resolver, parent, mime, name) ?: throw IOException("could not create “$name” in the chosen folder")
        val got = name(resolver, uri)
        // the .rpp finds its audio by name, so a provider that renamed a file would break the project
        if (got != null && got != name) { delete(resolver, uri); throw IOException("the chosen folder renamed “$name” to “$got”") }
        return uri
    }

    /** Writes files under the export folder [dir], making subfolders ("Media") on first use. */
    class Sink(private val resolver: ContentResolver, private val dir: Uri) : FileSink {
        private val dirs = HashMap<String, Uri>()
        override fun open(path: String): OutputStream {
            val parts = path.split('/')
            var parent = dir
            var key = ""
            for (d in parts.dropLast(1)) {
                key = if (key.isEmpty()) d else "$key/$d"
                val p = parent
                parent = dirs.getOrPut(key) { create(resolver, p, Document.MIME_TYPE_DIR, d) }
            }
            val file = create(resolver, parent, FILE_MIME, parts.last())
            val os = resolver.openOutputStream(file, "w") ?: throw IOException("could not write “$path”")
            return os.buffered(1 shl 16)
        }
    }
}
