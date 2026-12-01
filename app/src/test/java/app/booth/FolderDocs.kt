package app.booth

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException

/**
 * A documents provider over a plain directory, standing in for Android's shared storage in Robolectric tests, so the
 * folder export runs through the real Storage Access Framework calls (create, query, open, delete). Document ids are
 * "root" and "root/<path relative to [base]>". Like the real one, it never overwrites: a taken name gets " (1)".
 */
class FolderDocs : DocumentsProvider() {
    companion object { lateinit var base: File; const val AUTHORITY = "app.booth.test.docs" }

    private fun file(id: String) = if (id == "root") base else File(base, id.removePrefix("root/"))
    private fun id(f: File) = if (f == base) "root" else "root/" + f.relativeTo(base).invariantSeparatorsPath
    private val docCols = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS, Document.COLUMN_SIZE)

    private fun row(c: MatrixCursor, f: File) {
        val dir = f.isDirectory
        val flags = Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_WRITE or (if (dir) Document.FLAG_DIR_SUPPORTS_CREATE else 0)
        c.addRow(arrayOf(id(f), if (f == base) "Music" else f.name, if (dir) Document.MIME_TYPE_DIR else "application/octet-stream", flags, f.length()))
    }

    override fun onCreate() = true


    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS)).apply {
        addRow(arrayOf("root", "root", "Music", Root.FLAG_SUPPORTS_CREATE))
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val f = file(documentId); if (!f.exists()) throw FileNotFoundException(documentId)
        return MatrixCursor(projection ?: docCols).also { c -> MatrixCursor(docCols).also { row(it, f) }.let { full -> copy(full, c) } }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val full = MatrixCursor(docCols)
        file(parentDocumentId).listFiles()?.sortedBy { it.name }?.forEach { row(full, it) }
        return MatrixCursor(projection ?: docCols).also { copy(full, it) }
    }

    private fun copy(from: MatrixCursor, to: MatrixCursor) {
        from.moveToPosition(-1)
        while (from.moveToNext()) to.addRow(to.columnNames.map { from.getString(from.getColumnIndexOrThrow(it)) })
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String) =
        documentId.startsWith("$parentDocumentId/")

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val parent = file(parentDocumentId)
        var f = File(parent, displayName); var k = 1
        while (f.exists()) f = File(parent, "$displayName ($k)").also { k++ }
        if (mimeType == Document.MIME_TYPE_DIR) f.mkdirs() else f.createNewFile()
        return id(f)
    }

    override fun deleteDocument(documentId: String) { file(documentId).deleteRecursively() }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(documentId), ParcelFileDescriptor.parseMode(mode))
}
