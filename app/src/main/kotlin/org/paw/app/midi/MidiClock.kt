package org.paw.app.midi

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

enum class MidiClockMode {
    OFF,
    SEND_OUT,      // NôS Studio sends 24 PPQN + Start/Continue/Stop to selected port (e.g., MPK Arp/Note Repeat)
    RECEIVE_EXT,   // Optional external MIDI clock sync with automatic internal fallback on clock loss
}

/**
 * Selectable 24 PPQN MIDI clock generator & optional incoming clock follower.
 * Guards against clock feedback loops and recovers cleanly if external clock stops.
 */
class MidiClockEngine(
    private val sendRaw: (ByteArray) -> Unit,
    private val onExternalTempo: (Float) -> Unit = {},
    private val onExternalTransport: (MidiRealTimeKind) -> Unit = {},
    private val onClockLost: () -> Unit = {},
    private val nowNs: () -> Long = { System.nanoTime() },
) {
    @Volatile var mode: MidiClockMode = MidiClockMode.OFF
    @Volatile var bpm: Float = 120f
    @Volatile var running: Boolean = false
    @Volatile var externalLocked: Boolean = false
        private set
    @Volatile var pulsesSent: Long = 0L
        private set
    @Volatile var pulsesReceived: Long = 0L
        private set

    private var lastIncomingPulseNs: Long = 0L
    private var smoothedPeriodNs: Double = 0.0
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "NosMidiClock").apply { isDaemon = true }
    }
    private var task: ScheduledFuture<*>? = null
    private var nextPulseNs: Long = 0L

    fun onTransportStart(fromZero: Boolean) {
        running = true
        if (mode == MidiClockMode.SEND_OUT) {
            sendRaw(byteArrayOf(if (fromZero) 0xFA.toByte() else 0xFB.toByte()))
            startPulseLoop()
        }
    }

    fun onTransportStop() {
        running = false
        stopPulseLoop()
        if (mode == MidiClockMode.SEND_OUT) {
            sendRaw(byteArrayOf(0xFC.toByte()))
        }
    }

    fun onTempoChanged(newBpm: Float) {
        bpm = newBpm.coerceIn(30f, 300f)
        if (running && mode == MidiClockMode.SEND_OUT) {
            // Resync pulse schedule smoothly without double Start
            nextPulseNs = nowNs() + pulseIntervalNs(bpm)
        }
    }

    fun onResync() {
        if (running && mode == MidiClockMode.SEND_OUT) {
            sendRaw(byteArrayOf(0xFC.toByte()))
            sendRaw(byteArrayOf(0xFB.toByte()))
            nextPulseNs = nowNs() + pulseIntervalNs(bpm)
        }
    }

    fun onIncomingRealTime(kind: MidiRealTimeKind, timestampNs: Long) {
        // Loop prevention: never follow incoming clock while we are sending outbound clock!
        if (mode != MidiClockMode.RECEIVE_EXT) return
        when (kind) {
            MidiRealTimeKind.CLOCK -> {
                pulsesReceived++
                if (lastIncomingPulseNs > 0L && timestampNs > lastIncomingPulseNs) {
                    val delta = (timestampNs - lastIncomingPulseNs).toDouble()
                    // Ignore outliers (< 20 BPM or > 320 BPM)
                    if (delta in 7_800_000.0..125_000_000.0) {
                        smoothedPeriodNs = if (smoothedPeriodNs <= 0.0) delta
                        else smoothedPeriodNs * 0.85 + delta * 0.15
                        val estBpm = (60_000_000_000.0 / (smoothedPeriodNs * 24.0)).toFloat().coerceIn(30f, 300f)
                        externalLocked = true
                        onExternalTempo(estBpm)
                    }
                }
                lastIncomingPulseNs = timestampNs
            }
            MidiRealTimeKind.START, MidiRealTimeKind.CONTINUE, MidiRealTimeKind.STOP -> {
                onExternalTransport(kind)
            }
            else -> Unit
        }
    }

    /** Periodic watchdog: if external clock stalls for > 1.2 s, recover cleanly to internal clock. */
    fun checkClockHealth() {
        if (mode != MidiClockMode.RECEIVE_EXT || !externalLocked) return
        if (lastIncomingPulseNs > 0L && nowNs() - lastIncomingPulseNs > 1_200_000_000L) {
            externalLocked = false
            smoothedPeriodNs = 0.0
            lastIncomingPulseNs = 0L
            onClockLost()
        }
    }

    fun shutdown() {
        stopPulseLoop()
        executor.shutdownNow()
    }

    private fun pulseIntervalNs(currentBpm: Float): Long =
        (60_000_000_000.0 / (currentBpm.coerceIn(30f, 300f) * 24.0)).roundToLong()

    private fun startPulseLoop() {
        stopPulseLoop()
        nextPulseNs = nowNs()
        task = executor.scheduleAtFixedRate({
            if (!running || mode != MidiClockMode.SEND_OUT) return@scheduleAtFixedRate
            val t = nowNs()
            if (t >= nextPulseNs) {
                sendRaw(byteArrayOf(0xF8.toByte()))
                pulsesSent++
                val step = pulseIntervalNs(bpm)
                nextPulseNs += step
                // Catch up cleanly without burst flood if scheduler slept
                if (t - nextPulseNs > step * 4) nextPulseNs = t + step
            }
        }, 0L, 2L, TimeUnit.MILLISECONDS)
    }

    private fun stopPulseLoop() {
        task?.cancel(false)
        task = null
    }
}
