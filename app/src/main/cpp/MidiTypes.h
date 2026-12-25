#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

// Shared real-time-safe MIDI & instrument types used by both the live audio
// callback (AudioEngine) and offline Mixdown/Freeze/Bounce rendering.

enum MidiEventType : uint8_t {
    kMidiNone = 0,
    kMidiNoteOn = 1,
    kMidiNoteOff = 2,
    kMidiPolyAftertouch = 3,
    kMidiControlChange = 4,
    kMidiChannelPressure = 5,
    kMidiPitchBend = 6,
    kMidiAllNotesOff = 7,
    kMidiPanic = 8,
    kMidiParamSet = 9,
};

enum InstPatchId : int {
    kPatchGlassStrum = 0,
    kPatchGlideGuitar = 1,
    kPatchReverseBloom = 2,
    kPatchWallOfGuitars = 3,
    kPatchVocalHaze = 4,
    kPatchQuietBridge = 5,
    kPatchAnchorBass = 6,
    kPatchRoomKit = 7,
    kPatchCount = 8,
};

enum InstParam : int {
    kInstPatch = 0,
    kInstPickBrightness = 1,   // 0..1 (K1 Shoegaze)
    kInstStrumSpreadMs = 2,    // 0..90 ms (K2 Shoegaze)
    kInstDrive = 3,            // 0..1 (K3 Shoegaze)
    kInstCabTone = 4,          // 0..1 (K4 Shoegaze)
    kInstChorusDepth = 5,      // 0..1 (K5 Shoegaze)
    kInstDelayFeedback = 6,    // 0..0.88 (K6 Shoegaze)
    kInstReverbDecay = 7,      // 0..1 (K7 Shoegaze)
    kInstWashBlend = 8,        // 0..1 clean-to-wash blend (K8 Shoegaze)
    kInstVocalSpace = 9,       // 0..1 mid carving on instrument only
    kInstReverbPreDrive = 10,  // 0=Drive->Reverb, 1=Reverb->Drive
    kInstGuitarVoicing = 11,   // 0=Exact Keyboard, 1=Guitar 6-String, 2=One-Key Chord
    kInstStrumDir = 12,        // 0=Down, 1=Up, 2=Alternating
    kInstMuteAttack = 13,      // 0..1 palm-mute / muted pluck
    kInstBendRangeCents = 14,  // 25..1200 cents (default 50 for glide)
    kInstDelayWet = 15,        // 0..1
    kInstReverbWet = 16,       // 0..1
    kInstChorusWet = 17,       // 0..1
    kInstAttackMs = 18,        // 1..2000 ms
    kInstDecayMs = 19,         // 20..4000 ms
    kInstSustain = 20,         // 0..1
    kInstReleaseMs = 21,       // 15..4000 ms
    kInstReverseMode = 22,     // 0=Zero-Lookahead Swell, 1=Buffered Reverse Bloom
    kInstWallWidth = 23,       // 0..1 dual-articulation stereo width
    kInstSampleRoot = 24,      // 0..127 MIDI note
    kInstSampleReverse = 25,   // 0 or 1
    kInstSampleLoop = 26,      // 0 or 1 crossfaded sustain loop
    kInstQualityMode = 27,     // 0=Low-Latency, 1=High-Quality
    kInstGuitarEngine = 28,    // 0=Sampled Electric Guitar (v0.15.0 default), 1=Legacy Waveguide (v0.14.0 compat)
    kInstAmpBypass = 29,       // 0=Amp+Cab IR active, 1=Dry recorded guitar pickup bypass
    kInstAmbienceBypass = 30,  // 0=Chorus/Delay/Bloom/Galactic active, 1=Ambience bypass
    kInstCabIr = 31,           // 0=Orange PPC212V Dark, 1=4x12 Grit, 2=2x12 Tower, 3=4x12 Shine
    kInstArticulation = 32,    // 0=Picked Sustain, 1=Palm Muted / Staccato, 2=Sustained Chord
    kInstChordShape = 33,      // 0=Auto, 1=Sus2, 2=Maj9, 3=Min9, 4=Power5th, 5=Sus4
    kInstChordInversion = 34,  // 0=Root, 1=1st Inv, 2=2nd Inv
    kInstLevelMatch = 35,      // 0=Off, 1=Loudness-matched bypass/audition compensation
    kInstParamCount = 36,
};

