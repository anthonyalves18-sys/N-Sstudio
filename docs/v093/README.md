# NôS Studio 0.9.3 · AI Engineer

[Download signed Studio.apk archive](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49172286699/artifacts/16700827087) · [Signing record](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49172286699)

Sign in to GitHub, extract Studio.apk and choose Update. If prompted to uninstall, cancel. The workflow verified com.anthonyalves.nosstudio, code 12 and the pinned 0.9.2 signing certificate. Installation on the Fold6 awaits confirmation.

Personal testing build for Android ARM64. This workflow uses a personal Gemini key and a network connection for AI work. Existing recording, editing, automatic tuning, mixing and WAV export remain local. No credential is bundled.

## Your first BandLab song

1. Keep the existing app installed. Back up Documents/NôS Studio. If using an existing song, choose **File → Save as** and work in a copy. Leave room for multiple stereo WAVs. A four-minute stereo print at 48 kHz takes about 46 MB.
2. Export the instrumental and unprocessed vocal files from the same starting point in BandLab. In NôS, add separate audio tracks. Return the playhead to zero. Open **Edit → Takes → Import**. For each file choose its destination with the arrow and tap **Add to …**. Check the alignment by ear. Merely importing a file leaves it in Takes.
3. Stop playback. Open **AI → Settings**, save your personal key and tap **Test connection**. This requests a structured text response. It does not send music. Never paste a key into the direction field, an issue or chat.
4. Choose **Session → Mix & Master**, check the backing track and leave **Lock Vocal Tune** on for a first pass. Other populated audio tracks are treated as vocals. The default permits one proposal per stage, up to four calls for the combined task.
5. Try this direction.

> Keep the verses intimate and the chorus wide. Let the lead sit above the guitars without harshness. Preserve breath, grit and dynamics. Flag punch-ins that sound like a different performance.

6. Tap **Review & start**. Read the disclosure before selecting **Send & run**. Audio leaves the device only after confirmation. The free tier may allow Google to use submitted material to improve products. Check the [Gemini terms](https://ai.google.dev/gemini-api/terms) before sending any recording.
7. The report shows Gemini’s impressions separately from local meters and accepted edits. Switch between **Listen** buttons for integrated-loudness-matched previews. Matching only attenuates playback. It does not change export gain. A/B switches may have a short gap. **Restore settings** recalls the chosen mix as an undoable edit. Expand details to reject eligible individual changes.
8. **Review Vocal Performance** covers the selected range in consecutive windows. For a long project, mark a loop first and enable **Listen to loop only**. Tap **Go to clip** or **Loop phrase** on an approximate recommendation. Looping sets the song loop and starts playback. Turn the loop off afterwards. A recommendation is a suggestion. No audio is replaced.
9. Record a replacement as a separate clip. **Compare Takes** accepts two timeline clips, including overlapping takes. Keep the earlier recording. To change only the master after revising the mix, run **AI Master**.
10. Inspect the track and master FX, faders and pan. Adjust as desired and use **File → Export audio**. The existing full-song WAV export uses the live project configuration. Listening to an older print alone does not restore it.

[Settings preview](11-engineer-settings.jpg) · [Session preview](12-engineer-session.jpg) · [Technical notes](engineering.md)

## What to verify on the Fold6

- In-place update, microphone access, an older song and preset, an offline recording, punch-in and a normal export.
- Save a key, restart, run the connection test and remove the key. Try a bad key. Verify no credential is visible in reports.
- Start with a short loop and material you may share. Cancel before upload and during analysis. Confirm the song remains unchanged. Requests already submitted can still cost money.
- Run Mix & Master on separate raw vocals and backing. Check for an actual candidate review, decisions, estimated cost, matched audition, a real parameter change in the mixer if accepted, undo, redo and restore. A good mix may legitimately be left unchanged.
- Check pitch lock against the existing Tune settings. Compare playback with the exported WAV. Listen for harshness, pumping, timing changes, clipping, lost consonants or obscured vocals.
- Run the complete vocal review, verify retake locations by ear and compare a replacement. Entirely missed issues and false positives are possible.
- Check screen rotation, folding, DeX, session duration, battery, storage, slow networks and audio stability. Test before using a unique original song.
