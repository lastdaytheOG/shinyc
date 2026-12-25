package com.amar.vault

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar

class MetadataDatesTest {

    private fun datesIn(text: String) =
        MetadataExtractionEngine.extract("item", text).first.filter { it.type == "DATE" }

    private fun midnight(year: Int, month: Int, day: Int): Long =
        Calendar.getInstance().apply { clear(); set(year, month, day, 0, 0, 0) }.timeInMillis

    @Test
    fun aDateIsSavedAsMidnightToTheMillisecond() {
        val saved = datesIn("Issued on 14/03/2025").single()

        assertEquals(midnight(2025, Calendar.MARCH, 14), saved.timestampValue)
        assertEquals(midnight(2025, Calendar.MARCH, 14).toString(), saved.value)
    }

    @Test
    fun theSameDateWrittenTwoWaysIsSavedOnce() {
        val saved = datesIn("Issued on 14/03/2025, printed 2025-03-14, due 14-03-2025")

        assertEquals(listOf(midnight(2025, Calendar.MARCH, 14)), saved.map { it.timestampValue })
    }

    @Test
    fun theSameDateRepeatedDownAPageIsSavedOnce() {
        val saved = datesIn("14/03/2025 ".repeat(20_000))

        assertEquals(1, saved.size)
    }

    @Test
    fun differentDatesAreAllKept() {
        val saved = datesIn("From 14/03/2025 to 15/03/2025")

        assertEquals(
            listOf(midnight(2025, Calendar.MARCH, 14), midnight(2025, Calendar.MARCH, 15)),
            saved.map { it.timestampValue },
        )
    }
}