struct MidiEvent {
    int64_t frame = 0;        // Timeline frame (scheduled) or burst offset / timestamp
    int32_t trackId = -1;     // Target instrument track id, or -1 for global/panic
    uint8_t type = kMidiNone;
    uint8_t channel = 0;      // 0..15
    uint8_t data1 = 0;        // note / CC / param index
    uint8_t data2 = 0;        // raw 0..127
    float value = 0.0f;       // normalized velocity/CC/pressure, -1..1 bend, or exact param value
};

// Fixed-capacity lock-free single-producer / single-consumer ring queue for live
// MIDI injection into the audio callback, with a dedicated protected note-off
// / panic lane so even an extreme CC flood can never drop a Note-Off or Panic.
class LiveMidiQueue {
public:
    static constexpr size_t kMainCap = 2048;   // power of two
    static constexpr size_t kSafeCap = 512;    // power of two (NoteOff/AllNotesOff/Panic)

    bool push(const MidiEvent& ev) {
        const bool critical = (ev.type == kMidiNoteOff || ev.type == kMidiAllNotesOff ||
                               ev.type == kMidiPanic);
        if (critical) {
            if (pushRing(mSafe, kSafeCap, mSafeWrite, mSafeRead, ev)) return true;
        }
        if (pushRing(mMain, kMainCap, mMainWrite, mMainRead, ev)) return true;
        mDropped.fetch_add(1, std::memory_order_relaxed);
        if (critical) {
            // Emergency fallback flag guarantees stuck notes always clear on overflow.
            mOverflowAllNotesOff.store(true, std::memory_order_release);
        }
        return false;
    }

    bool pop(MidiEvent& out) {
        if (popRing(mSafe, kSafeCap, mSafeWrite, mSafeRead, out)) return true;
        return popRing(mMain, kMainCap, mMainWrite, mMainRead, out);
    }

    bool consumeOverflowReset() {
        return mOverflowAllNotesOff.exchange(false, std::memory_order_acq_rel);
    }

    uint64_t droppedCount() const { return mDropped.load(std::memory_order_relaxed); }

    void clear() {
        mMainRead.store(mMainWrite.load(std::memory_order_acquire), std::memory_order_release);
        mSafeRead.store(mSafeWrite.load(std::memory_order_acquire), std::memory_order_release);
        mOverflowAllNotesOff.store(false, std::memory_order_release);
    }

private:
    template <size_t Cap>
    static bool pushRing(std::array<MidiEvent, Cap>& buf, size_t cap,
                         std::atomic<size_t>& wr, std::atomic<size_t>& rd,
                         const MidiEvent& ev) {
        const size_t w = wr.load(std::memory_order_relaxed);
        const size_t next = (w + 1) & (cap - 1);
        if (next == rd.load(std::memory_order_acquire)) return false;
        buf[w] = ev;
        wr.store(next, std::memory_order_release);
        return true;
    }

    template <size_t Cap>
    static bool popRing(std::array<MidiEvent, Cap>& buf, size_t cap,
                        std::atomic<size_t>& wr, std::atomic<size_t>& rd,
                        MidiEvent& out) {
        const size_t r = rd.load(std::memory_order_relaxed);
        if (r == wr.load(std::memory_order_acquire)) return false;
        out = buf[r];
        rd.store((r + 1) & (cap - 1), std::memory_order_release);
        return true;
    }

    std::array<MidiEvent, kMainCap> mMain{};
    std::array<MidiEvent, kSafeCap> mSafe{};
    std::atomic<size_t> mMainWrite{0};
    std::atomic<size_t> mMainRead{0};
    std::atomic<size_t> mSafeWrite{0};
    std::atomic<size_t> mSafeRead{0};
    std::atomic<uint64_t> mDropped{0};
    std::atomic<bool> mOverflowAllNotesOff{false};
};

