package com.metube.player.data.local

import com.google.gson.JsonParser
import com.metube.player.data.model.ChannelItem

/**
 * Pure-Kotlin importer for NewPipe subscription JSON and Google Takeout CSV/JSON exports.
 */
object SubscriptionImporter {

    private val CHANNEL_ID_REGEX = Regex("""(UC[A-Za-z0-9_-]{22})""")

    private const val MAX_IMPORT_CHARS = 2 * 1024 * 1024
    private const val MAX_IMPORT_ENTRIES = 5_000
    private val BIDI_CTRL = Regex("[\\u0000-\\u001F\\u007F\\u202A-\\u202E\\u2066-\\u2069]")

    private fun cleanName(raw: String, fallback: String): String =
        BIDI_CTRL.replace(raw, "").trim().take(120).ifBlank { fallback }

    fun parse(rawText: String): List<ChannelItem> {
        if (rawText.length > MAX_IMPORT_CHARS) return emptyList()
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return emptyList()
        return if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            parseJson(trimmed)
        } else {
            parseCsv(trimmed)
        }.distinctBy { it.id.ifBlank { it.name.lowercase() } }.take(MAX_IMPORT_ENTRIES)
    }

    private fun com.google.gson.JsonObject.str(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun parseJson(json: String): List<ChannelItem> {
        val out = mutableListOf<ChannelItem>()
        val root = runCatching { JsonParser.parseString(json) }.getOrNull() ?: return emptyList()

        if (root.isJsonObject) {
            val obj = root.asJsonObject
            val subsEl = obj.get("subscriptions")
            val subsArr = if (subsEl != null && subsEl.isJsonArray) subsEl.asJsonArray else null
            if (subsArr != null) {
                for (el in subsArr) {
                    val item = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val url = item.str("url").orEmpty()
                    val name = item.str("name")?.trim().orEmpty()
                    val id = extractChannelId(url) ?: continue
                    out.add(ChannelItem(id = id, name = cleanName(name, id)))
                    if (out.size >= MAX_IMPORT_ENTRIES) break
                }
                return out
            }
        }

        val arr = if (root.isJsonArray) root.asJsonArray else null
        if (arr != null) {
            for (el in arr) {
                val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val snippet = obj.get("snippet")?.takeIf { it.isJsonObject }?.asJsonObject
                val resId = snippet?.get("resourceId")?.takeIf { it.isJsonObject }?.asJsonObject
                val id = resId?.str("channelId")
                    ?: obj.str("channelId")
                    ?: extractChannelId(obj.str("url").orEmpty())
                    ?: continue
                val name = snippet?.str("title")?.trim()
                    ?: obj.str("title")?.trim()
                    ?: obj.str("name")?.trim()
                    ?: id
                if (CHANNEL_ID_REGEX.matches(id)) {
                    out.add(ChannelItem(id = id, name = cleanName(name, id)))
                    if (out.size >= MAX_IMPORT_ENTRIES) break
                }
            }
        }
        return out
    }

    private fun parseCsv(csv: String): List<ChannelItem> {
        val out = mutableListOf<ChannelItem>()
        val lines = csv.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return emptyList()
        for ((idx, line) in lines.withIndex()) {
            if (idx == 0 && line.contains("Channel Id", ignoreCase = true)) continue
            val cols = splitCsvRow(line)
            if (cols.isEmpty()) continue
            val id = cols.firstOrNull { it.startsWith("UC") && it.length == 24 }
                ?: cols.firstNotNullOfOrNull { extractChannelId(it) }
                ?: continue
            val title = cols.getOrNull(2)?.trim().orEmpty()
                .ifBlank { cols.getOrNull(1)?.takeIf { !it.startsWith("http") }?.trim().orEmpty() }
                .ifBlank { id }
            out.add(ChannelItem(id = id, name = cleanName(title, id))); if (out.size >= MAX_IMPORT_ENTRIES) break
        }
        return out
    }

    private fun splitCsvRow(line: String): List<String> {
        val res = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' && inQuotes && i + 1 < line.length && line[i + 1] == '"' -> {
                    cur.append('"')
                    i++
                }
                ch == '"' -> inQuotes = !inQuotes
                ch == ',' && !inQuotes -> {
                    res.add(cur.toString().trim())
                    cur.setLength(0)
                }
                else -> cur.append(ch)
            }
            i++
        }
        res.add(cur.toString().trim())
        return res
    }

    private fun extractChannelId(urlOrId: String): String? {
        return CHANNEL_ID_REGEX.find(urlOrId)?.groupValues?.getOrNull(1)
    }
}
