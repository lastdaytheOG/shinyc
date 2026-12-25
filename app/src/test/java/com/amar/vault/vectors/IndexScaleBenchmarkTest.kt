package com.amar.vault.vectors

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.amar.vault.ItemType
import com.amar.vault.VaultDatabase
import com.amar.vault.VaultItem
import com.amar.vault.indexing.DeeperReads
import com.amar.vault.photos.PhotoIndex
import com.amar.vault.photos.QueryEncoder
import com.amar.vault.photos.GemmaTokenizer
import com.amar.vault.photos.IndependentBatches
import com.amar.vault.indexing.IndexPersister
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

/** Opt in with VAULT_INDEX_BENCH. See tools/index-bench/README.md. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class IndexScaleBenchmarkTest {
    @get:Rule val folder = TemporaryFolder()
    private val mode = System.getenv("VAULT_INDEX_BENCH")

    @Test
    fun deferredQueue() {
        assumeTrue(mode == "replay")
        val file = File(folder.root, "deeper-reads.txt")
        val ids = List(10500) { UUID.nameUUIDFromBytes("screen-$it".toByteArray()).toString() }
        val queue = DeeperReads(file)
        val start = System.nanoTime()
        ids.forEach { queue.mark(it, true) }
        val reopened = DeeperReads(file)
        assertEquals(ids, reopened.waiting())
        ids.forEach { reopened.mark(it, false) }
        assertEquals(emptyList<String>(), DeeperReads(file).waiting())
        println("BENCH queue ${ids.size} add/reopen/remove ms=${(System.nanoTime() - start) / 1000000}")
    }

    private class Encoder(val replay: Map<String, FloatArray>, live: Boolean, val native: QueryEncoder?,
                          val batched: Boolean, val tune: Boolean, val pair: Boolean,
                          val tiles: QueryEncoder.Tiles?) : PassageSpace, AutoCloseable {
        private val process = if (live) ProcessBuilder("python", "../tools/index-bench/encode_passages.py")
            .redirectError(ProcessBuilder.Redirect.INHERIT).start() else null
        private val output = process?.let { DataOutputStream(it.outputStream.buffered()) }
        private val input = process?.let { DataInputStream(it.inputStream.buffered()) }
        val index = PhotoIndex(768)
        var calls = 0
        var inferenceNs = 0L
        val raw = HashMap<String, FloatArray>()
        override val textModelId = "scale"
        override suspend fun textIndex() = index
        var pass: QueryEncoder.PassageRun? = null
        override fun batchEncoder(pending: Int): PassageBatchEncoder? {
            val model = native?.takeIf { batched } ?: return null
            val run = model.PassageRun(tune, pair, tiles).also { pass = it }
            return object : PassageBatchEncoder {
                override fun close() = run.close()
                private val inputs = java.util.IdentityHashMap<IntArray, String>()
                private var reported = false
                override fun tokens(title: String?, text: String): IntArray {
                    val start = System.nanoTime()
                    val ids = model.passageIds(title, text)
                    inferenceNs += System.nanoTime() - start
                    inputs[ids] = text
                    return ids
                }
                override val maxGroups get() = run.maxGroups
                override suspend fun encode(rows: List<IntArray>) = encodeGroups(listOf(rows))
                override suspend fun encodeGroups(groups: List<List<IntArray>>): List<FloatArray> {
                    val rows = groups.flatten()
                    calls += rows.size
                    val start = System.nanoTime()
                    val result = run.encodeGroups(groups)
                    inferenceNs += System.nanoTime() - start
                    if (tiles != null && groups.first().size == 4) check(run.usingTiles) { "Tile trial failed" }
                    if (run.soloNs > 0 && !reported) {
                        reported = true
                        println("BENCH engines=${run.threads} soloNs=${run.soloNs} pairNs=${run.trialNs}")
                    }
                    rows.forEachIndexed { i, ids -> raw[checkNotNull(inputs.remove(ids))] = result[i] }
                    return result
                }
            }
        }
        override suspend fun embedPassage(title: String?, text: String, maxTokens: Int): FloatArray {
            check(title == null)
            calls++
            if (native != null) {
                val start = System.nanoTime()
                val v = native.passage(title, text, maxTokens)
                inferenceNs += System.nanoTime() - start
                raw[text] = v
                return v
            }
            if (output == null) return replay.getValue(text)
            val b = text.encodeToByteArray()
            output.writeInt(b.size)
            output.write(b)
            output.flush()
            return FloatArray(768) { input!!.readFloat() }
        }
        override fun putText(rowId: String, bytes: ByteArray, scale: Float, hash: String) = index.put(rowId, bytes, scale)
        override fun forgetRows(rowIds: Collection<String>) = rowIds.forEach { index.remove(it) }
        override fun setTextEligible(count: Int) {}
        override fun close() {
            native?.close()
            output?.close()
            process?.destroy()
        }
    }

    private val modelDir = File("../tools/visual-search/models/apk/photo-search")
    private fun nativeEncoder(threads: Int = 4): QueryEncoder {
        val tok = File(modelDir, "gemma_bpe.bin").inputStream().use { GemmaTokenizer.read(it) }
        return QueryEncoder(File(modelDir, "query.onnx").absolutePath, tok, threads)
    }

    @Test
    fun profileOperators() {
        val tiled = mode == "native-tile-profile"
        assumeTrue(tiled || mode == "native-profile")
        val env = OrtEnvironment.getEnvironment()
        val tokenizer = File(modelDir, "gemma_bpe.bin").inputStream().use { GemmaTokenizer.read(it) }
        val samples = (1000..1399).map { tokenizer.encode(QueryEncoder.passageText(null,
            "Payment reference number $it for the latest electricity bill")) }
            .groupBy { it.size }.values.maxBy { it.size }.take(48)
        check(samples.size == 48)
        val width = samples.first().size
        val model = if (tiled) File("build/shared-q4/all.onnx") else File(modelDir, "query.onnx")
        OrtSession.SessionOptions().use { options ->
            if (tiled) options.registerCustomOpLibrary(File(model.parentFile, System.mapLibraryName("vault_tiles")).absolutePath)
            options.setIntraOpNumThreads(6)
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            options.enableProfiling(File("build/vault-ort").absolutePath)
            env.createSession(model.absolutePath, options).use { session ->
                for (rows in samples.chunked(4)) {
                    val shape = longArrayOf(rows.size.toLong(), width.toLong())
                    val inputs = mutableMapOf<String, OnnxTensor>()
                    try {
                        val ids = rows.flatMap { it.asIterable() }.map(Int::toLong).toLongArray()
                        inputs["input_ids"] = OnnxTensor.createTensor(env, java.nio.LongBuffer.wrap(ids), shape)
                        inputs["attention_mask"] = OnnxTensor.createTensor(env,
                            java.nio.LongBuffer.wrap(LongArray(ids.size) { 1L }), shape)
                        for ((name, info) in session.inputInfo) if (name.endsWith("_features")) {
                            val dim = (info.info as TensorInfo).shape.last()
                            inputs[name] = OnnxTensor.createTensor(env, java.nio.FloatBuffer.allocate(0), longArrayOf(0, dim))
                        }
                        session.run(inputs, setOf("sentence_embedding")).use { check(it.size() == 1) }
                    } finally {
                        inputs.values.forEach { it.close() }
                    }
                }
                println("BENCH profile width=$width file=${session.endProfiling()}")
            }
        }
    }

    @Test
    fun engineSweep() {
        assumeTrue(mode == "native-engines")
        val ids = nativeEncoder().use { encoder ->
            (1000..1999).map { encoder.passageIds(null, "Payment reference number $it for the latest electricity bill") }
                .groupBy { it.size }.values.maxBy { it.size }.take(96)
        }
        check(ids.size == 96 && ids.map { it.toList() }.distinct().size == ids.size)
        val expected = nativeEncoder().use { encoder -> ids.map(encoder::encodeIds) }
        val groups = ids.chunked(4)
        IndependentBatches().use { workers ->
            for ((a, b) in listOf(6 to 4, 4 to 4, 6 to 2, 5 to 5, 6 to 4)) {
                nativeEncoder(a).use { primary ->
                    nativeEncoder(b).use { secondary ->
                        primary.encodeBatch(groups.first())
                        secondary.encodeBatch(groups.last())
                        for (window in listOf(6, 24)) {
                            val start = System.nanoTime()
                            val values = groups.chunked(window).flatMap {
                                workers.run(it, primary::encodeBatch, secondary::encodeBatch)
                            }.flatten()
                            val ms = (System.nanoTime() - start) / 1000000
                            assertEquals(expected.size, values.size)
                            val mismatches = values.indices.count { !values[it].contentEquals(expected[it]) }
                            println("BENCH pair=$a+$b window=$window ms=$ms mismatches=$mismatches")
                            assertEquals(0, mismatches)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun threadSweep() {
        assumeTrue(mode == "native-tune")
        val ids = nativeEncoder().use { e ->
            (1000..1999).map { e.passageIds(null, "Payment reference number $it for the latest electricity bill") }
                .groupBy { it.size }.values.maxBy { it.size }.take(64)
        }
        check(ids.size == 64 && ids.map { it.toList() }.distinct().size == 64)
        val expected = nativeEncoder().use { e -> ids.map(e::encodeIds) }
        for (threads in listOf(4, 6, 8, 10, 2)) {
            nativeEncoder(threads).use { e ->
                for (size in listOf(1, 2, 4)) {
                    val groups = ids.chunked(size)
                    e.encodeBatch(groups.first())
                    val start = System.nanoTime()
                    val values = groups.flatMap(e::encodeBatch)
                    val ms = (System.nanoTime() - start) / 1000000
                    val mismatches = values.indices.count { !values[it].contentEquals(expected[it]) }
                    println("BENCH sweep threads=$threads size=$size width=${ids.first().size} " +
                        "ms=$ms mismatched=$mismatches rejected=${e.batches.rejectedShapes}")
                }
            }
        }
    }

    @Test
    fun semanticIndex() = runBlocking {
        val tiles = if (mode == "native-tiles" || mode == "native-mlp") {
            val dir = File("build/shared-q4")
            QueryEncoder.Tiles(File(dir, if (mode == "native-mlp") "mlp.onnx" else "all.onnx").absolutePath,
                File(dir, System.mapLibraryName("vault_tiles")).absolutePath)
        } else null
        val jvm = tiles != null || mode.orEmpty() in setOf("native-single", "native-batch", "native-auto", "native-pair")
        assumeTrue(jvm || mode == "live" || mode == "replay")
        val vectors = linkedMapOf<String, FloatArray>()
        DataInputStream(File("build/semantic-scale.bin").inputStream().buffered()).use { input ->
            fun string() = ByteArray(input.readInt()).also(input::readFully).decodeToString()
            val anchors = input.readInt()
            val size = input.readInt()
            val background = input.readInt()
            input.readInt()
            input.skipBytes(anchors * 768 * 4)
            repeat(size) { i ->
                string()
                val text = string()
                val scale = input.readFloat()
                val v = FloatArray(768) { input.readByte() * scale }
                if (i >= size - background) vectors[text] = v
            }
        }
        check(vectors.size >= 10000)
        val rows = vectors.keys.mapIndexed { i, text ->
            VaultItem(id = "s$i", uri = "content://scale/$i", ocrText = text, lang = "en",
                itemType = ItemType.SCREENSHOT, sourceFile = "Screenshot_$i.png", timestamp = i.toLong())
        }
        val eligible = rows.count { it.ocrText.trim().length >= TextPassages.MIN_CHARS }
        check(eligible >= 10000)
        repeat(if (mode == "replay") 3 else 1) {
            val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(),
                VaultDatabase::class.java).allowMainThreadQueries().build()
            try {
                val native = if (jvm) nativeEncoder() else null
                Encoder(vectors, mode == "live", native, mode != "native-single",
                    tiles != null || mode == "native-auto" || mode == "native-pair",
                    tiles != null || mode == "native-pair", tiles).use { space ->
                    space.embedPassage(null, if (mode != "replay") "warm up the model" else rows.first().ocrText)
                    space.inferenceNs = 0
                    if (native != null) {
                        val unique = rows.filter { it.ocrText.trim().length >= TextPassages.MIN_CHARS }
                            .map { native.passageIds(null, it.ocrText).toList() }.toSet()
                        println("BENCH unique token sequences=${unique.size}")
                        check(unique.size == eligible)
                    }
                    val ingest = System.nanoTime()
                    if (jvm) {
                        val writer = IndexPersister(db)
                        for (row in rows) writer.persistImageShell(row)
                    } else db.vaultDao().insertAll(rows)
                    val indexer = TextVectorIndexer(db, space)
                    val start = System.nanoTime()
                    val pass = indexer.run(1) { done, _ ->
                        if (jvm && done % 1024 == 0) println("processed $done in ${(System.nanoTime() - start) / 1000000} ms")
                    }
                    val ms = (System.nanoTime() - start) / 1000000
                    val total = (System.nanoTime() - ingest) / 1000000
                    assertEquals(0, pass.remaining)
                    assertEquals(eligible, space.index.size)
                    assertEquals(eligible, db.coverageDao().totals().rowsWithVector)
                    val digest = MessageDigest.getInstance("SHA-256")
                    val rawDigest = MessageDigest.getInstance("SHA-256")
                    val stored = db.textVectorDao().allOf(space.textModelId).sortedBy { it.rowId }
                    assertEquals(eligible, stored.size)
                    for (v in stored) {
                        val row = rows[v.rowId.drop(1).toInt()]
                        assertEquals(TextPassages.hash(null, row.ocrText), v.textHash)
                        digest.update(v.rowId.encodeToByteArray())
                        digest.update(v.textHash.encodeToByteArray())
                        digest.update(ByteBuffer.allocate(4).putFloat(v.scale).array())
                        digest.update(v.vector)
                        if (jvm) {
                            val floats = space.raw.getValue(row.ocrText)
                            val bytes = ByteBuffer.allocate(floats.size * 4)
                            bytes.asFloatBuffer().put(floats)
                            rawDigest.update(bytes.array())
                        }
                    }
                    val hash = digest.digest().joinToString("") { b -> "%02x".format(b) }
                    println("BENCH $mode items=${rows.size} eligible=$eligible calls=${space.calls - 1} ms=$ms digest=$hash")
                    space.pass?.let { run ->
                        if (tiles != null) {
                            check(run.usingTiles && run.batchedRows > 0)
                            assertEquals(0, run.rejectedShapes)
                        }
                        println("BENCH threads=${run.threads} batchedRows=${run.batchedRows} parallelRows=${run.parallelRows} rejectedShapes=${run.rejectedShapes}")
                    }
                    if (jvm) {
                        val rawHash = rawDigest.digest().joinToString("") { b -> "%02x".format(b) }
                        println("BENCH totalMs=$total inferenceMs=${space.inferenceNs / 1000000} raw=$rawHash")
                        assertEquals(eligible, space.calls - 1)
                        val reference = File("build/semantic-single.sha256")
                        val hashes = "$hash\n$rawHash"
                        if (mode == "native-single") reference.writeText(hashes)
                        else {
                            check(reference.isFile) { "Run native-single on this fixture first" }
                            assertEquals("stored or full-precision vector mismatch", reference.readText(), hashes)
                        }
                    }
                }
            } finally {
                db.close()
            }
        }
    }
}
