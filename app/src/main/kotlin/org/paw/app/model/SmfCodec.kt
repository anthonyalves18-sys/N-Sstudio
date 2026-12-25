package org.paw.app.model

import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt
import kotlin.math.roundToLong

// Standard MIDI File (SMF) Type 0 & Type 1 reader and writer.
// Preserves tempo, channels, tracks, notes, CC, pitch bend, and pressure,
// and reports explicit warnings for unsupported content or tempo conflicts.

data class SmfImportedTrack(
    val name: String,
    val channelHint: Int,
    val clip: MidiClip,
)

data class SmfImportResult(
    val format: Int,
    val tempoBpm: Float?,
    val beatsPerBar: Int?,
    val beatUnit: Int?,
    val tracks: List<SmfImportedTrack>,
    val warnings: List<String>,
)

object SmfCodec {

    fun exportSongToSmf(
        tracks: List<Pair<String, List<MidiClip>>>,
        tempoBpm: Float,
        beatsPerBar: Int = 4,
        beatUnit: Int = 4,
        type0: Boolean = false,
    ): ByteArray {
        val ppqn = TICKS_PER_QUARTER
        val out = ByteArrayOutputStream()
        val format = if (type0 || tracks.size <= 1) 0 else 1
        val trackChunks = ArrayList<ByteArray>()

        if (format == 0) {
            val allClips = tracks.flatMap { it.second }
            val name = tracks.firstOrNull()?.first ?: "NôS MIDI"
            trackChunks.add(encodeTrackChunk(name, allClips, includeTempoMeta = true, tempoBpm = tempoBpm, beatsPerBar = beatsPerBar, beatUnit = beatUnit))
        } else {
            // Conductor track (Track 0) with tempo + time signature
            trackChunks.add(encodeTrackChunk("Tempo", emptyList(), includeTempoMeta = true, tempoBpm = tempoBpm, beatsPerBar = beatsPerBar, beatUnit = beatUnit))
            for ((name, clips) in tracks) {
                trackChunks.add(encodeTrackChunk(name, clips, includeTempoMeta = false, tempoBpm = tempoBpm, beatsPerBar = beatsPerBar, beatUnit = beatUnit))
            }
        }

        // MThd header
        out.write(byteArrayOf('M'.code.toByte(), 'T'.code.toByte(), 'h'.code.toByte(), 'd'.code.toByte()))
        writeInt32BE(out, 6)
        writeInt16BE(out, format)
        writeInt16BE(out, trackChunks.size)
        writeInt16BE(out, ppqn)

        for (chunk in trackChunks) {
            out.write(byteArrayOf('M'.code.toByte(), 'T'.code.toByte(), 'r'.code.toByte(), 'k'.code.toByte()))
            writeInt32BE(out, chunk.size)
            out.write(chunk)
        }
        return out.toByteArray()
    }

