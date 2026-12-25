package org.paw.app.midi

import kotlin.math.roundToLong
import org.paw.app.model.MIDI_EV_ALL_NOTES_OFF
import org.paw.app.model.MIDI_EV_CC
import org.paw.app.model.MIDI_EV_CHANNEL_PRESSURE
import org.paw.app.model.MIDI_EV_NONE
import org.paw.app.model.MIDI_EV_NOTE_OFF
import org.paw.app.model.MIDI_EV_NOTE_ON
import org.paw.app.model.MIDI_EV_PITCH_BEND
import org.paw.app.model.MIDI_EV_POLY_AFTERTOUCH

enum class MidiRealTimeKind {
    CLOCK,
    START,
    CONTINUE,
    STOP,
    ACTIVE_SENSING,
    SYSTEM_RESET,
}

data class ParsedMidiMessage(
    val type: Int,
    val statusByte: Int,
    val channel: Int,
    val data1: Int,
    val data2: Int,
    val value: Float,
    val timestampNs: Long,
    val rawBytes: ByteArray,
    val realTime: MidiRealTimeKind? = null,
    val isProgramChange: Boolean = false,
) {
    fun rawHex(): String = rawBytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    fun summary(): String = when {
        realTime != null -> "RT:${realTime.name}"
        isProgramChange -> "PC ch${channel + 1} #$data1"
        type == MIDI_EV_NOTE_ON -> "NoteOn ch${channel + 1} n$data1 v$data2"
        type == MIDI_EV_NOTE_OFF -> "NoteOff ch${channel + 1} n$data1"
        type == MIDI_EV_CC -> "CC ch${channel + 1} cc$data1=$data2"
        type == MIDI_EV_PITCH_BEND -> "Bend ch${channel + 1} ${"%.2f".format(value)}"
        type == MIDI_EV_CHANNEL_PRESSURE -> "ChAft ch${channel + 1} $data1"
        type == MIDI_EV_POLY_AFTERTOUCH -> "PolyAft ch${channel + 1} n$data1=$data2"
        type == MIDI_EV_ALL_NOTES_OFF -> "AllNotesOff ch${channel + 1}"
        else -> "Raw ${rawHex()}"
    }
}

/**
 * Full MIDI 1.0 byte-stream state machine for Android MidiReceiver callbacks.
 *
 * Handles arbitrary packet splits and offsets, multi-message packets, running
 * status across packets, interleaved real-time bytes (0xF8..0xFF) without
 * disturbing running status, zero-velocity Note-On -> Note-Off conversion,
 * bounded SysEx skipping, malformed stray bytes, and missing timestamps.
 */
