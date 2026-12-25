package org.paw.app.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.paw.app.model.SnapGrid

// What the song screen is showing: one mode, an optional docked panel, an
// optional in-context live MIDI editor + miniature MPK mini IV, and zero or
// more non-modal floating plugin windows managed by [windows].

enum class SongMode { Tracks, Mix, Beats, PianoRoll }

enum class InspectorTab { Track, Fx }

enum class MidiRollMode(val label: String) {
    Notes("Notes"),
    Drums("Drums"),
    Both("Both"),
}

enum class MidiInspectorTab(val label: String) {
    Sound("Sound"),
    Fx("FX"),
    Mapping("Mapping"),
}

sealed interface SongPanel {
    /** A track's level, input and effects; [focusInput] scrolls to the input list. */
    data class Inspector(
        val trackId: Int,
        val tab: InspectorTab = InspectorTab.Track,
        val focusInput: Boolean = false,
    ) : SongPanel

    /** Every recording in the song, with import. */
    data object Takes : SongPanel

    /** Tempo, meter, count-in and click. */
    data object Tempo : SongPanel

    /** Input device, output route, latency and the phone mic boost. */
    data object Io : SongPanel

    /** Akai MPK mini IV USB MIDI & Control Surface setup and diagnostics. */
    data object Midi : SongPanel

    /** Shoegaze Instrument Rack for a TRACK_INSTRUMENT track. */
    data class Instrument(val trackId: Int) : SongPanel

    /** Turns the selected audio clip into a sample on a beat track. */
    data class SampleToKit(val trackId: Int, val clipId: Int) : SongPanel

    /** A pattern's time signature, grouping, length and grid. */
    data class Meter(val patternId: Int) : SongPanel
}

@Stable
class SongUi(initialMode: SongMode = SongMode.Tracks) {
    val windows = PluginWindowManager()
    internal var openLanes by mutableStateOf(emptySet<Int>())
    internal var activeAutoTarget by mutableStateOf<Map<Int, LaneKey>>(emptyMap())
    internal var expandedExtraLanes by mutableStateOf(emptySet<Int>())
    internal var collapsed by mutableStateOf(emptySet<LaneKey>())
    internal var hidden by mutableStateOf(emptySet<LaneKey>())
    internal var pickLane by mutableStateOf<Int?>(null)
    internal var scrollLane by mutableStateOf<LaneKey?>(null)
    internal var autoCopy by mutableStateOf<AutoCopy?>(null)

    /** Backward-compatible accessor for the focused floating plugin window. */
    var plugin: OpenFx?
        get() = windows.activeTop
        set(value) {
            if (value == null) windows.closeAll()
            else windows.open(value)
        }

    internal var gainEditor by mutableStateOf<Pair<Int, Int>?>(null)
    internal var gainSelecting by mutableStateOf<Pair<Int, Int>?>(null)
    internal var gainSpan by mutableStateOf<LongRange?>(null)
    internal var comparing by mutableStateOf(false)
    internal var versionA by mutableStateOf<org.paw.app.Print?>(null)
    internal var versionB by mutableStateOf<org.paw.app.Print?>(null)
    internal var analyzing by mutableStateOf(false)
    internal var analysisTrack by mutableStateOf<Int?>(null)
    internal var analysis by mutableStateOf<org.paw.app.Scan?>(null)
    internal var scannedSong by mutableStateOf<org.paw.app.model.Song?>(null)
    internal var eqFocus by mutableStateOf<Pair<Int, Float>?>(null)
    var laneSize by mutableStateOf(1)
    var mode: SongMode by mutableStateOf(initialMode)
    var panel: SongPanel? by mutableStateOf(null)

