package com.familyvault.app.domain

import kotlin.math.max
import kotlin.math.min

/**
 * Near-duplicate name detection tuned for Indian / South-Asian spellings (Siraj, Seeraj, Seraj,
 * Siraaj all "sound the same"). Pure Kotlin so it is unit tested on the JVM.
 *
 * The score combines three independent signals per name token:
 *  1. a phonetic fold (EE->I, AA->A, OO->U, PH->F, SH->S, Z->S, doubled letters collapsed, ...),
 *  2. a consonant skeleton (first letter + consonants of the fold),
 *  3. Jaro-Winkler and Levenshtein distance on the folded spelling,
 * then aligns tokens between the two names so "Siraj" also matches "Mohammed Siraj" and
 * "Siraj Ahmed" matches "Ahmed Seeraj". Results are only ever used as *suggestions*: the user
 * always confirms before data is moved.
 */
object NameSimilarity {

    /** At or above this score the app asks "is this the same person?". */
    const val SUGGEST_THRESHOLD = 0.82

    /** Two folders in the same import are pre-grouped only above this stricter score. */
    const val FOLDER_CLUSTER_THRESHOLD = 0.90

    data class Match(val score: Double, val reason: String)

    data class Candidate<T>(val item: T, val name: String, val score: Double, val reason: String)

    private val HONORIFICS = setOf(
        "MR", "MRS", "MS", "MISS", "SRI", "SMT", "SHREE", "SHRI", "KUMARI", "KUM", "DR", "PROF",
        "LATE", "MASTER", "BABY", "SELVI", "THIRU"
    )

    private val SYNONYMS = mapOf(
        "MOHD" to "MOHAMMED", "MD" to "MOHAMMED", "MOHAMED" to "MOHAMMED", "MOHAMMAD" to "MOHAMMED",
        "MUHAMMAD" to "MOHAMMED", "MUHAMMED" to "MOHAMMED", "MAHAMMAD" to "MOHAMMED", "MAHAMMED" to "MOHAMMED",
        "MOHAMMADH" to "MOHAMMED", "ABD" to "ABDUL", "SK" to "SHAIKH", "SHEIKH" to "SHAIKH", "SHAIK" to "SHAIKH"
    )

    /** Folder names often carry noise like "01 - Siraj (docs)", "Siraj_Documents", "SIRAJ-2023". */
    private val FOLDER_NOISE = setOf(
        "DOC", "DOCS", "DOCUMENT", "DOCUMENTS", "FILES", "FILE", "SCAN", "SCANS", "SCANNED", "ID", "IDS",
        "CARDS", "CARD", "PAPERS", "CERTIFICATES", "PERSONAL", "FOLDER", "NEW", "COPY", "BACKUP", "OLD"
    )

    /** Cleans a folder name into a person's display name ("02_seeraj_docs" -> "Seeraj"). */
    fun displayNameFromFolder(folderName: String): String {
        val words = folderName
            .replace(Regex("([a-z])([A-Z])"), "$1 $2")
            .replace(Regex("[^A-Za-z.]+"), " ")
            .split(' ')
            .map { it.trim('.') }
            .filter { it.isNotBlank() && it.uppercase() !in FOLDER_NOISE && it.uppercase() !in HONORIFICS }
        return words.joinToString(" ") { w -> w.lowercase().replaceFirstChar { it.uppercase() } }
    }

    fun tokens(name: String): List<String> = name
        .uppercase()
        .replace(Regex("([A-Z])\\.([A-Z])"), "$1 $2")
        .replace(Regex("[^A-Z\\s]"), " ")
        .split(Regex("\\s+"))
        .filter { it.isNotEmpty() && it !in HONORIFICS }
        .map { SYNONYMS[it] ?: it }

    /** Phonetic fold of one upper-case token. */
    fun fold(token: String): String {
        if (token.isEmpty()) return token
        var s = token
        val digraphs = listOf(
            "PH" to "F", "BH" to "B", "DH" to "D", "TH" to "T", "KH" to "K", "GH" to "G", "SH" to "S",
            "CK" to "K", "Q" to "K", "Z" to "S", "W" to "V", "X" to "KS", "CE" to "SE", "CI" to "SI"
        )
        digraphs.forEach { (a, b) -> s = s.replace(a, b) }
        val vowels = listOf("EE" to "I", "II" to "I", "IE" to "I", "EI" to "I", "OO" to "U", "OU" to "U", "AA" to "A", "UU" to "U")
        vowels.forEach { (a, b) -> s = s.replace(a, b) }
        s = s.replace('E', 'I').replace('O', 'U')
        // Y acts as a vowel except at the very start (Yusuf) -> Riyaz ~ Riaz, Aysha ~ Aisha.
        s = s.first() + s.drop(1).replace('Y', 'I')
        // Trailing H after a vowel is silent: Fatimah ~ Fatima, Sarah ~ Sara.
        if (s.length > 3 && s.endsWith("H") && s[s.length - 2] in "AIU") s = s.dropLast(1)
        s = s.replace(Regex("(.)\\1+"), "$1")
        // Vowel runs created by the rules above (RIAJ, AISA) collapse to the first vowel.
        s = s.replace(Regex("([AIU])[AIU]+"), "$1")
        return s
    }

