package com.amar.vault

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow

/**
 * One searchable thing in the vault. It is one of two shapes:
 *
 *  - a whole item — a picture, a saved link, a saved file ([parentDocumentId] is null);
 *  - a piece of a document's text ([parentDocumentId] names its [VaultDocument]). A document
 *    is cut into pieces of a few sentences, several to a page, and each piece is a row, so
 *    that a search can name the page a word is on.
 */
@Entity(
    tableName = "vault_items",
    // Sprint P1 — contentHash backs the per-document duplicate check
    // (countChunksByContentHash / deleteChunksByContentHash); without the index each PDF
    // index pays a full table scan that grows with the vault. parentDocumentId: a document's
    // pieces are asked for by the document.
    indices = [Index("contentHash"), Index("parentDocumentId")]
)
data class VaultItem(
    @PrimaryKey val id: String,
    val uri: String,
    /**
     * What was read: the text of the page, or the text on the picture. Nothing else is in it.
     * (Until version 14 the item's tags were glued on as a last line in square brackets.)
     */
    val ocrText: String,
    val lang: String,

    val itemType: ItemType,
    /**
     * For a piece of a PDF, the page it is on, counted from 1. Other documents have no pages:
     * their pieces hold [chunkIndex] here. 0 for a whole item. Read it through [pdfPage].
     */
    val pageNum: Int = 0,
    val sourceFile: String = "",
    val timestamp: Long,
    val pHash: Long = 0L,
    /**
     * Labels the app gave the item, in lower case with a space between them
     * ("pdf document tax government"). They let a payment screenshot be found by "receipt";
     * they are not something the item says, and search keeps the two apart.
     */
    val tags: String = "",
    val contentHash: String = "",

    // Share-to-Vault Extensions
    val sourceApp: String? = null,
    val sharedAt: Long? = null,
    val originalUri: String? = null,
    val title: String? = null,
    val mimeType: String? = null,

    // Explicit chunk → parent ownership (Sprint 3B, Task 2). For a document chunk row,
    // parentDocumentId is the logical document id shared by all its sibling chunks;
    // for a standalone item (image, screenshot, shared link) it is NULL — the row is
    // its own root. Ownership must be read from these columns, never parsed from id.
    val parentDocumentId: String? = null,
    @ColumnInfo(defaultValue = "0") val chunkIndex: Int = 0,
    /**
     * Not kept up: 0 for a document indexed page by page, whose size is not known while its
     * rows are written. How many pieces a document has is [VaultDocument.chunkCount].
     */
    @ColumnInfo(defaultValue = "1") val totalChunks: Int = 1,

    /** What the QR codes and barcodes on a picture hold ([QrPayloads]); null when it has none. */
    val qrPayload: String? = null,
)

/** The document this row is a piece of; for a whole item, the item itself. */
val VaultItem.documentId: String get() = parentDocumentId ?: id

/** True for a piece of a document's text, false for a whole item. */
val VaultItem.isDocumentPiece: Boolean get() = parentDocumentId != null

/** The page of the PDF this piece is on, counted from 1; null for anything else. */
val VaultItem.pdfPage: Int?
    get() = pageNum.takeIf { parentDocumentId != null && itemType == ItemType.PDF && it > 0 }

/**
 * A file whose text is stored as pieces in `vault_items`: what is true of the whole file, kept
 * once. Its [id] is what each of its pieces names as `parentDocumentId`.
 *
 * A document that was shared into the vault also has a whole-item row in `vault_items` with
 * the same id: that row is the saved item, with its folder and note. One picked from the
 * phone's files has no such row.
 */
@Entity(tableName = "documents", indices = [Index("contentHash")])
data class VaultDocument(
    @PrimaryKey val id: String,
    /** Where the file is opened from. */
    val uri: String,
    /** What the file is called. */
    val name: String,
    val itemType: ItemType,
    /** The hash its pieces carry in `vault_items.contentHash`. */
    val contentHash: String,
    /** How many pages the PDF has; null for a file without pages, or when it is not known. */
    val pageCount: Int?,
    /** How many pieces of it are stored. */
    val chunkCount: Int,
    val addedAt: Long,
)

