package org.paw.app.midi

import kotlin.math.roundToLong
import org.paw.app.model.MIDI_EV_CC
import org.paw.app.model.MIDI_EV_CHANNEL_PRESSURE
import org.paw.app.model.MIDI_EV_NOTE_OFF
import org.paw.app.model.MIDI_EV_NOTE_ON
import org.paw.app.model.MIDI_EV_PITCH_BEND
import org.paw.app.model.MIDI_EV_POLY_AFTERTOUCH
import org.paw.app.model.MidiBend
import org.paw.app.model.MidiCc
import org.paw.app.model.MidiClip
import org.paw.app.model.MidiNote
import org.paw.app.model.MidiPressure
import org.paw.app.model.Song
import org.paw.app.model.TICKS_PER_QUARTER
import org.paw.app.model.TRACK_INSTRUMENT

/** One currently held note in an active MIDI recording pass (grows live to playhead). */
data class LiveActiveNote(
    val trackId: Int,
    val pitch: Int,
    val channel: Int,
    val startTick: Long,
    val velocity: Int,
)

/** Live visual state of a sounding key on the miniature MPK and Piano Roll. */
data class LiveNoteVisual(
    val pitch: Int,
    val sourceNote: Int,
    val velocity: Int,
    val channel: Int,
    val isTrigger: Boolean = true,
    val isGeneratedChord: Boolean = false,
    val pedalHeld: Boolean = false,
    val startedMs: Long = 0L,
)

/** Live visual state of an MPK mini IV pad (Bank A 0..7, Bank B 8..15). */
data class LivePadVisual(
    val padIndex: Int,
    val bankB: Boolean,
    val velocity: Int,
    val pressure: Float = 0f,
    val active: Boolean = false,
    val lastHitMs: Long = 0L,
)

/** Transient knob/encoder HUD showing assigned parameter name, value, and pickup target. */
data class LiveKnobHud(
    val slot: Int,
    val name: String,
    val valueText: String,
    val norm: Float,
    val hardwareNorm: Float,
    val caught: Boolean,
    val timestampMs: Long,
)

/** Short local timing preview when auditioning while stopped. */
data class StoppedPreviewNote(
    val pitch: Int,
    val channel: Int,
    val velocity: Int,
    val startMs: Long,
    val endMs: Long,
)

/** Bounded, read-only view of an ongoing recording pass for live Piano Roll rendering. */
data class LivePassSnapshot(
    val trackId: Int,
    val activeNotes: List<LiveActiveNote>,
    val completedNotes: List<MidiNote>,
    val regionStartTick: Long,
    val regionEndTick: Long,
)

/**
 * Captures live MIDI performances into tick-based [MidiClip]s during recording
 * (Linear, Punch-in, Loop Record, Overdub, Replace, Start-on-First-Note):
 * - Exposes a live read-only [LivePassSnapshot] so held notes grow in real time
 *   and released notes remain visible immediately before Stop.
 * - Atomically commits each loop pass on wrap (audible on the next lap and
 *   independently undoable) while preserving held keys across the wrap cleanly.
 * - Preserves overlapping same pitches via per-(channel, pitch) FIFO queues.
 * - Never touches vocal/audio tracks.
 */
class MidiCaptureRecorder {
    private data class OpenNote(val pitch: Int, val channel: Int, val startTick: Long, val velocity: Int)
    private data class TrackBuf(
        val openNotes: MutableMap<Int, ArrayDeque<OpenNote>> = HashMap(),
        val notes: MutableList<MidiNote> = mutableListOf(),
        val cc: MutableList<MidiCc> = mutableListOf(),
        val bends: MutableList<MidiBend> = mutableListOf(),
        val pressures: MutableList<MidiPressure> = mutableListOf(),
        var minTick: Long = Long.MAX_VALUE,
        var maxTick: Long = 0L,
    )

    var active: Boolean = false
        private set
    var overdub: Boolean = true
        private set
    var targetTracks: Set<Int> = emptySet()
        private set
    private var nextNoteId: Int = 1000
    private var lastTickObserved: Long = 0L
    private var passStartTick: Long = 0L
    private val buffers = HashMap<Int, TrackBuf>()

