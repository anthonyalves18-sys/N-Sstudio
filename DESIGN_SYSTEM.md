# Desktop Studio · 0.9.2

This section supersedes earlier mobile proportions for the production workspace. Keep the Ceramic palette, Manrope, IBM Plex Mono, physical dials and high-contrast numeric entry. The arrangement is the starting screen. Keep the library behind File, and leave unrelated instruments out of the main layout.

| Element | Treatment |
| --- | --- |
| Structure | A 34 dp graphite menu rail carries the song, save state when space permits, and mode icons. A 42 dp transport and 3 dp output meter remain above the plugin plane. Extra tools scroll horizontally. |
| Density | Scale the workspace using local Compose density from 75% to 150%. Standard 34 dp controls, smaller dedicated vector buttons, distinct hit areas, hover labels and visible pressed or active states. Users needing larger targets can raise scale. |
| Arrangement | Headers use 132 dp wide or 108 dp narrow. A 690 dp layout uses about 19% for headers, down from 30%. Normal height is 58 dp, selected height 116 dp. Fit and add live beside snap. The overview aligns with the ruler. Use real cached waveform peaks and preserve color overrides. |
| Rack | A 36 dp row carries power, plugin name, order arrows and an overflow menu. Keep the name as the editor entry point. Hide Tune in the conventional list and keep its original processing slot. |
| Plugins | Size the shell for its contents, scroll overflow and keep mix visible when space permits. Use compact selectors and rounded display text. Exact entry retains the original value. The response chart is a transfer function, never a fake spectrum. |
| Pitch | Maximize inside the workspace, fit to voiced bounds and keep playback outside the overlay. Draw a separate moving playhead. Distinguish rendered output, source, automatic target and manual lock. Use pointer-friendly independent time and pitch controls. |

[Rendered comparison and known limits](docs/v092/README.md) · [Component and license review](docs/v092/research.md)

# Ceramic Studio · 0.9.0

## Visual contract

Build an original instrument for recording and mixing. The references guide contrast, hierarchy and physical detail. Use the wide dark top rail, quiet pale lanes, colored clips, illuminated arcs, small hardware details and spacious preset rows. Keep the waveform field flat. Reserve shadows for controls that move and surfaces above the timeline. No reference assets, fake data, always-visible piano, pad bank or sample library.

| Token | Hex | Role |
| --- | --- | --- |
| Porcelain | #F5F6F8 | Faces and plugin windows |
| Ceramic | #E7EBEF | Timeline and channel bed |
| Silver | #CBD2D9 | Dividers and recessed tracks |
| Graphite | #202630 | Frame, transport and primary ink |
| Midnight | #303945 | Transport wells |
| Slate | #78838E | Neutral marks |
| Cyan | #48BCCC | Active arcs and selection |
| Red | #D96569 | Recording |
| Amber | #D8AD60 | Mute |
| Green | #73B59A | Signal |

Use dark ink on lit surfaces, legible darker variants for lettering and text or icons as well as color for state. Manrope for labels and headings, tabular IBM Plex Mono for numbers. Bundle fonts offline. Use a 4 dp grid, 8 dp related gaps, 16 dp sections and 24 dp spacious insets. Target 8/16/24 dp button, panel and floating radii. Minimum interactive area 48 dp. Prefer wrapping, contextual controls or scrolling over shrinking controls.

## Architecture and interaction

SongScreen owns layout, SongUi holds navigation, TimelineState owns zoom and follow, SongController owns audio edits and undo. Retain those boundaries. Theme and Widgets supply common surfaces, three button treatments, toggles, LED status, meters, numerical fields, horizontal and vertical faders. Use a shared ceramic rotary control with a curved illuminated scale, relative vertical motion, double-tap reset, log or linear mapping and exact typed values. Commit a gesture once. Keep all supplied parameter bounds and units.

Place the transport above the workspace and outside plugin overlays. Keep return, play/stop, record, position, click, loop, tempo, meter and master level reachable. Show actual save state. Use compact color-coded headers, per-track volume and FX access, adjustable heights, customizable persistent track and waveform colors, selection, arm, mute, solo and monitor. Retain ruler, zoom, clip actions, add audio/beat and Takes.

