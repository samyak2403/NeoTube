package com.samyak.neotube.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class FormatUtilsTest {

    @Test
    fun `formatTimeAgo formats epoch millis instead of echoing raw number`() {
        val twoHoursAgoMillis = (System.currentTimeMillis() - 2L * 60L * 60L * 1000L).toString()
        assertEquals("2h ago", formatTimeAgo(twoHoursAgoMillis))
    }

    @Test
    fun `formatTimeAgo parses formatted download date strings`() {
        val threeDaysAgo = Date(System.currentTimeMillis() - 3L * 24L * 60L * 60L * 1000L)
        val formatted = SimpleDateFormat("MMM dd, yyyy", Locale.getDefault()).format(threeDaysAgo)
        val result = formatTimeAgo(formatted)
        assertTrue("Expected relative days string for '$formatted', got '$result'", result.endsWith("ago"))
    }
}
