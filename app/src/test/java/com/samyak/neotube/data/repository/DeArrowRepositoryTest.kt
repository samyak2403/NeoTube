package com.samyak.neotube.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DeArrowRepositoryTest {

    @Test
    fun `parseResponse parses root branding payload from videoID endpoint`() {
        val json = """
            {
              "titles": [
                {"title": "Higher Votes Unverified", "original": false, "votes": 10, "locked": false},
                {"title": "Rick Astley - Never Gonna Give You Up", "original": false, "votes": 1, "locked": true}
              ],
              "thumbnails": [
                {"timestamp": 42.5, "original": false, "votes": 3, "locked": true}
              ],
              "randomTime": 12.0,
              "videoDuration": 213.0
            }
        """.trimIndent()

        val result = DeArrowRepository.parseResponse(json, "dQw4w9WgXcQ")

        assertNotNull(result)
        assertEquals("Rick Astley - Never Gonna Give You Up", result?.title)
        assertEquals(
            "https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=42.5",
            result?.thumbnailUrl
        )
    }

    @Test
    fun `parseResponse supports map fallback keyed by videoId`() {
        val json = """
            {
              "abc123": {
                "titles": [
                  {"title": "Clean Title", "original": false, "votes": 2, "locked": false}
                ],
                "thumbnails": []
              }
            }
        """.trimIndent()

        val result = DeArrowRepository.parseResponse(json, "abc123")

        assertNotNull(result)
        assertEquals("Clean Title", result?.title)
        assertNull(result?.thumbnailUrl)
    }

    @Test
    fun `parseResponse ignores original and negatively voted entries`() {
        val json = """
            {
              "titles": [
                {"title": "Original Clickbait", "original": true, "votes": 50, "locked": false},
                {"title": "Bad Suggestion", "original": false, "votes": -3, "locked": false}
              ],
              "thumbnails": [
                {"original": true, "votes": 10, "locked": false}
              ]
            }
        """.trimIndent()

        val result = DeArrowRepository.parseResponse(json, "xyz789")

        assertNull(result)
    }
}