    @Synchronized
    fun start(trackIds: Set<Int>, isOverdub: Boolean, startTick: Long, initialNoteId: Int) {
        buffers.clear()
        targetTracks = trackIds
        overdub = isOverdub
        active = trackIds.isNotEmpty()
        passStartTick = startTick.coerceAtLeast(0L)
        lastTickObserved = passStartTick
        nextNoteId = initialNoteId.coerceAtLeast(1)
        for (id in trackIds) buffers[id] = TrackBuf()
    }

    @Synchronized
    fun cancel() {
        active = false
        buffers.clear()
        targetTracks = emptySet()
    }

    @Synchronized
    fun onTickAdvance(currentTick: Long, loopEnabled: Boolean, loopStartTick: Long, loopEndTick: Long) {
        if (!active) return
        if (loopEnabled && loopEndTick > loopStartTick && currentTick < lastTickObserved && lastTickObserved >= loopStartTick) {
            closeAllOpenNotesAt(loopEndTick)
        }
        lastTickObserved = currentTick.coerceAtLeast(0L)
    }

    /**
     * Detects a loop wrap during MIDI recording, atomically commits the finished lap
     * to [song] (so the user hears Lap 1 on Lap 2 and can undo each lap separately),
     * and carries any currently held keys seamlessly into the new lap without retriggering.
     */
    @Synchronized
    fun commitLoopPassIfWrapped(
        song: Song,
        currentTick: Long,
        loopEnabled: Boolean,
        loopStartTick: Long,
        loopEndTick: Long,
    ): Pair<Song, Boolean> {
        if (!active) return song to false
        val wrapped = loopEnabled && loopEndTick > loopStartTick &&
            currentTick < lastTickObserved && lastTickObserved >= loopStartTick
        lastTickObserved = currentTick.coerceAtLeast(0L)
        if (!wrapped) return song to false

        // Snapshot held keys so we can carry them into the new lap cleanly.
        val carried = HashMap<Int, List<OpenNote>>()
        for ((trackId, buf) in buffers) {
            val held = buf.openNotes.values.flatten()
            if (held.isNotEmpty()) carried[trackId] = held
            closeAllOpenNotesInBuf(buf, loopEndTick)
        }

        val (updated, changed) = applyBuffersToSong(song)

        // Reset pass buffers for the next lap while keeping held keys open from loopStartTick.
        for ((trackId, buf) in buffers) {
            buf.notes.clear()
            buf.cc.clear()
            buf.bends.clear()
            buf.pressures.clear()
            buf.openNotes.clear()
            buf.minTick = Long.MAX_VALUE
            buf.maxTick = 0L
            for (h in carried[trackId].orEmpty()) {
                val key = (h.channel shl 8) or (h.pitch and 0x7F)
                buf.openNotes.getOrPut(key) { ArrayDeque() }.addLast(h.copy(startTick = loopStartTick))
                buf.minTick = minOf(buf.minTick, loopStartTick)
                buf.maxTick = maxOf(buf.maxTick, loopStartTick)
            }
        }
        passStartTick = loopStartTick
        return updated to changed
    }

