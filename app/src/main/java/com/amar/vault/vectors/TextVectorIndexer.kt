package com.amar.vault.vectors

import com.amar.vault.ItemType
import com.amar.vault.VaultDatabase
import com.amar.vault.VaultLog
import com.amar.vault.photos.PhotoIndex
import com.amar.vault.photos.PhotoVectors
import com.amar.vault.photos.QueryEncoder
import androidx.room.withTransaction
import java.security.MessageDigest

object TextPassages {
    const val MIN_CHARS = 12

    fun title(row: RowToEmbed): String? {
        val type = ItemType.ofStored(row.itemType)
        if (row.parentDocumentId == null && type != null && type.isImage) return null
        val name = (row.title ?: row.sourceFile).trim()
        if (name.isEmpty()) return null
        return name.substringBeforeLast('.', name).replace('_', ' ').trim().ifEmpty { null }
    }

    fun text(row: RowToEmbed): String = row.ocrText.trim()

    fun hash(title: String?, text: String, maxTokens: Int = QueryEncoder.PASSAGE_TOKENS): String {
        val d = MessageDigest.getInstance("SHA-256").digest((QueryEncoder.passageText(title, text) + "#" + maxTokens).toByteArray(Charsets.UTF_8))
        // This also runs during search to reject stale vectors. Avoid a formatter per byte.
        val hex = "0123456789abcdef"
        return buildString(20) {
            for (i in 0 until 10) {
                val byte = d[i].toInt() and 0xff
                append(hex[byte ushr 4])
                append(hex[byte and 15])
            }
        }
    }

    fun hash(row: RowToEmbed): String = hash(title(row), text(row))

    fun of(item: com.amar.vault.VaultItem): RowToEmbed = RowToEmbed(item.id, item.ocrText, item.sourceFile, item.title,
        item.parentDocumentId, item.pageNum, item.chunkIndex, item.itemType.stored, item.timestamp)
}

/** One model and tokenizer for the lifetime of a pass. Results follow input order. */
interface PassageBatchEncoder : AutoCloseable {
    override fun close() {}
    fun tokens(title: String?, text: String): IntArray
    suspend fun encode(rows: List<IntArray>): List<FloatArray>?
    val maxGroups: Int get() = 1
    suspend fun encodeGroups(groups: List<List<IntArray>>): List<FloatArray>? =
        encode(groups.single())
}

interface PassageSpace {
    fun batchEncoder(pending: Int): PassageBatchEncoder? = null
    val textModelId: String?
    suspend fun textIndex(): PhotoIndex?
    suspend fun embedPassage(title: String?, text: String, maxTokens: Int = QueryEncoder.PASSAGE_TOKENS): FloatArray?
    fun putText(rowId: String, bytes: ByteArray, scale: Float, hash: String)
    fun forgetRows(rowIds: Collection<String>)
    fun setTextEligible(count: Int)
}

class TextVectorIndexer(private val db: VaultDatabase, private val search: PassageSpace) {

    class Pass(val embedded: Int, val stale: Int, val orphans: Int, val remaining: Int, val ms: Long, val held: Int = 0)

    suspend fun sweep(model: String): Pair<Int, Int> {
        val dao = db.textVectorDao()
        val orphans = dao.deleteOrphans()
        db.factDao().deleteOrphans()
        db.coverageDao().deleteOrphans()
        val stored = dao.hashesOf(model).filter { it.part == 0 }
        var stale = 0
        stored.chunked(400).forEach { some ->
            val rows = dao.rows(some.map { it.rowId }).associateBy { it.id }
            val bad = some.filter { s -> rows[s.rowId]?.let { TextPassages.hash(it) != s.textHash } ?: true }.map { it.rowId }
            if (bad.isNotEmpty()) {
                dao.deleteRows(bad)
                search.forgetRows(bad)
                stale += bad.size
            }
        }
        return stale to orphans
    }

