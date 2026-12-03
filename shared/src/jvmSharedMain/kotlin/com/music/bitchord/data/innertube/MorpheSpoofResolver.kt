package com.music.bitchord.data.innertube

import com.music.bitchord.data.Http
import com.music.bitchord.data.MonotonicClock
import com.music.bitchord.data.TrackLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Pure Morphe YouTube Music stream-spoofing resolver adapted directly from
 * `MorpheApp/morphe-patches` (`music/misc/spoof/SpoofVideoStreamsPatch.kt`,
 * `music/misc/backgroundplayback/BackgroundPlaybackPatch.kt`, and `ClientType.java`).
 *
 * Uses YouTube Music's direct non-SABR clients:
 * - [SpoofClient.ANDROID_MUSIC_REEL] (`9.05.52`, `/reel/reel_item_watch`, signed-in + Kids unrestricted)
 * - [SpoofClient.ANDROID_MUSIC_NO_SDK] (`7.12.52`, `/player`, signed-in)
 * - [SpoofClient.VISIONOS_1_02] (`1.02`, `/player`)
 * - [SpoofClient.VISIONOS_1_06] (`1.06`, `/player`)
 * - [SpoofClient.ANDROID_VR_1_64] (`1.64.34` `ANDROID_VR_DASH` Pico A8110, `/player`)
 */
object MorpheSpoofResolver {

    private const val TAG = "BitChord"
    private const val REEL_ENDPOINT =
        "https://music.youtube.com/youtubei/v1/reel/reel_item_watch?prettyPrint=false&%24alt=json"
    private const val PLAYER_ENDPOINT =
        "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false"
    private const val MUSIC_ORIGIN = "https://music.youtube.com"
    private const val CLIENT_COOLDOWN_MS = 5 * 60 * 1000L
    private const val MAX_HEADER_CACHE = 128

    /** User-selectable client mode shown in Settings > Miscellaneous (strictly Morphe YTM clients). */
    enum class SpoofClientPreference(val key: String) {
        AUTO("auto"),
        ANDROID_MUSIC_REEL("ANDROID_MUSIC_REEL"),
        ANDROID_MUSIC_NO_SDK("ANDROID_MUSIC_NO_SDK"),
        VISIONOS_1_02("VISIONOS_1_02"),
        VISIONOS_1_06("VISIONOS_1_06"),
        ANDROID_VR_1_64("ANDROID_VR_1_64");

        fun toSpoofClient(): SpoofClient? = when (this) {
            AUTO -> null
            ANDROID_MUSIC_REEL -> SpoofClient.ANDROID_MUSIC_REEL
            ANDROID_MUSIC_NO_SDK -> SpoofClient.ANDROID_MUSIC_NO_SDK
            VISIONOS_1_02 -> SpoofClient.VISIONOS_1_02
            VISIONOS_1_06 -> SpoofClient.VISIONOS_1_06
            ANDROID_VR_1_64 -> SpoofClient.ANDROID_VR_1_64
        }

        companion object {
            fun fromKey(key: String?): SpoofClientPreference =
                entries.firstOrNull { it.key == key } ?: AUTO
        }
    }

    /** Wired by [AndroidStreamHooks] from AppSettings. */
    @Volatile
    var spoofEnabled: () -> Boolean = { true }

    /** Wired by [AndroidStreamHooks] from AppSettings > Miscellaneous. */
    @Volatile
    var preferredClient: () -> SpoofClientPreference = { SpoofClientPreference.AUTO }

    private val _sessionGeneration = MutableStateFlow(0L)

    /** Incremented when account/spoof settings change so listeners (e.g. video player) refresh. */
    val sessionGeneration: StateFlow<Long> = _sessionGeneration.asStateFlow()

    fun onSessionOrSettingsChanged() {
        cooledDownUntil.clear()
        lastWorkingClient = null
        _sessionGeneration.update { it + 1L }
    }

