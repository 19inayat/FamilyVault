package com.familyvault.app

import com.familyvault.app.domain.ParsedDocumentPayload
import com.familyvault.app.importer.GroupKind
import com.familyvault.app.importer.ImportPlanner
import com.familyvault.app.importer.MemberRef
import com.familyvault.app.importer.MemberTarget
import com.familyvault.app.importer.StagedDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportPlannerTest {
    private var n = 0
    private fun doc(folder: String?, name: String = "Unknown Member") = StagedDocument(
        id = "h${n++}", relativePath = "${folder ?: ""}/f$n.jpg", fileName = "f$n.jpg", folderName = folder, pages = emptyList(),
        payload = ParsedDocumentPayload("NATIONAL_ID", "PAN Card", "x", name, "ABCPE1234F", null, null, null, "{}", ""),
        ocrConfidence = 0.9, score = 0.9, issues = emptyList(), needsReview = false, usedFileNameHint = false
    )

    private val members = listOf(MemberRef(1, "Siraj", listOf("Siraj")), MemberRef(2, "Ayesha Banu", listOf("Ayesha Banu", "AYESHA")))

    @Test fun exactFolderMatchSavesToExistingMember() {
        val g = ImportPlanner.group(listOf(doc("Siraj"), doc("SIRAJ")), members)
        val siraj = g.first { it.key == "folder:Siraj" }
        assertEquals(MemberTarget.Existing(1, "Siraj"), siraj.defaultTarget)
    }

    @Test fun nearMatchFolderMustBeConfirmed() {
        val g = ImportPlanner.group(listOf(doc("Seeraj")), members).single()
        assertNull("near match must not be applied automatically", g.defaultTarget)
        assertEquals("Siraj", g.suggestions.first().name)
        assertEquals(listOf("Seeraj"), ImportPlanner.aliasesFor(g, MemberTarget.Existing(1, "Siraj")))
    }

    @Test fun aliasMatchIsExact() {
        val g = ImportPlanner.group(listOf(doc("Ayesha")), members).single()
        assertEquals(MemberTarget.Existing(2, "Ayesha Banu"), g.defaultTarget)
    }

    @Test fun unknownFolderBecomesNewMember() {
        val g = ImportPlanner.group(listOf(doc("02_Imran_docs")), members).single()
        assertEquals(MemberTarget.New("Imran"), g.defaultTarget)
    }

    @Test fun similarFoldersInSameScanAreLinked() {
        val g = ImportPlanner.group(listOf(doc("Imran"), doc("Imraan")), members)
        assertEquals(2, g.size)
        assertTrue(g.all { it.similarGroupKeys.size == 1 })
    }

    @Test fun rootFilesGroupByNameOnDocument() {
        val g = ImportPlanner.group(listOf(doc(null, "Imran Khan"), doc(null, "Khan Imran"), doc(null)), members)
        assertEquals(2, g.size)
        assertEquals(GroupKind.NAME_ON_DOCUMENT, g.first().kind)
        assertEquals(2, g.first().docs.size)
        assertEquals(GroupKind.UNASSIGNED, g.last().kind)
        assertNull(g.last().defaultTarget)
    }

    @Test fun mismatchedNameInFolderIsDetected() {
        val d1 = doc("Siraj", "Ayesha Banu")
        val d2 = doc("Siraj", "Seeraj")
        val g = ImportPlanner.group(listOf(d1, d2), members).single()
        assertTrue(ImportPlanner.nameMismatch(d1, g))
        assertFalse(ImportPlanner.nameMismatch(d2, g))
    }
}