    fun skeleton(token: String): String {
        val f = fold(token)
        if (f.isEmpty()) return f
        return (f.first() + f.drop(1).replace(Regex("[AIU]"), "")).replace(Regex("(.)\\1+"), "$1")
    }

    private fun tokenScore(a: String, b: String): Match {
        if (a == b) return Match(1.0, "Same name")
        if (a.length == 1 || b.length == 1) {
            val (init, full) = if (a.length == 1) a to b else b to a
            return if (full.startsWith(init)) Match(0.80, "Initial matches") else Match(0.0, "")
        }
        val fa = fold(a)
        val fb = fold(b)
        if (fa == fb) return Match(0.96, "Sounds the same")
        val jw = NameResolutionEngine.jaroWinklerSimilarity(fa, fb)
        val lev = NameResolutionEngine.levenshteinDistance(fa, fb)
        val sameSkeleton = skeleton(a) == skeleton(b) && skeleton(a).length >= 2
        return when {
            sameSkeleton && jw >= 0.80 -> Match(max(jw, 0.86), "Similar sound")
            sameSkeleton -> Match(jw, "Similar sound")
            // Different consonants in a short name usually mean a different person (Raza / Raja).
            min(fa.length, fb.length) <= 5 -> Match(jw * 0.90, "Similar spelling")
            lev == 1 -> Match(max(jw, 0.88), "One letter different")
            else -> Match(jw * 0.95, "Similar spelling")
        }
    }

    /** Similarity of two full names, or null when either is empty. */
    fun compare(nameA: String, nameB: String): Match? {
        val ta = tokens(nameA)
        val tb = tokens(nameB)
        if (ta.isEmpty() || tb.isEmpty()) return null
        if (ta.sorted() == tb.sorted()) return Match(1.0, "Same name")

        val (short, long) = if (ta.size <= tb.size) ta to tb else tb to ta
        val unused = long.toMutableList()
        val scores = mutableListOf<Match>()
        for (t in short.sortedByDescending { it.length }) {
            var best = Match(0.0, "")
            var bestIdx = -1
            unused.forEachIndexed { i, u ->
                val m = tokenScore(t, u)
                if (m.score > best.score) { best = m; bestIdx = i }
            }
            if (bestIdx >= 0) unused.removeAt(bestIdx)
            scores += best
        }
        val avg = scores.sumOf { it.score } / scores.size
        val weakest = scores.minByOrNull { it.score } ?: return null
        val coverage = short.size.toDouble() / long.size
        var aligned = avg * (0.86 + 0.14 * coverage)
        // Every token must be a plausible match, otherwise "Siraj Ahmed" vs "Siraj Khan" would pass.
        if (weakest.score < 0.75) aligned = min(aligned, weakest.score + 0.05)
        val alignedReason = when {
            short.size < long.size && weakest.score >= 0.80 -> "Part of the full name (${weakest.reason.lowercase()})"
            else -> weakest.reason
        }

        // Spacing differences: "Mohammed Siraj" vs "Mohammedsiraj".
        val joinedA = ta.joinToString("") { fold(it) }
        val joinedB = tb.joinToString("") { fold(it) }
        val joinedJw = if (ta.size != tb.size) NameResolutionEngine.jaroWinklerSimilarity(joinedA, joinedB) else 0.0
        val joinedScore = if (joinedA == joinedB) 0.95 else if (joinedJw >= 0.93) joinedJw * 0.95 else 0.0

        return if (joinedScore > aligned) Match(joinedScore, "Same name, different spacing")
        else Match(aligned.coerceIn(0.0, 1.0), alignedReason)
    }

    /** Ranked candidates at or above [threshold], best first. */
    fun <T> rank(
        name: String,
        items: List<T>,
        namesOf: (T) -> List<String>,
        threshold: Double = SUGGEST_THRESHOLD,
        limit: Int = 3
    ): List<Candidate<T>> = items.mapNotNull { item ->
        val names = namesOf(item)
        val best = names.mapNotNull { n -> compare(name, n)?.let { n to it } }.maxByOrNull { it.second.score }
            ?: return@mapNotNull null
        if (best.second.score >= threshold) Candidate(item, names.first(), best.second.score, best.second.reason) else null
    }.sortedByDescending { it.score }.take(limit)

    /** Groups names that are near-identical (e.g. folders "Siraj" and "Seeraj"). Returns index groups of size >= 2. */
    fun cluster(names: List<String>, threshold: Double = FOLDER_CLUSTER_THRESHOLD): List<List<Int>> {
        val parent = IntArray(names.size) { it }
        fun find(x: Int): Int { var r = x; while (parent[r] != r) r = parent[r]; return r }
        for (i in names.indices) for (j in i + 1 until names.size) {
            val s = compare(names[i], names[j])?.score ?: 0.0
            if (s >= threshold) parent[find(i)] = find(j)
        }
        return names.indices.groupBy { find(it) }.values.filter { it.size >= 2 }
    }
}
