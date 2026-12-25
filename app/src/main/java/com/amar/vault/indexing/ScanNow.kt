package com.amar.vault.indexing

import java.util.concurrent.atomic.AtomicInteger

object ScanNow {

    private val running = AtomicInteger()

    val active: Boolean get() = running.get() > 0

    suspend fun <T> during(after: () -> Unit, block: suspend () -> T): T {
        running.incrementAndGet()
        try {
            return block()
        } finally {
            if (running.decrementAndGet() == 0) after()
        }
    }
}
