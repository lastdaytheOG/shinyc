package com.amar.vault

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.amar.vault.indexing.DocProfileRecorder
import com.amar.vault.indexing.IndexingProfiler
import com.amar.vault.indexing.PagedChunk
import com.amar.vault.indexing.ProfilerStage
import com.amar.vault.indexing.timedStage
import com.amar.vault.planning.PlannerShadowRegistry
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// ════════════════════════════════════════════════════════════════════════════════
// Public API — Result types
// ════════════════════════════════════════════════════════════════════════════════

sealed interface IndexResult {
    data class Success(val fileName: String, val chunkCount: Int, val durationMs: Long) : IndexResult
    data class Duplicate(val fileName: String, val contentHash: String) : IndexResult
    data class Failure(val fileName: String, val error: IndexError) : IndexResult
    /** Stopped between pages because [ReadingLog.shouldPause] said so. What was read is stored and can be searched. */
    data class Paused(val fileName: String) : IndexResult
}

sealed interface IndexError {
    data class UnsupportedFormat(val mimeType: String) : IndexError
    data class ExtractionFailed(val cause: Throwable) : IndexError
    object EmptyContent : IndexError
    data class StorageFailed(val cause: Throwable) : IndexError
}

/**
 * Where a reading stands, kept somewhere that outlives the process
 * ([com.amar.vault.indexing.DocumentImport]). With it a document whose reading was cut short
 * is carried on from the page it reached; without it every reading starts at the first page.
 */
interface ReadingLog {
    /**
     * The last page an earlier reading of the file with this fingerprint finished, with every
     * page before it; 0 when there was none, or when it was of another file.
     */
    suspend fun pagesDone(fingerprint: String?): Int
    /** Reading has begun, or begun again, after [pagesDone] pages with [pieces] pieces stored. */
    suspend fun reading(fingerprint: String?, pagesDone: Int, pieces: Int)
    suspend fun pageCount(pages: Int)
    /** [page] and every page before it are stored; the document has [pieces] pieces so far. */
    suspend fun pageDone(page: Int, pieces: Int)
    /**
     * Asked before a page that has to be read off its picture, the slow kind. True stops the reading
     * there: the pages already begun are finished and stored, and the indexer answers
     * [IndexResult.Paused]. A page with a text layer never stops a reading.
     */
    suspend fun shouldPause(): Boolean = false
}

data class IndexProgress(
    val fileName: String,
    val phase: Phase,
    val current: Int = 0,
    val total: Int = 0,
) {
    enum class Phase { EXTRACTING, CHUNKING, STORING, DONE }
    val fraction: Float get() = if (total > 0) current.toFloat() / total else 0f
}

// ════════════════════════════════════════════════════════════════════════════════
// DocumentIndexer — BM25-only for documents, zero embedding at index time
// ════════════════════════════════════════════════════════════════════════════════

class DocumentIndexer private constructor(private val context: Context) {

    companion object {
        private const val TAG = "DocumentIndexer"

        @Volatile
        private var instance: DocumentIndexer? = null

        fun getInstance(context: Context): DocumentIndexer =
            instance ?: synchronized(this) {
                instance ?: DocumentIndexer(context.applicationContext).also { instance = it }
            }

        /**
         * Supported document mime types — sourced from the format registry so adding a new format
         * requires no change here. (Was a `Map<String, DocFamily>`; the document picker only ever
         * used its keys, and the per-family tag/itemType now live on each [FormatExtractor].)
         */
        val SUPPORTED_TYPES: Set<String> =
            com.amar.vault.indexing.DocumentContentExtractor().supportedMimeTypes

        /**
         * The supported type a file would be indexed as — its declared type, or else the one
         * its name says — or null when it is not a document this indexer reads.
         */
        fun resolveMimeType(declared: String?, fileName: String?): String? =
            com.amar.vault.indexing.DocumentContentExtractor().resolveMimeType(declared, fileName)
    }

    private val db by lazy { VaultDatabase.get(context) }
    private val dao by lazy { db.vaultDao() }
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    // Resolved from the Hilt graph — this class is a manual singleton, so it bridges via
    // an EntryPoint rather than constructor injection. Write serialization now lives in
    // the Bm25Index owner, so the local mutex is gone.
    private val bm25: com.amar.vault.retrieval.Bm25Index by lazy {
        dagger.hilt.android.EntryPointAccessors.fromApplication(
            context, com.amar.vault.retrieval.Bm25IndexEntryPoint::class.java
        ).bm25Index()
    }

