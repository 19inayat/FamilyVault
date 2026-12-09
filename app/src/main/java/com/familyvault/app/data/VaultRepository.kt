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
import com.familyvault.app.data.local.MemberAliasEntity
import com.familyvault.app.data.local.VaultDatabase
import com.familyvault.app.data.local.searchDocuments
import com.familyvault.app.domain.ExpiryDates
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