@Fts4(contentEntity = VaultItem::class)
@Entity(tableName = "vault_fts")
data class VaultItemFts(
    @PrimaryKey @ColumnInfo(name = "rowid") val rowid: Int,
    val ocrText: String
)

/** What deciding a stored item's type again reads of it ([com.amar.vault.indexing.PictureTypeUpkeep]). */
data class StoredAddress(
    val rowId: Long,
    val id: String,
    val uri: String,
    val sourceFile: String,
    val mimeType: String?,
    val itemType: ItemType,
)

/** What tagging an item again reads of it ([com.amar.vault.indexing.AutoTagUpkeep]). */
data class TextForTagging(
    val rowId: Long,
    val id: String,
    val ocrText: String,
    val tags: String,
    val itemType: ItemType,
    val pageNum: Int,
    val qrPayload: String?,
)

/** A whole item that has been read: where it came from and when ([com.amar.vault.indexing.DiscoveryEngine.toRead]). */
data class ItemRead(val id: String, val uri: String, val timestamp: Long)

/** What the keyword engine is filled from when the app starts ([com.amar.vault.retrieval.KeywordText]). */
data class VaultItemSearchData(
    val rowId: Long,
    val id: String,
    val ocrText: String,
    val tags: String,
    val itemType: ItemType,
    val sourceFile: String,
    val title: String?
)