    // Phase 2B stages.
    private val contentExtractor = com.amar.vault.indexing.DocumentContentExtractor()
    private val duplicateDetector by lazy { com.amar.vault.indexing.DuplicateDetector(dao) }
    private val persister by lazy { com.amar.vault.indexing.IndexPersister(db) }
    private val bm25Updater by lazy { com.amar.vault.indexing.Bm25IndexUpdater(bm25) }

    init { PDFBoxResourceLoader.init(context) }

    // ════════════════════════════════════════════════════════════════════════
    // Public API
    // ════════════════════════════════════════════════════════════════════════

    /**
     * [displayName] is what the document is called, for a caller that knows better than the uri
     * does: a shared file is read from a private copy whose own name is a random id.
     */
    suspend fun indexDocument(
        uri: Uri, mimeType: String, baseId: String? = null, displayName: String? = null,
        log: ReadingLog? = null,
    ): IndexResult = indexDocumentWithProgress(uri, mimeType, baseId, displayName, log).first

    suspend fun indexDocumentWithProgress(
        uri: Uri, mimeType: String, baseId: String? = null, displayName: String? = null,
        log: ReadingLog? = null,
    ): Pair<IndexResult, Flow<IndexProgress>> {
        val flow = MutableSharedFlow<IndexProgress>(replay = 1, extraBufferCapacity = 64)
        val result = withContext(Dispatchers.IO) { doIndex(uri, mimeType, flow, baseId, displayName, log) }
        return result to flow.asSharedFlow()
    }

    // ════════════════════════════════════════════════════════════════════════
    // Core pipeline — NO EMBEDDING, BM25 only
    // ════════════════════════════════════════════════════════════════════════

