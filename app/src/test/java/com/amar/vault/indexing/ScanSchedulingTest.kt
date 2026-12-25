package com.amar.vault.indexing

import android.graphics.Rect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class ScanSchedulingTest {

    @Test
    fun theFollowUpRunsOnceWhenTheLastOfTwoScansEnds() = runBlocking {
        var followUps = 0
        val first = CompletableDeferred<Unit>()
        val one = async { ScanNow.during({ followUps++ }) { first.await() } }
        while (!ScanNow.active) kotlinx.coroutines.yield()
        ScanNow.during({ followUps++ }) { assertTrue(ScanNow.active) }
        assertEquals(0, followUps)
        assertTrue(ScanNow.active)
        first.complete(Unit)
        one.await()
        assertEquals(1, followUps)
        assertFalse(ScanNow.active)
    }

    @Test
    fun aScanThatFailsStillLeavesTheFlagDownAndFollowsUp() = runBlocking {
        var followUps = 0
        val thrown = runCatching { ScanNow.during<Unit>({ followUps++ }) { error("stopped") } }
        assertTrue(thrown.isFailure)
        assertFalse(ScanNow.active)
        assertEquals(1, followUps)
    }

    @Test
    fun aPackedReadComesBackTheSameToTheLastBit() {
        val r = Random(7)
        val letters = "abcXYZ 0189.,₹कखगड़ि\uD83D\uDE00\uD83D\n\t"
        fun words(n: Int) = String(CharArray(n) { letters[r.nextInt(letters.length)] })
        fun box() = if (r.nextInt(5) == 0) null else Rect(r.nextInt(-9, 9000), r.nextInt(-9, 40000), r.nextInt(9000), r.nextInt(40000))
        repeat(200) { round ->
            val blocks = List(r.nextInt(12)) {
                val lines = List(r.nextInt(8)) { FoundLine(words(r.nextInt(60)), r.nextFloat(), box(), if (r.nextBoolean()) Float.NaN else r.nextFloat()) }
                FoundBlock(if (r.nextBoolean()) lines.joinToString("\n") { it.text } else words(r.nextInt(80)), box(), lines)
            }
            val found = FoundText(if (round % 2 == 0) blocks.joinToString("\n") { it.text } else words(r.nextInt(300)), blocks)
            same(found, PackedFound.unpack(PackedFound.pack(found)))
        }
    }

    private fun same(a: FoundText, b: FoundText) {
        assertEquals(a.text, b.text)
        assertEquals(a.blocks.size, b.blocks.size)
        for ((x, y) in a.blocks.zip(b.blocks)) {
            assertEquals(x.text, y.text)
            assertEquals(x.box, y.box)
            assertEquals(x.lines.size, y.lines.size)
            for ((m, n) in x.lines.zip(y.lines)) {
                assertEquals(m.text, n.text)
                if (m.box == null) assertNull(n.box) else assertEquals(m.box, n.box)
                assertEquals(m.confidence.toRawBits(), n.confidence.toRawBits())
                assertEquals(m.weakest.toRawBits(), n.weakest.toRawBits())
            }
        }
    }
}
