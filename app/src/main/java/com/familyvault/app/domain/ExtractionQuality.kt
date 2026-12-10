package com.familyvault.app.domain

import java.time.LocalDate

/**
 * Scores how much an automatically extracted document can be trusted, so the import review
 * screen can put uncertain results in front of the user instead of silently saving bad data.
 * Pure Kotlin (JVM unit tested).
 */
object ExtractionQuality {

    /** Below this the document is flagged "Needs review". */
    const val REVIEW_THRESHOLD = 0.75

    const val GENERIC_SUBTYPE = "Government / Institutional Document"
    const val UNKNOWN_NAME = "Unknown Member"
    private val UNPARSED_NUMBERS = setOf("UNPARSED-NO", "")

    data class Report(val score: Double, val issues: List<String>) {
        val needsReview: Boolean get() = score < REVIEW_THRESHOLD || issues.any { it.startsWith("!") }
    }

    /** Expected formats; a number that matches its document's format is strong evidence the OCR was right. */
    private val NUMBER_FORMATS: Map<String, Regex> = mapOf(
        "PAN Card" to Regex("^[A-Z]{5}[0-9]{4}[A-Z]$"),
        "Indian Passport" to Regex("^[A-Z][0-9]{7}$"),
        "Voter ID Card (EPIC)" to Regex("^[A-Z]{3}[0-9]{7}$"),
        "Driving Licence (DL)" to Regex("^[A-Z]{2}[0-9]{2} ?(19|20)[0-9]{2}[0-9]{7}$"),
        "Vehicle RC Card" to Regex("^[A-Z]{2}[0-9]{2}[A-Z]{1,3}[0-9]{4}$"),
        "GST Registration Certificate" to Regex("^[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z][1-9A-Z]Z[0-9A-Z]$"),
        "Udyam Registration Certificate" to Regex("^UDYAM-[A-Z]{2}-[0-9]{2}-[0-9]{7}$"),
        "ABHA Card (Ayushman Bharat)" to Regex("^[0-9]{2}-[0-9]{4}-[0-9]{4}-[0-9]{4}$"),
        "Bank Passbook" to Regex("^([0-9]{9,18}|[A-Z]{4}0[A-Z0-9]{6})$"),
        "Aadhaar Card" to Regex("^\\[.*(Protected|Verified)\\]$")
    )

    /**
     * @param ocrConfidence mean recognizer confidence 0..1, or null when the engine gave none.
     * @param expectedName the member folder the file was found in, if any.
     */
    fun assess(p: ParsedDocumentPayload, ocrConfidence: Double?, expectedName: String?, textLength: Int): Report {
        val issues = mutableListOf<String>()
        var score = 0.0

        val ocr = ocrConfidence ?: 0.70
        score += 0.30 * ocr.coerceIn(0.0, 1.0)
        if (ocrConfidence != null && ocrConfidence < 0.60) issues += "Low text clarity (${(ocrConfidence * 100).toInt()}%)"
        if (textLength < 25) issues += "!Very little readable text"

        if (p.docSubType != GENERIC_SUBTYPE) score += 0.20 else issues += "Document type not recognised"

        val number = p.documentNumber.trim()
        val format = NUMBER_FORMATS[p.docSubType]
        when {
            number in UNPARSED_NUMBERS -> issues += "!Document number not found"
            format != null && format.matches(number) -> score += 0.25
            format != null -> { score += 0.08; issues += "!Number doesn't match the usual ${p.docSubType} format" }
            else -> score += 0.17
        }

        val nameKnown = p.extractedName.isNotBlank() && p.extractedName != UNKNOWN_NAME
        if (nameKnown) score += 0.10 else issues += "Holder name not found"

        if (expectedName != null && expectedName.isNotBlank()) {
            if (nameKnown) {
                val sim = NameSimilarity.compare(p.extractedName, expectedName)?.score ?: 0.0
                when {
                    sim >= NameSimilarity.SUGGEST_THRESHOLD -> score += 0.15
                    sim >= 0.65 -> { score += 0.07; issues += "Name on document ('${p.extractedName}') differs slightly from folder '$expectedName'" }
                    else -> issues += "!Name on document ('${p.extractedName}') doesn't match folder '$expectedName'"
                }
            } else {
                score += 0.08 // Folder still tells us who it belongs to.
            }
        } else {
            score += if (nameKnown) 0.10 else 0.0
        }

        if (!isPlausibleDate(p.issueDate)) issues += "!Issue date looks wrong (${p.issueDate})"
        if (!isPlausibleDate(p.expiryDate)) issues += "!Expiry date looks wrong (${p.expiryDate})"

        return Report(score.coerceIn(0.0, 1.0), issues)
    }

