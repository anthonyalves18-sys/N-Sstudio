package org.paw.app.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlin.math.*
import org.paw.app.SongController
import org.paw.app.TUNE
import org.paw.app.model.*

private data class Target(val key: AutoLane, val name: String, val base: Float, val spec: PluginPort) {
    val unit = splitPortName(spec.name).second
    fun display(v: Float) = when (key.kind) {
        AUTO_GAIN -> if (v <= 0) -96f else 20f * log10(v)
        AUTO_PAN, AUTO_FX_WET -> v * 100
        else -> v
    }
    fun parse(raw: String): Float? {
        val n = raw.replace(',', '.').toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
        val v = when (key.kind) {
            AUTO_GAIN -> if (n <= -96f) 0f else 10f.pow(n / 20)
            AUTO_PAN, AUTO_FX_WET -> n / 100
            else -> n
        }
        return v.takeIf { it in spec.min..spec.max }
    }
    fun norm(v: Float) = if (key.kind == AUTO_GAIN) ((display(v) + 60f) / 72.0412f).coerceIn(0f, 1f)
        else portToPos(spec, v)
    fun value(y: Float): Float {
        val x = y.coerceIn(0f, 1f)
        return if (key.kind != AUTO_GAIN) posToPort(spec, x)
            else if (x == 0f) 0f else 10f.pow((72.0412f*x-60)/20f).coerceAtMost(4f)
    }
}

private fun targets(track: Track, catalog: List<PluginInfo>) = buildList {
    fun port(name: String, lo: Float, hi: Float) = PluginPort(name, 0f, lo, hi, false, false, false)
    val prefix = if (track.id == MASTER_TRACK_ID) "Master " else ""
    add(Target(AutoLane(AUTO_GAIN), prefix + "Volume", track.gain, port("Volume (dB)", 0f, 4f)))
    add(Target(AutoLane(AUTO_PAN), prefix + "Pan", track.pan, port("Pan (%)", -1f, 1f)))
    track.effects.forEachIndexed { i, fx ->
        val info = catalog.find { it.id == fx.pluginId } ?: return@forEachIndexed
        if (info.id == TUNE) return@forEachIndexed
        val label = (i + 1).toString() + " " + effectName(info.name) + " · "
        add(Target(AutoLane(AUTO_FX_WET, i), label + "Wet", fx.mix, port("Wet (%)", 0f, 1f)))
        info.ports.forEachIndexed { p, param ->
            val band = if (info.id == "builtin:nos_eq7") "B" + (p / 5 + 1) + " " else ""
            if (param.canAutomate() && p in fx.values.indices)
                add(Target(AutoLane(AUTO_FX_PARAM, i, p), label + band + param.name, fx.values[p], param))
        }
    }
}

internal fun PluginPort.canAutomate() = !toggled && !integer && max > min && min.isFinite() && max.isFinite()
internal val LocalAutomationUi = staticCompositionLocalOf<SongUi?> { null }
internal data class LaneKey(val id: Int, val kind: Int, val slot: Int, val port: Int)
internal fun AutoLane.key(id: Int) = LaneKey(id, kind, slot, port)
internal data class AutoCopy(val spec: PluginPort, val length: Long, val points: List<AutoPoint>)

internal fun SongUi.reveal(c: SongController, id: Int, lane: AutoLane) {
    if (c.song.track(id)?.automation?.none { it.sameTarget(lane) } == true) c.writeLane(id, lane, lane)
    openLanes += id
    hidden -= lane.key(id)
    collapsed -= lane.key(id)
    mode = SongMode.Tracks
    close()
    scrollLane = lane.key(id)
    c.selectedTrack = id
    c.selectedClip = null
}

@Composable
internal fun AutomationSwitch(c: SongController, ui: SongUi, track: Track) {
    val open = track.id in ui.openLanes
    val master = track.id == MASTER_TRACK_ID
    Box(Modifier.size(if (master) 26.dp else 22.dp, 18.dp)
        .background(if (open) productionInk else Colors.well).clickable {
            if (open) ui.openLanes -= track.id
            else {
                ui.openLanes += track.id
                if (track.automation.isEmpty()) ui.pickLane = track.id
                else ui.scrollLane = track.automation.first().key(track.id)
            }
        }, contentAlignment = Alignment.Center) {
        Text(if (master) "M·A" else "A", style = MonoStyle.copy(fontSize = 10.sp,
            color = if (open) Colors.raised else if (track.automation.isEmpty()) Colors.dim else productionInk))
    }
}

