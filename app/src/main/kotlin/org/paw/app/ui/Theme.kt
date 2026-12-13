package org.paw.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.Font
import androidx.compose.material3.lightColorScheme
import org.paw.app.R
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Below this the layouts stack instead of sitting side by side: portrait on
 *  a phone, or any narrow window. */
val COMPACT_WIDTH = 640.dp

/** Landscape on a phone is short, not narrow: rows collapse to one. */
val SHORT_HEIGHT = 520.dp

object Ceramic {
    val porcelain = Color(0xFFF5F6F8)
    val ceramic = Color(0xFFE7EBEF)
    val silver = Color(0xFFCBD2D9)
    val graphite = Color(0xFF202630)
    val midnight = Color(0xFF303945)
    val slate = Color(0xFF78838E)
    val cyan = Color(0xFF48BCCC)
    val red = Color(0xFFD96569)
    val amber = Color(0xFFD8AD60)
    val green = Color(0xFF73B59A)
    val ink = Color(0xFF096978)
    @OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
    val type = FontFamily(Font(R.font.manrope,weight=FontWeight.Normal,variationSettings=androidx.compose.ui.text.font.FontVariation.Settings(androidx.compose.ui.text.font.FontVariation.weight(500))),Font(R.font.manrope,weight=FontWeight.Bold,variationSettings=androidx.compose.ui.text.font.FontVariation.Settings(androidx.compose.ui.text.font.FontVariation.weight(750))))
    val digits = FontFamily(Font(R.font.plex_mono))
}

object Colors {
    val bg = Ceramic.ceramic
    val panel = Ceramic.porcelain
    val raised = Color.White
    val line = Ceramic.silver
    val text = Ceramic.graphite
    val dim = Color(0xFF505D6A)
    val accent = Ceramic.ink
    val red = Color(0xFFAE3741)
    val green = Color(0xFF20694F)
    val warn = Color(0xFF835605)
    val clip = Color(0xFFBEE6EB)
    val wave = Color(0xFF235A69)
}

val StudioScheme = lightColorScheme(
    primary = Colors.accent, secondary = Colors.green, surface = Colors.panel,
    background = Colors.bg, onSurface = Colors.text, surfaceContainerHigh = Colors.raised,
    surfaceContainer = Colors.panel, surfaceTint = Colors.accent, error = Colors.red,
)
object Dimens {
    val unit = 4.dp
    val touch: Dp = 34.dp
    val touchBig: Dp = 40.dp
    val corner: Dp = 8.dp
    val gap: Dp = 8.dp
    val pad: Dp = 12.dp
    val section = 16.dp
    val window = 24.dp
}

// Sans for words, mono for numbers that change under the eye (clock, dB,
// times): a moving number in a proportional face jitters sideways.

val TitleStyle = TextStyle(
    fontFamily = Ceramic.type,
    fontSize = 20.sp,
    fontWeight = FontWeight.Bold,
    color = Colors.text,
)

val NameStyle = TextStyle(
    fontFamily = Ceramic.type,
    fontSize = 15.sp,
    fontWeight = FontWeight.SemiBold,
    color = Colors.text,
)

val BodyStyle = TextStyle(
    fontFamily = Ceramic.type,
    fontSize = 14.sp,
    color = Colors.text,
    lineHeight = 20.sp,
)

val DimStyle = BodyStyle.copy(color = Colors.dim, fontSize = 13.sp)

/** Section headings inside panels: small caps, tracked out. */
val LabelStyle = TextStyle(
    fontFamily = Ceramic.type,
    fontSize = 11.sp,
    letterSpacing = 1.5.sp,
    fontWeight = FontWeight.SemiBold,
    color = Colors.dim,
)

val ButtonStyle = TextStyle(
    fontFamily = Ceramic.type,
    fontSize = 13.sp,
    fontWeight = FontWeight.SemiBold,
    letterSpacing = 0.2.sp,
)

val MonoStyle = TextStyle(
    fontFamily = Ceramic.digits,
    fontSize = 13.sp,
    color = Colors.text,
)

val MonoDimStyle = MonoStyle.copy(color = Colors.dim, fontSize = 12.sp)

val ClockStyle = TextStyle(
    fontFamily = Ceramic.digits,
    fontSize = 20.sp,
    fontWeight = FontWeight.Bold,
    color = Colors.text,
)
