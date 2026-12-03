package com.music.bitchord.data.innertube

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MorpheSpoofResolverTest {

    @Test
    fun `reel client wraps player request and preserves loudness and opus preference`() {
        val payload = MorpheSpoofResolver.buildRequestPayload(
            videoId = "dQw4w9WgXcQ",
            client = MorpheSpoofResolver.SpoofClient.ANDROID_MUSIC_REEL,
            hl = "en",
            gl = "US",
            visitorData = "Cgtdemo",
            onBehalfOfUser = "sync-123",
        )
        val playerRequest = payload["playerRequest"]!!.jsonObject
        assertEquals("dQw4w9WgXcQ", playerRequest["videoId"]!!.jsonPrimitive.content)
        assertEquals("ANDROID_MUSIC", playerRequest["context"]!!.jsonObject["client"]!!.jsonObject["clientName"]!!.jsonPrimitive.content)

        val reelBody = """
            {
              "playerResponse": {
                "playabilityStatus": { "status": "OK" },
                "playerConfig": { "audioConfig": { "loudnessDb": -3.2 } },
                "streamingData": {
                  "adaptiveFormats": [
                    { "itag": 140, "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 130000, "url": "https://example.googlevideo.com/140" },
                    { "itag": 251, "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 160000, "url": "https://example.googlevideo.com/251" }
                  ]
                }
              }
            }
        """.trimIndent()
        val outcome = MorpheSpoofResolver.parsePlayerResponse(reelBody, wrappedInReel = true)
        assertTrue(outcome is MorpheSpoofResolver.ParseOutcome.Ok)
        val ok = outcome as MorpheSpoofResolver.ParseOutcome.Ok
        assertEquals(-3.2, ok.loudnessDb!!, 0.001)
        val best = MorpheSpoofResolver.selectFormat(ok.formats, maxKbps = Int.MAX_VALUE, requireM4a = false)
        assertEquals(251, best?.itag)
        val m4a = MorpheSpoofResolver.selectFormat(ok.formats, maxKbps = Int.MAX_VALUE, requireM4a = true)
        assertEquals(140, m4a?.itag)
    }

    @Test
    fun `ignores cipher-only formats lacking direct url`() {
        val body = """
            {
              "playabilityStatus": { "status": "OK" },
              "streamingData": {
                "adaptiveFormats": [
                  { "itag": 251, "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 160000, "signatureCipher": "s=abc" }
                ]
              }
            }
        """.trimIndent()
        val outcome = MorpheSpoofResolver.parsePlayerResponse(body, wrappedInReel = false)
        assertEquals(MorpheSpoofResolver.ParseOutcome.NoStreams, outcome)
    }

    @Test
    fun `player client matches morphe spoofed user agents`() {
        assertEquals("VISIONOS", MorpheSpoofResolver.SpoofClient.VISIONOS_1_02.clientName)
        assertEquals("1.02", MorpheSpoofResolver.SpoofClient.VISIONOS_1_02.clientVersion)
        val musicReel = PlayerClient.forStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=ANDROID_MUSIC&cver=9.05.52")
        assertTrue(musicReel.userAgent.contains("9.05.52"))
        val musicNoSdk = PlayerClient.forStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=ANDROID_MUSIC&cver=7.12.52")
        assertTrue(musicNoSdk.userAgent.contains("7.12.52"))
        val picoVr = PlayerClient.forStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=ANDROID_VR&cver=1.64.34")
        assertTrue(picoVr.userAgent.contains("Pico A8110"))
    }

    @Test
    fun `unplayable response exposes status and reason`() {
        val body = """
            {
              "playabilityStatus": { "status": "UNPLAYABLE", "reason": "Video unavailable" }
            }
        """.trimIndent()
        val outcome = MorpheSpoofResolver.parsePlayerResponse(body, wrappedInReel = false)
        assertTrue(outcome is MorpheSpoofResolver.ParseOutcome.Unplayable)
        val unplayable = outcome as MorpheSpoofResolver.ParseOutcome.Unplayable
        assertEquals("UNPLAYABLE", unplayable.status)
        assertEquals("Video unavailable", unplayable.reason)
        assertNull(MorpheSpoofResolver.selectFormat(emptyList(), maxKbps = 256))
    }

    @Test
    fun `spoof client preference maps all morphe youtube music clients`() {
        assertNull(MorpheSpoofResolver.SpoofClientPreference.AUTO.toSpoofClient())
        assertEquals(
            MorpheSpoofResolver.SpoofClient.ANDROID_MUSIC_REEL,
            MorpheSpoofResolver.SpoofClientPreference.ANDROID_MUSIC_REEL.toSpoofClient(),
        )
        assertEquals(
            MorpheSpoofResolver.SpoofClient.ANDROID_MUSIC_NO_SDK,
            MorpheSpoofResolver.SpoofClientPreference.ANDROID_MUSIC_NO_SDK.toSpoofClient(),
        )
        assertEquals(
            MorpheSpoofResolver.SpoofClient.VISIONOS_1_02,
            MorpheSpoofResolver.SpoofClientPreference.VISIONOS_1_02.toSpoofClient(),
        )
        assertEquals(
            MorpheSpoofResolver.SpoofClient.VISIONOS_1_06,
            MorpheSpoofResolver.SpoofClientPreference.VISIONOS_1_06.toSpoofClient(),
        )
        assertEquals(
            MorpheSpoofResolver.SpoofClient.ANDROID_VR_1_64,
            MorpheSpoofResolver.SpoofClientPreference.ANDROID_VR_1_64.toSpoofClient(),
        )
    }

    @Test
    fun `background playback restrictions stripped when stream urls exist`() {
        val restrictedWithStream = """
            {
              "playabilityStatus": {
                "status": "UNPLAYABLE",
                "playableInEmbed": false,
                "reason": "Playback is unavailable in background"
              },
              "streamingData": {
                "adaptiveFormats": [
                  { "itag": 140, "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 128000, "url": "https://example.googlevideo.com/140" }
                ]
              }
            }
        """.trimIndent()
        val outcome = MorpheSpoofResolver.parsePlayerResponse(restrictedWithStream, wrappedInReel = false)
        assertTrue(outcome is MorpheSpoofResolver.ParseOutcome.Ok)
        val ok = outcome as MorpheSpoofResolver.ParseOutcome.Ok
        assertEquals(140, ok.formats.single().itag)
    }

    @Test
    fun `pickBestVideoFormat skips square covers and prefers h264 avc1 over av01`() {
        val squareOnly = listOf(
            MorpheSpoofResolver.RawFormat(
                url = "https://example.googlevideo.com/square",
                kbps = 500,
                mimeType = "video/mp4; codecs=\"avc1.4d401f\"",
                itag = 18,
                width = 720,
                height = 720,
            ),
        )
        assertNull(MorpheSpoofResolver.pickBestVideoFormat(squareOnly, maxHeight = 720))

        val formats = listOf(
            MorpheSpoofResolver.RawFormat(
                url = "https://example.googlevideo.com/av01-720",
                kbps = 1200,
                mimeType = "video/mp4; codecs=\"av01.0.05M.08\"",
                itag = 398,
                width = 1280,
                height = 720,
            ),
            MorpheSpoofResolver.RawFormat(
                url = "https://example.googlevideo.com/avc1-720",
                kbps = 1500,
                mimeType = "video/mp4; codecs=\"avc1.4d401f\"",
                itag = 136,
                width = 1280,
                height = 720,
            ),
        )
        val (picked, heights) = MorpheSpoofResolver.pickBestVideoFormat(formats, maxHeight = 720)!!
        assertEquals(136, picked.itag)
        assertEquals(listOf(720), heights)
    }
}
