package com.metube.player.data.network

/**
 * Pure-Kotlin parser for YouTube's `playerStoryboardSpecRenderer.spec` string.
 * Format: `https://i.ytimg.com/sb/<vid>/storyboard3_L$L/$N.jpg?sqp=...#w#h#count#cols#rows#intervalMs#name#sigh`
 */
data class StoryboardLevel(
    val urlTemplate: String,
    val tileWidth: Int,
    val tileHeight: Int,
    val totalCount: Int,
    val cols: Int,
    val rows: Int,
    val intervalMs: Long,
    val name: String,
    val sigh: String
)

data class StoryboardTile(
    val sheetUrl: String,
    val cropLeft: Int,
    val cropTop: Int,
    val cropWidth: Int,
    val cropHeight: Int
)

object StoryboardParser {

    fun parseSpec(spec: String?): List<StoryboardLevel> {
        if (spec.isNullOrBlank()) return emptyList()
        val parts = spec.split("|")
        if (parts.isEmpty()) return emptyList()
        val firstFields = parts[0].split("#")
        val baseTemplate = firstFields[0]
        if (baseTemplate.isBlank()) return emptyList()

        val rawLevelLists = mutableListOf<List<String>>()
        if (firstFields.size >= 9) {
            rawLevelLists.add(firstFields.drop(1))
        }
        for (i in 1 until parts.size) {
            rawLevelLists.add(parts[i].split("#"))
        }

        val levels = mutableListOf<StoryboardLevel>()
        for (fields in rawLevelLists) {
            if (fields.size < 8) continue
            val w = fields[0].toIntOrNull()?.takeIf { it > 0 } ?: continue
            val h = fields[1].toIntOrNull()?.takeIf { it > 0 } ?: continue
            val count = fields[2].toIntOrNull() ?: continue
            val cols = fields[3].toIntOrNull()?.coerceAtLeast(1) ?: continue
            val rows = fields[4].toIntOrNull()?.coerceAtLeast(1) ?: continue
            val interval = fields[5].toLongOrNull() ?: 0L
            val name = fields[6]
            val sigh = fields[7]
            levels.add(
                StoryboardLevel(
                    urlTemplate = baseTemplate,
                    tileWidth = w,
                    tileHeight = h,
                    totalCount = count,
                    cols = cols,
                    rows = rows,
                    intervalMs = interval,
                    name = name,
                    sigh = sigh
                )
            )
        }
        return levels
    }

    fun tileForPosition(
        levels: List<StoryboardLevel>,
        positionMs: Long,
        durationMs: Long
    ): StoryboardTile? {
        val level = levels.lastOrNull() ?: return null
        if (level.totalCount <= 0) return null
        val levelIndex = levels.lastIndex
        val intervalMs = if (level.intervalMs > 0L) {
            level.intervalMs
        } else if (durationMs > 0L) {
            (durationMs / level.totalCount).coerceAtLeast(1000L)
        } else {
            2000L
        }
        val frameIndex = ((positionMs.coerceAtLeast(0L)) / intervalMs).toInt()
            .coerceIn(0, level.totalCount - 1)
        val perSheet = (level.cols * level.rows).coerceAtLeast(1)
        val sheetIndex = frameIndex / perSheet
        val indexInSheet = frameIndex % perSheet
        val col = indexInSheet % level.cols
        val row = indexInSheet / level.cols

        val sep = if (level.urlTemplate.contains("?")) "&" else "?"
        val rawUrl = level.urlTemplate
            .replace("\$L", levelIndex.toString())
            .replace("\$N", level.name)
            .replace("\$M", sheetIndex.toString())
        val sheetUrl = "${rawUrl}${sep}sigh=${level.sigh}"
        if (!UrlPolicy.isAllowed(sheetUrl, PolicyScope.IMAGE)) return null

        return StoryboardTile(
            sheetUrl = sheetUrl,
            cropLeft = col * level.tileWidth,
            cropTop = row * level.tileHeight,
            cropWidth = level.tileWidth,
            cropHeight = level.tileHeight
        )
    }
}
