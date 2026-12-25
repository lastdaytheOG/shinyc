package com.amar.vault.photos

import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class IndependentBatchesTest {
    @Test fun processesEachTensorOnceAndRestoresOrderWhenSecondEngineFinishesFirst() {
        val done = CountDownLatch(1)
        val calls = java.util.concurrent.ConcurrentLinkedQueue<Int>()
        val inputs = (0..13).toList()
        IndependentBatches().use { engines ->
            val result = engines.run(inputs, { i ->
                assertTrue(done.await(5, TimeUnit.SECONDS))
                calls.add(i)
                i * 10
            }, { i ->
                calls.add(i)
                if (i == inputs.last()) done.countDown()
                i * 10
            })
            assertEquals(inputs.map { it * 10 }, result)
            assertEquals(inputs, calls.sorted())
            assertEquals(listOf(7), engines.run(listOf(7), { it }, { error("unexpected secondary") }))
        }
    }

    @Test fun failureJoinsBothEnginesBeforeReturningToTheSessionOwner() {
        val finished = AtomicBoolean()
        IndependentBatches().use { engines ->
            try {
                engines.run(listOf(1, 2), { error("primary") }, { finished.set(true); it })
                fail("exception lost")
            } catch (e: IllegalStateException) {
                assertEquals("primary", e.message)
                assertTrue(finished.get())
            }
        }
    }

    @Test(expected = CancellationException::class)
    fun propagatesSecondaryCancellation() {
        IndependentBatches().use { engines ->
            engines.run(listOf(1, 2), { it }, { throw CancellationException() })
        }
    }
}
