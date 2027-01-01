package org.paw.app

import android.content.Context
import kotlin.math.roundToLong
import org.paw.app.model.SAMPLE_RATE

// Round-trip latency compensation & reversible manual alignment:
//
// Recorded takes are shifted left on the timeline by totalLeftShiftFrames:
//   - Measured stream timestamps (AAudio output + input calculateLatencyMillis)
//     are preferred whenever available so Bluetooth playback delay is accounted
//     for once and never double-counted.
//   - When AAudio cannot report a timestamp yet, we use the learned pair/route
//     latency, or fall back to an honest route-class estimate (~180 ms for
//     Bluetooth A2DP stereo, ~10 ms for wired/USB/phone) and label it Estimated.
//   - Reversible manual offset (ms, saved per input->output combination):
//       negative (-ms) moves takes EARLIER (use if take sounds LATE)
//       positive (+ms) moves takes LATER   (use if take sounds EARLY)

enum class LatencySource(val label: String) {
    Measured("Measured by stream"),
    Learned("Learned from stream"),
    LoopbackRig("Loopback rig"),
    Estimated("Estimated (unmeasured)"),
}

data class AlignmentPlan(
    val pairKey: String,
    val baseFrames: Long,
    val baseMs: Float,
    val baseSource: LatencySource,
    val manualOffsetMs: Float,
    val totalLeftShiftFrames: Long,
    val totalAppliedMs: Float,
)

object Latency {

    /** Conservative fallback estimate for Bluetooth A2DP stereo when stream timestamps are unavailable. */
    private const val BT_A2DP_ESTIMATE_MS = 180f

    /** Builds the complete alignment plan for an (inputKey -> outputKey) pair. */
    fun plan(
        context: Context,
        inputKey: String,
        outputKey: String,
        reportedFrames: Int,
        sampleRate: Int = SAMPLE_RATE,
    ): AlignmentPlan {
        val prefs = AppPrefs.of(context)
        val rate = if (sampleRate > 0) sampleRate else SAMPLE_RATE
        val pair = routePairKey(inputKey, outputKey)

        val (baseFrames, source) = when {
            isMeasuredPath(outputKey) && (inputKey.isBlank() || inputKey == outputKey) ->
                prefs.latencyFrames.toLong() to LatencySource.LoopbackRig

            reportedFrames > 0 ->
                reportedFrames.toLong() to LatencySource.Measured

            prefs.routeLatencyFrames(pair) != null ->
                prefs.routeLatencyFrames(pair)!!.toLong() to LatencySource.Learned

            outputKey.isNotEmpty() && prefs.routeLatencyFrames(outputKey) != null ->
                prefs.routeLatencyFrames(outputKey)!!.toLong() to LatencySource.Learned

            isBluetoothOutputKey(outputKey) ->
                (BT_A2DP_ESTIMATE_MS * rate / 1000.0).roundToLong() to LatencySource.Estimated

            else ->
                prefs.latencyFrames.toLong() to LatencySource.Estimated
        }

        val manualMs = prefs.manualOffsetMs(pair)
        val manualShiftFrames = (manualMs * rate / 1000.0).roundToLong()
        // Negative manualOffsetMs shifts clip earlier -> increases left shift.
        // Positive manualOffsetMs shifts clip later  -> decreases left shift.
        val totalLeftShift = (baseFrames - manualShiftFrames).coerceAtLeast(0L)
        return AlignmentPlan(
            pairKey = pair,
            baseFrames = baseFrames,
            baseMs = baseFrames * 1000f / rate,
            baseSource = source,
            manualOffsetMs = manualMs,
            totalLeftShiftFrames = totalLeftShift,
            totalAppliedMs = totalLeftShift * 1000f / rate,
        )
    }

    /** Legacy single-route signature kept for backward compatibility. */
    fun frames(context: Context, routeKey: String, reported: Int): Long =
        plan(context, "", routeKey, reported).totalLeftShiftFrames

    /** Remember measured stream round-trip frames per (input->output) pair and per output route. */
    fun learn(context: Context, routeKey: String, reported: Int, inputKey: String = "") {
        if (reported <= 0 || routeKey.isEmpty() || isMeasuredPath(routeKey)) return
        val prefs = AppPrefs.of(context)
        val pair = routePairKey(inputKey, routeKey)
        prefs.setRouteLatencyFrames(pair, reported)
        if (inputKey.isEmpty()) prefs.setRouteLatencyFrames(routeKey, reported)
    }

    /** The loopback rig only ever measured the Duo; another interface's
     *  converters and buffering differ, so its own report beats that number. */
    private fun isMeasuredPath(routeKey: String) =
        routeKey.startsWith("usb:") && routeKey.contains("M-Track", ignoreCase = true)
}
