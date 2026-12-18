package org.paw.app.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.util.Locale
import kotlinx.coroutines.launch

internal val productionInk get() = if (StudioTheme.dark) Ceramic.cyan else Ceramic.ink
internal fun Number.fixed(n: Int = 2) = String.format(Locale.US, "%." + n + "f", toDouble())
internal fun String.secondsFrame(rate: Int) = replace(',', '.').toDoubleOrNull()
    ?.takeIf { it in 0.0..86400.0 }?.let { Math.round(it * rate) }

@Composable
internal fun StudioSheet(title: String, close: () -> Unit, width: Dp = 480.dp, content: @Composable ColumnScope.() -> Unit) {
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.padding(10.dp).widthIn(max = width).fillMaxWidth().imePadding()
            .background(Colors.panel).border(1.dp, Colors.lineHi)) {
            Row(Modifier.fillMaxWidth().background(Ceramic.graphite).padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = NameStyle.copy(color = Ceramic.porcelain, fontSize = 13.sp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                KeyCap("×", click = close)
            }
            Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp), content = content)
        }
    }
}

@Composable
internal fun KeyCap(label: String, active: Boolean = false, enabled: Boolean = true, click: () -> Unit) {
    AppButton(label, click, enabled = enabled, height = 25.dp, fontSize = 10.sp, padding = 7.dp,
        accent = if (active) productionInk else Colors.text, filled = active)
}

@Composable
internal fun ToolStrip(content: @Composable RowScope.() -> Unit) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(scroll),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), content = content)
        if (scroll.maxValue in 1 until Int.MAX_VALUE) {
            val more = scroll.canScrollForward
            Box(Modifier.size(22.dp,25.dp).background(Colors.well)
                .clickable(onClickLabel=if (more) "More controls" else "First controls") {
                    scope.launch {
                        scroll.animateScrollTo(if (more) minOf(scroll.maxValue,scroll.value+scroll.viewportSize*3/4) else 0)
                    }
                },contentAlignment=Alignment.Center) {
                Text(if (more) "›" else "‹",style=NameStyle.copy(color=productionInk,fontSize=16.sp))
            }
        }
    }
}

@Composable
internal fun StudioInput(label: String, text: String, update: (String) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MonoDimStyle.copy(fontSize = 11.sp), modifier = Modifier.weight(.9f))
        BasicTextField(text, { update(it.take(100)) }, singleLine = true, textStyle = MonoStyle.copy(fontSize = 13.sp),
            cursorBrush = SolidColor(productionInk), modifier = Modifier.weight(1f).background(Colors.raised)
                .border(1.dp, Colors.lineHi).padding(7.dp))
    }
}