@Dao
interface VaultDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: VaultItem)
    
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(items: List<VaultItem>)
    
    // A shared PDF is one standalone row plus one row per chunk, and both kinds carry the file's
    // hash. The three lookups below each mean one kind only: the standalone row must never be
    // counted as a chunk or deleted as one, and a chunk must never be handed back as "the item
    // with this hash".

    /** The standalone item with this hash — never one of a document's chunk rows. */
    @Query("SELECT * FROM vault_items WHERE contentHash = :hash AND parentDocumentId IS NULL LIMIT 1")
    suspend fun findByContentHash(hash: String): VaultItem?

    /** How many chunk rows are stored for the document with this hash. */
    @Query("SELECT COUNT(*) FROM vault_items WHERE contentHash = :hash AND parentDocumentId IS NOT NULL")
    suspend fun countChunksByContentHash(hash: String): Int

    /** Removes the chunk rows of the document with this hash, leaving any standalone item. */
    @Query("DELETE FROM vault_items WHERE contentHash = :hash AND parentDocumentId IS NOT NULL")
    suspend fun deleteChunksByContentHash(hash: String)

    /** Removes every piece of this document, whichever version of the file it was read from. */
    @Query("DELETE FROM vault_items WHERE parentDocumentId = :documentId")
    suspend fun deleteChunksOfDocument(documentId: String)

    /**
     * Standalone items whose file is the app's own private copy, stored as a bare absolute
     * path — what Share saves.
     */
    @Query("SELECT * FROM vault_items WHERE parentDocumentId IS NULL AND uri LIKE '/%'")
    suspend fun getStandaloneLocalFiles(): List<VaultItem>

    @Query("""
        SELECT vault_items.* FROM vault_items
        JOIN vault_fts ON vault_items.rowid = vault_fts.rowid
        WHERE vault_fts MATCH :query
        LIMIT 50
    """)
    fun searchFts(query: String): Flow<List<VaultItem>>

    @Query("""
        SELECT v.id FROM vault_items v JOIN vault_fts ON v.rowid = vault_fts.rowid
        WHERE vault_fts MATCH :query LIMIT :limit
    """)
    suspend fun searchFtsIds(query: String, limit: Int): List<String>

    /**
     * Whether any stored text matches [match], a full-text expression: `"last work*"` asks for
     * the word "last" followed directly by a word beginning "work".
     */
    @Query("SELECT EXISTS(SELECT 1 FROM vault_fts WHERE vault_fts MATCH :match)")
    suspend fun anyTextMatches(match: String): Boolean

    @Query("SELECT * FROM vault_items WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<VaultItem>
    @Query("DELETE FROM vault_items")
    suspend fun deleteAll()

    @Query("SELECT rowid AS rowId, id, ocrText, tags, itemType, sourceFile, title FROM vault_items ORDER BY rowid")
    suspend fun getAllSearchableData(): List<VaultItemSearchData>

    /** The same, a batch at a time: the rows after [afterRowId], in the order they were stored. */
    @Query("""
        SELECT rowid AS rowId, id, ocrText, tags, itemType, sourceFile, title FROM vault_items
        WHERE rowid > :afterRowId ORDER BY rowid LIMIT :limit
    """)
    suspend fun searchableDataAfter(afterRowId: Long, limit: Int): List<VaultItemSearchData>

    /** The ids of the chunk rows [deleteChunksByContentHash] removes. */
    @Query("SELECT id FROM vault_items WHERE contentHash = :hash AND parentDocumentId IS NOT NULL")
    suspend fun chunkIdsByContentHash(hash: String): List<String>

    /** The ids of the chunk rows [deleteChunksOfDocument] removes. */
    @Query("SELECT id FROM vault_items WHERE parentDocumentId = :documentId")
    suspend fun chunkIdsOfDocument(documentId: String): List<String>

    /** The ids of the chunk rows [deleteChunksAfterPage] removes. */
    @Query("SELECT id FROM vault_items WHERE parentDocumentId = :documentId AND pageNum > :page")
    suspend fun chunkIdsAfterPage(documentId: String, page: Int): List<String>

    /** Removes the pieces of this document that are on a page after [page]. */
    @Query("DELETE FROM vault_items WHERE parentDocumentId = :documentId AND pageNum > :page")
    suspend fun deleteChunksAfterPage(documentId: String, page: Int)

    /** The index the document's next piece gets: one more than its last, 0 when it has none. */
    @Query("SELECT COALESCE(MAX(chunkIndex) + 1, 0) FROM vault_items WHERE parentDocumentId = :documentId")
    suspend fun nextChunkIndex(documentId: String): Int

    /** How many pieces of this document are stored. */
    @Query("SELECT COUNT(*) FROM vault_items WHERE parentDocumentId = :documentId")
    suspend fun countChunksOfDocument(documentId: String): Int

    /** Points every piece of a document at where its file is now. */
    @Query("UPDATE vault_items SET uri = :uri WHERE parentDocumentId = :documentId")
    suspend fun setUriOfDocumentChunks(documentId: String, uri: String)

    @Query("SELECT * FROM vault_items ORDER BY timestamp DESC")
    fun getAllItems(): Flow<List<VaultItem>>

    @Query("SELECT COUNT(*) FROM vault_items")
    suspend fun getCount(): Int

    @Query("SELECT COUNT(*) FROM vault_items")
    fun observeCount(): Flow<Int>

    /** How many pictures — screenshots and photos — are in the vault. */
    @Query("SELECT COUNT(*) FROM vault_items WHERE parentDocumentId IS NULL AND itemType IN ('screenshot', 'photo')")
    fun observePictureCount(): Flow<Int>

    @Query("SELECT EXISTS(SELECT 1 FROM vault_items WHERE pHash = :hash LIMIT 1)")
    suspend fun hashExists(hash: Long): Boolean

    @Query("SELECT * FROM vault_items WHERE pHash = :hash LIMIT 1")
    suspend fun findByPHash(hash: Long): VaultItem?

    /** The whole items with this perceptual hash: pictures that look alike at eight by eight, or the same one. */
    @Query("SELECT * FROM vault_items WHERE pHash = :hash AND parentDocumentId IS NULL")
    suspend fun picturesWithHash(hash: Long): List<VaultItem>

    // ── Deciding again what a stored picture is (PictureTypeUpkeep) ──

    /** Whole items after [afterRowId], in rowid order, with where each is kept. */
    @Query("""
        SELECT rowid AS rowId, id, uri, sourceFile, mimeType, itemType FROM vault_items
        WHERE parentDocumentId IS NULL AND rowid > :afterRowId ORDER BY rowid LIMIT :limit
    """)
    suspend fun wholeItemsForTyping(afterRowId: Long, limit: Int): List<StoredAddress>

    /** The highest row id there is now (0 for an empty vault): where a pass over the rows ends. */
    @Query("SELECT IFNULL(MAX(rowid), 0) FROM vault_items")
    suspend fun lastRowId(): Long

    @Query("UPDATE vault_items SET itemType = :type WHERE id = :id")
    suspend fun setItemType(id: String, type: ItemType)

    // ── Tagging what is stored again (AutoTagUpkeep) ──

    /** Whole items after [afterRowId], in rowid order: the next batch to tag again. */
    @Query("""
        SELECT rowid AS rowId, id, ocrText, tags, itemType, pageNum, qrPayload FROM vault_items
        WHERE parentDocumentId IS NULL AND rowid > :afterRowId ORDER BY rowid LIMIT :limit
    """)
    suspend fun wholeItemsForTagging(afterRowId: Long, limit: Int): List<TextForTagging>

    /** The pieces of one document, in their order in it. */
    @Query("""
        SELECT rowid AS rowId, id, ocrText, tags, itemType, pageNum, qrPayload FROM vault_items
        WHERE parentDocumentId = :documentId ORDER BY chunkIndex
    """)
    suspend fun piecesForTagging(documentId: String): List<TextForTagging>

    @Query("UPDATE vault_items SET tags = :tags WHERE id IN (:ids)")
    suspend fun setTags(ids: List<String>, tags: String)

    @Query("UPDATE vault_items SET ocrText = :text, tags = :tags WHERE id = :id")
    suspend fun setTextAndTags(id: String, text: String, tags: String)

    @Query("SELECT * FROM vault_items WHERE timestamp > :since ORDER BY timestamp DESC")
    suspend fun getItemsSince(since: Long): List<VaultItem>

    @Query("SELECT * FROM vault_items ORDER BY timestamp DESC, rowid ASC")
    suspend fun getAll(): List<VaultItem>

    @Query("SELECT id FROM vault_items ORDER BY timestamp DESC, rowid ASC")
    suspend fun idsInSnapshotOrder(): List<String>

    @Query("SELECT id FROM vault_items v WHERE v.timestamp BETWEEN :startMs AND :endMs AND NOT EXISTS (SELECT 1 FROM vault_metadata m WHERE m.vaultItemId = v.id AND m.type = 'DATE')")
    suspend fun undatedIdsInRange(startMs: Long, endMs: Long): List<String>

    @Query("SELECT rowId FROM facts WHERE kind = 'AMOUNT' AND valueNum BETWEEN :low AND :high UNION SELECT vaultItemId FROM vault_metadata WHERE type = 'AMOUNT' AND numericValue BETWEEN :low AND :high")
    suspend fun amountBetweenIds(low: Double, high: Double): List<String>

    @Query("SELECT * FROM vault_items WHERE id IN (:ids) ORDER BY timestamp DESC, rowid ASC")
    suspend fun getByIdsInSnapshotOrder(ids: List<String>): List<VaultItem>

    @Query("SELECT uri FROM vault_items")
    suspend fun getAllUris(): List<String>

    /**
     * The whole items that have been read to the end, oldest first: those with text, and those
     * read and found to have none. One whose reading was cut short has neither.
     */
    @Query("""
        SELECT id, uri, timestamp FROM vault_items
        WHERE parentDocumentId IS NULL AND (ocrText != '' OR lang = 'zxx')
        ORDER BY timestamp
    """)
    suspend fun itemsRead(): List<ItemRead>

    @Query("SELECT * FROM vault_items WHERE originalUri = :uri LIMIT 1")
    suspend fun findByOriginalUri(uri: String): VaultItem?

    @Query("SELECT * FROM vault_items WHERE sharedAt IS NOT NULL ORDER BY sharedAt DESC LIMIT 20")
    fun getRecentlyShared(): Flow<List<VaultItem>>

    @Query("SELECT * FROM vault_items WHERE sharedAt IS NOT NULL ORDER BY sharedAt DESC")
    fun getAllSavedItems(): Flow<List<VaultItem>>

    @Query("DELETE FROM vault_items WHERE id = :id")
    suspend fun deleteById(id: String)

    @Delete
    suspend fun delete(item: VaultItem)
}

