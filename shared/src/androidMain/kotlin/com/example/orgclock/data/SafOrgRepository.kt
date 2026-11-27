package com.example.orgclock.data

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.example.orgclock.model.OrgDocument
import com.example.orgclock.presentation.RootReference
import com.example.orgclock.template.TemplateAvailability
import com.example.orgclock.template.TemplateAutoGenerationRepository
import com.example.orgclock.template.TemplateFileStatus
import com.example.orgclock.template.TemplateGenerationFailureKind
import com.example.orgclock.template.TemplateGenerationResult
import com.example.orgclock.template.TemplateReferenceMode
import com.example.orgclock.time.toKotlinInstant
import com.example.orgclock.time.toKotlinLocalDateCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

class SafOrgRepository(
    private val context: Context,
    private val backupPolicy: BackupPolicyConfig = BackupPolicyConfig(),
) : ClockRepository, RootAccessGateway, TemplateAutoGenerationRepository {
    private val resolver: ContentResolver = context.contentResolver
    private var root: DocumentFile? = null
    private val lastClockBackupByFileId = mutableMapOf<String, Long>()

    override suspend fun openRoot(rootReference: RootReference): Result<Unit> =
        openRoot(rootReference, fromPicker = false)

    // Only an explicit folder picker selection can turn a transient Android grant into a durable one.
    suspend fun openPickedRoot(rootReference: RootReference): Result<Unit> =
        openRoot(rootReference, fromPicker = true)

    private suspend fun openRoot(rootReference: RootReference, fromPicker: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val uri = Uri.parse(rootReference.rawValue)
            val rootDoc = DocumentFile.fromTreeUri(context, uri)
                ?: throw IllegalArgumentException("Invalid tree uri")
            val hasSavedAccess = resolver.persistedUriPermissions.any {
                it.uri == uri && it.isReadPermission && it.isWritePermission
            }
            if (!hasSavedAccess) {
                if (!fromPicker) throw SecurityException("Saved folder access was not found. Select the folder again to grant access.")
                resolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            require(rootDoc.isDirectory) { "Selected uri must be a directory." }
            root = rootDoc
            Unit
        }.onFailure { if (it is CancellationException) throw it }
    }

    override suspend fun loadDaily(date: LocalDate): Result<OrgDocument> = withContext(Dispatchers.IO) {
        runCatching {
            val rootDoc = root ?: throw IllegalStateException("Root is not opened")
            val name = OrgPaths.dailyFileName(date)
            val file = rootDoc.findFile(name)
            val rawText = if (file == null) {
                null
            } else {
                readText(file.uri)
            }
            val lines = if (rawText == null) {
                emptyList()
            } else {
                parseLines(rawText)
            }
            val canonicalText = canonicalText(lines)
            OrgDocument(date = date, lines = lines, hash = hash(canonicalText))
        }
    }

    override suspend fun saveDaily(date: LocalDate, lines: List<String>, expectedHash: String): SaveResult =
        withContext(Dispatchers.IO) {
            runCatching {
                val rootDoc = root ?: return@withContext SaveResult.ValidationError("Root is not opened")
                val name = OrgPaths.dailyFileName(date)
                val existing = rootDoc.findFile(name)
                val existingRawText = existing?.let { readText(it.uri) }
                val existingLines = existingRawText?.let { parseLines(it) } ?: emptyList()

                val existingHash = hash(canonicalText(existingLines))
                if (existingHash != expectedHash) {
                    return@withContext SaveResult.Conflict("File changed by another process.")
                }

                createBackupIfNeeded(rootDoc, name, existingRawText.orEmpty())

                val target = existing ?: createDocumentExactName(rootDoc, name)
                    ?: return@withContext SaveResult.IoError("Failed to create file: $name")
                val lineSeparator = existingRawText?.let { detectLineSeparator(it) } ?: "\n"
                val keepTrailingNewline = existingRawText?.endsWith('\n') ?: false
                val outputText = formatOutputText(lines, lineSeparator, keepTrailingNewline)
                resolver.openOutputStream(target.uri, "wt").use { output ->
                    requireNotNull(output) { "Cannot open output file: $name" }
                    val writer = OutputStreamWriter(output)
                    writer.write(outputText)
                    writer.flush()
                }
                val roundTripRawText = readText(target.uri)
                    ?: return@withContext SaveResult.IoError("Cannot verify written file")
                val roundTripLines = parseLines(roundTripRawText)
                if (canonicalText(roundTripLines) != canonicalText(lines)) {
                    return@withContext SaveResult.RoundTripMismatch("Saved file contents changed after round-trip verification")
                }
                SaveResult.Success
            }.getOrElse {
                SaveResult.IoError(it.message ?: "Unknown I/O error")
            }
        }

    override suspend fun listOrgFiles(): Result<List<OrgFileEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val rootDoc = root ?: throw IllegalStateException("Root is not opened")
            listOrgEntries(rootDoc) { name -> OrgFileNames.isVisibleOrgFileName(name) }
        }
    }

    override suspend fun listTemplateCandidateFiles(): Result<List<OrgFileEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val rootDoc = root ?: throw IllegalStateException("Root is not opened")
            listOrgEntries(rootDoc) { name -> name.endsWith(".org", ignoreCase = true) }
                .sortedWith(
                    compareByDescending<OrgFileEntry> { OrgFileNames.isTemplateFileName(it.displayName) }
                        .thenByDescending { it.modifiedAt?.toEpochMilliseconds() ?: Long.MIN_VALUE },
                )
        }
    }

    override suspend fun loadFile(fileId: String): Result<OrgDocument> = withContext(Dispatchers.IO) {
        runCatching {
            val rootDoc = root ?: throw IllegalStateException("Root is not opened")
            val file = resolveFileById(rootDoc, fileId) ?: throw IllegalArgumentException("File not found")
            val rawText = readText(file.uri)
            val lines = parseLines(rawText)
            val date = parseDateFromFileName(file.name)
            OrgDocument(date = date, lines = lines, hash = hash(canonicalText(lines)))
        }
    }

    override suspend fun saveFile(
        fileId: String,
        lines: List<String>,
        expectedHash: String,
        writeIntent: FileWriteIntent,
    ): SaveResult =
        withContext(Dispatchers.IO) {
            runCatching {
                val rootDoc = root ?: return@withContext SaveResult.ValidationError("Root is not opened")
                val target = resolveFileById(rootDoc, fileId)
                    ?: return@withContext SaveResult.ValidationError("File not found")
                val fileName = target.name ?: return@withContext SaveResult.ValidationError("Invalid file name")
                val existingRawText = readText(target.uri)
                val existingLines = parseLines(existingRawText)
                val existingHash = hash(canonicalText(existingLines))
                if (existingHash != expectedHash) {
                    return@withContext SaveResult.Conflict("File changed by another process.")
                }

                val nowMs = System.currentTimeMillis()
                val shouldBackup = shouldCreateBackup(fileId, writeIntent, nowMs)
                if (shouldBackup) {
                    val backupCreated = createBackupIfNeeded(rootDoc, fileName, existingRawText)
                    if (backupCreated && writeIntent == FileWriteIntent.ClockMutation) {
                        synchronized(lastClockBackupByFileId) {
                            lastClockBackupByFileId[fileId] = nowMs
                        }
                    }
                }

                val lineSeparator = detectLineSeparator(existingRawText)
                val keepTrailingNewline = existingRawText.endsWith('\n')
                val outputText = formatOutputText(lines, lineSeparator, keepTrailingNewline)

                resolver.openOutputStream(target.uri, "wt").use { output ->
                    requireNotNull(output) { "Cannot open output file: $fileName" }
                    val writer = OutputStreamWriter(output)
                    writer.write(outputText)
                    writer.flush()
                }
                val roundTripRawText = readText(target.uri)
                    ?: return@withContext SaveResult.IoError("Cannot verify written file")
                val roundTripLines = parseLines(roundTripRawText)
                if (canonicalText(roundTripLines) != canonicalText(lines)) {
                    return@withContext SaveResult.RoundTripMismatch("Saved file contents changed after round-trip verification")
                }

                SaveResult.Success
            }.getOrElse {
                SaveResult.IoError(it.message ?: "Unknown I/O error")
            }
        }

    suspend fun loadTemplate(templateFileUri: String? = null): Result<OrgDocument> = withContext(Dispatchers.IO) {
        runCatching {
            val rootDoc = root ?: throw IllegalStateException("Root is not opened")
            val file = resolveTemplateFile(rootDoc, templateFileUri)
            val rawText = file?.let { readText(it.uri) }
            val lines = rawText?.let(::parseLines).orEmpty()
            OrgDocument(
                date = parseDateFromFileName(file?.name ?: OrgFileNames.TEMPLATE_FILE_NAME),
                lines = lines,
                hash = hash(canonicalText(lines)),
            )
        }
    }

    suspend fun saveTemplate(
        lines: List<String>,
        expectedHash: String,
        templateFileUri: String? = null,
    ): SaveResult = withContext(Dispatchers.IO) {
        runCatching {
            val rootDoc = root ?: return@withContext SaveResult.ValidationError("Root is not opened")
            val existing = resolveTemplateFile(rootDoc, templateFileUri)
            val fileName = existing?.name ?: OrgFileNames.TEMPLATE_FILE_NAME
            if (templateFileUri != null && existing == null) {
                return@withContext SaveResult.ValidationError("Template file not found")
            }
            val existingRawText = existing?.let { readText(it.uri) }
            val existingLines = existingRawText?.let(::parseLines).orEmpty()
            val existingHash = hash(canonicalText(existingLines))
            if (existingHash != expectedHash) {
                return@withContext SaveResult.Conflict("File changed by another process.")
            }

            val target = existing ?: createDocumentExactName(rootDoc, fileName)
                ?: return@withContext SaveResult.IoError("Failed to create file: $fileName")
            val lineSeparator = existingRawText?.let(::detectLineSeparator) ?: "\n"
            val keepTrailingNewline = existingRawText?.endsWith('\n') ?: false
            val outputText = formatOutputText(lines, lineSeparator, keepTrailingNewline)
            resolver.openOutputStream(target.uri, "wt").use { output ->
                requireNotNull(output) { "Cannot open output file: $fileName" }
                val writer = OutputStreamWriter(output)
                writer.write(outputText)
                writer.flush()
            }
            val roundTripRawText = readText(target.uri)
                ?: return@withContext SaveResult.IoError("Cannot verify written file")
            val roundTripLines = parseLines(roundTripRawText)
            if (canonicalText(roundTripLines) != canonicalText(lines)) {
                return@withContext SaveResult.RoundTripMismatch("Saved file contents changed after round-trip verification")
            }
            SaveResult.Success
        }.getOrElse {
            SaveResult.IoError(it.message ?: "Unknown I/O error")
        }
    }

    suspend fun inspectTemplateFile(templateFileUri: String? = null): Result<TemplateFileStatus> =
        withContext(Dispatchers.IO) {
            runCatching {
                val rootDoc = root ?: throw IllegalStateException("Root is not opened")
                val file = resolveTemplateFile(rootDoc, templateFileUri)
                val referenceMode = if (templateFileUri != null) {
                    TemplateReferenceMode.Explicit
                } else {
                    TemplateReferenceMode.LegacyHiddenFile
                }
                if (file == null) {
                    return@runCatching TemplateFileStatus(
                        availability = TemplateAvailability.Missing,
                        referenceMode = referenceMode,
                        fileId = templateFileUri,
                        displayName = templateDisplayName(templateFileUri, null),
                    )
                }
                runCatching { readText(file.uri) }.fold(
                    onSuccess = {
                        TemplateFileStatus(
                            availability = TemplateAvailability.Available,
                            referenceMode = referenceMode,
                            fileId = file.uri.toString(),
                            displayName = templateDisplayName(templateFileUri, file.name),
                        )
                    },
                    onFailure = { error ->
                        TemplateFileStatus(
                            availability = TemplateAvailability.Unreadable,
                            referenceMode = referenceMode,
                            fileId = file.uri.toString(),
                            displayName = templateDisplayName(templateFileUri, file.name),
                            detailMessage = error.message ?: "Template read failed",
                        )
                    },
                )
            }
        }

    override suspend fun createDailyFromTemplateIfMissing(
        date: LocalDate,
        templateFileUri: String?,
    ): Result<TemplateGenerationResult> = withContext(Dispatchers.IO) {
        runCatching {
            val rootDoc = root ?: throw IllegalStateException("Root is not opened")
            val dailyName = OrgPaths.dailyFileName(date)
            if (rootDoc.findFile(dailyName) != null) {
                return@runCatching TemplateGenerationResult.SkippedDailyAlreadyExists
            }

            val templateStatus = inspectTemplateFile(templateFileUri).getOrThrow()
            if (templateStatus.availability == TemplateAvailability.Missing) {
                return@runCatching TemplateGenerationResult.Failed(
                    reason = "Template file is missing",
                    kind = TemplateGenerationFailureKind.TemplateMissing,
                    templateStatus = templateStatus,
                )
            }
            if (templateStatus.availability == TemplateAvailability.Unreadable) {
                return@runCatching TemplateGenerationResult.Failed(
                    reason = templateStatus.detailMessage ?: "Template file is unreadable",
                    kind = TemplateGenerationFailureKind.TemplateUnreadable,
                    templateStatus = templateStatus,
                )
            }

            val templateDoc = loadTemplate(templateFileUri).getOrThrow()
            if (templateDoc.lines.isEmpty()) {
                return@runCatching TemplateGenerationResult.Failed(
                    reason = "Template file is empty",
                    kind = TemplateGenerationFailureKind.TemplateUnreadable,
                    templateStatus = templateStatus,
                )
            }

            val expectedHash = expectedHashForMissingDocument()
            saveResultToTemplateGenerationResult(
                save = saveDaily(date, templateDoc.lines, expectedHash = expectedHash),
                templateStatus = templateStatus,
            )
        }
    }

    override suspend fun hasDailyFile(date: LocalDate): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val rootDoc = root ?: throw IllegalStateException("Root is not opened")
            rootDoc.findFile(OrgPaths.dailyFileName(date)) != null
        }
    }

    private fun resolveTemplateFile(rootDoc: DocumentFile, templateFileUri: String?): DocumentFile? {
        return if (templateFileUri.isNullOrBlank()) {
            rootDoc.findFile(OrgFileNames.TEMPLATE_FILE_NAME)
        } else {
            resolveFileById(rootDoc, templateFileUri)
        }
    }

    private fun templateDisplayName(templateFileUri: String?, fileName: String?): String {
        return fileName
            ?: templateFileUri?.substringAfterLast('/')
            ?: OrgFileNames.TEMPLATE_FILE_NAME
    }

    private fun shouldCreateBackup(fileId: String, writeIntent: FileWriteIntent, nowMs: Long): Boolean {
        if (writeIntent == FileWriteIntent.UserEdit) return true
        val lastClockBackupAt = synchronized(lastClockBackupByFileId) {
            lastClockBackupByFileId[fileId]
        }
        return shouldCreateClockBackup(
            lastClockBackupAtMs = lastClockBackupAt,
            nowMs = nowMs,
            clockBackupIntervalMs = backupPolicy.clockBackupIntervalMs,
        )
    }

    private fun createBackupIfNeeded(rootDoc: DocumentFile, fileName: String, existingRawText: String): Boolean {
        if (existingRawText.isEmpty()) return false

        val stamp = ZonedDateTime.now(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
        val backupName = ".${fileName}.bak.$stamp"
        val backup = createDocumentExactName(rootDoc, backupName) ?: return false

        resolver.openOutputStream(backup.uri, "wt").use { output ->
            if (output != null) {
                val writer = OutputStreamWriter(output)
                writer.write(existingRawText)
                writer.flush()
            }
        }

        val backupPrefix = ".${fileName}.bak."
        val backups = listOrgEntries(rootDoc) { it.startsWith(backupPrefix) }
            .sortedByDescending { it.displayName }

        backupsToPrune(backups, backupPolicy.backupGenerations).forEach { entry ->
            DocumentFile.fromSingleUri(context, Uri.parse(entry.fileId))?.delete()
        }
        return true
    }

    private fun hash(text: String): String = orgTextSha256(text)

    private fun readText(uri: Uri): String {
        resolver.openInputStream(uri).use { input ->
            requireNotNull(input) { "Cannot open file: $uri" }
            return input.bufferedReader().use { it.readText() }
        }
    }

    private fun parseLines(rawText: String): List<String> {
        if (rawText.isEmpty()) return emptyList()
        return rawText
            .split('\n')
            .map { it.removeSuffix("\r") }
            .let { lines ->
                if (lines.isNotEmpty() && lines.last().isEmpty()) lines.dropLast(1) else lines
            }
    }

    private fun canonicalText(lines: List<String>): String = lines.joinToString("\n")

    private fun listOrgEntries(rootDoc: DocumentFile, include: (String) -> Boolean): List<OrgFileEntry> {
        // DocumentFile.listFiles returns IDs only. Reading attributes from each child
        // can otherwise issue several ContentProvider queries per file.
        val bulkEntries = try {
            val parentUri = rootDoc.uri
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(
                parentUri,
                DocumentsContract.getDocumentId(parentUri),
            )
            resolver.query(children, orgDocumentListProjection, null, null, null)?.use { cursor ->
                readOrgDocumentEntries(cursor, include) { documentId ->
                    DocumentsContract.buildDocumentUriUsingTree(parentUri, documentId).toString()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            // Older or custom providers may reject a multi-column projection.
            null
        }
        return bulkEntries ?: listOrgEntriesIndividually(rootDoc, include)
    }

    private fun listOrgEntriesIndividually(
        rootDoc: DocumentFile,
        include: (String) -> Boolean,
    ): List<OrgFileEntry> {
        return rootDoc.listFiles()
            .asSequence()
            .filter { it.isFile }
            .mapNotNull { file ->
                val name = file.name ?: return@mapNotNull null
                if (!include(name)) return@mapNotNull null
                OrgFileEntry(
                    fileId = file.uri.toString(),
                    displayName = name,
                    modifiedAt = file.lastModified().takeIf { it > 0 }?.let {
                        java.time.Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toKotlinInstant()
                    },
                )
            }
            .sortedByDescending { it.modifiedAt?.toEpochMilliseconds() ?: Long.MIN_VALUE }
            .toList()
    }

    private fun detectLineSeparator(rawText: String): String {
        return if (rawText.contains("\r\n")) "\r\n" else "\n"
    }

    private fun formatOutputText(lines: List<String>, lineSeparator: String, trailingNewline: Boolean): String {
        val body = lines.joinToString(lineSeparator)
        if (body.isEmpty()) return body
        return if (trailingNewline) body + lineSeparator else body
    }

    private fun createDocumentExactName(rootDoc: DocumentFile, displayName: String): DocumentFile? {
        val createdUri = DocumentsContract.createDocument(
            resolver,
            rootDoc.uri,
            "application/octet-stream",
            displayName,
        ) ?: return null
        return DocumentFile.fromSingleUri(context, createdUri)
    }

    private fun resolveFileById(rootDoc: DocumentFile, fileId: String): DocumentFile? {
        val uri = runCatching { Uri.parse(fileId) }.getOrNull() ?: return null
        if (!isUriUnderRoot(rootDoc.uri, uri)) return null
        val file = DocumentFile.fromSingleUri(context, uri) ?: return null
        return file.takeIf { it.exists() && it.isFile }
    }

    private fun isUriUnderRoot(rootUri: Uri, fileUri: Uri): Boolean {
        val rootDocumentId = runCatching { DocumentsContract.getTreeDocumentId(rootUri) }
            .getOrNull()
            ?: return false
        val fileDocumentId = runCatching { DocumentsContract.getDocumentId(fileUri) }
            .getOrNull()
            ?: return false
        return fileDocumentId == rootDocumentId || fileDocumentId.startsWith("$rootDocumentId/")
    }

    private fun parseDateFromFileName(name: String?): LocalDate {
        if (name == null) return java.time.LocalDate.now(ZoneId.systemDefault()).toKotlinLocalDateCompat()
        val raw = name.removeSuffix(".org")
        return runCatching { java.time.LocalDate.parse(raw).toKotlinLocalDateCompat() }
            .getOrElse { java.time.LocalDate.now(ZoneId.systemDefault()).toKotlinLocalDateCompat() }
    }

    companion object
}

internal fun expectedHashForMissingDocument(): String = orgTextSha256("")

internal fun orgTextSha256(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
    val hex = "0123456789abcdef"
    return buildString(digest.size * 2) {
        for (byte in digest) {
            val value = byte.toInt() and 0xff
            append(hex[value ushr 4])
            append(hex[value and 0xf])
        }
    }
}

internal fun saveResultToTemplateGenerationResult(
    save: SaveResult,
    templateStatus: TemplateFileStatus,
): TemplateGenerationResult {
    return when (save) {
        SaveResult.Success -> TemplateGenerationResult.Generated
        is SaveResult.Conflict -> TemplateGenerationResult.Failed(
            reason = save.reason,
            kind = TemplateGenerationFailureKind.SaveFailed,
            templateStatus = templateStatus,
        )
        is SaveResult.ValidationError -> TemplateGenerationResult.Failed(
            reason = save.reason,
            kind = TemplateGenerationFailureKind.SaveFailed,
            templateStatus = templateStatus,
        )
        is SaveResult.IoError -> TemplateGenerationResult.Failed(
            reason = save.reason,
            kind = TemplateGenerationFailureKind.SaveFailed,
            templateStatus = templateStatus,
        )
        is SaveResult.RoundTripMismatch -> TemplateGenerationResult.Failed(
            reason = save.reason,
            kind = TemplateGenerationFailureKind.SaveFailed,
            templateStatus = templateStatus,
        )
    }
}
