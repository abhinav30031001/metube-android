package com.metube.player

import com.metube.player.data.local.SubscriptionImporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionImporterTest {

    @Test
    fun `parses NewPipe JSON subscriptions`() {
        val raw = """
            {
              "app_version": "0.27.0",
              "subscriptions": [
                { "service_id": 0, "url": "https://www.youtube.com/channel/UC_x5XG1OV2P6uZZ5FSM9Ttw", "name": "Google Developers" },
                { "service_id": 0, "url": "https://www.youtube.com/channel/UCBJycsmduvYEL83R_U4JriQ", "name": "MKBHD" }
              ]
            }
        """.trimIndent()
        val parsed = SubscriptionImporter.parse(raw)
        assertEquals(2, parsed.size)
        assertEquals("UC_x5XG1OV2P6uZZ5FSM9Ttw", parsed[0].id)
        assertEquals("Google Developers", parsed[0].name)
        assertEquals("MKBHD", parsed[1].name)
    }

    @Test
    fun `parses Google Takeout CSV subscriptions`() {
        val raw = """
            Channel Id,Channel Url,Channel Title
            UC_x5XG1OV2P6uZZ5FSM9Ttw,http://www.youtube.com/channel/UC_x5XG1OV2P6uZZ5FSM9Ttw,Google Developers
            UCBJycsmduvYEL83R_U4JriQ,http://www.youtube.com/channel/UCBJycsmduvYEL83R_U4JriQ,"Marques, Brownlee"
        """.trimIndent()
        val parsed = SubscriptionImporter.parse(raw)
        assertEquals(2, parsed.size)
        assertEquals("Marques, Brownlee", parsed[1].name)
    }

    @Test
    fun `parses Google Takeout JSON subscriptions`() {
        val raw = """
            [
              {
                "snippet": {
                  "title": "Fireship",
                  "resourceId": { "channelId": "UCsBjURrPoezykLs9EqgamOA" }
                }
              }
            ]
        """.trimIndent()
        val parsed = SubscriptionImporter.parse(raw)
        assertEquals(1, parsed.size)
        assertEquals("UCsBjURrPoezykLs9EqgamOA", parsed[0].id)
        assertEquals("Fireship", parsed[0].name)
    }

    @Test
    fun `returns empty list on blank or invalid input`() {
        assertTrue(SubscriptionImporter.parse("").isEmpty())
        assertTrue(SubscriptionImporter.parse("{bad json").isEmpty())
    }
}
