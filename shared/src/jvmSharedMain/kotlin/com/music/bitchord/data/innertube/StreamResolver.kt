package com.music.bitchord.data.innertube

import com.music.bitchord.data.Http
import com.music.bitchord.data.MonotonicClock
import com.music.bitchord.data.NerdStats
import com.music.bitchord.data.TrackLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Turns a videoId into a stream URL using **pure Morphe YouTube Music spoofing**
 * ([MorpheSpoofResolver]), followed by a range probe ([probe]) to verify the
 * returned googlevideo URL actually delivers audio bytes before caching or handing
 * it to ExoPlayer.
 */
object StreamResolver {
    /** The bitrate ceiling in force — the phone's quality setting for the connection it is on. */
    @Volatile
    var maxKbps: () -> Int = { Int.MAX_VALUE }

    @Volatile
    var premiumAudio: () -> Boolean = { false }

    /** Drops remembered stream URLs so the next play resolves fresh under updated settings. */
    fun forgetResolved() {
        recent.clear()
        MorpheSpoofResolver.onSessionOrSettingsChanged()
    }

    private const val TAG = "BitChord"
    private const val MORPHE_ATTEMPTS = 4

    /**
     * @return a directly streamable URL that has been proven to serve bytes,
     *   or throws with a reason worth showing.
     */
    suspend fun resolve(videoId: String): String {
        recent[videoId]
            ?.takeIf { MonotonicClock.nowMs() - it.at < URL_TTL_MS }
            ?.let { return it.url }

        unplayableReason(videoId)?.let { throw PermanentlyUnplayableException(it) }

        val stream = coalescedResolve(videoId)

        NerdStats.onStreamPicked(videoId, stream.kbps)
        stream.loudnessDb?.let { loudness[videoId] = it }
        remember(videoId, stream.url)
        return stream.url
    }

    private val loudness = ConcurrentHashMap<String, Double>()

    fun loudnessDbFor(videoId: String): Double? = loudness[videoId]

    class PermanentlyUnplayableException(reason: String) : IOException(reason)

    private val unplayable = ConcurrentHashMap<String, Verdict>()

    private class Verdict(val reason: String, val at: Long)

    private fun unplayableReason(videoId: String): String? {
        val entry = unplayable[videoId] ?: return null
        if (MonotonicClock.nowMs() - entry.at < UNPLAYABLE_TTL_MS) return entry.reason
        unplayable.remove(videoId)
        return null
    }

    private fun rememberUnplayable(videoId: String, reason: String) {
        if (unplayable.size > MAX_REMEMBERED) unplayable.clear()
        unplayable[videoId] = Verdict(reason, MonotonicClock.nowMs())
    }

    fun onSessionChanged() {
        MorpheSpoofResolver.onSessionOrSettingsChanged()
        recent.clear()
        unplayable.clear()
        UploadedTracks.clear()
    }

    private const val UNPLAYABLE_TTL_MS = 10 * 60 * 1000L

    private suspend fun coalescedResolve(videoId: String): Stream {
        inFlight[videoId]?.let { return it.await() }
        val walk = resolverScope.async(TrackLog.about(videoId), start = CoroutineStart.LAZY) {
            resolveUncached(videoId)
        }
        val running = inFlight.putIfAbsent(videoId, walk)
        if (running != null) {
            walk.cancel()
            return running.await()
        }
        walk.invokeOnCompletion { inFlight.remove(videoId, walk) }
        walk.start()
        return walk.await()
    }

    private val inFlight = ConcurrentHashMap<String, Deferred<Stream>>()

