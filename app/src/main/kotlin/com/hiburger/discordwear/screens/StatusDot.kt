package com.hiburger.discordwear.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import com.hiburger.discordwear.api.OnlineStatus

fun OnlineStatus.dotColor(): Color = when (this) {
    OnlineStatus.ONLINE -> Color(0xFF23A55A)
    OnlineStatus.IDLE -> Color(0xFFF0B232)
    OnlineStatus.DND -> Color(0xFFF23F43)
    OnlineStatus.INVISIBLE,
    OnlineStatus.OFFLINE -> Color(0xFF80848E)
}


// Mini page to change your Discord status indicator. Status shapes are drawn with transparent cutouts (path difference / stroke)

@Composable
fun StatusDot(status: OnlineStatus, size: Dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size).drawBehind {
        val d = this.size.minDimension
        val color = status.dotColor()
        when (status) {
            OnlineStatus.DND -> {
                val outer = Path().apply { addOval(Rect(0f, 0f, d, d)) }
                val barH = d * 0.24f
                val barW = d * 0.58f
                val bar = Path().apply {
                    addRoundRect(
                        RoundRect(
                            (d - barW) / 2, (d - barH) / 2,
                            (d + barW) / 2, (d + barH) / 2,
                            CornerRadius(barH / 2), CornerRadius(barH / 2),
                            CornerRadius(barH / 2), CornerRadius(barH / 2)
                        )
                    )
                }
                drawPath(Path.combine(PathOperation.Difference, outer, bar), color)
            }
            OnlineStatus.IDLE -> {
                val outer = Path().apply { addOval(Rect(0f, 0f, d, d)) }
                val bite = d * 0.72f
                val off = -d * 0.08f
                val cut = Path().apply { addOval(Rect(off, off, off + bite, off + bite)) }
                drawPath(Path.combine(PathOperation.Difference, outer, cut), color)
            }
            OnlineStatus.INVISIBLE -> drawCircle(
                color,
                radius = d / 2 - d * 0.08f,
                style = Stroke(width = d * 0.16f)
            )
            else -> drawCircle(color, radius = d / 2)
        }
    })
}
