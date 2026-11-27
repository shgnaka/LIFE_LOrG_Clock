package com.example.orgclock.data

import android.database.Cursor
import android.provider.DocumentsContract.Document
import kotlinx.datetime.Instant

internal val orgDocumentListProjection = arrayOf(
    Document.COLUMN_DOCUMENT_ID,
    Document.COLUMN_MIME_TYPE,
    Document.COLUMN_DISPLAY_NAME,
    Document.COLUMN_LAST_MODIFIED,
)

/**
 * Returns null when the provider did not return the requested metadata, in
 * which case the caller can resolve each document using the legacy path.
 */
internal fun readOrgDocumentEntries(
    cursor: Cursor,
    include: (String) -> Boolean,
    fileIdForDocument: (String) -> String,
): List<OrgFileEntry>? {
    val idIndex = cursor.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
    val mimeIndex = cursor.getColumnIndex(Document.COLUMN_MIME_TYPE)
    val nameIndex = cursor.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
    val modifiedIndex = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
    if (idIndex < 0 || mimeIndex < 0 || nameIndex < 0 || modifiedIndex < 0) return null

    val entries = mutableListOf<OrgFileEntry>()
    while (cursor.moveToNext()) {
        val mime = cursor.getString(mimeIndex)
        if (mime.isNullOrEmpty()) return null
        if (mime == Document.MIME_TYPE_DIR) continue
        val name = cursor.getString(nameIndex) ?: return null
        if (!include(name)) continue
        val id = cursor.getString(idIndex) ?: return null
        val modified = if (cursor.isNull(modifiedIndex)) null else cursor.getLong(modifiedIndex)
        entries += OrgFileEntry(
            fileId = fileIdForDocument(id),
            displayName = name,
            modifiedAt = modified?.takeIf { it > 0 }?.let(Instant::fromEpochMilliseconds),
        )
    }
    return entries.sortedByDescending { it.modifiedAt?.toEpochMilliseconds() ?: Long.MIN_VALUE }
}
