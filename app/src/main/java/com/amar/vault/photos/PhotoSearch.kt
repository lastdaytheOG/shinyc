package com.amar.vault.photos

import android.content.Context
import android.graphics.Bitmap
import com.amar.vault.VaultDatabase
import com.amar.vault.VaultLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import com.amar.vault.retrieval.MeaningHit
import com.amar.vault.retrieval.MeaningGate
import com.amar.vault.retrieval.MeaningRetriever
import com.amar.vault.retrieval.MeaningScan
import com.amar.vault.vectors.PassageBatchEncoder

/**
 * Searching pictures by what is in them: the one owner of photo search's models, of the vectors
 * held in memory, and of turning a picture or a query into a vector.
 *
 * The models live in `files/photo-search/` ([PhotoModelFiles]). Without them nothing here does any
 * work: [isReady] is false, search lists no photos and indexing skips the vector, so a build without
 * the models behaves exactly as before. Pictures indexed meanwhile are embedded later by
 * [PhotoBackfillWorker].
 *
 * Every picture's vector is stored in Room ([PhotoVector]); this holds those of the model in use
 * in a [PhotoIndex], filled from Room on first use and kept up to date as pictures are embedded.
 */
class PhotoSearch(private val context: Context, private val db: VaultDatabase) : com.amar.vault.vectors.PassageSpace {

    private val files = PhotoModelFiles(context)
    private val encodeLock = Mutex()
    private val sessions = ReentrantReadWriteLock()
    private val queryCache = object : androidx.collection.LruCache<String, FloatArray>(32) {}
    private val inFlight = HashMap<String, Deferred<FloatArray?>>()
    private val textLoad = Mutex()
    @Volatile private var textIndex: PhotoIndex? = null
    private val textHashes = ConcurrentHashMap<String, String>()
    @Volatile private var textAnchors: List<FloatArray> = emptyList()
    @Volatile private var textEligible: Int = 0

    /**
     * Where the models load: not in the caller's coroutine. Each keystroke cancels the search
     * before it, and a load cancelled with it used to count as a failed one, which turned photo
     * search off for the rest of the session ("Child of the scoped flow was cancelled").
     */
    private val loader = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var loading: Deferred<Boolean>? = null

    @Volatile private var query: QueryEncoder? = null
    @Volatile private var photo: PhotoEncoder? = null
    @Volatile private var index: PhotoIndex? = null
    @Volatile private var failed: String? = null

    /** The models are on the device and loaded, or can be. */
    val isReady: Boolean get() = ENGINE && failed == null && (index != null || files.present() || files.bundled())

    /** The [PhotoVector.model] id of the vectors in use; null without models. */
    val modelId: String? get() = files.manifest()?.id

    /** Why photo search is off, when it is: for Developer Tools. */
    val problem: String? get() = (if (!ENGINE) "photo search is not in this build" else null) ?: failed ?: if (!files.present() && !files.bundled()) "the photo search models are not on this device" else null

    /**
     * Loads the models and the stored vectors once; false when they are not here or did not load.
     * Every caller waits for the same load ([loader]); a caller that is cancelled stops waiting,
     * and the load goes on for the next one.
     */
    private suspend fun ensureLoaded(): Boolean {
        if (index != null) return true
        if (failed != null) return false
        val load = synchronized(this) { loading ?: loader.async { load() }.also { loading = it } }
        val loaded = load.await()
        // Models not on the device yet are not a failure: let a later call look again.
        if (!loaded && failed == null) synchronized(this) { if (loading === load) loading = null }
        return loaded
    }

