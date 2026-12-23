package com.example.audiobook

import android.content.SharedPreferences
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object AppColors {
    val Black = Color(0xFF000000)
    val Cyan = Color(0xFF29B6F6)
    val SelectedRow = Color(0xFF0091D5)
    val DialogBg = Color(0xFF383838)
    val MenuBg = Color(0xFF2B2B2B)
    val Divider = Color(0xFF222222)
    val TrackInactive = Color(0xFF555555)
    val TextPrimary = Color(0xFFEEEEEE)
    val TextSecondary = Color(0xFF9E9E9E)
    val TextMuted = Color(0xFF777777)
    val LockRed = Color(0xFFE53935)
}

val AppDarkColorScheme = darkColorScheme(
    primary = AppColors.Cyan,
    onPrimary = Color.Black,
    background = AppColors.Black,
    onBackground = AppColors.TextPrimary,
    surface = AppColors.Black,
    onSurface = AppColors.TextPrimary,
    surfaceVariant = AppColors.DialogBg,
    onSurfaceVariant = AppColors.TextSecondary,
    surfaceContainerHigh = AppColors.DialogBg,
    surfaceContainer = AppColors.MenuBg,
)

fun fmtHms(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s / 60) % 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

fun fmtHm(ms: Long): String {
    if (ms <= 0L) return "0m"
    val totalSec = ms / 1000
    if (totalSec < 60) return "<1m"
    val totalMin = totalSec / 60
    val h = totalMin / 60
    val m = totalMin % 60
    return if (h > 0) "%dh:%02dm".format(h, m) else "%dm".format(m)
}

fun getBookTier(prefs: SharedPreferences, bookId: String): String? =
    prefs.getString("tier_$bookId", null)?.takeIf { it.isNotBlank() }

fun getTierColor(tier: String): Color = when (tier.uppercase()) {
    "S+" -> Color(0xFFFFD700) // Gold
    "S"  -> Color(0xFFFFAB00) // Deep Amber
    "A"  -> Color(0xFF4CAF50) // Green
    "B"  -> Color(0xFF2196F3) // Blue
    "C"  -> Color(0xFF00BCD4) // Cyan
    "D"  -> Color(0xFF9C27B0) // Purple
    "E"  -> Color(0xFFFF9800) // Orange
    "F"  -> Color(0xFFF44336) // Red
    else -> Color.Gray
}

fun getTierOrder(tier: String?): Int = when (tier?.uppercase()) {
    "S+" -> 1
    "S"  -> 2
    "A"  -> 3
    "B"  -> 4
    "C"  -> 5
    "D"  -> 6
    "E"  -> 7
    "F"  -> 8
    else -> 99
}

@Composable
fun MenuLinesIcon(modifier: Modifier = Modifier.size(24.dp), tint: Color = AppColors.TextPrimary) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val sw = 2.dp.toPx()
        listOf(0.28f, 0.5f, 0.72f).forEach { y ->
            drawLine(tint, Offset(w * 0.14f, h * y), Offset(w * 0.86f, h * y), strokeWidth = sw, cap = StrokeCap.Round)
        }
    }
}

@Composable
fun BackArrowIcon(modifier: Modifier = Modifier.size(24.dp), tint: Color = AppColors.TextPrimary) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val sw = 2.dp.toPx()
        drawLine(tint, Offset(w * 0.22f, h * 0.5f), Offset(w * 0.80f, h * 0.5f), strokeWidth = sw, cap = StrokeCap.Round)
        val p = Path().apply {
            moveTo(w * 0.46f, h * 0.24f)
            lineTo(w * 0.20f, h * 0.5f)
            lineTo(w * 0.46f, h * 0.76f)
        }
        drawPath(p, tint, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
fun FolderOutlineIcon(modifier: Modifier = Modifier.size(24.dp), tint: Color = AppColors.Cyan) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val sw = 2.dp.toPx()
        val p = Path().apply {
            moveTo(w * 0.12f, h * 0.25f)
            lineTo(w * 0.40f, h * 0.25f)
            lineTo(w * 0.48f, h * 0.34f)
            lineTo(w * 0.88f, h * 0.34f)
            lineTo(w * 0.88f, h * 0.78f)
            lineTo(w * 0.12f, h * 0.78f)
            close()
        }
        drawPath(p, tint, style = Stroke(sw, join = StrokeJoin.Round))
    }
}

