package com.amar.vault.retrieval

import com.amar.vault.ItemType
import com.amar.vault.VaultItem
import com.amar.vault.photos.PhotoIndex
import com.amar.vault.photos.PhotoVectors
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class MeaningLaneTest {

    private fun row(id: String, text: String, doc: String? = null, type: ItemType = if (doc != null) ItemType.PDF else ItemType.SCREENSHOT) =
        VaultItem(id = id, uri = "content://x/$id", ocrText = text, lang = "en", itemType = type,
            sourceFile = "${doc ?: id}.pdf", timestamp = 1L, parentDocumentId = doc, chunkIndex = id.last().digitToIntOrNull() ?: 0)

    private val vault = listOf(
        row("lease_chunk0", "The landlord returns the security amount within thirty days after the tenant vacates.", doc = "lease"),
        row("lease_chunk1", "Either party may end the agreement with one month's notice.", doc = "lease"),
        row("note", "deposit slip for the gas cylinder"),
        row("gpu_chunk0", "Graphics cards run thousands of small threads at once.", doc = "gpu"),
    )

    private class Repo(private val all: List<VaultItem>) : SearchRepository {
        private val byId = all.associateBy { it.id }
        override suspend fun getByIds(ids: List<String>) = ids.mapNotNull(byId::get).sortedBy { it.id }
        override suspend fun allItemsSnapshot() = all
        override suspend fun dateRangeItemIds(startMs: Long, endMs: Long) = emptyList<String>()
        override suspend fun itemIdsHavingDate() = emptySet<String>()
        override suspend fun amountGreaterThanIds(value: Double) = emptyList<String>()
        override suspend fun itemIdsByTypeValue(type: String, value: String) = emptyList<String>()
        override suspend fun effectiveDates(items: List<VaultItem>) = items.associate { it.id to it.timestamp }
    }

    private object NoEngine : LexicalRetriever {
        override fun bm25(query: String, limit: Int) = emptyList<String>()
        override suspend fun fts(query: String, limit: Int) = emptyList<String>()
    }

    private class Meaning(
        private val hits: List<Pair<String, Float>>,
        private val stale: Set<String> = emptySet(),
        private val fail: Boolean = false,
        private val slow: Boolean = false,
        private val scanned: Int = 1000,
        private val margin: Float = 0.2f,
    ) : MeaningRetriever {
        var calls = 0
        override val isReady = true
        override suspend fun scan(query: String, k: Int, only: ((String) -> Boolean)?): MeaningScan {
            calls++
            if (fail) error("model failed")
            if (slow) kotlinx.coroutines.delay(10_000)
            val kept = hits.filter { only == null || only(it.first) }
            return MeaningScan(kept.map { MeaningHit(it.first, it.second, margin) }, mean = 0.05f, deviation = 0.05f, scanned = scanned, coverage = 1f)
        }
        override fun isCurrent(row: VaultItem) = row.id !in stale
    }

    private fun service(meaning: MeaningRetriever) = HybridSearchService(Repo(vault), NoEngine, BoostConfig(), meaning = meaning)

    private val strong = listOf("lease_chunk0" to 0.62f, "lease_chunk1" to 0.55f, "gpu_chunk0" to 0.10f)

    @Test
    fun anItemWithNoTypedWordIsFoundByMeaningInItsOwnGroup() = runBlocking {
        val result = service(Meaning(strong)).retrieve(RetrievalRequest("rent refund timeline"))
        assertTrue(result.items.isEmpty())
        assertEquals(listOf("lease"), result.meaning!!.shown.map { it.item.parentDocumentId })
        assertEquals(EvidenceKind.MEANING, result.groups.single().kind)
        assertEquals(listOf("lease"), result.groups.single().ids)
        assertEquals(Verdict.POSSIBLE, result.verdict)
    }

    @Test
    fun theTypedWordListIsTheSameWithTheMeaningLaneOnAndOff() = runBlocking {
        val on = service(Meaning(strong + ("note" to 0.6f))).retrieve(RetrievalRequest("deposit slip"))
        val off = service(Meaning(strong)).retrieve(RetrievalRequest("deposit slip", tuning = RetrievalTuning(semanticEnabled = false)))
        assertEquals(off.items.map { it.id }, on.items.map { it.id })
        assertEquals(listOf("note"), on.items.map { it.id })
        assertNull(off.meaning)
        assertEquals("a row that says every word comes first", EvidenceKind.SAYS, on.groups.first().kind)
        assertFalse("one card per item: the note is not shown twice", on.groups.drop(1).any { "note" in it.ids })
    }

    @Test
    fun aStaleVectorIsNotShown() = runBlocking {
        val result = service(Meaning(strong, stale = setOf("lease_chunk0", "lease_chunk1"))).retrieve(RetrievalRequest("rent refund"))
        assertTrue(result.meaning!!.closest.none { it.item.parentDocumentId == "lease" })
    }

    @Test
    fun theKindFilterNarrowsTheMeaningLaneToo() = runBlocking {
        val onlyPictures: (VaultItem) -> Boolean = { it.itemType.isImage }
        val result = service(Meaning(strong + ("note" to 0.6f))).retrieve(RetrievalRequest("rent refund", only = onlyPictures))
        assertTrue(result.meaning!!.closest.all { it.item.itemType.isImage })
    }

    @Test
    fun aFailingMeaningLaneLeavesTheKeywordResults() = runBlocking {
        val result = service(Meaning(strong, fail = true)).retrieve(RetrievalRequest("deposit slip"))
        assertEquals(listOf("note"), result.items.map { it.id })
        assertNull(result.meaning)
    }

    @Test
    fun aMeaningLanePastItsDeadlineSaysSo() = runBlocking {
        val result = service(Meaning(strong, slow = true)).retrieve(RetrievalRequest("deposit slip"))
        assertEquals(listOf("note"), result.items.map { it.id })
        assertTrue(result.meaning!!.timedOut)
    }

    @Test
    fun aWeakSpreadShowsNothingByMeaning() = runBlocking {
        val flat = listOf("lease_chunk0" to 0.07f, "gpu_chunk0" to 0.06f)
        val result = service(Meaning(flat)).retrieve(RetrievalRequest("passport renewal form"))
        assertTrue(result.meaning!!.shown.isEmpty())
        assertTrue(result.groups.none { it.kind == EvidenceKind.MEANING })
    }

    @Test
    fun aSmallVaultIsJudgedByTheAnchorMarginAlone() = runBlocking {
        val few = listOf("lease_chunk0" to 0.30f, "gpu_chunk0" to 0.12f)
        val shown = service(Meaning(few, scanned = 5)).retrieve(RetrievalRequest("rent refund")).meaning!!.shown
        assertEquals(listOf("lease_chunk0"), shown.map { it.item.id })
        val belowAnchors = service(Meaning(few, scanned = 5, margin = -0.2f)).retrieve(RetrievalRequest("rent refund")).meaning!!.shown
        assertTrue(belowAnchors.isEmpty())
        val noLead = listOf("lease_chunk0" to 0.30f, "gpu_chunk0" to 0.29f)
        assertTrue(service(Meaning(noLead, scanned = 5, margin = 0.01f)).retrieve(RetrievalRequest("rent refund")).meaning!!.shown.isEmpty())
        assertEquals("a clear anchor margin is enough without a lead", 2,
            service(Meaning(noLead, scanned = 5, margin = 0.2f)).retrieve(RetrievalRequest("rent refund")).meaning!!.shown.size)
    }

    @Test
    fun specificParaphraseSurvivesElevenThousandGenericPassages() = runBlocking {
        val query = "when is rent returned"
        val gate = MeaningGate(query = query)
        val index = PhotoIndex(3, listOf(floatArrayOf(1f, 0f, 0f)))
        fun put(id: String, generic: Float, score: Float) {
            val rest = kotlin.math.sqrt(1f - generic * generic - score * score)
            val (bytes, scale) = PhotoVectors.quantize(floatArrayOf(generic, score, rest))
            index.put(id, bytes, scale)
        }
        val meaning = object : MeaningRetriever {
            override val isReady = true
            override suspend fun scan(query: String, k: Int, only: ((String) -> Boolean)?): MeaningScan {
                val found = index.scanMatches(floatArrayOf(0f, 1f, 0f), only, gate::candidate)
                assertEquals(1, found.matches.size)
                return MeaningScan(found.matches.map { MeaningHit(it.itemId, it.score, it.margin) },
                    found.mean, found.deviation, found.count, 1f)
            }
        }
        put("lease_chunk0", 0.61f, 0.71f)
        val request = RetrievalRequest(query)
        val before = service(meaning).retrieve(request).meaning!!
        repeat(11000) { put("generic$it", 0.70f, 0.59f) }
        val after = service(meaning).retrieve(request).meaning!!
        assertEquals(listOf("lease_chunk0"), after.shown.map { it.item.id })
        assertEquals(Groups.meaningChance(before), Groups.meaningChance(after), 0.0)
        assertFalse(MeaningGate(query = "rent").accepts(0.71f, 0.10f))
    }

    @Test
    fun aSpecificAnswerCanOutrankTenThousandHigherCosines() = runBlocking {
        val query = "when does the landlord return my deposit"
        val target = row("lease", "The landlord must repay your deposit in thirty days")
        val noise = List(10000) { row("noise$it", "A picture of a house on a street") }
        val hits = noise.map { MeaningHit(it.id, 0.70f, -0.015f) } + MeaningHit(target.id, 0.65f, 0.0f)
        val scan = MeaningScan(hits, 0.5f, 0.04f, hits.size, 1f)
        val repo = Repo(noise + target)
        val gate = MeaningGate(query = query)
        // Two shared content words rescue the passage even with little anchor margin.
        val result = MeaningLane.resolve(scan, repo, MeaningRetriever.NONE, null, true, gate)
        assertTrue(result.shown.size in 1..5)
        assertEquals(target.id, result.shown.first().item.id)
        assertEquals(gate.limit, result.closest.size)
        val stale = Meaning(emptyList(), stale = setOf(target.id))
        assertTrue(MeaningLane.resolve(scan, repo, stale, null, true, gate).shown.isEmpty())
        assertTrue(MeaningLane.resolve(scan, repo, MeaningRetriever.NONE, { it.id != target.id }, true, gate).shown.isEmpty())
    }

    @Test
    fun translationCanQualifyWithoutSharedWords() = runBlocking {
        val item = row("lease", "The landlord must repay your deposit in thirty days")
        val hit = MeaningHit(item.id, 0.71f, 0.06f)
        val scan = MeaningScan(listOf(hit), 0.5f, 0.04f, 1, 1f)
        val gate = MeaningGate(query = "किराया वापसी")
        assertFalse(gate.accepts(hit.score, hit.margin))
        assertEquals(item, MeaningLane.resolve(scan, Repo(listOf(item)), MeaningRetriever.NONE,
            null, true, gate).shown.single().item)
    }

    @Test
    fun aShortCaptionMatchingOnlyTheSubjectDoesNotAnswerACompoundQuery() = runBlocking {
        val caption = row("game", "Players playing basketball")
        val rule = row("guide", "Basketball rules for junior teams")
        val scan = MeaningScan(listOf(MeaningHit(caption.id, 0.81f, 0.07f), MeaningHit(rule.id, 0.77f, 0.06f)),
            0.5f, 0.04f, 2, 1f)
        val gate = MeaningGate(query = "basketball rules")
        val repo = Repo(listOf(caption, rule))
        assertTrue(MeaningLane.resolve(scan, repo, MeaningRetriever.NONE, { it != rule }, true, gate).shown.isEmpty())
        assertEquals(rule, MeaningLane.resolve(scan, repo, MeaningRetriever.NONE, null, true, gate).shown.single().item)
    }

    @Test
    fun aPeriodWithOnlySemanticEvidenceIsNotDropped() = runBlocking {
        val today = vault.first().copy(timestamp = System.currentTimeMillis())
        val meaning = Meaning(listOf(today.id to 0.81f))
        val service = HybridSearchService(Repo(listOf(today)), NoEngine, BoostConfig(), meaning = meaning)
        val result = service.retrieve(RetrievalRequest.forResultList("rent refund today"))
        assertEquals(today.id, result.meaning!!.shown.single().item.id)
        assertFalse(result.filterDropped)
        assertEquals(1, meaning.calls)
    }

    /** Run tools/search-bench/semantic_scale.py first. Uses actual quantized vectors, not mocked scores. */
    @Test
    fun replayLargeSemanticIndex() = runBlocking {
        val file = java.io.File("build/semantic-scale.bin")
        org.junit.Assume.assumeTrue("Needs local text model and benchmark corpus", file.exists())
        java.io.DataInputStream(file.inputStream().buffered()).use { input ->
            fun string() = ByteArray(input.readInt()).also(input::readFully).decodeToString()
            fun vector() = FloatArray(768) { input.readFloat() }
            val anchorCount = input.readInt()
            val size = input.readInt()
            val background = input.readInt()
            val count = input.readInt()
            val anchors = List(anchorCount) { vector() }
            val index = PhotoIndex(768, anchors)
            val original = PhotoIndex(768, anchors)
            val rows = List(size) { i ->
                val id = i.toString()
                val item = row(id, doc = string(), text = string())
                val scale = input.readFloat()
                val bytes = ByteArray(768).also(input::readFully)
                index.put(id, bytes, scale)
                if (i < size - background) original.put(id, bytes, scale)
                item
            }
            val repo = Repo(rows)
            val totals = sortedMapOf<String, IntArray>()
            val semantic = setOf("paraphrase", "cross_language", "long_natural")
            repeat(count) {
                val slice = string()
                val query = string()
                val expected = string().split(' ').filter { it.isNotEmpty() }.toSet()
                val q = vector()
                val gate = MeaningGate(query = query)
                for ((label, idx) in listOf("base" to original, "grown" to index)) {
                    val found = idx.scanMatches(q, null, gate::candidate)
                    val scan = MeaningScan(found.matches.map { MeaningHit(it.itemId, it.score, it.margin) },
                        found.mean, found.deviation, found.count, 1f)
                    val before = scan.hits.filter { gate.accepts(it.score, it.margin) }
                        .sortedByDescending { it.score }.map { rows[it.rowId.toInt()].parentDocumentId }.distinct()
                    val after = MeaningLane.resolve(scan, repo, MeaningRetriever.NONE, null, true, gate)
                        .shown.map { it.item.parentDocumentId }
                    if (label == "grown" && slice in semantic && after.take(5).none { it in expected }) {
                        val rank = after.indexOfFirst { it in expected }
                        println("miss ($slice, rank=${if (rank < 0) "hidden" else rank + 1}) $query")
                    }
                    val stats = totals.getOrPut("$label/$slice") { IntArray(7) }
                    stats[0]++
                    for ((n, ids) in listOf(before, after).withIndex()) {
                        if (ids.firstOrNull() in expected) stats[1 + n * 3]++
                        if (ids.take(5).any { it in expected }) stats[2 + n * 3]++
                        if (ids.isNotEmpty()) stats[3 + n * 3]++
                    }
                }
            }
            println("rows=$size items=${rows.distinctBy { it.parentDocumentId }.size}")
            println("count, before (top1, top5, nonempty), after (top1, top5, nonempty)")
            totals.forEach { (name, counts) -> println("$name ${counts.toList()}") }
            for (label in listOf("base", "grown")) {
                val main = semantic.map { totals.getValue("$label/$it") }
                val negative = totals.getValue("$label/no_answer")
                assertTrue("$label top one", main.sumOf { it[4] } >= main.sumOf { it[1] })
                assertTrue("$label top five", main.sumOf { it[5] } >= main.sumOf { it[2] })
                assertTrue("$label no-answer", negative[6] <= negative[3])
            }
        }
    }
}
