package com.amar.vault.photos

import java.util.concurrent.CancellationException

/**
 * Calibration is local to one model session, token width and batch size. A different
 * execution provider can pick different kernels at the same tensor shape. Never apply
 * an approval from another runtime, or compare rounded cosine scores.
 */
internal class CheckedBatches {
    // Value is the verified dimension, or zero for a rejected shape.
    private val dimensions = HashMap<Pair<Int, Int>, Int>()
    var batchedRows = 0
        private set
    var rejectedShapes = 0
        private set

    @Synchronized
    fun run(
        size: Int,
        width: Int,
        single: (Int) -> FloatArray,
        together: () -> List<FloatArray>,
    ): List<FloatArray> {
        fun reference() = List(size, single)
        val key = size to width
        val dimension = dimensions[key]
        if (size == 1 || dimension == 0) return reference()
        val result = try {
            together()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        if (result == null || result.size != size ||
            result.any { row -> row.isEmpty() || (dimension != null && dimension != row.size) || row.any { !it.isFinite() } }) {
            dimensions[key] = 0
            rejectedShapes++
            return reference()
        }
        if (dimension == null) {
            val expected = reference()
            val identical = expected.indices.all { expected[it].contentEquals(result[it]) }
            dimensions[key] = if (identical) expected.first().size else 0
            if (!identical) rejectedShapes++
            return expected
        }
        batchedRows += size
        return result
    }
}
