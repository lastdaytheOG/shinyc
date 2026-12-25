package com.amar.vault.photos

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * A typed query as a vector in EmbeddingGemma 2's space: the query, after the model's search
 * prompt, through its text model ([GemmaTokenizer] → ONNX → pooled `sentence_embedding`).
 *
 * The same text model reads English, Hindi and Hindi typed in Latin letters into one space, so
 * one photo index answers all three. The int8 build of the model gives the full-precision
 * vectors to four decimals (cosine 0.9999 on 15,703 XM3600 queries); trimmed to the vocabulary
 * of those three ways of writing, it gives the same vectors for them, and with 4-bit layers it
 * costs 1.2 points of Hindi recall (tools/visual-search/prune_query_model.py).
 *
 * Sessions are safe to run from several threads at once.
 */
class QueryEncoder private constructor(
    private val modelPath: String, private val tokenizer: GemmaTokenizer, threads: Int, library: String?,
) : AutoCloseable {
    constructor(modelPath: String, tokenizer: GemmaTokenizer, threads: Int = 4) :
        this(modelPath, tokenizer, threads, null)

    internal class Tiles(val graph: String, val library: String)

    private val env = OrtEnvironment.getEnvironment()
    // Keep the registered custom op library loaded until all session kernels are destroyed.
    private val options = OrtSession.SessionOptions()
    private val session: OrtSession = try {
        options.setIntraOpNumThreads(threads)
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        if (library != null) options.registerCustomOpLibrary(library)
        env.createSession(modelPath, options)
    } catch (failure: Throwable) {
        options.close()
        throw failure
    }

    /** The image/video/audio feature inputs the model has (given empty for a text query), and their width. */
    private val featureInputs: Map<String, Long> = session.inputInfo
        .filterKeys { it.endsWith("_features") }
        .mapValues { (it.value.info as TensorInfo).shape.last() }

    /** The vector's width: as the model declares it, or measured when an export left it open. */
    val dim: Int = (session.outputInfo.getValue(OUTPUT).info as TensorInfo).shape.last().toInt()
        .takeIf { it > 0 } ?: encode("").size

    fun encode(query: String): FloatArray = encodeIds(tokenizer.encode(PROMPT + query))

    fun passage(title: String?, text: String, maxTokens: Int = PASSAGE_TOKENS): FloatArray =
        encodeIds(passageIds(title, text, maxTokens))

    fun passageIds(title: String?, text: String, maxTokens: Int = PASSAGE_TOKENS): IntArray {
        val ids = tokenizer.encode(passageText(title, text.take(maxTokens * CHARS_PER_TOKEN_CAP)))
        if (ids.size <= maxTokens) return ids
        return ids.copyOf(maxTokens).also { it[maxTokens - 1] = tokenizer.eos }
    }

    internal val batches = CheckedBatches()

    fun encodeIds(ids: IntArray): FloatArray = runIds(listOf(ids)).single()

    /** Equal lengths only. Never change the sequence, mask, prompt or pooling. */
    internal fun encodeBatch(rows: List<IntArray>) = checked(rows, this)

    private fun checked(rows: List<IntArray>, reference: QueryEncoder): List<FloatArray> {
        val width = rows.first().size
        require(rows.all { it.size == width })
        if (rows.size == 1) return listOf(reference.encodeIds(rows.single()))
        require((rows.size == 2 || rows.size == 4) && width in 1..MAX_BATCH_WIDTH)
        return batches.run(rows.size, width, { reference.encodeIds(rows[it]) }) { runIds(rows) }
    }

    /** A temporary session for a large backlog. Keep queries and all reference
     * results on the original session. A phone with slower efficiency cores
     * can lose throughput with six threads, so compare on actual inputs first. */
    internal inner class PassageRun(
        private var trySix: Boolean,
        private val tryPair: Boolean = trySix && Runtime.getRuntime().availableProcessors() >= 8,
        private val tiles: Tiles? = null,
    ) : AutoCloseable {
        // Keep the shipped model as the independent reference for every shape.
        private var tiledBase: QueryEncoder? = null
        val usingTiles get() = tiledBase != null
        private val baseEncoder get() = tiledBase ?: this@QueryEncoder
        private var pair: IndependentBatches? = null
        private var primaryIsExtra = false
        private val before = batches.batchedRows
        private val rejectedBefore = batches.rejectedShapes
        val maxGroups get() = if (pair != null) 6 else 1
        val batchedRows get() = batches.batchedRows - before + (extra?.batches?.batchedRows ?: 0) +
            (tiledBase?.batches?.batchedRows ?: 0)
        val rejectedShapes get() = batches.rejectedShapes - rejectedBefore + (extra?.batches?.rejectedShapes ?: 0) +
            (tiledBase?.batches?.rejectedShapes ?: 0)
        var parallelRows = 0
            private set
        var trialNs = 0L
            private set
        var soloNs = 0L
            private set
        private var extra: QueryEncoder? = null
        val threads get() = when {
            pair != null -> "6+4"
            primaryIsExtra -> "6"
            else -> "4"
        }

        fun encode(rows: List<IntArray>): List<FloatArray> {
            if (trySix && rows.size == 4) {
                trySix = false
                select(rows)
            }
            val chosen = if (primaryIsExtra) checkNotNull(extra) else baseEncoder
            return chosen.checked(rows, this@QueryEncoder)
        }

        fun encodeGroups(groups: List<List<IntArray>>): List<FloatArray> {
            val pool = pair
            if (groups.size == 1 || pool == null) return groups.flatMap(::encode)
            val fast = checkNotNull(extra)
            val result = pool.run(groups, { fast.checked(it, this@QueryEncoder) },
                { baseEncoder.checked(it, this@QueryEncoder) })
            parallelRows += result.sumOf { it.size }
            return result.flatten()
        }

        private fun select(rows: List<IntArray>) {
            var candidate: QueryEncoder? = null
            var four: QueryEncoder? = null
            try {
                val primary = if (tiles == null) this@QueryEncoder else
                    QueryEncoder(tiles.graph, tokenizer, 4, tiles.library).also { four = it }
                val other = QueryEncoder(tiles?.graph ?: modelPath, tokenizer, 6, tiles?.library)
                candidate = other
                val expected = rows.map(::encodeIds)
                fun time(encoder: QueryEncoder): Long {
                    val start = System.nanoTime()
                    val result = encoder.runIds(rows)
                    val ns = System.nanoTime() - start
                    check(result.indices.all { result[it].contentEquals(expected[it]) })
                    return ns
                }
                time(primary)
                time(other)
                val base = time(primary) + time(primary)
                val trial = time(other) + time(other)
                val faster = trial < base * 0.9
                if (tryPair) {
                    val pool = IndependentBatches()
                    try {
                        // Compare the same six tensors with one and two sessions.
                        // Include contention and check both engines against singles.
                        val groups = List(6) { it }
                        val chosen = if (faster) other else primary
                        val start = System.nanoTime()
                        repeat(groups.size) { time(chosen) }
                        soloNs = System.nanoTime() - start
                        val together = System.nanoTime()
                        pool.run(groups, { time(other) }, { time(primary) })
                        trialNs = System.nanoTime() - together
                        if (trialNs < soloNs * 0.95) pair = pool
                    } finally {
                        if (pair == null) pool.close()
                    }
                }
                tiledBase = four
                four = null
                if (faster || pair != null) {
                    primaryIsExtra = faster
                    extra = other
                    candidate = null
                }
            } catch (cancel: java.util.concurrent.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Unsupported shapes, memory limits or a mismatch leave the original session in use.
            } finally {
                candidate?.close()
                four?.close()
            }
        }

        override fun close() {
            pair?.close()
            extra?.close()
            tiledBase?.close()
        }
    }

    private fun runIds(rows: List<IntArray>): List<FloatArray> {
        val width = rows.first().size
        val shape = longArrayOf(rows.size.toLong(), width.toLong())
        val ids = LongArray(rows.size * width)
        for ((i, row) in rows.withIndex()) {
            for (j in row.indices) ids[i * width + j] = row[j].toLong()
        }
        val tensors = ArrayList<OnnxTensor>()
        try {
            val inputs = HashMap<String, OnnxTensor>()
            inputs["input_ids"] = OnnxTensor.createTensor(env, LongBuffer.wrap(ids), shape).also(tensors::add)
            inputs["attention_mask"] = OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(ids.size) { 1L }), shape).also(tensors::add)
            for ((name, width) in featureInputs) {
                inputs[name] = OnnxTensor.createTensor(env, FloatBuffer.allocate(0), longArrayOf(0, width)).also(tensors::add)
            }
            session.run(inputs, setOf(OUTPUT)).use { out ->
                @Suppress("UNCHECKED_CAST")
                val vectors = out[0].value as Array<FloatArray>
                check(vectors.size == rows.size)
                return vectors.map(PhotoVectors::normalized)
            }
        } finally {
            tensors.forEach { it.close() }
        }
    }

    override fun close() {
        try { session.close() } finally { options.close() }
    }

    companion object {
        /** EmbeddingGemma 2's prompt for a search query; photos are embedded without one. */
        const val PROMPT = "task: search result | query: "
        const val PASSAGE_TOKENS = 384
        // At most 192 tokens in one inference. Larger shapes can change CPU kernels.
        internal const val MAX_BATCH_WIDTH = 48
        private const val CHARS_PER_TOKEN_CAP = 8
        private const val OUTPUT = "sentence_embedding"

        fun passageText(title: String?, text: String): String =
            "title: ${title?.trim()?.takeIf { it.isNotEmpty() } ?: "none"} | text: $text"
    }
}