@Dao
interface VaultDocumentDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(document: VaultDocument)

    @Query("SELECT * FROM documents WHERE id = :id")
    suspend fun getById(id: String): VaultDocument?

    @Query("SELECT * FROM documents ORDER BY addedAt DESC")
    suspend fun getAll(): List<VaultDocument>

    @Query("UPDATE documents SET pageCount = :pageCount WHERE id = :id")
    suspend fun setPageCount(id: String, pageCount: Int)

    /** The documents opened from this address. */
    @Query("SELECT * FROM documents WHERE uri = :uri")
    suspend fun getByUri(uri: String): List<VaultDocument>

    @Query("UPDATE documents SET uri = :uri WHERE id = :id")
    suspend fun setUri(id: String, uri: String)

    /** Counts the document's pieces again. */
    @Query("UPDATE documents SET chunkCount = (SELECT COUNT(*) FROM vault_items WHERE parentDocumentId = :id) WHERE id = :id")
    suspend fun refreshChunkCount(id: String)

    /** Removes the record of this document; its pieces are removed separately. */
    @Query("DELETE FROM documents WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("SELECT COUNT(*) FROM documents")
    fun observeCount(): Flow<Int>

    /** The documents added last, newest first. */
    @Query("SELECT * FROM documents ORDER BY addedAt DESC LIMIT :limit")
    fun observeNewest(limit: Int): Flow<List<VaultDocument>>

    /** Removes the record of every document with this hash; its pieces are removed separately. */
    @Query("DELETE FROM documents WHERE contentHash = :hash")
    suspend fun deleteByContentHash(hash: String)

    /** Pieces that name a document there is no record of. Always 0; asked by tests. */
    @Query("""
        SELECT COUNT(*) FROM vault_items
        WHERE parentDocumentId IS NOT NULL
          AND parentDocumentId NOT IN (SELECT id FROM documents)
    """)
    suspend fun countPiecesWithoutDocument(): Int
}

