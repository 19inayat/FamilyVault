package com.familyvault.app.importer

import com.familyvault.app.domain.ParsedDocumentPayload
import com.familyvault.app.scanner.EncryptedPageAttachment
import org.json.JSONArray
import org.json.JSONObject

/**
 * One file from the picked folder after background OCR, waiting for the user's review.
 * [id] is the SHA-256 of the original file bytes, which is also the de-duplication key.
 */
data class StagedDocument(
    val id: String,
    val relativePath: String,
    val fileName: String,
    /** Top-level sub-folder (the member folder), or null for files directly in the picked folder. */
    val folderName: String?,
    val pages: List<EncryptedPageAttachment>,
    val payload: ParsedDocumentPayload,
    val ocrConfidence: Double?,
    val score: Double,
    val issues: List<String>,
    val needsReview: Boolean,
    val usedFileNameHint: Boolean,
    val error: String? = null,
    val stagedAt: Long = System.currentTimeMillis()
) {
    val failed: Boolean get() = error != null

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("relativePath", relativePath).put("fileName", fileName)
        .put("folderName", folderName ?: JSONObject.NULL)
        .put("pages", JSONArray().apply {
            pages.forEach { put(JSONObject().put("order", it.pageOrder).put("path", it.encryptedFilePath).put("sha", it.sha256Hash)) }
        })
        .put("payload", payload.toJson())
        .put("ocrConfidence", ocrConfidence ?: JSONObject.NULL)
        .put("score", score)
        .put("issues", JSONArray(issues))
        .put("needsReview", needsReview)
        .put("usedFileNameHint", usedFileNameHint)
        .put("error", error ?: JSONObject.NULL)
        .put("stagedAt", stagedAt)

    companion object {
        fun fromJson(o: JSONObject): StagedDocument {
            val pagesArr = o.getJSONArray("pages")
            val issuesArr = o.getJSONArray("issues")
            return StagedDocument(
                id = o.getString("id"),
                relativePath = o.getString("relativePath"),
                fileName = o.getString("fileName"),
                folderName = o.optNullableString("folderName"),
                pages = (0 until pagesArr.length()).map {
                    val p = pagesArr.getJSONObject(it)
                    EncryptedPageAttachment(p.getInt("order"), p.getString("path"), p.getString("sha"))
                },
                payload = payloadFromJson(o.getJSONObject("payload")),
                ocrConfidence = if (o.isNull("ocrConfidence")) null else o.getDouble("ocrConfidence"),
                score = o.getDouble("score"),
                issues = (0 until issuesArr.length()).map { issuesArr.getString(it) },
                needsReview = o.getBoolean("needsReview"),
                usedFileNameHint = o.optBoolean("usedFileNameHint"),
                error = o.optNullableString("error"),
                stagedAt = o.optLong("stagedAt")
            )
        }
    }
}

fun ParsedDocumentPayload.toJson(): JSONObject = JSONObject()
    .put("docCategory", docCategory).put("docSubType", docSubType).put("issuingAuthority", issuingAuthority)
    .put("extractedName", extractedName).put("documentNumber", documentNumber)
    .put("issueDate", issueDate ?: JSONObject.NULL).put("expiryDate", expiryDate ?: JSONObject.NULL)
    .put("linkedMobile", linkedMobile ?: JSONObject.NULL)
    .put("extraAttributesJson", extraAttributesJson).put("rawText", rawText)

fun payloadFromJson(o: JSONObject) = ParsedDocumentPayload(
    o.getString("docCategory"), o.getString("docSubType"), o.getString("issuingAuthority"),
    o.getString("extractedName"), o.getString("documentNumber"), o.optNullableString("issueDate"),
    o.optNullableString("expiryDate"), o.optNullableString("linkedMobile"),
    o.optString("extraAttributesJson", "{}"), o.optString("rawText", "")
)

private fun JSONObject.optNullableString(key: String): String? =
    if (!has(key) || isNull(key)) null else getString(key)

/** Where a group of imported documents (or one document) will be saved. */
sealed class MemberTarget {
    abstract val displayName: String
    data class Existing(val memberId: Long, override val displayName: String) : MemberTarget()
    data class New(override val displayName: String) : MemberTarget()
}

data class ImportCommitItem(
    val staged: StagedDocument,
    val payload: ParsedDocumentPayload,
    val target: MemberTarget,
    /** Folder spellings to remember as aliases of the target member (e.g. "Seeraj" for "Siraj"). */
    val aliasNames: List<String>
)

data class ImportCommitResult(
    val created: Int,
    val mergedIntoExisting: Int,
    val duplicatesSkipped: Int,
    val membersCreated: Int,
    val aliasesAdded: Int,
    val failures: List<String>
) {
    fun summary(): String = buildString {
        append("Imported $created new document(s)")
        if (mergedIntoExisting > 0) append(", added pages to $mergedIntoExisting existing")
        if (duplicatesSkipped > 0) append(", skipped $duplicatesSkipped duplicate(s)")
        if (membersCreated > 0) append(", created $membersCreated member(s)")
        if (aliasesAdded > 0) append(", remembered $aliasesAdded spelling(s)")
        if (failures.isNotEmpty()) append(". ${failures.size} failed: ${failures.take(3).joinToString("; ")}")
        append('.')
    }
}