    // ---- In-context Live MIDI Editor & Miniature MPK mini IV (v0.15.0) ----
    /** Non-null when the lower live MIDI editor (Roll + miniature MPK) is open for an instrument track. */
    var soundsOpen by mutableStateOf(false)
    var midiEditorTrackId: Int? by mutableStateOf(null)
    var midiEditorHeightDp: Float by mutableFloatStateOf(380f)
    var midiEditorMaximized: Boolean by mutableStateOf(false)
    var midiEditorFloating: Boolean by mutableStateOf(false)
    var midiEditorMinimized: Boolean by mutableStateOf(false)
    var midiEditorFloatX: Float by mutableFloatStateOf(48f)
    var midiEditorFloatY: Float by mutableFloatStateOf(36f)
    var midiEditorFloatW: Float by mutableFloatStateOf(660f)
    var midiEditorFloatH: Float by mutableFloatStateOf(410f)
    var midiMpkCollapsed: Boolean by mutableStateOf(false)
    var midiRollMode: MidiRollMode by mutableStateOf(MidiRollMode.Notes)
    /** Optional secondary inspector (Sound / FX / Mapping) — strictly closed by default. */
    var midiInspectorTab: MidiInspectorTab? by mutableStateOf(null)
    /** Pending confirmation dialog for deleting a populated track. */
    var confirmDeleteTrackId: Int? by mutableStateOf(null)

    /** Collapsible bottom Console Mixer dock on wide / DeX / Fold unfolded screens. */
    var showBottomMixer: Boolean by mutableStateOf(false)

    /** Collapsible bottom Lyrics & Notes dock (resizes arrangement viewport). */
    var showLyricsDock: Boolean by mutableStateOf(false)
    var lyricsDockHeightDp: Float by mutableStateOf(210f)

    /** Collapsible on-screen touch keyboard & 8-pad grid for controller-free play. */
    var showTouchController: Boolean by mutableStateOf(false)

    /** True while the FX browser is open so minimized window docks auto-hide cleanly. */
    var browsingEffects: Boolean by mutableStateOf(false)

    /** Optional volume automation curve overlay on arrangement clip waveforms. */
    var showAutoOverlay: Boolean by mutableStateOf(true)

    /** When true, moving a clip also moves track automation points inside that clip span. */
    var autoFollowsClips: Boolean by mutableStateOf(false)

    /** Track IDs whose non-destructive Take Lanes & Comping drawer is expanded. */
    var openTakeLanes: Set<Int> by mutableStateOf(emptySet())

    /** Resizable DeX / Fold workspace dimensions (in dp). */
    var panelWidthDp: Float by mutableStateOf(286f)
    var bottomMixerHeightDp: Float by mutableStateOf(308f)

    /** The beat track Beats mode shows; null until one is chosen. */
    var beatsTrack: Int? by mutableStateOf(null)

    /** The pattern Beats mode edits; null picks the track's first. */
    var beatsPattern: Int? by mutableStateOf(null)

    /** What clip edits, loop edges and placement snap to. */
    var snap: SnapGrid by mutableStateOf(SnapGrid.Beat)

    /** The clock and ruler read minutes and seconds by default (vocal workflow), or bars.beats. */
    var clockAsTime: Boolean by mutableStateOf(true)

    fun open(p: SongPanel) {
        if (p !is SongPanel.Inspector) windows.closeAll()
        panel = p
    }

    /** Clicking the same menu entry toggles the panel open/closed cleanly. */
    fun togglePanel(p: SongPanel) {
        if (panel == p) panel = null else open(p)
    }

    fun close() {
        windows.closeAll()
        panel = null
    }

    /** Opens the in-context Live MIDI Editor directly beneath the arrangement (never hides timeline). */
    fun openMidiEditor(trackId: Int, maximize: Boolean = false) {
        mode = SongMode.Tracks
        midiEditorTrackId = trackId
        midiEditorMinimized = false
        if (maximize) midiEditorMaximized = true
        // Close legacy modal rack if open so the live editor is never obstructed.
        if (panel is SongPanel.Instrument || panel is SongPanel.Midi) panel = null
    }

    fun closeMidiEditor() {
        soundsOpen = false
        midiEditorTrackId = null
        midiEditorMaximized = false
        midiEditorMinimized = false
        midiInspectorTab = null
    }

    /** Beats mode on [trackId] (or the last one shown), optionally on a pattern. */
    fun openBeats(trackId: Int?, patternId: Int? = null) {
        if (trackId != null) beatsTrack = trackId
        if (patternId != null) beatsPattern = patternId
        windows.closeAll()
        panel = null
        mode = SongMode.Beats
    }
}
