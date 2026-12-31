package org.paw.app.model

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

const val AUTO_GAIN = 0
const val AUTO_PAN = 1
const val AUTO_FX_WET = 2
const val AUTO_FX_PARAM = 3
const val AUTO_INST_PARAM = 4

enum class Curve { Linear, Smooth, Exponential, Hold }

data class AutoPoint(val frame: Long, val value: Float, val curve: Curve = Curve.Linear,
    val phaseFrom: Double = 0.0, val phaseUntil: Double = 1.0) {
    init {
        require(phaseFrom in 0.0..1.0 && phaseUntil in phaseFrom..1.0)
        require(frame >= 0L && value.isFinite()) { "Invalid automation point ($frame, $value)." }
    }
    internal fun toJson(): JSONObject = JSONObject().put("frame", frame).put("value", value.toDouble()).put("curve", curve.ordinal).apply {
        if (phaseFrom != 0.0) put("phaseFrom",phaseFrom)
        if (phaseUntil != 1.0) put("phaseUntil",phaseUntil)
    }
}

data class AutoLane(
    val kind: Int,
    val slot: Int = -1,
    val port: Int = -1,
    val points: List<AutoPoint> = emptyList(),
    val bypass: Boolean = false,
) {
    init {
        require(kind in AUTO_GAIN..AUTO_INST_PARAM) { "Invalid automation kind $kind." }
    }

    fun evaluate(frame: Long): Float? {
        if (points.isEmpty()) return null
        if (points.size == 1 || frame <= points.first().frame) return points.first().value
        if (frame >= points.last().frame) return points.last().value
        var lo = 0
        var hi = points.lastIndex
        while (lo + 1 < hi) {
            val mid = (lo + hi) ushr 1
            if (points[mid].frame <= frame) lo = mid else hi = mid
        }
        val a = points[lo]
        val b = points[hi]
        val span = (b.frame - a.frame).coerceAtLeast(1L)
        val t = (frame - a.frame).toDouble() / span
        fun shape(x: Double) = when (a.curve) {
            Curve.Smooth -> x*x*(3-2*x)
            Curve.Exponential -> kotlin.math.expm1(4*x)
            else -> x
        }
        if (a.curve == Curve.Hold) return a.value
        val low = shape(a.phaseFrom)
        val width = shape(a.phaseUntil)-low
        val x = if (width <= 1e-14) t else (shape(a.phaseFrom + t*(a.phaseUntil-a.phaseFrom))-low)/width
        return a.value + (b.value - a.value) * x.toFloat()
    }

    fun upsert(frame: Long, value: Float): AutoLane {
        val kept = points.filterNot { abs(it.frame - frame) <= 48L }
        return copy(points = (kept + AutoPoint(frame, value)).sortedBy { it.frame })
    }

    fun clearRange(from: Long, until: Long): AutoLane =
        copy(points = points.filterNot { it.frame in from..until })

    internal fun toJson(): JSONObject = JSONObject().apply {
        put("kind", kind)
        if (bypass) put("bypass", true)
        if (slot >= 0) put("slot", slot)
        if (port >= 0) put("port", port)
        put("points", JSONArray(points.map { it.toJson() }))
    }
}

internal fun autoLaneFromJson(o: JSONObject): AutoLane {
    val pts = o.optJSONArray("points")
    return AutoLane(
        kind = o.getInt("kind"),
        bypass = o.optBoolean("bypass", false),
        slot = o.optInt("slot", -1),
        port = o.optInt("port", -1),
        points = pts?.let { a ->
            List(a.length()) { i ->
                val p = a.getJSONObject(i)
                AutoPoint(p.getLong("frame"), p.getDouble("value").toFloat(),
                    Curve.entries.getOrNull(p.optInt("curve", 0)) ?: Curve.Linear,
                    p.optDouble("phaseFrom",0.0),p.optDouble("phaseUntil",1.0))
            }.sortedBy { it.frame }
        }.orEmpty(),
    )
}

internal fun List<AutoLane>.upsertAutoPoint(kind: Int, slot: Int, port: Int, frame: Long, value: Float): List<AutoLane> {
    val idx = indexOfFirst { it.kind == kind && it.slot == slot && it.port == port }
    return if (idx >= 0) {
        mapIndexed { i, lane -> if (i == idx) lane.upsert(frame, value) else lane }
    } else {
        this + AutoLane(kind, slot, port, listOf(AutoPoint(frame, value)))
    }
}

internal fun List<AutoLane>.clearAutoRange(kind: Int, slot: Int, port: Int, from: Long, until: Long): List<AutoLane> =
    mapNotNull { lane ->
        if (lane.kind != kind || lane.slot != slot || lane.port != port) lane
        else lane.clearRange(from, until).takeIf { it.points.isNotEmpty() }
    }

