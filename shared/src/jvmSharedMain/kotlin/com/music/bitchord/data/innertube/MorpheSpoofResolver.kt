package com.music.bitchord.data.innertube

import com.music.bitchord.data.Http
import com.music.bitchord.data.MonotonicClock
import com.music.bitchord.data.TrackLog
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
 * Automatic YouTube Music stream-spoofing resolver adapted from Morphe's
 * `SpoofVideoStreams` clients (`ANDROID_MUSIC_REEL`, `ANDROID_MUSIC_NO_SDK`,
 * `VISIONOS_1_02`, `ANDROID_VR_1_64`).
 *
 * These clients receive direct un-ciphered `streamingData.adaptiveFormats` URLs
 * without evaluating YouTube player JS or minting WebView PoTokens, avoiding
 * cold-start stalls and reducing battery/CPU usage while keeping signed-in
 * and age/region resilience via automatic multi-client fallback.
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

    internal sealed interface ParseOutcome {
        data class Ok(val formats: List<ExtractedFormat>, val loudnessDb: Double?) : ParseOutcome
        data class Unplayable(val status: String, val reason: String?) : ParseOutcome
        data object NoStreams : ParseOutcome
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val mediaTypeJson = "application/json; charset=utf-8".toMediaType()
    private val httpClient by lazy {
        Http.client.newBuilder()
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val cooledDownUntil = ConcurrentHashMap<SpoofClient, Long>()
    private val mintedHeaders = ConcurrentHashMap<String, Map<String, String>>()

    @Volatile
    private var lastWorkingClient: SpoofClient? = null

    fun headersFor(url: String): Map<String, String>? = mintedHeaders[url]

    /**
     * Marks [client] temporarily deprioritized after a refused/403 probe so subsequent
     * resolutions try healthier spoofed profiles first.
     */
    fun demote(client: SpoofClient) {
        cooledDownUntil[client] = MonotonicClock.nowMs() + CLIENT_COOLDOWN_MS
        if (lastWorkingClient == client) lastWorkingClient = null
    }

    fun orderedClients(preferAuthenticated: Boolean): List<SpoofClient> {
        val now = MonotonicClock.nowMs()
        val base = if (preferAuthenticated) {
            listOf(
                SpoofClient.ANDROID_MUSIC_REEL,
                SpoofClient.ANDROID_MUSIC_NO_SDK,
                SpoofClient.ANDROID_VR_1_64,
                SpoofClient.VISIONOS_1_02,
            )
        } else {
            listOf(
                SpoofClient.ANDROID_VR_1_64,
                SpoofClient.VISIONOS_1_02,
                SpoofClient.ANDROID_MUSIC_REEL,
                SpoofClient.ANDROID_MUSIC_NO_SDK,
            )
        }
        val preferred = lastWorkingClient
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
    ): Pair<SpoofClient, ExtractedFormat>? {
        val signedIn = !Innertube.cookie.isNullOrBlank()
        val visitorData = runCatching { Innertube.ensureVisitorData() }.getOrNull()
        val clients = orderedClients(preferAuthenticated = signedIn).filter { it !in skipClients }
        for (client in clients) {
            val outcome = runCatching { fetchFormats(videoId, client, visitorData) }
                .onFailure { TrackLog.w(TAG, "Morphe ${client.id} failed for $videoId: ${it.message}") }
                .getOrNull()
                ?: continue
            when (outcome) {
                is ParseOutcome.Ok -> {
                    val chosen = selectFormat(outcome.formats, maxKbps, requireM4a) ?: continue
                    rememberHeaders(chosen.url, client)
                    lastWorkingClient = client
                    return client to chosen
                }
                is ParseOutcome.Unplayable -> {
                    TrackLog.d(TAG, "Morphe ${client.id} unplayable ($videoId): ${outcome.status} ${outcome.reason.orEmpty()}")
                }
                ParseOutcome.NoStreams -> {
                    TrackLog.d(TAG, "Morphe ${client.id} returned no direct audio URLs for $videoId")
                }
            }
        }
        return null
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
        if (status.isNotBlank() && status != "OK") {
            val reason = playability?.get("reason")?.jsonPrimitive?.contentOrNull
                ?: playability?.get("messages")?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull
            return ParseOutcome.Unplayable(status, reason)
        }

        val loudnessDb = response["playerConfig"]?.jsonObject
            ?.get("audioConfig")?.jsonObject
            ?.get("loudnessDb")?.jsonPrimitive?.doubleOrNull

        val adaptiveFormats = response["streamingData"]?.jsonObject
            ?.get("adaptiveFormats")?.jsonArray
            ?: return ParseOutcome.NoStreams

        val extracted = adaptiveFormats.mapNotNull { entry ->
            val obj = entry as? JsonObject ?: return@mapNotNull null
            val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val mimeType = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (!mimeType.startsWith("audio/")) return@mapNotNull null
            val bitrateBps = obj["bitrate"]?.jsonPrimitive?.intOrNull
                ?: obj["averageBitrate"]?.jsonPrimitive?.intOrNull
                ?: 0
            val itag = obj["itag"]?.jsonPrimitive?.intOrNull ?: 0
            ExtractedFormat(
                url = url,
                kbps = (bitrateBps / 1000).coerceAtLeast(0),
                mimeType = mimeType,
                itag = itag,
                loudnessDb = loudnessDb,
            )
        }
        return if (extracted.isEmpty()) ParseOutcome.NoStreams else ParseOutcome.Ok(extracted, loudnessDb)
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
            // Prefer Opus/WebM when available at matching tier, keeping MP4 AAC as valid fallback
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

    private fun rememberHeaders(url: String, client: SpoofClient) {
        if (mintedHeaders.size >= MAX_HEADER_CACHE) mintedHeaders.clear()
        mintedHeaders[url] = mapOf("User-Agent" to client.userAgent)
    }
}
