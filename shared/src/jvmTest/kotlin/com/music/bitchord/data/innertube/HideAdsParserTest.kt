package com.music.bitchord.data.innertube

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class HideAdsParserTest {

    @Test
    fun `parseHome and continuation strip morphe ad and promo renderers`() {
        val json = Json.parseToJsonElement(
            """
            {
              "contents": {
                "singleColumnBrowseResultsRenderer": {
                  "tabs": [
                    {
                      "tabRenderer": {
                        "content": {
                          "sectionListRenderer": {
                            "contents": [
                              {
                                "mealbarPromoRenderer": {
                                  "messageTexts": [{ "runs": [{ "text": "Get Music Premium" }] }]
                                }
                              },
                              {
                                "musicCarouselShelfRenderer": {
                                  "header": {
                                    "musicCarouselShelfBasicHeaderRenderer": {
                                      "title": { "runs": [{ "text": "Trending" }] }
                                    }
                                  },
                                  "contents": [
                                    {
                                      "musicResponsiveListItemRenderer": {
                                        "playlistItemData": { "videoId": "vid1" },
                                        "flexColumns": [
                                          { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Track One" }] } } },
                                          { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Artist One" }] } } }
                                        ]
                                      }
                                    }
                                  ]
                                }
                              }
                            ]
                          }
                        }
                      }
                    }
                  ]
                }
              }
            }
            """.trimIndent(),
        )
        val shelves = InnertubeParser.parseHome(json.jsonObject)
        assertEquals(1, shelves.size)
        assertEquals("Trending", shelves.single().title)
        assertEquals(listOf("vid1"), shelves.single().items.map { it.videoId })

        val continuation = Json.parseToJsonElement(
            """
            {
              "continuationContents": {
                "sectionListContinuation": {
                  "contents": [
                    {
                      "statementBannerRenderer": {
                        "musicCarouselShelfRenderer": {
                          "header": {
                            "musicCarouselShelfBasicHeaderRenderer": {
                              "title": { "runs": [{ "text": "Premium Offer" }] }
                            }
                          },
                          "contents": []
                        }
                      }
                    },
                    {
                      "musicShelfRenderer": {
                        "title": { "runs": [{ "text": "Quick picks" }] },
                        "contents": [
                          {
                            "musicResponsiveListItemRenderer": {
                              "playlistItemData": { "videoId": "vid2" },
                              "flexColumns": [
                                { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Track Two" }] } } },
                                { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Artist Two" }] } } }
                              ]
                            }
                          }
                        ]
                      }
                    }
                  ]
                }
              }
            }
            """.trimIndent(),
        )
        val continued = InnertubeParser.parseHomeContinuation(continuation)
        assertEquals(1, continued.size)
        assertEquals("Quick picks", continued.single().title)
    }
}
