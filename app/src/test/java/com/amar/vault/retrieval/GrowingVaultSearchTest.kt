package com.amar.vault.retrieval

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.amar.vault.ItemType
import com.amar.vault.VaultDatabase
import com.amar.vault.VaultItem
import com.amar.vault.photos.PhotoMatch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class GrowingVaultSearchTest {

    private fun screenshot(n: Int) = VaultItem(
        id = "shot%04d".format(n), uri = "content://shots/$n", ocrText = "invoice number $n", lang = "en",
        itemType = ItemType.SCREENSHOT, sourceFile = "$n.png", timestamp = n.toLong(),
    )

    private class Repo(private val all: List<VaultItem>) : SearchRepository {
        override suspend fun getByIds(ids: List<String>) = all.filter { it.id in ids }.sortedBy { it.id }
        override suspend fun inSnapshotOrder(ids: List<String>) = getByIds(ids).sortedByDescending { it.timestamp }
        override suspend fun allItemsSnapshot() = all
        override suspend fun dateRangeItemIds(startMs: Long, endMs: Long) = emptyList<String>()
        override suspend fun itemIdsHavingDate() = emptySet<String>()
        override suspend fun amountGreaterThanIds(value: Double) = emptyList<String>()
        override suspend fun itemIdsByTypeValue(type: String, value: String) = emptyList<String>()
        override suspend fun effectiveDates(items: List<VaultItem>) = items.associate { it.id to it.timestamp }
    }

    private class Lexical(private val all: List<VaultItem>) : LexicalRetriever {
        override fun bm25(query: String, limit: Int) =
            all.filter { query in it.ocrText }.sortedByDescending { it.timestamp }.map { it.id }.take(minOf(limit, 300))
        override suspend fun fts(query: String, limit: Int) = bm25(query, limit)
    }

    private fun found(count: Int): Set<String> = runBlocking {
        val vault = (1..count).map(::screenshot)
        HybridSearchService(Repo(vault), Lexical(vault), BoostConfig())
            .retrieve(RetrievalRequest.forResultList("invoice")).items.map { it.id }.toSet()
    }

    @Test
    fun everythingFoundInASmallVaultIsStillFoundAsItGrows() {
        val early = found(40)
        assertEquals(40, early.size)
        for (count in listOf(80, 160, 280)) {
            assertEquals("of the first 40, lost at $count", emptySet<String>(), early - found(count))
        }
    }

    // Short rows containing both words can occupy all 300 native slots. The full-text
    // index also matches those words in either order and stops at 50 rows.
    private object Crowded : LexicalRetriever {
        override fun bm25(query: String, limit: Int) = (1..minOf(300, limit)).map { "noise$it" }
        override suspend fun fts(query: String, limit: Int) = bm25(query, minOf(limit, 50))
    }

    private fun crowded(target: VaultItem, text: String, doc: String? = null): HybridSearchService {
        val newer = (6000 downTo 1).map {
            screenshot(it).copy(id = "noise$it", ocrText = text, parentDocumentId = doc)
        }
        return HybridSearchService(Repo(newer + target), Crowded, BoostConfig())
    }

    @Test
    fun oldestExactPhraseBeatsSixThousandReversedMatches() = runBlocking {
        val target = screenshot(0).copy(ocrText = "the amber lantern is ready")
        val service = crowded(target, "lantern amber")
        val request = RetrievalRequest.forResultList("amber lantern")
        val updates = service.retrieveProgressive(request).toList()
        assertEquals(target.id, updates.last().result.items.first().id)
        assertEquals(service.retrieve(request).items, updates.last().result.items)
    }

    @Test
    fun oldWholeWordBeatsNewerSubstrings() = runBlocking {
        val target = screenshot(0).copy(ocrText = "the finance act")
        assertEquals(target.id, crowded(target, "action").retrieve(RetrievalRequest.forResultList("act")).items.first().id)
    }

    @Test
    fun oldFileNameIsNotLostAmongCopiesOfItsNameInScreenshots() = runBlocking {
        val target = screenshot(0).copy(itemType = ItemType.PDF, sourceFile = "Amber_Lantern.pdf")
        val result = crowded(target, "amber lantern").retrieve(RetrievalRequest.forResultList("amber lantern"))
        assertEquals(target, result.items.first())
    }

    @Test
    fun aLineBreakInOcrDoesNotHideAnExactPhrase() = runBlocking {
        val target = screenshot(0).copy(ocrText = "amber\nlantern")
        val result = crowded(target, "amber lanterns").retrieve(RetrievalRequest.forResultList("amber lantern"))
        assertEquals(target, result.items.first())
    }

    @Test
    fun filteredOutCandidatesCannotHideTheOnlyEligibleDocument() = runBlocking {
        val target = screenshot(0).copy(itemType = ItemType.PDF, sourceFile = "invoice.pdf")
        val request = RetrievalRequest.forResultList("invoice") { it.itemType.isDocument }
        assertEquals(listOf(target), crowded(target, "invoice").retrieve(request).items)
    }

    @Test
    fun aBetterPageCanReplaceThePagePickedByTheKeywordIndex() = runBlocking {
        val target = screenshot(0).copy(ocrText = "amber lantern", parentDocumentId = "book")
        val request = RetrievalRequest.forResultList("amber lantern")
        assertEquals(listOf(target), crowded(target, "amber", "book").retrieve(request).items)
    }

    @Test
    fun photoFilterIsAppliedBeforeTheDisplayLimit() = runBlocking {
        val rows = (1..6000).map(::screenshot)
        val photos = object : PhotoRetriever {
            override suspend fun search(query: String, k: Int, only: ((String) -> Boolean)?) =
                rows.asSequence().filter { only == null || only(it.id) }.take(k)
                    .map { PhotoMatch(it.id, 0.8f) }.toList()
        }
        val service = HybridSearchService(Repo(rows), Crowded, BoostConfig(), photos)
        val request = RetrievalRequest.forResultList("sunset") { it.id == rows.last().id }
        assertEquals(listOf(rows.last()), service.retrieve(request).photos.map { it.item })
    }

    @Test
    fun fullTextLimitAloneTriggersBatchedSearchAcrossRoom() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java).allowMainThreadQueries().build()
        try {
            val target = screenshot(0).copy(ocrText = "amber lantern 2023")
            val newer = (1..5100).map { screenshot(it).copy(ocrText = "lantern amber 2023") }
            db.vaultDao().insertAll(newer + target)
            val index = object : Bm25Index {
                override fun addDocument(docId: String, text: String, more: String) = Unit
                override fun removeDocument(docId: String) = false
                override fun search(query: String, limit: Int) = emptyList<String>()
                override fun clear() = Unit
            }
            val lexical = DefaultLexicalRetriever(db, index)
            val repository = VaultSearchRepository(db)
            val service = HybridSearchService(repository, lexical, BoostConfig())
            val first = lexical.fts("amber lantern", 50)
            assertEquals(50, first.size)
            assertEquals(false, target.id in first)
            for (query in listOf("amber lantern", "amber lantern 2023")) {
                val result = service.retrieve(RetrievalRequest.forResultList(query))
                assertEquals(query, target.id, result.items.first().id)
                assertEquals(false, result.filterDropped)
            }
            assertEquals(newer.size, repository.effectiveDates(newer).size)
        } finally {
            db.close()
        }
    }
}