    private suspend fun load(): Boolean {
        // A slim build has no ONNX Runtime: models an earlier build left on the phone stay unused.
        if (!ENGINE) return false
        if (!files.installFromApk()) return false
        return try {
            val manifest = files.manifest() ?: error("no manifest")
            val tokenizer = files.tokenizer().inputStream().use { GemmaTokenizer.read(it) }
            val q = QueryEncoder(files.queryModel().path, tokenizer)
            val p = PhotoEncoder(files.photoModel().path, manifest.inputSize)
            check(q.dim == manifest.dim && p.dim == manifest.dim) {
                "model dimensions differ: query ${q.dim}, photo ${p.dim}, manifest ${manifest.dim}"
            }
            val idx = PhotoIndex(manifest.dim, PhotoGate.GENERIC.map { q.encode(it) })
            idx.load(vectorsFor(manifest))
            textAnchors = TEXT_ANCHORS.map { q.encode(it) }
            query = q; photo = p; index = idx
            VaultLog.i(TAG, "photo search ready: ${manifest.id}, ${idx.size} pictures")
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failed = "the photo search models could not be loaded: ${e.message}"
            VaultLog.e(TAG, failed!!)
            false
        }
    }

    /**
     * The vectors [m] made, and for each photo it has not embedded yet, one an earlier model in the
     * same space made ([PhotoModelManifest.sameSpaceAs]): after a model update every photo is still
     * found while [PhotoBackfillWorker] embeds them again, each vector replaced as its new one comes.
     */
    private suspend fun vectorsFor(m: PhotoModelManifest): List<PhotoVector> {
        val dao = db.photoVectorDao()
        val own = dao.allOf(m.id)
        if (m.sameSpaceAs.isEmpty()) return own
        val held = own.mapTo(HashSet()) { it.itemId }
        return own + m.sameSpaceAs.flatMap { dao.allOf(it) }.filter { held.add(it.itemId) }
    }

    /** Starts loading the models now, so the first search does not wait for them. */
    fun warmUp() {
        if (isReady && textIndex == null) {
            // Share the load with searches. Typing another character must not restart a
            // large Room read or make a cold index consume the whole query deadline.
            loader.launch {
                try {
                    textIndex()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    VaultLog.w(TAG, "Text index warm-up failed: ${e.message}")
                }
            }
        }
    }

    suspend fun search(text: String, k: Int, only: ((String) -> Boolean)? = null): List<PhotoMatch> {
        if (text.isBlank() || !ensureLoaded()) return emptyList()
        val idx = index ?: return emptyList()
        if (idx.size == 0) return emptyList()
        val v = queryVector(text) ?: return emptyList()
        return withContext(Dispatchers.Default) {
            PhotoGate.matches(idx, v, PhotoGate.marginFor(text), only = only).take(k)
        }
    }

    /** The side of the square the photo model reads; null without models. */
    val inputSize: Int? get() = files.manifest()?.inputSize

    /**
     * Embeds one picture and stores its vector. [bitmap] may be the picture at any size; it is
     * squashed to the model's square. Returns false when photo search has no models.
     */
    suspend fun embed(itemId: String, pHash: Long, bitmap: Bitmap): Boolean {
        val size = inputSize ?: return false
        return embedPixels(itemId, pHash, PhotoPixels.of(bitmap, size))
    }

    /**
     * The same from pixels already prepared for the model ([PhotoPixels.of] at [inputSize]): the
     * indexing pipeline prepares them while it still holds the decoded picture, and embeds later.
     */
    suspend fun embedPixels(itemId: String, pHash: Long, pixels: FloatArray): Boolean {
        if (!ensureLoaded()) return false
        val manifest = files.manifest() ?: return false
        // One picture at a time: the model already uses several cores, and a burst of new
        // pictures run side by side would only fight over them.
        val vector = encodeLock.withLock { withContext(Dispatchers.Default) { sessions.read { (photo ?: return@withContext null).encode(pixels) } } } ?: return false
        val (bytes, scale) = PhotoVectors.quantize(vector)
        db.photoVectorDao().upsert(PhotoVector(itemId, manifest.id, pHash, bytes, scale, System.currentTimeMillis()))
        index?.put(itemId, bytes, scale)
        return true
    }