    private suspend fun doIndex(
        uri: Uri, declaredMimeType: String,
        progress: MutableSharedFlow<IndexProgress>? = null,
        baseId: String? = null,
        displayName: String? = null,
        log: ReadingLog? = null,
    ): IndexResult {
        val fileName = displayName?.takeIf { it.isNotBlank() } ?: resolveFileName(uri)
        val startMs = System.currentTimeMillis()

        // A provider that does not know the type hands a PDF over as "application/octet-stream";
        // the file's name still says what it is.
        val mimeType = contentExtractor.resolveMimeType(declaredMimeType, fileName)
            ?: return IndexResult.Failure(fileName, IndexError.UnsupportedFormat(declaredMimeType))

        val uriKey = uri.toString()
        if (!inFlight.add(uriKey)) return IndexResult.Duplicate(fileName, "in-flight")

        // Sprint E3 — observation-only profiler; null (all hooks no-ops) unless the developer
        // capture toggle is on. Carried down into extraction as a coroutine-context element so
        // PdfFormatExtractor can attribute its existing per-page timings to this document.
        val prof = IndexingProfiler.beginOrNull(uriKey, fileName, mimeType.substringAfterLast('/'))

        try {
            // Exact-byte reuse happens before PDFBox/OCR. Room verifies every cache hit, so a
            // stale cache file or partial prior write cannot suppress normal extraction.
            val sourceFingerprint = if (mimeType == "application/pdf") {
                val fingerprintStartedAt = System.currentTimeMillis()
                try {
                    com.amar.vault.indexing.PdfSourceReuseCache.fingerprint(context, uri)
                } finally {
                    IndexMetrics.recordDuration(
                        IndexMetrics.Timing.PDF_SOURCE_FINGERPRINT,
                        System.currentTimeMillis() - fingerprintStartedAt,
                    )
                }
            } else null
            if (sourceFingerprint != null) {
                val cached = com.amar.vault.indexing.PdfSourceReuseCache.lookup(context, sourceFingerprint)
                if (cached != null && dao.countChunksByContentHash(cached.textHash) == cached.chunkCount) {
                    IndexMetrics.increment(IndexMetrics.Event.INDEX_SKIPPED_DUP)
                    IndexMetrics.increment(IndexMetrics.Event.PDF_SOURCE_REUSE_HIT)
                    return IndexResult.Duplicate(fileName, cached.textHash)
                }
                if (cached != null) com.amar.vault.indexing.PdfSourceReuseCache.forget(context, sourceFingerprint)
            }

            // Sprint P6 — progressive PDF path: strip/OCR page by page and commit each page's
            // chunks to Room + BM25 immediately, so the document is searchable within seconds
            // (page 1 first) instead of only after the whole file finishes. PDF-only and gated;
            // anything else falls through to the legacy all-or-nothing batch path below.
            if (mimeType == "application/pdf" &&
                sourceFingerprint != null &&
                com.amar.vault.indexing.AdaptivePdfOcrControl.progressivePdfIndexing
            ) {
                return doIndexStreaming(
                    uri, mimeType, fileName, uriKey, sourceFingerprint, baseId, progress, startMs, prof, log,
                )
            }

            // ── 1. Extract pages (single read — no double read) ─────────
            progress?.emit(IndexProgress(fileName, IndexProgress.Phase.EXTRACTING))
            log?.reading(sourceFingerprint, pagesDone = 0, pieces = 0)

            val tExtract = System.currentTimeMillis()
            val content = runCatching {
                IndexMetrics.timed(IndexMetrics.Timing.DOC_EXTRACT) {
                    if (prof == null) contentExtractor.extract(context, uri, mimeType)
                    else withContext(prof) { contentExtractor.extract(context, uri, mimeType) }
                }
            }.getOrElse {
                // A reading that was stopped is not a file that could not be read.
                if (it is CancellationException) throw it
                prof?.let { p ->
                    p.stageMs(ProfilerStage.EXTRACT, System.currentTimeMillis() - tExtract)
                    IndexingProfiler.publish(p.build(System.currentTimeMillis() - startMs, "failed:extraction"))
                }
                Log.e(TAG, "Could not read $fileName", it)
                return IndexResult.Failure(fileName, IndexError.ExtractionFailed(it))
            }
            prof?.stageMs(ProfilerStage.EXTRACT, System.currentTimeMillis() - tExtract)
            prof?.fileType = content.itemType.stored
            val pagedChunks = content.pagedChunks

            // Shadow-only planner observation after the legacy extractor has supplied evidence.
            // The plan is logged for replay; no worker consults it yet.
            val observedPageCount = pagedChunks.mapNotNull { it.pdfPage }.distinct().size
                .takeIf { it > 0 } ?: 1
            PlannerShadowRegistry.observeDocument(
                sourceId = uriKey,
                mimeType = mimeType,
                pageCount = observedPageCount,
                nonEmptyPages = pagedChunks.mapNotNull { it.pdfPage }.distinct().size,
            )

            if (pagedChunks.isEmpty()) return IndexResult.Failure(fileName, IndexError.EmptyContent)

            // ── 2. Content-hash + idempotent dedup / partial-repair ─────
            //    DuplicateDetector decides (read-only + hashing); the repair *delete* stays a
            //    write owned by IndexPersister. Idempotent: a crash between the repair delete
            //    and the re-insert self-heals on the next run.
            val verdict = prof.timedStage(ProfilerStage.DEDUP) {
                IndexMetrics.timed(IndexMetrics.Timing.DOC_DEDUP) {
                    duplicateDetector.documentVerdict(pagedChunks)
                }
            }
            val contentHash = verdict.contentHash
            when (verdict) {
                is com.amar.vault.indexing.DuplicateDetector.DocVerdict.Duplicate -> {
                    VaultLog.d(TAG, "Skipping complete duplicate: $fileName")
                    return IndexResult.Duplicate(fileName, contentHash)
                }
                is com.amar.vault.indexing.DuplicateDetector.DocVerdict.Partial -> {
                    VaultLog.w(TAG, "Repairing partial index (${verdict.existingCount}/${verdict.expectedCount} chunks): $fileName")
                    IndexMetrics.increment(IndexMetrics.Event.DOC_PARTIAL_REPAIR)
                    bm25.removeDocuments(persister.deletePartialByContentHash(contentHash))
                }
                is com.amar.vault.indexing.DuplicateDetector.DocVerdict.New -> {
                    // No prior rows for this content — index fresh.
                }
            }

            // ── 3. Build chunk rows (pure), commit atomically, then index ───
            progress?.emit(IndexProgress(fileName, IndexProgress.Phase.STORING))
            val targetId = baseId ?: UUID.randomUUID().toString()
            val document = VaultDocument(
                id = targetId, uri = uriKey, name = fileName, itemType = content.itemType,
                contentHash = contentHash, pageCount = content.pageCount,
                chunkCount = pagedChunks.size, addedAt = System.currentTimeMillis(),
            )
            val chunkItems = com.amar.vault.indexing.DocumentRows.of(document, pagedChunks, totalChunks = pagedChunks.size)

            // Atomic: the document's record and all its chunk rows persist, or none of it does
            // — via the single Room writer.
            val replaced = prof.timedStage(ProfilerStage.ROOM) {
                persister.persistDocument(document, chunkItems)
            }
            // Pages of an earlier reading of this file that are not among the new ones.
            bm25.removeDocuments(replaced)

            // commit-then-index: feed BM25 only after the rows are durably committed.
            // BM25 addDocument is idempotent (re-indexes an existing id), so repairs are safe.
            // The semantic worker is signalled after the searchable document commits.
            val entries = chunkItems.map { item ->
                com.amar.vault.indexing.IndexEntry(
                    id = item.id, text = com.amar.vault.retrieval.KeywordText.of(item),
                    parentId = targetId, chunkIndex = item.chunkIndex, totalChunks = item.totalChunks,
                )
            }
            prof.timedStage(ProfilerStage.BM25) {
                bm25Updater.update(entries) { idx ->
                    progress?.emit(IndexProgress(fileName, IndexProgress.Phase.STORING, idx + 1, pagedChunks.size))
                }
            }

            if (sourceFingerprint != null) {
                com.amar.vault.indexing.PdfSourceReuseCache.remember(
                    context = context,
                    sourceHash = sourceFingerprint,
                    textHash = contentHash,
                    chunkCount = pagedChunks.size,
                )
            }

            progress?.emit(IndexProgress(fileName, IndexProgress.Phase.DONE,
                pagedChunks.size, pagedChunks.size))

            val elapsed = System.currentTimeMillis() - startMs
            IndexMetrics.recordDuration(IndexMetrics.Timing.DOC_INDEX_TOTAL, elapsed)
            prof?.let { IndexingProfiler.publish(it.build(elapsed, "success")) }
            Log.d(TAG, "Indexed $fileName: ${pagedChunks.size} chunks in ${elapsed}ms (vectors deferred)")
            com.amar.vault.vectors.TextVectorWorker.changed(context)
            return IndexResult.Success(fileName, pagedChunks.size, elapsed)

        } catch (ce: CancellationException) { throw ce }
        catch (e: Exception) {
            Log.e(TAG, "Failed to index $fileName", e)
            prof?.let { IndexingProfiler.publish(it.build(System.currentTimeMillis() - startMs, "failed:storage")) }
            return IndexResult.Failure(fileName, IndexError.StorageFailed(e))
        } finally {
            inFlight.remove(uriKey)
        }
    }

