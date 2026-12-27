package com.samyak.neotube.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.StreamType

class YouTubeRepositoryFallbackTest {

    @Test
    fun `parsePlayerResponseToStreamInfo parses IOS playable payload and skips cipher-only formats`() {
        val json = """
            {
              "playabilityStatus": {"status": "OK"},
              "videoDetails": {
                "videoId": "e_04ZrNroTo",
                "title": "Wheels on the Bus",
                "author": "Cocomelon",
                "channelId": "UCbCmjCuTUZos6Inko4u57UQ",
                "lengthSeconds": "228",
                "viewCount": "7000000000",
                "shortDescription": "Sing along!",
                "isLive": false,
                "thumbnail": {
                  "thumbnails": [
                    {"url": "https://i.ytimg.com/vi/e_04ZrNroTo/hqdefault.jpg", "width": 480, "height": 360},
                    {"url": "https://i.ytimg.com/vi/e_04ZrNroTo/maxresdefault.jpg", "width": 1280, "height": 720}
                  ]
                }
              },
              "streamingData": {
                "formats": [
                  {
                    "itag": 18,
                    "url": "https://example.com/muxed.mp4",
                    "mimeType": "video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"",
                    "bitrate": 500000,
                    "width": 640,
                    "height": 360,
                    "qualityLabel": "360p",
                    "fps": 30
                  }
                ],
                "adaptiveFormats": [
                  {
                    "itag": 137,
                    "url": "https://example.com/video1080.mp4",
                    "mimeType": "video/mp4; codecs=\"avc1.640028\"",
                    "bitrate": 2500000,
                    "width": 1920,
                    "height": 1080,
                    "qualityLabel": "1080p",
                    "fps": 30,
                    "contentLength": "50000000",
                    "approxDurationMs": "228624",
                    "initRange": {"start": "0", "end": "741"},
                    "indexRange": {"start": "742", "end": "1337"}
                  },
                  {
                    "itag": 248,
                    "signatureCipher": "s=abc&sp=sig&url=https://example.com/cipher.webm",
                    "mimeType": "video/webm; codecs=\"vp9\"",
                    "bitrate": 1500000,
                    "width": 1920,
                    "height": 1080
                  },
                  {
                    "itag": 140,
                    "url": "https://example.com/audio.m4a",
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "bitrate": 128000,
                    "averageBitrate": 128000,
                    "approxDurationMs": "228809",
                    "audioSampleRate": "44100",
                    "audioChannels": 2,
                    "initRange": {"start": "0", "end": "731"},
                    "indexRange": {"start": "732", "end": "1039"},
                    "audioTrack": {
                      "id": "en.4",
                      "displayName": "English original",
                      "audioIsDefault": true
                    }
                  }
                ],
                "hlsManifestUrl": "https://example.com/master.m3u8"
              }
            }
        """.trimIndent()

        val info = YouTubeRepository.parsePlayerResponseToStreamInfo(json, "e_04ZrNroTo")

        assertNotNull(info)
        info!!
        assertEquals("e_04ZrNroTo", info.id)
        assertEquals("Wheels on the Bus", info.name)
        assertEquals("Cocomelon", info.uploaderName)
        assertEquals("https://www.youtube.com/channel/UCbCmjCuTUZos6Inko4u57UQ", info.uploaderUrl)
        assertEquals(228L, info.duration)
        assertEquals(7000000000L, info.viewCount)
        assertEquals("Sing along!", info.description.content)
        assertEquals(StreamType.VIDEO_STREAM, info.streamType)
        assertEquals(2, info.thumbnails.size)
        // VOD videos must NOT set hlsUrl or VideoPlaybackResolver treats them as live streams
        assertEquals("", info.hlsUrl)

        assertEquals(1, info.videoStreams.size)
        assertEquals("360p", info.videoStreams[0].resolution)

        // Cipher-only 248 must be skipped
        assertEquals(1, info.videoOnlyStreams.size)
        assertEquals("1080p", info.videoOnlyStreams[0].resolution)
        assertEquals("https://example.com/video1080.mp4", info.videoOnlyStreams[0].content)
        val videoManifest = org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeProgressiveDashManifestCreator
            .fromProgressiveStreamingUrl(info.videoOnlyStreams[0].content, info.videoOnlyStreams[0].itagItem!!, info.duration)
        assertNotNull(videoManifest)

        assertEquals(1, info.audioStreams.size)
        assertEquals(MediaFormat.M4A, info.audioStreams[0].format)
        assertEquals(128, info.audioStreams[0].averageBitrate)
        assertEquals(AudioTrackType.ORIGINAL, info.audioStreams[0].audioTrackType)
        val audioManifest = org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeProgressiveDashManifestCreator
            .fromProgressiveStreamingUrl(info.audioStreams[0].content, info.audioStreams[0].itagItem!!, info.duration)
        assertNotNull(audioManifest)
    }

    @Test
    fun `parsePlayerResponseToStreamInfo returns null when unplayable or malformed`() {
        val unplayable = """
            {
              "playabilityStatus": {"status": "UNPLAYABLE", "reason": "This video is not available"},
              "streamingData": {"adaptiveFormats": []}
            }
        """.trimIndent()
        assertNull(YouTubeRepository.parsePlayerResponseToStreamInfo(unplayable, "e_04ZrNroTo"))
        assertNull(YouTubeRepository.parsePlayerResponseToStreamInfo("not json", "e_04ZrNroTo"))
    }

    @Test
    fun `parsePlayerResponseToStreamInfo returns null when no playable urls exist`() {
        val noUrls = """
            {
              "playabilityStatus": {"status": "OK"},
              "streamingData": {
                "adaptiveFormats": [
                  {"itag": 140, "mimeType": "audio/mp4", "bitrate": 128000}
                ]
              }
            }
        """.trimIndent()
        assertNull(YouTubeRepository.parsePlayerResponseToStreamInfo(noUrls, "abc12345678"))
    }
}