    /** Forgets pictures that left the vault (their rows are gone). */
    suspend fun forget(itemIds: Collection<String>) {
        if (itemIds.isEmpty()) return
        db.photoVectorDao().deleteItems(itemIds.toList())
        index?.let { idx -> itemIds.forEach { idx.remove(it) } }
    }

    /** Pictures that still need a vector from the model in use. */
    suspend fun pending(): Int = modelId?.let { db.photoVectorDao().countWithout(it) } ?: 0

    /** Puts the models where they are loaded from (out of the APK, once and after an update); loads nothing. */
    suspend fun install(): Boolean = withContext(Dispatchers.IO) { files.installFromApk() }

    /** Pictures held in memory for search. */
    val indexed: Int get() = index?.size ?: 0

    override val textModelId: String? get() = files.manifest()?.let { m ->
        m.textModel ?: "eg2-text-${File(files.dir, m.queryModel + "_data").length()}"
    }

    suspend fun queryVector(text: String): FloatArray? {
        if (text.isBlank() || !ensureLoaded()) return null
        synchronized(queryCache) { queryCache.get(text) }?.let { return it }
        val job = synchronized(inFlight) {
            inFlight.getOrPut(text) {
                loader.async(Dispatchers.Default) { sessions.read { query?.encode(text) } }
            }
        }
        val v = try {
            job.await()
        } finally {
            synchronized(inFlight) { if (inFlight[text] === job) inFlight.remove(text) }
        }
        if (v != null) synchronized(queryCache) { queryCache.put(text, v) }
        return v
    }

    override fun batchEncoder(pending: Int): PassageBatchEncoder? {
        val current = query ?: return null
        val headroom = if (pending >= 1024 && Runtime.getRuntime().availableProcessors() >= 6) {
            val memory = android.app.ActivityManager.MemoryInfo()
            context.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(memory)
            if (memory.lowMemory) 0L else memory.availMem - memory.threshold
        } else 0L
        val gib = 1024L * 1024 * 1024
        val tiles = if (com.amar.vault.BuildConfig.SHARED_Q4 && headroom >= 2 * gib)
            files.tileModel() else null
        val pass = current.PassageRun(headroom >= gib, tiles = tiles)
        return object : PassageBatchEncoder {
            override fun close() = pass.close()
            override fun tokens(title: String?, text: String) = current.passageIds(title, text)

            override val maxGroups get() = pass.maxGroups
            override suspend fun encode(rows: List<IntArray>) = encodeGroups(listOf(rows))
            override suspend fun encodeGroups(groups: List<List<IntArray>>) = encodeLock.withLock {
                withContext(Dispatchers.Default) {
                    sessions.read {
                        // A model release invalidates token ids. Leave these rows pending.
                        if (query === current) pass.encodeGroups(groups) else null
                    }
                }
            }
        }
    }

    override suspend fun embedPassage(title: String?, text: String, maxTokens: Int): FloatArray? {
        if (!ensureLoaded()) return null
        return encodeLock.withLock { withContext(Dispatchers.Default) { sessions.read { query?.passage(title, text, maxTokens) } } }
    }

    override suspend fun textIndex(): PhotoIndex? {
        textIndex?.let { return it }
        if (!ensureLoaded()) return null
        val model = textModelId ?: return null
        return textLoad.withLock {
            textIndex ?: run {
                val dao = db.textVectorDao()
                val rows = dao.allOf(model)
                val idx = PhotoIndex(files.manifest()!!.dim, textAnchors)
                idx.loadAll(rows.filter { it.part == 0 }.map { Triple(it.rowId, it.vector, it.scale) })
                textHashes.clear()
                rows.forEach { if (it.part == 0) textHashes[it.rowId] = it.textHash }
                textEligible = idx.size + dao.countWithout(model, 2, com.amar.vault.vectors.TextPassages.MIN_CHARS)
                textIndex = idx
                VaultLog.i(TAG, "text vectors ready: ${idx.size} of $textEligible rows")
                idx
            }
        }
    }

