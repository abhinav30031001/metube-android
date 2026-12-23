package com.metube.player

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.ChannelItem
import com.metube.player.data.network.YouTubeVideoExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase4ChannelTest {

    private val gson = Gson()

    @Test
    fun `parseChannelPageJson extracts pageHeaderRenderer, dynamic tabs, sort chips, and videos`() {
        val sample = """
            {
              "header": {
                "pageHeaderRenderer": {
                  "pageTitle": "Veritasium",
                  "content": {
                    "pageHeaderViewModel": {
                      "title": {
                        "dynamicTextViewModel": {
                          "text": { "content": "Veritasium", "attachmentRuns": [{}] }
                        }
                      },
                      "image": {
                        "decoratedAvatarViewModel": {
                          "avatar": {
                            "avatarViewModel": {
                              "image": { "sources": [{ "url": "//yt3.ggpht.com/veritasium.jpg" }] }
                            }
                          }
                        }
                      },
                      "banner": {
                        "imageBannerViewModel": {
                          "image": { "sources": [{ "url": "https://yt3.googleusercontent.com/banner.jpg" }] }
                        }
                      },
                      "metadata": {
                        "contentMetadataViewModel": {
                          "metadataRows": [
                            { "metadataParts": [{ "text": { "content": "@veritasium" } }] },
                            {
                              "metadataParts": [
                                { "text": { "content": "16.5M subscribers" } },
                                { "text": { "content": "410 videos" } }
                              ]
                            }
                          ]
                        }
                      },
                      "description": {
                        "descriptionPreviewViewModel": {
                          "description": { "content": "An element of truth" }
                        }
                      }
                    }
                  }
                }
              },
              "contents": {
                "twoColumnBrowseResultsRenderer": {
                  "tabs": [
                    {
                      "tabRenderer": {
                        "title": "Home",
                        "endpoint": { "browseEndpoint": { "browseId": "UCHnyfMqiRRG1u-2MsSQLbXA", "params": "Eghob21l" } }
                      }
                    },
                    {
                      "tabRenderer": {
                        "title": "Videos",
                        "endpoint": { "browseEndpoint": { "browseId": "UCHnyfMqiRRG1u-2MsSQLbXA", "params": "EgZ2aWRlb3M" } },
                        "content": {
                          "richGridRenderer": {
                            "header": {
                              "feedFilterChipBarRenderer": {
                                "contents": [
                                  { "chipCloudChipRenderer": { "text": { "simpleText": "Latest" }, "navigationEndpoint": { "continuationCommand": { "token": "tok_latest" } } } },
                                  { "chipCloudChipRenderer": { "text": { "simpleText": "Popular" }, "navigationEndpoint": { "continuationCommand": { "token": "tok_popular" } } } }
                                ]
                              }
                            },
                            "contents": [
                              {
                                "richItemRenderer": {
                                  "content": {
                                    "videoRenderer": {
                                      "videoId": "veritas1234",
                                      "title": { "runs": [{ "text": "Why No One Can Solve This" }] },
                                      "lengthText": { "simpleText": "22:10" }
                                    }
                                  }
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
        """.trimIndent()

        val root = gson.fromJson(sample, JsonObject::class.java)
        val res = YouTubeVideoExtractor.parseChannelPageJson(root, fallbackId = "UCHnyfMqiRRG1u-2MsSQLbXA")

        assertEquals("Veritasium", res.channel.name)
        assertEquals("@veritasium", res.channel.handle)
        assertEquals("16.5M subscribers", res.channel.subscriberCountText)
        assertEquals("410 videos", res.channel.videoCountText)
        assertEquals("https://yt3.ggpht.com/veritasium.jpg", res.channel.thumbnailUrl)
        assertEquals("https://yt3.googleusercontent.com/banner.jpg", res.channel.bannerUrl)
        assertTrue(res.channel.verified)

        assertEquals(2, res.tabs.size)
        assertEquals("Videos", res.tabs[1].title)
        assertEquals("EgZ2aWRlb3M", res.tabs[1].params)

        assertEquals(2, res.sortChips.size)
        assertEquals("Popular", res.sortChips[1].label)

        assertEquals(1, res.videos.size)
        assertEquals("veritas1234", res.videos.first().id)
    }

    @Test
    fun `LibraryStore subscription identity matches by channel ID and migrates legacy entries`() {
        val legacy = ChannelItem(id = "Veritasium", name = "Veritasium")
        assertTrue(LibraryStore.toggleSubscription(legacy))
        assertTrue(LibraryStore.isSubscribed("Veritasium"))

        val resolved = ChannelItem(id = "UCHnyfMqiRRG1u-2MsSQLbXA", name = "Veritasium", handle = "@veritasium")
        LibraryStore.migrateSubscriptionChannel(resolved)
        assertTrue(LibraryStore.isSubscribed("UCHnyfMqiRRG1u-2MsSQLbXA"))

        // Toggling off by UC id removes it cleanly
        assertFalse(LibraryStore.toggleSubscription(resolved))
        assertFalse(LibraryStore.isSubscribed("UCHnyfMqiRRG1u-2MsSQLbXA"))
    }
}
