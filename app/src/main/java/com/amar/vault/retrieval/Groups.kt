package com.amar.vault.retrieval

import com.amar.vault.VaultConfig
import com.amar.vault.VaultItem

object MeaningLane {

    suspend fun resolve(
        scan: MeaningScan,
        repository: SearchRepository,
        meaning: MeaningRetriever,
        only: ((VaultItem) -> Boolean)?,
        onePerDocument: Boolean,
        gate: MeaningGate = MeaningGate(),
    ): MeaningResult {
        val documents = HashMap<String, Document>()
        // Filter before grouping. A stale or excluded page must never select the document
        // or provide support for a weaker passage on another page.
        for (batch in scan.hits.asSequence().filter { gate.candidate(it.score, it.margin) }.chunked(400)) {
            val rows = repository.getByIds(batch.map { it.rowId }).associateBy { it.id }
            for (hit in batch) {
                val row = rows[hit.rowId] ?: continue
                if (only != null && !only(row)) continue
                if (!meaning.isCurrent(row)) continue
                val key = if (onePerDocument) row.parentDocumentId ?: row.id else row.id
                val evidence = gate.evidence(row.ocrText, hit) ?: continue
                // Bound the number of full OCR rows kept alive during a broad search.
                val doc = documents.getOrPut(key) { Document(documents.size < gate.limit) }
                doc.add(hit, row, evidence)
            }
        }
        val ranked = documents.values.sortedWith(compareByDescending<Document> { it.rank }
            .thenByDescending { it.best.score }.thenBy { it.best.rowId })
        val closest = ranked.take(gate.limit)
        // Only add a few nearby candidates when there is independent support for an answer.
        val supported = ranked.any { it.supported }
        val bestRank = ranked.firstOrNull()?.rank ?: 0f
        val shown = ranked.asSequence().filterIndexed { place, doc ->
            doc.strong || (supported && place < MeaningGate.SUPPLEMENT_LIMIT &&
                doc.rank >= bestRank - MeaningGate.SUPPLEMENT_GAP)
        }.take(gate.limit).toList()

        // Only broad searches need a second read. Recheck rows that may have changed.
        val missing = (closest + shown).filter { it.row == null }.associateBy { it.best.rowId }
        for (batch in missing.keys.chunked(400)) {
            for (row in repository.getByIds(batch)) {
                if ((only == null || only(row)) && meaning.isCurrent(row)) missing[row.id]?.row = row
            }
        }
        fun matches(docs: List<Document>) = docs.mapNotNull { doc ->
            val hit = doc.best
            doc.row?.let { MeaningMatch(it, hit.score, hit.margin, scan.standing(hit.score)) }
        }
        val results = matches(shown)
        return MeaningResult(results, matches(closest), gate.verdict(results, scan.coverage), scan.coverage,
            mean = scan.mean, deviation = scan.deviation)
    }

    private class Document(private val keepRow: Boolean) {
        lateinit var best: MeaningHit
        var row: VaultItem? = null
        private var first = Float.NEGATIVE_INFINITY
        private var second = Float.NEGATIVE_INFINITY
        var strong = false
        var supported = false

        // Cap the advantage of a second passage regardless of document length.
        val rank: Float get() = first + 0.5f * (second - MeaningGate.CANDIDATE_FLOOR).coerceIn(0f, 0.08f)

        fun add(hit: MeaningHit, item: VaultItem, evidence: MeaningGate.Evidence) {
            strong = strong || evidence.strong
            supported = supported || evidence.supported
            val score = evidence.rank
            if (score > first || (score == first && hit.rowId < best.rowId)) {
                second = first
                first = score
                best = hit
                if (keepRow) row = item
            } else if (score > second && hit.rowId != best.rowId) {
                second = score
            }
        }
    }
}

