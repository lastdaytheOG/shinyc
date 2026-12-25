package com.amar.vault.indexing

import android.graphics.Rect
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

internal object PackedFound {

    fun pack(found: FoundText): ByteArray {
        val bytes = ByteArrayOutputStream()
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            DataOutputStream(DeflaterOutputStream(bytes, deflater)).use { out ->
                out.text(found.text, found.blocks.joinToString("\n") { it.text })
                out.writeInt(found.blocks.size)
                for (block in found.blocks) {
                    out.text(block.text, block.lines.joinToString("\n") { it.text })
                    out.box(block.box)
                    out.writeInt(block.lines.size)
                    for (line in block.lines) {
                        out.text(line.text, null)
                        out.box(line.box)
                        out.writeInt(line.confidence.toRawBits())
                        out.writeInt(line.weakest.toRawBits())
                    }
                }
            }
        } finally {
            deflater.end()
        }
        return bytes.toByteArray()
    }

    fun unpack(packed: ByteArray): FoundText =
        DataInputStream(InflaterInputStream(ByteArrayInputStream(packed))).use { data ->
            val whole = data.text()
            val blocks = List(data.readInt()) {
                val own = data.text()
                val box = data.box()
                val lines = List(data.readInt()) {
                    val text = checkNotNull(data.text())
                    val place = data.box()
                    val confidence = Float.fromBits(data.readInt())
                    FoundLine(text, confidence, place, Float.fromBits(data.readInt()))
                }
                FoundBlock(own ?: lines.joinToString("\n") { it.text }, box, lines)
            }
            FoundText(whole ?: blocks.joinToString("\n") { it.text }, blocks)
        }

    private fun DataOutputStream.text(text: String, joined: String?) {
        if (text == joined) {
            writeInt(-1)
            return
        }
        writeInt(text.length)
        writeChars(text)
    }

    private fun DataInputStream.text(): String? {
        val length = readInt()
        if (length < 0) return null
        return String(CharArray(length) { readChar() })
    }

    private fun DataOutputStream.box(box: Rect?) {
        writeBoolean(box != null)
        if (box == null) return
        writeInt(box.left)
        writeInt(box.top)
        writeInt(box.right)
        writeInt(box.bottom)
    }

    private fun DataInputStream.box(): Rect? =
        if (readBoolean()) Rect(readInt(), readInt(), readInt(), readInt()) else null
}
