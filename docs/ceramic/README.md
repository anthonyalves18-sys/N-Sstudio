# Ceramic Edition · 0.9.0

These are Android Compose previews rendered by Robolectric and Roborazzi using a demo session. The meter inputs, waveform peaks and plugin catalog in these tests are fixtures. The test EQ uses a flat response for seven zero-gain bell filters. The actual app uses the engine's filter response and compressor gain. No live spectrum is shown.

## Using Ceramic Studio

- Tap the track name to select or deselect. The chevron opens track settings, including separate track and waveform RGB colors. Height cycles through three sizes. The largest gives audio tracks a dedicated input shortcut and a longer fader.
- Tap FX and then Edit. Drag a knob vertically, tap its number for exact entry or double-tap the dial to reset. The On switch bypasses the effect when switched off. Wet mix blends the chain slot with its input. A plugin can also have its own internal mix.
- Minus returns to the rack. The cross closes the inspector. Both leave processing active. The top transport stays outside the overlay. On narrow screens the menu contains Export and Audio I/O.
- Choose Major or Natural minor to display the Vocal Tune key picker. Chromatic uses all notes. During playback the existing offline render supplies the reading. Check the status before judging the sound.
- Select an EQ band and drag in the graph. Scroll down to reach additional parameters on small screens. Swipe the band selector horizontally if necessary.
- In Presets, the star by a name marks a favorite. The star by search filters favorites. Manage edits the category and opens the existing management commands. Colors, categories and favorites stay on this installation.

## Gallery

| Arrangement | Mixer |
| --- | --- |
| ![Unfolded arrangement](02-studio.jpg) | ![Mixer](06-mixer.jpg) |

| Vocal Tune | Parametric EQ |
| --- | --- |
| ![Tune](04-tune.jpg) | ![EQ](04-eq.jpg) |

![Compressor in landscape](04-compressor.jpg)

| Cover | Rack | Reverb |
| --- | --- | --- |
| ![Cover arrangement](02-cover.jpg) | ![Rack](03-rack.jpg) | ![Reverb](05-reverb.jpg) |

![Library component](06-presets.jpg)
![Large window](07-desktop.jpg)
![Control study](01-controls.jpg)

## Fold6 acceptance checklist

1. Back up important work. Install over 0.8.0 and confirm that Android offers Update. Stop if it asks to uninstall. Open an existing song and saved FX chain.
2. Play a busy session. Open and minimize effects while playing. Check record, count-in, loop, click, seek, master meter and playback continuity. Record and punch in on a test track.
3. Switch lane height, select and deselect, split and trim, undo and redo, and check beat edits. Change both colors, wait for Saved, rename and reopen.
4. On a vocal clip, test vertical drags, typed negative and decimal values, reset, undo, bypass, wet mix, Vocal Tune status and note readings, seven EQ bands and compressor reduction.
5. Toggle mute, solo and monitoring. Check the mixer fader and pan, preset search, favorite, category and copying to another track. Reopen and confirm persistence.
6. Fold, unfold and rotate during playback with a plugin open. Check plugin, track selection, scrolling, playhead, numeric keyboard and touch targets. Resize in DeX if available.
7. Export a full WAV with a clip selected. Listen for sync, effects, glitches, missing endings and changes compared with 0.8.0.
