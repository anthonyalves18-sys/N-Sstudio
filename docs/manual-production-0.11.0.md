# NôS Studio 0.11.0 · Manual Production Update

The release APK uses the Studio signing certificate, package com.anthonyalves.nosstudio and version code 20. Install over 0.10.0 and choose Update. If Android reports a signing conflict, leave your installation intact. Back up projects with their recordings before trying a new version. Older builds can drop new edit data on save.

## Try a reverb throw

1. Tap A on the vocal track and choose Reverb · Wet, or open the insert and tap A beside MIX. M·A opens master automation.
2. Switch the ruler snap to Off for syllable timing. Tap Range, drag across the last word in the automation lane, then tap Punch. Enter the times and wet percentage and choose Set range.
3. The lane returns to its prior curve at the right edge. Extend the range if you want to hear more of the decay. A single isolated point sets a value on both sides until you add another point.
4. Tap a point to select it, drag to move it, or right-click for exact entry. Shift-drag for precision. The curve selection controls the outgoing segment. Drag a selected point to move a group. Copy and paste at the playhead onto a matching control.
5. Read toggles bypass. Hide changes visibility only. Reset clears points. Bypassing or removing a lane exposes the underlying manual setting. Knob edits change that underlying setting. Offline Tune and discrete controls are excluded.

## Balance the vocal before compression

Select a clip and drag its dB handle. Tap the number for an exact value from −36 to +18 dB. Choose Select on wave and drag across a breath, or use Range with exact times. Offsets add to the clip level with up to 5 ms of smoothing at each edge. Unity resets the clip level. Reset all also removes the range offsets. The source recording stays untouched.

## Check your decisions

- Ctrl+M opens offline Mix Analysis. Stop transport and let tuning finish. Choose a clip, track or master, select the time range, add overlays, and run Analyze. Use Solo voice to estimate pitch on a monophonic track. At the master, Pre is the summed mix feeding the bus. On a track it includes clip gain before tuning and inserts.
- Average shows the full range. Switch to Scan to step through or freeze the spectrum. Choose a peak to mark its frequency and open the existing EQ-7. Overlap identifies shared energy. Listen in context before cutting. Cymbals can contribute to 5–10 kHz energy. Pitch steps can reflect vibrato or the written melody.
- Short-term loudness uses three-second windows. The dynamics figure is the spread of the 90th and 10th percentiles of 100 ms RMS. True peak is a 4× estimate. Processing overs are counted before PCM clipping. Source rail runs indicate possible upstream clipping. Analysis uses temporary stereo 16-bit WAVs, so correct overloads and scan again.
- Ctrl+B opens A/B. Capture A, close the window, edit, reopen and capture B. Choose the scope and Song or Loop. Listen renders both versions with the same timeline and a 20 ms switch crossfade. Song includes three seconds past the final event. A loop compares precisely that interval. Matching attenuates only the louder audition and needs at least 400 ms of measurable signal. Blind randomizes X and Y. Keep applies only the chosen scope.
- Name and save snapshots for later sessions. A and B slots are temporary. Recall applies the saved full mix as one undoable change. A snapshot references project audio. It cannot recover deleted recordings. Source and arrangement changes block incompatible restores.
- File export produces stereo 16-bit WAV without normalization. Auto waits below −90 dBFS with extra time for echoes and a 60 s limit. Custom allows 0.05–120 s. Check the saved loudness, estimated peak and warnings. Use headphones to verify the last repeat.
- AI Producer starts disabled unless explicitly enabled. Settings retains your previous credentials. Enabling the feature exposes it under View. Analysis and comparison work offline.

## Fold 6 and DeX acceptance checks

Open a duplicate of a familiar session in airplane mode. Compare playback to your previous export. Try recording and punching in over USB, undo and redo a word gain edit, reorder an automated insert, then save and reopen. Rotate both screens, check a floating EQ, and try the keyboard shortcuts on DeX. Compare a blind loop and retain a version. Export a long delay using Auto and a fixed tail and listen for clicks, missing repeats or unexpected level changes.