class MidiStreamParser(
    private val clockNs: () -> Long = { System.nanoTime() },
) {
    private var runningStatus: Int = 0
    private var inSysEx: Boolean = false
    private var sysExBytesSkipped: Int = 0
    private var expectedDataBytes: Int = 0
    private var dataIdx: Int = 0
    private val dataBuf = IntArray(2)
    private var activeStatus: Int = 0
    private var lastTimestampNs: Long = 0L

    var malformedCount: Long = 0L
        private set
    var sysExCount: Long = 0L
        private set

    fun reset() {
        runningStatus = 0
        inSysEx = false
        sysExBytesSkipped = 0
        expectedDataBytes = 0
        dataIdx = 0
        activeStatus = 0
    }

    fun feed(
        bytes: ByteArray,
        offset: Int = 0,
        count: Int = bytes.size - offset,
        timestampNs: Long = 0L,
        onMessage: (ParsedMidiMessage) -> Unit,
    ) {
        if (count <= 0 || offset < 0 || offset >= bytes.size) return
        val end = (offset + count).coerceAtMost(bytes.size)
        val ts = normalizeTimestamp(timestampNs)

        var i = offset
        while (i < end) {
            val b = bytes[i++].toInt() and 0xFF

            // System Real-Time messages (0xF8..0xFF) may interleave ANYWHERE without
            // disturbing running status, SysEx state, or in-flight channel data bytes.
            if (b >= 0xF8) {
                val rt = when (b) {
                    0xF8 -> MidiRealTimeKind.CLOCK
                    0xFA -> MidiRealTimeKind.START
                    0xFB -> MidiRealTimeKind.CONTINUE
                    0xFC -> MidiRealTimeKind.STOP
                    0xFE -> MidiRealTimeKind.ACTIVE_SENSING
                    0xFF -> MidiRealTimeKind.SYSTEM_RESET
                    else -> null
                }
                if (rt != null) {
                    onMessage(
                        ParsedMidiMessage(
                            type = MIDI_EV_NONE,
                            statusByte = b,
                            channel = 0,
                            data1 = 0,
                            data2 = 0,
                            value = 0f,
                            timestampNs = ts,
                            rawBytes = byteArrayOf(b.toByte()),
                            realTime = rt,
                        ),
                    )
                } else {
                    malformedCount++
                }
                continue
            }

            // Inside SysEx: skip bounded bytes until 0xF7 or another status byte.
            if (inSysEx) {
                if (b == 0xF7) {
                    inSysEx = false
                    sysExBytesSkipped = 0
                    continue
                } else if ((b and 0x80) == 0) {
                    sysExBytesSkipped++
                    // Hard safety bound against unterminated runaway SysEx streams (64 KiB)
                    if (sysExBytesSkipped > 65536) {
                        inSysEx = false
                        sysExBytesSkipped = 0
                        malformedCount++
                    }
                    continue
                } else {
                    // Non-realtime status aborts unterminated SysEx cleanly and is processed below.
                    inSysEx = false
                    sysExBytesSkipped = 0
                }
            }

            if ((b and 0x80) != 0) {
                // Status byte (0x80..0xF7)
                if (b == 0xF0) {
                    inSysEx = true
                    sysExBytesSkipped = 0
                    sysExCount++
                    runningStatus = 0
                    activeStatus = 0
                    expectedDataBytes = 0
                    dataIdx = 0
                } else if (b in 0xF1..0xF7) {
                    // System Common clears running status.
                    runningStatus = 0
                    activeStatus = b
                    dataIdx = 0
                    expectedDataBytes = when (b) {
                        0xF1, 0xF3 -> 1
                        0xF2 -> 2
                        else -> 0
                    }
                    if (b == 0xF4 || b == 0xF5 || b == 0xF7) malformedCount++
                } else {
                    // Channel Voice status (0x80..0xEF)
                    runningStatus = b
                    activeStatus = b
                    dataIdx = 0
                    expectedDataBytes = expectedLengthForChannelStatus(b)
                }
                continue
            }

            // Data byte (0x00..0x7F)
            if (activeStatus == 0) {
                if (runningStatus in 0x80..0xEF) {
                    activeStatus = runningStatus
                    expectedDataBytes = expectedLengthForChannelStatus(runningStatus)
                    dataIdx = 0
                } else {
                    malformedCount++
                    continue
                }
            }

            if (expectedDataBytes <= 0) {
                malformedCount++
                activeStatus = 0
                continue
            }

            dataBuf[dataIdx++] = b
            if (dataIdx >= expectedDataBytes) {
                val st = activeStatus
                val d1 = dataBuf[0]
                val d2 = if (expectedDataBytes >= 2) dataBuf[1] else 0
                val raw = if (expectedDataBytes >= 2) {
                    byteArrayOf(st.toByte(), d1.toByte(), d2.toByte())
                } else {
                    byteArrayOf(st.toByte(), d1.toByte())
                }
                // Reset activeStatus; runningStatus remains valid for subsequent channel messages.
                activeStatus = 0
                dataIdx = 0
                expectedDataBytes = 0
                if (st in 0x80..0xEF) {
                    emitChannelMessage(st, d1, d2, ts, raw, onMessage)
                }
            }
        }
    }

    private fun normalizeTimestamp(ts: Long): Long {
        val raw = if (ts > 0L) ts else clockNs()
        val mono = if (raw < lastTimestampNs) lastTimestampNs else raw
        lastTimestampNs = mono
        return mono
    }

    private fun expectedLengthForChannelStatus(status: Int): Int = when (status and 0xF0) {
        0xC0, 0xD0 -> 1
        0x80, 0x90, 0xA0, 0xB0, 0xE0 -> 2
        else -> 0
    }

    private fun emitChannelMessage(
        status: Int,
        d1: Int,
        d2: Int,
        ts: Long,
        raw: ByteArray,
        onMessage: (ParsedMidiMessage) -> Unit,
    ) {
        val hi = status and 0xF0
        val ch = status and 0x0F
        when (hi) {
            0x80 -> onMessage(
                ParsedMidiMessage(MIDI_EV_NOTE_OFF, status, ch, d1, d2, 0f, ts, raw),
            )
            0x90 -> {
                if (d2 == 0) {
                    onMessage(ParsedMidiMessage(MIDI_EV_NOTE_OFF, status, ch, d1, 0, 0f, ts, raw))
                } else {
                    onMessage(ParsedMidiMessage(MIDI_EV_NOTE_ON, status, ch, d1, d2, d2 / 127f, ts, raw))
                }
            }
            0xA0 -> onMessage(
                ParsedMidiMessage(MIDI_EV_POLY_AFTERTOUCH, status, ch, d1, d2, d2 / 127f, ts, raw),
            )
            0xB0 -> {
                val type = if (d1 == 120 || d1 == 123) MIDI_EV_ALL_NOTES_OFF else MIDI_EV_CC
                onMessage(ParsedMidiMessage(type, status, ch, d1, d2, d2 / 127f, ts, raw))
            }
            0xC0 -> onMessage(
                ParsedMidiMessage(MIDI_EV_NONE, status, ch, d1, 0, d1 / 127f, ts, raw, isProgramChange = true),
            )
            0xD0 -> onMessage(
                ParsedMidiMessage(MIDI_EV_CHANNEL_PRESSURE, status, ch, d1, 0, d1 / 127f, ts, raw),
            )
            0xE0 -> {
                val raw14 = (d2 shl 7) or d1
                val norm = ((raw14 - 8192) / 8192f).coerceIn(-1f, 1f)
                onMessage(ParsedMidiMessage(MIDI_EV_PITCH_BEND, status, ch, d1, d2, norm, ts, raw))
            }
        }
    }

    companion object {
        /** Maps a monotonic MIDI timestamp (ns) to a timeline audio frame using the latest engine anchor. */
        fun timestampToFrame(
            eventNs: Long,
            anchorFrame: Long,
            anchorNs: Long,
            sampleRate: Int,
            maxLookaheadMs: Long = 200L,
        ): Long {
            if (anchorNs <= 0L || eventNs <= 0L) return anchorFrame.coerceAtLeast(0L)
            val maxDeltaNs = maxLookaheadMs * 1_000_000L
            val deltaNs = (eventNs - anchorNs).coerceIn(-maxDeltaNs, maxDeltaNs)
            val deltaFrames = (deltaNs * sampleRate.toDouble() / 1_000_000_000.0).roundToLong()
            return (anchorFrame + deltaFrames).coerceAtLeast(0L)
        }
    }
}
