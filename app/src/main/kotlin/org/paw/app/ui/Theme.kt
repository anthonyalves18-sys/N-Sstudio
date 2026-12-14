package org.paw.app.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.paw.app.R

/** Below this the layouts stack instead of sitting side by side: portrait on
 *  a phone, or any narrow window. */
val COMPACT_WIDTH = 640.dp

/** Landscape on a phone is short, not narrow: rows collapse to one. */
val SHORT_HEIGHT = 520.dp

/** Active visual theme: Graphite Console (dark desktop workstation) by default,
 *  with Ceramic Refined (light) available as an option in Settings and View menu. */
object StudioTheme {
    var dark by mutableStateOf(true)
}

object Ceramic {
    val porcelain = Color(0xFFF5F6F8)
    val ceramic = Color(0xFFE7EBEF)
    val silver = Color(0xFFCBD2D9)
    val graphite = Color(0xFF181C24)
    val midnight = Color(0xFF262D39)
    val slate = Color(0xFF616E82)
    val cyan = Color(0xFF3BC5D6)
    val red = Color(0xFFE05660)
    val amber = Color(0xFFE0AA43)
    val green = Color(0xFF42B883)
    val ink = Color(0xFF0A7C8E)
    @OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
    val type = FontFamily(
        Font(
            R.font.manrope,
            weight = FontWeight.Normal,
            variationSettings = androidx.compose.ui.text.font.FontVariation.Settings(
                androidx.compose.ui.text.font.FontVariation.weight(500),
            ),
        ),
        Font(
            R.font.manrope,
            weight = FontWeight.Bold,
            variationSettings = androidx.compose.ui.text.font.FontVariation.Settings(
                androidx.compose.ui.text.font.FontVariation.weight(750),
            ),
        ),
    )
    val digits = FontFamily(Font(R.font.plex_mono))
}

/** Semantic surface, border, text, and status tokens that dynamically switch
 *  between Modern Industrial Obsidian (dark default) and Ceramic Refined (light option). */
object Colors {
    val well: Color get() = if (StudioTheme.dark) Color(0xFF0A0C0F) else Color(0xFFD0D7DF)
    val bg: Color get() = if (StudioTheme.dark) Color(0xFF121418) else Color(0xFFDCE2E8)
    val surface: Color get() = if (StudioTheme.dark) Color(0xFF1A1D23) else Color(0xFFE7ECF0)
    val panel: Color get() = if (StudioTheme.dark) Color(0xFF21252C) else Color(0xFFF2F5F8)
    val raised: Color get() = if (StudioTheme.dark) Color(0xFF2B3039) else Color(0xFFFFFFFF)
    val hover: Color get() = if (StudioTheme.dark) Color(0xFF343A45) else Color(0xFFEAF0F5)
    val line: Color get() = if (StudioTheme.dark) Color(0xFF2D323B) else Color(0xFFC2CBD4)
    val lineHi: Color get() = if (StudioTheme.dark) Color(0xFF474F5D) else Color(0xFF9BA7B4)
    val bevelTop: Color get() = if (StudioTheme.dark) Color(0x26FFFFFF) else Color(0xB0FFFFFF)
    val bevelBot: Color get() = if (StudioTheme.dark) Color(0xCC060709) else Color(0x33000000)
    val chassisTop: Color get() = if (StudioTheme.dark) Color(0xFF262A32) else Color(0xFFF6F8FA)
    val chassisBot: Color get() = if (StudioTheme.dark) Color(0xFF15181E) else Color(0xFFDDE3EA)
    val deckTop: Color get() = if (StudioTheme.dark) Color(0xFF2C313A) else Color(0xFFFFFFFF)
    val deckBot: Color get() = if (StudioTheme.dark) Color(0xFF1D2027) else Color(0xFFE7ECF1)
    val text: Color get() = if (StudioTheme.dark) Color(0xFFE4E8EE) else Color(0xFF1B212B)
    val dim: Color get() = if (StudioTheme.dark) Color(0xFF98A1AE) else Color(0xFF4E5B6B)
    val muted: Color get() = if (StudioTheme.dark) Color(0xFF666F7D) else Color(0xFF768495)
    val accent: Color get() = if (StudioTheme.dark) Color(0xFF9AB7C9) else Color(0xFF3E6A82)
    val accentFill: Color get() = if (StudioTheme.dark) Color(0x299AB7C9) else Color(0x243E6A82)
    val red: Color get() = if (StudioTheme.dark) Color(0xFFC45B5F) else Color(0xFFC43B46)
    val green: Color get() = if (StudioTheme.dark) Color(0xFF7AA38B) else Color(0xFF1E7D57)
    val warn: Color get() = if (StudioTheme.dark) Color(0xFFD4A662) else Color(0xFFB77C12)
    val clip: Color get() = if (StudioTheme.dark) Color(0xFF1E2229) else Color(0xFFD8E1E8)
    val wave: Color get() = if (StudioTheme.dark) Color(0xFFAEC0CE) else Color(0xFF354B5C)
}

