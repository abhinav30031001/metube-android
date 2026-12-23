package com.metube.player

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.metube.player.data.network.YouTubeVideoExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase3CommentsTest {

    private val gson = Gson()

    @Test
    fun `parseCommentsJson extracts entity payloads, badges, sort options, and reply tokens`() {
        val sample = """
            {
              "onResponseReceivedEndpoints": [
                {
                  "reloadContinuationItemsCommand": {
                    "continuationItems": [
                      {
                        "commentsHeaderRenderer": {
                          "sortMenu": {
                            "sortFilterSubMenuRenderer": {
                              "subMenuItems": [
                                {
                                  "title": "Top comments",
                                  "serviceEndpoint": { "continuationCommand": { "token": "tok_top" } }
                                },
                                {
                                  "title": "Newest first",
                                  "serviceEndpoint": { "continuationCommand": { "token": "tok_newest" } }
                                }
                              ]
                            }
                          }
                        }
                      },
                      {
                        "commentThreadRenderer": {
                          "commentViewModel": {
                            "commentViewModel": {
                              "commentId": "Ugx123",
                              "pinnedText": "Pinned by creator"
                            }
                          },
                          "replies": {
                            "commentRepliesRenderer": {
                              "contents": [
                                {
                                  "continuationItemRenderer": {
                                    "continuationEndpoint": {
                                      "continuationCommand": { "token": "reply_tok_1" }
                                    }
                                  }
                                }
                              ]
                            }
                          }
                        }
                      },
                      {
                        "continuationItemRenderer": {
                          "continuationEndpoint": {
                            "continuationCommand": { "token": "next_comments_tok" }
                          }
                        }
                      }
                    ]
                  }
                }
              ],
              "frameworkUpdates": {
                "entityBatchUpdate": {
                  "mutations": [
                    {
                      "payload": {
                        "commentEntityPayload": {
                          "properties": {
                            "commentId": "Ugx123",
                            "content": { "content": "Check 1:25 @ChannelHandle!" },
                            "publishedTime": "1 hour ago"
                          },
                          "author": {
                            "displayName": "@Creator",
                            "avatarThumbnailUrl": "//yt3.ggpht.com/c_avatar.jpg",
                            "channelId": "UCcreator1",
                            "isCreator": true,
                            "sponsorBadgeA11y": "Member (1 year)"
                          },
                          "toolbar": {
                            "likeCountNotliked": "420",
                            "replyCount": "5",
                            "heartActiveTooltip": "Hearted by Creator"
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
        val page = YouTubeVideoExtractor.parseCommentsJson(root)

        assertEquals(2, page.sortOptions.size)
        assertEquals("Newest first", page.sortOptions[1].label)
        assertEquals("tok_newest", page.sortOptions[1].token)

        assertEquals(1, page.comments.size)
        val c = page.comments.first()
        assertEquals("Ugx123", c.id)
        assertEquals("@Creator", c.author)
        assertEquals("https://yt3.ggpht.com/c_avatar.jpg", c.authorThumbnailUrl)
        assertEquals("UCcreator1", c.authorChannelId)
        assertTrue(c.isCreator)
        assertTrue(c.isPinned)
        assertTrue(c.isHearted)
        assertEquals("Member (1 year)", c.memberBadge)
        assertEquals("reply_tok_1", c.replyToken)
        assertEquals("420", c.likeCountText)
        assertEquals("5", c.replyCountText)
        assertEquals("next_comments_tok", page.continuationToken)
    }

    @Test
    fun `parseCommentsJson detects disabled comments message`() {
        val sample = """
            {
              "onResponseReceivedEndpoints": [{
                "reloadContinuationItemsCommand": {
                  "continuationItems": [{
                    "messageRenderer": {
                      "text": { "runs": [{ "text": "Comments are turned off." }] }
                    }
                  }]
                }
              }]
            }
        """.trimIndent()
        val root = gson.fromJson(sample, JsonObject::class.java)
        val page = YouTubeVideoExtractor.parseCommentsJson(root)
        assertTrue(page.commentsDisabled)
        assertTrue(page.comments.isEmpty())
    }
}
