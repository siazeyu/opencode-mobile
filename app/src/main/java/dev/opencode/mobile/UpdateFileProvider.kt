package dev.opencode.mobile

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Read-only provider for the downloaded update APK.
 *
 * DownloadManager may return a `file://` URI for a destination in the app's
 * external files directory. Passing that to the package installer throws
 * FileUriExposedException on Android 7+, so the installer always receives a
 * content URI backed by this provider. The activity grants it read access with
 * FLAG_GRANT_READ_URI_PERMISSION.
 */
class UpdateFileProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = APK_MIME

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("update APK is read-only")
        val ctx = context ?: throw FileNotFoundException("provider detached")
        val name = uri.lastPathSegment
            ?.takeIf { it.matches(APK_NAME) }
            ?: throw FileNotFoundException("invalid update APK name")
        val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: ctx.filesDir
        val root = runCatching { dir.canonicalFile }.getOrNull()
            ?: throw FileNotFoundException("download directory unavailable")
        val file = runCatching { File(root, name).canonicalFile }.getOrNull()
            ?: throw FileNotFoundException("invalid update APK path")
        if (file.parentFile != root || !file.isFile) {
            throw FileNotFoundException("update APK not found")
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        private const val APK_MIME = "application/vnd.android.package-archive"
        private val APK_NAME = Regex("[A-Za-z0-9._-]{1,80}\\.apk")

        fun authority(context: Context): String = "${context.packageName}.updates"

        fun uriFor(context: Context, file: File): Uri = Uri.Builder()
            .scheme("content")
            .authority(authority(context))
            .appendPath(file.name)
            .build()
    }
}
