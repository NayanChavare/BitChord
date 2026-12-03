package com.music.bitchord.data.innertube

import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.music.bitchord.BuildConfig
import com.music.bitchord.data.MonotonicClock
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.settings.AppSettings

/**
 * Wires Android platform hooks into shared Morphe stream resolution (`MorpheSpoofResolver`
 * + `StreamResolver`).
 */
object AndroidStreamHooks {

    /** Before anything logs or resolves. */
    fun installEarly() {
        MonotonicClock.nowMs = SystemClock::elapsedRealtime
        if (BuildConfig.DEBUG) {
            TrackLog.echo = { level, tag, message, error ->
                when (level) {
                    'D' -> Log.d(tag, message, error)
                    'I' -> Log.i(tag, message, error)
                    'W' -> Log.w(tag, message, error)
                    else -> Log.e(tag, message, error)
                }
            }
        }
        TrackLog.sourcesLine = { "sources: youtube (morphe)" }
        TrackLog.headerLines = {
            listOf(
                "build: ${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TYPE})",
                "device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}",
            )
        }
        StreamResolver.maxKbps = { AppSettings.effectiveAudioQuality.maxKbps }
        StreamResolver.premiumAudio = { AppSettings.youtubePremiumAudio.value }
        MorpheSpoofResolver.spoofEnabled = { AppSettings.spoofVideoStreams.value }
        MorpheSpoofResolver.preferredClient = { AppSettings.spoofClientType.value }
    }
}
