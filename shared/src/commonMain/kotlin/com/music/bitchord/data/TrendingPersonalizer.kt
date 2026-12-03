package com.music.bitchord.data

import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import java.util.Locale

/**
 * Region preference used for personalized Trending and Charts shelves on Home.
 */
enum class TrendingRegion(val regionCode: String?, val defaultLabel: String) {
    AUTO(null, "Match listening taste"),
    GLOBAL("ZZ", "Global"),
    US("US", "United States"),
    GB("GB", "United Kingdom"),
    CA("CA", "Canada"),
    AU("AU", "Australia"),
    DE("DE", "Germany"),
    FR("FR", "France"),
    ES("ES", "Spain"),
    BR("BR", "Brazil"),
    JP("JP", "Japan"),
    KR("KR", "South Korea"),
    IN("IN", "India");

    companion object {
        fun fromKey(key: String?): TrendingRegion =
            entries.firstOrNull { it.name == key || it.regionCode == key } ?: AUTO
    }
}

/**
 * Personalizes Home Trending and Charts shelves to the listener's own library
 * and play history so unrequested regional mixes (such as Hindi/Indic tracks
 * for a non-Hindi listener) are suppressed while familiar artists and matching
 * languages surface first.
 */
object TrendingPersonalizer {

    enum class ScriptBucket {
        LATIN,
        INDIC,
        EAST_ASIAN,
        ARABIC,
        CYRILLIC,
    }

    data class TasteProfile(
        val artistNames: Set<String>,
        val allowedScripts: Set<ScriptBucket>,
        val allowsHindiKeywords: Boolean,
        val hasSignals: Boolean,
    ) {
        companion object {
            val EMPTY = TasteProfile(
                artistNames = emptySet(),
                allowedScripts = setOf(ScriptBucket.LATIN),
                allowsHindiKeywords = false,
                hasSignals = false,
            )

            fun fromSongs(songs: List<Song>, extraArtists: Collection<String> = emptyList()): TasteProfile {
                if (songs.isEmpty() && extraArtists.isEmpty()) return EMPTY

                val artists = linkedSetOf<String>()
                val scripts = linkedSetOf(ScriptBucket.LATIN)
                var indicHits = 0
                var eastAsianHits = 0
                var arabicHits = 0
                var cyrillicHits = 0
                var hindiCueHits = 0

                fun scanArtistTokens(raw: String) {
                    raw.split(',', '&', '•', '·', '/')
                        .map { it.trim().lowercase(Locale.ROOT) }
                        .filter { it.length >= 2 }
                        .forEach { artists.add(it) }
                }

                extraArtists.forEach(::scanArtistTokens)

                songs.forEach { song ->
                    scanArtistTokens(song.artist)
                    val text = "${song.title} ${song.artist}"
                    val detected = detectScripts(text)
                    if (ScriptBucket.INDIC in detected) indicHits++
                    if (ScriptBucket.EAST_ASIAN in detected) eastAsianHits++
                    if (ScriptBucket.ARABIC in detected) arabicHits++
                    if (ScriptBucket.CYRILLIC in detected) cyrillicHits++
                    if (hasStrongHindiOrIndianCue(text)) hindiCueHits++
                }

                // Require either multiple Indic-cued tracks or a non-trivial share so
                // one accidental click doesn't permanently flood Trending with Hindi.
                val total = songs.size.coerceAtLeast(1)
                val allowsHindi = indicHits >= 2 || hindiCueHits >= 2 ||
                    (total <= 4 && (indicHits > 0 || hindiCueHits > 0))
                if (allowsHindi || indicHits > 0 && total <= 4) scripts.add(ScriptBucket.INDIC)
                if (eastAsianHits >= 1) scripts.add(ScriptBucket.EAST_ASIAN)
                if (arabicHits >= 1) scripts.add(ScriptBucket.ARABIC)
                if (cyrillicHits >= 1) scripts.add(ScriptBucket.CYRILLIC)

                return TasteProfile(
                    artistNames = artists,
                    allowedScripts = scripts,
                    allowsHindiKeywords = allowsHindi,
                    hasSignals = songs.isNotEmpty() || artists.isNotEmpty(),
                )
            }
        }
    }

    /**
     * Picks the `gl` country code to ask YouTube Music for on Home / Charts.
     */
    fun resolveBrowseRegion(
        preference: TrendingRegion,
        deviceRegion: String,
        taste: TasteProfile,
    ): String? {
        if (preference != TrendingRegion.AUTO) return preference.regionCode
        // When device location is India (or similar high-regional-mix locales)
        // and the listener's library/history has no Hindi/Indic taste, request
        // Global/US-aligned Trending/Charts instead of pure device-country charts.
        val upperDevice = deviceRegion.uppercase(Locale.ROOT)
        if (upperDevice == "IN" && taste.hasSignals && !taste.allowsHindiKeywords && ScriptBucket.INDIC !in taste.allowedScripts) {
            return TrendingRegion.GLOBAL.regionCode
        }
        return null
    }

    fun isTrendingShelfTitle(title: String): Boolean {
        val lower = title.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return false
        if (lower.contains("top picks") || lower.contains("listen again") || lower.contains("quick picks")) {
            return false
        }
        return lower.contains("trending") ||
            lower.contains("charts") ||
            lower.contains("top music videos") ||
            lower.contains("top songs") ||
            lower.contains("top 100")
    }