/**
 * A picture as a vector in the same space as [QueryEncoder]'s queries. The model takes the picture
 * squashed to a square of [size] pixels, values scaled to -1…1, and returns a unit vector.
 *
 * The shipped model multiplies its 4-bit layers in 8-bit integers rather than floats
 * (`package_models.py --int8-maths`), same weights: on a Dimensity 7300 a photo takes 0.24 s
 * instead of 0.50 s, and its vectors, made on that phone, find the right one of XM3600's 3,600
 * photos a little more often than before in English, Hindi and romanised Hindi alike. Four
 * threads are the fastest there: eight run 33% slower, two 66%.
 */
class PhotoEncoder(modelPath: String, val size: Int, threads: Int = 4) : AutoCloseable {

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = env.createSession(modelPath, OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(threads)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
    })

    /** The vector's width: as the model declares it, or measured on a blank picture when an export left it open. */
    val dim: Int = (session.outputInfo.values.first().info as TensorInfo).shape.last().toInt()
        .takeIf { it > 0 } ?: encode(FloatArray(3 * size * size)).size

    /** [pixels] as [PhotoPixels.of] makes them: 3 × size × size, planar. */
    fun encode(pixels: FloatArray): FloatArray {
        require(pixels.size == 3 * size * size) { "expected ${3 * size * size} values, got ${pixels.size}" }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(pixels), longArrayOf(1, 3, size.toLong(), size.toLong())).use { input ->
            session.run(mapOf(INPUT to input)).use { out ->
                @Suppress("UNCHECKED_CAST")
                val v = (out[0].value as Array<FloatArray>)[0]
                return PhotoVectors.normalized(v)
            }
        }
    }

    fun encode(bitmap: Bitmap): FloatArray = encode(PhotoPixels.of(bitmap, size))

    override fun close() = session.close()

    private companion object {
        const val INPUT = "pixels"
    }
}

