# NôS Studio development roadmap

## 0.9.8 · Interactive Producer (17)

Based on Antigravity 0.9.7 at 07565cf. Development and signing use producer-0.9.8. The project format, application ID, native audio engine, encryption and production certificate check are unchanged.

* Open Tune and choose Vocal editor. Tap a phrase or use the note arrows. The signed readout is the requested shift from the median original pitch in the selected source interval. Tap it to type whole cents. Drag using Pitch then Lock. Center targets the closest chromatic center to the current target. Reset removes the lock, restoring automatic processing. Bypass Tune also disables global correction and persists until enabled again. Cyan is measured output when rendering finishes. A precise target does not guarantee identical measured cents.
* AI opens in recommendation mode. Check the backing selection and loop, edit the direction and consent to sharing excerpts. Review waits after the selected range. Use Report to loop a phrase, open the editor or FX, or approve a supported action. Individual pitch approval requires the AI note permission and an active Tune render. Automatic modes remain separate. Existing manual locks and overlapping duplicate sources prevent direct producer cents proposals.
* A phrase gain ride avoids cutting the clip. A separate track is available for interior Slice suggestions away from existing fades and stacked audio. It copies the track settings, automation, take offsets and pitch metadata. Audition boundaries after separation because time-dependent processors have separate histories. Undo reverses the operation. Clips sharing source frames on one track still share manual locks.
* History retains ten session snapshots. Dismissals match by project, source, track, clip, topic and half-second boundary buckets. Recheck compares the latest cached original mix excerpt with a fresh print and includes context. Local rendering still processes the song. Identical mono review audio stops before sending. Changed clip layouts require a new loop review. Completion is the artist’s decision.
* Discover Gemini models lists generateContent candidates with sufficient advertised limits. Test audio sends a synthetic tone using the producer schema. This verifies request acceptance only. Model pricing and quota depend on the account. For models without rates the estimate must explicitly be disabled. No fixed request ceiling applies. The automatic pass count remains user controlled. A failed subsequent producer call retains completed windows and reports the pause position.
* Fold6 acceptance should cover update installation over code 16, existing songs and encrypted key, discovery and audio probe, recommendation review with no mixer changes, phrase navigation, one approved edit and undo, recheck, slice audition, recording and export. Test expressive vocals and real API responses separately from generated signals and provider fixtures.

## 0.9.3 · AI Engineer (12)

[Phone setup and physical acceptance](docs/v093/README.md) · [Architecture, official Gemini references, cost model and limitations](docs/v093/engineering.md)

Based on the signed 0.9.2 source at d7bb49d, tagged v0.9.2. Work is isolated to engineer-0.9.3. This is a personal testing release. Live audio evaluation with a user-authorized Gemini key, listening validation and device acceptance are pending. Keep 0.9.0 as the last confirmed stable checkpoint.

The new AI action opens a project workspace. Use the local export renderer to audition changes before committing, retain separate mix and master settings, and restrict model proposals to validated non-destructive edits. The audio callback, automatic correction algorithm, preset schema and recording files are unchanged.

## 0.9.2 · Desktop Studio Edition (11)

[Release report, screenshots, test results and Fold6 checklist](docs/v092/README.md) · [Technical decisions and source revisions](docs/v092/research.md)