internal fun SongUi.autoHeight(t: Track): Dp {
    if (t.id !in openLanes) return 0.dp
    return (29 + t.automation.sumOf { lane ->
        val key = lane.key(t.id)
        when (key) { in hidden -> 0; in collapsed -> 29; else -> 133 }.toLong()
    }.toInt()).dp
}

@Composable
internal fun Lanes(c: SongController, ui: SongUi, t: Track, tl: TimelineState, header: Dp) {
    if (t.id !in ui.openLanes) return
    val list = remember(t, c.catalog) { targets(t, c.catalog) }
    if (ui.pickLane == t.id) {
        var search by remember { mutableStateOf("") }
        StudioSheet(t.name + "  /  Automation", { ui.pickLane = null }) {
            StudioInput("Find a control", search) { search = it }
            list.filter { it.name.contains(search, true) }.forEach { target ->
                val key = target.key
                val exists = t.automation.any { it.sameTarget(key) }
                Text((if (exists) "●  " else "+  ") + target.name, style = MonoStyle.copy(fontSize = 12.sp,
                    color = if (exists) productionInk else Colors.text), modifier = Modifier.fillMaxWidth()
                    .clickable { ui.pickLane = null; ui.reveal(c, t.id, key) }.padding(vertical = 7.dp))
            }
        }
    }
    Row(Modifier.fillMaxWidth().height(29.dp).background(Colors.surface).padding(horizontal = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        KeyCap("+ Lane") { ui.pickLane = t.id }
        KeyCap("Show all") { ui.hidden = ui.hidden.filterNot { it.id == t.id }.toSet() }
        Text(t.name + "  /  Automation", style = MonoDimStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    for (lane in t.automation) {
        val id = lane.key(t.id)
        if (id in ui.hidden) continue
        key(id) {
            val target = list.find { it.key.sameTarget(lane) }
            val small = id in ui.collapsed || target == null
            Column(Modifier.fillMaxWidth().height(if (id in ui.collapsed) 29.dp else 133.dp)
                .background(Colors.panel).border(1.dp, Colors.line).padding(2.dp)) {
                ToolStrip {
                    if (target != null) KeyCap(if (small) "+" else "−") {
                        if (small) ui.collapsed -= id else ui.collapsed += id
                    }
                    Text(target?.name ?: "Unavailable parameter", style = MonoStyle.copy(fontSize = 11.sp, color = productionInk))
                    KeyCap(if (lane.bypass) "Bypassed" else "Read", !lane.bypass) { c.writeLane(t.id, lane, lane.copy(bypass = !lane.bypass)) }
                    KeyCap("Hide") { ui.hidden += id }
                    KeyCap("Reset") { c.writeLane(t.id, lane, lane.copy(points = emptyList())) }
                    KeyCap("Remove") { c.writeLane(t.id, lane, null) }
                }
                if (!small && target != null) Envelope(c, ui, id, tl, header, lane, target)
            }
        }
    }
}

@Composable
private fun Envelope(c: SongController, ui: SongUi, id: LaneKey, tl: TimelineState, header: Dp,
                     lane: AutoLane, target: Target) {
    val sr = c.song.sampleRate
    var selection by remember { mutableStateOf<LongRange?>(null) }
    var draft by remember(lane) { mutableStateOf<AutoLane?>(null) }
    var selecting by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(Curve.Linear) }
    val range = selection
    val selected = lane.points.filter { range != null && it.frame in range }
    val keys = selected.map { it.frame }.toSet()
    val one = selected.singleOrNull()
    val shown = draft ?: lane
    val cursor = c.playheadFrame
    val v = (if (draft == null) one?.value else null) ?: shown.evaluate(cursor) ?: target.base
    fun write(next: AutoLane) { c.writeLane(id.id, lane, next) }
    fun frame(x: Float) = c.song.snapFrame(tl.frameAt(x).coerceAtLeast(0), ui.snap)
    fun fraction(value: Float) = target.norm(value)
    val isRange = range != null && range.last > range.first
    Row(Modifier.fillMaxWidth().height(75.dp)) {
        Column(Modifier.width(header - 2.dp).padding(4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(target.display(v).fixed() + " " + target.unit, style = MonoStyle.copy(color = productionInk))
            Text(if (isRange) (range!!.first.toDouble()/sr).fixed(3) + " – " + (range.last.toDouble()/sr).fixed(3)
                else ((one?.frame ?: cursor).toDouble()/sr).fixed(4) + " s", style = MonoDimStyle.copy(fontSize = 9.sp))
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                KeyCap(if (isRange) "Punch" else "Edit") { edit = true }
                KeyCap("Range", selecting) { selecting = !selecting; selection = null }
            }
        }
        Canvas(Modifier.weight(1f).fillMaxHeight().clipToBounds().background(Colors.raised)
            .pointerInput(lane, selecting, ui.snap, target) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val pad = 6.dp.toPx()
                    val h = (size.height - 2*pad).coerceAtLeast(1f)
                    fun at(p: AutoPoint) = Offset(tl.pxOf(p.frame), pad + (1-fraction(p.value))*h)
                    val hit = lane.points.minByOrNull { (at(it)-down.position).getDistanceSquared() }
                        ?.takeIf { (at(it)-down.position).getDistance() < 14.dp.toPx() }
                    val start = frame(down.position.x)
                    val old = selection
                    val group = if (hit != null && old != null && hit.frame in old) old else hit?.let { it.frame..it.frame }
                    val moving = lane.points.filter { group != null && it.frame in group }.map { it.frame }.toSet()
                    if (currentEvent.buttons.isSecondaryPressed && hit != null) {
                        selection = hit.frame..hit.frame
                        mode = hit.curve
                        edit = true
                        down.consume()
                        return@awaitEachGesture
                    }
                    down.consume()
                    var last = down.position
                    var moved = false
                    var shift = 0L
                    do {
                        val ev = awaitPointerEvent()
                        val change = ev.changes.firstOrNull { it.id == down.id } ?: break
                        last = change.position
                        val d = last - down.position
                        moved = moved || d.getDistance() > viewConfiguration.touchSlop
                        if (selecting) {
                            val end = frame(last.x)
                            selection = minOf(start, end)..maxOf(start, end)
                        } else if (moved && hit != null) {
                            val fine = if (ev.keyboardModifiers.isShiftPressed) .1f else 1f
                            shift = (frame(tl.pxOf(hit.frame) + d.x*fine) - hit.frame).coerceAtLeast(-moving.min())
                            draft = lane.move(moving, shift) { target.value(fraction(it) - d.y * fine / h) }
                        }
                        change.consume()
                    } while (change.pressed)
                    when {
                        selecting -> selecting = false
                        hit != null -> {
                            draft?.let { write(it) }
                            mode = hit.curve
                            selection = if (moved && group != null) (group.first+shift)..(group.last+shift) else hit.frame..hit.frame
                        }
                        else -> {
                            val f = frame(last.x)
                            write(lane.insert(listOf(AutoPoint(f, target.value(1-(last.y-pad)/h), mode))))
                            selection = f..f
                        }
                    }
                    draft = null
                }
            }) {
            drawGrid(tl, c.song, ui.clockAsTime)
            val pad = 6.dp.toPx()
            fun y(value: Float) = pad + (1 - fraction(value))*(size.height-2*pad)
            if (range != null) drawRect(productionInk.copy(alpha = .14f), Offset(tl.pxOf(range.first), 0f),
                Size(max(1f, tl.pxOf(range.last)-tl.pxOf(range.first)), size.height))
            val line = if (lane.bypass) Colors.muted else productionInk
            val path = Path()
            for (x in 0..size.width.toInt() step 2) {
                val yy = y(shown.evaluate(tl.frameAt(x.toFloat())) ?: target.base)
                if (x == 0) path.moveTo(0f, yy) else path.lineTo(x.toFloat(), yy)
            }
            drawPath(path, line, style = Stroke(1.7.dp.toPx()))
            for (p in shown.points) {
                val x = tl.pxOf(p.frame)
                if (x in 0f..size.width) {
                    val center = Offset(x,y(p.value))
                    drawCircle(line, 4.5.dp.toPx(), center)
                    drawCircle(if (p.frame in keys) Ceramic.amber else Colors.raised, 2.6.dp.toPx(), center)
                }
            }
            val x = tl.pxOf(cursor)
            drawLine(Colors.red, Offset(x,0f), Offset(x,size.height), 1.dp.toPx())
        }
    }
    ToolStrip {
        KeyCap(mode.name) {
            mode = Curve.entries[(mode.ordinal+1)%Curve.entries.size]
            if (keys.isNotEmpty()) write(lane.copy(points = lane.points.map { if (it.frame in keys) it.copy(curve = mode, phaseFrom = 0.0, phaseUntil = 1.0) else it }))
        }
        KeyCap("Loop range", enabled = c.song.loopEnd > c.song.loopStart) { selection = c.song.loopStart..c.song.loopEnd }
        KeyCap("Copy", enabled = range != null) {
            if (range != null) {
                val a = range.first
                val b = range.last
                val pts = lane.region(a,b,target.base)
                ui.autoCopy = AutoCopy(target.spec, b-a+1, pts)
            }
        }
        val copied = ui.autoCopy
        KeyCap("Paste at head", enabled = copied?.spec == target.spec) {
            copied?.let {
                val a = c.song.snapFrame(cursor, ui.snap)
                val shifted = it.points.map { p -> p.copy(frame = a+p.frame) }
                write(if (it.length == 1L) lane.insert(shifted) else lane.punch(a, a + it.length, target.base, shifted))
                selection = a..(a+it.length-1)
            }
        }
        KeyCap("Delete", enabled = selected.isNotEmpty()) {
            write(lane.copy(points = lane.points.filterNot { it.frame in keys }))
            selection = null
        }
        KeyCap("Clear range", enabled = isRange) {
            if (range != null) write(lane.punch(range.first, range.last, target.base, listOf(AutoPoint(range.first, target.base, Curve.Hold))))
        }
        KeyCap("Deselect") { selection = null }
    }
    if (edit) {
        var a by remember { mutableStateOf(((range?.first ?: cursor).toDouble()/sr).fixed(6)) }
        var b by remember { mutableStateOf(((range?.last ?: cursor).toDouble()/sr).fixed(6)) }
        var number by remember { mutableStateOf(target.display(v).fixed(5)) }
        StudioSheet(target.name, { edit = false }) {
            StudioInput(if (isRange) "Start (s)" else "Time (s)", a) { a = it }
            if (isRange) StudioInput("End (s)", b) { b = it }
            StudioInput("Value " + target.unit, number) { number = it }
            val start = a.secondsFrame(sr)
            val end = b.secondsFrame(sr)
            val value = target.parse(number)
            Text("Manual  " + target.display(target.base).fixed() + " " + target.unit +
                "   ·   Limits  " + target.display(target.spec.min).fixed() + " to " +
                target.display(target.spec.max).fixed(), style = MonoDimStyle)
            if (isRange) Text("Returns to the prior curve at the end of the range.", style = DimStyle)
            if (!isRange) ToolStrip {
                Curve.entries.forEach { shape -> KeyCap(shape.name, shape == mode) { mode = shape } }
            }
            KeyCap(if (isRange) "Set range" else "Apply point", true,
                start != null && value != null && (!isRange || (end != null && end > start))) {
                if (start != null && value != null) {
                    if (isRange && end != null) {
                        write(lane.punch(start, end, target.base, listOf(AutoPoint(start, value, Curve.Hold))))
                        selection = start..end
                    } else {
                        val cleaned = if (one != null) lane.clearRange(one.frame, one.frame) else lane
                        val point = if (one != null && one.curve == mode) one.copy(frame=start,value=value) else AutoPoint(start,value,mode)
                        write(cleaned.insert(listOf(point)))
                        selection = start..start
                    }
                    edit = false
                }
            }
        }
    }
}