@Composable
fun FolderFilledIcon(modifier: Modifier = Modifier.size(64.dp), tint: Color = Color(0xFFD6D6D6)) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val p = Path().apply {
            moveTo(w * 0.08f, h * 0.20f)
            lineTo(w * 0.40f, h * 0.20f)
            lineTo(w * 0.48f, h * 0.28f)
            lineTo(w * 0.92f, h * 0.28f)
            lineTo(w * 0.92f, h * 0.82f)
            lineTo(w * 0.08f, h * 0.82f)
            close()
        }
        drawPath(p, tint, style = Fill)
    }
}

@Composable
fun RefreshIcon(modifier: Modifier = Modifier.size(24.dp), tint: Color = AppColors.TextPrimary) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val sw = 2.dp.toPx()
        val inset = w * 0.18f
        drawArc(
            color = tint,
            startAngle = -45f,
            sweepAngle = 295f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = Size(w - inset * 2, h - inset * 2),
            style = Stroke(sw, cap = StrokeCap.Round)
        )
        val ax = w * 0.76f
        val ay = h * 0.28f
        val head = Path().apply {
            moveTo(ax, ay - w * 0.12f)
            lineTo(ax + w * 0.08f, ay + w * 0.07f)
            lineTo(ax - w * 0.11f, ay + w * 0.05f)
            close()
        }
        drawPath(head, tint)
    }
}

@Composable
fun MoreVertIcon(modifier: Modifier = Modifier.size(24.dp), tint: Color = AppColors.TextPrimary) {
    Canvas(modifier) {
        val cx = size.width / 2f
        val r = 2.dp.toPx()
        listOf(0.25f, 0.50f, 0.75f).forEach { y ->
            drawCircle(tint, r, Offset(cx, size.height * y))
        }
    }
}

@Composable
fun SearchIcon(modifier: Modifier = Modifier.size(24.dp), tint: Color = AppColors.TextPrimary) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val sw = 2.dp.toPx()
        drawCircle(tint, w * 0.24f, Offset(w * 0.42f, h * 0.42f), style = Stroke(sw))
        drawLine(tint, Offset(w * 0.60f, h * 0.60f), Offset(w * 0.82f, h * 0.82f), strokeWidth = sw, cap = StrokeCap.Round)
    }
}

@Composable
fun CastIcon(modifier: Modifier = Modifier.size(22.dp), tint: Color = AppColors.TextPrimary) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val sw = 1.8.dp.toPx()
        val p = Path().apply {
            moveTo(w * 0.12f, h * 0.36f)
            lineTo(w * 0.12f, h * 0.20f)
            lineTo(w * 0.88f, h * 0.20f)
            lineTo(w * 0.88f, h * 0.80f)
            lineTo(w * 0.56f, h * 0.80f)
        }
        drawPath(p, tint, style = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawCircle(tint, w * 0.06f, Offset(w * 0.16f, h * 0.76f))
        drawArc(tint, -90f, 90f, false, Offset(w * 0.02f, h * 0.58f), Size(w * 0.28f, h * 0.36f), style = Stroke(sw))
        drawArc(tint, -90f, 90f, false, Offset(-w * 0.08f, h * 0.44f), Size(w * 0.52f, h * 0.64f), style = Stroke(sw))
    }
}

@Composable
fun SleepIcon(modifier: Modifier = Modifier.size(24.dp), tint: Color = AppColors.TextSecondary, active: Boolean = false) {
    val c = if (active) AppColors.Cyan else tint
    val tm = rememberTextMeasurer()
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val sw = 1.8.dp.toPx()
        drawCircle(c, w * 0.28f, Offset(w * 0.42f, h * 0.58f), style = Stroke(sw))
        drawLine(c, Offset(w * 0.42f, h * 0.42f), Offset(w * 0.42f, h * 0.58f), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(c, Offset(w * 0.42f, h * 0.58f), Offset(w * 0.52f, h * 0.64f), strokeWidth = sw, cap = StrokeCap.Round)
        drawText(tm, "Zzz", Offset(w * 0.52f, h * 0.08f), style = TextStyle(color = c, fontSize = 8.sp, fontWeight = FontWeight.Bold))
    }
}