    fun importSmf(bytes: ByteArray, projectTempoBpm: Float = 120f): SmfImportResult {
        val warnings = mutableListOf<String>()
        if (bytes.size < 14 || String(bytes, 0, 4) != "MThd") {
            return SmfImportResult(0, null, null, null, emptyList(), listOf("Invalid SMF header (expected MThd)"))
        }
        val headerLen = readInt32BE(bytes, 4)
        val format = readInt16BE(bytes, 8)
        val nTracks = readInt16BE(bytes, 10)
        val division = readInt16BE(bytes, 12)
        if (format !in 0..1) {
            warnings += "SMF format $format is not Type 0 or Type 1; attempting best-effort import."
        }
        if ((division and 0x8000) != 0 || division <= 0) {
            return SmfImportResult(format, null, null, null, emptyList(), listOf("SMPTE time division is unsupported; only PPQN MIDI files are supported."))
        }
        val tickScale = TICKS_PER_QUARTER.toDouble() / division.toDouble()

        var pos = 8 + headerLen
        var firstTempoBpm: Float? = null
        var tempoCount = 0
        var beatsPerBar: Int? = null
        var beatUnit: Int? = null
        var hasSysEx = false
        val imported = mutableListOf<SmfImportedTrack>()
        var nextNoteId = 1

        var trackIndex = 0
        while (pos + 8 <= bytes.size && trackIndex < nTracks) {
            val tag = String(bytes, pos, 4)
            val len = readInt32BE(bytes, pos + 4)
            pos += 8
            if (len < 0 || pos + len > bytes.size) {
                warnings += "Truncated track chunk #$trackIndex."
                break
            }
            if (tag != "MTrk") {
                pos += len
                continue
            }
            val end = pos + len
            var cursor = pos
            var absTick = 0L
            var runningStatus = 0
            var trackName = "MIDI ${trackIndex + 1}"
            val openNotes = HashMap<Int, ArrayDeque<Pair<Long, Int>>>() // (ch<<8)|pitch -> [(startTick, vel)]
            val notes = mutableListOf<MidiNote>()
            val ccs = mutableListOf<MidiCc>()
            val bends = mutableListOf<MidiBend>()
            val pressures = mutableListOf<MidiPressure>()
            val seenChannels = mutableSetOf<Int>()

            while (cursor < end) {
                val (delta, nextC) = readVlq(bytes, cursor, end)
                cursor = nextC
                absTick += delta
                if (cursor >= end) break
                val raw = bytes[cursor].toInt() and 0xFF
                val status: Int
                if (raw >= 0x80) {
                    status = raw
                    cursor++
                    if (status < 0xF0) runningStatus = status
                } else {
                    if (runningStatus == 0) break
                    status = runningStatus
                }
                val scaledTick = (absTick * tickScale).roundToLong().coerceAtLeast(0L)

                if (status == 0xFF) {
                    if (cursor >= end) break
                    val metaType = bytes[cursor++].toInt() and 0xFF
                    val (mLenLong, afterLen) = readVlq(bytes, cursor, end)
                    val mLen = mLenLong.toInt().coerceAtLeast(0)
                    cursor = afterLen
                    if (cursor + mLen > end) break
                    when (metaType) {
                        0x03 -> {
                            val nm = String(bytes, cursor, mLen, Charsets.UTF_8).trim()
                            if (nm.isNotEmpty()) trackName = nm
                        }
                        0x51 -> if (mLen == 3) {
                            val usPerQ = ((bytes[cursor].toInt() and 0xFF) shl 16) or
                                ((bytes[cursor + 1].toInt() and 0xFF) shl 8) or
                                (bytes[cursor + 2].toInt() and 0xFF)
                            if (usPerQ > 0) {
                                val bpm = (60_000_000.0 / usPerQ).toFloat().coerceIn(30f, 300f)
                                if (firstTempoBpm == null) firstTempoBpm = bpm
                                tempoCount++
                            }
                        }
                        0x58 -> if (mLen >= 2) {
                            beatsPerBar = (bytes[cursor].toInt() and 0xFF).coerceIn(1, 16)
                            val denPow = (bytes[cursor + 1].toInt() and 0xFF).coerceIn(0, 4)
                            beatUnit = 1 shl denPow
                        }
                        0x2F -> {
                            cursor += mLen
                            break
                        }
                    }
                    cursor += mLen
                } else if (status == 0xF0 || status == 0xF7) {
                    hasSysEx = true
                    val (sLenLong, afterLen) = readVlq(bytes, cursor, end)
                    cursor = (afterLen + sLenLong.toInt().coerceAtLeast(0)).coerceAtMost(end)
                } else {
                    val hi = status and 0xF0
                    val ch = status and 0x0F
                    seenChannels += ch
                    when (hi) {
                        0x80, 0x90 -> {
                            if (cursor + 2 > end) break
                            val pitch = bytes[cursor++].toInt() and 0x7F
                            val vel = bytes[cursor++].toInt() and 0x7F
                            val key = (ch shl 8) or pitch
                            if (hi == 0x90 && vel > 0) {
                                openNotes.getOrPut(key) { ArrayDeque() }.addLast(scaledTick to vel)
                            } else {
                                val start = openNotes[key]?.removeFirstOrNull()
                                if (start != null) {
                                    notes += MidiNote(
                                        id = nextNoteId++,
                                        pitch = pitch,
                                        startTick = start.first,
                                        lengthTicks = (scaledTick - start.first).coerceAtLeast(30L),
                                        velocity = start.second,
                                        channel = ch,
                                    )
                                }
                            }
                        }
                        0xA0 -> {
                            if (cursor + 2 > end) break
                            val pitch = bytes[cursor++].toInt() and 0x7F
                            val v = bytes[cursor++].toInt() and 0x7F
                            pressures += MidiPressure(scaledTick, v / 127f, note = pitch, channel = ch)
                        }
                        0xB0 -> {
                            if (cursor + 2 > end) break
                            val cc = bytes[cursor++].toInt() and 0x7F
                            val v = bytes[cursor++].toInt() and 0x7F
                            ccs += MidiCc(scaledTick, cc, v, ch)
                        }
                        0xC0 -> {
                            if (cursor + 1 > end) break
                            cursor++ // program change skipped with no error
                        }
                        0xD0 -> {
                            if (cursor + 1 > end) break
                            val v = bytes[cursor++].toInt() and 0x7F
                            pressures += MidiPressure(scaledTick, v / 127f, note = -1, channel = ch)
                        }
                        0xE0 -> {
                            if (cursor + 2 > end) break
                            val lsb = bytes[cursor++].toInt() and 0x7F
                            val msb = bytes[cursor++].toInt() and 0x7F
                            val raw14 = (msb shl 7) or lsb
                            val norm = ((raw14 - 8192) / 8192f).coerceIn(-1f, 1f)
                            bends += MidiBend(scaledTick, norm, ch)
                        }
                        else -> break
                    }
                }
            }
            // Close any dangling unclosed notes cleanly at track end
            val fallbackEnd = (absTick * tickScale).roundToLong().coerceAtLeast(TICKS_PER_QUARTER.toLong())
            for ((key, queue) in openNotes) {
                val ch = key ushr 8
                val pitch = key and 0x7F
                while (queue.isNotEmpty()) {
                    val (st, vel) = queue.removeFirst()
                    notes += MidiNote(nextNoteId++, pitch, st, (fallbackEnd - st).coerceAtLeast(120L), vel, ch)
                }
            }

            if (notes.isNotEmpty() || ccs.isNotEmpty() || bends.isNotEmpty() || pressures.isNotEmpty()) {
                val maxTick = maxOf(
                    notes.maxOfOrNull { it.endTick } ?: 0L,
                    ccs.maxOfOrNull { it.tick } ?: 0L,
                    bends.maxOfOrNull { it.tick } ?: 0L,
                    TICKS_PER_QUARTER * 4L,
                )
                // Round length up to whole bar
                val barTicks = TICKS_PER_QUARTER * (beatsPerBar ?: 4).toLong()
                val roundedLen = ((maxTick + barTicks - 1) / barTicks) * barTicks
                val clip = MidiClip(
                    id = trackIndex + 1,
                    name = trackName,
                    startTick = 0L,
                    lengthTicks = roundedLen.coerceAtLeast(barTicks),
                    notes = notes.sortedBy { it.startTick },
                    cc = ccs.sortedBy { it.tick },
                    bends = bends.sortedBy { it.tick },
                    pressures = pressures.sortedBy { it.tick },
                )
                imported += SmfImportedTrack(trackName, seenChannels.firstOrNull() ?: 0, clip)
            }
            pos = end
            trackIndex++
        }

        if (hasSysEx) warnings += "SysEx messages were skipped during SMF import."
        if (tempoCount > 1) warnings += "Multiple tempo changes found; only the initial tempo (${firstTempoBpm?.roundToInt()} BPM) is applied."
        if (firstTempoBpm != null && kotlin.math.abs(firstTempoBpm - projectTempoBpm) > 0.5f) {
            warnings += "File tempo (%.1f BPM) differs from project tempo (%.1f BPM).".format(firstTempoBpm, projectTempoBpm)
        }
        return SmfImportResult(format, firstTempoBpm, beatsPerBar, beatUnit, imported, warnings)
    }