    // One indexer serves both tiers of a worker. Never share cached inputs across models,
    // and compare the entire input (including the title), not just the stored short hash.
    private data class Input(val model: String, val title: String?, val text: String)
    private data class Encoded(val bytes: ByteArray, val scale: Float)
    private val recent = object : android.util.LruCache<Input, Encoded>(2 * 1024 * 1024) {
        override fun sizeOf(key: Input, value: Encoded) =
            value.bytes.size + 2 * (key.text.length + (key.title?.length ?: 0)) + 128
    }

    private data class Prepared(val input: Input, val tokens: IntArray)

    // Refill incrementally. A passage remains in its length bucket until its
    // first peer reaches the head of the priority queue, even across refills.
    private inner class Pending(private val encoder: PassageBatchEncoder?, private val model: String) {
        private val prepared = HashMap<Input, Prepared>()
        private val buckets = HashMap<Int, LinkedHashSet<Prepared>>()

        fun add(row: RowToEmbed) {
            if (encoder == null || row.ocrText.length > 1024 ||
                row.ocrText.trim(' ').length < TextPassages.MIN_CHARS) return
            val input = Input(model, TextPassages.title(row), TextPassages.text(row))
            if ((input.title?.length ?: 0) > 1024 || recent.get(input) != null || input in prepared) return
            val entry = Prepared(input, encoder.tokens(input.title, input.text))
            prepared[input] = entry
            buckets.getOrPut(entry.tokens.size) { linkedSetOf() }.add(entry)
        }

        suspend fun encode(input: Input): Encoded? {
            recent.get(input)?.let { return it }
            val first = prepared[input]
            if (encoder == null || first == null) {
                return search.embedPassage(input.title, input.text)?.let { remember(input, it) }
            }
            val width = first.tokens.size
            val bucket = buckets.getValue(width)
            val n = when {
                width !in 1..QueryEncoder.MAX_BATCH_WIDTH -> 1
                bucket.size >= 4 -> 4
                bucket.size >= 2 -> 2
                else -> 1
            }
            // Bound the time between cancellation / thermal checks for longer inputs.
            val count = if (n == 4) minOf(encoder.maxGroups, bucket.size / n, 128 / width) else 1
            val group = bucket.take(count * n)
            check(group.first() === first)
            val groups = group.map { it.tokens }.chunked(n)
            val vectors = encoder.encodeGroups(groups) ?: return null
            check(vectors.size == group.size)
            for (i in group.indices) {
                val row = group[i]
                bucket.remove(row)
                prepared.remove(row.input)
                if (i > 0) remember(row.input, vectors[i])
            }
            return remember(input, vectors.first())
        }
    }

    private fun remember(input: Input, vector: FloatArray): Encoded {
        val (bytes, scale) = PhotoVectors.quantize(vector)
        return Encoded(bytes, scale).also { recent.put(input, it) }
    }

