package com.metube.player

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.metube.player.data.local.ImportMode
import com.metube.player.data.local.LibraryData
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.VideoItem
import com.metube.player.data.network.YouTubeVideoExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase2WatchPageTest {

    private val gson = Gson()

    @Test
    fun `parseVideoDetailsJson extracts owner, views, date, like count, and chapters`() {
        val sample = """
            {
              "contents": {
                "twoColumnWatchNextResults": {
                  "results": {
                    "results": {
                      "contents": [
                        {
                          "videoPrimaryInfoRenderer": {
                            "viewCount": { "videoViewCountRenderer": { "shortViewCount": { "simpleText": "2.4M views" } } },
                            "relativeDateText": { "simpleText": "2 days ago" },
                            "videoActions": {
                              "menuRenderer": {
                                "topLevelButtons": [
                                  {
                                    "segmentedLikeDislikeButtonViewModel": {
                                      "likeButtonViewModel": {
                                        "likeButtonViewModel": {
                                          "toggleButtonViewModel": {
                                            "toggleButtonViewModel": {
                                              "defaultButtonViewModel": {
                                                "buttonViewModel": { "title": "84K" }
                                              }
                                            }
                                          }
                                        }
                                      }
                                    }
                                  }
                                ]
                              }
                            }
                          }
                        },
                        {
                          "videoSecondaryInfoRenderer": {
                            "owner": {
                              "videoOwnerRenderer": {
                                "title": {
                                  "runs": [{
                                    "text": "Fireship",
                                    "navigationEndpoint": { "browseEndpoint": { "browseId": "UCsBjURrPoezykLs9EqgamOA" } }
                                  }]
                                },
                                "thumbnail": { "thumbnails": [{ "url": "//yt3.ggpht.com/fireship.jpg" }] },
                                "subscriberCountText": { "simpleText": "3.1M subscribers" },
                                "badges": [{ "metadataBadgeRenderer": { "style": "BADGE_STYLE_TYPE_VERIFIED" } }]
                              }
                            },
                            "attributedDescription": {
                              "content": "0:00 Intro\n1:30 Deep Dive\nCheck https://example.com"
                            }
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
        val details = YouTubeVideoExtractor.parseVideoDetailsJson(root)

        assertEquals("2.4M views", details.viewCountText)
        assertEquals("2 days ago", details.publishedText)
        assertEquals("84K", details.likeCountText)
        assertEquals("Fireship", details.channelName)
        assertEquals("UCsBjURrPoezykLs9EqgamOA", details.channelId)
        assertEquals("https://yt3.ggpht.com/fireship.jpg", details.channelThumbnailUrl)
        assertEquals("3.1M subscribers", details.subscriberCountText)
        assertTrue(details.channelVerified)
        assertEquals(2, details.chapters.size)
    }

    @Test
    fun `LibraryStore like and dislike are mutually exclusive and notifPrefs normalize`() {
        val v = VideoItem("vidPhase200", "Watch Page Test", "TestChannel")
        assertTrue(LibraryStore.toggleLike(v))
        assertTrue(LibraryStore.isLiked(v.id))
        assertFalse(LibraryStore.isDisliked(v.id))

        assertTrue(LibraryStore.toggleDislike(v.id))
        assertTrue(LibraryStore.isDisliked(v.id))
        assertFalse(LibraryStore.isLiked(v.id))

        LibraryStore.setNotifPref("UCtest123", "all")
        assertEquals("ALL", LibraryStore.getNotifPref("UCtest123"))
        assertEquals("PERSONALIZED", LibraryStore.getNotifPref("UCunknown"))
    }

    @Test
    fun `LibraryStore importBackupJson handles null dislikedVideoIds and channelNotifPrefs`() {
        val legacy = LibraryData(
            watchLater = listOf(VideoItem("vidPhase201", "Legacy Video", "Channel")),
            dislikedVideoIds = null,
            channelNotifPrefs = null
        )
        val res = LibraryStore.importBackupJson(gson.toJson(legacy), ImportMode.REPLACE)
        assertNotNull(res)
        assertEquals(1, res!!.watchLaterCount)
    }
}