    override fun putText(rowId: String, bytes: ByteArray, scale: Float, hash: String) {
        textIndex?.let { idx ->
            val had = idx.contains(rowId)
            idx.put(rowId, bytes, scale)
            if (!had && textEligible < idx.size) textEligible = idx.size
        }
        textHashes[rowId] = hash
    }

    fun textHashOf(rowId: String): String? = textHashes[rowId]

    override fun setTextEligible(count: Int) {
        textEligible = count
    }

    val textCoverage: Float get() {
        val held = textIndex?.size ?: return 0f
        return if (textEligible <= 0) 1f else (held.toFloat() / textEligible).coerceAtMost(1f)
    }

    override fun forgetRows(rowIds: Collection<String>) {
        if (rowIds.isEmpty()) return
        textIndex?.let { idx -> rowIds.forEach { idx.remove(it) } }
        index?.let { idx -> rowIds.forEach { idx.remove(it) } }
        rowIds.forEach { textHashes.remove(it) }
    }

    fun release() {
        sessions.write {
            val q = query
            val p = photo
            query = null; photo = null; index = null; textIndex = null
            synchronized(this) { loading = null }
            synchronized(queryCache) { queryCache.evictAll() }
            runCatching { q?.close() }
            runCatching { p?.close() }
        }
        VaultLog.i(TAG, "search models released")
    }

    val meaning: MeaningRetriever = object : MeaningRetriever {
        override val isReady: Boolean get() = this@PhotoSearch.isReady

        override suspend fun prepare() {
            textIndex()
        }

        override suspend fun scan(query: String, @Suppress("UNUSED_PARAMETER") k: Int, only: ((String) -> Boolean)?): MeaningScan? {
            val v = queryVector(query) ?: return null
            val idx = textIndex() ?: return null
            return withContext(Dispatchers.Default) {
                // Apply the size-independent bar while scanning all stored passages. Taking the
                // top k first made a correct passage disappear whenever unrelated scores changed.
                val found = idx.scanMatches(v, only, MeaningGate(query = query)::candidate)
                val hits = found.matches.map { MeaningHit(it.itemId, it.score, it.margin) }
                MeaningScan(hits, found.mean, found.deviation, found.count, textCoverage)
            }
        }

        override fun isCurrent(row: com.amar.vault.VaultItem): Boolean =
            textHashes[row.id] == com.amar.vault.vectors.TextPassages.hash(com.amar.vault.vectors.TextPassages.of(row))

        override fun clearCaches() {
            synchronized(queryCache) { queryCache.evictAll() }
        }
    }

    /** Encoders for Developer Tools' timing; null without models. */
    suspend fun encodersForBenchmark(): Pair<QueryEncoder, PhotoEncoder>? =
        if (ensureLoaded()) query!! to photo!! else null

    companion object {
        private val ENGINE = com.amar.vault.BuildConfig.PHOTO_ENGINE
        private const val TAG = "PhotoSearch"
        val TEXT_ANCHORS = listOf(
            "a document", "some text", "a page of a document", "a screenshot", "a file", "a message",
            "एक दस्तावेज़", "कुछ लिखा हुआ", "ek document",
        )
    }
}

/**
 * What `files/photo-search/manifest.json` says about the models: see `tools/visual-search`.
 * [sameSpaceAs] names earlier models whose vectors are in the same space as this one's (the same
 * weights run another way): they stand in for photos this model has not embedded yet.
 */
data class PhotoModelManifest(
    val id: String, val dim: Int, val inputSize: Int, val queryModel: String, val photoModel: String,
    val sameSpaceAs: List<String> = emptyList(),
    val textModel: String? = null,
) {
    /** The files it names, apart from itself. */
    val files: List<String> get() = listOf(PhotoModelFiles.TOKENIZER, queryModel, "${queryModel}_data", photoModel)
}

