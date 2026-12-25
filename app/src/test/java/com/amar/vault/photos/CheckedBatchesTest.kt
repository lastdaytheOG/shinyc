package com.amar.vault.photos

import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckedBatchesTest {
    private val gate = CheckedBatches()
    private var singles = 0
    private fun row(i: Int) = floatArrayOf(1f, i.toFloat())
    private fun single(i: Int) = row(i).also { singles++ }

    @Test fun evenOneBitRejectsTheShapeForThisSessionOnly() {
        val result = gate.run(2, 17, ::single) {
            List(2, ::row).also { it[1][0] = Float.fromBits(1f.toBits() + 1) }
        }
        assertTrue(result[1].contentEquals(row(1)))
        gate.run(2, 17, ::single) { error("must not retry") }
        assertEquals(4, singles)
        assertEquals(1, gate.rejectedShapes)
        repeat(2) { gate.run(2, 18, ::single) { List(2, ::row) } }
        assertEquals(6, singles)
        assertEquals(2, gate.batchedRows)
        gate.run(4, 18, ::single) { List(4, ::row) }
        assertEquals(10, singles)
    }

    @Test fun unsupportedAndMalformedResultsFallBackIncludingAfterCalibration() {
        gate.run(1, 13, ::single) { throw AssertionError() }
        gate.run(2, 14, ::single) { throw IllegalArgumentException() }
        gate.run(2, 15, ::single) { listOf(row(0)) }
        gate.run(2, 16, ::single) { List(2, ::row) }
        gate.run(2, 16, ::single) { List(2) { floatArrayOf(1f) } }
        gate.run(2, 17, ::single) { List(2, ::row) }
        gate.run(2, 17, ::single) { List(2) { floatArrayOf(Float.NaN, 2f) } }
        assertEquals(13, singles)
        assertEquals(4, gate.rejectedShapes)
        assertEquals(0, gate.batchedRows)
    }

    @Test(expected = CancellationException::class)
    fun cancellationPropagates() {
        gate.run(2, 17, ::single) { throw CancellationException() }
    }
}