    enum class SpoofClient(
        val id: String,
        val clientId: String,
        val clientName: String,
        val clientVersion: String,
        val userAgent: String,
        val endpoint: String,
        val wrapInPlayerRequest: Boolean,
        val canLogin: Boolean,
        val deviceMake: String? = null,
        val deviceModel: String? = null,
        val osName: String = "Android",
        val osVersion: String? = null,
        val androidSdkVersion: Int? = null,
    ) {
        ANDROID_MUSIC_REEL(
            id = "morphe_music_reel",
            clientId = "21",
            clientName = "ANDROID_MUSIC",
            clientVersion = "9.05.52",
            userAgent = "com.google.android.apps.youtube.music/9.05.52 (Linux; U; Android 15) gzip",
            endpoint = REEL_ENDPOINT,
            wrapInPlayerRequest = true,
            canLogin = true,
            osName = "Android",
            osVersion = "15",
        ),
        ANDROID_VR_1_64(
            id = "morphe_vr_pico",
            clientId = "28",
            clientName = "ANDROID_VR",
            clientVersion = "1.64.34",
            userAgent = "com.google.android.apps.youtube.vr.pico/1.64.34 " +
                "(Linux; U; Android 10; Pico A8110 Build/QQ3A.200805.001) gzip",
            endpoint = PLAYER_ENDPOINT,
            wrapInPlayerRequest = false,
            canLogin = false,
            deviceMake = "Pico",
            deviceModel = "A8110",
            osName = "Android",
            osVersion = "10",
            androidSdkVersion = 29,
        ),
        VISIONOS_1_02(
            id = "morphe_visionos",
            clientId = "101",
            clientName = "VISIONOS",
            clientVersion = "1.02",
            userAgent = "com.google.visionosyoutube/1.02 " +
                "(RealityDevice14,1; U; CPU visionOS 26_6_1 like Mac OS X; en_US) gzip",
            endpoint = PLAYER_ENDPOINT,
            wrapInPlayerRequest = false,
            canLogin = false,
            deviceMake = "Apple",
            deviceModel = "RealityDevice14,1",
            osName = "visionOS",
            osVersion = "26.6.1",
        ),
        VISIONOS_1_06(
            id = "morphe_visionos_1_06",
            clientId = "101",
            clientName = "VISIONOS",
            clientVersion = "1.06",
            userAgent = "com.google.visionosyoutube/1.06 " +
                "(RealityDevice14,1; U; CPU visionOS 27_2 like Mac OS X; en_US) gzip",
            endpoint = PLAYER_ENDPOINT,
            wrapInPlayerRequest = false,
            canLogin = false,
            deviceMake = "Apple",
            deviceModel = "RealityDevice14,1",
            osName = "visionOS",
            osVersion = "27.2",
        ),
        ANDROID_MUSIC_NO_SDK(
            id = "morphe_music_no_sdk",
            clientId = "21",
            clientName = "ANDROID_MUSIC",
            clientVersion = "7.12.52",
            userAgent = "com.google.android.apps.youtube.music/7.12.52 (Linux; U; Android 15) gzip",
            endpoint = PLAYER_ENDPOINT,
            wrapInPlayerRequest = false,
            canLogin = true,
            osName = "Android",
            osVersion = "15",
        ),
    }

    data class ExtractedFormat(
        val url: String,
        val kbps: Int,
        val mimeType: String,
        val itag: Int,
        val loudnessDb: Double?,
    )

    /** Video-only / muxed video stream resolved from Morphe clients for [MusicVideoPlayer]. */
    data class VideoStream(
        val url: String,
        val width: Int,
        val height: Int,
        val heights: List<Int>,
        val profileId: String,
        val headers: Map<String, String>,
    ) {
        val aspect: Float
            get() = if (width > 0 && height > 0) width.toFloat() / height.toFloat() else 16f / 9f
    }

    internal data class RawFormat(
        val url: String,
        val kbps: Int,
        val mimeType: String,
        val itag: Int,
        val width: Int,
        val height: Int,
    )

    internal sealed interface ParseOutcome {
        data class Ok(
            val formats: List<ExtractedFormat>,
            val videoFormats: List<RawFormat>,
            val loudnessDb: Double?,
        ) : ParseOutcome
        data class Unplayable(val status: String, val reason: String?) : ParseOutcome
        data object NoStreams : ParseOutcome
    }