/**
 * Where photo search's files are: `files/photo-search/` holds `manifest.json`, the tokenizer table
 * (`gemma_bpe.bin`), the query model (EmbeddingGemma 2's text model, with its `_data` file beside
 * it) and the photo model. A build made with `-PphotoSearchModels` carries them in its assets and
 * they are copied here the first time, and again when an update carries other models; otherwise
 * they are put here by Developer Tools or adb.
 */
class PhotoModelFiles internal constructor(
    /** `files/photo-search/`: where the models are read from. */
    val dir: File,
    private val apk: CarriedFiles,
) {

    constructor(context: Context) : this(File(context.filesDir, DIR), ApkAssets(context.assets))

    @Volatile private var cached: PhotoModelManifest? = null

    /** The manifest of the models on the device; reads a small file, copies nothing. */
    fun manifest(): PhotoModelManifest? {
        cached?.let { return it }
        val f = File(dir, MANIFEST)
        if (!f.exists()) return null
        return try {
            parse(f.readText()).also { cached = it }
        } catch (e: Exception) {
            VaultLog.w("PhotoSearch", "unreadable photo search manifest: ${e.message}")
            null
        }
    }

    private fun parse(json: String): PhotoModelManifest {
        val j = JSONObject(json)
        val same = j.optJSONArray("sameSpaceAs")
        return PhotoModelManifest(
            id = j.getString("id"), dim = j.getInt("dim"), inputSize = j.getInt("inputSize"),
            queryModel = j.getString("queryModel"), photoModel = j.getString("photoModel"),
            sameSpaceAs = if (same == null) emptyList() else List(same.length()) { same.getString(it) },
            textModel = j.optString("textModel").takeIf { it.isNotEmpty() },
        )
    }

    /** Every model file is on the device. */
    fun present(): Boolean = manifest()?.let(::complete) == true

    /** This APK carries the models (a build made with `-PphotoSearchModels`). */
    fun bundled(): Boolean = MANIFEST in apk.list()

    /**
     * Copies the models out of the APK when they are not on the device yet, or when this APK
     * carries other ones than the device has (an update). Slow: call off the main thread. When an
     * update's copy fails, the models already here stay in use.
     */
    fun installFromApk(): Boolean {
        if (bundled()) {
            val carried = try {
                apk.open(MANIFEST).use { it.readBytes().decodeToString() }
            } catch (e: Exception) {
                null
            }
            val installed = File(dir, MANIFEST).takeIf { it.exists() }?.readText()
            if (carried != null && (carried != installed || !present())) copyFromAssets(carried)
        }
        return present()
    }

    private fun complete(m: PhotoModelManifest): Boolean =
        tokenizer().exists() && File(dir, m.queryModel).exists() && File(dir, m.photoModel).exists() && sizesMatch()

    fun sizesMatch(): Boolean {
        val listed = File(dir, PhotoModelDownloader.FILES_JSON).takeIf { it.exists() } ?: return true
        return try {
            val files = JSONObject(listed.readText()).getJSONArray("files")
            (0 until files.length()).all { i ->
                val f = files.getJSONObject(i)
                val name = f.getString("name")
                name == MANIFEST || File(dir, name).let { !it.exists() || it.length() == f.getLong("size") }
            }
        } catch (e: Exception) {
            VaultLog.w("PhotoSearch", "unreadable model file list: ${e.message}")
            false
        }
    }

    fun tokenizer(): File = File(dir, TOKENIZER)
    fun queryModel(): File = File(dir, manifest()!!.queryModel)
    fun photoModel(): File = File(dir, manifest()!!.photoModel)

    // Only use a graph built from this exact original. The variant lives next
    // to the model and resolves the *same* external data, never a second copy.
    internal fun tileModel(): QueryEncoder.Tiles? = synchronized(this) {
        if (manifest()?.queryModel != "query.onnx") return null
        try {
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(queryModel().readBytes())
                .joinToString("") { "%02x".format(it) }
            val name = "tiles-$hash.onnx"
            if (name !in apk.list()) return null
            val graph = File(dir, name)
            val bytes = apk.open(name).use { it.readBytes() }
            if (!graph.isFile || !graph.readBytes().contentEquals(bytes)) {
                val tmp = File.createTempFile("tiles-", ".part", dir)
                try {
                    tmp.writeBytes(bytes)
                    java.nio.file.Files.move(tmp.toPath(), graph.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                } finally {
                    tmp.delete()
                }
            }
            QueryEncoder.Tiles(graph.absolutePath, System.mapLibraryName("vault_tiles"))
        } catch (_: java.io.IOException) {
            null
        }
    }

    /**
     * Copies the models [manifestText] names out of the APK, each file whole or not at all (written
     * to `.part`, then renamed), the manifest last: a copy cut short is finished by the next call,
     * never mistaken for a complete set. Then the files of the models it replaces that it does not
     * name go: a photo model is 64 MB.
     *
     * A file here is taken to be the one the APK carries when it has its name: a model whose
     * content changes gets a new file name (tools/visual-search/package_models.py).
     *
     * Only the files the bundled manifest names are copied. The folder can hold test material too
     * (a folder of parity photos), and copying everything listed tried to open that folder as a
     * file: the copy stopped after its first file, and on a phone photo search never started.
     */
    private fun copyFromAssets(manifestText: String): Boolean = synchronized(this) {
        val m = try {
            parse(manifestText)
        } catch (e: Exception) {
            VaultLog.w("PhotoSearch", "no readable manifest in the APK: ${e.message}")
            return false
        }
        val listed = apk.list()
        dir.mkdirs()
        for (name in m.files.filter { it in listed }) {
            val target = File(dir, name)
            if (target.exists()) continue
            val partial = File(dir, "$name.part")
            try {
                apk.open(name).use { input -> partial.outputStream().use { input.copyTo(it, 8 shl 20) } }
            } catch (e: Exception) {
                partial.delete()
                VaultLog.w("PhotoSearch", "copying $name out of the APK failed: ${e.message}")
                return false
            }
            if (!partial.renameTo(target)) { partial.delete(); return false }
        }
        commitManifest(manifestText)
    }

    fun commitManifest(manifestText: String): Boolean = synchronized(this) {
        val m = try {
            parse(manifestText)
        } catch (e: Exception) {
            VaultLog.w("PhotoSearch", "no readable manifest: ${e.message}")
            return false
        }
        val replaced = manifest()
        val partial = File(dir, "$MANIFEST.part")
        try {
            partial.writeText(manifestText)
            java.nio.file.Files.move(
                partial.toPath(), File(dir, MANIFEST).toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: Exception) {
            partial.delete()
            VaultLog.w("PhotoSearch", "writing the photo search manifest failed: ${e.message}")
            return false
        }
        cached = null
        replaced?.let { old -> (old.files - m.files.toSet()).forEach { File(dir, it).delete() } }
        if (replaced != null && replaced.id != m.id) VaultLog.i("PhotoSearch", "photo search models updated: ${replaced.id} → ${m.id}")
        true
    }

    companion object {
        const val DIR = "photo-search"
        const val MANIFEST = "manifest.json"
        const val TOKENIZER = "gemma_bpe.bin"
    }
}

/** The photo search files a build carries (its assets' `photo-search/`), as [PhotoModelFiles] copies them out. */
internal interface CarriedFiles {
    /** The names it carries; none when it carries no models. */
    fun list(): Set<String>
    fun open(name: String): java.io.InputStream
}

private class ApkAssets(private val assets: android.content.res.AssetManager) : CarriedFiles {
    override fun list(): Set<String> = try {
        assets.list(PhotoModelFiles.DIR)?.toSet().orEmpty()
    } catch (e: Exception) {
        emptySet()
    }

    override fun open(name: String): java.io.InputStream = assets.open("${PhotoModelFiles.DIR}/$name")
}
