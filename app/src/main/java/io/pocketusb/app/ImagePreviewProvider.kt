package io.pocketusb.app

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.util.Locale

class ImagePreviewProvider : ContentProvider() {
    override fun onCreate() = true

    override fun getType(uri: Uri): String {
        val extension = file(uri).extension.lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read-only")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val target = file(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(cols).apply {
            addRow(cols.map { name -> when (name) {
                OpenableColumns.DISPLAY_NAME -> target.name
                OpenableColumns.SIZE -> target.length()
                else -> null
            } })
        }
    }

    private fun file(uri: Uri): File {
        val parts = uri.pathSegments
        if (parts.size != 2 || !parts[0].matches(Regex("[a-f0-9-]{36}")) ||
            parts[1].isEmpty() || parts[1] in listOf(".", "..") || '/' in parts[1]) throw FileNotFoundException()
        val parent = File(requireNotNull(context).cacheDir, "previews").canonicalFile
        val target = File(File(parent, parts[0]), parts[1]).canonicalFile
        if (target.parentFile?.parentFile != parent || !target.isFile) throw FileNotFoundException()
        return target
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