val StudioScheme: ColorScheme
    get() = if (StudioTheme.dark) {
        darkColorScheme(
            primary = Colors.accent,
            secondary = Colors.green,
            surface = Colors.panel,
            background = Colors.bg,
            onSurface = Colors.text,
            onBackground = Colors.text,
            surfaceContainerHigh = Colors.raised,
            surfaceContainer = Colors.panel,
            surfaceTint = Colors.accent,
            error = Colors.red,
        )
    } else {
        lightColorScheme(
            primary = Colors.accent,
            secondary = Colors.green,
            surface = Colors.panel,
            background = Colors.bg,
            onSurface = Colors.text,
            onBackground = Colors.text,
            surfaceContainerHigh = Colors.raised,
            surfaceContainer = Colors.panel,
            surfaceTint = Colors.accent,
            error = Colors.red,
        )
    }

object Dimens {
    val unit = 4.dp
    val touch: Dp = 28.dp
    val touchBig: Dp = 34.dp
    val corner: Dp = 4.dp
    val gap: Dp = 6.dp
    val pad: Dp = 8.dp
    val section = 10.dp
    val window = 7.dp
}

// Sans for words, mono for numbers that change under the eye (clock, dB,
// times): a moving number in a proportional face jitters sideways.

val TitleStyle: TextStyle
    get() = TextStyle(
        fontFamily = Ceramic.type,
        fontSize = 15.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.4.sp,
        color = Colors.text,
    )

val NameStyle: TextStyle
    get() = TextStyle(
        fontFamily = Ceramic.type,
        fontSize = 12.5.sp,
        fontWeight = FontWeight.SemiBold,
        color = Colors.text,
    )

val BodyStyle: TextStyle
    get() = TextStyle(
        fontFamily = Ceramic.type,
        fontSize = 12.sp,
        color = Colors.text,
        lineHeight = 17.sp,
    )

val DimStyle: TextStyle
    get() = BodyStyle.copy(color = Colors.dim, fontSize = 11.5.sp)

/** Section headings inside panels: small caps, tracked out. */
val LabelStyle: TextStyle
    get() = TextStyle(
        fontFamily = Ceramic.type,
        fontSize = 10.sp,
        letterSpacing = 1.2.sp,
        fontWeight = FontWeight.Bold,
        color = Colors.dim,
    )

val ButtonStyle: TextStyle
    get() = TextStyle(
        fontFamily = Ceramic.type,
        fontSize = 11.5.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.2.sp,
    )

val MonoStyle: TextStyle
    get() = TextStyle(
        fontFamily = Ceramic.digits,
        fontSize = 11.5.sp,
        color = Colors.text,
    )

val MonoDimStyle: TextStyle
    get() = MonoStyle.copy(color = Colors.dim, fontSize = 10.5.sp)

val ClockStyle: TextStyle
    get() = TextStyle(
        fontFamily = Ceramic.digits,
        fontSize = 16.sp,
        fontWeight = FontWeight.Bold,
        color = Colors.text,
    )
