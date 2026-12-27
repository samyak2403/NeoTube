package com.samyak.neotube

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MainActivityDeepLinkTest {

    @Test
    fun `extractVideoIdFromText handles standard watch and mobile URLs`() {
        assertEquals(
            "dQw4w9WgXcQ",
            MainActivity.extractVideoIdFromText("https://www.youtube.com/watch?v=dQw4w9WgXcQ&si=abc123")
        )
        assertEquals(
            "dQw4w9WgXcQ",
            MainActivity.extractVideoIdFromText("https://m.youtube.com/watch?v=dQw4w9WgXcQ#t=30")
        )
        assertEquals(
            "dQw4w9WgXcQ",
            MainActivity.extractVideoIdFromText("https://music.youtube.com/watch?v=dQw4w9WgXcQ&feature=share")
        )
    }

    @Test
    fun `extractVideoIdFromText handles youtu_be share text with surrounding title and whitespace`() {
        assertEquals(
            "dQw4w9WgXcQ",
            MainActivity.extractVideoIdFromText("https://youtu.be/dQw4w9WgXcQ?si=xyz987")
        )
        assertEquals(
            "dQw4w9WgXcQ",
            MainActivity.extractVideoIdFromText("Check out this video https://youtu.be/dQw4w9WgXcQ?si=xyz987\nShared from YouTube")
        )
        assertEquals(
            "dQw4w9WgXcQ",
            MainActivity.extractVideoIdFromText("Rick Astley https://youtu.be/dQw4w9WgXcQ - Classic")
        )
    }

    @Test
    fun `extractVideoIdFromText handles shorts live and embed URLs`() {
        assertEquals(
            "abcDEF12345",
            MainActivity.extractVideoIdFromText("https://youtube.com/shorts/abcDEF12345?feature=share")
        )
        assertEquals(
            "liveID_1234",
            MainActivity.extractVideoIdFromText("https://www.youtube.com/live/liveID_1234?si=abc")
        )
        assertEquals(
            "embedID_123",
            MainActivity.extractVideoIdFromText("https://www.youtube.com/embed/embedID_123?autoplay=1")
        )
    }

    @Test
    fun `extractVideoIdFromText returns null for non-YouTube text`() {
        assertNull(MainActivity.extractVideoIdFromText("Hello world"))
        assertNull(MainActivity.extractVideoIdFromText(""))
    }
}