@Database(
    entities = [
        VaultItem::class,
        VaultDocument::class,
        VaultItemFts::class,
        VaultMetadata::class, 
        VaultMetadataStats::class,
        CanonicalEntityStats::class,
        CanonicalReviewQueue::class,
        IngestionSession::class,
        IngestionAttachment::class,
        com.amar.vault.indexing.DocumentImport::class,
        com.amar.vault.photos.PhotoVector::class,
        com.amar.vault.vectors.TextVector::class,
        com.amar.vault.vectors.Coverage::class,
        com.amar.vault.vectors.Fact::class,
        com.amar.vault.vectors.Alias::class,
        com.amar.vault.vectors.Open::class,
    ],
    version = 19,
    exportSchema = true
)
@TypeConverters(ItemTypeConverter::class)
abstract class VaultDatabase : RoomDatabase() {
    abstract fun vaultDao(): VaultDao
    abstract fun vaultDocumentDao(): VaultDocumentDao
    abstract fun vaultMetadataDao(): VaultMetadataDao
    abstract fun vaultMetadataStatsDao(): VaultMetadataStatsDao
    abstract fun canonicalEntityStatsDao(): CanonicalEntityStatsDao
    abstract fun canonicalReviewQueueDao(): CanonicalReviewQueueDao
    abstract fun ingestionSessionDao(): IngestionSessionDao
    abstract fun ingestionAttachmentDao(): IngestionAttachmentDao
    abstract fun documentImportDao(): com.amar.vault.indexing.DocumentImportDao
    abstract fun photoVectorDao(): com.amar.vault.photos.PhotoVectorDao
    abstract fun textVectorDao(): com.amar.vault.vectors.TextVectorDao
    abstract fun coverageDao(): com.amar.vault.vectors.CoverageDao
    abstract fun factDao(): com.amar.vault.vectors.FactDao
    abstract fun aliasDao(): com.amar.vault.vectors.AliasDao
    abstract fun openDao(): com.amar.vault.vectors.OpenDao