// Preloaded stereo sample buffer for chromatic sampler or user pad slot.
struct InstrumentSampleSlot {
    std::vector<float> stereo;  // interleaved stereo float
    int64_t frames = 0;
    int sampleRate = 0;
    int rootNote = 60;
    int low = 0, high = 127, minVelocity = 1, maxVelocity = 127;
    int fadeFrames = 64, crossfade = 1536;
    float pan = 0;
    bool mapped = false;
    float fineTuneCents = 0.0f;
    float gain = 1.0f;
    bool reverse = false;
    bool loop = false;
    bool gated = false;         // false = one-shot, true = gated
    int chokeGroup = 0;         // 0 = none, 1 = hi-hat choke, etc.
};

struct InstrumentSampleSet {
    std::array<InstrumentSampleSlot, 32> zones{};
    int zoneCount = 0;
    InstrumentSampleSlot chromatic;                 // Vocal Haze / chromatic sampler source
    std::array<InstrumentSampleSlot, 16> pads{};    // Bank A (0..7) + Bank B (8..15)
};

// Immutable sorted scheduled MIDI event list for one instrument track.
struct MidiSequence {
    std::vector<MidiEvent> events;  // sorted by frame (stable)
    int64_t endFrame = 0;
};

struct InstrumentPatchParams {
    std::array<float, kInstParamCount> v{};
    uint32_t seed = 0x5EED140u;