Development branch `desktop-0.9.2`. The last confirmed stable release is [0.9.0](https://github.com/anthonyalves18-sys/N-Sstudio/tree/v0.9.0) at 7e66064. [0.9.1](https://github.com/anthonyalves18-sys/N-Sstudio/tree/v0.9.1) at 01e402b is a separate source checkpoint without full device validation. 0.9.2 also awaits device acceptance. Roll back by rebuilding with the persistent key and an increased version code. Keep the installed app and back up projects first.

Direct launch, project switching, scale preferences and desktop menus take precedence over earlier launch-screen plans. The native engine remains unchanged. Future work includes independent pitch lock identities for copied clips, natural-vocal evaluations, compact-layout accessibility and an isolated AAP host feasibility test.

Reviewed 2026-12-13 against [main at cc210ed](https://github.com/anthonyalves18-sys/N-Sstudio/tree/cc210ed0f3d6bb036838755f8ce78af8b9573a25). This is a planning baseline. Release boundaries below are recommendations.

## 0.9.1 · UI refinement and experimental vocal editor (10)

[Before and after, usage, measurements and physical test checklist](docs/v091/README.md) · [Design and upstream review](DESIGN_SYSTEM.md)

The stable [0.9.0 source](https://github.com/anthonyalves18-sys/N-Sstudio/tree/v0.9.0) is the exact signed commit 7e66064. A rollback requires a same-signer rebuild above the installed version code. Do not uninstall. Back up project directories before experimenting with pitch edits. Older versions cannot preserve newer region metadata when re-saving.

The library uses real clip placement and project modification times. Resting lanes are shorter and focus expands one track. The track links distinguish empty, enabled and bypassed states. Opening Tune alone leaves the track untouched. New Tune slots follow project harmony until overridden. Older tracks and imported full presets keep their explicit harmony. A normal preset retains the dedicated Tune slot. A preset with Tune supplies one first slot. The conventional picker cannot insert another. Existing full chain presets remain available and include Tune settings. Manual note locks belong to the project's track and take and never travel with a preset.

The existing offline render worker processes the original recording once per render. The optional source-frame locks blend a manual correction trajectory with the automatic trajectory and meet adjacent locks at a common midpoint. The dry path, original sample count and Signalsmith latency handling are unchanged. A second detection pass measures the actual rendered file before conventional FX. No new real-time callback work. A replaced render invalidates the displayed output and playback uses dry audio until ready. An export attempt during rendering asks the user to retry or bypass Tune.

Manual selection is the first supported workflow. Tap a voiced location for a starting window, adjust the range and choose a target. Scale steps are the default. Chromatic and fractional targets are optional. Region strength, transition width, split, merge, reset and undo are supported. The loop uses song settings and the solo switch uses track settings. This is not automatic note segmentation. Independent drift, vibrato, and formant shaping remain deferred. The existing formant preservation switch is global per track. A fixed source interval is shared by copies on that track. Whole takes render again after edits. Automatic scale membership is not a judgement of harmony or performance.

Debug and release compilation, the UI and model test suite, native audio checks and 15 screen renders passed. The automatic Tune comparison against the stable tag matched all 24 synthetic cases byte for byte. Fold6 installation, sustained device load and perceptual quality remain untested.

[Signed update](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49114692533/artifacts/16677120446) from 01e402b verified as com.anthonyalves.nosstudio version 0.9.1 (10). [Automated checks](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49114656749) and [full-size preview archive](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49114656749/artifacts/16675649430).

- Signer SHA-256 `f8eadc2b71fe69a4c2935a4654e0b348a2ef7f53e6528345b9fb67a122f62564`
- Studio.apk SHA-256 `681830c5fc8ec44975a76fe52386f28a8743dc263df20d244a8e6619437ed4e3`

## 0.9.0 Ceramic Edition

[Design system](DESIGN_SYSTEM.md) · [11 screenshots, usage and Fold6 test plan](docs/ceramic/README.md) · [Automated checks](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49106800487)

Candidate 7e66064 on ceramic-0.9 moves transport above the editor, adds adjustable lanes, save feedback, track and waveform colors, floating FX editors, curved pan, mixer strips and a searchable preset library. It retains the project and preset formats, native audio engine, DSP, synchronization and WAV mixdown. Appearance metadata is local to the installation. The window uses a translucent dim layer to avoid continuous blur. Live spectrum, automation and extra export modes remain deferred.

Review found hidden mix toggles on the cover display and offscreen parameter values on the landscape compressor. The revised screenshots show both. The preview suite uses simulated devices and fixture data. Host audio checks exercise effects, engine, sampler and tuning with synthetic signals. Fold6 installation, audio continuity, update preservation, touch ergonomics and DeX performance still require physical testing.

The debug and release builds, model and UI tests, screenshot suite, navigation and color persistence regression, and native sanity checks passed. [Signed APK workflow](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49106810135) verified com.anthonyalves.nosstudio version 0.9.0 (9) with the pinned production certificate. The separate build check uses a disposable test key. Only install the [Studio-signed artifact](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49106810135/artifacts/16673850046).

- Signing certificate SHA-256 `f8eadc2b71fe69a4c2935a4654e0b348a2ef7f53e6528345b9fb67a122f62564`
- Studio.apk SHA-256 `ae60e68aaf3df4c397e42d8dfadacea88a974a51327159759ee492ee0b0f9de7`

## 0.8.0 stable (8)

Owner-reported Galaxy Z Fold6 acceptance passed 14/14, including installation, retained projects, pitch correction, EQ, de-essing, saturation, compressor meter, WAV export and render performance. Vocal Tune scored 9/10 subjectively relative to BandLab. Objective accuracy on recorded vocals remains unverified. [Stable tag](https://github.com/anthonyalves18-sys/N-Sstudio/tree/v0.8.0) preserves 1fb738d from [the signed build](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49058255269). Recovery after upgrade requires a same-signer rebuild with a higher version code. Never uninstall to roll back.

See the [DSP review, sources, timing and test results](docs/dsp-0.8.md). The recording path and version 1 song and preset formats remain in place. Vocal Tune is an experimental offline first slot. The seven-band parametric EQ, de-esser and saturation are stereo LADSPA effects. The compressor reports gain reduction. Use the existing chain library, undo, bypass, wet mix and WAV export.

### Fold6 regression checklist

1. Back up 0.7 projects and install as an update. Stop if the installer asks to remove the app. Open an old project and saved preset, then work on a duplicate.
2. Try an isolated low vocal, breaths, S sounds, vibrato, slides and fast notes. Compare bypass, gentle tuning, hard tuning and formant compensation. Wait for the note display. Check note targets, timing against a click, seek, loops, splits and the end of an exported song.
3. Drag each EQ band, type exact values, change types and bypass bands. Verify meter movement and release, sibilance reduction and drive at matched loudness.
4. Save a mixed chain, paste, undo, reload and export. Fold and unfold, record a punch-in during normal playback and check raw recordings. Watch storage, warmth, glitches and time to finish a long render.

## 0.7.0 stable (7)

The owner confirmed 14 of 14 physical acceptance tests passed on Samsung Galaxy Z Fold6 with zero failures, including the final two outstanding checks. [Stable source tag](https://github.com/anthonyalves18-sys/N-Sstudio/tree/v0.7.0) points at e320b76. [Signed build](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49055143560) artifacts can expire. Android blocks normal downgrades. For recovery rebuild the tag with the same signer and a version code above the installed build. Restore copies of pre-upgrade projects, never uninstall to downgrade.

Studio installs separately as `com.anthonyalves.nosstudio` and uses Documents/NôS Studio. There is no automatic import or deletion of PAW projects. Leave PAW installed. Use the signed Studio build for real sessions. Debug builds use a different package but share the Studio document folder.

- Tap an FX number to enter a value. Apply makes one edit. Reset restores the default. Use Presets for named cross-project chains, or Copy FX and Paste FX within a session. Presets live in app-private storage and are lost on uninstall or clearing app data.
- Tap the track name to toggle selection. The arrow opens track controls. Tap a selected clip again to return to the track, or tap unused timeline space to clear both. Ruler seeking and the explicit close control remain available.
- Use the share button to name and export the entire mix. It stages a private WAV and publishes a new MediaStore entry in Music/NôS Studio. Allow room for two WAV copies. Sharing can be dismissed after saving. Other destinations, stems and compressed formats are still planned.
- The [FX checks](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49053639461) passed including controller undo and copy tests. All three host sanity suites passed again after the export and selection changes. The branch workflow compiles both variants, runs model and UI unit tests and checks signing with a disposable key. It excludes the snapshot recording suite.
- For each new candidate, test on a phone with a disposable song. Compare selected and unselected whole-song exports, verify duplicate filenames preserve both mixes, check My Files under Audio and test failed writes on low storage. Check both screens, track names and controls, beat placement, clip drag and trim, undo and FX persistence after reopening. Repeat the owner baseline below.

### Release procedure

Generate a private RSA key once using a trusted local copy of tools/StudioKey.html. Back up its value offline in encrypted storage and place it only in the GitHub Actions secret STUDIO_KEY. Do not put it in commits, logs or issue comments. Restrict repository write access to trusted maintainers. Review the workflow and commit before dispatch.

On studio-signing, manually dispatch android-apk.yml on that branch to invoke the signed workflow. On main after integration, use studio.yml directly. Archive the verified public certificate SHA-256 and APK checksum from the first successful run. The release workflow pins the original public signer SHA-256 from the verified 0.7.0 build log. Update the manifest version assertion together with Gradle. Preserve the certificate generation fields and increment versionCode for each update.

## Baseline decisions and roadmap

Keep the PAW recording path intact. Resolve update continuity first. Batch exact FX entry and reusable chains into one Android release. Include shared full-song WAV export if storage tests pass. Keep gesture changes independently reviewable. Start pitch feasibility work separately so it cannot destabilize recording or delay the FX release.

Design for offline vocal production over imported instrumentals on both Fold6 displays. Preserve original takes and editable sessions. Use standard engineering units, accessible touch targets and local processing without subscriptions, generative singing or voice replacement.

## Evidence and reproduction

- [GitHub Actions run 49043768741](https://github.com/anthonyalves18-sys/N-Sstudio/actions/runs/49043768741) succeeded at the reviewed commit. The android-apk.yml workflow runs manually or on main pushes with Ubuntu, Temurin 21, Android setup v4, SDK 36, CMake 3.31.5 and NDK 28.2.13676358. It runs `bash ./gradlew --no-daemon assembleDebug` and retains the debug APK for 14 days. It runs no explicit test task.
- Gradle wrapper 9.6.1, Android Gradle plugin 9.3.1, Compose compiler plugin 2.4.10, Java target 17, Compose BOM 2026.06.01, Material 3, Activity Compose 1.13.0, Core KTX 1.17.0 and Oboe 1.10.0 via Prefab. The app targets and compiles against API 36, minimum 31, arm64-v8a only. Version 0.6.0 (6), application ID org.paw.app. These are source settings. The installed APK's exact revision and certificate remain unknown.
- Ran the g++ C++17 commands at the top of tools/effects_sanity.cpp, engine_sanity.cpp and sampler_sanity.cpp. All exited zero. Effects logged 129 passes and engine logged 73. Sampler reported all checks passed. These exercise host DSP, WAV, timeline, peaks, sampling and offline rendering. They cannot establish Android latency or vocal quality.
- No Android SDK configured here. No fresh APK, JVM suite or device run in this review. Add a separate CI check for the host commands and `bash ./gradlew testDebugUnitTest`. Existing tests cover controller edits, song timing, patterns, imports and wave lines. Roborazzi records snapshots on test runs, so review image differences explicitly.
- **Owner-reported Fold6 passes** include baseline installation, instrumental import, vocal and punch-in recording, split/trim, undo/redo, multiple vocal tracks without noticeable stutter, audible FX changes, playback bypass, stacking and reordering, FX persistence after reopen, processed WAV export and folding/unfolding without project loss. Repeat on a copied session.

## Protect installed projects before distribution

1. Keep the existing build workflow for compilation. A fresh hosted runner can generate a different debug key each time. No key restoration or key archive is evident. app/build.gradle.kts reads untracked root keystore.properties for release and silently falls back to debug signing. Merely switching to assembleRelease is unsafe.
2. Keep the installed app and original APK. Compare SHA-256 signer fingerprints using Android SDK `apksigner verify --print-certs` in a trusted private check against the exact installed build or its original APK and the candidate. Check application ID and installed version code too. A matching filename proves nothing. Look for the original private keystore in authorized backups. The APK contains no recoverable private signing key.
3. If the signer is secure and available, retain it for org.paw.app and increment versionCode above the installed value. If unavailable, a new key cannot provide an ordinary in-place update. **Do not uninstall or clear data.** Propose a separately identified, persistently signed build installed alongside PAW, with a distinct project root and explicit copy/import. Changing ID alone still exposes the shared PAW directory. Never let both apps write the same project. Obtain owner agreement before choosing this route.
4. ProjectStore uses Documents/PAW with .nomedia and also lists legacy app-specific external projects. Back up entire folders including project.json, its backup when present, audio and sample assets. Verify relative references, file hashes, clip offsets, FX and playback from a restored copy. My Files may not reach legacy storage. If so, provide an accessible backup path from the existing app where possible and leave inaccessible sessions installed. A rendered WAV cannot restore a session.
5. For future distribution use a separate manually approved protected GitHub environment and trusted reviewed ref. Generate a long-lived private key once in a trusted environment, keep an encrypted independent recovery copy and verify recovery. Provision keystore and passwords as protected secrets, materialize temporary files only during signing, clean up even on failure and never log or upload them. Reject missing credentials and unexpected fingerprints. Pin actions, restrict permissions and exclude untrusted PRs. Publish only verified APK, checksum and version details. Test an upgrade over a previous signed fixture with saved edits before phone distribution. Keep each known-good build and source revision. Android normally rejects downgrades, so ship fixes with higher codes.

## Next release work packages

Each package gets small reviewable commits and automated checks. Deliver one tested candidate through Actions for phone download.

### 1. P0 exact FX controls

InspectorFx.kt already maps logarithmic sliders and parses units from port names. Its formatter rounds most values to one decimal or whole numbers above 100 in magnitude. EffectCatalog.kt exposes ranges, defaults, integer, toggle and log flags. Inventory actual built-in ports before assigning precision. Existing effects cover three-band EQ, compressor, gate, high/low-pass filtering, reverb, delay, chorus and limiter.

- Keep sliders and reset. Tap a value to edit in physical units including dB, Hz, ms, Q and percent where applicable. Use a signed decimal keyboard with an accessible minus control. Handle local decimal separators, reject ambiguous input, nonfinite values, range errors and fractional integers. Keep switches for toggles. Display valid bounds and inline errors. Convert mix percent to 0–1 once. Preserve untouched float precision.
- Bind the editor to the original target and discard stale edits after chain changes. On a changed valid confirmation create exactly one undo step. SongController.setEffectValue does not push undo. Reuse beginGesture as appropriate and setEffectState's own undo for mix. Cancel and identical input do nothing. Follow existing save and JNI paths. EffectHost.cpp publishes atomic targets and smooths controls. Avoid syncChain for value edits.
- Test boundaries, negative fractional gain, small time values, log frequency, integer and percent round trips, invalid input, cancel, undo/redo, reload, live changes and rendered output. Check keyboard visibility and fold transitions during editing.

### 2. P0 chain library

Song.kt writes version 1 JSON. Effect already stores pluginId, ordered float values, bypass and mix. Reuse its serialization semantics in a separately versioned, app-wide, atomically written preset library. Leave project format unchanged. Use stable preset IDs, custom names, collision handling and explicit overwrite/delete confirmation.

- Save, load across projects, duplicate, rename, overwrite, delete and copy/paste between tracks. Snapshot values independently. A project keeps its own chain even after preset deletion. Preserve duplicate plugins and order. Include master coverage.
- Validate all IDs, port counts, ranges and types before replacement. Positional ports make reordering dangerous. Freeze existing IDs and port meaning. Report incompatible or unavailable plugins without partial application or loss. Keep the previous chain on build failure. Apply once with one undo snapshot and one structural sync. Keep disk access and chain construction off the audio callback.
- Test old project fixtures, repeated plugins, bypass, fractional mix, malformed files, interrupted writes, missing plugins, cross-project isolation, undo and reopen. Compare rendered samples before and after round trip with documented tolerance.

### 3. P1 finished WAV delivery

SongController.exportMixdown already sends sampler hits, all tracks and master to a separate native render regardless of selection. Verify menu access in every selection state. Capture one consistent song snapshot and preserve mute/solo routing. Mixdown.cpp adds only one second of tail, so test long delay and reverb decays before revising end detection.

- Retain the path-based WAV renderer. Stage privately, then copy on an IO worker to MediaStore.Audio with audio/wav, DISPLAY_NAME, RELATIVE_PATH Music/NôS Studio and IS_PENDING. Publish only after successful close. Clean up pending rows and temporary files on error or cancellation. Budget space for both copies. Store a content URI for opening and sharing. Leave old mixdowns and raw audio untouched.
- Offer a custom safe filename, collision handling and optional system Create Document destination. Verify Samsung My Files → Audio for the default path, including after restart. Test insufficient space, canceled picker, duplicate names, no selection, track and clip selection, beats, master FX and WAV integrity.
- Follow with explicit individual track, aligned all-stem, dry vocal and processed vocal options. Define dry as edited timing without processing. Specify fader, send and master behavior before coding. Nonlinear master processing prevents guaranteed stem summation. Evaluate MP3 and FLAC encoders and licenses later.

### 4. P1 selection follow-up

Timeline.kt already clears selectedClip on some unconsumed taps but assigns the hit again and calls onSelectTrack for clip lanes. TracksView.kt sets selectedTrack. Audit editing targets separately from visual focus. Toggle track and clip taps independently, clear on unused empty space, retain X and distinguish the two states. Change only completed taps. Test seek, drag, trim, loop handles, pinch, pan, record, punch-in, beat programming and inspector visibility on both displays.

## DSP roadmap and license review

PAW declares GPL-3.0. Retain authorship and license notices, mark changes and provide corresponding source and build instructions for distributed binaries under applicable GPL terms. Audit vendored headers, Oboe notices, optional FFT backends and transitive code at pinned revisions before integration. No new library selected or bundled.

### P0 offline tuning feasibility, then production

Compare [aubio](https://github.com/aubio/aubio) (GPL-3.0-or-later, YIN family) and [sevagh/pitch-detection](https://github.com/sevagh/pitch-detection) (MIT, YIN/MPM, check FFT dependencies). Trial [Signalsmith Stretch](https://github.com/Signalsmith-Audio/signalsmith-stretch) (MIT, explicit input and output latency) against [Rubber Band](https://github.com/breakfastquay/rubberband) (GPL-2.0-or-later with commercial alternative, review build options). Upstream documentation and licenses were reviewed. Android builds, CPU use and listening quality remain untested.

1. Use consented monophonic dry takes and synthetic sweeps. Measure cents error, octave jumps, false voicing, consonants, vibrato, slides, breaths and silence. Analyze confidence and stabilize note decisions with hysteresis. Avoid shifting uncertain or unvoiced segments.
2. Implement key, major/minor/chromatic targets, tolerance in cents, retune in ms, correction strength, humanization and wet/dry. Compare gentle and hard settings at constant duration. Assess formants, sibilants and timing by level-matched listening.
3. Prototype offline first. Measure startup delay and flush, align dry/wet and parallel tracks, and test seeking, loops and clip seams. Consider cached processed playback keyed by source, edits, upstream processing, sample rate and settings. Invalidate stale renders. Never overwrite takes. Ensure export and playback agree before enabling. Live monitoring is deferred.
4. Avoid allocations, locks, file IO or unbounded analysis in the Oboe callback. Benchmark worst-case callback time, underruns, thermal load and memory on Fold6. Do not assume LADSPA provides host latency compensation.

### P0 seven-band parametric EQ

Ship separately before production tuning if the tuning trial needs more time. Add a new built-in ID alongside the legacy EQ. Reuse validated exact controls for per-band enable, type, frequency, gain and Q. Support bell, shelves and high/low-pass with relevant controls. Use stable biquads, Nyquist-aware limits and smooth changes. Verify impulse and swept response against the interactive log-frequency graph, bypass nulls, extreme settings and multiple sample rates. Add spectrum analysis only if a bounded buffer and worker FFT meet performance targets.

## Remaining backlog

- P1 adjustable frequency/threshold de-esser, saturation and distortion, compressor gain reduction meter, vocal doubling and creative FX.
- P2 visible autosave, separate creation and modification timestamps, labels, accessibility, touch targets and NôS Studio branding. Investigate timestamp reports with controlled saves and timezone changes before declaring a bug. Do not infer original creation time from a copied file.
- Defer desktop-inspired redesign, graphical pitch editing, advanced harmonies and offline AI mixing, mastering and vocal coaching.

## Release acceptance

Record commit, APK hash, signer fingerprint, device OS, sample rate, track count and test results. Repeat the owner baseline on restored copies, verify raw files remain unchanged and reopen after process restart. Compare exports with expected routing and check for glitches under load. Block distribution on signer mismatch for an in-place update, data loss, failed restore, recording regression or incorrect render. No audio quality or device claims until measured.