    companion object {
        @Volatile
        private var INSTANCE: VaultDatabase? = null
 
        private val MIGRATION_6_7 = object : androidx.room.migration.Migration(6, 7) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `local_models` (
                        `modelId` TEXT NOT NULL, 
                        `displayName` TEXT NOT NULL, 
                        `fileName` TEXT NOT NULL, 
                        `downloadUrl` TEXT NOT NULL, 
                        `sha256` TEXT NOT NULL, 
                        `sizeBytes` INTEGER NOT NULL, 
                        `requiredRamGb` REAL NOT NULL, 
                        `status` TEXT NOT NULL, 
                        `downloadProgress` INTEGER NOT NULL, 
                        `isEnabled` INTEGER NOT NULL, 
                        PRIMARY KEY(`modelId`)
                    )
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `chat_history` (
                        `messageId` TEXT NOT NULL, 
                        `sessionId` TEXT NOT NULL, 
                        `role` TEXT NOT NULL, 
                        `content` TEXT NOT NULL, 
                        `timestamp` INTEGER NOT NULL, 
                        `sourcesJson` TEXT NOT NULL, 
                        `knowledgeCardJson` TEXT, 
                        `collectionCardJson` TEXT, 
                        PRIMARY KEY(`messageId`)
                    )
                """.trimIndent())
                db.execSQL("""
                    CREATE INDEX IF NOT EXISTS `index_chat_history_sessionId_timestamp` 
                    ON `chat_history` (`sessionId`, `timestamp`)
                """.trimIndent())
            }
        }

        private val MIGRATION_7_8 = object : androidx.room.migration.Migration(7, 8) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `vault_items` ADD COLUMN `sourceApp` TEXT")
                db.execSQL("ALTER TABLE `vault_items` ADD COLUMN `sharedAt` INTEGER")
                db.execSQL("ALTER TABLE `vault_items` ADD COLUMN `originalUri` TEXT")
                db.execSQL("ALTER TABLE `vault_items` ADD COLUMN `title` TEXT")
                db.execSQL("ALTER TABLE `vault_items` ADD COLUMN `mimeType` TEXT")
            }
        }
 
        private val MIGRATION_8_9 = object : androidx.room.migration.Migration(8, 9) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `stash_items` (
                        `id` TEXT NOT NULL,
                        `vaultItemId` TEXT NOT NULL,
                        `vaultType` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `savedAt` INTEGER NOT NULL,
                        `sourceApp` TEXT NOT NULL,
                        `isFavorite` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`vaultItemId`) REFERENCES `vault_items`(`id`) ON UPDATE CASCADE ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_stash_items_vaultItemId` ON `stash_items` (`vaultItemId`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_stash_items_vaultItemId_vaultType_category` ON `stash_items` (`vaultItemId`, `vaultType`, `category`)")
            }
        }

        private val MIGRATION_9_10 = object : androidx.room.migration.Migration(9, 10) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `ingestion_sessions` (
                        `id` TEXT NOT NULL,
                        `sourceType` TEXT NOT NULL,
                        `action` TEXT NOT NULL,
                        `type` TEXT,
                        `sourcePackage` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `status` TEXT NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `ingestion_attachments` (
                        `id` TEXT NOT NULL,
                        `sessionId` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `errorCode` TEXT NOT NULL,
                        `attachmentType` TEXT NOT NULL,
                        `originalUri` TEXT,
                        `localPath` TEXT,
                        `mimeType` TEXT NOT NULL,
                        `filename` TEXT,
                        `contentHash` TEXT,
                        `width` INTEGER,
                        `height` INTEGER,
                        `duration` INTEGER,
                        `fileSize` INTEGER,
                        `pageCount` INTEGER,
                        `domain` TEXT,
                        `artist` TEXT,
                        `album` TEXT,
                        `latitude` REAL,
                        `longitude` REAL,
                        `thumbnailPath` TEXT,
                        `previewTitle` TEXT,
                        `rawExtrasJson` TEXT,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`sessionId`) REFERENCES `ingestion_sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_ingestion_attachments_sessionId` ON `ingestion_attachments` (`sessionId`)")
                db.execSQL("ALTER TABLE `stash_items` ADD COLUMN `sessionId` TEXT DEFAULT NULL")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_stash_items_sessionId` ON `stash_items` (`sessionId`)")
            }
        }

        private val MIGRATION_10_11 = object : androidx.room.migration.Migration(10, 11) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `stash_items` ADD COLUMN `userNote` TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE `stash_items` ADD COLUMN `thumbnailPath` TEXT DEFAULT NULL")
            }
        }

        /**
         * Sprint 3B, Task 2 — explicit chunk → parent ownership columns.
         *
         * The backfill below is the one sanctioned, final use of the historical
         * "${parentId}_chunk${index}" id convention: it converts the implicit
         * relationship into explicit columns at upgrade time. All code reads the
         * columns from here on. Rows without the marker (images, screenshots,
         * shared links) are standalone roots: parentDocumentId stays NULL,
         * chunkIndex 0, totalChunks 1 (the column defaults).
         */
        private val MIGRATION_11_12 = object : androidx.room.migration.Migration(11, 12) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `vault_items` ADD COLUMN `parentDocumentId` TEXT")
                db.execSQL("ALTER TABLE `vault_items` ADD COLUMN `chunkIndex` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `vault_items` ADD COLUMN `totalChunks` INTEGER NOT NULL DEFAULT 1")
                db.execSQL("""
                    UPDATE `vault_items` SET
                        `parentDocumentId` = substr(`id`, 1, instr(`id`, '_chunk') - 1),
                        `chunkIndex` = CAST(substr(`id`, instr(`id`, '_chunk') + 6) AS INTEGER)
                    WHERE instr(`id`, '_chunk') > 0
                """.trimIndent())
                db.execSQL("""
                    UPDATE `vault_items` SET `totalChunks` = (
                        SELECT COUNT(*) FROM `vault_items` v2
                        WHERE v2.`parentDocumentId` = `vault_items`.`parentDocumentId`
                    )
                    WHERE `parentDocumentId` IS NOT NULL
                """.trimIndent())
            }
        }

        /**
         * Sprint P1 — index on vault_items.contentHash. Name must match what Room
         * derives from the @Entity indices declaration (index_vault_items_contentHash)
         * or schema validation fails on open.
         */
        private val MIGRATION_12_13 = object : androidx.room.migration.Migration(12, 13) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_vault_items_contentHash` ON `vault_items` (`contentHash`)")
            }
        }

        /**
         * Version 15 adds the list of files the vault was asked to read
         * ([com.amar.vault.indexing.DocumentImport]). A new table and nothing else: no stored
         * row is touched.
         */
        internal val MIGRATION_14_15 = object : androidx.room.migration.Migration(14, 15) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `document_imports` (`id` TEXT NOT NULL, `uri` TEXT NOT NULL, " +
                        "`name` TEXT NOT NULL, `mimeType` TEXT NOT NULL, `origin` TEXT NOT NULL, `state` TEXT NOT NULL, " +
                        "`fingerprint` TEXT, `pagesDone` INTEGER NOT NULL, `pageCount` INTEGER, `pieces` INTEGER NOT NULL, " +
                        "`attempts` INTEGER NOT NULL, `pagesSkipped` INTEGER NOT NULL, `failure` TEXT, `failureDetail` TEXT, `addedAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_document_imports_state` ON `document_imports` (`state`)")
            }
        }

        /**
         * Version 16 adds what each picture looks like ([com.amar.vault.photos.PhotoVector]) for
         * searching photos by what is in them. A new table and nothing else: no stored row is
         * touched, and a build without photo search simply leaves the table empty.
         */
        internal val MIGRATION_15_16 = object : androidx.room.migration.Migration(15, 16) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `photo_vectors` (`itemId` TEXT NOT NULL, `model` TEXT NOT NULL, " +
                        "`pHash` INTEGER NOT NULL, `vector` BLOB NOT NULL, `scale` REAL NOT NULL, `madeAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`itemId`, `model`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_photo_vectors_model` ON `photo_vectors` (`model`)")
            }
        }

        /**
         * Version 17 drops the Saved screen's table: its folders, notes and favourites go with it.
         * The items themselves are rows of `vault_items`, which this step does not touch, so
         * everything that was saved can still be searched and opened.
         */
        internal val MIGRATION_16_17 = object : androidx.room.migration.Migration(16, 17) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS `stash_items`")
            }
        }

        internal val MIGRATION_17_18 = object : androidx.room.migration.Migration(17, 18) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS `chat_history`")
                db.execSQL("DROP TABLE IF EXISTS `local_models`")
            }
        }

        internal val MIGRATION_18_19 = object : androidx.room.migration.Migration(18, 19) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `text_vectors` (`rowId` TEXT NOT NULL, `model` TEXT NOT NULL, `part` INTEGER NOT NULL, " +
                        "`textHash` TEXT NOT NULL, `vector` BLOB NOT NULL, `scale` REAL NOT NULL, `madeAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`rowId`, `model`, `part`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_text_vectors_model` ON `text_vectors` (`model`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `coverage` (`itemId` TEXT NOT NULL, `tier` INTEGER NOT NULL, `rowsTotal` INTEGER NOT NULL, " +
                        "`rowsWithVector` INTEGER NOT NULL, `model` TEXT, `priority` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`itemId`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `facts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `itemId` TEXT NOT NULL, " +
                        "`rowId` TEXT NOT NULL, `kind` TEXT NOT NULL, `valueText` TEXT NOT NULL, `valueNum` REAL, `valueDate` INTEGER, " +
                        "`spanStart` INTEGER NOT NULL, `spanEnd` INTEGER NOT NULL, `trust` REAL NOT NULL, `ruleVersion` INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_facts_kind_num` ON `facts` (`kind`, `valueNum`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_facts_kind_date` ON `facts` (`kind`, `valueDate`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_facts_kind_text` ON `facts` (`kind`, `valueText`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_facts_item` ON `facts` (`itemId`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `aliases` (`term` TEXT NOT NULL, `standsFor` TEXT NOT NULL, `weight` REAL NOT NULL, " +
                        "`learnedAt` INTEGER NOT NULL, PRIMARY KEY(`term`, `standsFor`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `opens` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `queryNorm` TEXT NOT NULL, " +
                        "`itemId` TEXT NOT NULL, `verdict` TEXT NOT NULL, `at` INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_opens_queryNorm` ON `opens` (`queryNorm`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_opens_itemId` ON `opens` (`itemId`)")
                db.execSQL(
                    "INSERT INTO `facts` (`itemId`, `rowId`, `kind`, `valueText`, `valueNum`, `valueDate`, `spanStart`, `spanEnd`, `trust`, `ruleVersion`) " +
                        "SELECT COALESCE(v.`parentDocumentId`, v.`id`), m.`vaultItemId`, CASE " +
                        "WHEN m.`type` = 'AMOUNT' THEN 'AMOUNT' WHEN m.`type` = 'DATE' THEN 'DATE' " +
                        "WHEN m.`type` IN ('ORGANIZATION', 'PAYMENT_APP', 'SOURCE_APP') THEN 'PARTY' " +
                        "WHEN m.`type` IN ('DOCUMENT_TYPE', 'DOCUMENT_CLASS', 'CATEGORY') THEN 'DOC_KIND' " +
                        "WHEN m.`type` = 'PHONE' THEN 'PHONE' ELSE 'ID_NUMBER' END, " +
                        "m.`value`, m.`numericValue`, m.`timestampValue`, -1, -1, m.`confidence`, 0 " +
                        "FROM `vault_metadata` m JOIN `vault_items` v ON v.`id` = m.`vaultItemId` " +
                        "WHERE m.`type` IN ('AMOUNT', 'DATE', 'ORGANIZATION', 'PAYMENT_APP', 'SOURCE_APP', 'DOCUMENT_TYPE', " +
                        "'DOCUMENT_CLASS', 'CATEGORY', 'PHONE', 'PNR', 'INVOICE_NUMBER', 'TRANSACTION_ID', 'UPI_ID', 'ACCOUNT_NUMBER')"
                )
                for (table in DROPPED_IN_19) db.execSQL("DROP TABLE IF EXISTS `" + table + "`")
            }
        }

        internal val DROPPED_IN_19 = listOf(
            "event_snapshot", "timeline_snapshot", "timeline_entry_snapshot", "reasoning_snapshot",
            "agent_memory_snapshot", "agent_action_snapshot", "vault_relationship",
        )

        /**
         * Every step from version 6 to the current one, in order. [context] is where the step to
         * version 14 leaves its account of what it changed ([MigrationReport]); a test that only
         * wants the steps passes none.
         */
        internal fun migrations(context: Context? = null): Array<androidx.room.migration.Migration> = arrayOf(
            MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11,
            MIGRATION_11_12, MIGRATION_12_13,
            Migration13To14 { report -> context?.let { MigrationReport.save(it, report) } },
            MIGRATION_14_15,
            MIGRATION_15_16,
            MIGRATION_16_17,
            MIGRATION_17_18,
            MIGRATION_18_19,
        )

        fun get(context: Context): VaultDatabase {
            return INSTANCE ?: synchronized(this) {
                Room.databaseBuilder(
                    context.applicationContext,
                    VaultDatabase::class.java,
                    "vault.db"
                )
                    .addMigrations(*migrations(context.applicationContext))
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
