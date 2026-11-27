package com.example.orgclock.data

import android.database.Cursor
import android.provider.DocumentsContract.Document
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.lang.reflect.Proxy

class OrgDocumentListingTest {
    @Test
    fun listUsesProjectedMetadataFiltersAndSortsLikeLegacyListing() {
        val rows = listOf(
            listOf("old", "text/plain", "2026-01-01.org", 1L),
            listOf("dir", Document.MIME_TYPE_DIR, "directory.org", 10L),
            listOf("hidden", "text/plain", OrgFileNames.TEMPLATE_FILE_NAME, 10L),
            listOf("unknown", "text/plain", "2026-01-03.org", null),
            listOf("other", "text/plain", "notes.txt", 10L),
            listOf("latest", "text/plain", "2026-01-04.ORG", 5L),
            listOf("zero", "text/plain", "2026-01-02.org", 0L),
        )
        val listed = checkNotNull(
            readOrgDocumentEntries(fakeCursor(rows), OrgFileNames::isVisibleOrgFileName) { "tree:/$it" },
        )
        assertEquals(listOf("tree:/latest", "tree:/old", "tree:/unknown", "tree:/zero"), listed.map { it.fileId })
        assertEquals(listOf("2026-01-04.ORG", "2026-01-01.org", "2026-01-03.org", "2026-01-02.org"), listed.map { it.displayName })
        assertEquals(listOf(5L, 1L, null, null), listed.map { it.modifiedAt?.toEpochMilliseconds() })
    }

    @Test
    fun templateListingCanSelectHiddenTemplate() {
        val rows = listOf(listOf("template", "text/plain", OrgFileNames.TEMPLATE_FILE_NAME, 5L))
        val listed = checkNotNull(
            readOrgDocumentEntries(fakeCursor(rows), { it.endsWith(".org", ignoreCase = true) }) { it },
        )
        assertEquals(listOf("template"), listed.map { it.fileId })
    }

    @Test
    fun missingRequiredMetadataTriggersLegacyLookupInsteadOfPartialResults() {
        val rows = listOf(
            listOf("visible", "text/plain", "first.org", 1L),
            listOf("incomplete", null, "second.org", 2L),
        )
        assertNull(readOrgDocumentEntries(fakeCursor(rows), { true }) { it })
        assertNull(
            readOrgDocumentEntries(
                fakeCursor(emptyList(), orgDocumentListProjection.dropLast(1)),
                { true },
            ) { it },
        )
    }

    @Test
    fun emptyDirectoryReturnsEmptyListWithoutFallback() {
        assertEquals(emptyList<OrgFileEntry>(), readOrgDocumentEntries(fakeCursor(emptyList()), { true }) { it })
    }

    // Use a Java-backed fake so these local tests also run with the Android SDK stub JAR.
    private fun fakeCursor(
        rows: List<List<Any?>>,
        columns: List<String> = orgDocumentListProjection.toList(),
    ): Cursor {
        var row = -1
        return Proxy.newProxyInstance(Cursor::class.java.classLoader, arrayOf(Cursor::class.java)) { _, method, args ->
            when (method.name) {
                "getColumnIndex" -> columns.indexOf(args!![0] as String)
                "moveToNext" -> ++row < rows.size
                "isNull" -> rows[row][args!![0] as Int] == null
                "getString" -> rows[row][args!![0] as Int] as String?
                "getLong" -> rows[row][args!![0] as Int] as Long
                else -> error("Unexpected Cursor method: ${method.name}")
            }
        } as Cursor
    }
}
