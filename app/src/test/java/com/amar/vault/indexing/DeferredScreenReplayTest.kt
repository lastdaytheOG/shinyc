package com.amar.vault.indexing

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Replay recorded ML Kit responses through the two real paths without logging private OCR. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class DeferredScreenReplayTest {
    private class Recorded(val original: Bitmap) : PictureReader {
        lateinit var raw: FoundText
        var later = emptyList<FoundText>()
        var rawCalls = 0
        var followUps = 0
        override suspend fun read(picture: Bitmap): FoundText {
            if (picture === original) {
                rawCalls++
                return raw
            }
            return later[followUps++]
        }
    }

    @Test
    fun compareResumedAndFreshOcr() = runBlocking {
        val files = System.getenv("VAULT_OCR_RECORDS")
        assumeTrue("Needs PictureOcrMeasureDeviceTest JSONL recordings", !files.isNullOrBlank())
        val screen = Bitmap.createBitmap(96, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val en = Recorded(screen)
        val hi = Recorded(screen)
        val extractor = ImageContentExtractor(ApplicationProvider.getApplicationContext(), en, hi)
        var screens = 0
        var deferred = 0
        var avoided = 0
        for (path in files!!.split(File.pathSeparator)) {
            for (line in File(path).readLines().filter { it.isNotBlank() }) {
                val reads = JSONObject(line).getJSONArray("reads")
                val byName = (0 until reads.length()).map { reads.getJSONObject(it) }.associateBy { it.getString("read") }
                fun response(key: String): FoundText {
                    val record = byName.getValue(key)
                    val text = record.getString("text")
                    val lines = record.optJSONArray("lines")
                    val found = (0 until (lines?.length() ?: 0)).map {
                        val word = lines!!.getJSONObject(it)
                        FoundLine(word.getString("text"), word.getDouble("confidence").toFloat(), null)
                    }
                    return FoundText(text, listOf(FoundBlock(text, null, found)))
                }
                en.raw = response("EN_RAW")
                hi.raw = response("HI_RAW")
                hi.later = listOf(response("HI_GRAY"))
                en.later = buildList {
                    if (ImageContentExtractor.saysHindi(hi.raw.text) ||
                        ImageContentExtractor.saysHindi(hi.later.first().text)) add(response("EN_GRAY"))
                    add(response("EN_INVERT"))
                    add(response("EN_UPSCALE"))
                }
                screens++
                val id = "screen-$screens"
                screen.setPixel(0, 0, Color.BLACK or screens)
                val first = extractor.extract(screen, id, quick = true)
                if (!first.deeper) continue
                deferred++
                en.followUps = 0
                hi.followUps = 0
                val full = extractor.extract(screen, id)
                val followUps = en.followUps to hi.followUps
                en.followUps = 0
                hi.followUps = 0
                val before = en.rawCalls + hi.rawCalls
                val resumed = extractor.extract(screen, id, resumeDeferred = true)
                assertTrue("OCR mismatch at $screens", full.ocrText == resumed.ocrText)
                assertEquals(followUps, en.followUps to hi.followUps)
                avoided += 2 - (en.rawCalls + hi.rawCalls - before)
            }
        }
        assertTrue(deferred > 0)
        assertEquals(2 * deferred, avoided)
        println("OCR replay screens=$screens deferred=$deferred identical=$deferred savedRawCalls=$avoided")
    }
}
