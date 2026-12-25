package com.amar.vault.indexing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

class DecodeAhead<K : Any, P : Any>(
    private val scope: CoroutineScope,
    private val hasRoom: () -> Boolean,
    private val open: (K) -> P?,
) {

    private class Made<P>(val picture: P?, val failed: Boolean)

    private var key: K? = null
    private var made: Deferred<Made<P>>? = null

    fun start(next: K?) {
        if (next == null || !hasRoom()) return
        key = next
        made = scope.async(Dispatchers.IO) {
            try {
                Made(open(next), false)
            } catch (e: Exception) {
                Made(null, true)
            } catch (e: OutOfMemoryError) {
                Made(null, true)
            }
        }
    }

    suspend fun take(wanted: K): P? {
        val ready = made?.takeIf { key == wanted }?.await()
        key = null
        made = null
        return if (ready == null || ready.failed) open(wanted) else ready.picture
    }
}
