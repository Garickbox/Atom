package com.garickbox.atom

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.mesh.core.InAppLogger
import java.io.File

/**
 * Фоновый сборщик папок SAF / Direct для добавления в PlaylistManager без нагрузки на Main-поток.
 */
object PlaylistFolderHelper {

    data class FolderStats(
        val fileCount: Int,
        val totalBytes: Long
    )

    fun collectFolderStats(
        ctx: Context,
        isDirect: Boolean,
        treeUri: Uri?,
        docId: String
    ): FolderStats {
        if (isDirect) {
            var n = 0
            var sz = 0L
            try {
                File(docId).walkTopDown().filter { it.isFile }.forEach { f ->
                    n++
                    sz += f.length()
                }
            } catch (_: Exception) {}
            return FolderStats(n, sz)
        }
        if (treeUri == null) return FolderStats(0, 0L)
        var n = 0
        var sz = 0L
        val cr = ctx.applicationContext.contentResolver
        fun walk(parentId: String) {
            try {
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
                cr.query(
                    childrenUri,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_SIZE
                    ),
                    null,
                    null,
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val mime = c.getString(1) ?: ""
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            walk(id)
                        } else {
                            n++
                            sz += if (c.isNull(2)) 0L else c.getLong(2)
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        walk(docId)
        return FolderStats(n, sz)
    }

    fun collectFolderItems(
        ctx: Context,
        isDirect: Boolean,
        treeUri: Uri?,
        docId: String,
        folderName: String,
        sourceMode: String,
        withPrefix: Boolean
    ): List<PlaylistManager.Item> {
        val out = mutableListOf<PlaylistManager.Item>()
        if (isDirect) {
            try {
                val base = File(docId)
                base.walkTopDown().filter { it.isFile }.forEach { f ->
                    val relFile = f.relativeTo(base).path.replace("\\", "/")
                    val rel = if (withPrefix) "$folderName/$relFile" else relFile
                    out.add(
                        PlaylistManager.Item(
                            uri = Uri.fromFile(f),
                            name = f.name,
                            sizeBytes = f.length(),
                            relativePath = rel,
                            source = "direct",
                            packageName = null
                        )
                    )
                }
            } catch (e: Exception) {
                InAppLogger.err("PlaylistFolder", "collectDirect: ${e.message}")
            }
            return out
        }
        if (treeUri == null) return out
        val cr = ctx.applicationContext.contentResolver
        fun walk(parentId: String, path: String) {
            try {
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
                cr.query(
                    childrenUri,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_SIZE
                    ),
                    null,
                    null,
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val name = c.getString(1) ?: continue
                        val mime = c.getString(2) ?: ""
                        val size = if (c.isNull(3)) 0L else c.getLong(3)
                        val rel = if (path.isBlank()) name else "$path/$name"
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            walk(id, rel)
                        } else {
                            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                            val finalRel = if (withPrefix) "$folderName/$rel" else rel
                            out.add(
                                PlaylistManager.Item(
                                    uri = docUri,
                                    name = name,
                                    sizeBytes = size,
                                    relativePath = finalRel,
                                    source = sourceMode,
                                    packageName = null
                                )
                            )
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        walk(docId, "")
        return out
    }
}
