package org.paw.app.model

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

const val AUTO_GAIN = 0
const val AUTO_PAN = 1
const val AUTO_FX_WET = 2
const val AUTO_FX_PARAM = 3

data class AutoPoint(val frame: Long, val value: Float) {
    init {
        require(frame >= 0L && value.isFinite()) { "Invalid automation point ($frame, $value)." }
    }
    internal fun toJson(): JSONObject = JSONObject().put("frame", frame).put("value", value.toDouble())
}

data class AutoLane(
    val kind: Int,
    val slot: Int = -1,
    val port: Int = -1,
    val points: List<AutoPoint> = emptyList(),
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
        return a.value + (b.value - a.value) * t
    }

    fun upsert(frame: Long, value: Float): AutoLane {
        val kept = points.filterNot { abs(it.frame - frame) <= 48L }
        return copy(points = (kept + AutoPoint(frame, value)).sortedBy { it.frame })
    }

    fun clearRange(from: Long, until: Long): AutoLane =
        copy(points = points.filterNot { it.frame in from..until })

    internal fun toJson(): JSONObject = JSONObject().apply {
        put("kind", kind)
        if (slot >= 0) put("slot", slot)
        if (port >= 0) put("port", port)
        put("points", JSONArray(points.map { it.toJson() }))
    }
}

internal fun autoLaneFromJson(o: JSONObject): AutoLane {
    val pts = o.optJSONArray("points")
    return AutoLane(
        kind = o.getInt("kind"),
        slot = o.optInt("slot", -1),
        port = o.optInt("port", -1),
        points = pts?.let { a ->
            List(a.length()) { i ->
                val p = a.getJSONObject(i)
                AutoPoint(p.getLong("frame"), p.getDouble("value").toFloat())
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
