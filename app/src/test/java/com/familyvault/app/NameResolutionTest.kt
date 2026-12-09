package com.familyvault.app

import com.familyvault.app.data.local.FamilyMemberEntity
import com.familyvault.app.domain.NameResolutionEngine
import com.familyvault.app.domain.NameResolutionResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NameResolutionTest {
    private fun member(id: Long, name: String) = FamilyMemberEntity(
        id, name, NameResolutionEngine.normalizeToSortedTokens(name),
        NameResolutionEngine.computePhoneticSignature(name), null, "Family Member"
    )

    @Test fun wordOrderSwapIsExactMatch() {
        val res = NameResolutionEngine.resolveIdentity("Riyaz Mohammed", listOf(member(1, "Mohammed Riyaz")), null)
        assertTrue(res is NameResolutionResult.ExactOrAliasMatch)
    }

    @Test fun honorificsAreIgnored() {
        assertEquals(
            NameResolutionEngine.normalizeToSortedTokens("Mohammed Riyaz"),
            NameResolutionEngine.normalizeToSortedTokens("Mr. Mohammed Riyaz")
        )
    }

    @Test fun unknownNameIsNewMember() {
        val res = NameResolutionEngine.resolveIdentity("Lakshmi Narayan", listOf(member(1, "Mohammed Riyaz")), null)
        assertTrue(res is NameResolutionResult.NewMemberDetected)
    }

    @Test fun savedAliasWins() {
        val m = member(7, "Mohammed Riyaz")
        val res = NameResolutionEngine.resolveIdentity("M Riyaz", listOf(m), 7)
        assertTrue(res is NameResolutionResult.ExactOrAliasMatch)
    }
}