/**
 * A picture as the photo model reads it: squashed (not cropped) to [size] × [size] the way it was
 * trained (PIL's antialiased bicubic resize), each channel scaled from 0…255 to -1…1, planar (all
 * red, then green, then blue).
 *
 * Android's own scaling (`Bitmap.createScaledBitmap`) samples without smoothing when it shrinks a
 * picture, and on the device the photo model's vector then drifted from the reference to cosine
 * 0.973 on one test picture; so the resize is done here, as PIL does it.
 */
object PhotoPixels {

    fun of(bitmap: Bitmap, size: Int): FloatArray {
        val w = bitmap.width
        val h = bitmap.height
        PhotoResize.of(bitmap, tapsFor(w, size), tapsFor(h, size), size)?.let { return it }
        val argb = IntArray(w * h)
        bitmap.getPixels(argb, 0, w, 0, 0, w, h)
        return resized(argb, w, h, size)
    }

    /**
     * [argb] (w × h) squashed to [size] × [size] as PIL's `resize((size, size), BICUBIC)` does it:
     * a horizontal pass then a vertical one, each rounded to 8 bits, then scaled to -1…1, planar.
     */
    fun resized(argb: IntArray, w: Int, h: Int, size: Int): FloatArray {
        require(argb.size == w * h)
        val xs = tapsFor(w, size)
        val ys = tapsFor(h, size)
        val mid = IntArray(h * size * 3)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until size) {
                val s = row + xs.start[x]
                val wt = xs.weights[x]
                var r = 0f
                var g = 0f
                var b = 0f
                for (k in wt.indices) {
                    val c = argb[s + k]
                    r += wt[k] * ((c shr 16) and 0xFF)
                    g += wt[k] * ((c shr 8) and 0xFF)
                    b += wt[k] * (c and 0xFF)
                }
                val o = (y * size + x) * 3
                mid[o] = clip8(r)
                mid[o + 1] = clip8(g)
                mid[o + 2] = clip8(b)
            }
        }
        val plane = size * size
        val out = FloatArray(3 * plane)
        for (y in 0 until size) {
            val s = ys.start[y]
            val wt = ys.weights[y]
            for (x in 0 until size) {
                var r = 0f
                var g = 0f
                var b = 0f
                for (k in wt.indices) {
                    val o = ((s + k) * size + x) * 3
                    r += wt[k] * mid[o]
                    g += wt[k] * mid[o + 1]
                    b += wt[k] * mid[o + 2]
                }
                val i = y * size + x
                out[i] = clip8(r) / 127.5f - 1f
                out[plane + i] = clip8(g) / 127.5f - 1f
                out[2 * plane + i] = clip8(b) / 127.5f - 1f
            }
        }
        return out
    }

    private fun clip8(v: Float): Int = (v + 0.5f).toInt().coerceIn(0, 255)

    /** The filter for this resize: pictures from one camera all ask for the same two. */
    private val tables = HashMap<Long, Taps>()

    private fun tapsFor(inSize: Int, outSize: Int): Taps = synchronized(tables) {
        val key = (inSize.toLong() shl 32) or outSize.toLong()
        tables[key] ?: Taps(inSize, outSize).also {
            if (tables.size >= 16) tables.clear()
            tables[key] = it
        }
    }

    /** PIL's bicubic taps (a = -0.5) for one axis, widened by the scale when shrinking. */
    internal class Taps(inSize: Int, outSize: Int) {
        val start = IntArray(outSize)
        val weights: Array<FloatArray>

        /** [weights] one after another, and where each output's begin and how many it has: what native code reads. */
        val offset: IntArray
        val count: IntArray
        val flat: FloatArray

        init {
            val scale = inSize.toDouble() / outSize
            val filterScale = maxOf(scale, 1.0)
            val support = 2.0 * filterScale
            weights = Array(outSize) { i ->
                val center = (i + 0.5) * scale
                val lo = maxOf((center - support + 0.5).toInt(), 0)
                val hi = minOf((center + support + 0.5).toInt(), inSize)
                start[i] = lo
                val w = DoubleArray(hi - lo) { j -> cubic((j + lo - center + 0.5) / filterScale) }
                val sum = w.sum()
                FloatArray(w.size) { j -> (if (sum != 0.0) w[j] / sum else 0.0).toFloat() }
            }
            offset = IntArray(outSize)
            count = IntArray(outSize) { weights[it].size }
            flat = FloatArray(count.sum())
            var at = 0
            for (i in 0 until outSize) {
                offset[i] = at
                weights[i].copyInto(flat, at)
                at += count[i]
            }
        }

        private fun cubic(x: Double): Double {
            val a = -0.5
            val t = kotlin.math.abs(x)
            return when {
                t < 1.0 -> ((a + 2.0) * t - (a + 3.0)) * t * t + 1.0
                t < 2.0 -> (((t - 5.0) * t + 8.0) * t - 4.0) * a
                else -> 0.0
            }
        }
    }

    /** [of] in Kotlin whatever the bitmap is, where [of] would use native code: to compare the two. */
    internal fun ofInKotlin(bitmap: Bitmap, size: Int): FloatArray {
        val w = bitmap.width
        val h = bitmap.height
        val argb = IntArray(w * h)
        bitmap.getPixels(argb, 0, w, 0, 0, w, h)
        return resized(argb, w, h, size)
    }

    fun fromArgb(argb: IntArray, size: Int): FloatArray {
        val plane = size * size
        require(argb.size == plane)
        val out = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val c = argb[i]
            out[i] = ((c shr 16) and 0xFF) / 127.5f - 1f
            out[plane + i] = ((c shr 8) and 0xFF) / 127.5f - 1f
            out[2 * plane + i] = (c and 0xFF) / 127.5f - 1f
        }
        return out
    }
}