Use one expanded plugin at a time in a light shell over an inexpensive dimmed translucent layer. Target about 84% of the unfolded workspace, near full cover width and a wide layout in landscape or DeX. Minimize returns to the rack, close returns to the workspace. Neither bypasses the processor. Rack entries expose status, summary, reordering and opening. Preserve settings through resize. Use separate controls for bypass, wet mix and removal.

Vocal Tune emphasizes strength, real pitch and target, rendering, scale, key where applicable, speed, tolerance, humanization and formants. EQ emphasizes the measured coefficient response, all seven band selectors, bypass, type, frequency, Q and gain when meaningful. Never simulate an analyzer. Show actual compressor reduction above threshold, ratio, timing and makeup. Use the same shell for gate, de-esser, saturation, reverb, delay, chorus, limiter, filter and legacy EQ.

Keep the mixer master pinned where practical. Use colored channels, metered faders, dB, pan, mute, solo and FX. Make presets searchable and favoritable with optional categories. Keep all existing management actions and library format.

## Review and delivery

Review sequential previews of the component set, arrangement, rack, featured processors, remaining processors, mixer/library and adaptive layouts. Use Robolectric/Roborazzi demo data, then test folded portrait, unfolded portrait, landscape and desktop windows on hardware. Check playback continuity, focus, selection, precise edits, save failures and preset recall.

Preserve com.anthonyalves.nosstudio, the trusted signing certificate, offline operation, projects, rendering and recording paths. Use one signed update on ceramic-0.9. Defer automation, alternate exports and live FFT if they threaten this visual milestone. No continuous blur or audio callback work.

## Reuse review

- [Compose Audio Controls](https://github.com/atsushieno/compose-audio-controls/tree/a7c4d47eba7533da44455c052ed544fa0405dc75), MIT, supports Android Compose. Adapt ImageStripKnob's vertical density-independent drag using Foundation draggable and a vector face. Omit image strips and MIDI modules. Include MIT notice.
- [ComposeRetroUiKit](https://github.com/JumpingKeyCaps/ComposeRetroUiKit/tree/0d7116932ee48134c16206b8729f6cd6d1d8de5d) is an Android Compose demonstration. No explicit reuse license found in the checkout. Exclude code and artwork.
- Google Fonts Manrope and IBM Plex Mono use SIL OFL. Include both notices in assets. Reuse Jetpack Compose Foundation, Material 3 and PAW controls under the existing licensing terms.

## 0.9.1 refinement

Use one consistent light source above the controls. A vertical highlight, shadow and small press animation distinguish a movable key from a recessed toggle. Keep the graphite rail dark, including transport switches. Draw return, settings and search as scalable paths. Manrope uses 500 and 750 weight axes. Set changing measurements in Plex Mono. Cyan means active, amber means bypassed and silver means absent on lane links. Keep REC, IN, M and S legible without relying on color alone.

The library shows actual timeline occupancy derived from the manifest including clip starts, gaps and ends. These are clip maps. We avoid decoding recordings at launch or drawing fictitious amplitude envelopes. Use one primary creation action and keep management behind the project menu.

At medium height the resting lane is 72 dp on the inner display and 112 dp on the cover. A focused lane grows to 164 or 252 dp in 165 ms. Each lane keeps a stable track key. Prefix sums drive visibility and hit areas while zoom and the playhead remain independent. The narrow header stacks Tune and FX under the title. Large editing controls appear on focus. Beat clips retain their track selection on the second tap.

The pitch surface uses graphite to separate note analysis from the arrangement. Slate represents detected source pitch, cyan represents a fresh measurement of the rendered file, dashed guides represent intended notes and handles mark the selection. Gaps indicate no reliable pitch. Amber highlights sustained displacement as a listening cue only. A separate playhead layer updates without recalculating the contour. Dragging is relative within explicit navigation, start, end or pitch modes. Group precision nudges with the selected edge.

### Engineering references

- Reviewed [Praat ManipulationEditor](https://github.com/praat/praat/blob/941d52735a3954392b4cc6414bba7d2c0c178eb8/foned/ManipulationEditor.cpp), GPL-3.0-or-later. Its desktop editor and pitch-tier dependency tree would duplicate our renderer. No Praat source or assets imported.
- Reuse Compose Foundation transform and drag gestures, Canvas and animation APIs from the existing Compose BOM 2026.06.01. Retain the existing MIT Signalsmith Stretch and Linear revisions and aubio-derived GPL detector documented in the bundled notices. No additional audio dependency or background service.
