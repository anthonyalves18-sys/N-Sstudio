# Desktop Studio engineering decisions

## Keep automatic Tune

The producer rated automatic correction 9/10 against BandLab on 0.8.0. That is a listening report. A different detector, note segmenter or shifter must improve on the same recordings, with blind, level-matched listening and timing tests, before substitution. No candidate met that bar in this review.

The four public repositories below were available for source inspection. These are source findings and workload estimates. None was built or profiled on Android ARM64. On-device CPU, peak memory, end-to-end latency, battery cost, and comparative vocal quality are unknown for all four. Each has local processing code. A complete first-run offline Android distribution, including assets, is unverified. Each declares AGPLv3. GPLv3 section 13 permits combination with AGPLv3 subject to its terms, including applicable network source requirements. Recheck JUCE, assets, models and all linked dependencies before distribution. No code, weights or graphics imported from these projects.

| Inspected source | Actual functionality and lessons | Portability and cost |
| --- | --- | --- |
| [SessionLoops/PitchNet](https://github.com/SessionLoops/PitchNet/tree/60b43d7fbd865ca8319ebc92e39b9d65ff71f237) | EditorController, note edges, breath and sibilance analysis and octave repair separate several sources of false notes. Worth revisiting for suggestions. | Desktop JUCE and ONNX Runtime with model options including FCPE, RMVPE and SwiftF0. Model inference and resident weights are the largest extra compute and storage risks. Would need mobile runtime, model distribution and UI adapters. |
| [sdevil7th/OpenStudio](https://github.com/sdevil7th/OpenStudio/tree/fbb1ed087640a7bd50d7a38070bae358015c2a2a) | OwnPitchEngine, PitchAnalyzer and packed waveform peaks are part of a larger workstation. Independent analysis and display caches are useful patterns. | Deep session and host coupling. Remove desktop device, ASIO and JSFX assumptions before considering its C++ analysis. Peak storage scales with duration. Porting the DAW is disproportionate. |
| [EiffelBS/OpenVoxTuner](https://github.com/EiffelBS/OpenVoxTuner/tree/633fcf1ed106898cfa868fb792e392bc513777b1) | PitchCurveEditor separates the grid and control points from YIN analysis and pitch shifting. Closest lightweight interaction reference. | CMake, JUCE 8 graphics, custom fonts and theme. Windowed detector and contour arrays look lighter than neural inference. Would still require replacing UI events and bridging timing and state. Already have YIN. |
| [bighandfoot/NoteForge](https://github.com/bighandfoot/NoteForge/tree/9a6e8802e570ffc27281b4b88b377cb3e02f5897) | NoteEditor grid area, note labels and rounded cents provide useful interaction examples. Note objects depend on editor and engine state. | JUCE 8.0.9 desktop editor. Drawing cost depends on visible notes and curves. Region semantics and undo would need mapping to source frames. No drop-in Compose editor. |

NôS keeps its existing aubio-derived detector, Signalsmith offline renderer, measured output pass, register of manual source-frame targets, transition interpolation, undo and export. Use the available space for the graph, zoom, named targets and auditioning. Reliable note segmentation, independent vibrato and drift treatment and region-specific formants require better evidence. No new real-time work.

A region still belongs to a **track and source take**. Copies on that track that overlap the same source frames share changes. Save As makes a separate project, not separate edits for two clips in one project. An independent version needs a clip identity in the model, undo snapshots, render cache and export lookup, with a legacy fallback. Changing only the graph would risk playback and export disagreeing.

## Interface reuse

* [Lucide](https://github.com/lucide-icons/lucide/tree/bc3f40176b3c9a1a1a926652a1c4de414d8d6356) SVG geometry converted to Android VectorDrawable paths, with normalized strokes and filled transport symbols. ISC and Feather MIT notices included in app/src/main/assets/licenses/Lucide.txt. No runtime icon library.
* [Tracktion CHOC](https://github.com/Tracktion/choc/tree/80dac825ed75fc0d44dfe5cf79439f7b5344cbb4) is ISC, but choc/gui/choc_DesktopWindow.h rejects unsupported platforms including Android. A native desktop window or JUCE panel layer would duplicate the Android event and rendering infrastructure. Retain Compose menus and window layout, existing relative rotary gestures, peak cache and level meters.

## Android third-party effects

[Audio Plugins for Android](https://androidaudioplugin.org/) is worth a separate host experiment. [aap-core](https://github.com/atsushieno/aap-core/tree/8f87d406e5bd1b551617bb23220143c8577d3f6a) has a permissive MIT-style license and Android service discovery in PluginHost.Client.cpp. [aap-juce](https://github.com/atsushieno/aap-juce/tree/17eb451189046d40ec4e7ab2248c543771aac9b9) is an AGPLv3 JUCE integration with Android service, threading and GUI adaptations. Modal desktop GUI assumptions can crash a port. Neither loads arbitrary Windows or macOS VST binaries.

The [upstream port list](https://github.com/atsushieno/aap-core/wiki/List-of-AAP-plugins-and-hosts) requires current V4 services. Try aap-lv2-mda first for compact effects, then aap-juce-dusk-audio-plugins for mixing options. Both list AAP 0.12.0. The ysfx port adds a separate script and license review. Avoid the older flagged Dragonfly Reverb port. These are source candidates. Store availability, ARM64 packages, licensing per plugin and functional compatibility remain unverified. No purchases or integrations.

Run a separate ARM64 host with one effect first. Measure service death and restart, offline reopening with the plugin missing, parameter state round trips, block latency, bypass alignment, tail handling and deterministic export at both sample rates. Keep service discovery and state transfer off the audio thread. Require a recoverable dry fallback before exposing external effects in user projects.