    static InstrumentPatchParams forPatch(int patchId) {
        InstrumentPatchParams p;
        p.v.fill(0.0f);
        p.v[kInstPatch] = static_cast<float>(std::clamp(patchId, 0, kPatchCount - 1));
        p.v[kInstPickBrightness] = 0.65f;
        p.v[kInstStrumSpreadMs] = 18.0f;
        p.v[kInstDrive] = 0.15f;
        p.v[kInstCabTone] = 0.68f;
        p.v[kInstChorusDepth] = 0.35f;
        p.v[kInstDelayFeedback] = 0.32f;
        p.v[kInstReverbDecay] = 0.55f;
        p.v[kInstWashBlend] = 0.25f;
        p.v[kInstVocalSpace] = 0.35f;
        p.v[kInstReverbPreDrive] = 0.0f;
        p.v[kInstGuitarVoicing] = 1.0f;
        p.v[kInstStrumDir] = 2.0f;
        p.v[kInstMuteAttack] = 0.0f;
        p.v[kInstBendRangeCents] = 50.0f;
        p.v[kInstDelayWet] = 0.24f;
        p.v[kInstReverbWet] = 0.28f;
        p.v[kInstChorusWet] = 0.30f;
        p.v[kInstAttackMs] = 3.0f;
        p.v[kInstDecayMs] = 650.0f;
        p.v[kInstSustain] = 0.55f;
        p.v[kInstReleaseMs] = 260.0f;
        p.v[kInstReverseMode] = 0.0f;
        p.v[kInstWallWidth] = 0.45f;
        p.v[kInstSampleRoot] = 60.0f;
        p.v[kInstSampleReverse] = 0.0f;
        p.v[kInstSampleLoop] = 1.0f;
        p.v[kInstQualityMode] = 1.0f;
        p.v[kInstGuitarEngine] = 0.0f;  // 0 = Sampled Electric Guitar default
        p.v[kInstAmpBypass] = 0.0f;
        p.v[kInstAmbienceBypass] = 0.0f;
        p.v[kInstCabIr] = 0.0f;
        p.v[kInstArticulation] = 0.0f;
        p.v[kInstChordShape] = 0.0f;
        p.v[kInstChordInversion] = 0.0f;
        p.v[kInstLevelMatch] = 0.0f;

        switch (patchId) {
            case kPatchGlassStrum:
                // Dark clean electric guitar (Shinyguitar Pickup + Orange PPC212V Dark Matter IR)
                p.v[kInstPickBrightness] = 0.62f;
                p.v[kInstStrumSpreadMs] = 18.0f;
                p.v[kInstDrive] = 0.10f;
                p.v[kInstCabTone] = 0.64f;
                p.v[kInstCabIr] = 0.0f;          // Orange PPC212V Dark Matter
                p.v[kInstChorusDepth] = 0.24f;
                p.v[kInstChorusWet] = 0.20f;
                p.v[kInstDelayFeedback] = 0.16f;
                p.v[kInstDelayWet] = 0.06f;
                p.v[kInstReverbDecay] = 0.34f;
                p.v[kInstReverbWet] = 0.22f;
                p.v[kInstWashBlend] = 0.16f;
                p.v[kInstReverbPreDrive] = 0.0f;
                p.v[kInstVocalSpace] = 0.25f;
                p.v[kInstBendRangeCents] = 50.0f;
                p.v[kInstReleaseMs] = 320.0f;
                break;
            case kPatchGlideGuitar:
                // Warm hanging chord, gentle pitch-wheel glide, mod wheel opens filtered Galactic wash
                p.v[kInstPickBrightness] = 0.56f;
                p.v[kInstStrumSpreadMs] = 24.0f;
                p.v[kInstDrive] = 0.32f;
                p.v[kInstCabTone] = 0.58f;
                p.v[kInstCabIr] = 0.0f;          // Orange PPC212V Dark Matter
                p.v[kInstChorusDepth] = 0.28f;
                p.v[kInstChorusWet] = 0.24f;
                p.v[kInstDelayFeedback] = 0.22f;
                p.v[kInstDelayWet] = 0.08f;
                p.v[kInstReverbDecay] = 0.58f;
                p.v[kInstReverbWet] = 0.34f;
                p.v[kInstWashBlend] = 0.32f;
                p.v[kInstReverbPreDrive] = 0.35f; // smooth continuous pre/post blend
                p.v[kInstVocalSpace] = 0.32f;
                p.v[kInstBendRangeCents] = 100.0f;
                p.v[kInstReleaseMs] = 520.0f;
                break;
            case kPatchReverseBloom:
                // Smooth rising bloom behind clear dry onset; zero-lookahead default (buffered 180ms optional)
                p.v[kInstPickBrightness] = 0.54f;
                p.v[kInstStrumSpreadMs] = 26.0f;
                p.v[kInstDrive] = 0.36f;
                p.v[kInstCabTone] = 0.52f;
                p.v[kInstCabIr] = 1.0f;          // 4x12 Grit
                p.v[kInstChorusDepth] = 0.22f;
                p.v[kInstChorusWet] = 0.20f;
                p.v[kInstDelayFeedback] = 0.24f;
                p.v[kInstDelayWet] = 0.10f;
                p.v[kInstReverbDecay] = 0.72f;
                p.v[kInstReverbWet] = 0.44f;
                p.v[kInstWashBlend] = 0.48f;
                p.v[kInstReverbPreDrive] = 0.50f;
                p.v[kInstReverseMode] = 0.0f;    // Playable zero-lookahead swell by default
                p.v[kInstVocalSpace] = 0.34f;
                p.v[kInstBendRangeCents] = 50.0f;
                p.v[kInstReleaseMs] = 640.0f;
                break;
            case kPatchWallOfGuitars:
                // Heavy, wide alt-rock rhythm: Green Gretsch (L, 4x12 Grit) + Black Hofner (R, 2x12 Tower)
                p.v[kInstPickBrightness] = 0.66f;
                p.v[kInstStrumSpreadMs] = 12.0f;
                p.v[kInstDrive] = 0.66f;
                p.v[kInstCabTone] = 0.56f;
                p.v[kInstCabIr] = 1.0f;          // Left: 4x12 Grit, Right: 2x12 Tower
                p.v[kInstChorusDepth] = 0.12f;
                p.v[kInstChorusWet] = 0.10f;
                p.v[kInstDelayFeedback] = 0.14f;
                p.v[kInstDelayWet] = 0.04f;
                p.v[kInstReverbDecay] = 0.38f;
                p.v[kInstReverbWet] = 0.18f;
                p.v[kInstWashBlend] = 0.24f;
                p.v[kInstReverbPreDrive] = 0.20f;
                p.v[kInstWallWidth] = 0.85f;
                p.v[kInstVocalSpace] = 0.42f;    // Leaves room for vocals and bass
                p.v[kInstBendRangeCents] = 50.0f;
                p.v[kInstReleaseMs] = 240.0f;
                break;
            case kPatchVocalHaze:
                p.v[kInstPickBrightness] = 0.52f;
                p.v[kInstStrumSpreadMs] = 0.0f;
                p.v[kInstGuitarVoicing] = 0.0f;
                p.v[kInstDrive] = 0.22f;
                p.v[kInstCabTone] = 0.50f;
                p.v[kInstChorusDepth] = 0.58f;
                p.v[kInstChorusWet] = 0.48f;
                p.v[kInstDelayFeedback] = 0.52f;
                p.v[kInstDelayWet] = 0.36f;
                p.v[kInstReverbDecay] = 0.84f;
                p.v[kInstReverbWet] = 0.60f;
                p.v[kInstWashBlend] = 0.55f;
                p.v[kInstReverbPreDrive] = 0.0f;
                p.v[kInstAttackMs] = 160.0f;
                p.v[kInstReleaseMs] = 950.0f;
                p.v[kInstSampleLoop] = 1.0f;
                p.v[kInstBendRangeCents] = 100.0f;
                break;
            case kPatchQuietBridge:
                p.v[kInstPickBrightness] = 0.46f;
                p.v[kInstStrumSpreadMs] = 0.0f;
                p.v[kInstGuitarVoicing] = 0.0f;
                p.v[kInstDrive] = 0.04f;
                p.v[kInstCabTone] = 0.64f;
                p.v[kInstChorusDepth] = 0.36f;
                p.v[kInstChorusWet] = 0.32f;
                p.v[kInstDelayFeedback] = 0.24f;
                p.v[kInstDelayWet] = 0.16f;
                p.v[kInstReverbDecay] = 0.62f;
                p.v[kInstReverbWet] = 0.34f;
                p.v[kInstWashBlend] = 0.26f;
                p.v[kInstVocalSpace] = 0.65f;
                p.v[kInstAttackMs] = 14.0f;
                p.v[kInstReleaseMs] = 520.0f;
                p.v[kInstBendRangeCents] = 200.0f;
                break;
            case kPatchAnchorBass:
                p.v[kInstPickBrightness] = 0.44f;
                p.v[kInstStrumSpreadMs] = 0.0f;
                p.v[kInstGuitarVoicing] = 0.0f;
                p.v[kInstDrive] = 0.24f;
                p.v[kInstCabTone] = 0.38f;
                p.v[kInstChorusDepth] = 0.14f;
                p.v[kInstChorusWet] = 0.10f;
                p.v[kInstDelayFeedback] = 0.0f;
                p.v[kInstDelayWet] = 0.0f;
                p.v[kInstReverbDecay] = 0.20f;
                p.v[kInstReverbWet] = 0.08f;
                p.v[kInstWashBlend] = 0.10f;
                p.v[kInstVocalSpace] = 0.20f;
                p.v[kInstReleaseMs] = 160.0f;
                p.v[kInstBendRangeCents] = 200.0f;
                break;
            case kPatchRoomKit:
                p.v[kInstPickBrightness] = 0.65f;
                p.v[kInstStrumSpreadMs] = 0.0f;
                p.v[kInstGuitarVoicing] = 0.0f;
                p.v[kInstDrive] = 0.18f;
                p.v[kInstCabTone] = 0.80f;
                p.v[kInstChorusDepth] = 0.0f;
                p.v[kInstChorusWet] = 0.0f;
                p.v[kInstDelayFeedback] = 0.0f;
                p.v[kInstDelayWet] = 0.0f;
                p.v[kInstReverbDecay] = 0.36f;
                p.v[kInstReverbWet] = 0.24f;
                p.v[kInstWashBlend] = 0.18f;
                p.v[kInstVocalSpace] = 0.25f;
                p.v[kInstBendRangeCents] = 200.0f;
                break;
            default:
                break;
        }
        return p;
    }
};
