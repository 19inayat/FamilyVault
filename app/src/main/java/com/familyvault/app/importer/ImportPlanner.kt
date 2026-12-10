package com.familyvault.app.importer

import com.familyvault.app.domain.ExtractionQuality
import com.familyvault.app.domain.NameResolutionEngine
import com.familyvault.app.domain.NameSimilarity

/** A vault member and every spelling they are known by (canonical name + saved aliases). */
data class MemberRef(val id: Long, val name: String, val names: List<String>)

enum class GroupKind { FOLDER, NAME_ON_DOCUMENT, UNASSIGNED }

/**
 * Documents that will go to the same person: one member folder, or (for files sitting directly
 * in the picked folder) the same name read from the documents.
 */
data class ImportGroup(
    val key: String,
    val kind: GroupKind,
    val displayName: String,
    val docs: List<StagedDocument>,
    val exact: MemberRef?,
    val suggestions: List<NameSimilarity.Candidate<MemberRef>>,
    /** Other groups in this same scan that look like the same person ("Siraj" and "Seeraj" folders). */
    val similarGroupKeys: List<String>
) {
    /**
     * What happens if the user does nothing. Null means the user must decide first: a near-match
     * to an existing member is never applied automatically.
     */
    val defaultTarget: MemberTarget?
        get() = when {
            exact != null -> MemberTarget.Existing(exact.id, exact.name)
            suggestions.isNotEmpty() -> null
            kind == GroupKind.UNASSIGNED || displayName.isBlank() -> null
            else -> MemberTarget.New(displayName)
        }
}

object ImportPlanner {

    fun exactMatch(name: String, members: List<MemberRef>): MemberRef? {
        val tokens = NameResolutionEngine.normalizeToSortedTokens(name)
        if (tokens.isBlank()) return null
        return members.firstOrNull { m ->
            m.names.any { n -> NameResolutionEngine.normalizeToSortedTokens(n).equals(tokens, ignoreCase = true) }
        }
    }

    fun suggestions(name: String, members: List<MemberRef>, exclude: MemberRef? = null) =
        NameSimilarity.rank(name, members.filter { it.id != exclude?.id }, { it.names })

    fun group(staged: List<StagedDocument>, members: List<MemberRef>): List<ImportGroup> {
        val usable = staged.filter { !it.failed }
        val buckets = linkedMapOf<String, Triple<GroupKind, String, MutableList<StagedDocument>>>()
        for (d in usable) {
            val (key, kind, display) = when {
                d.folderName != null -> {
                    val display = NameSimilarity.displayNameFromFolder(d.folderName)
                    Triple("folder:${d.folderName}", if (display.isBlank()) GroupKind.UNASSIGNED else GroupKind.FOLDER, display)
                }
                d.payload.extractedName.isNotBlank() && d.payload.extractedName != ExtractionQuality.UNKNOWN_NAME -> {
                    val tokens = NameResolutionEngine.normalizeToSortedTokens(d.payload.extractedName)
                    Triple("name:$tokens", GroupKind.NAME_ON_DOCUMENT, d.payload.extractedName)
                }
                else -> Triple("unassigned", GroupKind.UNASSIGNED, "")
            }
            buckets.getOrPut(key) { Triple(kind, display, mutableListOf()) }.third += d
        }

        // Root-level files whose names are near-identical go into one group too ("Siraj Ahmed" / "Siraj Ahmad").
        val keys = buckets.keys.toList()
        val clusterNames = keys.map { buckets.getValue(it).second }
        val clusters = NameSimilarity.cluster(clusterNames)
        val similar = mutableMapOf<String, List<String>>()
        for (c in clusters) {
            val members = c.map { keys[it] }.filter { buckets.getValue(it).first != GroupKind.UNASSIGNED }
            members.forEach { k -> similar[k] = members.filter { it != k } }
        }

        return keys.map { key ->
            val (kind, display, docs) = buckets.getValue(key)
            val exact = if (kind == GroupKind.UNASSIGNED) null else exactMatch(display, members)
            val sugg = if (kind == GroupKind.UNASSIGNED || exact != null) emptyList() else suggestions(display, members)
            ImportGroup(key, kind, display, docs.toList(), exact, sugg, similar[key].orEmpty())
        }.sortedWith(compareBy({ it.kind == GroupKind.UNASSIGNED }, { it.displayName.lowercase() }))
    }

    /** Folder spellings worth remembering for the chosen member, so the next scan matches without asking. */
    fun aliasesFor(group: ImportGroup, target: MemberTarget): List<String> {
        if (target !is MemberTarget.Existing || group.kind == GroupKind.UNASSIGNED) return emptyList()
        val same = NameResolutionEngine.normalizeToSortedTokens(group.displayName)
            .equals(NameResolutionEngine.normalizeToSortedTokens(target.displayName), ignoreCase = true)
        return if (same || group.displayName.isBlank()) emptyList() else listOf(group.displayName)
    }

    /**
     * Documents inside a member folder whose printed name clearly belongs to someone else
     * (for example a wife's Aadhaar kept in the husband's folder).
     */
    fun nameMismatch(doc: StagedDocument, group: ImportGroup): Boolean {
        if (group.kind != GroupKind.FOLDER) return false
        val n = doc.payload.extractedName
        if (n.isBlank() || n == ExtractionQuality.UNKNOWN_NAME) return false
        val s = NameSimilarity.compare(n, group.displayName)?.score ?: return false
        return s < 0.65
    }
}