/**
 * [PhotoPixels.of] in native code, reading the bitmap where it lies: the same bits, without its
 * pixels copied to the Java heap (48 MB for a 12 MP photo) and several times faster.
 *
 * Only for a bitmap whose memory holds what `getPixels` would return: 8-bit RGBA, opaque (so
 * premultiplying changed nothing) and in sRGB (`getPixels` converts anything else). Any other
 * bitmap, or a build without the library (unit tests on the JVM), gets null and the Kotlin path.
 */
internal object PhotoResize {

    private val native: Boolean = try {
        System.loadLibrary("amar_vector_engine")
        true
    } catch (e: Throwable) {
        false
    }

    private val srgb by lazy { android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB) }

    fun of(bitmap: Bitmap, xs: PhotoPixels.Taps, ys: PhotoPixels.Taps, size: Int): FloatArray? {
        if (!native || bitmap.config != Bitmap.Config.ARGB_8888 || bitmap.hasAlpha() || bitmap.colorSpace != srgb) return null
        val out = FloatArray(3 * size * size)
        val done = nativeResize(bitmap, size, xs.start, xs.offset, xs.count, xs.flat, ys.start, ys.offset, ys.count, ys.flat, out)
        return if (done) out else null
    }

    @JvmStatic private external fun nativeResize(
        bitmap: Bitmap, size: Int,
        xStart: IntArray, xOffset: IntArray, xCount: IntArray, xWeights: FloatArray,
        yStart: IntArray, yOffset: IntArray, yCount: IntArray, yWeights: FloatArray,
        out: FloatArray,
    ): Boolean
}
