package com.amar.vault.vectors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PendingVectorWorkTest {
    @Test
    fun coalescesABurstButDoesNotLoseWritesAfterTheWorkerStarts() {
        val signals = PendingVectorWork()
        val batch = List(10500) { signals.reserve() }.filterNotNull()
        assertEquals(1, batch.size)
        signals.release(batch.single())
        val successor = checkNotNull(signals.reserve())
        signals.release(batch.single())
        assertNull(signals.reserve())
        signals.release(successor)
        assertNotNull(signals.reserve())
    }
}