    @Synchronized
    fun recordEvent(trackId: Int, type: Int, channel: Int, data1: Int, data2: Int, value: Float, tick: Long) {
        if (!active || trackId !in targetTracks) return
        val buf = buffers[trackId] ?: return
        val t = tick.coerceAtLeast(0L)
        buf.minTick = minOf(buf.minTick, t)
        buf.maxTick = maxOf(buf.maxTick, t)
        val key = (channel shl 8) or (data1 and 0x7F)

        when (type) {
            MIDI_EV_NOTE_ON -> {
                if (data2 <= 0) {
                    closeNote(buf, key, t)
                } else {
                    val queue = buf.openNotes.getOrPut(key) { ArrayDeque() }
                    // Cap overlapping identical pitch stack to prevent runaway memory
                    if (queue.size >= 8) closeNote(buf, key, t)
                    queue.addLast(OpenNote(data1 and 0x7F, channel and 0x0F, t, data2.coerceIn(1, 127)))
                }
            }
            MIDI_EV_NOTE_OFF -> closeNote(buf, key, t)
            MIDI_EV_CC -> {
                if (buf.cc.size < 4096) buf.cc += MidiCc(t, data1 and 0x7F, data2 and 0x7F, channel and 0x0F)
            }
            MIDI_EV_PITCH_BEND -> {
                if (buf.bends.size < 4096) buf.bends += MidiBend(t, value.coerceIn(-1f, 1f), channel and 0x0F)
            }
            MIDI_EV_CHANNEL_PRESSURE -> {
                if (buf.pressures.size < 4096) buf.pressures += MidiPressure(t, value.coerceIn(0f, 1f), -1, channel and 0x0F)
            }
            MIDI_EV_POLY_AFTERTOUCH -> {
                if (buf.pressures.size < 4096) buf.pressures += MidiPressure(t, value.coerceIn(0f, 1f), data1 and 0x7F, channel and 0x0F)
            }
        }
    }

    /** Bounded read-only snapshot for drawing live growing bars in the Piano Roll. */
    @Synchronized
    fun liveSnapshot(trackId: Int, nowTick: Long, beatsPerBar: Int): LivePassSnapshot? {
        if (!active || trackId !in targetTracks) return null
        val buf = buffers[trackId] ?: return null
        val activeList = ArrayList<LiveActiveNote>(16)
        for (q in buf.openNotes.values) {
            for (o in q) {
                activeList += LiveActiveNote(trackId, o.pitch, o.channel, o.startTick, o.velocity)
            }
        }
        val completed = if (buf.notes.size <= 512) buf.notes.toList() else buf.notes.takeLast(512)
        val barTicks = TICKS_PER_QUARTER * beatsPerBar.coerceAtLeast(1).toLong()
        val rawStart = if (buf.minTick < Long.MAX_VALUE) buf.minTick else passStartTick
        val regionStart = (rawStart / barTicks) * barTicks
        val rawEnd = maxOf(nowTick, buf.maxTick, regionStart + barTicks)
        val regionEnd = (((rawEnd + barTicks - 1L) / barTicks) * barTicks).coerceAtLeast(regionStart + barTicks)
        return LivePassSnapshot(
            trackId = trackId,
            activeNotes = activeList,
            completedNotes = completed,
            regionStartTick = regionStart,
            regionEndTick = regionEnd,
        )
    }

    @Synchronized
    fun finishAndApply(song: Song, endTick: Long): Pair<Song, Boolean> {
        if (!active) return song to false
        active = false
        closeAllOpenNotesAt(endTick.coerceAtLeast(lastTickObserved))
        val result = applyBuffersToSong(song)
        buffers.clear()
        return result
    }

