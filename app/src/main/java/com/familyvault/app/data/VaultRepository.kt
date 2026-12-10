package com.familyvault.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.room.withTransaction
import com.familyvault.app.crypto.VaultCryptoManager
import com.familyvault.app.data.local.AuditLogEntity
import com.familyvault.app.data.local.DocumentAttachmentEntity
import com.familyvault.app.data.local.DocumentEntity
import com.familyvault.app.data.local.DocumentHistoryEntity
import com.familyvault.app.data.local.FamilyMemberEntity
import com.familyvault.app.data.local.ImportSourceEntity
import com.familyvault.app.data.local.MemberAliasEntity
import com.familyvault.app.data.local.VaultDatabase
import com.familyvault.app.data.local.searchDocuments
import com.familyvault.app.domain.ExpiryDates
import com.familyvault.app.domain.ExtractionQuality
import com.familyvault.app.importer.ImportCommitItem
import com.familyvault.app.importer.ImportCommitResult
import com.familyvault.app.importer.ImportStagingStore
import com.familyvault.app.importer.MemberTarget
import com.familyvault.app.importer.StagedDocument
import com.familyvault.app.domain.NameResolutionEngine
import com.familyvault.app.domain.NameResolutionResult
import com.familyvault.app.domain.ParsedDocumentPayload
import com.familyvault.app.reminders.ReminderStore
import com.familyvault.app.scanner.EncryptedPageAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

data class ExpiringDocument(val document: DocumentEntity, val memberName: String, val daysLeft: Long)

sealed class SaveOutcome {
    data class Saved(val memberName: String, val message: String) : SaveOutcome()
    data class NeedsConfirmation(
        val alert: NameResolutionResult.MinimalMismatchAlert,
        val payload: ParsedDocumentPayload
    ) : SaveOutcome()
}

/**
 * All vault reads/writes go through here so every change is validated, done in a transaction
 * and recorded in the hash-chained activity log.
 */