class MeaningGate(
    val limit: Int = VaultConfig.Retrieval.MEANING_SHOWN,
    query: String = "",
) {
    companion object {
        const val CANDIDATE_FLOOR = 0.25f
        const val SUPPLEMENT_LIMIT = 5
        const val SUPPLEMENT_GAP = 0.07f
        private val FILLERS = setOf("how", "what", "when", "where", "which", "why", "who", "does", "do",
            "show", "find", "give", "tell", "about", "using", "some", "from", "through", "have", "has",
            "you", "your", "with", "over", "many", "every", "क्या", "कैसे", "क्यों", "कब", "wala", "kya", "kaise")
        private fun mostlyHindi(text: String) = text.count { it in '\u0900'..'\u097f' } > text.length / 5
        private fun stem(word: String) =
            if (word.length > 4 && word.endsWith('s') && !word.endsWith("ss")) word.dropLast(1) else word
    }

    private val distinct = QueryWord.of(query.lowercase()).distinctBy { it.bare }.size
    private val terms = KeywordWords.of(query).split(' ').filter {
        it.length > 1 && !com.amar.vault.ResultWording.isSmall(it) && it !in FILLERS
    }.mapTo(HashSet(), ::stem)
    private val hindi = mostlyHindi(query)
    private val descriptive = distinct >= 5 && terms.size >= 3
    private val specificMargin = if (distinct >= 4)
        VaultConfig.Retrieval.MEANING_DESCRIPTIVE_MARGIN else VaultConfig.Retrieval.MEANING_SPECIFIC_MARGIN

    fun accepts(score: Float, margin: Float): Boolean =
        (score >= VaultConfig.Retrieval.MEANING_FIXED_SCORE && margin >= VaultConfig.Retrieval.MEANING_FIXED_MARGIN) ||
            (score >= VaultConfig.Retrieval.MEANING_MIN_SIMILARITY && margin >= specificMargin)

    // Short generic text often scores highly for unrelated queries. Reward how much more
    // precisely the query describes the passage than the model's generic prompts do.
    fun strength(score: Float, margin: Float) = 0.4f * score + 0.6f * margin

    fun candidate(score: Float, margin: Float) = accepts(score, margin) ||
        (score >= 0.60f && strength(score, margin) >= CANDIDATE_FLOOR)

    internal data class Evidence(val rank: Float, val strong: Boolean, val supported: Boolean)

    internal fun evidence(text: String, hit: MeaningHit): Evidence? {
        val words = KeywordWords.of(text)
        val found = HashSet<String>()
        for (word in words.splitToSequence(' ')) {
            val key = stem(word)
            if (key in terms && found.add(key) && found.size == 3) break
        }

        // A short caption may match the subject but miss the requested detail ("basketball
        // rules" vs "players playing basketball"). Require specificity for partial matches.
        val translation = hindi != mostlyHindi(text)
        // A translation normally shares no terms, so use a smaller margin for short answers.
        val captionMargin = if (translation) specificMargin * 0.5f else specificMargin
        if (distinct < 5 && terms.size >= 2 && found.size < terms.size && hit.margin < captionMargin &&
            '\n' !in text && words.count { it == ' ' } < 12) return null

        val strength = strength(hit.score, hit.margin)
        val strong = accepts(hit.score, hit.margin)
        val supported = when {
            strong -> true
            terms.isEmpty() || text.isBlank() -> false
            // Translations can have no shared words.
            translation -> strength >= if (descriptive) 0.27f else 0.31f
            descriptive && found.size >= 2 -> true
            descriptive && found.isNotEmpty() -> strength >= 0.28f
            else -> false
        }
        return Evidence(strength + 0.012f * found.size, strong, supported)
    }

    fun verdict(shown: List<MeaningMatch>, coverage: Float): Verdict {
        if (shown.isEmpty()) return if (coverage < 1f) Verdict.NOTHING_YET else Verdict.NOTHING
        return Verdict.POSSIBLE
    }
}

object Groups {

    private val ORDER = listOf(EvidenceKind.SAYS, EvidenceKind.NAME, EvidenceKind.TAG, EvidenceKind.NEAR_SPELLING,
        EvidenceKind.FACT, EvidenceKind.LOOKS, EvidenceKind.MEANING)

    private fun sigmoid(x: Double): Double = 1.0 / (1.0 + Math.exp(-x))