    private fun applyBuffersToSong(song: Song): Pair<Song, Boolean> {
        var updated = song
        var changed = false
        val barTicks = TICKS_PER_QUARTER * song.beatsPerBar.toLong()

        for ((trackId, buf) in buffers) {
            if (buf.notes.isEmpty() && buf.cc.isEmpty() && buf.bends.isEmpty() && buf.pressures.isEmpty()) continue
            val track = updated.track(trackId) ?: continue
            if (track.kind != TRACK_INSTRUMENT) continue

            val cfg = track.instrument
            val timing = if (cfg?.recordQEnabled == true) cfg.recordQ else org.paw.app.model.MidiQuantize()
            val pass = buf.notes.minOfOrNull { it.id } ?: 0
            val recorded = buf.notes.map { it.copy(timing = timing, pass = pass) }
            val spanStart = (buf.minTick / barTicks) * barTicks
            val spanEnd = (((buf.maxTick + barTicks - 1L) / barTicks) * barTicks).coerceAtLeast(spanStart + barTicks)

            val existing = track.midiClips.firstOrNull { clip ->
                clip.startTick < spanEnd && clip.endTick > spanStart
            }

            val nextClips = if (existing != null) {
                val mergedStart = minOf(existing.startTick, spanStart)
                val mergedEnd = maxOf(existing.endTick, spanEnd)
                val shiftOld = existing.startTick - mergedStart

                val recordedChannels = recorded.mapTo(mutableSetOf()) { it.channel }
                val oldNotes = existing.notes.map { it.copy(startTick = it.startTick + shiftOld) }.let { list ->
                    if (overdub) list
                    else list.filterNot { n ->
                        val absStart = mergedStart + n.startTick
                        n.channel in recordedChannels && absStart in buf.minTick..buf.maxTick
                    }
                }
                val newNotes = recorded.map { it.copy(startTick = (it.startTick - mergedStart).coerceAtLeast(0L)) }
                val oldCc = existing.cc.map { it.copy(tick = it.tick + shiftOld) }
                val newCc = buf.cc.map { it.copy(tick = (it.tick - mergedStart).coerceAtLeast(0L)) }
                val oldBends = existing.bends.map { it.copy(tick = it.tick + shiftOld) }
                val newBends = buf.bends.map { it.copy(tick = (it.tick - mergedStart).coerceAtLeast(0L)) }
                val oldPress = existing.pressures.map { it.copy(tick = it.tick + shiftOld) }
                val newPress = buf.pressures.map { it.copy(tick = (it.tick - mergedStart).coerceAtLeast(0L)) }

                val merged = existing.copy(
                    startTick = mergedStart,
                    lengthTicks = (mergedEnd - mergedStart).coerceAtLeast(barTicks),
                    notes = (oldNotes + newNotes).sortedBy { it.startTick },
                    cc = (oldCc + newCc).sortedBy { it.tick },
                    bends = (oldBends + newBends).sortedBy { it.tick },
                    pressures = (oldPress + newPress).sortedBy { it.tick },
                )
                track.midiClips.map { if (it.id == existing.id) merged else it }
            } else {
                val clipId = updated.nextClipId
                updated = updated.copy(nextClipId = clipId + 1)
                val created = MidiClip(
                    id = clipId,
                    name = "${track.name} MIDI",
                    startTick = spanStart,
                    lengthTicks = (spanEnd - spanStart).coerceAtLeast(barTicks),
                    notes = recorded.map { it.copy(startTick = (it.startTick - spanStart).coerceAtLeast(0L)) }.sortedBy { it.startTick },
                    cc = buf.cc.map { it.copy(tick = (it.tick - spanStart).coerceAtLeast(0L)) }.sortedBy { it.tick },
                    bends = buf.bends.map { it.copy(tick = (it.tick - spanStart).coerceAtLeast(0L)) }.sortedBy { it.tick },
                    pressures = buf.pressures.map { it.copy(tick = (it.tick - spanStart).coerceAtLeast(0L)) }.sortedBy { it.tick },
                )
                track.midiClips + created
            }
            updated = updated.withTrack(track.copy(midiClips = nextClips))
            changed = true
        }
        return updated to changed
    }

    private fun closeNote(buf: TrackBuf, key: Int, endTick: Long) {
        val queue = buf.openNotes[key] ?: return
        val open = queue.removeFirstOrNull() ?: return
        if (queue.isEmpty()) buf.openNotes.remove(key)
        val len = (endTick - open.startTick).coerceAtLeast(1L)
        buf.notes += MidiNote(nextNoteId++, open.pitch, open.startTick, len, open.velocity, open.channel)
        buf.maxTick = maxOf(buf.maxTick, open.startTick + len)
    }

    private fun closeAllOpenNotesInBuf(buf: TrackBuf, endTick: Long) {
        val keys = buf.openNotes.keys.toList()
        for (k in keys) {
            while (buf.openNotes.containsKey(k)) {
                closeNote(buf, k, endTick)
            }
        }
    }

    private fun closeAllOpenNotesAt(endTick: Long) {
        for (buf in buffers.values) closeAllOpenNotesInBuf(buf, endTick)
    }
}

/**
 * Bounded, project-scoped retrospective MIDI capture buffer.
 * Retains up to the last 4 bars of live MIDI played during playback so the user
 * can press "Keep Last Phrase" without losing an inspired take. Zero mic capture.
 */
