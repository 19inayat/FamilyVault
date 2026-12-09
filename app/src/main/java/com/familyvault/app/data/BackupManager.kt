package com.familyvault.app.data

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.familyvault.app.BuildConfig
import com.familyvault.app.crypto.VaultCryptoManager
import com.familyvault.app.data.local.DocumentAttachmentEntity
import com.familyvault.app.data.local.DocumentEntity
import com.familyvault.app.data.local.DocumentHistoryEntity
import com.familyvault.app.data.local.FamilyMemberEntity
import com.familyvault.app.data.local.MemberAliasEntity
import com.familyvault.app.data.local.VaultDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class BackupException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Password-protected, portable backup of the whole vault (records + scanned pages).
 *
 * File layout: "FVBK" | version(1 byte) | iterations(int) | salt(16) | iv(12) | AES-256-GCM(zip)
 * The key is PBKDF2-HMAC-SHA256(password). The header is authenticated as GCM associated data.
 * A backup can be restored on a new phone, unlike the device-bound vault itself.
 */
class BackupManager(private val context: Context, private val repo: VaultRepository) {

    private val crypto = VaultCryptoManager(context)
    private val dao = repo.dao

    suspend fun export(target: Uri, password: CharArray): String = withContext(Dispatchers.IO) {
        if (password.size < MIN_PASSWORD) throw BackupException("Backup password must be at least $MIN_PASSWORD characters")
        val members = dao.getAllFamilyMembersOnce()
        val aliases = dao.getAllAliasesOnce()
        val docs = dao.getAllDocumentsOnce()
        val atts = dao.getAllAttachmentsOnce()
        val history = dao.getAllHistoryOnce()

        val zipBytes = ByteArrayOutputStream()
        var missingPages = 0
        ZipOutputStream(zipBytes).use { zip ->
            val data = JSONObject()
                .put("format", FORMAT_VERSION)
                .put("createdAt", System.currentTimeMillis())
                .put("appVersion", BuildConfig.VERSION_NAME)
                .put("members", JSONArray(members.map { it.toJson() }))
                .put("aliases", JSONArray(aliases.map { it.toJson() }))
                .put("documents", JSONArray(docs.map { it.toJson() }))
                .put("attachments", JSONArray(atts.map { it.toJson() }))
                .put("history", JSONArray(history.map { it.toJson() }))
            zip.putNextEntry(ZipEntry("data.json"))
            zip.write(data.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            for (a in atts) {
                val bytes = try {
                    crypto.readDecryptedBytes(File(a.tinkEncryptedPath), VaultCryptoManager.SCAN_AAD)
                } catch (_: Throwable) {
                    missingPages++
                    continue
                }
                zip.putNextEntry(ZipEntry("pages/${a.attachmentId}.bin"))
                zip.write(bytes)
                zip.closeEntry()
            }
        }

        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val header = header(PBKDF2_ITERATIONS, salt, iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(password, salt, PBKDF2_ITERATIONS), GCMParameterSpec(128, iv))
        cipher.updateAAD(header)
        val sealed = cipher.doFinal(zipBytes.toByteArray())

        val out = context.contentResolver.openOutputStream(target, "wt") ?: throw BackupException("Cannot write to the chosen file")
        out.use {
            it.write(header)
            it.write(sealed)
        }
        val summary = "${members.size} member(s), ${docs.size} document(s), ${atts.size - missingPages} page(s)" +
            if (missingPages > 0) ", $missingPages unreadable page(s) skipped" else ""
        repo.audit("BACKUP_EXPORTED", "VAULT", null, summary)
        summary
    }

    suspend fun restore(source: Uri, password: CharArray): String = withContext(Dispatchers.IO) {
        val all = context.contentResolver.openInputStream(source)?.use { it.readBytes() }
            ?: throw BackupException("Cannot read the chosen file")
        val input = DataInputStream(ByteArrayInputStream(all))
        val magic = ByteArray(4).also { input.readFully(it) }
        if (!magic.contentEquals(MAGIC)) throw BackupException("This is not a FamilyVault backup file")
        val version = input.readUnsignedByte()
        if (version != FORMAT_VERSION) throw BackupException("Unsupported backup version $version")
        val iterations = input.readInt()
        if (iterations !in 10_000..5_000_000) throw BackupException("Corrupt backup header")
        val salt = ByteArray(16).also { input.readFully(it) }
        val iv = ByteArray(12).also { input.readFully(it) }
        val headerLen = 4 + 1 + 4 + 16 + 12
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deriveKey(password, salt, iterations), GCMParameterSpec(128, iv))
        cipher.updateAAD(all, 0, headerLen)
        val zipBytes = try {
            cipher.doFinal(all, headerLen, all.size - headerLen)
        } catch (e: AEADBadTagException) {
            throw BackupException("Wrong password, or the backup file is damaged", e)
        }

        var dataJson: JSONObject? = null
        val pages = HashMap<Long, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val bytes = zip.readBytes()
                when {
                    entry.name == "data.json" -> dataJson = JSONObject(String(bytes, Charsets.UTF_8))
                    entry.name.startsWith("pages/") ->
                        entry.name.removePrefix("pages/").removeSuffix(".bin").toLongOrNull()?.let { pages[it] = bytes }
                }
            }
        }
        val data = dataJson ?: throw BackupException("Backup is missing its data")

        val members = data.getJSONArray("members").objects().map { memberFromJson(it) }
        val aliases = data.getJSONArray("aliases").objects().map { aliasFromJson(it) }
        val docs = data.getJSONArray("documents").objects().map { documentFromJson(it) }
        val history = data.getJSONArray("history").objects().map { historyFromJson(it) }
        val attsRaw = data.getJSONArray("attachments").objects().map { attachmentFromJson(it) }

        // Re-encrypt pages with this device's hardware key before touching the database.
        val vaultDir = File(context.filesDir, VaultDatabase.VAULT_SCAN_DIR).apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val pathMap = HashMap<String, String>()
        val newAtts = attsRaw.mapNotNull { a ->
            val bytes = pages[a.attachmentId] ?: return@mapNotNull null
            val dest = File(vaultDir, "restored_${stamp}_${a.attachmentId}.enc")
            val sha = crypto.encryptBytesToVaultFile(bytes, dest, VaultCryptoManager.SCAN_AAD)
            pathMap[a.tinkEncryptedPath] = dest.absolutePath
            a.copy(tinkEncryptedPath = dest.absolutePath, sha256Hash = sha)
        }
        val newHistory = history.map { h ->
            h.copy(oldEncryptedPath = h.oldEncryptedPath.split(";").joinToString(";") { pathMap[it] ?: it })
        }

        val oldFiles = dao.getAllAttachmentsOnce().map { it.tinkEncryptedPath }
        try {
            repo.db.withTransaction {
                dao.clearHistory()
                dao.clearAttachments()
                dao.clearDocuments()
                dao.clearAliases()
                dao.clearMembers()
                dao.insertMembers(members)
                dao.insertAliases(aliases)
                dao.insertDocuments(docs)
                dao.insertAttachments(newAtts)
                dao.insertHistories(newHistory)
            }
        } catch (t: Throwable) {
            newAtts.forEach { File(it.tinkEncryptedPath).delete() }
            throw BackupException("Restore failed; your current vault was left unchanged", t)
        }
        val keep = newAtts.map { it.tinkEncryptedPath }.toSet()
        oldFiles.filter { it !in keep }.forEach { File(it).delete() }

        val summary = "${members.size} member(s), ${docs.size} document(s), ${newAtts.size} page(s)"
        repo.audit("BACKUP_RESTORED", "VAULT", null, summary)
        repo.refreshReminderSchedule()
        summary
    }

    private fun header(iterations: Int, salt: ByteArray, iv: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        DataOutputStream(bos).use { d ->
            d.write(MAGIC)
            d.writeByte(FORMAT_VERSION)
            d.writeInt(iterations)
            d.write(salt)
            d.write(iv)
        }
        return bos.toByteArray()
    }

    private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        try {
            val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return SecretKeySpec(raw, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    companion object {
        private val MAGIC = "FVBK".toByteArray()
        private const val FORMAT_VERSION = 1
        private const val PBKDF2_ITERATIONS = 310_000
        const val MIN_PASSWORD = 8
    }
}

// ---------------------------------------------------------------- JSON mapping

private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
private fun JSONObject.optStr(key: String): String? = if (isNull(key) || !has(key)) null else getString(key)
private fun Any?.orNull(): Any = this ?: JSONObject.NULL

private fun FamilyMemberEntity.toJson() = JSONObject()
    .put("memberId", memberId).put("canonicalName", canonicalName).put("sortedTokens", sortedTokens)
    .put("phoneticPrimary", phoneticPrimary).put("phoneticSecondary", phoneticSecondary.orNull())
    .put("relationshipRole", relationshipRole).put("bloodGroup", bloodGroup.orNull())
    .put("legacyFolderUri", legacyFolderUri.orNull()).put("createdAt", createdAt)

private fun memberFromJson(o: JSONObject) = FamilyMemberEntity(
    o.getLong("memberId"), o.getString("canonicalName"), o.getString("sortedTokens"), o.getString("phoneticPrimary"),
    o.optStr("phoneticSecondary"), o.getString("relationshipRole"), o.optStr("bloodGroup"), o.optStr("legacyFolderUri"),
    o.getLong("createdAt")
)

private fun MemberAliasEntity.toJson() = JSONObject()
    .put("aliasId", aliasId).put("memberId", memberId).put("aliasNormalized", aliasNormalized)

private fun aliasFromJson(o: JSONObject) =
    MemberAliasEntity(o.getLong("aliasId"), o.getLong("memberId"), o.getString("aliasNormalized"))

private fun DocumentEntity.toJson() = JSONObject()
    .put("docId", docId).put("memberId", memberId).put("docCategory", docCategory).put("docSubType", docSubType)
    .put("nameOnDocument", nameOnDocument).put("documentNumber", documentNumber).put("issuingAuthority", issuingAuthority)
    .put("issueDate", issueDate.orNull()).put("expiryDate", expiryDate.orNull()).put("linkedMobile", linkedMobile.orNull())
    .put("extraAttributesJson", extraAttributesJson).put("rawExtractedText", rawExtractedText)
    .put("extractionSource", extractionSource).put("versionNumber", versionNumber).put("updatedAt", updatedAt)

private fun documentFromJson(o: JSONObject) = DocumentEntity(
    o.getLong("docId"), o.getLong("memberId"), o.getString("docCategory"), o.getString("docSubType"),
    o.getString("nameOnDocument"), o.getString("documentNumber"), o.getString("issuingAuthority"),
    o.optStr("issueDate"), o.optStr("expiryDate"), o.optStr("linkedMobile"), o.getString("extraAttributesJson"),
    o.getString("rawExtractedText"), o.getString("extractionSource"), o.getInt("versionNumber"), o.getLong("updatedAt")
)

private fun DocumentAttachmentEntity.toJson() = JSONObject()
    .put("attachmentId", attachmentId).put("docId", docId).put("pageOrder", pageOrder).put("fileRole", fileRole)
    .put("path", tinkEncryptedPath).put("sha256", sha256Hash)

private fun attachmentFromJson(o: JSONObject) = DocumentAttachmentEntity(
    o.getLong("attachmentId"), o.getLong("docId"), o.getInt("pageOrder"), o.getString("fileRole"),
    o.getString("path"), o.getString("sha256")
)

private fun DocumentHistoryEntity.toJson() = JSONObject()
    .put("historyId", historyId).put("docId", docId).put("versionNumber", versionNumber)
    .put("oldDocumentNumber", oldDocumentNumber).put("oldIssueDate", oldIssueDate.orNull())
    .put("oldExpiryDate", oldExpiryDate.orNull()).put("oldEncryptedPath", oldEncryptedPath).put("archivedAt", archivedAt)

private fun historyFromJson(o: JSONObject) = DocumentHistoryEntity(
    o.getLong("historyId"), o.getLong("docId"), o.getInt("versionNumber"), o.getString("oldDocumentNumber"),
    o.optStr("oldIssueDate"), o.optStr("oldExpiryDate"), o.getString("oldEncryptedPath"), o.getLong("archivedAt")
)
