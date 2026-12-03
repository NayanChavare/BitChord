package com.music.bitchord.data

import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrendingPersonalizerTest {

    private fun song(id: String, title: String, artist: String) = Song(
        videoId = id,
        title = title,
        artist = artist,
        durationText = "3:30",
        thumbnailUrl = null,
    )

    private fun item(id: String, title: String, subtitle: String) = ShelfItem(
        title = title,
        subtitle = subtitle,
        thumbnailUrl = null,
        videoId = id,
        browseId = null,
    )

    @Test
    fun `filters hindi tracks from trending when listener has english only taste`() {
        val taste = TrendingPersonalizer.TasteProfile.fromSongs(
            songs = listOf(
                song("e1", "Blinding Lights", "The Weeknd"),
                song("e2", "Midnight City", "M83"),
                song("e3", "Espresso", "Sabrina Carpenter"),
            ),
        )
        val shelves = listOf(
            HomeShelf(
                title = "Trending songs",
                items = listOf(
                    item("h1", "Kesariya", "Arijit Singh"),
                    item("e4", "Starboy", "The Weeknd"),
                    item("h2", "दिल बेचारा", "Pritam"),
                    item("e5", "Birds of a Feather", "Billie Eilish"),
                ),
            ),
            HomeShelf(
                title = "Quick picks",
                items = listOf(
                    item("q1", "Ishq Risk", "Rahat Fateh Ali Khan"),
                ),
            ),
        )

        val personalized = TrendingPersonalizer.personalize(shelves, taste, TrendingRegion.AUTO)
        assertEquals(2, personalized.size)
        assertEquals(listOf("e4", "e5"), personalized[0].items.map { it.videoId })
        // Personal non-trending shelves stay untouched.
        assertEquals(listOf("q1"), personalized[1].items.map { it.videoId })
    }

    @Test
    fun `keeps hindi trending tracks when listener actively listens to hindi music`() {
        val taste = TrendingPersonalizer.TasteProfile.fromSongs(
            songs = listOf(
                song("h1", "Tum Hi Ho", "Arijit Singh"),
                song("h2", "Channa Mereya", "Arijit Singh • Pritam"),
                song("e1", "Starboy", "The Weeknd"),
            ),
        )
        val trending = HomeShelf(
            title = "Trending",
            items = listOf(
                item("e2", "Espresso", "Sabrina Carpenter"),
                item("h3", "Kesariya", "Arijit Singh"),
            ),
        )

        val personalized = TrendingPersonalizer.personalize(listOf(trending), taste, TrendingRegion.AUTO)
        assertEquals(listOf("h3", "e2"), personalized.single().items.map { it.videoId })
    }

    @Test
    fun `explicit region override routes browse region cleanly`() {
        val englishOnly = TrendingPersonalizer.TasteProfile.fromSongs(
            listOf(song("e1", "Instant Crush", "Daft Punk")),
        )
        assertEquals(
            "ZZ",
            TrendingPersonalizer.resolveBrowseRegion(TrendingRegion.AUTO, "IN", englishOnly),
        )
        assertNull(
            TrendingPersonalizer.resolveBrowseRegion(TrendingRegion.AUTO, "US", englishOnly),
        )
        assertEquals(
            "JP",
            TrendingPersonalizer.resolveBrowseRegion(TrendingRegion.JP, "IN", englishOnly),
        )
    }
}
