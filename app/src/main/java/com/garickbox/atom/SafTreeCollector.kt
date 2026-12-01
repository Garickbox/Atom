package com.garickbox.atom

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Асинхронный сбор файлов из SAF OpenDocumentTree в Dispatchers.IO
 * с сохранением относительных путей выбранной папки.
 */
object SafTreeCollector {

    suspend fun collect(
        ctx: Context,
        treeUri: Uri,
        maxFiles: Int = 501
    ): List<Pair<Uri, String>> = withContext(Dispatchers.IO) {
        val result = mutableListOf<Pair<Uri, String>>()
        val rootDocId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            return@withContext emptyList()
        }

        val docPathFromId = rootDocId.substringAfter(":", rootDocId).trim('/')
        val selectedFolderName = when {
            docPathFromId.contains("/") -> docPathFromId.substringAfterLast('/')
            docPathFromId.equals("Download", ignoreCase = true) ||
                docPathFromId.equals("Downloads", ignoreCase = true) ||
                docPathFromId.isBlank() -> ""
            else -> docPathFromId
        }

        fun walk(parentId: String, relPrefix: String) {
            if (result.size >= maxFiles) return
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            try {
                ctx.contentResolver.query(
                    childrenUri,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE
                    ),
                    null,
                    null,
                    null
                )?.use { cur ->
                    while (cur.moveToNext() && result.size < maxFiles) {
                        val id = cur.getString(0) ?: continue
                        val name = cur.getString(1) ?: continue
                        val mime = cur.getString(2) ?: ""
                        val newPath = if (relPrefix.isBlank()) name else "$relPrefix/$name"
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            walk(id, newPath)
                        } else {
                            val itemUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                            result.add(itemUri to newPath)
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        walk(rootDocId, selectedFolderName)
        result
    }
}