    data class ResolutionResult(
        val client: SpoofClient,
        val format: ExtractedFormat,
        val unplayableReason: String? = null,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val mediaTypeJson = "application/json; charset=utf-8".toMediaType()
    private val httpClient by lazy {
        Http.client.newBuilder()
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val cooledDownUntil = ConcurrentHashMap<SpoofClient, Long>()
    private val mintedHeaders = ConcurrentHashMap<String, Map<String, String>>()
    private val mintedTracks = ConcurrentHashMap<String, Pair<String, SpoofClient>>()

    @Volatile
    private var lastWorkingClient: SpoofClient? = null

    fun headersFor(url: String): Map<String, String>? = mintedHeaders[url]

    /** Records refusal for [url] if minted by Morphe, demoting that client and returning its videoId. */
    fun onRefused(url: String): String? {
        val entry = mintedTracks.remove(url) ?: return null
        demote(entry.second)
        return entry.first
    }

    /**
     * Marks [client] temporarily deprioritized after a refused/403 probe so subsequent
     * resolutions try healthier spoofed profiles first.
     */
    fun demote(client: SpoofClient) {
        cooledDownUntil[client] = MonotonicClock.nowMs() + CLIENT_COOLDOWN_MS
        if (lastWorkingClient == client) lastWorkingClient = null
    }

    fun orderedClients(preferAuthenticated: Boolean): List<SpoofClient> {
        val enabled = spoofEnabled()
        if (!enabled) {
            // Spoofing disabled: stay strictly on native YouTube Music clients.
            return listOf(SpoofClient.ANDROID_MUSIC_REEL, SpoofClient.ANDROID_MUSIC_NO_SDK)
        }
        val now = MonotonicClock.nowMs()
        // Matches Morphe Music AVAILABLE_CLIENTS order (`visionOS`, `Android Music No SDK`, `Android Music Reel`, `Android VR`).
        val base = if (preferAuthenticated) {
            listOf(
                SpoofClient.ANDROID_MUSIC_REEL,
                SpoofClient.ANDROID_MUSIC_NO_SDK,
                SpoofClient.VISIONOS_1_02,
                SpoofClient.VISIONOS_1_06,
                SpoofClient.ANDROID_VR_1_64,
            )
        } else {
            listOf(
                SpoofClient.VISIONOS_1_02,
                SpoofClient.VISIONOS_1_06,
                SpoofClient.ANDROID_VR_1_64,
                SpoofClient.ANDROID_MUSIC_REEL,
                SpoofClient.ANDROID_MUSIC_NO_SDK,
            )
        }
        val chosen = preferredClient().toSpoofClient()
        val preferred = chosen ?: lastWorkingClient
        val prioritized = if (preferred != null) {
            listOf(preferred) + base.filter { it != preferred }
        } else {
            base
        }
        val (active, cooled) = prioritized.partition { (cooledDownUntil[it] ?: 0L) <= now }
        return active + cooled
    }

    internal suspend fun resolveCandidate(
        videoId: String,
        maxKbps: Int,
        requireM4a: Boolean = false,
        skipClients: Set<SpoofClient> = emptySet(),
    ): Pair<SpoofClient, ExtractedFormat>? =
        resolveDetailed(videoId, maxKbps, requireM4a, skipClients).first

    internal suspend fun resolveDetailed(
        videoId: String,
        maxKbps: Int,
        requireM4a: Boolean = false,
        skipClients: Set<SpoofClient> = emptySet(),
    ): Pair<Pair<SpoofClient, ExtractedFormat>?, String?> {
        val signedIn = !Innertube.cookie.isNullOrBlank()
        val visitorData = runCatching { Innertube.ensureVisitorData() }.getOrNull()
        val clients = orderedClients(preferAuthenticated = signedIn).filter { it !in skipClients }
        var lastPermanentReason: String? = null

        for (client in clients) {
            val outcome = runCatching { fetchFormats(videoId, client, visitorData) }
                .onFailure { TrackLog.w(TAG, "Morphe ${client.id} failed for $videoId: ${it.message}") }
                .getOrNull()
                ?: continue
            when (outcome) {
                is ParseOutcome.Ok -> {
                    val chosen = selectFormat(outcome.formats, maxKbps, requireM4a) ?: continue
                    rememberMinted(chosen.url, videoId, client)
                    lastWorkingClient = client
                    return (client to chosen) to null
                }
                is ParseOutcome.Unplayable -> {
                    TrackLog.d(TAG, "Morphe ${client.id} unplayable ($videoId): ${outcome.status} ${outcome.reason.orEmpty()}")
                    if (outcome.reason != null && lastPermanentReason == null) {
                        lastPermanentReason = outcome.reason
                    }
                }
                ParseOutcome.NoStreams -> {
                    TrackLog.d(TAG, "Morphe ${client.id} returned no direct audio URLs for $videoId")
                }
            }
        }
        return null to lastPermanentReason
    }

    /** Resolves direct MP4 video streams using Morphe YouTube Music clients (replaces InnerTubeX video). */
    suspend fun resolveVideoCandidate(
        videoId: String,
        maxHeight: Int,
        skipProfileIds: Set<String> = emptySet(),
    ): VideoStream? {
        val visitorData = runCatching { Innertube.ensureVisitorData() }.getOrNull()
        // For video playback, Android VR reliably provides progressive/adaptive H.264 MP4
        // streams alongside signed-in Android Music Reel and visionOS fallbacks.
        val chosen = preferredClient().toSpoofClient()
        val videoOrder = listOf(
            SpoofClient.ANDROID_VR_1_64,
            SpoofClient.ANDROID_MUSIC_REEL,
            SpoofClient.VISIONOS_1_06,
            SpoofClient.VISIONOS_1_02,
            SpoofClient.ANDROID_MUSIC_NO_SDK,
        )
        val clients = (if (chosen != null) listOf(chosen) + videoOrder.filter { it != chosen } else videoOrder)
            .filter { it.id !in skipProfileIds }
        for (client in clients) {
            val outcome = runCatching { fetchFormats(videoId, client, visitorData) }.getOrNull() ?: continue
            if (outcome !is ParseOutcome.Ok || outcome.videoFormats.isEmpty()) continue
            val (picked, heights) = pickBestVideoFormat(outcome.videoFormats, maxHeight) ?: continue

            rememberMinted(picked.url, videoId, client)
            return VideoStream(
                url = picked.url,
                width = picked.width,
                height = picked.height,
                heights = heights,
                profileId = client.id,
                headers = mapOf("User-Agent" to client.userAgent),
            )
        }
        return null
    }

    internal fun pickBestVideoFormat(
        videoFormats: List<RawFormat>,
        maxHeight: Int,
    ): Pair<RawFormat, List<Int>>? {
        val widescreen = videoFormats.filter {
            it.height > 0 && (it.width <= 0 || it.width.toFloat() / it.height.toFloat() >= 1.2f)
        }
        if (widescreen.isEmpty()) return null
        val pool = widescreen.filter { "mp4" in it.mimeType.lowercase() }.ifEmpty { widescreen }
        val heights = pool.map { it.height }.distinct().sorted()
        val cap = if (maxHeight > 0) maxHeight else 1080
        val targetHeight = pool.filter { it.height <= cap }.maxOfOrNull { it.height }
            ?: pool.minOf { it.height }
        val picked = pool.filter { it.height == targetHeight }
            .maxByOrNull { videoCodecScore(it.mimeType) }
            ?: return null
        return picked to heights
    }

    private fun videoCodecScore(mimeType: String): Int {
        val lower = mimeType.lowercase()
        return when {
            "avc1" in lower -> 400
            "vp9" in lower || "vp09" in lower -> 300
            "av01" in lower -> 100
            else -> 200
        }
    }

    private suspend fun fetchFormats(
        videoId: String,
        client: SpoofClient,
        visitorData: String?,
    ): ParseOutcome {
        val payload = buildRequestPayload(
            videoId = videoId,
            client = client,
            hl = Innertube.currentLanguage,
            gl = Innertube.currentRegion,
            visitorData = visitorData,
            onBehalfOfUser = if (client.canLogin) Innertube.currentDataSyncId() else null,
        )
        val reqBuilder = Request.Builder()
            .url(client.endpoint)
            .header("User-Agent", client.userAgent)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Accept-Language", Innertube.currentLocaleTag)
            .header("X-YouTube-Client-Name", client.clientId)
            .header("X-YouTube-Client-Version", client.clientVersion)
            .post(payload.toString().toRequestBody(mediaTypeJson))

        if (!visitorData.isNullOrBlank()) {
            reqBuilder.header("X-Goog-Visitor-Id", visitorData)
        }
        if (client.canLogin && !Innertube.cookie.isNullOrBlank()) {
            Innertube.sessionAuthHeaders(MUSIC_ORIGIN).forEach { (k, v) ->
                reqBuilder.header(k, v)
            }
        }

        val bodyText = httpClient.newCall(reqBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                if (response.code == 403 || response.code == 429) demote(client)
                throw IOException("HTTP ${response.code}")
            }
            response.body?.string().orEmpty()
        }
        if (bodyText.isBlank()) return ParseOutcome.NoStreams
        return parsePlayerResponse(bodyText, client.wrapInPlayerRequest)
    }

    internal fun buildRequestPayload(
        videoId: String,
        client: SpoofClient,
        hl: String,
        gl: String?,
        visitorData: String?,
        onBehalfOfUser: String?,
    ): JsonObject {
        val playerRequest = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", client.clientName)
                    put("clientVersion", client.clientVersion)
                    put("hl", hl)
                    gl?.let { put("gl", it) }
                    visitorData?.let { put("visitorData", it) }
                    client.deviceMake?.let { put("deviceMake", it) }
                    client.deviceModel?.let { put("deviceModel", it) }
                    put("osName", client.osName)
                    client.osVersion?.let { put("osVersion", it) }
                    client.androidSdkVersion?.let { put("androidSdkVersion", it) }
                }
                putJsonObject("user") {
                    put("lockedSafetyMode", false)
                    onBehalfOfUser?.let { put("onBehalfOfUser", it) }
                }
                putJsonObject("request") {
                    put("useSsl", true)
                }
            }
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }
        return if (client.wrapInPlayerRequest) {
            buildJsonObject {
                put("playerRequest", playerRequest)
                put("disablePlayerResponse", false)
            }
        } else {
            playerRequest
        }
    }

    internal fun parsePlayerResponse(bodyText: String, wrappedInReel: Boolean): ParseOutcome {
        val root = runCatching { json.parseToJsonElement(bodyText).jsonObject }.getOrNull()
            ?: return ParseOutcome.NoStreams
        val response = if (wrappedInReel) {
            root["playerResponse"]?.jsonObject ?: root
        } else {
            root
        }

        val playability = response["playabilityStatus"]?.jsonObject
        val status = playability?.get("status")?.jsonPrimitive?.contentOrNull.orEmpty()
        // Remove Background Playback Restrictions: ignore miniplayer/background restriction flags
        // and only treat hard unplayable statuses as unavailable if streams are absent.
        val streamingData = response["streamingData"]?.jsonObject
        val adaptiveFormats = streamingData?.get("adaptiveFormats")?.jsonArray.orEmpty()
        val legacyFormats = streamingData?.get("formats")?.jsonArray.orEmpty()
        val combinedFormats = adaptiveFormats + legacyFormats

        if (status.isNotBlank() && status != "OK" && combinedFormats.isEmpty()) {
            val reason = playability?.get("reason")?.jsonPrimitive?.contentOrNull
                ?: playability?.get("messages")?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull
            return ParseOutcome.Unplayable(status, reason)
        }

        val loudnessDb = response["playerConfig"]?.jsonObject
            ?.get("audioConfig")?.jsonObject
            ?.get("loudnessDb")?.jsonPrimitive?.doubleOrNull

        val audioFormats = mutableListOf<ExtractedFormat>()
        val videoFormats = mutableListOf<RawFormat>()

        combinedFormats.forEach { entry ->
            val obj = entry as? JsonObject ?: return@forEach
            val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@forEach
            val mimeType = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val bitrateBps = obj["bitrate"]?.jsonPrimitive?.intOrNull
                ?: obj["averageBitrate"]?.jsonPrimitive?.intOrNull
                ?: 0
            val kbps = (bitrateBps / 1000).coerceAtLeast(0)
            val itag = obj["itag"]?.jsonPrimitive?.intOrNull ?: 0

            when {
                mimeType.startsWith("audio/") -> {
                    audioFormats += ExtractedFormat(
                        url = url,
                        kbps = kbps,
                        mimeType = mimeType,
                        itag = itag,
                        loudnessDb = loudnessDb,
                    )
                }
                mimeType.startsWith("video/") -> {
                    val width = obj["width"]?.jsonPrimitive?.intOrNull ?: 0
                    val height = obj["height"]?.jsonPrimitive?.intOrNull ?: 0
                    videoFormats += RawFormat(
                        url = url,
                        kbps = kbps,
                        mimeType = mimeType,
                        itag = itag,
                        width = width,
                        height = height,
                    )
                }
            }
        }

        return if (audioFormats.isEmpty() && videoFormats.isEmpty()) {
            ParseOutcome.NoStreams
        } else {
            ParseOutcome.Ok(audioFormats, videoFormats, loudnessDb)
        }
    }

    internal fun selectFormat(
        formats: List<ExtractedFormat>,
        maxKbps: Int,
        requireM4a: Boolean = false,
    ): ExtractedFormat? {
        if (formats.isEmpty()) return null
        val filtered = if (requireM4a) {
            formats.filter { "mp4" in it.mimeType.lowercase() || "m4a" in it.mimeType.lowercase() }
        } else {
            formats
        }
        val pool = filtered.ifEmpty { if (requireM4a) return null else formats }
        val withinBudget = pool.filter { it.kbps <= maxKbps }
        return if (withinBudget.isNotEmpty()) {
            withinBudget.maxWithOrNull(
                compareBy<ExtractedFormat> { it.kbps }
                    .thenBy { if (!requireM4a && "opus" in it.mimeType.lowercase()) 1 else 0 },
            )
        } else {
            pool.minByOrNull { it.kbps }
        }
    }

    private fun rememberMinted(url: String, videoId: String, client: SpoofClient) {
        if (mintedHeaders.size >= MAX_HEADER_CACHE) mintedHeaders.clear()
        if (mintedTracks.size >= MAX_HEADER_CACHE) mintedTracks.clear()
        mintedHeaders[url] = mapOf("User-Agent" to client.userAgent)
        mintedTracks[url] = videoId to client
    }
}