internal fun List<AutoLane>.shiftSlotsOnInsert(insertSlot: Int): List<AutoLane> = map { lane ->
    if ((lane.kind == AUTO_FX_WET || lane.kind == AUTO_FX_PARAM) && lane.slot >= insertSlot) {
        lane.copy(slot = lane.slot + 1)
    } else lane
}

internal fun List<AutoLane>.shiftSlotsOnRemove(removeSlot: Int): List<AutoLane> = mapNotNull { lane ->
    if (lane.kind != AUTO_FX_WET && lane.kind != AUTO_FX_PARAM) lane
    else when {
        lane.slot == removeSlot -> null
        lane.slot > removeSlot -> lane.copy(slot = lane.slot - 1)
        else -> lane
    }
}

internal fun List<AutoLane>.shiftSlotsOnMove(fromSlot: Int, toSlot: Int): List<AutoLane> = map { lane ->
    if (lane.kind != AUTO_FX_WET && lane.kind != AUTO_FX_PARAM) lane
    else {
        val nextSlot = when {
            lane.slot == fromSlot -> toSlot
            fromSlot < toSlot && lane.slot in (fromSlot + 1)..toSlot -> lane.slot - 1
            toSlot < fromSlot && lane.slot in toSlot until fromSlot -> lane.slot + 1
            else -> lane.slot
        }
        if (nextSlot == lane.slot) lane else lane.copy(slot = nextSlot)
    }
}


internal fun AutoLane.sameTarget(other: AutoLane) =
    kind == other.kind && slot == other.slot && port == other.port

/** New points win collisions. Manual edits can be as close as one sample. */
internal fun AutoLane.insert(add: List<AutoPoint>) =
    copy(points = (points + add).associateBy { it.frame }.values.sortedBy { it.frame })

internal fun AutoLane.move(keys: Set<Long>, delta: Long, transform: (Float) -> Float): AutoLane {
    val (moving, rest) = points.partition { it.frame in keys }
    val offset = maxOf(delta, -(moving.minOfOrNull { it.frame } ?: 0L))
    val occupied = rest.mapTo(HashSet(rest.size)) { it.frame }
    val nudge = if (delta < 0L) -1L else 1L
    val shifted = moving.map { pt ->
        var f = (pt.frame + offset).coerceAtLeast(0L)
        while (f in occupied) {
            f = (f + nudge).coerceAtLeast(0L)
            if (f == 0L && nudge < 0L) break
        }
        occupied.add(f)
        pt.copy(frame = f, value = transform(pt.value))
    }
    return copy(points = rest).insert(shifted)
}

/** A subinterval of a smooth curve is not another complete S. Retain
 * the phase of each side when splitting the outgoing segment at a guard. */
private fun AutoLane.cut(at: Long, base: Float): AutoLane {
    val index = points.binarySearchBy(at) { it.frame }
    if (index >= 0) return this
    val i = -index-1
    val a = points.getOrNull(i-1)
    val b = points.getOrNull(i)
    val v = evaluate(at) ?: base
    if (a == null || b == null) return insert(listOf(AutoPoint(at,v,Curve.Hold)))
    val u = (at-a.frame).toDouble() / (b.frame-a.frame)
    val phase = a.phaseFrom + u*(a.phaseUntil-a.phaseFrom)
    return insert(listOf(a.copy(phaseUntil=phase),a.copy(frame=at,value=v,phaseFrom=phase)))
}

internal fun AutoLane.region(start: Long, last: Long, base: Float) =
    cut(start,base).cut(last,base).points.filter { it.frame in start..last }.map { it.copy(frame=it.frame-start) }

/** Right edge exclusive. Ramp discontinuities are smoothed in the shared native control stage. */
internal fun AutoLane.punch(start: Long, end: Long, base: Float, replacement: List<AutoPoint>): AutoLane {
    require(start >= 0 && end > start)
    val left = if (start>0) cut(start-1,base) else this
    val bounded = left.cut(end,base)
    val guards = if (start==0L) emptyList() else listOf(AutoPoint(start-1,evaluate(start-1) ?: base,Curve.Hold))
    return bounded.clearRange(start,end-1).insert(guards + replacement)
}

internal fun List<AutoLane>.phaseBounds(): DoubleArray {
    val result = DoubleArray(2*sumOf { it.points.size })
    var i = 0
    for (lane in this) for (p in lane.points) {
        result[i++] = p.phaseFrom
        result[i++] = p.phaseUntil
    }
    return result
}

// Replacing a preset never assigns an unrelated processor a stale lane.
// Same-type duplicates keep their relative occurrence. Explicit moves use shiftSlotsOnMove.
internal fun Track.remapChain(next: List<Effect>) = automation.mapNotNull { lane ->
    if (lane.kind < AUTO_FX_WET || lane.kind == AUTO_INST_PARAM) return@mapNotNull lane
    val id = effects.getOrNull(lane.slot)?.pluginId ?: return@mapNotNull null
    val occurrence = effects.take(lane.slot).count { it.pluginId == id }
    val slot = next.indices.filter { next[it].pluginId == id }.getOrNull(occurrence) ?: return@mapNotNull null
    lane.copy(slot = slot)
}