@Composable
fun SpeakerIcon(modifier: Modifier = Modifier.size(22.dp), tint: Color = AppColors.TextSecondary) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val p = Path().apply {
            moveTo(w * 0.14f, h * 0.38f)
            lineTo(w * 0.34f, h * 0.38f)
            lineTo(w * 0.56f, h * 0.18f)
            lineTo(w * 0.56f, h * 0.82f)
            lineTo(w * 0.34f, h * 0.62f)
            lineTo(w * 0.14f, h * 0.62f)
            close()
        }
        drawPath(p, tint)
        val sw = 1.6.dp.toPx()
        drawArc(tint, -45f, 90f, false, Offset(w * 0.52f, h * 0.32f), Size(w * 0.24f, h * 0.36f), style = Stroke(sw, cap = StrokeCap.Round))
        drawArc(tint, -45f, 90f, false, Offset(w * 0.54f, h * 0.20f), Size(w * 0.38f, h * 0.60f), style = Stroke(sw, cap = StrokeCap.Round))
    }
}

@Composable
fun EqualizerBarsIcon(modifier: Modifier = Modifier.size(22.dp), tint: Color = AppColors.TextSecondary) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val cols = 5
        val rows = 5
        val cellW = w * 0.13f
        val gapX = w * 0.04f
        val cellH = h * 0.10f
        val gapY = h * 0.05f
        val heights = listOf(4, 2, 5, 3, 4)
        for (c in 0 until cols) {
            val x = w * 0.10f + c * (cellW + gapX)
            for (r in 0 until heights[c]) {
                val y = h * 0.78f - r * (cellH + gapY)
                drawRect(tint, Offset(x, y), Size(cellW, cellH))
            }
        }
    }
}

@Composable
fun PeopleIcon(modifier: Modifier = Modifier.size(22.dp), tint: Color = AppColors.TextSecondary) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawCircle(tint, w * 0.13f, Offset(w * 0.36f, h * 0.36f))
        val p1 = Path().apply {
            moveTo(w * 0.12f, h * 0.78f)
            quadraticTo(w * 0.12f, h * 0.54f, w * 0.36f, h * 0.54f)
            quadraticTo(w * 0.60f, h * 0.54f, w * 0.60f, h * 0.78f)
            close()
        }
        drawPath(p1, tint)
        drawCircle(tint, w * 0.11f, Offset(w * 0.68f, h * 0.40f))
        val p2 = Path().apply {
            moveTo(w * 0.56f, h * 0.78f)
            quadraticTo(w * 0.60f, h * 0.56f, w * 0.74f, h * 0.56f)
            quadraticTo(w * 0.90f, h * 0.56f, w * 0.90f, h * 0.78f)
            close()
        }
        drawPath(p2, tint)
    }
}

@Composable
fun BookmarkRibbonIcon(modifier: Modifier = Modifier.size(22.dp), tint: Color = AppColors.TextSecondary) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val sw = 1.8.dp.toPx()
        val p = Path().apply {
            moveTo(w * 0.25f, h * 0.16f)
            lineTo(w * 0.75f, h * 0.16f)
            lineTo(w * 0.75f, h * 0.84f)
            lineTo(w * 0.50f, h * 0.66f)
            lineTo(w * 0.25f, h * 0.84f)
            close()
        }
        drawPath(p, tint, style = Stroke(sw, join = StrokeJoin.Round))
    }
}

@Composable
fun LockPadIcon(locked: Boolean, modifier: Modifier = Modifier.size(22.dp)) {
    val c = if (locked) AppColors.LockRed else AppColors.TextSecondary
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val sw = 1.8.dp.toPx()
        val shackle = Path().apply {
            if (locked) {
                moveTo(w * 0.32f, h * 0.44f)
                lineTo(w * 0.32f, h * 0.30f)
                cubicTo(w * 0.32f, h * 0.16f, w * 0.68f, h * 0.16f, w * 0.68f, h * 0.30f)
                lineTo(w * 0.68f, h * 0.44f)
            } else {
                moveTo(w * 0.32f, h * 0.44f)
                lineTo(w * 0.32f, h * 0.28f)
                cubicTo(w * 0.32f, h * 0.14f, w * 0.68f, h * 0.14f, w * 0.68f, h * 0.28f)
            }
        }
        drawPath(shackle, c, style = Stroke(sw, cap = StrokeCap.Round))
        drawRoundRect(
            color = c,
            topLeft = Offset(w * 0.22f, h * 0.44f),
            size = Size(w * 0.56f, h * 0.40f),
            cornerRadius = CornerRadius(3.dp.toPx()),
            style = Stroke(sw)
        )
    }
}

