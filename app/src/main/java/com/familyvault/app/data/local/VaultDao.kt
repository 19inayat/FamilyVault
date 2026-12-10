package com.familyvault.app.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Update
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

@Dao
interface VaultDao {
    // ---- Members ----
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertFamilyMember(member: FamilyMemberEntity): Long

    @Update
    suspend fun updateFamilyMember(member: FamilyMemberEntity)

    @Query("DELETE FROM family_members WHERE member_id = :memberId")
    suspend fun deleteFamilyMember(memberId: Long)

    @Query("SELECT * FROM family_members WHERE member_id = :memberId")
    suspend fun getFamilyMember(memberId: Long): FamilyMemberEntity?

    @Query("SELECT * FROM family_members WHERE canonical_name = :name COLLATE NOCASE LIMIT 1")
    suspend fun findMemberByCanonicalName(name: String): FamilyMemberEntity?

    @Query("SELECT * FROM family_members ORDER BY canonical_name ASC")
    fun observeAllFamilyMembers(): Flow<List<FamilyMemberEntity>>

    @Query("SELECT * FROM family_members")
    suspend fun getAllFamilyMembersOnce(): List<FamilyMemberEntity>

    // ---- Aliases ----
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAlias(alias: MemberAliasEntity): Long

    @Query("SELECT member_id FROM member_aliases WHERE alias_normalized = :normalizedAlias LIMIT 1")
    suspend fun findMemberIdByAlias(normalizedAlias: String): Long?

    @Query("SELECT * FROM member_aliases")
    suspend fun getAllAliasesOnce(): List<MemberAliasEntity>

    // ---- Documents ----
    @Query("SELECT * FROM documents ORDER BY updated_at DESC")
    fun observeAllDocuments(): Flow<List<DocumentEntity>>

    @Query("SELECT * FROM documents")
    suspend fun getAllDocumentsOnce(): List<DocumentEntity>

    @Query("SELECT * FROM documents WHERE doc_id = :docId")
    suspend fun getDocument(docId: Long): DocumentEntity?

    @Query("SELECT * FROM documents WHERE member_id = :memberId AND doc_sub_type = :subType LIMIT 1")
    suspend fun findExistingDocumentBySubType(memberId: Long, subType: String): DocumentEntity?

    @Query("SELECT * FROM documents WHERE member_id = :memberId ORDER BY doc_category, doc_sub_type")
    fun observeDocumentsForMember(memberId: Long): Flow<List<DocumentEntity>>

    @Query("SELECT * FROM documents WHERE member_id = :memberId")
    suspend fun getDocumentsForMemberOnce(memberId: Long): List<DocumentEntity>

    @Query("SELECT * FROM documents WHERE expiry_date IS NOT NULL AND expiry_date != ''")
    suspend fun getDocumentsWithExpiryOnce(): List<DocumentEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertDocument(document: DocumentEntity): Long

    @Update
    suspend fun updateDocument(document: DocumentEntity)

    @Query("DELETE FROM documents WHERE doc_id = :docId")
    suspend fun deleteDocument(docId: Long)

    // ---- Attachments ----
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAttachment(attachment: DocumentAttachmentEntity): Long

    @Query("SELECT * FROM document_attachments WHERE doc_id = :docId ORDER BY file_role, page_order")
    fun observeAttachmentsForDocument(docId: Long): Flow<List<DocumentAttachmentEntity>>

    @Query("SELECT * FROM document_attachments WHERE doc_id = :docId")
    suspend fun getAttachmentsForDocumentOnce(docId: Long): List<DocumentAttachmentEntity>

    @Query("SELECT * FROM document_attachments")
    suspend fun getAllAttachmentsOnce(): List<DocumentAttachmentEntity>

    @Query("UPDATE document_attachments SET file_role = :newRole WHERE doc_id = :docId AND file_role = :currentRole")
    suspend fun relabelAttachments(docId: Long, currentRole: String, newRole: String)

    @Query("SELECT COUNT(*) FROM document_attachments WHERE sha256_hash = :sha")
    suspend fun countAttachmentsWithHash(sha: String): Int

    @Query("SELECT COALESCE(MAX(page_order), 0) FROM document_attachments WHERE doc_id = :docId")
    suspend fun maxPageOrder(docId: Long): Int

    // ---- Member merge ----
    @Query("UPDATE documents SET member_id = :intoId WHERE member_id = :fromId")
    suspend fun moveDocuments(fromId: Long, intoId: Long): Int

