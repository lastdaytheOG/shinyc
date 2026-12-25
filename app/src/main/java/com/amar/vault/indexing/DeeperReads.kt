package com.amar.vault.indexing

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class DeeperReads(private val file: File) {

    private val ids = LinkedHashSet<String>()
    private var loaded = false
    private var changes = 0

    @Synchronized
    fun mark(id: String, deeper: Boolean): Boolean {
        load()
        val wasEmpty = ids.isEmpty()
        if (deeper == ids.contains(id)) return false
        require(id.isNotBlank() && '\n' !in id && '\r' !in id && '\t' !in id)
        // A leading newline separates a legacy snapshot (or an interrupted append).
        // The trailing tab commits the record, including a removal, before changing RAM.
        file.parentFile?.mkdirs()
        file.appendText("\n\t${if (deeper) '+' else '-'}$id\t")
        if (deeper) ids.add(id) else ids.remove(id)
        changes++
        if (ids.isEmpty() || changes >= maxOf(256, ids.size * 2)) compact()
        return deeper && wasEmpty
    }

    @Synchronized
    fun waiting(): List<String> {
        load()
        return ids.toList()
    }

    @Synchronized
    fun size(): Int {
        load()
        return ids.size
    }

    private fun load() {
        if (loaded) return
        if (file.exists()) file.forEachLine { line ->
            if (!line.startsWith('\t')) {
                // Older installations store one id per line.
                line.trim().takeIf { it.isNotEmpty() }?.let(ids::add)
            } else if (line.length >= 4 && line.endsWith('\t')) {
                val id = line.substring(2, line.lastIndex)
                when (line[1]) {
                    '+' -> ids.add(id)
                    '-' -> ids.remove(id)
                }
                changes++
            }
        }
        loaded = true
    }

    private fun compact() {
        val next = File(file.path + ".next")
        try {
            next.bufferedWriter().use { out -> ids.forEach { out.appendLine(it) } }
            // Never delete the working log if snapshot replacement fails.
            Files.move(next.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            changes = 0
        } catch (_: java.io.IOException) {
            // The append already succeeded. Keep replaying the old log.
        }
    }

    companion object {
        @Volatile
        private var instance: DeeperReads? = null

        @Volatile
        private var checks: DeeperReads? = null

        fun get(context: Context): DeeperReads = instance ?: synchronized(this) {
            instance ?: DeeperReads(File(context.applicationContext.filesDir, "deeper-reads.txt")).also { instance = it }
        }

        fun hindiChecks(context: Context): DeeperReads = checks ?: synchronized(this) {
            checks ?: DeeperReads(File(context.applicationContext.filesDir, "hindi-checks.txt")).also { checks = it }
        }
    }
}