@Composable
fun PlayPauseOverlayIcon(playing: Boolean, iconSize: Dp = 68.dp) {
    Canvas(Modifier.size(iconSize)) {
        val w = size.width
        val h = size.height
        if (playing) {
            val bw = w * 0.22f
            val bh = h * 0.68f
            val top = h * 0.16f
            drawRect(Color(0x88000000), Offset(w * 0.21f, top + 2.dp.toPx()), Size(bw, bh))
            drawRect(Color(0x88000000), Offset(w * 0.57f, top + 2.dp.toPx()), Size(bw, bh))
            drawRect(Color.White, Offset(w * 0.20f, top), Size(bw, bh))
            drawRect(Color.White, Offset(w * 0.58f, top), Size(bw, bh))
        } else {
            val shadow = Path().apply {
                moveTo(w * 0.26f, h * 0.16f)
                lineTo(w * 0.84f, h * 0.52f)
                lineTo(w * 0.26f, h * 0.88f)
                close()
            }
            drawPath(shadow, Color(0x66000000))
            val p = Path().apply {
                moveTo(w * 0.24f, h * 0.14f)
                lineTo(w * 0.82f, h * 0.50f)
                lineTo(w * 0.24f, h * 0.86f)
                close()
            }
            drawPath(p, Color.White, style = Fill)
            drawPath(p, Color(0xFF444444), style = Stroke(2.dp.toPx(), join = StrokeJoin.Round))
        }
    }
}

@Composable
fun SkipTrackIcon(next: Boolean, modifier: Modifier = Modifier.size(22.dp), tint: Color = AppColors.TextPrimary) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        if (next) {
            val p = Path().apply {
                moveTo(w * 0.18f, h * 0.20f)
                lineTo(w * 0.66f, h * 0.50f)
                lineTo(w * 0.18f, h * 0.80f)
                close()
            }
            drawPath(p, tint)
            drawRect(tint, Offset(w * 0.72f, h * 0.20f), Size(w * 0.12f, h * 0.60f))
        } else {
            drawRect(tint, Offset(w * 0.16f, h * 0.20f), Size(w * 0.12f, h * 0.60f))
            val p = Path().apply {
                moveTo(w * 0.82f, h * 0.20f)
                lineTo(w * 0.34f, h * 0.50f)
                lineTo(w * 0.82f, h * 0.80f)
                close()
            }
            drawPath(p, tint)
        }
    }
}

@Composable
fun DoubleSkipIcon(forward: Boolean, modifier: Modifier = Modifier.size(34.dp), tint: Color = AppColors.TextPrimary) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        if (forward) {
            val p1 = Path().apply {
                moveTo(w * 0.14f, h * 0.20f)
                lineTo(w * 0.52f, h * 0.50f)
                lineTo(w * 0.14f, h * 0.80f)
                close()
            }
            val p2 = Path().apply {
                moveTo(w * 0.50f, h * 0.20f)
                lineTo(w * 0.88f, h * 0.50f)
                lineTo(w * 0.50f, h * 0.80f)
                close()
            }
            drawPath(p1, tint)
            drawPath(p2, tint)
        } else {
            val p1 = Path().apply {
                moveTo(w * 0.50f, h * 0.20f)
                lineTo(w * 0.12f, h * 0.50f)
                lineTo(w * 0.50f, h * 0.80f)
                close()
            }
            val p2 = Path().apply {
                moveTo(w * 0.86f, h * 0.20f)
                lineTo(w * 0.48f, h * 0.50f)
                lineTo(w * 0.86f, h * 0.80f)
                close()
            }
            drawPath(p1, tint)
            drawPath(p2, tint)
        }
    }
}

@Composable
fun DownChevronIcon(modifier: Modifier = Modifier.size(16.dp), tint: Color = AppColors.TextSecondary) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val p = Path().apply {
            moveTo(w * 0.22f, h * 0.36f)
            lineTo(w * 0.50f, h * 0.66f)
            lineTo(w * 0.78f, h * 0.36f)
        }
        drawPath(p, tint, style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}
