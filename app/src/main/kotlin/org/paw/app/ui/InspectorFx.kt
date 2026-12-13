package org.paw.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.KeyboardType
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.round
import org.paw.app.SongController
import org.paw.app.TUNE
import org.paw.app.notes
import org.paw.app.scales
import org.paw.app.model.PluginInfo
import org.paw.app.model.PluginPort

// A track's effect chain, top to bottom in signal order. Each effect is a
// card of its own controls; removing one is an undo step, so it does not ask.
// Adding opens the catalog in place of the cards.

@Composable
internal fun InspectorFxTab(controller: SongController, ui: SongUi, trackId: Int, modifier: Modifier) {
    val track = controller.song.track(trackId) ?: return
    var picking by remember(trackId) { mutableStateOf(false) }
    PanelBody(modifier) {
        if (picking) {
            EffectPicker(controller, track, onPick = { plugin ->
                controller.addEffect(trackId, plugin)
                picking = false
            }, onCancel = { picking = false })
            return@PanelBody
        }
        androidx.compose.runtime.key(trackId) {
            PresetBar(controller, trackId, track.effects)
        }
        VSpace(8.dp)
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
            val wide = maxWidth>=520.dp
            val rack: @Composable () -> Unit = {
                track.effects.forEachIndexed { index, effect ->
                    androidx.compose.runtime.key(index, effect.pluginId) {
                        Column(if(wide) Modifier.width(272.dp) else Modifier.fillMaxWidth()) {
                            EffectCard(controller,ui,trackId,index)
                        }
                    }
                }
            }
            if(wide) Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) { rack() }
            else Column(verticalArrangement=Arrangement.spacedBy(8.dp)) { rack() }
        }
        VSpace(8.dp)
        AppButton(
            "+ Add effect",
            onClick = { picking = true },
            accent = Colors.accent,
            filled = track.effects.isEmpty(),
            modifier = Modifier.fillMaxWidth(),
            height = 44.dp,
        )
    }
}

@Composable
private fun EffectPicker(controller: SongController, track: org.paw.app.model.Track, onPick: (PluginInfo) -> Unit, onCancel: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Add effect", style = NameStyle, modifier = Modifier.weight(1f))
        AppButton("Cancel", accent = Colors.dim, onClick = onCancel)
    }
    val canTune = track.id != org.paw.app.model.MASTER_TRACK_ID &&
        track.kind == org.paw.app.model.TRACK_AUDIO && track.effects.none { it.pluginId == TUNE }
    val catalog = controller.catalog.filter { canTune || it.id != TUNE }
    if (catalog.isEmpty()) {
        Text("Scanning effects…", style = DimStyle, modifier = Modifier.padding(vertical = 12.dp))
        return
    }
    val (builtins, external) = catalog.partition { it.isBuiltin }
    Column(Modifier.fillMaxWidth().panel()) {
        builtins.forEachIndexed { i, it ->
            if (i > 0) RowLine()
            PickRow(it, onPick)
        }
    }
    if (external.isNotEmpty()) {
        SectionLabel("Effects folder", Modifier.padding(top = 16.dp, bottom = 6.dp))
        Column(Modifier.fillMaxWidth().panel()) {
            external.forEachIndexed { i, it ->
                if (i > 0) RowLine()
                PickRow(it, onPick)
            }
        }
    }
}

@Composable
private fun RowLine() = androidx.compose.foundation.layout.Box(
    Modifier.fillMaxWidth().height(1.dp).background(Colors.line),
)

@Composable
private fun PickRow(plugin: PluginInfo, onPick: (PluginInfo) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clickable { onPick(plugin) }
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            effectName(plugin.name),
            style = BodyStyle,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            if (plugin.id == TUNE) "Offline" else "${plugin.ports.size} controls · ${if (plugin.stereo) "stereo" else "mono"}",
            style = MonoDimStyle,
        )
        HSpace(12.dp)
        Text("+", style = TitleStyle.copy(color = Colors.accent))
    }
}