    private fun encodeTrackChunk(
        name: String,
        clips: List<MidiClip>,
        includeTempoMeta: Boolean,
        tempoBpm: Float,
        beatsPerBar: Int,
        beatUnit: Int,
    ): ByteArray {
        data class Ev(val tick: Long, val order: Int, val bytes: ByteArray)
        val evs = mutableListOf<Ev>()
        if (name.isNotEmpty()) {
            val nb = name.toByteArray(Charsets.UTF_8)
            val m = ByteArrayOutputStream()
            m.write(0xFF); m.write(0x03); writeVlq(m, nb.size.toLong()); m.write(nb)
            evs += Ev(0L, 0, m.toByteArray())
        }
        if (includeTempoMeta) {
            val us = (60_000_000.0 / tempoBpm.coerceIn(30f, 300f)).roundToInt()
            evs += Ev(0L, 1, byteArrayOf(0xFF.toByte(), 0x51, 0x03, ((us ushr 16) and 0xFF).toByte(), ((us ushr 8) and 0xFF).toByte(), (us and 0xFF).toByte()))
            val denPow = when (beatUnit) { 2 -> 1; 8 -> 3; 16 -> 4; else -> 2 }
            evs += Ev(0L, 2, byteArrayOf(0xFF.toByte(), 0x58, 0x04, beatsPerBar.coerceIn(1, 16).toByte(), denPow.toByte(), 24, 8))
        }
        for (clip in clips) {
            val base = clip.startTick
            for (n in clip.effectiveNotes()) {
                if (n.startTick >= clip.lengthTicks) continue
                val ch = n.channel and 0x0F
                evs += Ev(base + n.startTick, 5, byteArrayOf((0x90 or ch).toByte(), (n.pitch and 0x7F).toByte(), n.velocity.coerceIn(1, 127).toByte()))
                evs += Ev(base + n.endTick.coerceAtMost(clip.lengthTicks), 3, byteArrayOf((0x80 or ch).toByte(), (n.pitch and 0x7F).toByte(), 0))
            }
            for (c in clip.cc) {
                val ch = c.channel and 0x0F
                evs += Ev(base + c.tick, 4, byteArrayOf((0xB0 or ch).toByte(), (c.cc and 0x7F).toByte(), (c.value and 0x7F).toByte()))
            }
            for (b in clip.bends) {
                val ch = b.channel and 0x0F
                val raw14 = ((b.value.coerceIn(-1f, 1f) * 8191f).roundToInt() + 8192).coerceIn(0, 16383)
                evs += Ev(base + b.tick, 4, byteArrayOf((0xE0 or ch).toByte(), (raw14 and 0x7F).toByte(), ((raw14 ushr 7) and 0x7F).toByte()))
            }
            for (p in clip.pressures) {
                val ch = p.channel and 0x0F
                val v = (p.value * 127f).roundToInt().coerceIn(0, 127)
                if (p.note < 0) {
                    evs += Ev(base + p.tick, 4, byteArrayOf((0xD0 or ch).toByte(), v.toByte()))
                } else {
                    evs += Ev(base + p.tick, 4, byteArrayOf((0xA0 or ch).toByte(), (p.note and 0x7F).toByte(), v.toByte()))
                }
            }
        }
        evs.sortWith(compareBy<Ev> { it.tick }.thenBy { it.order })
        val out = ByteArrayOutputStream()
        var lastTick = 0L
        for (e in evs) {
            writeVlq(out, (e.tick - lastTick).coerceAtLeast(0L))
            out.write(e.bytes)
            lastTick = e.tick
        }
        writeVlq(out, 0L)
        out.write(byteArrayOf(0xFF.toByte(), 0x2F, 0x00))
        return out.toByteArray()
    }

    private fun writeInt16BE(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeInt32BE(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeVlq(out: ByteArrayOutputStream, value: Long) {
        var v = value.coerceAtLeast(0L)
        val buf = IntArray(5)
        var idx = 0
        buf[idx++] = (v and 0x7F).toInt()
        v = v ushr 7
        while (v > 0L) {
            buf[idx++] = ((v and 0x7F) or 0x80).toInt()
            v = v ushr 7
        }
        for (i in idx - 1 downTo 0) out.write(buf[i])
    }

    private fun readInt16BE(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    private fun readInt32BE(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    private fun readVlq(b: ByteArray, start: Int, end: Int): Pair<Long, Int> {
        var v = 0L
        var i = start
        for (k in 0 until 4) {
            if (i >= end) break
            val byte = b[i++].toInt() and 0xFF
            v = (v shl 7) or (byte and 0x7F).toLong()
            if ((byte and 0x80) == 0) break
        }
        return v to i
    }
}
