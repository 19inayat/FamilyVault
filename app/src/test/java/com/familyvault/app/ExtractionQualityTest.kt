package com.familyvault.app

import com.familyvault.app.domain.DocumentParserEngine
import com.familyvault.app.domain.ExtractionQuality
import com.familyvault.app.domain.ParsedDocumentPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtractionQualityTest {
    private fun payload(
        sub: String = "PAN Card", number: String = "ABCPE1234F", name: String = "Siraj Ahmed",
        issue: String? = null, expiry: String? = null
    ) = ParsedDocumentPayload("NATIONAL_ID", sub, "Income Tax Department", name, number, issue, expiry, null, "{}", "x".repeat(100))

    @Test fun cleanPanInMatchingFolderIsHighConfidence() {
        val r = ExtractionQuality.assess(payload(), 0.93, "Seeraj Ahmed", 200)
        assertFalse(r.issues.toString(), r.needsReview)
        assertTrue(r.score >= 0.9)
    }

    @Test fun wrongFolderNameNeedsReview() {
        val r = ExtractionQuality.assess(payload(name = "Ayesha Banu"), 0.95, "Siraj", 200)
        assertTrue(r.needsReview)
        assertTrue(r.issues.any { it.contains("doesn't match folder") })
    }

    @Test fun malformedNumberNeedsReview() {
        val r = ExtractionQuality.assess(payload(number = "ABC1234"), 0.9, null, 200)
        assertTrue(r.needsReview)
    }

    @Test fun missingNumberAndLowClarityNeedsReview() {
        val r = ExtractionQuality.assess(payload(sub = ExtractionQuality.GENERIC_SUBTYPE, number = "UNPARSED-NO"), 0.4, null, 200)
        assertTrue(r.needsReview)
        assertTrue(r.score < ExtractionQuality.REVIEW_THRESHOLD)
    }

    @Test fun impossibleDateIsFlagged() {
        val r = ExtractionQuality.assess(payload(expiry = "2999-01-01"), 0.95, null, 200)
        assertTrue(r.needsReview)
    }

    @Test fun fileNameHints() {
        assertEquals("PAN Card", ExtractionQuality.hintFromFileName("Siraj_PAN-front.jpg")?.first)
        assertEquals("Aadhaar Card", ExtractionQuality.hintFromFileName("aadhar back.png")?.first)
        assertEquals("Indian Passport", ExtractionQuality.hintFromFileName("Passport2019.pdf")?.first)
        assertNull(ExtractionQuality.hintFromFileName("IMG_20230101_1200.jpg"))
        assertNull(ExtractionQuality.hintFromFileName("company.jpg"))
    }

    @Test fun fileNameHintNeverOverridesOcr() {
        val (p, used) = ExtractionQuality.applyFileNameHint(payload(sub = "Voter ID Card (EPIC)"), "pan.jpg")
        assertFalse(used)
        assertEquals("Voter ID Card (EPIC)", p.docSubType)
        val (g, used2) = ExtractionQuality.applyFileNameHint(payload(sub = ExtractionQuality.GENERIC_SUBTYPE), "pan.jpg")
        assertTrue(used2)
        assertEquals("PAN Card", g.docSubType)
    }

    @Test fun verhoeffIsReal() {
        assertTrue(DocumentParserEngine.validateVerhoeffChecksum("234123412346"))
        assertFalse(DocumentParserEngine.validateVerhoeffChecksum("234123412345"))
        assertFalse(DocumentParserEngine.validateVerhoeffChecksum("123412341234"))
    }

    @Test fun monthNameDatesAreParsed() {
        val p = DocumentParserEngine.parseDocumentText(
            "REPUBLIC OF INDIA\\nPASSPORT\\nDate of Issue : 05 MAR 2019\\nDate of Expiry : 04-Mar-2029\\nName : Siraj Ahmed"
                .replace("\\n", "\n")
        )
        assertEquals("2029-03-04", p.expiryDate)
        assertEquals("2019-03-05", p.issueDate)
    }

    @Test fun impossibleDatesAreIgnored() {
        val p = DocumentParserEngine.parseDocumentText("Name : Siraj Ahmed\nValid Till : 39/19/2030")
        assertNull(p.expiryDate)
    }
}