internal fun effectName(name: String) = name.removePrefix("PAW ").removePrefix("paw ")

@Composable
private fun EffectCard(controller: SongController, ui: SongUi, trackId: Int, index: Int) {
    val track = controller.song.track(trackId) ?: return
    val effect = track.effects.getOrNull(index) ?: return
    val plugin = controller.plugin(effect.pluginId)
    val bypassed = effect.bypass
    val many = track.effects.size > 1

    Column(Modifier.fillMaxWidth().panel().padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${index + 1}",
                style = MonoDimStyle,
                modifier = Modifier.width(18.dp),
            )
            Column(Modifier.weight(1f).clickable(enabled=plugin!=null) {
                ui.plugin=OpenFx(trackId,index,effect.pluginId)
            }) {
            Text(
                plugin?.let { effectName(it.name) } ?: (effect.pluginId.substringAfterLast(':') + " (missing)"),
                style = NameStyle.copy(color = if (plugin == null || bypassed) Colors.dim else Colors.text),
                modifier = Modifier.fillMaxWidth(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if(plugin!=null) {
            val p = plugin.ports.firstOrNull()
            val summary = if (p == null || effect.values.isEmpty()) "" else {
                val (label,unit)=splitPortName(p.name)
                when(plugin.id) {
                    TUNE -> scales.getOrNull(effect.values.getOrNull(1)?.toInt() ?: 0).orEmpty()
                    "builtin:nos_eq7" -> "7 bands"
                    else -> label + " " + formatPortValue(p,effect.values.first(),unit)
                }
            }
                Text("$summary · ${fxText(effect.mix,true)}% wet",style=DimStyle,maxLines=1,overflow=TextOverflow.Ellipsis)
            }
            }
            if (plugin != null) {
                Toggle(if (bypassed) "Off" else "On", !bypassed, Colors.green, onClick = {
                    controller.setEffectState(trackId, index, !bypassed, effect.mix)
                }, modifier = Modifier.width(56.dp))
            }
        }
        if (plugin == null) {
            Text("Plugin file missing, kept but not running", style = DimStyle, modifier = Modifier.padding(vertical = 6.dp))
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (many && effect.pluginId != TUNE) {
                // Chain order: the slot moves, the chain rebuilds (brief state reset).
                AppButton("▲", enabled = index > 0 && track.effects[index-1].pluginId != TUNE, accent = Colors.dim, fontSize = 11.sp,
                    modifier = Modifier.width(48.dp), padding = 0.dp,
                    onClick = { controller.moveEffect(trackId, index, -1) })
                AppButton("▼", enabled = index < track.effects.lastIndex, accent = Colors.dim, fontSize = 11.sp,
                    modifier = Modifier.width(48.dp), padding = 0.dp,
                    onClick = { controller.moveEffect(trackId, index, +1) })
            }
            androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
            AppButton("Remove", accent = Colors.dim,padding=4.dp,onClick = { controller.removeEffect(trackId, index) })
            if(plugin!=null) AppButton("Edit ›",{ui.plugin=OpenFx(trackId,index,plugin.id)},padding=8.dp,filled=true)
        }
    }
}

/** A control's label, its slider and its value. 40 dp a row, so a six
 *  control effect is one card on a phone screen. */
