package com.amar.vault.photos

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * One caller and one temporary worker, each with its own ONNX session.
 * Assign whole tensors on demand. Never split the reductions inside a vector.
 * Only the caller publishes results, in the order of the original tensors.
 */
internal class IndependentBatches : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "VaultPassages") }

    fun <T : Any, R : Any> run(groups: List<T>, primary: (T) -> R, secondary: (T) -> R): List<R> {
        if (groups.size < 2) return groups.map(primary)
        val next = AtomicInteger(2)
        val results = MutableList<R?>(groups.size) { null }
        fun drain(first: Int, process: (T) -> R) {
            var i = first
            while (i < groups.size) {
                results[i] = process(groups[i])
                i = next.getAndIncrement()
            }
        }
        val other = CompletableFuture.runAsync({ drain(1, secondary) }, worker)
        try {
            drain(0, primary)
        } finally {
            // join also on failure. The caller holds the session read lock and
            // the model must stay open until both native calls have returned.
            try {
                other.join()
            } catch (e: CompletionException) {
                throw e.cause ?: e
            }
        }
        return results.map { checkNotNull(it) }
    }

    override fun close() = worker.shutdown()
}
