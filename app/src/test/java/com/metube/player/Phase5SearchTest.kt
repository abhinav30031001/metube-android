package com.metube.player

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.metube.player.data.model.SearchResultItem
import com.metube.player.data.network.SearchDuration
import com.metube.player.data.network.SearchFeature
import com.metube.player.data.network.SearchFilterParamsEncoder
import com.metube.player.data.network.SearchFiltersState
import com.metube.player.data.network.SearchResultType
import com.metube.player.data.network.SearchSortBy
import com.metube.player.data.network.SearchUploadDate
import com.metube.player.data.network.YouTubeVideoExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase5SearchTest {

    private val gson = Gson()

    @Test
    fun `SearchFilterParamsEncoder returns null for default and encodes Type Video cleanly`() {
        assertNull(SearchFilterParamsEncoder.encode(SearchFiltersState()))

        val videoOnly = SearchFilterParamsEncoder.encode(
            SearchFiltersState(type = SearchResultType.VIDEO)
        )
        assertEquals("EgIQAQ%3D%3D", videoOnly)

        val complex = SearchFilterParamsEncoder.encode(
            SearchFiltersState(
                sortBy = SearchSortBy.VIEW_COUNT,
                type = SearchResultType.VIDEO,
                uploadDate = SearchUploadDate.THIS_WEEK,
                duration = SearchDuration.SHORT,
                features = setOf(SearchFeature.FOUR_K)
            )
        )
        assertTrue(!complex.isNullOrBlank())
    }

    @Test
    fun `parseSearchPageJson extracts mixed video, channel, playlist, and Shorts shelf`() {
        val sample = """
            {
              "contents": {
                "twoColumnSearchResultsRenderer": {
                  "primaryContents": {
                    "sectionListRenderer": {
                      "contents": [
                        {
                          "itemSectionRenderer": {
                            "contents": [
                              {
                                "channelRenderer": {
                                  "channelId": "UCchannel123",
                                  "title": { "simpleText": "Android Developers" },
                                  "thumbnail": { "thumbnails": [{ "url": "//yt3.ggpht.com/and.jpg" }] },
                                  "videoCountText": { "simpleText": "@AndroidDevelopers" },
                                  "subscriberCountText": { "simpleText": "1.3M subscribers" },
                                  "ownerBadges": [{ "metadataBadgeRenderer": { "style": "BADGE_STYLE_TYPE_VERIFIED" } }]
                                }
                              },
                              {
                                "videoRenderer": {
                                  "videoId": "searchVid01",
                                  "title": { "runs": [{ "text": "Compose Search UI" }] },
                                  "ownerText": { "runs": [{ "text": "Android Developers" }] },
                                  "lengthText": { "simpleText": "10:15" }
                                }
                              },
                              {
                                "playlistRenderer": {
                                  "playlistId": "PL123456",
                                  "title": { "simpleText": "Jetpack Compose Series" },
                                  "videoCount": "14",
                                  "shortBylineText": { "runs": [{ "text": "Android Developers" }] },
                                  "thumbnails": [{ "thumbnails": [{ "url": "https://i.ytimg.com/vi/searchVid01/hqdefault.jpg" }] }]
                                }
                              },
                              {
                                "reelShelfRenderer": {
                                  "items": [
                                    {
                                      "reelItemRenderer": {
                                        "videoId": "shortVid001",
                                        "headline": { "simpleText": "Quick Tip" },
                                        "viewCountText": { "simpleText": "90K views" }
                                      }
                                    }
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
            }
        """.trimIndent()

        val root = gson.fromJson(sample, JsonObject::class.java)
        val page = YouTubeVideoExtractor.parseSearchPageJson(root)

        assertEquals(4, page.items.size)
        assertTrue(page.items[0] is SearchResultItem.ChannelResult)
        val ch = (page.items[0] as SearchResultItem.ChannelResult).channel
        assertEquals("UCchannel123", ch.id)
        assertTrue(ch.verified)

        assertTrue(page.items[1] is SearchResultItem.VideoResult)
        assertTrue(page.items[2] is SearchResultItem.PlaylistResult)
        val pl = (page.items[2] as SearchResultItem.PlaylistResult).playlist
        assertEquals("14 videos", pl.videoCountText)

        assertTrue(page.items[3] is SearchResultItem.ShortsShelfResult)
    }
}