    fun keywordChance(wordsSaid: Int, words: Int, similarOnly: Boolean): Double {
        val c = VaultConfig.Retrieval
        val coverage = if (words > 0) wordsSaid.toDouble() / words else 0.0
        return sigmoid(c.SAYS_BIAS + c.SAYS_COVERAGE * (if (similarOnly) 0.0 else coverage))
    }

    fun looksChance(photos: List<PhotoHit>): Double {
        val c = VaultConfig.Retrieval
        return if (photos.isEmpty()) 0.0 else sigmoid(c.LOOKS_BIAS + c.LOOKS_MARGIN * photos[0].margin + c.LOOKS_SCORE * photos[0].score)
    }

    fun meaningChance(meaning: MeaningResult?): Double {
        val c = VaultConfig.Retrieval
        val top = meaning?.shown?.firstOrNull() ?: return 0.0
        val standing = (top.score - c.MEANING_REFERENCE_MEAN) / c.MEANING_REFERENCE_DEVIATION
        return sigmoid(c.MEANING_BIAS + c.MEANING_STANDING * standing + c.MEANING_MARGIN * top.margin)
    }

    private fun verdict(chance: Double, sureAt: Double): Verdict = if (chance >= sureAt) Verdict.SURE else Verdict.POSSIBLE

    fun keywordVerdict(items: List<VaultItem>, wordsSaid: Int, words: Int, similarOnly: Boolean): Verdict =
        if (items.isEmpty()) Verdict.NOTHING
        else verdict(keywordChance(wordsSaid, words, similarOnly), VaultConfig.Retrieval.SAYS_SURE_AT)

    fun of(
        items: List<VaultItem>, wordsSaid: Int, words: Int, similarOnly: Boolean,
        meaning: MeaningResult?, photos: List<PhotoHit>, facts: FactResult? = null,
    ): Pair<List<ResultGroup>, Verdict> {
        val c = VaultConfig.Retrieval
        val scored = ArrayList<Pair<ResultGroup, Double>>()
        if (items.isNotEmpty()) {
            val p = keywordChance(wordsSaid, words, similarOnly)
            scored += ResultGroup(if (similarOnly) EvidenceKind.NEAR_SPELLING else EvidenceKind.SAYS, verdict(p, c.SAYS_SURE_AT),
                items.map { it.parentDocumentId ?: it.id }.distinct()) to p
        }
        if (facts != null && facts.matches.isNotEmpty()) {
            val p = if (facts.matches.first().exact) c.FACT_ID_CHANCE else c.FACT_AMOUNT_CHANCE
            scored += ResultGroup(EvidenceKind.FACT, verdict(p, c.FACT_SURE_AT),
                facts.matches.map { it.item.parentDocumentId ?: it.item.id }.distinct()) to p
        }
        if (photos.isNotEmpty()) {
            val p = looksChance(photos)
            scored += ResultGroup(EvidenceKind.LOOKS, verdict(p, c.LOOKS_SURE_AT), photos.map { it.item.id }) to p
        }
        if (meaning != null && meaning.shown.isNotEmpty()) {
            val p = meaningChance(meaning)
            scored += ResultGroup(EvidenceKind.MEANING, verdict(p, c.MEANING_SURE_AT),
                meaning.shown.map { it.item.parentDocumentId ?: it.item.id }) to p
        }
        val saysEveryWord = items.isNotEmpty() && !similarOnly && words > 0 && wordsSaid >= words
        val ordered = scored.sortedWith(compareBy<Pair<ResultGroup, Double>> { if (saysEveryWord && it.first.kind == EvidenceKind.SAYS) 0 else 1 }
            .thenByDescending { it.second }
            .thenBy { ORDER.indexOf(it.first.kind) }).map { it.first }
        val seen = HashSet<String>()
        val deduped = ordered.map { g -> g.copy(ids = g.ids.filter { seen.add(it) }) }.filter { it.ids.isNotEmpty() }
        val overall = when {
            deduped.any { it.verdict == Verdict.SURE } -> Verdict.SURE
            deduped.isNotEmpty() -> Verdict.POSSIBLE
            meaning != null && meaning.coverage < 1f -> Verdict.NOTHING_YET
            else -> Verdict.NOTHING
        }
        return deduped to overall
    }
}