    @Query("UPDATE OR IGNORE member_aliases SET member_id = :intoId WHERE member_id = :fromId")
    suspend fun moveAliases(fromId: Long, intoId: Long)

    // ---- Folder import ----
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertImportSource(source: ImportSourceEntity): Long

    @Query("SELECT COUNT(*) FROM import_sources WHERE source_sha256 = :sha")
    suspend fun countImportSource(sha: String): Int

    @Query("SELECT source_sha256 FROM import_sources")
    suspend fun allImportSourceHashes(): List<String>

    @Query(
        "SELECT * FROM documents WHERE member_id = :memberId AND doc_sub_type = :subType " +
            "AND REPLACE(UPPER(document_number), ' ', '') = REPLACE(UPPER(:number), ' ', '') LIMIT 1"
    )
    suspend fun findDocumentByNumber(memberId: Long, subType: String, number: String): DocumentEntity?

    // ---- History ----
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertDocumentHistory(history: DocumentHistoryEntity): Long

    @Query("SELECT * FROM document_history WHERE doc_id = :docId ORDER BY version_number DESC")
    fun observeHistoryForDocument(docId: Long): Flow<List<DocumentHistoryEntity>>

    @Query("SELECT * FROM document_history")
    suspend fun getAllHistoryOnce(): List<DocumentHistoryEntity>

    // ---- Audit log ----
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAuditLog(entry: AuditLogEntity): Long

    @Query("SELECT * FROM audit_log ORDER BY log_id DESC LIMIT 1")
    suspend fun getLatestAuditLog(): AuditLogEntity?

    @Query("SELECT * FROM audit_log ORDER BY log_id DESC LIMIT :limit")
    fun observeRecentAuditLog(limit: Int): Flow<List<AuditLogEntity>>

    @Query("SELECT * FROM audit_log ORDER BY log_id ASC")
    suspend fun getAuditLogAscending(): List<AuditLogEntity>

    // ---- Restore helpers ----
    @Query("DELETE FROM document_history")
    suspend fun clearHistory()

    @Query("DELETE FROM document_attachments")
    suspend fun clearAttachments()

    @Query("DELETE FROM documents")
    suspend fun clearDocuments()

    @Query("DELETE FROM member_aliases")
    suspend fun clearAliases()

    @Query("DELETE FROM family_members")
    suspend fun clearMembers()

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMembers(rows: List<FamilyMemberEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAliases(rows: List<MemberAliasEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertDocuments(rows: List<DocumentEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAttachments(rows: List<DocumentAttachmentEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertHistories(rows: List<DocumentHistoryEntity>)

    // ---- Housekeeping ----
    @Query("DELETE FROM family_members WHERE canonical_name = 'Self Profile (Test)'")
    suspend fun cleanupSprint1TestProfile()

    @RawQuery(observedEntities = [DocumentEntity::class])
    suspend fun executeRawDocumentSearch(query: SupportSQLiteQuery): List<DocumentEntity>
}

/**
 * Full-text search. User input is always passed as a bound parameter (the previous version
 * concatenated it into SQL, which allowed SQL injection through the search box).
 */
suspend fun VaultDao.searchDocuments(searchTerm: String): List<DocumentEntity> {
    val term = searchTerm.trim()
    if (term.isEmpty()) return emptyList()
    if (term.length >= 3) {
        try {
            val ftsQuery = "\"" + term.replace("\"", "\"\"") + "\""
            val result = executeRawDocumentSearch(
                SimpleSQLiteQuery(
                    "SELECT d.* FROM documents d INNER JOIN documents_fts fts ON d.doc_id = fts.rowid " +
                        "WHERE documents_fts MATCH ? ORDER BY d.updated_at DESC",
                    arrayOf<Any>(ftsQuery)
                )
            )
            if (result.isNotEmpty()) return result
        } catch (_: Throwable) {
            // FTS table missing or tokenizer unsupported: fall through to LIKE search.
        }
    }
    val escaped = term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    val like = "%$escaped%"
    return executeRawDocumentSearch(
        SimpleSQLiteQuery(
            "SELECT * FROM documents WHERE name_on_document LIKE ? ESCAPE '\\' OR document_number LIKE ? ESCAPE '\\' " +
                "OR doc_sub_type LIKE ? ESCAPE '\\' OR issuing_authority LIKE ? ESCAPE '\\' " +
                "OR raw_extracted_text LIKE ? ESCAPE '\\' ORDER BY updated_at DESC",
            arrayOf<Any>(like, like, like, like, like)
        )
    )
}