@Composable
private fun ControlRow(
    label: String,
    value: Float,
    readout: String,
    onEdit: (() -> Unit)?,
    onChange: (Float) -> Unit,
    onCommit: () -> Unit,
    onReset: () -> Unit,
    accent: androidx.compose.ui.graphics.Color = Colors.accent,
) {
    Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = DimStyle,
            modifier = Modifier.width(88.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        MiniSlider(
            value = value,
            accent = accent,
            onChange = onChange,
            onCommit = onCommit,
            onReset = onReset,
            modifier = Modifier.weight(1f),
        )
        HSpace(8.dp)
        if (onEdit == null) {
            ValueReadout(readout, Modifier.width(92.dp), onReset = onReset)
        } else {
            Text(readout, Modifier.width(92.dp).clickable(onClickLabel = "Edit $label", onClick = onEdit)
                .padding(vertical = 8.dp), style = MonoStyle.copy(textAlign = TextAlign.End),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun MixRow(controller: SongController, trackId: Int, index: Int, bypassed: Boolean, mix: Float) {
    // Wet/dry under the plugin's own controls; 100% = fully wet.
    var live by remember { mutableStateOf<Float?>(null) }
    val shown = live ?: mix
    var edit by remember(trackId, index, controller.song.track(trackId)?.effects) { mutableStateOf(false) }
    if (edit) FxDialog("Wet (%)", mix, 0f, 1f, false, true, { edit = false }, onReset = {
        if (mix != 1f) controller.setEffectState(trackId, index, bypassed, 1f)
    }) {
        controller.setEffectState(trackId, index, bypassed, it)
    }
    ControlRow(
        label = "Wet mix",
        value = shown,
        readout = fxText(shown, true) + "%",
        onEdit = { edit = true },
        accent = Colors.accent,
        // The drag only previews; the song takes the value on release, as
        // one undo step, and only when it moved.
        onChange = { pos ->
            live = pos
            controller.previewEffectMix(trackId, index, bypassed, pos)
        },
        onCommit = {
            live?.let { if (it != mix) controller.setEffectState(trackId, index, bypassed, it) }
            live = null
        },
        onReset = {
            live = null
            if (mix != 1f) controller.setEffectState(trackId, index, bypassed, 1f)
        },
    )
}

@Composable
internal fun PortRow(
    controller: SongController,
    trackId: Int,
    index: Int,
    portIndex: Int,
    port: PluginPort,
    value: Float,
    dial: androidx.compose.ui.unit.Dp? = null,
) {
    var live by remember { mutableStateOf<Float?>(null) }
    val (label, unit) = splitPortName(port.name)
    var edit by remember(trackId, index, portIndex, controller.song.track(trackId)?.effects) { mutableStateOf(false) }
    fun applyNumber(number: Float) {
        if (value == number) return
        controller.beginGesture()
        controller.setEffectValue(trackId, index, portIndex, number)
    }
    if (edit) FxDialog(port.name, value, port.min, port.max, port.integer, false,
        { edit = false }, { applyNumber(port.def) }, ::applyNumber)
    if (dial!=null) {
        if(port.toggled) {
            Toggle(label,value!=0f,Colors.green,{applyNumber(if(value==0f) 1f else 0f)})
            return
        }
        Column(horizontalAlignment=Alignment.CenterHorizontally) {
            Text(label,style=NameStyle,textAlign=TextAlign.Center)
            Dial(label,live ?: portToPos(port,value),dial,{ p ->
                live=p
                controller.previewEffectValue(trackId,index,portIndex,posToPort(port,p))
            },{
                live?.let { applyNumber(posToPort(port,it)) }
                live=null
            }, { live=null;applyNumber(port.def) })
            Text(formatPortValue(port,live?.let { posToPort(port,it) } ?: value,unit),
                modifier=Modifier.heightIn(min=48.dp).clickable(onClickLabel="Edit $label"){edit=true}
                    .padding(vertical=10.dp,horizontal=4.dp),
                style=MonoStyle.copy(color=Ceramic.ink),textAlign=TextAlign.Center)
        }
        return
    }
    ControlRow(
        label = label,
        onEdit = if (port.toggled) null else ({ edit = true }),
        value = live ?: portToPos(port, value),
        readout = formatPortValue(port, live?.let { posToPort(port, it) } ?: value, unit),
        onChange = { p ->
            live = p
            controller.previewEffectValue(trackId, index, portIndex, posToPort(port, p))
        },
        onCommit = {
            // setEffectValue is no undo step itself: push one, only for a move.
            live?.let { posToPort(port, it) }?.takeIf { it != value }?.let {
                controller.beginGesture()
                controller.setEffectValue(trackId, index, portIndex, it)
            }
            live = null
        },
        onReset = {
            live = null
            if (value != port.def) {
                controller.beginGesture()
                controller.setEffectValue(trackId, index, portIndex, port.def)
            }
        },
    )
}

/** "Threshold (dB)" -> "Threshold" and "dB": the unit rides with the value. */
private fun splitPortName(name: String): Pair<String, String> {
    val open = name.lastIndexOf(" (")
    if (open < 0 || !name.endsWith(")")) return name to ""
    return name.substring(0, open) to name.substring(open + 2, name.length - 1)
}

// Slider position <-> port value, honoring the LADSPA log/integer hints.
private fun portToPos(port: PluginPort, value: Float): Float {
    if (port.toggled) return if (value > 0.5f) 1f else 0f
    return if (port.logarithmic && port.min > 0f) {
        (ln(value.coerceIn(port.min, port.max) / port.min) / ln(port.max / port.min))
    } else {
        ((value - port.min) / (port.max - port.min)).coerceIn(0f, 1f)
    }
}

private fun posToPort(port: PluginPort, pos: Float): Float {
    if (port.toggled) return if (pos > 0.5f) 1f else 0f
    var v = if (port.logarithmic && port.min > 0f) {
        port.min * (port.max / port.min).pow(pos)
    } else {
        port.min + pos * (port.max - port.min)
    }
    if (port.integer) v = round(v)
    return v.coerceIn(port.min, port.max)
}

private fun formatPortValue(port: PluginPort, value: Float, unit: String): String {
    val number = when {
        port.toggled -> return if (value > 0.5f) "On" else "Off"
        port.integer -> "%.0f".format(value)
        else -> fxText(value)
    }
    return when {
        unit.isEmpty() -> number
        unit == "%" || unit.startsWith(":") -> number + unit
        else -> "$number $unit"
    }
}

@Composable
private fun FxDialog(
    title: String, initial: Float, min: Float, max: Float, integer: Boolean, percent: Boolean,
    close: () -> Unit, onReset: () -> Unit, applyValue: (Float) -> Unit,
) {
    var input by remember { mutableStateOf(fxText(initial, percent)) }
    val result = parseFx(input, min, max, integer, percent)
    AlertDialog(
        onDismissRequest = close,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = input,
                    onValueChange = { if (it.length <= 64) input = it },
                    singleLine = true,
                    isError = result == null,
                    keyboardOptions = KeyboardOptions(keyboardType = if (integer) KeyboardType.Number else KeyboardType.Decimal),
                    supportingText = {
                        val prefix = if (integer) "Whole numbers " else ""
                        Text(prefix + fxText(min, percent) + " to " + fxText(max, percent))
                    },
                )
                Row {
                    if (min < 0f) TextButton(onClick = {
                        input = if (input.startsWith("-")) input.drop(1) else "-" + input.removePrefix("+")
                    }) { Text("±") }
                    TextButton(onClick = { close(); onReset() }) { Text("Reset") }
                }
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
        confirmButton = {
            TextButton(enabled = result != null, onClick = {
                close()
                if (result != null && result != initial) applyValue(result)
            }) { Text("Apply") }
        },
    )
}

@Composable
internal fun Choice(label: String, choices: List<String>, current: Int, change: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = DimStyle, modifier = Modifier.weight(1f))
        androidx.compose.foundation.layout.Box {
            AppButton(choices.getOrNull(current).orEmpty() + " ▾", { open = true })
            androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                choices.forEachIndexed { i, name ->
                    androidx.compose.material3.DropdownMenuItem(text = { Text(name) }, onClick = {
                        open = false
                        if (i != current) change(i)
                    })
                }
            }
        }
    }
}

@Composable
internal fun TuneReading(controller: SongController, track: org.paw.app.model.Track) {
    Text(controller.tuneIndicator(track), style = MonoStyle)
}