    /**
     * Sprint P6 — progressive PDF indexing. Commits each page's chunks to Room + BM25 as they are
     * produced (see [com.amar.vault.indexing.PdfFormatExtractor.extractStreaming]) so the document
     * is searchable page-by-page within seconds instead of only after the whole file finishes.
     *
     * Identity/dedup uses the source-byte [sourceFingerprint] (computed before extraction) as every
     * row's contentHash — a stable per-file key available up front, which is what makes streaming
     * possible (the legacy text-SHA needs the entire document first). A complete re-add was already
     * skipped by the reuse-cache pre-check in [doIndex]; here we delete any prior rows for this
     * exact source (a crashed partial index) and stream fresh. Rerun self-heals: on failure the
     * fingerprint is never cached as complete, so the next run deletes the partial rows and retries.
     *
     * With a [log], a reading that was cut short is carried on instead: the pages the log says
     * are done stay as they are and reading starts at the next one. That is what lets a scan of
     * hundreds of pages finish at all when the system stops background work every ten minutes;
     * started from page 1 each time, it never got past the pages ten minutes can read.
     */
    private suspend fun doIndexStreaming(
        uri: Uri,
        mimeType: String,
        fileName: String,
        uriKey: String,
        sourceFingerprint: String,
        baseId: String?,
        progress: MutableSharedFlow<IndexProgress>?,
        startMs: Long,
        prof: DocProfileRecorder?,
        log: ReadingLog? = null,
    ): IndexResult {
        val itemType = contentExtractor.itemTypeFor(mimeType)
            ?: return IndexResult.Failure(fileName, IndexError.UnsupportedFormat(mimeType))
        val targetId = baseId ?: UUID.randomUUID().toString()
        prof?.fileType = itemType.stored
        val document = VaultDocument(
            id = targetId, uri = uriKey, name = fileName, itemType = itemType,
            contentHash = sourceFingerprint, pageCount = null, chunkCount = 0,
            addedAt = System.currentTimeMillis(),
        )

        // An earlier reading of this very file, under this id, that was cut short: its pages
        // are kept. Both the log and what is stored have to say so.
        val pagesDone = log?.pagesDone(sourceFingerprint) ?: 0
        val begun = if (pagesDone > 0) db.vaultDocumentDao().getById(targetId) else null
        var committed = 0
        val from = if (begun != null && begun.contentHash == sourceFingerprint) {
            val (halfWritten, nextChunk) = persister.resumeDocument(targetId, pagesDone)
            bm25.removeDocuments(halfWritten)
            committed = dao.countChunksOfDocument(targetId)
            Log.d(TAG, "Carrying on $fileName after page $pagesDone ($committed pieces stored)")
            com.amar.vault.indexing.ReadFrom(page = pagesDone + 1, chunkIndex = nextChunk)
        } else {
            // Clears any prior (partial) rows for this exact source, and records the document
            // before its first page, so that no page is ever stored without it.
            bm25.removeDocuments(persister.beginDocument(document))
            com.amar.vault.indexing.ReadFrom.START
        }
        log?.reading(sourceFingerprint, pagesDone = from.page - 1, pieces = committed)

        progress?.emit(IndexProgress(fileName, IndexProgress.Phase.EXTRACTING))
        val onBatch: suspend (List<PagedChunk>) -> Unit = { pageChunks ->
            // The size of the document is unknown while streaming: totalChunks stays 0. A batch
            // is one page of a PDF, and the page is what its pieces are tagged by.
            val rows = com.amar.vault.indexing.DocumentRows.of(document, pageChunks, totalChunks = 0)
            // Commit this page: Room rows (→ FTS searchable) then BM25 (→ lexical searchable).
            persister.appendDocumentChunks(targetId, rows)
            bm25Updater.update(
                rows.map { item ->
                    com.amar.vault.indexing.IndexEntry(
                        id = item.id, text = com.amar.vault.retrieval.KeywordText.of(item),
                        parentId = targetId, chunkIndex = item.chunkIndex, totalChunks = 0,
                    )
                }
            )
            committed += rows.size
            progress?.emit(IndexProgress(fileName, IndexProgress.Phase.STORING, committed, committed))
        }
        val onPageCount: suspend (Int) -> Unit = {
            persister.recordPageCount(targetId, it)
            log?.pageCount(it)
        }
        val onPageDone: suspend (Int) -> Unit = { page -> log?.pageDone(page, committed) }
        var paused = false
        val pauseBefore: suspend () -> Boolean = { (log?.shouldPause() == true).also { if (it) paused = true } }
        // Stored when no text could be read at all — a scan the OCR found nothing in, or a file
        // that would not open. With no row the document could not be found even by its name.
        // Such a file is not recorded as complete, so importing it again reads it again.
        val nameOnly = listOf(PagedChunk(text = "", pdfPage = 1, chunkIndex = 0))
        val tExtract = System.currentTimeMillis()
        try {
            // Observation-only: carry the Sprint E3 profiler down into extractStreaming as a
            // coroutine-context element (exactly as the batch path does), so PdfFormatExtractor
            // attributes its per-page/sub-stage timings to this document. Null → plain call.
            IndexMetrics.timed(IndexMetrics.Timing.DOC_EXTRACT) {
                if (prof == null) contentExtractor.extractStreaming(context, uri, mimeType, onPageCount, from, onPageDone, pauseBefore, onBatch)
                else withContext(prof) { contentExtractor.extractStreaming(context, uri, mimeType, onPageCount, from, onPageDone, pauseBefore, onBatch) }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            // An OutOfMemoryError too: a file too big for the phone is something to say, not a
            // reason for the app to stop.
            if (e !is Exception && e !is OutOfMemoryError) throw e
            prof?.let { p ->
                p.stageMs(ProfilerStage.EXTRACT, System.currentTimeMillis() - tExtract)
                IndexingProfiler.publish(p.build(System.currentTimeMillis() - startMs, "failed:extraction"))
            }
            Log.e(TAG, "Progressive index failed for $fileName after $committed chunk(s)", e)
            if (committed == 0) onBatch(nameOnly)
            return IndexResult.Failure(fileName, IndexError.ExtractionFailed(e))
        }
        prof?.stageMs(ProfilerStage.EXTRACT, System.currentTimeMillis() - tExtract)

        if (paused) {
            // Only blank pages so far: it can still be found by its name while it waits.
            if (committed == 0) onBatch(nameOnly)
            Log.d(TAG, "Paused $fileName with $committed pieces stored")
            prof?.let { IndexingProfiler.publish(it.build(System.currentTimeMillis() - startMs, "paused")) }
            return IndexResult.Paused(fileName)
        }

        if (committed == 0) {
            onBatch(nameOnly)
            return IndexResult.Failure(fileName, IndexError.EmptyContent)
        }

        // Mark complete for exact-source reuse (every row's contentHash == this fingerprint).
        com.amar.vault.indexing.PdfSourceReuseCache.remember(
            context = context,
            sourceHash = sourceFingerprint,
            textHash = sourceFingerprint,
            chunkCount = committed,
        )
        progress?.emit(IndexProgress(fileName, IndexProgress.Phase.DONE, committed, committed))

        val elapsed = System.currentTimeMillis() - startMs
        IndexMetrics.recordDuration(IndexMetrics.Timing.DOC_INDEX_TOTAL, elapsed)
        prof?.let { IndexingProfiler.publish(it.build(elapsed, "success")) }
        Log.d(TAG, "Progressively indexed $fileName: $committed chunks in ${elapsed}ms (searchable page-by-page)")
        com.amar.vault.vectors.TextVectorWorker.changed(context)
        return IndexResult.Success(fileName, committed, elapsed)
    }

    // ════════════════════════════════════════════════════════════════════════
    // Language, Utilities
    // (Text extraction lives in com.amar.vault.indexing.DocumentContentExtractor and the
    //  per-format com.amar.vault.indexing.FormatExtractor registry; the rows a document is
    //  stored as, and their tags, in com.amar.vault.indexing.DocumentRows and AutoTags.)
    // ════════════════════════════════════════════════════════════════════════

    object LanguageDetector {
        private data class Script(val code: String, val range: IntRange)
        private val SCRIPTS = listOf(Script("hi",0x0900..0x097F),Script("bn",0x0980..0x09FF),Script("ta",0x0B80..0x0BFF),Script("te",0x0C00..0x0C7F),Script("kn",0x0C80..0x0CFF),Script("ml",0x0D00..0x0D7F),Script("gu",0x0A80..0x0AFF),Script("pa",0x0A00..0x0A7F),Script("or",0x0B00..0x0B7F),Script("ar",0x0600..0x06FF),Script("zh",0x4E00..0x9FFF),Script("ja",0x3040..0x30FF),Script("ko",0xAC00..0xD7AF),Script("th",0x0E00..0x0E7F))
        fun detect(text: String): String {
            if (text.isEmpty()) return "en"
            val counts = mutableMapOf<String, Int>()
            for (ch in text) { for (s in SCRIPTS) { if (ch.code in s.range) { counts[s.code] = (counts[s.code] ?: 0) + 1; break } } }
            val dom = counts.maxByOrNull { it.value } ?: return "en"
            return if (dom.value >= text.length * 0.15) dom.key else "en"
        }
    }

    private fun resolveFileName(uri: Uri) = runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val col = c.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (col >= 0 && c.moveToFirst()) c.getString(col) else null
        }
    }.getOrNull() ?: uri.lastPathSegment ?: "document"
}
