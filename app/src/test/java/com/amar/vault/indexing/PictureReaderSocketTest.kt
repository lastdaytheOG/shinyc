package com.amar.vault.indexing

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class PictureReaderSocketTest {

    private class ScriptedReader(private val answer: FoundText) : PictureReader {
        var reads = 0
        override suspend fun read(picture: Bitmap): FoundText {
            reads++
            return answer
        }
    }

    private fun line(text: String, top: Int, left: Int = 40, confidence: Float = 0.96f): FoundLine =
        FoundLine(text, confidence, Rect(left, top, left + text.length * 22, top + 44))

    private fun block(vararg lines: FoundLine): FoundBlock {
        val boxes = lines.map { it.box!! }
        val box = Rect(boxes.minOf { it.left }, boxes.minOf { it.top }, boxes.maxOf { it.right }, boxes.maxOf { it.bottom })
        return FoundBlock(lines.joinToString("\n") { it.text }, box, lines.toList())
    }

    private fun found(vararg blocks: FoundBlock): FoundText =
        FoundText(blocks.joinToString("\n") { it.text }, blocks.toList())

    private val nothing = FoundText("", emptyList())

    private fun picture(): Bitmap = Bitmap.createBitmap(1080, 1400, Bitmap.Config.ARGB_8888)

    private fun extractor(english: PictureReader, hindi: PictureReader) =
        ImageContentExtractor(ApplicationProvider.getApplicationContext(), english, hindi)

    @Test
    fun deferredReadUsesOnlyMatchingPixelsAndKeepsEveryExtraPass() = runBlocking {
        val answer = found(block(line("Invoice number 345678", 100, confidence = 0.45f)))
        val hindiAnswer = found(block(line("भुगतान १२३४", 300)))
        val english = ScriptedReader(answer)
        val hindi = ScriptedReader(hindiAnswer)
        val reader = extractor(english, hindi)
        val screen = picture().apply { eraseColor(android.graphics.Color.WHITE) }
        val full = reader.extract(screen).ocrText
        val fullEn = english.reads
        val fullHi = hindi.reads
        assertTrue(reader.extract(screen, "a", quick = true).deeper)
        val resumed = reader.extract(screen, "a", resumeDeferred = true)
        assertEquals(full, resumed.ocrText)
        assertEquals(fullEn * 2, english.reads)
        assertEquals(fullHi * 2, hindi.reads)
        assertTrue(reader.extract(screen, "a", quick = true).deeper)
        screen.setPixel(screen.width - 1, screen.height - 1, android.graphics.Color.BLACK)
        reader.extract(screen, "a", resumeDeferred = true)
        assertEquals(fullEn * 3 + 1, english.reads)
        assertEquals(fullHi * 3 + 1, hindi.reads)
    }

    @Test
    fun aDeferredHindiPassStillRunsAndManualRereadsNeverUseTheCache() = runBlocking {
        val english = ScriptedReader(found(block(line("Paid 4981", 100))))
        val hindi = ScriptedReader(found(block(line("शुल्क जमा १२३", 300))))
        val reader = extractor(english, hindi)
        val screen = picture().apply { eraseColor(android.graphics.Color.WHITE) }
        reader.extract(screen, "a", quick = true, hindi = false)
        assertEquals(0, hindi.reads)
        val result = reader.extract(screen, "a", resumeDeferred = true)
        assertTrue(hindi.reads > 0)
        reader.extract(screen, "a", quick = true)
        val before = english.reads
        assertEquals(result.ocrText, reader.extract(screen, "a").ocrText)
        assertTrue(english.reads > before)
    }

    @Test
    fun onlyAnOpaqueMatchingScreenCanResumeAndOnlyOnce() {
        val cache = PendingScreenReads()
        val raw = PendingScreenReads.Raw(found(block(line("Monthly statement", 100))), nothing)
        val opaque = Bitmap.createBitmap(20, 30, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.WHITE) }
        cache.remember("first", opaque, raw)
        assertEquals(null, cache.take("second", opaque))
        val back = checkNotNull(cache.take("first", opaque))
        assertEquals(raw.english.text, back.english.text)
        assertEquals(raw.english.blocks.single().lines.single().confidence, back.english.blocks.single().lines.single().confidence)
        assertEquals(raw.hindi?.text, back.hindi?.text)
        assertEquals(null, cache.take("first", opaque))
        opaque.setPixel(10, 10, android.graphics.Color.TRANSPARENT)
        cache.remember("alpha", opaque, raw)
        assertEquals(null, cache.take("alpha", opaque))
    }

    @Test
    fun aSureScreenIsStoredFromOneReadByEachReaderInTheOrderItIsReadOnTheScreen() = runBlocking {
        val english = ScriptedReader(
            found(
                block(line("Opens again on the next working day", 900)),
                block(line("Monthly statement", 100)),
                block(line("The balance is carried forward", 400), line("and paid within seven days", 460)),
            )
        )
        val hindi = ScriptedReader(nothing)

        val stored = extractor(english, hindi).extract(picture()).ocrText

        assertEquals(
            listOf(
                "Monthly statement",
                "The balance is carried forward",
                "and paid within seven days",
                "Opens again on the next working day",
            ),
            stored.lines(),
        )
        assertEquals(1, english.reads)
        assertEquals(1, hindi.reads)
    }

    @Test
    fun blocksOnOneRowAreStoredLeftToRight() = runBlocking {
        val english = ScriptedReader(
            found(
                block(line("Articles", 260, left = 780)),
                block(line("Images", 260, left = 60)),
                block(line("Videos", 260, left = 420)),
                block(line("Everything saved this month is listed below", 400)),
            )
        )

        val stored = extractor(english, ScriptedReader(nothing)).extract(picture()).ocrText

        assertEquals(listOf("Images", "Videos", "Articles", "Everything saved this month is listed below"), stored.lines())
    }

    @Test
    fun aPhotoIsReadOnceByEachReaderHoweverUnsureTheLines() = runBlocking {
        val english = ScriptedReader(found(block(line("Platform nine", 300, confidence = 0.31f))))
        val hindi = ScriptedReader(nothing)

        val stored = extractor(english, hindi).extract(picture(), photo = true).ocrText

        assertEquals("Platform nine", stored)
        assertEquals(1, english.reads)
        assertEquals(1, hindi.reads)
    }

    @Test
    fun anUnsureLineSendsTheScreenToBeReadAgainAndItsWordsAreKept() = runBlocking {
        val english = ScriptedReader(
            found(
                block(line("Monthly statement for the whole of the year", 100)),
                block(line("Balance carried forward", 400, confidence = 0.42f)),
                block(line("Paid within seven working days of the notice", 700)),
            )
        )
        val hindi = ScriptedReader(nothing)

        val stored = extractor(english, hindi).extract(picture()).ocrText

        assertTrue(stored, "Balance carried forward" in stored.lines())
        assertTrue(stored, "Monthly statement for the whole of the year" in stored.lines())
        assertTrue("read again: ${english.reads}", english.reads > 1)
        assertTrue("read again: ${hindi.reads}", hindi.reads > 1)
    }

    @Test
    fun aQuickReadStoresWhatTheFirstTwoReadsSawAndPutsTheRestOff() = runBlocking {
        val english = ScriptedReader(
            found(
                block(line("Monthly statement for the whole of the year", 100)),
                block(line("Balance carried forward", 400, confidence = 0.42f)),
                block(line("Paid within seven working days of the notice", 700)),
            )
        )
        val hindi = ScriptedReader(nothing)

        val content = extractor(english, hindi).extract(picture(), quick = true)

        assertTrue(content.deeper)
        assertEquals(1, english.reads)
        assertEquals(1, hindi.reads)
        assertTrue(content.ocrText, "Balance carried forward" in content.ocrText.lines())
        assertTrue(content.ocrText, "Paid within seven working days of the notice" in content.ocrText.lines())
    }

    @Test
    fun aQuickReadOfASureScreenLeavesNothingForLater() = runBlocking {
        val english = ScriptedReader(
            found(
                block(line("Monthly statement for the whole of the year", 100)),
                block(line("Paid within seven working days of the notice", 700)),
            )
        )

        val content = extractor(english, ScriptedReader(nothing)).extract(picture(), quick = true)

        assertFalse(content.deeper)
    }

    @Test
    fun aQuickReadWithoutHindiLeavesTheHindiReaderForLater() = runBlocking {
        val english = ScriptedReader(
            found(
                block(line("Monthly statement for the whole of the year", 100)),
                block(line("Paid within seven working days of the notice", 700)),
            )
        )
        val hindi = ScriptedReader(found(block(line("आज का मौसम साफ है", 900))))

        val content = extractor(english, hindi).extract(picture(), quick = true, hindi = false)

        assertEquals(0, hindi.reads)
        assertEquals(1, english.reads)
        assertTrue(content.hindiPutOff)
        assertFalse(content.deeper)
        assertEquals(null, content.hindiSeen)
        assertEquals(listOf("Monthly statement for the whole of the year", "Paid within seven working days of the notice"), content.ocrText.lines())
    }

    @Test
    fun anUnsureScreenReadWithoutHindiWaitsForTheFullReadInstead() = runBlocking {
        val english = ScriptedReader(
            found(
                block(line("Monthly statement for the whole of the year", 100)),
                block(line("Balance carried forward", 400, confidence = 0.42f)),
            )
        )
        val hindi = ScriptedReader(nothing)

        val content = extractor(english, hindi).extract(picture(), quick = true, hindi = false)

        assertEquals(0, hindi.reads)
        assertTrue(content.deeper)
        assertFalse(content.hindiPutOff)
    }

    @Test
    fun aQuickReadWithHindiSaysWhetherItSawSomeSurely() = runBlocking {
        val english = ScriptedReader(found(block(line("Monthly statement for the whole of the year", 100))))

        val seen = extractor(
            english,
            ScriptedReader(found(block(line("Monthly statement for the whole of the year", 100)), block(line("आज का मौसम साफ है", 900)))),
        ).extract(picture(), quick = true)
        val unsure = extractor(english, ScriptedReader(found(block(line("आज का मौसम", 900, confidence = 0.5f))))).extract(picture(), quick = true)
        val none = extractor(english, ScriptedReader(nothing)).extract(picture(), quick = true)

        assertEquals(true, seen.hindiSeen)
        assertEquals(false, unsure.hindiSeen)
        assertEquals(false, none.hindiSeen)
        assertTrue(seen.ocrText, "आज का मौसम साफ है" in seen.ocrText.lines())
        assertFalse(seen.hindiPutOff || unsure.hindiPutOff || none.hindiPutOff)
    }

    @Test
    fun aFullReadAlwaysReadsHindi() = runBlocking {
        val english = ScriptedReader(found(block(line("Monthly statement for the whole of the year", 100))))
        val hindi = ScriptedReader(nothing)

        val content = extractor(english, hindi).extract(picture(), hindi = false)

        assertTrue(hindi.reads > 0)
        assertFalse(content.hindiPutOff)
    }

    @Test
    fun sureHindiIsThreeLettersInARowOnALineReadSurely() {
        assertTrue(ImageContentExtractor.showsHindi(found(block(line("खाता", 100)))))
        assertFalse(ImageContentExtractor.showsHindi(found(block(line("खाता", 100, confidence = 0.6f)))))
        assertFalse(ImageContentExtractor.showsHindi(found(block(line("मं Settings", 100)))))
        assertFalse(ImageContentExtractor.showsHindi(nothing))
    }

    @Test
    fun aFullReadNeverPutsAnythingOff() = runBlocking {
        val english = ScriptedReader(
            found(
                block(line("Monthly statement for the whole of the year", 100)),
                block(line("Balance carried forward", 400, confidence = 0.42f)),
            )
        )

        val content = extractor(english, ScriptedReader(nothing)).extract(picture())

        assertFalse(content.deeper)
        assertTrue("read again: ${english.reads}", english.reads > 1)
    }

    @Test
    fun aBlockWithoutAPlaceLeavesTheTextAsTheReaderGaveIt() = runBlocking {
        val lines = listOf(
            FoundLine("Opens again on the next working day", 0.96f, null),
            FoundLine("Monthly statement for the whole year", 0.96f, null),
        )
        val english = ScriptedReader(
            FoundText(lines.joinToString("\n") { it.text }, lines.map { FoundBlock(it.text, null, listOf(it)) })
        )

        val stored = extractor(english, ScriptedReader(nothing)).extract(picture()).ocrText

        assertEquals(lines.map { it.text }, stored.lines())
    }
}
