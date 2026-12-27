package com.samyak.neotube.player

import org.junit.Assert.assertEquals
import org.junit.Test
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import java.util.Locale

class EnhancedPlayerManagerAudioTest {

    private fun audio(
        id: String,
        url: String,
        trackId: String? = null,
        trackName: String? = null,
        locale: Locale? = null
    ): AudioStream = AudioStream.Builder()
        .setId(id)
        .setContent(url, true)
        .setMediaFormat(MediaFormat.M4A)
        .setDeliveryMethod(DeliveryMethod.PROGRESSIVE_HTTP)
        .setAverageBitrate(128)
        .setAudioTrackId(trackId)
        .setAudioTrackName(trackName)
        .setAudioLocale(locale)
        .build()

    @Test
    fun `findAudioTrackIndex matches exact url, trackId, trackName, locale, and defaults to 0`() {
        val en = audio("140", "https://example.com/en-high", "en.4", "English", Locale.ENGLISH)
        val hi = audio("140", "https://example.com/hi-high", "hi.3", "Hindi", Locale("hi"))
        val tracks = listOf(en, hi)

        assertEquals(1, EnhancedPlayerManager.findAudioTrackIndex(tracks, hi))
        // Different bitrate URL, same track ID
        val hiLow = audio("139", "https://example.com/hi-low", "hi.3", "Hindi", Locale("hi"))
        assertEquals(1, EnhancedPlayerManager.findAudioTrackIndex(tracks, hiLow))
        // Track name fallback
        val hiByName = audio("139", "https://example.com/other", null, "Hindi", null)
        assertEquals(1, EnhancedPlayerManager.findAudioTrackIndex(tracks, hiByName))
        // Locale fallback
        val hiByLocale = audio("139", "https://example.com/other2", null, null, Locale("hi"))
        assertEquals(1, EnhancedPlayerManager.findAudioTrackIndex(tracks, hiByLocale))
        // Unknown fallback
        val fr = audio("139", "https://example.com/fr", "fr.2", "French", Locale.FRENCH)
        assertEquals(0, EnhancedPlayerManager.findAudioTrackIndex(tracks, fr))
    }
}