    suspend fun run(
        tier: Int,
        maxRows: Int = Int.MAX_VALUE,
        shouldStop: () -> Boolean = { false },
        audit: Boolean = true,
        hold: Set<String> = emptySet(),
        onProgress: suspend (Int, Int) -> Unit = { _, _ -> },
    ): Pass {
        val t0 = System.currentTimeMillis()
        val model = search.textModelId ?: return Pass(0, 0, 0, -1, 0)
        search.textIndex() ?: return Pass(0, 0, 0, -1, 0)
        val (stale, orphans) = if (audit) sweep(model) else 0 to 0
        val dao = db.textVectorDao()
        var embedded = 0
        val touched = LinkedHashSet<String>()
        // Sort only ids once per pass. Reading and sorting all remaining OCR text after
        // every 16 vectors made a clean import quadratic. Keep the small commit boundary.
        val missing = dao.pendingIds(model, tier, TextPassages.MIN_CHARS)
        val pending = if (hold.isEmpty()) missing else missing.filterNot { it in hold }
        val held = missing.size - pending.size
        var interrupted = false
        search.batchEncoder(minOf(pending.size, maxRows)).use { encoder ->
            val queue = Pending(encoder, model)
            val window = if (encoder == null) BATCH else LOOKAHEAD
            val rows = LinkedHashMap<String, RowToEmbed>()
            var heldChars = 0L
            var offset = 0
            while ((offset < pending.size || rows.isNotEmpty()) && embedded < maxRows && !shouldStop()) {
                val limit = minOf(window, maxRows - embedded)
                while (offset < pending.size && rows.size < limit &&
                    (rows.size < BATCH || (heldChars < MAX_CHARS && limit - rows.size >= REFILL))) {
                    val read = if (heldChars >= MAX_CHARS) BATCH else REFILL
                    val end = offset + minOf(read, limit - rows.size, pending.size - offset)
                    val ids = pending.subList(offset, end)
                    offset = end
                    val loaded = dao.rows(ids).associateBy { it.id }
                    for (id in ids) {
                        val row = loaded[id] ?: continue
                        heldChars += row.ocrText.length
                        rows[id] = row
                        queue.add(row)
                    }
                }
                val ids = rows.keys.take(BATCH)
                val made = ArrayList<TextVector>(ids.size)
                for (id in ids) {
                    if (shouldStop() || embedded + made.size >= maxRows) {
                        interrupted = true
                        break
                    }
                    val row = rows[id] ?: continue
                    if (row.ocrText.trim(' ').length < TextPassages.MIN_CHARS) continue
                    val title = TextPassages.title(row)
                    val text = TextPassages.text(row)
                    val input = Input(model, title, text)
                    val encoded = queue.encode(input)
                    if (encoded == null) {
                        interrupted = true
                        break
                    }
                    made += TextVector(id, model, 0, TextPassages.hash(title, text), encoded.bytes, encoded.scale,
                        System.currentTimeMillis())
                }
                if (made.isNotEmpty()) {
                    // Revalidate the original inputs under the same write lock as the upsert.
                    val fresh = db.withTransaction {
                        val current = dao.rows(made.map { it.rowId }).associateBy { it.id }
                        made.filter { v -> current[v.rowId] == rows[v.rowId] }.also { dao.upsertAll(it) }
                    }
                    for (v in fresh) {
                        search.putText(v.rowId, v.vector, v.scale, v.textHash)
                        touched += rows.getValue(v.rowId).parentDocumentId ?: v.rowId
                    }
                    embedded += fresh.size
                    if (touched.size >= 50) {
                        db.coverageDao().refresh(touched.toList(), model, TextPassages.MIN_CHARS, System.currentTimeMillis())
                        touched.clear()
                    }
                    onProgress(embedded, pending.size - embedded)
                }
                for (id in ids) heldChars -= rows.remove(id)!!.ocrText.length
                if (interrupted) break
            }
        }
        if (touched.isNotEmpty()) db.coverageDao().refresh(touched.toList(), model, TextPassages.MIN_CHARS, System.currentTimeMillis())
        // Include anything that arrived, changed or was deleted during this pass.
        val without = dao.countWithout(model, tier, TextPassages.MIN_CHARS)
        val remaining = (without - held).coerceAtLeast(0)
        val allMissing = if (tier >= 2) without else dao.countWithout(model, 2, TextPassages.MIN_CHARS)
        search.setTextEligible(dao.rowsWithVector(model) + allMissing)
        val ms = System.currentTimeMillis() - t0
        VaultLog.i(TAG, "tier $tier: embedded $embedded rows in $ms ms, $remaining left, $held held, $stale stale, $orphans orphans")
        return Pass(embedded, stale, orphans, remaining, ms, held)
    }

    suspend fun refreshCoverage() {
        val model = search.textModelId ?: return
        db.coverageDao().refreshAll(model, TextPassages.MIN_CHARS, System.currentTimeMillis())
    }

    companion object {
        private const val TAG = "TextVectors"
        private const val BATCH = 16
        private const val LOOKAHEAD = 512
        private const val REFILL = 64
        private const val MAX_CHARS = 512 * 1024
    }
}