class VaultRepository(
    private val context: Context,
    internal val db: VaultDatabase,
    @Volatile var actor: String
) {
    val dao = db.vaultDao()
    private val crypto = VaultCryptoManager(context)
    private val auditMutex = Mutex()

    // ---------------------------------------------------------------- observation

    fun members(): Flow<List<FamilyMemberEntity>> = dao.observeAllFamilyMembers().catch { emit(emptyList()) }
    fun documents(): Flow<List<DocumentEntity>> = dao.observeAllDocuments().catch { emit(emptyList()) }
    fun attachments(docId: Long): Flow<List<DocumentAttachmentEntity>> =
        dao.observeAttachmentsForDocument(docId).catch { emit(emptyList()) }
    fun history(docId: Long): Flow<List<DocumentHistoryEntity>> =
        dao.observeHistoryForDocument(docId).catch { emit(emptyList()) }
    fun auditLog(limit: Int = 300): Flow<List<AuditLogEntity>> =
        dao.observeRecentAuditLog(limit).catch { emit(emptyList()) }

    fun close() {
        try {
            db.close()
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- audit log

    suspend fun audit(action: String, entityType: String, entityId: Long?, details: String) = withContext(Dispatchers.IO) {
        auditMutex.withLock {
            val prev = dao.getLatestAuditLog()?.entryHash ?: GENESIS_HASH
            val ts = System.currentTimeMillis()
            val who = actor
            val hash = auditHash(prev, ts, who, action, entityType, entityId, details)
            dao.insertAuditLog(
                AuditLogEntity(
                    timestamp = ts, actor = who, action = action, entityType = entityType,
                    entityId = entityId, details = details, prevHash = prev, entryHash = hash
                )
            )
        }
    }

    /** Returns (intact, entriesChecked). */
    suspend fun verifyAuditChain(): Pair<Boolean, Int> = withContext(Dispatchers.IO) {
        val rows = dao.getAuditLogAscending()
        var prev = GENESIS_HASH
        for (r in rows) {
            val expected = auditHash(prev, r.timestamp, r.actor, r.action, r.entityType, r.entityId, r.details)
            if (r.prevHash != prev || r.entryHash != expected) return@withContext Pair(false, rows.size)
            prev = r.entryHash
        }
        Pair(true, rows.size)
    }

    // ---------------------------------------------------------------- saving scans

    suspend fun saveDocument(payload: ParsedDocumentPayload, pages: List<EncryptedPageAttachment>): SaveOutcome =
        withContext(Dispatchers.IO) {
            val norm = NameResolutionEngine.normalizeToSortedTokens(payload.extractedName)
            val aliasId = dao.findMemberIdByAlias(norm)
            val existing = dao.getAllFamilyMembersOnce()
            when (val res = NameResolutionEngine.resolveIdentity(payload.extractedName, existing, aliasId)) {
                is NameResolutionResult.ExactOrAliasMatch -> {
                    val msg = upsertWithVersioning(res.member.memberId, payload, pages, "DYNAMIC_OCR")
                    SaveOutcome.Saved(res.member.canonicalName, msg)
                }
                is NameResolutionResult.MinimalMismatchAlert -> SaveOutcome.NeedsConfirmation(res, payload)
                is NameResolutionResult.NewMemberDetected -> {
                    val member = createOrGetMember(res.cleanedDisplayName, res.sortedTokens, res.phoneticCode)
                    val msg = upsertWithVersioning(member.memberId, payload, pages, "DYNAMIC_OCR")
                    SaveOutcome.Saved(member.canonicalName, msg)
                }
            }
        }

    /** User confirmed the scanned name is a spelling variant of an existing member. */
    suspend fun saveToExistingMember(
        alert: NameResolutionResult.MinimalMismatchAlert,
        payload: ParsedDocumentPayload,
        pages: List<EncryptedPageAttachment>
    ): SaveOutcome.Saved = withContext(Dispatchers.IO) {
        dao.insertAlias(MemberAliasEntity(0, alert.candidateMember.memberId, alert.normalizedAliasToSave))
        audit("ALIAS_ADDED", "MEMBER", alert.candidateMember.memberId, "'${alert.extractedRawName}' -> '${alert.candidateMember.canonicalName}'")
        val msg = upsertWithVersioning(alert.candidateMember.memberId, payload, pages, "ALIAS_MERGED")
        SaveOutcome.Saved(alert.candidateMember.canonicalName, msg)
    }

    /** User said the scanned name is a different person. */
    suspend fun saveAsNewMember(
        rawName: String,
        payload: ParsedDocumentPayload,
        pages: List<EncryptedPageAttachment>
    ): SaveOutcome.Saved = withContext(Dispatchers.IO) {
        val display = NameResolutionEngine.formatCanonicalDisplayName(rawName).ifBlank { rawName.trim() }
        val member = createOrGetMember(
            display,
            NameResolutionEngine.normalizeToSortedTokens(rawName),
            NameResolutionEngine.computePhoneticSignature(rawName)
        )
        val msg = upsertWithVersioning(member.memberId, payload, pages, "NEW_PROFILE")
        SaveOutcome.Saved(member.canonicalName, msg)
    }

    /** Scan was abandoned: remove its encrypted page files so nothing is orphaned on disk. */
    suspend fun discardPages(pages: List<EncryptedPageAttachment>) = withContext(Dispatchers.IO) {
        pages.forEach { File(it.encryptedFilePath).delete() }
    }

    private suspend fun createOrGetMember(display: String, sortedTokens: String, phonetic: String): FamilyMemberEntity {
        dao.findMemberByCanonicalName(display)?.let { return it }
        val member = FamilyMemberEntity(0, display, sortedTokens, phonetic, null, "Family Member")
        val id = dao.insertFamilyMember(member)
        audit("MEMBER_CREATED", "MEMBER", id, display)
        return member.copy(memberId = id)
    }

    private suspend fun upsertWithVersioning(
        memberId: Long,
        p: ParsedDocumentPayload,
        pages: List<EncryptedPageAttachment>,
        source: String
    ): String {
        val now = System.currentTimeMillis()
        val incoming = DocumentEntity(
            0, memberId, p.docCategory, p.docSubType, p.extractedName, p.documentNumber,
            p.issuingAuthority, p.issueDate, p.expiryDate, p.linkedMobile, p.extraAttributesJson, p.rawText, source
        )
        val duplicatePages = mutableListOf<String>()
        val (docId, action, message) = db.withTransaction {
            val existing = dao.findExistingDocumentBySubType(memberId, p.docSubType)
            val result: Triple<Long, String, String> = when {
                existing == null -> {
                    val id = dao.insertDocument(incoming.copy(updatedAt = now))
                    Triple(id, "DOCUMENT_CREATED", "Saved new ${p.docSubType}")
                }
                existing.documentNumber.equals(p.documentNumber, ignoreCase = true) -> {
                    dao.updateDocument(incoming.copy(docId = existing.docId, versionNumber = existing.versionNumber, updatedAt = now))
                    Triple(existing.docId, "DOCUMENT_UPDATED", "Updated existing ${p.docSubType}")
                }
                else -> {
                    val oldPages = dao.getAttachmentsForDocumentOnce(existing.docId)
                        .filter { it.fileRole == ROLE_CURRENT }
                        .joinToString(";") { it.tinkEncryptedPath }
                    dao.insertDocumentHistory(
                        DocumentHistoryEntity(
                            docId = existing.docId,
                            versionNumber = existing.versionNumber,
                            oldDocumentNumber = existing.documentNumber,
                            oldIssueDate = existing.issueDate,
                            oldExpiryDate = existing.expiryDate,
                            oldEncryptedPath = oldPages
                        )
                    )
                    dao.relabelAttachments(existing.docId, ROLE_CURRENT, "ARCHIVED_V${existing.versionNumber}")
                    val newVersion = existing.versionNumber + 1
                    dao.updateDocument(incoming.copy(docId = existing.docId, versionNumber = newVersion, updatedAt = now))
                    Triple(existing.docId, "DOCUMENT_NEW_VERSION", "Archived v${existing.versionNumber}, now v$newVersion")
                }
            }
            pages.forEach { a ->
                val rowId = dao.insertAttachment(
                    DocumentAttachmentEntity(0, result.first, a.pageOrder, ROLE_CURRENT, a.encryptedFilePath, a.sha256Hash)
                )
                if (rowId == -1L) duplicatePages += a.encryptedFilePath
            }
            result
        }
        duplicatePages.forEach { File(it).delete() }
        audit(action, "DOCUMENT", docId, "${p.docSubType} (${pages.size} page(s), source $source)")
        refreshReminderSchedule()
        return message + if (pages.isNotEmpty()) " • ${pages.size - duplicatePages.size} page(s) attached" else ""
    }

    // ---------------------------------------------------------------- folder import

    /** Every member with all names they are known by (canonical name + saved aliases). */
    suspend fun memberDirectory(): List<Pair<FamilyMemberEntity, List<String>>> = withContext(Dispatchers.IO) {
        val aliases = dao.getAllAliasesOnce().groupBy({ it.memberId }, { it.aliasNormalized })
        dao.getAllFamilyMembersOnce().sortedBy { it.canonicalName }.map { m ->
            m to (listOf(m.canonicalName) + aliases[m.memberId].orEmpty())
        }
    }

    /** Hashes of original files already imported; written to the encrypted ledger the background scan reads. */
    suspend fun importedSourceHashes(): List<String> = withContext(Dispatchers.IO) { dao.allImportSourceHashes() }

    /**
     * Saves the documents the user approved on the review screen.
     *  - The same original file is never imported twice (source SHA-256).
     *  - A file whose number matches an existing document of the same type for that member is
     *    added as extra pages (front/back), and only fills fields that are still empty; nothing the
     *    user already saved is overwritten, and imports never archive an existing version.
     *  - Folder spellings the user merged ("Seeraj" -> "Siraj") are saved as aliases so later
     *    scans match automatically.
     * Each document is its own transaction, so one bad file can't roll back the others.
     */
    suspend fun commitImport(items: List<ImportCommitItem>, staging: ImportStagingStore): ImportCommitResult =
        withContext(Dispatchers.IO) {
            var created = 0; var merged = 0; var dups = 0; var membersCreated = 0; var aliasesAdded = 0
            val failures = mutableListOf<String>()
            val newMemberCache = mutableMapOf<String, Long>()

            suspend fun resolveTarget(t: MemberTarget): Long = when (t) {
                is MemberTarget.Existing -> t.memberId
                is MemberTarget.New -> {
                    val display = NameResolutionEngine.formatCanonicalDisplayName(t.displayName).ifBlank { t.displayName.trim() }
                    val tokens = NameResolutionEngine.normalizeToSortedTokens(display)
                    newMemberCache[tokens] ?: run {
                        val existing = dao.findMemberIdByAlias(tokens)
                            ?: dao.getAllFamilyMembersOnce().firstOrNull { it.sortedTokens.equals(tokens, true) }?.memberId
                        val id = existing ?: run {
                            membersCreated++
                            createOrGetMember(display, tokens, NameResolutionEngine.computePhoneticSignature(display)).memberId
                        }
                        newMemberCache[tokens] = id
                        id
                    }
                }
            }

            for (item in items) {
                val staged = item.staged
                try {
                    val memberId = resolveTarget(item.target)
                    for (alias in item.aliasNames) {
                        val norm = NameResolutionEngine.normalizeToSortedTokens(alias)
                        val member = dao.getFamilyMember(memberId)
                        if (norm.isNotBlank() && member != null && !member.sortedTokens.equals(norm, true) &&
                            dao.insertAlias(MemberAliasEntity(0, memberId, norm)) != -1L
                        ) {
                            aliasesAdded++
                            audit("ALIAS_ADDED", "MEMBER", memberId, "'$alias' -> '${member.canonicalName}' (folder import)")
                        }
                    }
                    if (dao.countImportSource(staged.id) > 0) {
                        dups++
                        staging.remove(staged, deletePages = true)
                        continue
                    }
                    val freshPages = staged.pages.filter { dao.countAttachmentsWithHash(it.sha256Hash) == 0 }
                    val p = item.payload
                    val outcome = db.withTransaction<Pair<String, Long?>> {
                        val number = p.documentNumber.trim()
                        val match = if (!ExtractionQuality.isUnparsedNumber(number)) {
                            dao.findDocumentByNumber(memberId, p.docSubType, number)
                        } else if (p.docSubType in ExtractionQuality.SINGLETON_SUBTYPES) {
                            dao.findExistingDocumentBySubType(memberId, p.docSubType)
                        } else null

                        val docId: Long
                        val kind: String
                        if (match != null) {
                            docId = match.docId
                            kind = if (freshPages.isEmpty()) "DUPLICATE" else "MERGED"
                            dao.updateDocument(fillBlanks(match, p))
                        } else if (freshPages.isEmpty() && staged.pages.isNotEmpty()) {
                            return@withTransaction "DUPLICATE" to null
                        } else {
                            docId = dao.insertDocument(
                                DocumentEntity(
                                    0, memberId, p.docCategory, p.docSubType, p.extractedName, number.ifBlank { "UNPARSED-NO" },
                                    p.issuingAuthority, p.issueDate, p.expiryDate, p.linkedMobile,
                                    importAttributes(p.extraAttributesJson, staged), p.rawText, "FOLDER_IMPORT"
                                )
                            )
                            kind = "CREATED"
                        }
                        val offset = dao.maxPageOrder(docId)
                        freshPages.forEachIndexed { i, a ->
                            dao.insertAttachment(DocumentAttachmentEntity(0, docId, offset + i + 1, ROLE_CURRENT, a.encryptedFilePath, a.sha256Hash))
                        }
                        dao.insertImportSource(ImportSourceEntity(0, staged.id, docId, staged.relativePath))
                        kind to docId
                    }
                    // Pages that were already in the vault are dropped from disk.
                    staged.pages.filter { it !in freshPages }.forEach { File(it.encryptedFilePath).delete() }
                    when (outcome.first) {
                        "CREATED" -> { created++; audit("DOCUMENT_CREATED", "DOCUMENT", outcome.second, "${p.docSubType} (folder import, ${freshPages.size} page(s))") }
                        "MERGED" -> { merged++; audit("DOCUMENT_UPDATED", "DOCUMENT", outcome.second, "${p.docSubType} +${freshPages.size} page(s) (folder import)") }
                        else -> dups++
                    }
                    if (outcome.second == null) staged.pages.forEach { File(it.encryptedFilePath).delete() }
                    staging.remove(staged, deletePages = false)
                } catch (t: Throwable) {
                    failures += "${staged.fileName}: ${t.localizedMessage ?: t.javaClass.simpleName}"
                }
            }
            staging.writeKnownSourceHashes(dao.allImportSourceHashes())
            audit("FOLDER_IMPORT", "SESSION", null, "created=$created merged=$merged duplicates=$dups members=$membersCreated aliases=$aliasesAdded failed=${failures.size}")
            refreshReminderSchedule()
            ImportCommitResult(created, merged, dups, membersCreated, aliasesAdded, failures)
        }

    private fun fillBlanks(existing: DocumentEntity, p: ParsedDocumentPayload): DocumentEntity {
        fun blank(s: String?) = s.isNullOrBlank() || ExtractionQuality.isUnparsedNumber(s)
        return existing.copy(
            documentNumber = if (blank(existing.documentNumber) && !blank(p.documentNumber)) p.documentNumber else existing.documentNumber,
            issueDate = existing.issueDate ?: p.issueDate,
            expiryDate = existing.expiryDate ?: p.expiryDate,
            linkedMobile = existing.linkedMobile ?: p.linkedMobile,
            nameOnDocument = if (existing.nameOnDocument == ExtractionQuality.UNKNOWN_NAME) p.extractedName else existing.nameOnDocument,
            rawExtractedText = if (existing.rawExtractedText.contains(p.rawText)) existing.rawExtractedText
            else (existing.rawExtractedText + "\n" + p.rawText).take(20_000),
            updatedAt = System.currentTimeMillis()
        )
    }

    private fun importAttributes(json: String, staged: StagedDocument): String = try {
        val o = JSONObject(json.ifBlank { "{}" })
        o.put("Source file", staged.relativePath)
        o.put("Scan confidence", "${(staged.score * 100).toInt()}%")
        if (staged.needsReview) o.put("Needs review", "Yes")
        o.toString()
    } catch (_: Throwable) {
        json
    }

    // ---------------------------------------------------------------- members

    suspend fun addMember(name: String, relationship: String, bloodGroup: String?): Long = withContext(Dispatchers.IO) {
        val display = NameResolutionEngine.formatCanonicalDisplayName(name).ifBlank { name.trim() }
        require(display.isNotBlank()) { "Name is required" }
        require(dao.findMemberByCanonicalName(display) == null) { "'$display' already exists" }
        val id = dao.insertFamilyMember(
            FamilyMemberEntity(
                0, display, NameResolutionEngine.normalizeToSortedTokens(display),
                NameResolutionEngine.computePhoneticSignature(display), null,
                relationship.ifBlank { "Family Member" }, bloodGroup?.ifBlank { null }
            )
        )
        audit("MEMBER_CREATED", "MEMBER", id, display)
        id
    }

    suspend fun updateMember(member: FamilyMemberEntity, newName: String, relationship: String, bloodGroup: String?) =
        withContext(Dispatchers.IO) {
            val display = NameResolutionEngine.formatCanonicalDisplayName(newName).ifBlank { newName.trim() }
            require(display.isNotBlank()) { "Name is required" }
            val clash = dao.findMemberByCanonicalName(display)
            require(clash == null || clash.memberId == member.memberId) { "'$display' already exists" }
            if (!display.equals(member.canonicalName, ignoreCase = true)) {
                // Keep the old spelling as an alias so future scans still match.
                dao.insertAlias(MemberAliasEntity(0, member.memberId, member.sortedTokens))
            }
            dao.updateFamilyMember(
                member.copy(
                    canonicalName = display,
                    sortedTokens = NameResolutionEngine.normalizeToSortedTokens(display),
                    phoneticPrimary = NameResolutionEngine.computePhoneticSignature(display),
                    relationshipRole = relationship.ifBlank { "Family Member" },
                    bloodGroup = bloodGroup?.ifBlank { null }
                )
            )
            audit("MEMBER_UPDATED", "MEMBER", member.memberId, "${member.canonicalName} -> $display, $relationship")
        }

    /**
     * Merges a duplicate member (e.g. "Seeraj") into the right one ("Siraj"): all documents and
     * aliases move over, the old spelling is kept as an alias, then the duplicate is removed.
     */
    suspend fun mergeMembers(from: FamilyMemberEntity, into: FamilyMemberEntity): Int = withContext(Dispatchers.IO) {
        require(from.memberId != into.memberId) { "Choose two different members" }
        val moved = db.withTransaction {
            val n = dao.moveDocuments(from.memberId, into.memberId)
            dao.moveAliases(from.memberId, into.memberId)
            dao.insertAlias(MemberAliasEntity(0, into.memberId, from.sortedTokens))
            if (into.bloodGroup == null && from.bloodGroup != null) dao.updateFamilyMember(into.copy(bloodGroup = from.bloodGroup))
            dao.deleteFamilyMember(from.memberId)
            n
        }
        audit("MEMBER_MERGED", "MEMBER", into.memberId, "'${from.canonicalName}' merged into '${into.canonicalName}' ($moved document(s))")
        refreshReminderSchedule()
        moved
    }

    suspend fun deleteMember(member: FamilyMemberEntity) = withContext(Dispatchers.IO) {
        val docs = dao.getDocumentsForMemberOnce(member.memberId)
        val files = docs.flatMap { dao.getAttachmentsForDocumentOnce(it.docId) }.map { it.tinkEncryptedPath }
        dao.deleteFamilyMember(member.memberId) // cascades to aliases, documents, pages, history
        files.forEach { File(it).delete() }
        audit("MEMBER_DELETED", "MEMBER", member.memberId, "${member.canonicalName} with ${docs.size} document(s)")
        refreshReminderSchedule()
    }

    // ---------------------------------------------------------------- documents

    suspend fun updateDocument(updated: DocumentEntity) = withContext(Dispatchers.IO) {
        dao.updateDocument(updated.copy(updatedAt = System.currentTimeMillis()))
        audit("DOCUMENT_EDITED", "DOCUMENT", updated.docId, updated.docSubType)
        refreshReminderSchedule()
    }


    suspend fun deleteDocument(doc: DocumentEntity) = withContext(Dispatchers.IO) {
        val files = dao.getAttachmentsForDocumentOnce(doc.docId).map { it.tinkEncryptedPath }
        dao.deleteDocument(doc.docId)
        files.forEach { File(it).delete() }
        audit("DOCUMENT_DELETED", "DOCUMENT", doc.docId, "${doc.docSubType} (${files.size} page(s))")
        refreshReminderSchedule()
    }

    suspend fun recordDocumentViewed(doc: DocumentEntity) =
        audit("DOCUMENT_VIEWED", "DOCUMENT", doc.docId, doc.docSubType)

    suspend fun loadPage(attachment: DocumentAttachmentEntity): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val bytes = crypto.readDecryptedBytes(File(attachment.tinkEncryptedPath), VaultCryptoManager.SCAN_AAD)
            if (VaultCryptoManager.sha256Hex(bytes) != attachment.sha256Hash) return@withContext null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = 2 })
        } catch (_: Throwable) {
            null
        }
    }

    /** Decrypts a page that is still waiting on the import review screen. */
    suspend fun loadStagedPage(page: EncryptedPageAttachment): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val bytes = crypto.readDecryptedBytes(File(page.encryptedFilePath), VaultCryptoManager.SCAN_AAD)
            if (VaultCryptoManager.sha256Hex(bytes) != page.sha256Hash) return@withContext null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = 2 })
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun search(term: String): List<DocumentEntity> = withContext(Dispatchers.IO) { dao.searchDocuments(term) }

    suspend fun expiringDocuments(withinDays: Long = 90): List<ExpiringDocument> = withContext(Dispatchers.IO) {
        val names = dao.getAllFamilyMembersOnce().associate { it.memberId to it.canonicalName }
        dao.getDocumentsWithExpiryOnce().mapNotNull { d ->
            val days = ExpiryDates.daysUntil(d.expiryDate) ?: return@mapNotNull null
            if (days <= withinDays) ExpiringDocument(d, names[d.memberId] ?: "?", days) else null
        }.sortedBy { it.daysLeft }
    }

    /** Stores only the expiry dates (no names or numbers) so the background reminder never needs the vault key. */
    suspend fun refreshReminderSchedule() = withContext(Dispatchers.IO) {
        try {
            val days = dao.getDocumentsWithExpiryOnce().mapNotNull { ExpiryDates.parse(it.expiryDate)?.toEpochDay() }
            ReminderStore(context).saveExpiryEpochDays(days)
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val ROLE_CURRENT = "SCAN_WEBP"
        private const val GENESIS_HASH = "GENESIS"

        fun auditHash(prev: String, ts: Long, actor: String, action: String, type: String, id: Long?, details: String): String =
            VaultCryptoManager.sha256Hex("$prev|$ts|$actor|$action|$type|${id ?: ""}|$details".toByteArray())
    }
}
