# NôS Studio 0.9.2 · Desktop Studio Edition

[Source under test](https://github.com/anthonyalves18-sys/N-Sstudio/tree/d7bb49d7be64e99facf0a61d59f9856d3ea7a245) · [Automated checks](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49166727422) · [Editor, graphics and Android plugin research](research.md)

## Signed Android update

[Download Studio-signed](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49167020643/artifacts/16698607360) · [Signing record](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49167020643)

Sign in to GitHub, extract Studio.apk and choose Update. Do not uninstall. This build awaits physical validation. The signed workflow verified the package `com.anthonyalves.nosstudio`, version 0.9.2, code 11 and the pinned release signer.

| SHA-256 | Digest |
| --- | --- |
| APK inside the archive | `b7e7bf43c4ffc1300390f019505e2c0ac21d0d58c86d074e21d69729f33800b1` |
| Signing certificate | `f8eadc2b71fe69a4c2935a4654e0b348a2ef7f53e6528345b9fb67a122f62564` |

## Start a session

Launch goes to the last readable song, falling back to the newest readable project or a blank unarmed session. File → Open project brings back the library. The File menu includes up to six other recent entries. Save writes the current project. Save as stages an independent manifest and copies the audio folder before switching. Allow enough storage for another copy. Prior mixdowns stay with the original. Track colors copy separately. File → Import audio imports takes. File → Export audio renders the entire song.

Mode, track height, selected track, timeline origin, zoom and workspace scale are remembered. The most recent viewport changes can be lost on abrupt exit because writes are debounced. The running transport, in-progress edits, plugin windows and exact playhead are not relaunched. Switching is blocked while recording, waiting for recording, importing, exporting, copying or when a save fails. A readable manifest cannot guarantee that all referenced audio is present.

View → Scale changes workspace density between 75% and 150%. Try 85% with a pointer and 100% on the Fold. In a narrow window scroll along the transport for extra tools. View switches to Beats when needed. The arrangement and mixer icons stay visible. Right-click a clip for loop, duplicate, effects and delete. Hover over a toolbar icon for its action. With workspace focus use Space to play or stop, Ctrl O to open, Ctrl S to save, Ctrl D to duplicate, Ctrl Z to undo and Ctrl Y or Ctrl Shift Z to redo.

## Try a vocal phrase

1. Select a vocal clip and open Tune. A new track stays dry until explicitly enabled. Set the scale and key in Automatic and wait for rendering.
2. Open Vocal editor. Tap a voiced part of the line. The initial selection covers up to 300 ms. It is a proposed region. Gray is source, amber marks sustained deviation, cyan is measured rendered pitch before conventional FX, and a dashed line indicates the requested automatic target. A white line marks the selection target. Silence is left blank.
3. The arrows commit an adjacent scale note. Use Lock to apply a draft without stepping. Gesture selects pan, start, end or pitch dragging. For finer control choose a boundary and nudge by 10 ms. Horizontal and vertical zoom are separate. Scroll the control strip for strength, smoothing, split, merge and context.
4. Wait for updated output, then use Loop phrase with the instrumental. Compare with the Tune bypass switch. Solo and loop affect the actual project. Turn both off afterwards. Undo applies to the latest project operation, including loop edits.

Automatic correction is unchanged. The manual editor is experimental. Edits affect all overlapping uses of the same recording on the same track. Use a separate track if different corrections are needed. There is no automatic note segmentation, separate drift or vibrato slider, per-region formant shift, external plugin hosting or free docking. Scale membership alone cannot identify the best note for a chord.

## Regression evidence

All three final CI jobs passed. Android debug and release builds succeeded. The UI and model suites include 54 test methods, including Save As isolation and overwrite refusal. The preview job captured 17 screens. The disposable certificate used in build checks is separate from the verified APK above. The native audio job passed. For the 48 kHz tone cases, the measured 226.04 Hz input rendered at 220.05 Hz and 448.25 Hz rendered at 440.24 Hz.

The native engine, Oboe integration, tuning algorithm, project JSON model and preset format have no source changes against 0.9.1. The [native suite](../../tools/check-audio.sh) covers effects, engine, timeline, sampler and mixdown. Tune runs 13 generated cases at each of 44.1 and 48 kHz including silence, noise, low notes, vibrato, rapid changes, impulses, bypass and partial mix. It checks output length, finite bounded samples, selected target accuracy and two locked regions. Noise is a proxy and cannot establish consonant quality.

The [automatic Tune comparison](../v091/compare.cpp) against stable 0.9.0 produced 24 byte-identical WAVs and matching source indicators on Linux across mono and stereo, two sample rates, three scales and two formant modes. The entire comparison including both renderers, test synthesis and file comparison took 5.74 seconds with 8,448 KiB peak RSS on this host. These figures do not predict Fold6 performance or establish perceptual quality.

## Physical acceptance on a Galaxy Z Fold6

Back up Documents/NôS Studio first. Keep the app installed. If Android offers to uninstall, cancel.

- Install in place. Open a known song and preset, then close and relaunch. Confirm the expected song, position in the timeline, colors and selected track. Verify File → Open and the recent list.
- Save as a new name. Trim and split the copy, undo, redo, reopen both and verify the original audio and layout. Try a duplicate name and confirm refusal.
- Import an instrumental, arm a vocal track, record a short phrase and punch in. Check monitoring, metronome and sync after folding, rotating and switching to DeX.
- At 85% and 125%, test hover, keyboard shortcuts, right-click, compact tracks, trim handles and mixer scrolling. Check text entry for unwanted shortcuts.
- Open Tune on an untreated track. Confirm it stays dry. Use an older tuned song to compare existing settings. Audition an adjacent note and reset. Listen for seams on a slide, vibrato and consonants. Verify the shared-take warning.
- Bypass and reorder conventional effects, enter exact values, reload a chain, and export a complete WAV with a clip selected. Compare vocal timing, wet/dry balance, and the end of the song. Listen for dropouts during a sustained session.

## Visual comparison

These are rendered Android Compose test screens using Robolectric. The demo arrangement uses generated test signals, and the editor uses a native test render. No personal song or handset capture is included. Tap a preview for detail. The versions use different test waveform fixtures. Their envelopes cannot be used to assess processing changes.

| View | 0.9.1 | 0.9.2 |
| --- | --- | --- |
| Launch with no sessions | ![Previous Launch with no sessions](../v091/projects-portrait.jpg) | ![Launch with no sessions](00-empty.jpg) |
| File menu | New menu | ![File menu](00-file.jpg) |
| Unfolded arrangement | ![Previous Unfolded arrangement](../v091/02-studio.jpg) | ![Unfolded arrangement](02-studio.jpg) |
| Cover screen | ![Previous Cover screen](../v091/02-cover.jpg) | ![Cover screen](02-cover.jpg) |
| Selected track | ![Previous Selected track](../v091/08-expanded.jpg) | ![Selected track](08-expanded.jpg) |
| Wide desktop | ![Previous Wide desktop](../v091/07-desktop.jpg) | ![Wide desktop](07-desktop.jpg) |
| Effects rack | ![Previous Effects rack](../v091/03-rack.jpg) | ![Effects rack](03-rack.jpg) |
| Automatic Tune | ![Previous Automatic Tune](../v091/04-tune.jpg) | ![Automatic Tune](04-tune.jpg) |
| Vocal Editor | ![Previous Vocal Editor](../v091/10-editor.jpg) | ![Vocal Editor](10-editor.jpg) |
| Seven-band EQ | ![Previous Seven-band EQ](../v091/04-eq.jpg) | ![Seven-band EQ](04-eq.jpg) |
| Compressor | ![Previous Compressor](../v091/04-compressor.jpg) | ![Compressor](04-compressor.jpg) |
| Mixer | ![Previous Mixer](../v091/06-mixer.jpg) | ![Mixer](06-mixer.jpg) |
| Reverb | ![Previous Reverb](../v091/05-reverb.jpg) | ![Reverb](05-reverb.jpg) |

[Full-resolution CI captures](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49166727422/artifacts/16698118482) · [Preset browser](06-presets.jpg) · [Project library](projects-portrait.jpg) · [Tone trace](09-pitch.jpg) · [Controls](01-controls.jpg)

### Design review

The supplied references concentrate transport functions in graphite above a pale timeline with aligned headers. In the unfolded render, header width falls from 204 to 132 dp and default height from 72 to 58 dp. On the cover it falls from 112 to 58 dp in height. The selected track has two additional control rows without increasing the ruler height. The waveform now reads against the clip fill. The demo's regular repeating shapes come from synthetic PCM. Personal recordings will have different contours.

The first rack render still gave the preset buttons too much space. The final rack uses smaller actions around the compact rows. The first EQ preview cut off the lower controls. The final unfolded render places the filter choices on one line so frequency, gain, Q and wet mix fit. The response line represents the test fixture's flat setting. The editor graph occupies about 73% of the editor surface in the unfolded selected-region render, up from a small central plot. The transport stays outside it.

Remaining visual gaps include simpler lighting than the industrial hardware references, spare room under some short effect layouts, a partially visible scrollable add column beside the pinned master, and horizontal scrolling for secondary actions at small widths. The empty test fixture has two empty tracks. First launch on a device creates one unarmed track. The menu capture has no recent projects in its fixture. Device tests are required for pointer behavior, window insets, exact scaling, motion and audio under sustained load.
