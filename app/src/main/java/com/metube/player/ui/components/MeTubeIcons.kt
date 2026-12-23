package com.metube.player.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

object MeTubeIcons {

    val ShortsFilled: ImageVector by lazy {
        ImageVector.Builder(
            name = "ShortsFilled",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
                moveTo(14.97f, 2.75f)
                curveTo(14.12f, 2.26f, 13.06f, 2.34f, 12.28f, 2.95f)
                lineTo(6.14f, 6.53f)
                curveTo(5.12f, 7.12f, 4.5f, 8.21f, 4.5f, 9.39f)
                curveTo(4.5f, 10.42f, 4.98f, 11.38f, 5.79f, 11.98f)
                lineTo(6.5f, 12.4f)
                lineTo(5.8f, 12.82f)
                curveTo(4.99f, 13.42f, 4.5f, 14.38f, 4.5f, 15.41f)
                curveTo(4.5f, 16.59f, 5.12f, 17.68f, 6.14f, 18.27f)
                lineTo(12.28f, 21.85f)
                curveTo(13.06f, 22.3f, 14.03f, 22.28f, 14.79f, 21.79f)
                lineTo(17.86f, 20.0f)
                curveTo(18.88f, 19.41f, 19.5f, 18.32f, 19.5f, 17.14f)
                curveTo(19.5f, 16.11f, 19.02f, 15.15f, 18.21f, 14.55f)
                lineTo(17.5f, 14.13f)
                lineTo(18.2f, 13.71f)
                curveTo(19.01f, 13.11f, 19.5f, 12.15f, 19.5f, 11.12f)
                curveTo(19.5f, 9.94f, 18.88f, 8.85f, 17.86f, 8.26f)
                lineTo(14.97f, 2.75f)
                close()
                // Inner play triangle
                moveTo(10.0f, 9.2f)
                lineTo(15.2f, 12.0f)
                lineTo(10.0f, 14.8f)
                close()
            }
        }.build()
    }

    val ShortsOutlined: ImageVector by lazy {
        ImageVector.Builder(
            name = "ShortsOutlined",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            path(
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(14.2f, 3.2f)
                lineTo(6.6f, 7.6f)
                curveTo(5.6f, 8.2f, 5.0f, 9.2f, 5.0f, 10.3f)
                curveTo(5.0f, 11.2f, 5.5f, 12.1f, 6.3f, 12.6f)
                lineTo(7.4f, 13.2f)
                lineTo(6.3f, 13.8f)
                curveTo(5.5f, 14.3f, 5.0f, 15.2f, 5.0f, 16.1f)
                curveTo(5.0f, 17.2f, 5.6f, 18.2f, 6.6f, 18.8f)
                lineTo(9.8f, 20.6f)
                curveTo(10.8f, 21.2f, 12.0f, 21.2f, 13.0f, 20.6f)
                lineTo(17.4f, 18.0f)
                curveTo(18.4f, 17.4f, 19.0f, 16.4f, 19.0f, 15.3f)
                curveTo(19.0f, 14.4f, 18.5f, 13.5f, 17.7f, 13.0f)
                lineTo(16.6f, 12.4f)
                lineTo(17.7f, 11.8f)
                curveTo(18.5f, 11.3f, 19.0f, 10.4f, 19.0f, 9.5f)
                curveTo(19.0f, 8.4f, 18.4f, 7.4f, 17.4f, 6.8f)
                lineTo(14.2f, 3.2f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(10.2f, 9.3f)
                lineTo(14.8f, 12.0f)
                lineTo(10.2f, 14.7f)
                close()
            }
        }.build()
    }
}
