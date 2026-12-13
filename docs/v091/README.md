# NôS Studio 0.9.1 · Fold6 review

These are rendered Compose screens from test projects. The pitch plot uses source and rendered measurements from the native worker at 48 kHz. The test alternates generated tones so transitions are easy to locate. Other meter and arrangement inputs are demonstration fixtures. A preview cannot establish real device smoothness or vocal quality.

| 0.9.0 | 0.9.1 |
| --- | --- |
| ![Previous library](before-library.jpg) | ![Searchable library](projects-portrait.jpg) |
| ![Previous arrangement](../ceramic/02-studio.jpg) | ![Compact arrangement](02-studio.jpg) |
| ![Previous cover](../ceramic/02-cover.jpg) | ![Compact cover](02-cover.jpg) |
| ![Previous Tune](../ceramic/04-tune.jpg) | ![Automatic Tune](04-tune.jpg) |
| ![Previous effects](../ceramic/03-rack.jpg) | ![Effects](03-rack.jpg) |
| ![Previous compressor](../ceramic/04-compressor.jpg) | ![Compressor](04-compressor.jpg) |
| ![Previous EQ](../ceramic/04-eq.jpg) | ![Parametric EQ](04-eq.jpg) |
| ![Previous mixer](../ceramic/06-mixer.jpg) | ![Mixer](06-mixer.jpg) |

## Focus and vocal editing

![Selected clip and expanded track](08-expanded.jpg)
![Vocal editor](10-editor.jpg)
![Measured test signal](09-pitch.jpg)

## First session

1. Back up important projects before testing. Install as an update. Stop if Android requests removal.
2. Open an existing song, check the old sound and presets, then use a test session with one dry vocal and instrumental. Tap the track name to show recording and mixer controls. Tap again to collapse.
3. Tap Tune. A new track starts dry. Enable explicitly. Set the project scale or select This track to override it. Chromatic uses all twelve notes. Wait for Ready.
4. Open Vocal editor. Select a clip and tap a voiced section. Pinch to zoom or slide to pan. Choose Start or End and drag anywhere in the plot, or nudge by 10 ms. Choose Pitch to drag vertically. Lock applies the draft. The arrows immediately commit adjacent candidates. In Free mode they move by 10 cents.
5. Loop phrase sets the song loop and moves to its start. Press Play with the instrumental. Wait for each render to finish before comparing. Toggle Tune for dry playback. Solo uses the track's solo state. Switch both Loop and Solo off when finished.
6. Reset a lock, split it or merge with the next touching lock. Merge uses the left settings. Undo and redo, then reopen and export. Check consonants, slides, vibrato, transitions, timing, clipping and the file ending by ear.
7. Rotate, fold and unfold while playing. Check track selection, pitch controls, recording, punch-in, beat edits and exact parameter entry. Check DeX resizing if available.

## Scope

Locks are stored against original take frames on the track. Repeated clips referencing that take on the same track share the correction. Overlapping locks replace only the covered interval. The editor is monophonic. Pitch detection can misread noisy, doubled or breathy recordings. A gap is not a diagnosis. The output trace measures the rendered wet/dry mix before conventional FX. A blended signal may contain more than one pitch. Targets farther than an octave are limited to a one-octave shift. Edits trigger offline rendering. Disable Tune or wait for a current result before exporting.

Keep older backups. Prior app versions cannot interpret manual locks. The rollback tag preserves the original source. Android requires a new same-signer build with a higher version code to roll back without uninstalling.

## Reproduce the host checks

Use an isolated Linux test environment with a checkout containing the v0.9.0 tag. The fixtures write temporary WAVs under /tmp. Run the commands serially.

```bash
bash tools/check-audio.sh
git show v0.9.0:app/src/main/cpp/Tune.h | sed 's/namespace tune {/namespace baseline {/' > /tmp/oldTune.h
g++ -std=c++17 -O2 -I/tmp -Iapp/src/main/cpp docs/v091/compare.cpp app/src/main/cpp/WavFile.cpp -o /tmp/compare
/tmp/compare
g++ -std=c++17 -O2 -Iapp/src/main/cpp tools/pitch_benchmark.cpp app/src/main/cpp/WavFile.cpp -o /tmp/bench
/tmp/bench
```

The comparison used a synthetic phrase with silence, two pitches, vibrato, a harmonic and noise. All 24 combinations of 44.1/48 kHz, mono/stereo, chromatic/major/minor and formant preservation off/on produced byte-identical WAVs to 0.9.0 at 85% strength and 85% wet, with no manual edits. Source readings and automatic targets were identical.

The performance fixture is a ten-second 48 kHz mono phrase with vibrato, formant preservation and two adjacent manual locks. It includes file I/O, pitch analysis, shifting and a second analysis of the rendered output. On an Intel Xeon Platinum 8573C host with g++ -O2, one warm-up took 324.7 ms. Five subsequent renders took 346.8, 366.0, 326.4, 335.9 and 318.7 ms. The median was 335.9 ms. The measured trace consumed 12,004 bytes excluding object overhead and working memory. The UI adds a 180 ms debounce, and multiple files queue. No Android latency, battery, memory peak, frame rate or listening result is implied.

## Additional views

![DeX-sized window](07-desktop.jpg)
![Cover reverb](05-reverb.jpg)
![Preset browser](06-presets.jpg)
![Control study](01-controls.jpg)