    private fun isPlausibleDate(iso: String?): Boolean {
        if (iso.isNullOrBlank()) return true
        val d = ExpiryDates.parse(iso) ?: return false
        return d.year in 1900..(LocalDate.now().year + 60)
    }

    // ------------------------------------------------------------------ file-name hints

    private val FILE_HINTS: List<Triple<Regex, String, Pair<String, String>>> = listOf(
        Triple(Regex("\\b(PAN|PANCARD)\\b"), "PAN Card", "NATIONAL_ID" to "Income Tax Department"),
        Triple(Regex("\\b(AADHAAR|AADHAR|ADHAR|ADHAAR|UID|UIDAI)\\b"), "Aadhaar Card", "NATIONAL_ID" to "UIDAI (Govt. of India)"),
        Triple(Regex("\\bPASSPORT\\b"), "Indian Passport", "NATIONAL_ID" to "Ministry of External Affairs"),
        Triple(Regex("\\b(DL|DRIVING|LICENCE|LICENSE)\\b"), "Driving Licence (DL)", "NATIONAL_ID" to "State Transport Dept. / MoRTH"),
        Triple(Regex("\\b(VOTER|EPIC|ELECTION)\\b"), "Voter ID Card (EPIC)", "NATIONAL_ID" to "Election Commission of India"),
        Triple(Regex("\\b(RC|VEHICLE|REGISTRATION CERTIFICATE)\\b"), "Vehicle RC Card", "NATIONAL_ID" to "State Transport Dept. / RTO"),
        Triple(Regex("\\b(PASSBOOK|BANK|CHEQUE)\\b"), "Bank Passbook", "NATIONAL_ID" to "Banking Institution"),
        Triple(Regex("\\b(RATION)\\b"), "Ration Card", "NATIONAL_ID" to "Food & Civil Supplies Dept."),
        Triple(Regex("\\b(BIRTH)\\b"), "Birth Certificate", "NATIONAL_CERT" to "Registrar of Births & Deaths"),
        Triple(Regex("\\b(MARRIAGE|NIKAH)\\b"), "Marriage Certificate", "NATIONAL_CERT" to "Registrar of Marriages"),
        Triple(Regex("\\b(MARKS|MARKSCARD|MARKSHEET|SSLC|PUC|DEGREE|TRANSCRIPT)\\b"), "Marks Card / Educational Certificate", "EDUCATION" to "Education Board / University"),
        Triple(Regex("\\b(INCOME|CASTE|NADAKACHERI)\\b"), "Nadakacheri Income & Caste Certificate", "KARNATAKA_CERT" to "Revenue Dept., Karnataka (Nadakacheri)"),
        Triple(Regex("\\b(ABHA|AYUSHMAN)\\b"), "ABHA Card (Ayushman Bharat)", "NATIONAL_ID" to "National Health Authority"),
        Triple(Regex("\\b(INSURANCE|POLICY)\\b"), "Insurance Policy", "FINANCE" to "Insurance Company")
    )

    /** "Siraj_PAN-front.jpg" -> (subType, category, authority) for PAN Card. */
    fun hintFromFileName(fileName: String): Triple<String, String, String>? {
        val base = fileName.substringBeforeLast('.').uppercase()
            .replace(Regex("([A-Z])([0-9])"), "$1 $2")
            .replace(Regex("[^A-Z0-9]+"), " ")
        return FILE_HINTS.firstOrNull { it.first.containsMatchIn(base) }?.let { (_, sub, ca) -> Triple(sub, ca.first, ca.second) }
    }

    /**
     * Applies a file-name hint only when OCR could not classify the document itself; a confident
     * OCR classification is never overridden.
     */
    fun applyFileNameHint(p: ParsedDocumentPayload, fileName: String): Pair<ParsedDocumentPayload, Boolean> {
        if (p.docSubType != GENERIC_SUBTYPE) return p to false
        val hint = hintFromFileName(fileName) ?: return p to false
        return p.copy(docSubType = hint.first, docCategory = hint.second, issuingAuthority = hint.third) to true
    }

    /** Document types where one person has only one (front/back scans are pages of the same record). */
    val SINGLETON_SUBTYPES = setOf(
        "PAN Card", "Aadhaar Card", "Voter ID Card (EPIC)", "Driving Licence (DL)", "Indian Passport",
        "ABHA Card (Ayushman Bharat)", "Birth Certificate", "Ration Card"
    )

    fun isUnparsedNumber(n: String): Boolean = n.trim() in UNPARSED_NUMBERS || n.startsWith("[")
}
