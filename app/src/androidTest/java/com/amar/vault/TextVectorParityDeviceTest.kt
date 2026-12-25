package com.amar.vault

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.amar.vault.benchmark.TextEncoderBenchmark
import com.amar.vault.photos.PhotoModelFiles
import com.amar.vault.photos.QueryEncoder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
class TextVectorParityDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app by lazy { instrumentation.targetContext.applicationContext }

    @Test
    fun batchesKeepEveryFloatOnThisDevice() {
        val loaded = TextEncoderBenchmark.encoder(app)
        if (BuildConfig.SHARED_Q4) checkNotNull(loaded) { "Tile parity needs the query model pack" }
        assumeTrue("the model pack is not on this device", loaded != null)
        loaded!!.first.use { enc ->
            val samples = (1000..1127).map { i ->
                val text = if (i % 2 == 0) "The electricity bill number $i is due next week"
                    else "बिजली का बिल क्रमांक $i अगले हफ्ते भरना है"
                enc.passageIds(null, text)
            }
            var compared = 0
            val tiles = if (BuildConfig.SHARED_Q4) checkNotNull(PhotoModelFiles(app).tileModel()) else null
            enc.PassageRun(trySix = true, tiles = tiles).use { pass ->
                for ((width, bucket) in samples.groupBy { it.size }) {
                    if (width > QueryEncoder.MAX_BATCH_WIDTH || bucket.size < 12) continue
                    val inputs = bucket.take(12)
                    val expected = inputs.map(enc::encodeIds)
                    for (n in listOf(4, 2)) {
                        val actual = inputs.chunked(n).chunked(pass.maxGroups).flatMap(pass::encodeGroups)
                        assertEquals(expected.size, actual.size)
                        expected.forEachIndexed { i, v ->
                            assertTrue("width=$width size=$n row=$i", v.contentEquals(actual[i]))
                            compared++
                        }
                    }
                }
                assertTrue("no repeated shapes exercised", compared > 0)
                if (tiles != null) {
                    assertTrue("native tile trial fell back", pass.usingTiles)
                    assertEquals(0, pass.rejectedShapes)
                    assertTrue("only reference vectors were returned", pass.batchedRows > 0)
                }
                android.util.Log.i("TextVectorParity", "compared=$compared threads=${pass.threads} " +
                    "batched=${pass.batchedRows} parallel=${pass.parallelRows} rejectedShapes=${pass.rejectedShapes}")
            }
        }
    }

    @Test
    fun storedTextVectorsMatchThePcReference() {
        val loaded = TextEncoderBenchmark.encoder(app)
        assumeTrue("the model pack is not on this device", loaded != null)
        val (encoder, _) = loaded!!
        val lines = instrumentation.context.assets.open("passage_refs.tsv").bufferedReader().readLines().filter { it.isNotBlank() }
        val report = JSONObject()
        var worst = 1.0
        encoder.use { enc ->
            lines.forEachIndexed { n, line ->
                val f = line.split('\t')
                val title = f[0].ifEmpty { null }
                val text = f[1].replace("\\n", "\n")
                val maxTokens = f[2].toInt()
                val ids = enc.passageIds(title, text, maxTokens)
                assertEquals("token count of passage $n", f[3].toInt(), ids.size)
                val ref = ByteBuffer.wrap(Base64.decode(f[4], Base64.DEFAULT)).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                val v = enc.passage(title, text, maxTokens)
                var dot = 0.0
                for (i in v.indices) dot += v[i] * ref.get(i)
                report.put("p$n", dot)
                worst = minOf(worst, dot)
            }
        }
        report.put("worst", worst)
        File(app.filesDir, "text-encoder").apply { mkdirs() }.resolve("parity.json").writeText(report.toString())
        android.util.Log.i("TextVectorParity", report.toString())
        assertTrue("cosine to the PC reference fell to $worst", worst > 0.999)
    }
}
