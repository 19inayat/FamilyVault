package com.familyvault.app

import com.familyvault.app.domain.NameSimilarity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NameSimilarityTest {
    private fun score(a: String, b: String) = NameSimilarity.compare(a, b)?.score ?: 0.0

    @Test fun sirajSpellingVariantsAreSuggested() {
        val variants = listOf("Seeraj", "Seraj", "Siraaj", "SIRAJ", "siraj ")
        variants.forEach { v ->
            assertTrue("$v should match Siraj (${score(v, "Siraj")})", score(v, "Siraj") >= NameSimilarity.SUGGEST_THRESHOLD)
        }
        // Every pair of variants also matches each other.
        val all = listOf("Siraj") + variants
        for (a in all) for (b in all) assertTrue("$a~$b", score(a, b) >= NameSimilarity.SUGGEST_THRESHOLD)
    }

    @Test fun commonIndianVariantsAreSuggested() {
        listOf(
            "Mohd Riyaz" to "Mohammed Riaz",
            "Ayesha" to "Aisha",
            "Fatimah" to "Fatima",
            "Zubair" to "Zubeir",
            "Shaik Sameer" to "Sheikh Samir",
            "Mohammed Siraj" to "Mohammedsiraj",
            "Siraj" to "Mohammed Siraj",
            "Lakshmi" to "Laxmi",
            "Prathibha" to "Pratibha"
        ).forEach { (a, b) -> assertTrue("$a ~ $b (${score(a, b)})", score(a, b) >= NameSimilarity.SUGGEST_THRESHOLD) }
    }

    @Test fun differentPeopleAreNotSuggested() {
        listOf(
            "Siraj" to "Suresh",
            "Siraj" to "Ayesha",
            "Siraj Ahmed" to "Siraj Khan",
            "Raza" to "Raja",
            "Mohammed Riyaz" to "Mohammed Imran",
            "Asha" to "Usha Rani",
            "Lakshmi Narayan" to "Mohammed Riyaz"
        ).forEach { (a, b) -> assertTrue("$a !~ $b (${score(a, b)})", score(a, b) < NameSimilarity.SUGGEST_THRESHOLD) }
    }

    @Test fun folderNamesAreCleaned() {
        assertEquals("Seeraj", NameSimilarity.displayNameFromFolder("02_seeraj_docs"))
        assertEquals("Mohammed Siraj", NameSimilarity.displayNameFromFolder("MohammedSiraj"))
        assertEquals("Ayesha Banu", NameSimilarity.displayNameFromFolder("Mrs. AYESHA BANU (Documents)"))
    }

    @Test fun rankPutsBestFirst() {
        val members = listOf("Suresh", "Siraj", "Mohammed Siraj Ahmed")
        val ranked = NameSimilarity.rank("Seeraj", members, { listOf(it) })
        assertEquals("Siraj", ranked.first().name)
        assertTrue(ranked.none { it.name == "Suresh" })
    }

    @Test fun clusterGroupsSimilarFolders() {
        val groups = NameSimilarity.cluster(listOf("Siraj", "Ayesha", "Seeraj", "Aisha", "Imran"))
        assertEquals(2, groups.size)
        assertTrue(groups.any { it.toSet() == setOf(0, 2) })
        assertTrue(groups.any { it.toSet() == setOf(1, 3) })
    }
}