class RetrospectiveMidiBuffer(
    private val maxEvents: Int = 2048,
) {
    private data class Captured(
        val trackId: Int,
        val tick: Long,
        val type: Int,
        val channel: Int,
        val data1: Int,
        val data2: Int,
        val value: Float,
    )

    private val ring = ArrayDeque<Captured>(maxEvents)
    var enabled: Boolean = true

    fun clear() {
        ring.clear()
    }

    fun hasPhrase(trackId: Int): Boolean = ring.any { it.trackId == trackId && it.type == MIDI_EV_NOTE_ON }

    fun push(trackId: Int, tick: Long, type: Int, channel: Int, data1: Int, data2: Int, value: Float, maxSpanTicks: Long) {
        if (!enabled) return
        if (ring.size >= maxEvents) ring.removeFirst()
        val t = tick.coerceAtLeast(0L)
        ring.addLast(Captured(trackId, t, type, channel, data1, data2, value))
        val cutoff = t - maxSpanTicks
        while (ring.isNotEmpty() && ring.first().tick < cutoff) ring.removeFirst()
    }

    fun buildClip(trackId: Int, clipId: Int, clipName: String, beatsPerBar: Int, startNoteId: Int = 5000): MidiClip? {
        val evs = ring.filter { it.trackId == trackId }
        if (evs.none { it.type == MIDI_EV_NOTE_ON }) return null
        val barTicks = TICKS_PER_QUARTER * beatsPerBar.coerceAtLeast(1).toLong()
        val minTick = evs.minOf { it.tick }
        val maxTick = evs.maxOf { it.tick }
        val clipStart = (minTick / barTicks) * barTicks
        val clipEnd = (((maxTick + barTicks) / barTicks) * barTicks).coerceAtLeast(clipStart + barTicks)

        val open = HashMap<Int, Pair<Long, Int>>()
        val notes = mutableListOf<MidiNote>()
        val cc = mutableListOf<MidiCc>()
        val bends = mutableListOf<MidiBend>()
        val pressures = mutableListOf<MidiPressure>()
        var nid = startNoteId

        for (e in evs) {
            val rel = (e.tick - clipStart).coerceAtLeast(0L)
            val key = (e.channel shl 8) or (e.data1 and 0x7F)
            when (e.type) {
                MIDI_EV_NOTE_ON -> if (e.data2 > 0) open[key] = rel to e.data2 else {
                    open.remove(key)?.let { (st, vel) ->
                        notes += MidiNote(nid++, e.data1, st, (rel - st).coerceAtLeast(60L), vel, e.channel)
                    }
                }
                MIDI_EV_NOTE_OFF -> open.remove(key)?.let { (st, vel) ->
                    notes += MidiNote(nid++, e.data1, st, (rel - st).coerceAtLeast(60L), vel, e.channel)
                }
                MIDI_EV_CC -> cc += MidiCc(rel, e.data1, e.data2, e.channel)
                MIDI_EV_PITCH_BEND -> bends += MidiBend(rel, e.value, e.channel)
                MIDI_EV_CHANNEL_PRESSURE -> pressures += MidiPressure(rel, e.value, -1, e.channel)
                MIDI_EV_POLY_AFTERTOUCH -> pressures += MidiPressure(rel, e.value, e.data1, e.channel)
            }
        }
        val fallbackEnd = (clipEnd - clipStart).coerceAtLeast(TICKS_PER_QUARTER.toLong())
        for ((key, pair) in open) {
            notes += MidiNote(nid++, key and 0x7F, pair.first, (fallbackEnd - pair.first).coerceAtLeast(120L), pair.second, key ushr 8)
        }
        return MidiClip(
            id = clipId,
            name = clipName,
            startTick = clipStart,
            lengthTicks = (clipEnd - clipStart).coerceAtLeast(barTicks),
            notes = notes.sortedBy { it.startTick },
            cc = cc.sortedBy { it.tick },
            bends = bends.sortedBy { it.tick },
            pressures = pressures.sortedBy { it.tick },
        )
    }
}

fun Song.frameToTick(frame: Long): Long =
    if (framesPerTick <= 0.0) 0L else (frame.coerceAtLeast(0L) / framesPerTick).roundToLong()