    fun personalize(
        shelves: List<HomeShelf>,
        taste: TasteProfile,
        region: TrendingRegion = TrendingRegion.AUTO,
    ): List<HomeShelf> = shelves.mapNotNull { shelf ->
        personalizeShelf(shelf, taste, region)
    }

    fun personalizeShelf(
        shelf: HomeShelf,
        taste: TasteProfile,
        region: TrendingRegion = TrendingRegion.AUTO,
    ): HomeShelf? {
        if (!isTrendingShelfTitle(shelf.title)) return shelf
        // Explicit India override intentionally lets Indian Trending through unfiltered.
        if (region == TrendingRegion.IN) return shelf

        val scored = shelf.items.mapIndexedNotNull { index, item ->
            val combined = "${item.title} ${item.subtitle}"
            val itemScripts = detectScripts(combined)
            val artistHit = matchesTasteArtist(item, taste)

            // Reject unrequested Indic script or strong Romanized Hindi/Bollywood
            // tracks unless the listener's own library/history contains them.
            val isIndic = ScriptBucket.INDIC in itemScripts
            val isHindiCue = hasStrongHindiOrIndianCue(combined)
            if (!artistHit) {
                if (isIndic && ScriptBucket.INDIC !in taste.allowedScripts) return@mapIndexedNotNull null
                if (isHindiCue && !taste.allowsHindiKeywords) return@mapIndexedNotNull null
                if (region == TrendingRegion.AUTO) {
                    val unrequestedNonLatin = itemScripts.any {
                        it != ScriptBucket.LATIN && it !in taste.allowedScripts
                    }
                    if (unrequestedNonLatin && taste.hasSignals) return@mapIndexedNotNull null
                }
            }

            val score = (if (artistHit) 1000 else 0) - index
            ScoredItem(item, score)
        }

        if (scored.isEmpty()) return null
        val reordered = scored.sortedByDescending { it.score }.map { it.item }
        return shelf.copy(items = reordered)
    }

    private data class ScoredItem(val item: ShelfItem, val score: Int)

    private fun matchesTasteArtist(item: ShelfItem, taste: TasteProfile): Boolean {
        if (taste.artistNames.isEmpty()) return false
        val subtitleTokens = item.subtitle
            .split(',', '&', '•', '·', '/')
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.length >= 2 }
        if (subtitleTokens.any { it in taste.artistNames }) return true
        val lowerTitle = item.title.lowercase(Locale.ROOT)
        return taste.artistNames.any { artist ->
            artist.length >= 4 && lowerTitle.contains(artist)
        }
    }

    fun detectScripts(text: String): Set<ScriptBucket> {
        val buckets = linkedSetOf<ScriptBucket>()
        text.forEach { ch ->
            when (ch.code) {
                in 0x0900..0x0D7F -> buckets.add(ScriptBucket.INDIC)
                in 0x3040..0x30FF, in 0x4E00..0x9FFF, in 0xAC00..0xD7AF -> buckets.add(ScriptBucket.EAST_ASIAN)
                in 0x0600..0x06FF, in 0x0750..0x077F -> buckets.add(ScriptBucket.ARABIC)
                in 0x0400..0x04FF -> buckets.add(ScriptBucket.CYRILLIC)
            }
        }
        return buckets
    }

    fun hasStrongHindiOrIndianCue(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        if (HINDI_LABEL_OR_ARTIST_CUES.any { cue -> lower.contains(cue) }) return true
        val words = lower.split(WORD_SPLIT_REGEX).filter { it.isNotEmpty() }.toSet()
        return words.any { it in ROMANIZED_HINDI_WORDS }
    }

    private val WORD_SPLIT_REGEX = Regex("[^a-z0-9]+")

    private val ROMANIZED_HINDI_WORDS = setOf(
        "ishq", "pyar", "pyaar", "mohabbat", "aashiqui", "bewafa", "zindagi",
        "humsafar", "sajna", "yaara", "maharani", "raanjhana", "channa", "saiyaan",
        "naina", "sanam", "pardesi", "khuda", "rabba", "dilbar", "tumhare",
        "meri", "tera", "teri", "mere", "mera", "dil", "duniya", "chandni",
        "deewana", "deewani", "tujhe", "mujhe", "humdard", "bollywood",
        "punjabi", "bhojpuri", "haryanvi", "ghazal", "qawwali", "bhajan",
    )

    private val HINDI_LABEL_OR_ARTIST_CUES = listOf(
        "t-series", "t series", "zee music", "tips official", "saregama",
        "yrf", "sony music india", "yrf music", "arijit singh", "shreya ghoshal",
        "neha kakkar", "diljit dosanjh", "badshah", "yo yo honey singh",
        "karan aujla", "ap dhillon", "sidhu moose wala", "jubin nautiyal",
        "anirudh ravichander", "a.r. rahman", "atif aslam", "darshan raval",
        "armaan malik", "b praak", "guru randhawa", "vishal-shekhar",
        "sachin-jigar", "pritam", "sonu nigam", "udit narayan", "alka yagnik",
        "lata mangeshkar", "kishore kumar", "hindi ", "from \"",
    )
}
