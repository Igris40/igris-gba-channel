package com.igris.gbaemu

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Minimal read-only ContentProvider that hands our own files to the
 * system package installer (downloaded update APK) and to share-sheet
 * targets (debug bundles) via content:// URIs — the framework-only
 * stand-in for AndroidX FileProvider, which is not available offline.
 *
 * URI shape: content://com.igris.gbaemu.files/<bucket>/<relative path…>
 * where <bucket> is a direct subdirectory of filesDir ("updates" or
 * "debug"). Paths are canonicalized and confined to the bucket dir.
 */
class FileShareProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    private fun resolve(uri: Uri): File? {
        val ctx = context ?: return null
        val segments = uri.pathSegments
        if (segments.size < 2) return null
        val bucket = segments[0]
        if (bucket != "updates" && bucket != "debug") return null
        val base = File(ctx.filesDir, bucket)
        val rel = segments.drop(1).joinToString("/")
        if (rel.isEmpty()) return null
        val file = File(base, rel)
        val canonBase = base.canonicalPath
        val canonFile = file.canonicalPath
        if (!canonFile.startsWith(canonBase + File.separator)) return null
        return file
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = resolve(uri) ?: throw FileNotFoundException(uri.toString())
        if (!file.isFile) throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String {
        val name = uri.lastPathSegment ?: ""
        return when {
            name.endsWith(".apk", ignoreCase = true) ->
                "application/vnd.android.package-archive"
            name.endsWith(".txt", ignoreCase = true) -> "text/plain"
            name.endsWith(".ss1", ignoreCase = true) -> "application/octet-stream"
            else -> "application/octet-stream"
        }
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
}
