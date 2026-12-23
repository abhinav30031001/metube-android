package com.metube.player

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.metube.player.data.local.ImportMode
import com.metube.player.data.local.LibraryData
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.model.ChannelItem
import com.metube.player.data.model.VideoItem
import com.metube.player.data.model.WatchProgress
import com.metube.player.data.network.RecommendationRanker
import com.metube.player.data.network.YouTubeVideoExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase1HomeAndCardsTest {

    private val gson = Gson()

    @Test
    fun `parseHomeFeedJson extracts videos with avatars, chips, shorts shelf, and continuation`() {
        val sampleJson = """
            {
              "contents": {
                "twoColumnBrowseResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "content": {
                        "richGridRenderer": {
                          "header": {
                            "feedFilterChipBarRenderer": {
                              "contents": [
                                { "chipCloudChipRenderer": { "text": { "simpleText": "All" } } },
                                {
                                  "chipCloudChipRenderer": {
                                    "text": { "simpleText": "Gaming" },
                                    "navigationEndpoint": { "continuationCommand": { "token": "chip_tok_gaming" } }
                                  }
                                }
                              ]
                            }
                          },
                          "contents": [
                            {
                              "richItemRenderer": {
                                "content": {
                                  "videoRenderer": {
                                    "videoId": "dQw4w9WgXcQ",
                                    "title": { "runs": [{ "text": "Kotlin Compose Tips" }] },
                                    "ownerText": {
                                      "runs": [{
                                        "text": "Android Dev",
                                        "navigationEndpoint": { "browseEndpoint": { "browseId": "UCandroid123" } }
                                      }]
                                    },
                                    "channelThumbnailSupportedRenderers": {
                                      "channelThumbnailWithLinkRenderer": {
                                        "thumbnail": { "thumbnails": [{ "url": "//yt3.ggpht.com/avatar1.jpg" }] }
                                      }
                                    },
                                    "lengthText": { "simpleText": "12:34" },
                                    "shortViewCountText": { "simpleText": "1.2M views" },
                                    "publishedTimeText": { "simpleText": "3 days ago" },
                                    "badges": [{ "metadataBadgeRenderer": { "label": "4K" } }]
                                  }
                                }
                              }
                            },
                            {
                              "richSectionRenderer": {
                                "content": {
                                  "reelShelfRenderer": {
                                    "items": [
                                      {
                                        "shortsLockupViewModel": {
                                          "onTap": { "innertubeCommand": { "reelWatchEndpoint": { "videoId": "abcdefghijk" } } },
                                          "overlayMetadata": {
                                            "primaryText": { "content": "Quick Short" },
                                            "secondaryText": { "content": "500K views" }
                                          },
                                          "thumbnail": { "sources": [{ "url": "https://i.ytimg.com/vi/abcdefghijk/hqdefault.jpg" }] }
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
                                  "continuationCommand": { "token": "home_next_page_tok" }
                                }
                              }
                            }
                          ]
                        }
                      }
                    }
                  }]
                }
              }
            }
        """.trimIndent()

        val root = gson.fromJson(sampleJson, JsonObject::class.java)
        val result = YouTubeVideoExtractor.parseHomeFeedJson(root)

        assertEquals(1, result.videos.size)
        val v = result.videos.first()
        assertEquals("dQw4w9WgXcQ", v.id)
        assertEquals("Kotlin Compose Tips", v.title)
        assertEquals("UCandroid123", v.channelId)
        assertEquals("https://yt3.ggpht.com/avatar1.jpg", v.channelThumbnailUrl)
        assertEquals("12:34", v.durationText)
        assertTrue(v.badges.contains("4K"))

        assertEquals(2, result.chips.size)
        assertEquals("Gaming", result.chips[1].label)
        assertEquals("chip_tok_gaming", result.chips[1].continuationToken)

        assertEquals(1, result.shorts.size)
        assertEquals("abcdefghijk", result.shorts.first().id)
        assertTrue(result.shorts.first().isShort)

        assertEquals("home_next_page_tok", result.continuationToken)
    }

    @Test
    fun `RecommendationRanker filters hidden videos and boosts subscribed channels`() {
        val v1 = VideoItem("vid11111111", "Random Cooking Video", "Chef", channelId = "UCchef")
        val v2 = VideoItem("vid22222222", "Kotlin Coroutines Deep Dive", "Sub Channel", channelId = "UCsub")
        val v3 = VideoItem("vid33333333", "Blocked Channel Video", "Spammer", channelId = "UCspam")
        val v4 = VideoItem("vid44444444", "Not Interested Video", "Other", channelId = "UCother")

        val ranked = RecommendationRanker.rankForYou(
            videos = listOf(v1, v2, v3, v4),
            history = listOf(VideoItem("hist1111111", "Kotlin Flows Guide", "Sub Channel", channelId = "UCsub")),
            liked = emptyList(),
            subscriptions = listOf(ChannelItem("UCsub", "Sub Channel")),
            notInterestedIds = setOf("vid44444444"),
            blockedChannels = setOf("ucspam")
        )

        assertEquals(2, ranked.size)
        assertEquals("vid22222222", ranked.first().id)
        assertFalse(ranked.any { it.id == "vid33333333" || it.id == "vid44444444" })
    }

    @Test
    fun `LibraryStore imports backup with null feedback lists safely`() {
        val legacy = LibraryData(
            watchLater = listOf(VideoItem("abc12345678", "Test Video", "Test Channel")),
            subscriptions = null,
            history = null,
            likedVideos = null,
            notInterestedVideoIds = null,
            blockedChannelIds = null
        )
        val result = LibraryStore.importBackupJson(gson.toJson(legacy), ImportMode.REPLACE)
        assertNotNull(result)
        assertEquals(1, result!!.watchLaterCount)
    }

    @Test
    fun `RecommendationRanker applies time decay, watchProgress, diversity cap, and local suggestions`() {
        val now = 1_700_000_000_000L
        val recentHist = VideoItem("h1", "Chess Endgame Tactics", "GM Channel", channelId = "UCgm")
        val oldHist = VideoItem("h2", "Gardening Tips", "Garden Channel", channelId = "UCgarden")
        val history = listOf(recentHist, oldHist)
        val timestamps = mapOf(
            "h1" to (now - 3_600_000L),
            "h2" to (now - 45L * 86_400_000L)
        )
        val progress = mapOf(
            "h1" to WatchProgress("h1", positionMs = 90_000L, durationMs = 100_000L)
        )

        val anchors = RecommendationRanker.pickAnchorVideoIds(history, emptyList(), progress, maxAnchors = 1)
        assertEquals(listOf("h1"), anchors)

        val chips = RecommendationRanker.extractTopicChips(history, historyTimestamps = timestamps, watchProgress = progress, nowMs = now)
        assertTrue(chips.any { it.equals("Chess", ignoreCase = true) })

        val localSugs = RecommendationRanker.localSuggestions(
            query = "gm",
            searchHistory = listOf("chess openings"),
            subscriptions = listOf(ChannelItem("UCgm", "GM Channel")),
            history = history
        )
        assertTrue(localSugs.any { it == "GM Channel" })

        val candidates = listOf(
            VideoItem("c1", "Chess Opening 1", "GM Channel", channelId = "UCgm"),
            VideoItem("c2", "Chess Opening 2", "GM Channel", channelId = "UCgm"),
            VideoItem("c3", "Chess Opening 3", "GM Channel", channelId = "UCgm"),
            VideoItem("c4", "Chess Strategy", "Other Chess", channelId = "UCother"),
            VideoItem("c5", "Disliked Video", "Other", channelId = "UCx")
        )
        val ranked = RecommendationRanker.rankForYou(
            videos = candidates,
            history = history,
            liked = emptyList(),
            subscriptions = listOf(ChannelItem("UCgm", "GM Channel")),
            notInterestedIds = emptySet(),
            blockedChannels = emptySet(),
            dislikedIds = setOf("c5"),
            historyTimestamps = timestamps,
            watchProgress = progress,
            nowMs = now
        )
        assertFalse(ranked.any { it.id == "c5" })
        // Channel diversity cap: GM Channel should appear at most twice before c4
        val firstThreeChannels = ranked.take(3).map { it.channelId }
        assertTrue(firstThreeChannels.count { it == "UCgm" } <= 2)
    }

    @Test
    fun `RecommendationRanker supports fuzzy suggestions, negative keywords, impression fatigue, and continue watching`() {
        val v1 = VideoItem("cw1", "System Design Interview", "TechPrep", channelId = "UCtech", durationText = "15:00")
        val v2 = VideoItem("cw2", "Crypto Hype Coin", "Hype", channelId = "UChype", durationText = "10:00")
        val progress = mapOf(
            "cw1" to WatchProgress("cw1", positionMs = 300_000L, durationMs = 900_000L)
        )
        val cw = RecommendationRanker.pickContinueWatching(listOf(v1, v2), progress)
        assertEquals(listOf("cw1"), cw.map { it.id })

        val fuzzy = RecommendationRanker.localSuggestions(
            query = "mkb rev",
            searchHistory = emptyList(),
            subscriptions = listOf(ChannelItem("UCmkb", "MKBHD Reviews")),
            history = emptyList()
        )
        assertTrue(fuzzy.contains("MKBHD Reviews"))

        val negKeywords = mapOf("crypto" to 2)
        val ranked = RecommendationRanker.rankForYou(
            videos = listOf(v2, v1),
            history = listOf(v1),
            liked = emptyList(),
            subscriptions = emptyList(),
            notInterestedIds = emptySet(),
            blockedChannels = emptySet(),
            notInterestedKeywords = negKeywords,
            impressionCounts = mapOf("cw2" to 4)
        )
        assertEquals("cw1", ranked.first().id)
    }

    @Test
    fun `RecommendationRanker filters low-view clones and keeps higher-view authentic video`() {
        val original = VideoItem("orig1", "Kotlin Flows Masterclass", "OfficialDev", channelId = "UCorig", viewCountText = "120K views")
        val clone = VideoItem("clone1", "Kotlin Flows Masterclass [Reupload]", "CopyCat", channelId = "UCclone", viewCountText = "850 views")
        val tinySpam = VideoItem("spam1", "Random Clickbait", "Spammer", channelId = "UCspam2", viewCountText = "42 views", publishedText = "3 days ago")
        val subFresh = VideoItem("sub1", "New Sub Upload", "MySub", channelId = "UCsub", viewCountText = "150 views", publishedText = "10 minutes ago")

        val ranked = RecommendationRanker.rankForYou(
            videos = listOf(clone, tinySpam, original, subFresh),
            history = listOf(original),
            liked = emptyList(),
            subscriptions = listOf(ChannelItem("UCsub", "MySub")),
            notInterestedIds = emptySet(),
            blockedChannels = emptySet()
        )
        assertFalse(ranked.any { it.id == "spam1" })
        assertFalse(ranked.any { it.id == "clone1" })
        assertTrue(ranked.any { it.id == "orig1" })
        assertTrue(ranked.any { it.id == "sub1" })
    }

    @Test
    fun `RecommendationRanker uses view velocity, Jaccard near-dup dedup, and MMR diversity`() {
        val freshTrending = VideoItem("v_fresh", "Android 15 Tips", "Dev", channelId = "UC1", viewCountText = "400 views", publishedText = "1 hour ago")
        val stagnantOld = VideoItem("v_stale", "Android 15 Old", "Stale", channelId = "UC2", viewCountText = "800 views", publishedText = "2 months ago")
        val authentic = VideoItem("v_auth", "Kotlin Coroutines Deep Dive", "KotlinConf", channelId = "UC3", viewCountText = "250K views", publishedText = "3 days ago")
        val nearDupClone = VideoItem("v_dup", "Deep Dive Kotlin Coroutines", "Clone", channelId = "UC4", viewCountText = "1.2K views", publishedText = "3 days ago")

        val ranked = RecommendationRanker.rankForYou(
            videos = listOf(stagnantOld, nearDupClone, authentic, freshTrending),
            history = listOf(authentic),
            liked = emptyList(),
            subscriptions = emptyList(),
            notInterestedIds = emptySet(),
            blockedChannels = emptySet()
        )
        assertFalse(ranked.any { it.id == "v_stale" })
        assertFalse(ranked.any { it.id == "v_dup" })
        assertTrue(ranked.any { it.id == "v_fresh" })
        assertTrue(ranked.any { it.id == "v_auth" })
    }

    @Test
    fun `LibraryStore encrypted backup round-trip succeeds with right passphrase and rejects wrong one`() {
        val encrypted = LibraryStore.exportEncryptedBackup("s3cr3t-pass!")
        assertTrue(LibraryStore.isEncryptedBackup(encrypted))
        val wrong = LibraryStore.importEncryptedBackup(encrypted, "wrong-pass", ImportMode.MERGE)
        org.junit.Assert.assertNull(wrong)
        val right = LibraryStore.importEncryptedBackup(encrypted, "s3cr3t-pass!", ImportMode.MERGE)
        assertNotNull(right)
    }

    @Test
    fun `FeedDiskCache stores GZIP SWR snapshots and clears cleanly`() {
        val tmpDir = kotlin.io.path.createTempDirectory("metube_feed_cache_test").toFile()
        try {
            com.metube.player.data.local.FeedDiskCache.initForDirectory(tmpDir)
            val sample = com.metube.player.data.model.HomeFeedResult(
                videos = listOf(VideoItem("d1", "Cached Home Video", "Tester")),
                continuationToken = "tok1"
            )
            com.metube.player.data.local.FeedDiskCache.put("home_all", sample)
            assertTrue(com.metube.player.data.local.FeedDiskCache.totalBytes() > 0L)
            val entry = com.metube.player.data.local.FeedDiskCache.get("home_all", com.metube.player.data.model.HomeFeedResult::class.java)
            assertNotNull(entry)
            assertTrue(entry!!.isFresh)
            assertEquals("d1", entry.data.videos.first().id)
            com.metube.player.data.local.FeedDiskCache.clearAll()
            assertEquals(0L, com.metube.player.data.local.FeedDiskCache.totalBytes())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `RecommendationRanker boosts clicked topic keywords over unclicked ones`() {
        val vA = VideoItem("va", "Python Asyncio Guide", "DevA", channelId = "UCa")
        val vB = VideoItem("vb", "Rust Ownership Explained", "DevB", channelId = "UCb")
        val ranked = RecommendationRanker.rankForYou(
            videos = listOf(vA, vB),
            history = listOf(vA),
            liked = emptyList(),
            subscriptions = emptyList(),
            notInterestedIds = emptySet(),
            blockedChannels = emptySet(),
            clickedKeywords = mapOf("rust" to 3, "ownership" to 3)
        )
        assertEquals("vb", ranked.first().id)
    }

    @Test
    fun `LibraryStore creates, toggles channels in, and deletes subscription groups`() {
        val g = LibraryStore.createSubscriptionGroup("Tech")
        assertTrue(LibraryStore.subscriptionGroups.value.any { it.id == g.id && it.name == "Tech" })
        LibraryStore.toggleChannelInGroup(g.id, "UCtech123")
        assertTrue(LibraryStore.subscriptionGroups.value.first { it.id == g.id }.channelKeys.contains("uctech123"))
        LibraryStore.deleteSubscriptionGroup(g.id)
        assertFalse(LibraryStore.subscriptionGroups.value.any { it.id == g.id })
    }
}
