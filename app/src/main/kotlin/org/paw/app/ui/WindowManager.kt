package org.paw.app.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.paw.app.TUNE

data class WindowBounds(
    val xDp: Float,
    val yDp: Float,
    val widthDp: Float,
    val heightDp: Float,
)

@Stable
class PluginWindowState(
    val ref: OpenFx,
    initialX: Float,
    initialY: Float,
    initialW: Float,
    initialH: Float,
    initialZ: Int,
) {
    var xDp by mutableFloatStateOf(initialX)
    var yDp by mutableFloatStateOf(initialY)
    var widthDp by mutableFloatStateOf(initialW)
    var heightDp by mutableFloatStateOf(initialH)
    // A jump changes the editor selection, never the window identity or geometry.
    var graph by mutableStateOf(false)
    var focusFrame by mutableStateOf<Long?>(null)
    var focusClip by mutableStateOf<Int?>(null)
    var navigation by mutableIntStateOf(0)
    var minimized by mutableStateOf(false)
    var zIndex by mutableIntStateOf(initialZ)

    fun snapshot() = WindowBounds(xDp, yDp, widthDp, heightDp)
}

/**
 * Non-modal desktop window manager for floating plugin windows.
 * Supports multiple simultaneously open windows, predictable z-order focus,
 * dragging, resizing, minimizing to a dock bar, and remembering bounds per plugin.
 */
@Stable
class PluginWindowManager {
    val windows = mutableStateListOf<PluginWindowState>()
    private val remembered = mutableMapOf<String, WindowBounds>()
    private var nextZ = 1

    private fun keyOf(ref: OpenFx) = "${ref.trackId}:${ref.id}"

    val activeTop: OpenFx?
        get() = windows.filterNot { it.minimized }.maxByOrNull { it.zIndex }?.ref

    val hasVisibleWindows: Boolean
        get() = windows.any { !it.minimized }

    fun open(ref: OpenFx) {
        val existing = windows.find { it.ref == ref }
        if (existing != null) {
            existing.minimized = false
            existing.zIndex = ++nextZ
            return
        }
        val saved = remembered[keyOf(ref)]
        val cascade = (windows.size % 6) * 26f
        val (defW, defH) = defaultWindowSize(ref.id)
        val x = saved?.xDp ?: (24f + cascade)
        val y = saved?.yDp ?: (20f + cascade)
        val w = saved?.widthDp ?: defW
        val h = saved?.heightDp ?: defH
        windows.add(PluginWindowState(ref, x, y, w, h, ++nextZ))
    }

    fun openNote(trackId: Int, clipId: Int, frame: Long) {
        val ref = OpenFx(trackId, 0, TUNE)
        open(ref)
        windows.single { it.ref == ref }.apply {
            graph = true
            focusClip = clipId
            focusFrame = frame
            navigation++
        }
    }

    fun focus(ref: OpenFx) {
        val win = windows.find { it.ref == ref } ?: return
        win.minimized = false
        win.zIndex = ++nextZ
    }

    fun minimize(ref: OpenFx) {
        val win = windows.find { it.ref == ref } ?: return
        remembered[keyOf(ref)] = win.snapshot()
        win.minimized = true
    }

    fun restore(ref: OpenFx) {
        val win = windows.find { it.ref == ref } ?: return
        win.minimized = false
        win.zIndex = ++nextZ
    }

    fun close(ref: OpenFx) {
        val win = windows.find { it.ref == ref } ?: return
        remembered[keyOf(ref)] = win.snapshot()
        windows.remove(win)
    }

    fun closeFocused(): Boolean {
        val top = windows.filterNot { it.minimized }.maxByOrNull { it.zIndex } ?: return false
        close(top.ref)
        return true
    }

    fun closeAll() {
        windows.forEach { remembered[keyOf(it.ref)] = it.snapshot() }
        windows.clear()
    }

    fun rememberBounds(win: PluginWindowState) {
        remembered[keyOf(win.ref)] = win.snapshot()
    }

    companion object {
        fun defaultWindowSize(pluginId: String): Pair<Float, Float> = when (pluginId) {
            "builtin:nos_eq7" -> 580f to 450f
            "builtin:nos_dyneq" -> 580f to 440f
            "builtin:nos_soothe" -> 580f to 468f
            "builtin:paw_comp" -> 590f to 424f
            "builtin:nos_mbcomp" -> 840f to 435f
            "builtin:nos_air" -> 540f to 386f
            "builtin:nos_doubler" -> 540f to 388f
            "builtin:nos_formant" -> 510f to 345f
            "builtin:nos_sat" -> 460f to 335f
            "builtin:nos_color" -> 560f to 428f
            "builtin:nos_ess" -> 560f to 396f
            "builtin:paw_limiter" -> 520f to 350f
            "builtin:paw_delay", "builtin:paw_reverb" -> 510f to 350f
            "builtin:aw_drive", "builtin:aw_density3" -> 500f to 355f
            "builtin:aw_galactic" -> 540f to 365f
            "builtin:aw_galactic_vibe" -> 470f to 330f
            "builtin:dsp_chorus" -> 550f to 365f
            "builtin:dsp_decimator" -> 510f to 345f
            TUNE -> 560f to 450f
            else -> 480f to 345f
        }
    }
}
