package com.amar.vault.indexing

import android.graphics.Bitmap
import android.util.LruCache
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * A quick read may be followed by a deeper read on charge. Keep the raw results,
 * including geometry and confidences, for that handoff only. A cache miss, eviction
 * or process restart simply runs all readers again. Never persist extra OCR text.
 */
internal class PendingScreenReads(bytes: Int = 16 * 1024 * 1024) {
    class Raw(val english: FoundText, val hindi: FoundText?)
    private class Entry(val pixels: ByteArray, val english: ByteArray, val hindi: ByteArray?)

    private val entries = object : LruCache<String, Entry>(bytes) {
        override fun sizeOf(key: String, value: Entry): Int =
            256 + 2 * key.length + value.pixels.size + value.english.size + (value.hindi?.size ?: 0)
    }

    fun remember(id: String, bitmap: Bitmap, raw: Raw) {
        entries.remove(id)
        val pixels = fingerprint(bitmap) ?: return
        entries.put(id, Entry(pixels, PackedFound.pack(raw.english), raw.hindi?.let(PackedFound::pack)))
    }

    fun take(id: String, bitmap: Bitmap): Raw? {
        val saved = entries.remove(id) ?: return null
        val pixels = fingerprint(bitmap) ?: return null
        if (!saved.pixels.contentEquals(pixels)) return null
        return Raw(PackedFound.unpack(saved.english), saved.hindi?.let(PackedFound::unpack))
    }

    // Only opaque sRGB pixels have a lossless ARGB representation here. A pHash,
    // thumbnail, uri or modification time could miss even a changed digit.
    private fun fingerprint(bitmap: Bitmap): ByteArray? {
        if (bitmap.config != Bitmap.Config.ARGB_8888 || AdaptiveImageOcrControl.paintSettledLines) return null
        if (bitmap.colorSpace?.isSrgb != true) return null
        val width = bitmap.width
        val height = bitmap.height
        if (width > 16384) return null
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(ByteBuffer.allocate(8).putInt(width).putInt(height).array())
        val strip = (16384 / width).coerceIn(1, height)
        val argb = IntArray(width * strip)
        val bytes = ByteBuffer.allocate(argb.size * 4)
        val ints = bytes.asIntBuffer()
        for (top in 0 until height step strip) {
            val rows = minOf(strip, height - top)
            val count = rows * width
            bitmap.getPixels(argb, 0, width, 0, top, width, rows)
            for (i in 0 until count) if (argb[i] ushr 24 != 255) return null
            ints.rewind()
            ints.put(argb, 0, count)
            digest.update(bytes.array(), 0, count * 4)
        }
        return digest.digest()
    }
}
