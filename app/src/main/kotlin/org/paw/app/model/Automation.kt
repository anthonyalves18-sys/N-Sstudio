package org.paw.app.model

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

const val AUTO_GAIN = 0
const val AUTO_PAN = 1
const val AUTO_FX_WET = 2
const val AUTO_FX_PARAM = 3

enum class Curve { Linear, Smooth, Exponential, Hold }

data class AutoPoint(val frame: Long, val value: Float, val curve: Curve = Curve.Linear) {
    init {
        require(frame >= 0L && value.isFinite()) { "Invalid automation point ($frame, $value)." }
    }
    internal fun toJson(): JSONObject = JSONObject().put("frame", frame).put("value", value.toDouble()).put("curve", curve.ordinal)
}

data class AutoLane(
    val kind: Int,
    val slot: Int = -1,
    val port: Int = -1,
    val points: List<AutoPoint> = emptyList(),
    val bypass: Boolean = false,
) {
    init {
        require(kind in AUTO_GAIN..AUTO_FX_PARAM) { "Invalid automation kind $kind." }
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
        val t = ((frame - a.frame).toDouble() / span.toDouble()).toFloat().coerceIn(0f, 1f)
        val x = when (a.curve) {
            Curve.Linear -> t
            Curve.Smooth -> t * t * (3f - 2f * t)
            Curve.Exponential -> kotlin.math.expm1(4f * t) / kotlin.math.expm1(4f)
            Curve.Hold -> 0f
        }
        return a.value + (b.value - a.value) * x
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
                    Curve.entries.getOrNull(p.optInt("curve", 0)) ?: Curve.Linear)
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
    return copy(points = rest).insert(moving.map { it.copy(frame = it.frame + offset, value = transform(it.value)) })
}

/** Sample the original envelope before punching. The right edge is exclusive.
 * Ramp discontinuities are smoothed by the common native control stage. */
internal fun AutoLane.punch(start: Long, end: Long, base: Float, replacement: List<AutoPoint>): AutoLane {
    require(start >= 0 && end > start)
    val guards = buildList {
        if (start > 0) add(AutoPoint(start - 1, evaluate(start - 1) ?: base, Curve.Hold))
        val mode = points.lastOrNull { it.frame <= end }?.curve ?: Curve.Linear
        add(AutoPoint(end, evaluate(end) ?: base, mode))
    }
    return clearRange(start, end - 1).insert(guards + replacement)
}

// Replacing a preset never assigns an unrelated processor a stale lane.
// Same-type duplicates keep their relative occurrence. Explicit moves use shiftSlotsOnMove.
internal fun Track.remapChain(next: List<Effect>) = automation.mapNotNull { lane ->
    if (lane.kind < AUTO_FX_WET) return@mapNotNull lane
    val id = effects.getOrNull(lane.slot)?.pluginId ?: return@mapNotNull null
    val occurrence = effects.take(lane.slot).count { it.pluginId == id }
    val slot = next.indices.filter { next[it].pluginId == id }.getOrNull(occurrence) ?: return@mapNotNull null
    lane.copy(slot = slot)
}

internal fun Track.renderLanes() = automation.filter {
    !it.bypass && it.points.isNotEmpty() && (it.kind < AUTO_FX_WET ||
        effects.getOrNull(it.slot)?.let { fx -> fx.pluginId != "builtin:nos_tune" &&
            (it.kind == AUTO_FX_WET || it.port in fx.values.indices) } == true)
}
