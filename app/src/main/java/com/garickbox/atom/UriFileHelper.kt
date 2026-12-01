package com.garickbox.atom

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.mesh.core.InAppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.MessageDigest

/**
 * Утилиты работы с file:// и content:// URI: получение имени, размера,
 * потоковый SHA-256 и единый seekable FileInputStream без дублирования.
 */
object UriFileHelper {

    fun displayName(ctx: Context, uri: Uri): String? {
        if (uri.scheme == "file") {
            val path = uri.path ?: return null
            return File(path).name.ifBlank { "file" }
        }
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c: Cursor ->
                    if (c.moveToFirst()) {
                        val name = c.getString(0)
                        if (!name.isNullOrBlank()) return name
                    }
                }
        } catch (_: Exception) {}

        try {
            ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                ?.use { c: Cursor ->
                    if (c.moveToFirst()) {
                        val name = c.getString(0)
                        if (!name.isNullOrBlank()) return name
                    }
                }
        } catch (_: Exception) {}

        try {
            val id = uri.lastPathSegment?.toLongOrNull()
            if (id != null && id > 0) {
                ctx.contentResolver.query(
                    MediaStore.Files.getContentUri("external"),
                    arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                    "_id = ?",
                    arrayOf(id.toString()),
                    null
                )?.use { c: Cursor ->
                    if (c.moveToFirst()) {
                        val name = c.getString(0)
                        if (!name.isNullOrBlank()) {
                            InAppLogger.nfc("UriFileHelper", "name from MediaStore ID=$id -> $name")
                            return name
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        return uri.lastPathSegment
    }

    fun fileSize(ctx: Context, uri: Uri): Long {
        if (uri.scheme == "file") {
            return try {
                File(uri.path ?: return 0L).length()
            } catch (_: Exception) {
                0L
            }
        }
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { c: Cursor ->
                    if (c.moveToFirst()) {
                        val sz = c.getLong(0)
                        if (sz > 0L) return sz
                    }
                }
        } catch (_: Exception) {}
        return 0L
    }

    suspend fun computeSha256(ctx: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        try {
            val md = MessageDigest.getInstance("SHA-256")
            val input: InputStream? = if (uri.scheme == "file") {
                val f = File(uri.path ?: "")
                if (f.exists()) FileInputStream(f) else null
            } else {
                ctx.contentResolver.openInputStream(uri)
            }
            input?.use { inp ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    val r = inp.read(buf)
                    if (r <= 0) break
                    md.update(buf, 0, r)
                }
            } ?: run {
                InAppLogger.err("UriFileHelper", "cannot open for hash: $uri")
                return@withContext null
            }
            md.digest().joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            InAppLogger.err("UriFileHelper", "hash error $uri: ${e.message}")
            null
        }
    }

    inline fun <T> useSeekableStream(ctx: Context, uri: Uri, block: (FileInputStream) -> T): T {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: "")
            if (!f.exists()) throw FileNotFoundException("file:// not found: $uri")
            return FileInputStream(f).use(block)
        }
        val pfd = ctx.contentResolver.openFileDescriptor(uri, "r")
            ?: throw FileNotFoundException("cannot open descriptor: $uri")
        return pfd.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).use(block)
        }
    }
}
