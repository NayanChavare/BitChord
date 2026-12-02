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
}