internal fun Track.renderLanes() = automation.filter {
    !it.bypass && it.points.isNotEmpty() && when {
        it.kind < AUTO_FX_WET -> true
        it.kind == AUTO_INST_PARAM -> kind == TRACK_INSTRUMENT && it.port in 0 until INST_PARAM_COUNT
        else -> effects.getOrNull(it.slot)?.let { fx ->
            fx.pluginId != "builtin:nos_tune" && (it.kind == AUTO_FX_WET || it.port in fx.values.indices)
        } == true
    }
}

/**
 * Ramer-Douglas-Peucker simplification for freehand-drawn or live-recorded automation passes.
 * Preserves endpoints, Curve.Hold transitions, and curve geometry within [valueTolerance].
 */
fun simplifyAutoPoints(
    points: List<AutoPoint>,
    valueTolerance: Float,
    minFrameGap: Long = 240L,
): List<AutoPoint> {
    if (points.size <= 2) return points.sortedBy { it.frame }
    val sorted = points.sortedBy { it.frame }
    // First coalesce points closer than minFrameGap (keeping the latest value).
    val coalesced = ArrayList<AutoPoint>(sorted.size)
    for (pt in sorted) {
        if (coalesced.isNotEmpty() && pt.frame - coalesced.last().frame < minFrameGap && coalesced.last().curve != Curve.Hold) {
            coalesced[coalesced.lastIndex] = pt
        } else {
            coalesced.add(pt)
        }
    }
    if (coalesced.size <= 2) return coalesced
    val tol = valueTolerance.coerceAtLeast(1e-5f)

    fun rdp(startIdx: Int, endIdx: Int, out: MutableList<AutoPoint>) {
        if (endIdx <= startIdx + 1) return
        val a = coalesced[startIdx]
        val b = coalesced[endIdx]
        val span = (b.frame - a.frame).coerceAtLeast(1L).toDouble()
        var maxErr = -1.0
        var split = -1
        for (i in (startIdx + 1) until endIdx) {
            val p = coalesced[i]
            if (p.curve == Curve.Hold) {
                split = i
                maxErr = Double.POSITIVE_INFINITY
                break
            }
            val t = (p.frame - a.frame).toDouble() / span
            val interp = a.value + (b.value - a.value) * t
            val err = abs(p.value - interp)
            if (err > maxErr) {
                maxErr = err
                split = i
            }
        }
        if (split >= 0 && maxErr > tol) {
            rdp(startIdx, split, out)
            out.add(coalesced[split])
            rdp(split, endIdx, out)
        }
    }

    val kept = ArrayList<AutoPoint>(coalesced.size)
    kept.add(coalesced.first())
    rdp(0, coalesced.lastIndex, kept)
    kept.add(coalesced.last())
    return kept
}

/**
 * Punches a clean fade from [fromValue] to [toValue] across [start]..[end] without
 * disturbing automation outside the range.
 */
internal fun AutoLane.applyFade(
    start: Long,
    end: Long,
    fromValue: Float,
    toValue: Float,
    base: Float,
    curve: Curve = Curve.Smooth,
): AutoLane {
    val s = start.coerceAtLeast(0L)
    val e = end.coerceAtLeast(s + 1L)
    val replacement = listOf(
        AutoPoint(s, fromValue, curve),
        AutoPoint(e, toValue, Curve.Linear),
    )
    val left = if (s > 0L) cut(s - 1L, base) else this
    val bounded = left.cut(e + 1L, base)
    val guards = if (s == 0L) emptyList() else listOf(AutoPoint(s - 1L, evaluate(s - 1L) ?: base, Curve.Hold))
    return bounded.clearRange(s, e).insert(guards + replacement)
}

/**
 * Shifts every automation point inside [oldStart, oldEnd] by [deltaFrames] when a clip moves
 * with "automation follows clips" enabled.
 */
fun List<AutoLane>.shiftAutomationRange(oldStart: Long, oldEnd: Long, deltaFrames: Long): List<AutoLane> {
    if (deltaFrames == 0L || oldEnd <= oldStart) return this
    return map { lane ->
        val (inside, outside) = lane.points.partition { it.frame in oldStart..oldEnd }
        if (inside.isEmpty()) lane
        else {
            val shifted = inside.map { it.copy(frame = (it.frame + deltaFrames).coerceAtLeast(0L)) }
            val destStart = (oldStart + deltaFrames).coerceAtLeast(0L)
            val destEnd = (oldEnd + deltaFrames).coerceAtLeast(destStart)
            val cleanedOutside = outside.filterNot { it.frame in destStart..destEnd }
            lane.copy(points = (cleanedOutside + shifted).associateBy { it.frame }.values.sortedBy { it.frame })
        }
    }
}