    private val resolverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private suspend fun resolveUncached(videoId: String): Stream {
        val resolveStart = MonotonicClock.nowMs()
        val (stream, permanentFailure) = try {
            timed("$videoId MorpheSpoof") {
                morpheStreamWithReason(videoId, maxKbps(), requireM4a = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TrackLog.w(
                TAG,
                "resolve failed for $videoId after ${MonotonicClock.nowMs() - resolveStart}ms: " +
                    "${e.javaClass.simpleName}: ${e.message}",
                e,
            )
            throw e
        }
        if (stream != null) {
            TrackLog.d(TAG, "TIMING $videoId total resolve: ${MonotonicClock.nowMs() - resolveStart}ms")
            return stream
        }
        val reason = permanentFailure ?: "Could not resolve stream via Morphe clients"
        if (permanentFailure != null && isHardUnplayableMessage(permanentFailure)) {
            rememberUnplayable(videoId, permanentFailure)
            throw PermanentlyUnplayableException(permanentFailure)
        }
        throw IOException(reason)
    }

    private suspend fun morpheStreamWithReason(
        videoId: String,
        maxKbps: Int,
        requireM4a: Boolean = false,
    ): Pair<Stream?, String?> {
        val skip = mutableSetOf<MorpheSpoofResolver.SpoofClient>()
        var lastReason: String? = null
        repeat(MORPHE_ATTEMPTS) {
            val (candidate, unplayableReason) = try {
                MorpheSpoofResolver.resolveDetailed(videoId, maxKbps, requireM4a, skip)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TrackLog.w(TAG, "Morphe spoof resolve failed for $videoId: ${e.message}")
                return null to lastReason
            }
            if (candidate == null) {
                if (unplayableReason != null && lastReason == null) lastReason = unplayableReason
                return null to lastReason
            }
            val (client, format) = candidate
            val verdict = timed("$videoId Morphe ${client.id} probe") { probe(format.url) }
            if (verdict == Probe.OK) {
                TrackLog.d(TAG, "resolved $videoId via Morphe ${client.id} @ ${format.kbps}kbps")
                return Stream(format.url, format.kbps, format.mimeType, format.loudnessDb) to null
            }
            TrackLog.w(TAG, "Morphe ${client.id} minted an unusable URL for $videoId: $verdict")
            if (verdict == Probe.REFUSED) MorpheSpoofResolver.demote(client)
            skip += client
        }
        return null to lastReason
    }

    private fun isHardUnplayableMessage(reason: String): Boolean {
        val lower = reason.lowercase()
        return "private" in lower ||
            "age" in lower ||
            "country" in lower ||
            "terminated" in lower ||
            "removed" in lower ||
            "copyright" in lower ||
            "members" in lower ||
            "payment" in lower ||
            "sign in" in lower
    }

    /** The headers a media fetch for [url] must carry to match whoever minted it. */
    fun mediaHeadersFor(url: String): Map<String, String> =
        MorpheSpoofResolver.headersFor(url)
            ?: PlayerClient.forStreamUrl(url).mediaHeaders()

    private suspend inline fun <T> timed(label: String, block: suspend () -> T): T {
        val start = MonotonicClock.nowMs()
        return block().also { TrackLog.d(TAG, "TIMING $label: ${MonotonicClock.nowMs() - start}ms") }
    }

    class Stream(val url: String, val kbps: Int, val mimeType: String, val loudnessDb: Double? = null) {
        val downloadExtension: String
            get() = when {
                "mp4" in mimeType || "m4a" in mimeType -> "m4a"
                else -> "webm"
            }

        val downloadMimeType: String
            get() = if (downloadExtension == "m4a") "audio/mp4" else "audio/webm"
    }

    suspend fun resolveForDownload(
        videoId: String,
        maxKbps: Int,
        requireM4a: Boolean = false,
    ): Stream {
        val stream = downloadStream(videoId, maxKbps, requireM4a)
        val allowed = if (requireM4a) setOf("m4a") else setOf("m4a", "webm")
        check(stream.downloadExtension in allowed) {
            "Can't save ${stream.mimeType} — try again"
        }
        return stream
    }

    private suspend fun downloadStream(videoId: String, maxKbps: Int, requireM4a: Boolean): Stream =
        withContext(TrackLog.about(videoId)) {
            val (found, reason) = morpheStreamWithReason(videoId, maxKbps, requireM4a)
            if (found != null) return@withContext found
            error(reason ?: "No downloadable audio from Morphe clients")
        }

    /** Reads current YouTube `signatureTimestamp` (`STS`) directly from music.youtube.com shell/player JS. */
    suspend fun signatureTimestamp(videoId: String): Int? {
        cachedSignatureTimestamp?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url("https://music.youtube.com/")
                    .header(
                        "User-Agent",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                            "(KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36",
                    )
                    .build()
                val html = Http.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null else resp.body?.string()
                } ?: return@runCatching null

                STS_IN_HTML_REGEX.find(html)?.groupValues?.getOrNull(1)?.toIntOrNull()?.also { return@runCatching it }

                val jsPath = PLAYER_JS_PATH_REGEX.find(html)?.groupValues?.getOrNull(1) ?: return@runCatching null
                val jsUrl = if (jsPath.startsWith("http")) jsPath else "https://music.youtube.com$jsPath"
                val jsBody = Http.client.newCall(Request.Builder().url(jsUrl).build()).execute().use { resp ->
                    if (!resp.isSuccessful) null else resp.body?.string()
                } ?: return@runCatching null
                STS_IN_JS_REGEX.find(jsBody)?.groupValues?.getOrNull(1)?.toIntOrNull()
            }
                .onFailure { TrackLog.w(TAG, "no signature timestamp: ${it.message}") }
                .getOrNull()
                ?.also { cachedSignatureTimestamp = it }
        }
    }

    private val STS_IN_HTML_REGEX = Regex(""""STS"\s*:\s*(\d+)""")
    private val PLAYER_JS_PATH_REGEX = Regex("""(/s/player/[A-Za-z0-9_-]+/[^"'\s]+/base\.js)""")
    private val STS_IN_JS_REGEX = Regex("""signatureTimestamp\s*:\s*(\d+)""")

    @Volatile
    private var cachedSignatureTimestamp: Int? = null

    private enum class Probe {
        OK,
        REFUSED,
        UNREACHABLE,
    }

    private fun probe(url: String): Probe {
        val length = url.toHttpUrlOrNull()?.queryParameter("clen")?.toLongOrNull()
        val start = if (length != null && length > AUTH_BOUNDARY_BYTES + PROBE_READ_BYTES) AUTH_BOUNDARY_BYTES else 0L
        val window = PlayerClient.rangeBytesFor(url)
        val range = when {
            window != Long.MAX_VALUE -> "bytes=$start-${minOf(start + window, length ?: Long.MAX_VALUE) - 1}"
            length != null -> "bytes=$start-${length - 1}"
            else -> "bytes=$start-"
        }
        val builder = Request.Builder().url(url).header("Range", range)
        val sentHeaders = mediaHeadersFor(url)
        sentHeaders.forEach { (name, value) -> builder.header(name, value) }
        return try {
            prober.newCall(builder.build()).execute().use { response ->
                val contentType = response.header("Content-Type")
                val verdict = when {
                    response.code in REFUSAL_CODES -> Probe.REFUSED
                    response.code !in 200..299 && response.code != 416 -> Probe.UNREACHABLE
                    contentType?.startsWith("audio/") != true -> Probe.REFUSED
                    response.body?.source()?.request(PROBE_READ_BYTES) != true -> Probe.UNREACHABLE
                    else -> Probe.OK
                }
                if (verdict != Probe.OK) {
                    TrackLog.w(
                        TAG,
                        "probe $verdict: HTTP ${response.code} type=$contentType range=$range ${describeMediaUrl(url)}",
                    )
                }
                verdict
            }
        } catch (e: Exception) {
            TrackLog.w(TAG, "probe failed: ${e.message}")
            Probe.UNREACHABLE
        }
    }

    private val REFUSAL_CODES = setOf(403, 404, 410)

    private fun describeMediaUrl(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return "url=unparseable"
        return "host=${parsed.host} path=${parsed.encodedPath} " +
            "c=${parsed.queryParameter("c")} itag=${parsed.queryParameter("itag")} " +
            "mime=${parsed.queryParameter("mime")} clen=${parsed.queryParameter("clen")}"
    }

    private val prober by lazy {
        Http.client.newBuilder()
            .callTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private const val PROBE_TIMEOUT_SECONDS = 6L
    private const val AUTH_BOUNDARY_BYTES = 1024L * 1024
    private const val PROBE_READ_BYTES = 16L * 1024

    fun onPlaybackRefused(url: String, responseCode: Int) {
        if (responseCode !in REFUSAL_CODES) return
        if (url.toHttpUrlOrNull()?.host?.endsWith("googlevideo.com") != true) return
        val videoId = MorpheSpoofResolver.onRefused(url)
            ?: recent.entries.firstOrNull { it.value.url == url }?.key
            ?: return
        recent.remove(videoId)
    }

    fun isLiveUrl(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.queryParameter("live") == "1" ||
            parsed.queryParameter("source") == "yt_live_broadcast"
    }

    suspend fun contentLength(videoId: String): Long? =
        resolve(videoId).toHttpUrlOrNull()?.queryParameter("clen")?.toLongOrNull()

    private class Resolved(val url: String, val at: Long)

    private val recent = ConcurrentHashMap<String, Resolved>()
    private const val URL_TTL_MS = 20 * 60 * 1000L
    private const val MAX_REMEMBERED = 32

    private fun remember(videoId: String, url: String) {
        if (recent.size >= MAX_REMEMBERED) {
            val cutoff = MonotonicClock.nowMs() - URL_TTL_MS
            recent.entries.removeAll { it.value.at < cutoff }
            if (recent.size >= MAX_REMEMBERED) recent.clear()
        }
        recent[videoId] = Resolved(url, MonotonicClock.nowMs())
    }
}
