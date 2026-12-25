#include "ShoegazeSynth.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace {

constexpr float kPi = 3.14159265358979323846f;
constexpr float kTwoPi = 6.28318530717958647692f;

inline float midiToFreq(float note) {
    return 440.0f * std::pow(2.0f, (note - 69.0f) / 12.0f);
}

inline float clampFinite(float x, float lo, float hi) {
    if (!std::isfinite(x)) return 0.0f;
    return std::clamp(x, lo, hi);
}

// Asymmetric warm guitar fuzz / overdrive with gentle 2x oversampled option.
inline float shapeFuzz(float x, float drive) {
    const float g = 1.0f + drive * 18.0f;
    const float driven = x * g;
    // Slight asymmetry gives even harmonics like a pedal/tube stage.
    const float biased = driven + 0.14f * drive;
    const float sat = std::tanh(biased) - std::tanh(0.14f * drive);
    // Loudness compensation so sweeping Drive/Mod stays controlled.
    const float comp = 1.0f / (1.0f + drive * 1.45f);
    return sat * comp * 1.35f;
}

// Standard 6-string guitar open string MIDI pitches: E2(40), A2(45), D3(50), G3(55), B3(59), E4(64).
constexpr int kOpenStrings[6] = {40, 45, 50, 55, 59, 64};

// Shoegaze one-key voicing intervals (sus2 / add9 / maj7 open chords).
constexpr int kShoegazeChordOffsets[4][4] = {
    {0, 7, 12, 14},  // sus2 / add9
    {0, 7, 11, 14},  // maj9 open
    {0, 5, 7, 12},   // sus4 wall
    {0, 7, 12, 19},  // 5th power/octave
};

constexpr int kCombDelays48k[4] = {1687, 1933, 2179, 2411};
constexpr int kCombSpreadR[4] = {41, 53, 67, 79};
constexpr int kAp1Len48k = 347;
constexpr int kAp2Len48k = 191;

}  // namespace

float ShoegazeSynth::nextRandSigned(uint32_t& s) {
    s = s * 1664525u + 1013904223u;
    const int32_t v = static_cast<int32_t>(s >> 8);
    return static_cast<float>(v) * (1.0f / 8388608.0f) - 1.0f;
}

ShoegazeSynth::ShoegazeSynth() {
    setParams(InstrumentPatchParams::forPatch(kPatchGlassStrum));
    prepare(48000, 120.0f);
}

void ShoegazeSynth::prepare(int sampleRate, float bpm) {
    mSampleRate = std::clamp(sampleRate, 8000, 192000);
    mInvRate = 1.0f / static_cast<float>(mSampleRate);
    setTempo(bpm);
    panic();
}

void ShoegazeSynth::setTempo(float bpm) {
    mBpm = std::clamp(bpm, 30.0f, 300.0f);
}

void ShoegazeSynth::setParams(const InstrumentPatchParams& p) {
    for (int i = 0; i < kInstParamCount; ++i) {
        mParams[i].store(p.v[i], std::memory_order_relaxed);
    }
    mSeed.store(p.seed, std::memory_order_relaxed);
    mStrumRng = p.seed;
}

void ShoegazeSynth::setParam(int index, float value) {
    if (index < 0 || index >= kInstParamCount || !std::isfinite(value)) return;
    if (index == kInstDelayFeedback) value = std::clamp(value, 0.0f, 0.88f);
    mParams[index].store(value, std::memory_order_relaxed);
}

float ShoegazeSynth::getParam(int index) const {
    if (index < 0 || index >= kInstParamCount) return 0.0f;
    return mParams[index].load(std::memory_order_relaxed);
}

void ShoegazeSynth::setSampleSet(const InstrumentSampleSet* samples) {
    mSamples.store(samples, std::memory_order_release);
}

int ShoegazeSynth::latencyFrames() const {
    const int patch = static_cast<int>(std::lround(getParam(kInstPatch)));
    const bool reverseBloom = (patch == kPatchReverseBloom) && (getParam(kInstReverseMode) >= 0.5f);
    if (!reverseBloom) return 0;
    return static_cast<int>(std::lround(0.180 * mSampleRate));
}

int ShoegazeSynth::activeVoiceCount() const {
    int c = 0;
    for (const auto& v : mVoices) {
        if (v.active) ++c;
    }
    return c;
}

void ShoegazeSynth::resetFxBuffers() {
    mWallDelayL.fill(0.0f);
    mWallDelayR.fill(0.0f);
    mWallWrite = 0;
    mRevGrainL.fill(0.0f);
    mRevGrainR.fill(0.0f);
    mRevGrainWrite = 0;
    mSwellEnv = 0.0f;
    mChorusL.fill(0.0f);
    mChorusR.fill(0.0f);
    mChorusWrite = 0;
    mChorusPhase = 0.0f;
    mDelayL.fill(0.0f);
    mDelayR.fill(0.0f);
    mDelayWrite = 0;
    mDelayLpL = 0.0f;
    mDelayLpR = 0.0f;
    for (int i = 0; i < kCombCount; ++i) {
        mCombL[i].fill(0.0f);
        mCombR[i].fill(0.0f);
        mCombIdxL[i] = 0;
        mCombIdxR[i] = 0;
        mCombLpL[i] = 0.0f;
        mCombLpR[i] = 0.0f;
    }
    mAp1L.fill(0.0f);
    mAp1R.fill(0.0f);
    mAp2L.fill(0.0f);
    mAp2R.fill(0.0f);
    mAp1Idx = 0;
    mAp2Idx = 0;
    mCabL1 = mCabL2 = mCabR1 = mCabR2 = 0.0f;
    mVocalHpL = mVocalHpR = 0.0f;
    mVocalBpL1 = mVocalBpL2 = mVocalBpR1 = mVocalBpR2 = 0.0f;
    mDriveDcX1L = mDriveDcY1L = mDriveDcX1R = mDriveDcY1R = 0.0f;
    mWetRms = 0.1f;
    mDryRms = 0.1f;
}

void ShoegazeSynth::allNotesOff() {
    mSustainDown = false;
    for (auto& v : mVoices) {
        if (v.active) {
            v.released = true;
            v.sustained = false;
            v.envStage = 3.0f;
        }
    }
}

void ShoegazeSynth::panic() {
    mSustainDown = false;
    mPitchBendTarget = 0.0f;
    mPitchBendSmooth = 0.0f;
    mModWheelTarget = 0.0f;
    mModWheelSmooth = 0.0f;
    mChanPressure = 0.0f;
    for (auto& v : mVoices) {
        v.active = false;
        v.released = true;
        v.sustained = false;
        v.env = 0.0f;
    }
    resetFxBuffers();
    mLastPeak = 0.0f;
    mLastSeqPos = -1;
}

void ShoegazeSynth::handleEvent(const MidiEvent& ev) {
    switch (ev.type) {
        case kMidiNoteOn: {
            const float vel = ev.value > 0.0f ? std::clamp(ev.value, 0.01f, 1.0f)
                                              : (ev.data2 > 0 ? ev.data2 / 127.0f : 0.0f);
            if (vel <= 0.0f) {
                triggerNoteOff(ev.channel, ev.data1);
            } else {
                triggerNoteOn(ev.channel, ev.data1, vel);
            }
            break;
        }
        case kMidiNoteOff:
            triggerNoteOff(ev.channel, ev.data1);
            break;
        case kMidiPitchBend:
            mPitchBendTarget = std::clamp(ev.value, -1.0f, 1.0f);
            break;
        case kMidiControlChange: {
            const float norm = (ev.value >= 0.0f && ev.value <= 1.0f && ev.data2 == 0 && ev.value > 0.0f)
                                       ? ev.value
                                       : std::clamp(ev.data2 / 127.0f, 0.0f, 1.0f);
            if (ev.data1 == 1) {
                // Mod wheel: clean -> swelling distorted wash
                mModWheelTarget = norm;
            } else if (ev.data1 == 64) {
                const bool down = ev.data2 >= 64 || ev.value >= 0.5f;
                if (mSustainDown && !down) {
                    for (auto& v : mVoices) {
                        if (v.active && v.sustained) {
                            v.sustained = false;
                            v.released = true;
                            v.envStage = 3.0f;
                        }
                    }
                }
                mSustainDown = down;
            } else if (ev.data1 == 123 || ev.data1 == 120) {
                allNotesOff();
            }
            break;
        }
        case kMidiChannelPressure:
            mChanPressure = std::clamp(ev.value > 0.0f ? ev.value : ev.data1 / 127.0f, 0.0f, 1.0f);
            break;
        case kMidiPolyAftertouch: {
            const float p = std::clamp(ev.value > 0.0f ? ev.value : ev.data2 / 127.0f, 0.0f, 1.0f);
            for (auto& v : mVoices) {
                if (v.active && v.note == ev.data1) v.polyPressure = p;
            }
            break;
        }
        case kMidiAllNotesOff:
            allNotesOff();
            break;
        case kMidiPanic:
            panic();
            break;
        case kMidiParamSet:
            setParam(ev.data1, ev.value);
            break;
        default:
            break;
    }
}

int ShoegazeSynth::allocateVoice(uint8_t source, uint8_t stringIdx, uint8_t note, bool isGuitar) {
    const int limit = getParam(kInstQualityMode) >= 0.5f ? kMaxVoices : kLowLatencyVoices;

    // Guitar string allocation: avoid duplicate voices on the exact same virtual string.
    if (isGuitar) {
        for (int i = 0; i < limit; ++i) {
            if (mVoices[i].active && mVoices[i].source == kSrcGuitar &&
                mVoices[i].stringIdx == stringIdx) {
                mVoices[i].stealFadeLeft = std::max(1, mSampleRate / 250);  // 4 ms de-click
            }
        }
    }

    // Free slot first.
    for (int i = 0; i < limit; ++i) {
        if (!mVoices[i].active) return i;
    }

    // Steal oldest released voice, else oldest active voice, with de-click.
    int victim = 0;
    uint64_t bestOrder = UINT64_MAX;
    bool foundReleased = false;
    for (int i = 0; i < limit; ++i) {
        const bool rel = mVoices[i].released;
        if (rel && !foundReleased) {
            foundReleased = true;
            bestOrder = mVoices[i].order;
            victim = i;
        } else if (rel == foundReleased && mVoices[i].order < bestOrder) {
            bestOrder = mVoices[i].order;
            victim = i;
        }
    }
    // Note: if stealing an identical note or drum hit, allow clean re-trigger.
    (void)source;
    (void)note;
    return victim;
}

void ShoegazeSynth::initGuitarString(Voice& v, float freq, float velocity, float brightness,
                                     float muteAmt) {
    v.baseFreq = std::clamp(freq, 30.0f, 3500.0f);
    const int len = std::clamp(static_cast<int>(std::lround(mSampleRate / v.baseFreq)),
                               8, kMaxStringLen - 2);
    v.stringBuf.fill(0.0f);
    v.stringLen = len;
    v.stringPos = len % kMaxStringLen;
    v.stringLp = 0.0f;
    v.stringBright = std::clamp(brightness * (0.55f + 0.45f * velocity) * (1.0f - 0.55f * muteAmt),
                                0.08f, 0.96f);

    // Pick-excited burst with pick-position comb notch + gentle lowpass so
    // it sounds like a physical electric guitar string, not raw white noise.
    float prev = 0.0f;
    const float alpha = 0.12f + 0.72f * v.stringBright;
    const int pickComb = std::max(2, len / 5);
    float mean = 0.0f;
    for (int i = 0; i < len; ++i) {
        const float n = nextRandSigned(v.rng);
        prev += alpha * (n - prev);
        v.stringBuf[i] = prev;
        mean += prev;
    }
    mean /= static_cast<float>(len);
    for (int i = 0; i < len; ++i) {
        const float c = v.stringBuf[i] - mean;
        const float comb = i >= pickComb ? (c - 0.42f * v.stringBuf[i - pickComb]) : c;
        // Soft pick attack taper
        const float env = 0.35f + 0.65f * std::sin(kPi * static_cast<float>(i) / len);
        v.stringBuf[i] = comb * env * (0.45f + 0.55f * velocity);
    }
}

void ShoegazeSynth::triggerSingleVoice(uint8_t channel, uint8_t note, float velocity,
                                       uint8_t source, uint8_t stringIdx, int strumDelaySamples,
                                       float panOffset, uint8_t padIdx) {
    const int idx = allocateVoice(source, stringIdx, note, source == kSrcGuitar);
    Voice& v = mVoices[idx];
    const InstrumentSampleSet* sset = mSamples.load(std::memory_order_acquire);

    // Apply choke groups for drum/pad voices (e.g., closed hi-hat chokes open hi-hat).
    uint8_t choke = 0;
    if (source == kSrcDrum && (padIdx == 2 || padIdx == 3)) choke = 1;
    if (source == kSrcUserPad && sset && padIdx < 16) choke = static_cast<uint8_t>(sset->pads[padIdx].chokeGroup);
    if (choke > 0) {
        for (auto& other : mVoices) {
            if (other.active && other.chokeGroup == choke) {
                other.stealFadeLeft = std::max(1, mSampleRate / 200);
                other.released = true;
                other.envStage = 3.0f;
            }
        }
    }

    v.active = true;
    v.released = false;
    v.sustained = false;
    v.source = source;
    v.note = note;
    v.channel = channel;
    v.stringIdx = stringIdx;
    v.padIdx = padIdx;
    v.chokeGroup = choke;
    v.velocity = std::clamp(velocity, 0.02f, 1.0f);
    v.polyPressure = 0.0f;
    v.env = (source == kSrcGuitar || source == kSrcDrum) ? 1.0f : 0.0f;
    v.envStage = (source == kSrcGuitar || source == kSrcDrum) ? 1.0f : 0.0f;
    v.pan = std::clamp(panOffset, -0.85f, 0.85f);
    v.phase = 0.0f;
    v.phase2 = 0.0f;
    v.phase3 = 0.0f;
    v.lpState = 0.0f;
    v.lpState2 = 0.0f;
    v.hpState = 0.0f;
    v.dcX = 0.0f;
    v.dcY = 0.0f;
    v.delayCountdown = std::max(0, strumDelaySamples);
    v.stealFadeLeft = 0;
    v.age = 0;
    v.order = mVoiceOrder++;
    v.rng = mSeed.load(std::memory_order_relaxed) ^ static_cast<uint32_t>(v.order * 2654435761u) ^
            (static_cast<uint32_t>(note) << 16);

    const float bright = getParam(kInstPickBrightness);
    const float muteAmt = getParam(kInstMuteAttack);
    v.baseFreq = midiToFreq(static_cast<float>(note));

    if (source == kSrcGuitar) {
        initGuitarString(v, v.baseFreq, v.velocity, bright, muteAmt);
    } else if (source == kSrcBass) {
        initGuitarString(v, midiToFreq(static_cast<float>(std::clamp<int>(note - 12, 24, 67))),
                         v.velocity, bright * 0.65f, muteAmt * 0.5f);
    } else if (source == kSrcChromaticSample && sset && sset->chromatic.frames > 0) {
        const auto& sl = sset->chromatic;
        const float root = getParam(kInstSampleRoot);
        const float semi = (static_cast<float>(note) - root) + sl.fineTuneCents * 0.01f;
        v.sampleStep = std::pow(2.0, semi / 12.0);
        v.sampleReverse = (getParam(kInstSampleReverse) >= 0.5f) || sl.reverse;
        v.sampleLoop = (getParam(kInstSampleLoop) >= 0.5f) || sl.loop;
        v.sampleGated = true;
        v.samplePos = v.sampleReverse ? std::max(0.0, static_cast<double>(sl.frames - 2)) : 0.0;
    } else if (source == kSrcUserPad && sset && padIdx < 16 && sset->pads[padIdx].frames > 0) {
        const auto& sl = sset->pads[padIdx];
        v.sampleStep = std::pow(2.0, sl.fineTuneCents / 1200.0);
        v.sampleReverse = sl.reverse;
        v.sampleLoop = sl.loop;
        v.sampleGated = sl.gated;
        v.samplePos = v.sampleReverse ? std::max(0.0, static_cast<double>(sl.frames - 2)) : 0.0;
        v.env = 1.0f;
        v.envStage = 1.0f;
    } else if (source == kSrcDrum) {
        v.drumNoiseEnv = 1.0f;
        switch (padIdx) {
            case 0: v.drumPitch = 148.0f; break; // Kick
            case 1: v.drumPitch = 210.0f; break; // Snare
            case 2: v.drumPitch = 520.0f; break; // Closed hat
            case 3: v.drumPitch = 520.0f; break; // Open hat
            case 4: v.drumPitch = 128.0f; break; // Low tom
            case 5: v.drumPitch = 188.0f; break; // High tom
            case 6: v.drumPitch = 390.0f; break; // Crash
            default: v.drumPitch = 460.0f; break; // Ride
        }
    }
}

void ShoegazeSynth::triggerNoteOn(uint8_t channel, uint8_t note, float velocity) {
    const int patch = static_cast<int>(std::lround(getParam(kInstPatch)));
    const InstrumentSampleSet* sset = mSamples.load(std::memory_order_acquire);

    // Channel 10 (index 9) OR Room Kit patch triggers Pad Bank A (36..43) & Bank B (44..51).
    const bool isPadChannel = (channel == 9) || (patch == kPatchRoomKit);
    if (isPadChannel && note >= 36 && note <= 51) {
        const uint8_t padIdx = static_cast<uint8_t>(note - 36);
        // If user bound a custom WAV slice to this pad slot, play it directly!
        if (sset && sset->pads[padIdx].frames > 0) {
            triggerSingleVoice(channel, note, velocity, kSrcUserPad, 0, 0, 0.0f, padIdx);
            return;
        }
        if (padIdx < 8) {
            const float drumPan[8] = {0.0f, -0.08f, -0.32f, -0.30f, -0.22f, 0.22f, -0.45f, 0.42f};
            triggerSingleVoice(channel, note, velocity, kSrcDrum, 0, 0, drumPan[padIdx], padIdx);
        } else {
            // Bank B shoegaze texture pads (8..15)
            const float texPan = (padIdx % 2 == 0) ? -0.28f : 0.28f;
            triggerSingleVoice(channel, note, velocity, kSrcTexturePad, 0, 0, texPan, padIdx);
        }
        return;
    }

    // Standard keyboard patches
    if (patch == kPatchAnchorBass) {
        triggerSingleVoice(channel, note, velocity, kSrcBass, 0, 0, 0.0f);
        return;
    }
    if (patch == kPatchQuietBridge) {
        triggerSingleVoice(channel, note, velocity, kSrcEpiano, 0, 0, -0.10f);
        // Subtle companion low pad leaving vocal space open
        triggerSingleVoice(channel, static_cast<uint8_t>(std::max(36, note - 12)),
                           velocity * 0.45f, kSrcPad, 1, 0, 0.14f);
        return;
    }
    if (patch == kPatchVocalHaze) {
        if (sset && sset->chromatic.frames > 0) {
            triggerSingleVoice(channel, note, velocity, kSrcChromaticSample, 0, 0, 0.0f);
        } else {
            // Built-in shoegaze haze pad fallback until user binds a vocal clip
            triggerSingleVoice(channel, note, velocity, kSrcPad, 0, 0, 0.0f);
        }
        return;
    }

    // Guitar patches: Glass Strum, Glide Guitar, Reverse Bloom, Wall of Guitars
    const int voicing = static_cast<int>(std::lround(getParam(kInstGuitarVoicing)));
    const float spreadMs = std::clamp(getParam(kInstStrumSpreadMs), 0.0f, 90.0f);
    const int strumDirMode = static_cast<int>(std::lround(getParam(kInstStrumDir)));
    const bool upStrum = (strumDirMode == 1) || (strumDirMode == 2 && (mStrumToggle & 1));
    ++mStrumToggle;

    if (voicing == 0) {
        // Exact Keyboard mode
        triggerSingleVoice(channel, note, velocity, kSrcGuitar, static_cast<uint8_t>(note % 6), 0, 0.0f);
        return;
    }

    if (voicing == 2) {
        // One-key shoegaze chord shapes (sus2 / maj9 / sus4 / 5th) across virtual strings
        const int shapeIdx = note % 4;
        const int base = std::clamp<int>(note, 40, 64);
        const int spreadSamples = static_cast<int>(std::lround(spreadMs * 0.001f * mSampleRate));
        for (int s = 0; s < 4; ++s) {
            const int chordNote = std::clamp(base + kShoegazeChordOffsets[shapeIdx][s], 40, 84);
            const int orderIdx = upStrum ? (3 - s) : s;
            const float jitter = nextRandSigned(mStrumRng) * 0.002f * mSampleRate;
            const int delay = std::max(0, static_cast<int>(orderIdx * spreadSamples / 3.0f + jitter));
            const float velVar = std::clamp(velocity * (0.90f + 0.14f * nextRandSigned(mStrumRng)), 0.08f, 1.0f);
            const float pan = (s - 1.5f) * 0.12f;
            triggerSingleVoice(channel, static_cast<uint8_t>(chordNote), velVar, kSrcGuitar,
                               static_cast<uint8_t>(s + 1), delay, pan);
        }
        return;
    }

    // Guitar 6-String Voicing mode: map compact 25-key input onto realistic guitar strings
    int gNote = static_cast<int>(note);
    if (gNote < 40) gNote += 12 * ((40 - gNote + 11) / 12);
    if (gNote > 84) gNote -= 12 * ((gNote - 84 + 11) / 12);

    // Choose best virtual string (0..5) where pitch sits comfortably above open string.
    int bestString = 0;
    for (int s = 0; s < 6; ++s) {
        if (gNote >= kOpenStrings[s]) bestString = s;
    }
    const int spreadStep = static_cast<int>(std::lround((spreadMs / 5.0f) * 0.001f * mSampleRate));
    const int strumIndex = upStrum ? (5 - bestString) : bestString;
    const float microJitter = std::abs(nextRandSigned(mStrumRng)) * 0.0015f * mSampleRate;
    const int delay = std::max(0, strumIndex * spreadStep / 2 + static_cast<int>(microJitter));
    const float pan = (bestString - 2.5f) * 0.08f;
    triggerSingleVoice(channel, static_cast<uint8_t>(gNote), velocity, kSrcGuitar,
                       static_cast<uint8_t>(bestString), delay, pan);
}

void ShoegazeSynth::triggerNoteOff(uint8_t channel, uint8_t note) {
    for (auto& v : mVoices) {
        if (!v.active) continue;
        if (v.note == note && (v.channel == channel || channel == 0)) {
            if (v.source == kSrcDrum) continue;  // drums are one-shot
            if (v.source == kSrcUserPad && !v.sampleGated) continue;
            if (mSustainDown) {
                v.sustained = true;
            } else {
                v.released = true;
                v.envStage = 3.0f;
            }
        }
    }
}

void ShoegazeSynth::renderVoiceSample(Voice& v, float pitchRatio, float brightness, float muteAmt,
                                      float& l, float& r) {
    if (v.delayCountdown > 0) {
        --v.delayCountdown;
        l = 0.0f;
        r = 0.0f;
        return;
    }

    ++v.age;
    const InstrumentSampleSet* sset = mSamples.load(std::memory_order_acquire);
    const float attackSec = std::clamp(getParam(kInstAttackMs), 1.0f, 2000.0f) * 0.001f;
    const float decaySec = std::clamp(getParam(kInstDecayMs), 20.0f, 4000.0f) * 0.001f;
    const float sustainLvl = std::clamp(getParam(kInstSustain), 0.05f, 1.0f);
    const float releaseSec = std::clamp(getParam(kInstReleaseMs), 15.0f, 4000.0f) * 0.001f;

    // Envelope update
    if (v.source != kSrcGuitar && v.source != kSrcDrum && v.source != kSrcUserPad) {
        if (v.envStage < 0.5f) {
            v.env += 1.0f / std::max(1.0f, attackSec * mSampleRate);
            if (v.env >= 1.0f) {
                v.env = 1.0f;
                v.envStage = 1.0f;
            }
        } else if (v.envStage < 1.5f) {
            v.env -= (1.0f - sustainLvl) / std::max(1.0f, decaySec * mSampleRate);
            if (v.env <= sustainLvl) {
                v.env = sustainLvl;
                v.envStage = 2.0f;
            }
        } else if (v.envStage > 2.5f) {
            v.env *= std::exp(-4.6f / std::max(1.0f, releaseSec * mSampleRate));
            if (v.env < 1e-4f) {
                v.active = false;
                l = r = 0.0f;
                return;
            }
        }
    }

    float sL = 0.0f, sR = 0.0f;
    const float pressMod = std::max(v.polyPressure, mChanPressure);

    switch (v.source) {
        case kSrcGuitar:
        case kSrcBass: {
            // Fractional delay lookup for smooth tremolo-arm pitch bend!
            const float targetDelay = std::clamp(mSampleRate / (v.baseFreq * pitchRatio),
                                                 4.0f, static_cast<float>(kMaxStringLen - 3));
            float readPos = static_cast<float>(v.stringPos) - targetDelay;
            while (readPos < 0.0f) readPos += static_cast<float>(kMaxStringLen);
            const int i0 = static_cast<int>(readPos) % kMaxStringLen;
            const int i1 = (i0 + 1) % kMaxStringLen;
            const float frac = readPos - std::floor(readPos);
            const float delayed = v.stringBuf[i0] + frac * (v.stringBuf[i1] - v.stringBuf[i0]);

            // One-pole damping filter inside waveguide feedback loop
            const float dampAlpha = std::clamp(0.18f + 0.72f * v.stringBright + 0.15f * pressMod,
                                               0.10f, 0.94f);
            v.stringLp += dampAlpha * (delayed - v.stringLp);

            // Sustained decay vs released palm-damping decay
            float fb = (v.source == kSrcBass) ? 0.9965f : (0.9945f + 0.0038f * sustainLvl);
            fb -= muteAmt * 0.025f;
            if (v.released) {
                const float relDecay = std::exp(-5.0f / std::max(32.0f, releaseSec * mSampleRate));
                v.env *= relDecay;
                fb *= 0.985f;
            }
            v.stringBuf[v.stringPos] = v.stringLp * fb;
            v.stringPos = (v.stringPos + 1) % kMaxStringLen;

            float sig = v.stringLp * v.env;
            if (v.source == kSrcBass) {
                // Warm fundamental anchor reinforcement for bass
                v.phase += v.baseFreq * 0.5f * pitchRatio * mInvRate;
                if (v.phase >= 1.0f) v.phase -= 1.0f;
                sig = sig * 0.65f + std::sin(kTwoPi * v.phase) * v.velocity * v.env * 0.48f *
                                            std::exp(-static_cast<float>(v.age) * mInvRate * 0.9f);
            }
            // Subtle body resonance HPF to remove DC
            const float dc = sig - v.dcX + 0.995f * v.dcY;
            v.dcX = sig;
            v.dcY = dc;
            sL = sR = dc * 0.72f;
            if (v.age > mSampleRate * 8 || (v.released && v.env < 1e-4f)) v.active = false;
            break;
        }
        case kSrcEpiano: {
            const float freq = v.baseFreq * pitchRatio;
            v.phase += freq * mInvRate;
            if (v.phase >= 1.0f) v.phase -= 1.0f;
            v.phase2 += freq * 7.0f * mInvRate;
            if (v.phase2 >= 1.0f) v.phase2 -= 1.0f;
            const float tineDecay = std::exp(-static_cast<float>(v.age) * mInvRate * (6.5f - 2.5f * brightness));
            const float bodyDecay = std::exp(-static_cast<float>(v.age) * mInvRate * 1.1f);
            const float modIdx = (0.35f + 0.85f * v.velocity * brightness) * tineDecay;
            const float fm = std::sin(kTwoPi * v.phase + modIdx * std::sin(kTwoPi * v.phase2));
            const float tone = (fm * 0.70f + 0.25f * std::sin(kTwoPi * v.phase * 2.0f) * tineDecay) *
                               bodyDecay * v.env * v.velocity * 0.45f;
            sL = sR = tone;
            if (bodyDecay < 1e-4f) v.active = false;
            break;
        }
        case kSrcPad: {
            const float freq = v.baseFreq * pitchRatio;
            const float det = 0.0055f + 0.006f * pressMod;
            v.phase += freq * (1.0f - det) * mInvRate;
            v.phase2 += freq * (1.0f + det) * mInvRate;
            v.phase3 += freq * 0.5f * mInvRate;
            if (v.phase >= 1.0f) v.phase -= 1.0f;
            if (v.phase2 >= 1.0f) v.phase2 -= 1.0f;
            if (v.phase3 >= 1.0f) v.phase3 -= 1.0f;
            const float saw1 = 2.0f * v.phase - 1.0f;
            const float saw2 = 2.0f * v.phase2 - 1.0f;
            const float sub = std::sin(kTwoPi * v.phase3);
            const float cutoff = std::clamp(0.04f + 0.24f * (brightness + 0.35f * pressMod) * v.velocity,
                                            0.02f, 0.55f);
            v.lpState += cutoff * ((saw1 * 0.5f + sub * 0.4f) - v.lpState);
            v.lpState2 += cutoff * ((saw2 * 0.5f + sub * 0.4f) - v.lpState2);
            sL = v.lpState * v.env * v.velocity * 0.44f;
            sR = v.lpState2 * v.env * v.velocity * 0.44f;
            break;
        }
        case kSrcChromaticSample:
        case kSrcUserPad: {
            const InstrumentSampleSlot* slot = nullptr;
            if (sset) {
                slot = (v.source == kSrcChromaticSample)
                               ? &sset->chromatic
                               : (v.padIdx < 16 ? &sset->pads[v.padIdx] : nullptr);
            }
            if (!slot || slot->frames <= 1 || slot->stereo.size() < static_cast<size_t>(slot->frames * 2)) {
                v.active = false;
                l = r = 0.0f;
                return;
            }
            const int64_t N = slot->frames;
            const double step = v.sampleStep * pitchRatio;
            if (v.samplePos < 0.0 || v.samplePos >= static_cast<double>(N - 1)) {
                if (v.sampleLoop && !v.released && N > 64) {
                    const double loopStart = N * 0.15;
                    const double loopEnd = N * 0.85;
                    const double loopLen = std::max(16.0, loopEnd - loopStart);
                    if (v.sampleReverse) {
                        while (v.samplePos < loopStart) v.samplePos += loopLen;
                    } else {
                        while (v.samplePos >= loopEnd) v.samplePos -= loopLen;
                    }
                } else {
                    v.active = false;
                    l = r = 0.0f;
                    return;
                }
            }
            const int64_t i0 = std::clamp<int64_t>(static_cast<int64_t>(v.samplePos), 0, N - 2);
            const float frac = static_cast<float>(v.samplePos - static_cast<double>(i0));
            float aL = slot->stereo[2 * i0] + frac * (slot->stereo[2 * (i0 + 1)] - slot->stereo[2 * i0]);
            float aR = slot->stereo[2 * i0 + 1] + frac * (slot->stereo[2 * (i0 + 1) + 1] - slot->stereo[2 * i0 + 1]);

            // Crossfaded sustain loop edge smoothing (32-ms window at loop boundaries)
            if (v.sampleLoop && N > 128) {
                const double loopStart = N * 0.15;
                const double loopEnd = N * 0.85;
                const double xfade = std::min(1536.0, (loopEnd - loopStart) * 0.20);
                if (!v.sampleReverse && v.samplePos > loopEnd - xfade && v.samplePos < loopEnd) {
                    const float t = static_cast<float>((v.samplePos - (loopEnd - xfade)) / xfade);
                    const int64_t j0 = std::clamp<int64_t>(static_cast<int64_t>(loopStart + (v.samplePos - (loopEnd - xfade))), 0, N - 2);
                    aL = aL * (1.0f - t) + slot->stereo[2 * j0] * t;
                    aR = aR * (1.0f - t) + slot->stereo[2 * j0 + 1] * t;
                }
            }

            if (v.source == kSrcUserPad && v.released) {
                v.env *= std::exp(-4.6f / std::max(64.0f, releaseSec * mSampleRate));
                if (v.env < 1e-4f) {
                    v.active = false;
                    l = r = 0.0f;
                    return;
                }
            }
            // Edge de-click on one-shot ends
            float edge = 1.0f;
            if (v.age < 64) edge = static_cast<float>(v.age) / 64.0f;
            const float g = slot->gain * v.velocity * v.env * edge * (1.0f + 0.35f * pressMod);
            sL = aL * g;
            sR = aR * g;
            v.samplePos += v.sampleReverse ? -step : step;
            break;
        }
        case kSrcDrum: {
            const float t = static_cast<float>(v.age) * mInvRate;
            const float noise = nextRandSigned(v.rng);
            float sig = 0.0f;
            switch (v.padIdx) {
                case 0: {  // Kick
                    const float pitch = 46.0f + 115.0f * std::exp(-t * 36.0f);
                    v.phase += pitch * mInvRate;
                    if (v.phase >= 1.0f) v.phase -= 1.0f;
                    const float env = std::exp(-t * 7.8f);
                    const float click = noise * std::exp(-t * 240.0f) * 0.35f;
                    sig = (std::sin(kTwoPi * v.phase) * 0.92f + click) * env;
                    if (env < 1e-4f) v.active = false;
                    break;
                }
                case 1: {  // Snare
                    v.phase += (185.0f + 60.0f * std::exp(-t * 45.0f)) * mInvRate;
                    if (v.phase >= 1.0f) v.phase -= 1.0f;
                    const float body = std::sin(kTwoPi * v.phase) * std::exp(-t * 16.0f) * 0.55f;
                    v.lpState += 0.38f * (noise - v.lpState);
                    const float wires = (noise - v.lpState * 0.45f) * std::exp(-t * 11.5f) * 0.72f;
                    sig = body + wires;
                    if (t > 0.45f) v.active = false;
                    break;
                }
                case 2:   // Closed Hat
                case 3: { // Open Hat
                    const float decay = (v.padIdx == 2) ? 46.0f : 5.2f;
                    const float env = std::exp(-t * decay);
                    v.lpState += 0.55f * (noise - v.lpState);
                    const float hp = noise - v.lpState;
                    v.phase += 420.0f * mInvRate;
                    v.phase2 += 633.0f * mInvRate;
                    if (v.phase >= 1.0f) v.phase -= 1.0f;
                    if (v.phase2 >= 1.0f) v.phase2 -= 1.0f;
                    const float metal = (v.phase > 0.5f ? 1.f : -1.f) * (v.phase2 > 0.5f ? 1.f : -1.f) * 0.25f;
                    sig = (hp * 0.62f + metal * 0.35f) * env * 0.65f;
                    if (env < 1e-4f) v.active = false;
                    break;
                }
                case 4:   // Low Tom
                case 5: { // High Tom
                    const float f0 = (v.padIdx == 4) ? 92.0f : 142.0f;
                    v.phase += (f0 + 48.0f * std::exp(-t * 28.0f)) * mInvRate;
                    if (v.phase >= 1.0f) v.phase -= 1.0f;
                    const float env = std::exp(-t * 6.5f);
                    sig = (std::sin(kTwoPi * v.phase) * 0.85f + noise * std::exp(-t * 120.0f) * 0.22f) * env;
                    if (env < 1e-4f) v.active = false;
                    break;
                }
                default: { // Crash / Ride
                    const float decay = (v.padIdx == 6) ? 2.1f : 3.2f;
                    const float env = std::exp(-t * decay);
                    v.lpState += 0.35f * (noise - v.lpState);
                    const float shimmer = (noise - v.lpState) * 0.55f;
                    v.phase += (v.padIdx == 6 ? 310.0f : 540.0f) * mInvRate;
                    if (v.phase >= 1.0f) v.phase -= 1.0f;
                    sig = (shimmer + std::sin(kTwoPi * v.phase) * 0.18f) * env * 0.60f;
                    if (env < 1e-4f) v.active = false;
                    break;
                }
            }
            if (v.released) {
                v.env *= std::exp(-5.0f / std::max(64.0f, 0.06f * mSampleRate));
                if (v.env < 1e-4f) v.active = false;
            }
            sL = sR = sig * v.velocity * v.env * 0.88f;
            break;
        }
        case kSrcTexturePad: {
            // Bank B shoegaze texture pads (padIdx 8..15)
            const float t = static_cast<float>(v.age) * mInvRate;
            const int tex = v.padIdx - 8;
            float sigL = 0.0f, sigR = 0.0f;
            if (tex == 0) { // Reverse swell
                const float dur = 0.65f;
                const float env = (t < dur) ? (t / dur) * (t / dur) : std::exp(-(t - dur) * 24.0f);
                v.phase += 220.0f * pitchRatio * mInvRate;
                v.phase2 += 330.0f * pitchRatio * mInvRate;
                if (v.phase >= 1.0f) v.phase -= 1.0f;
                if (v.phase2 >= 1.0f) v.phase2 -= 1.0f;
                sigL = (std::sin(kTwoPi * v.phase) + 0.5f * std::sin(kTwoPi * v.phase2)) * env * 0.5f;
                sigR = sigL * 0.92f;
                if (t > dur + 0.25f) v.active = false;
            } else if (tex == 1) { // Guitar wash chord burst
                const float env = std::min(1.0f, t * 14.0f) * std::exp(-t * 1.4f);
                v.phase += 196.0f * pitchRatio * mInvRate;
                v.phase2 += 293.66f * pitchRatio * mInvRate;
                v.phase3 += 329.63f * pitchRatio * mInvRate;
                if (v.phase >= 1.0f) v.phase -= 1.0f;
                if (v.phase2 >= 1.0f) v.phase2 -= 1.0f;
                if (v.phase3 >= 1.0f) v.phase3 -= 1.0f;
                sigL = std::tanh((2.0f * v.phase - 1.0f + 2.0f * v.phase2 - 1.0f) * 1.4f) * env * 0.36f;
                sigR = std::tanh((2.0f * v.phase2 - 1.0f + 2.0f * v.phase3 - 1.0f) * 1.4f) * env * 0.36f;
                if (env < 1e-4f) v.active = false;
            } else if (tex == 2) { // Muted pluck
                const float env = std::exp(-t * 22.0f);
                const float n = nextRandSigned(v.rng);
                v.lpState += 0.22f * (n - v.lpState);
                v.phase += 246.94f * pitchRatio * mInvRate;
                if (v.phase >= 1.0f) v.phase -= 1.0f;
                sigL = sigR = (v.lpState * 0.7f + std::sin(kTwoPi * v.phase) * 0.4f) * env * 0.7f;
                if (env < 1e-4f) v.active = false;
            } else if (tex == 3) { // Cymbal swell
                const float dur = 0.85f;
                const float env = (t < dur) ? (t / dur) * (t / dur) : std::exp(-(t - dur) * 5.0f);
                const float n = nextRandSigned(v.rng);
                v.lpState += 0.42f * (n - v.lpState);
                sigL = (n - v.lpState) * env * 0.45f;
                sigR = -sigL * 0.85f;
                if (t > dur + 0.9f) v.active = false;
            } else { // Ambient drone / pitched texture / fallback for unbound user slice slots
                const float f = (tex == 4) ? 110.0f : (tex == 5 ? 440.0f : 261.63f);
                v.phase += f * pitchRatio * mInvRate;
                v.phase2 += f * 1.503f * pitchRatio * mInvRate;
                if (v.phase >= 1.0f) v.phase -= 1.0f;
                if (v.phase2 >= 1.0f) v.phase2 -= 1.0f;
                const float env = v.env * (1.0f + 0.35f * pressMod);
                sigL = std::sin(kTwoPi * v.phase) * env * 0.42f;
                sigR = std::sin(kTwoPi * v.phase2) * env * 0.42f;
            }
            sL = sigL * v.velocity;
            sR = sigR * v.velocity;
            break;
        }
        default:
            break;
    }

    // De-click voice steal fade
    if (v.stealFadeLeft > 0) {
        const float fade = static_cast<float>(v.stealFadeLeft) / std::max(1, mSampleRate / 250);
        sL *= fade;
        sR *= fade;
        if (--v.stealFadeLeft == 0) v.active = false;
    }

    // Constant-power voice pan
    const float ang = (v.pan + 1.0f) * 0.25f * kPi;
    l = sL * std::cos(ang);
    r = sR * std::sin(ang);
}

void ShoegazeSynth::processEffects(float dryL, float dryR, float& outL, float& outR) {
    const int patch = static_cast<int>(std::lround(getParam(kInstPatch)));
    const float mod = mModWheelSmooth;
    const float driveParam = std::clamp(getParam(kInstDrive) + mod * 0.62f, 0.0f, 1.0f);
    const float cabTone = std::clamp(getParam(kInstCabTone) - mod * 0.14f, 0.08f, 0.98f);
    const float chorusDepth = std::clamp(getParam(kInstChorusDepth) + mod * 0.18f, 0.0f, 1.0f);
    const float chorusWet = std::clamp(getParam(kInstChorusWet) + mod * 0.16f, 0.0f, 1.0f);
    const float delayFb = std::clamp(getParam(kInstDelayFeedback), 0.0f, 0.88f);
    const float delayWet = std::clamp(getParam(kInstDelayWet) + mod * 0.15f, 0.0f, 1.0f);
    const float revDecay = std::clamp(getParam(kInstReverbDecay) + mod * 0.22f, 0.0f, 0.97f);
    const float revWet = std::clamp(getParam(kInstReverbWet) + mod * 0.34f, 0.0f, 1.0f);
    const float washBlend = std::clamp(getParam(kInstWashBlend) + mod * 0.58f, 0.0f, 1.0f);
    const bool reverbPreDrive = (getParam(kInstReverbPreDrive) >= 0.5f) || (mod > 0.35f && patch <= kPatchWallOfGuitars);
    const float vocalSpace = std::clamp(getParam(kInstVocalSpace), 0.0f, 1.0f);
    const float wallWidth = (patch == kPatchWallOfGuitars) ? std::clamp(getParam(kInstWallWidth), 0.0f, 1.0f) : 0.0f;

    float sigL = dryL;
    float sigR = dryR;

    // 1. Wall of Guitars dual-take articulation (seeded asymmetric micro-delay, mono-compatible)
    if (wallWidth > 0.02f) {
        mWallDelayL[mWallWrite] = sigL;
        mWallDelayR[mWallWrite] = sigR;
        const int tapL = (mWallWrite - std::clamp(mSampleRate / 180, 12, 900) + 1024) & 1023;
        const int tapR = (mWallWrite - std::clamp(mSampleRate / 115, 16, 950) + 1024) & 1023;
        mWallWrite = (mWallWrite + 1) & 1023;
        const float take2L = mWallDelayL[tapL];
        const float take2R = mWallDelayR[tapR];
        // Blend original center + wide dual-articulated sides (preserves mono center energy)
        sigL = sigL * (1.0f - 0.35f * wallWidth) + take2L * (0.48f * wallWidth);
        sigR = sigR * (1.0f - 0.35f * wallWidth) + take2R * (0.48f * wallWidth);
    }

    // 2. Reverse Bloom / Zero-Lookahead Swell stage (for Reverse Bloom patch or high wash)
    float bloomL = 0.0f, bloomR = 0.0f;
    if (patch == kPatchReverseBloom) {
        const bool bufferedRev = getParam(kInstReverseMode) >= 0.5f;
        if (bufferedRev) {
            const int G = std::min(kReverseGrainLen, static_cast<int>(std::lround(0.180 * mSampleRate)));
            const int B = G * 2;
            mRevGrainL[mRevGrainWrite] = sigL;
            mRevGrainR[mRevGrainWrite] = sigR;
            // Two overlapping Hann-windowed reverse readers offset by G/2
            const int p1 = mRevGrainWrite % G;
            const int p2 = (mRevGrainWrite + G / 2) % G;
            const int r1 = (mRevGrainWrite - 2 * p1 + B) % B;
            const int r2 = (mRevGrainWrite - 2 * p2 + B) % B;
            const float w1 = 0.5f * (1.0f - std::cos(kTwoPi * static_cast<float>(p1) / G));
            const float w2 = 0.5f * (1.0f - std::cos(kTwoPi * static_cast<float>(p2) / G));
            bloomL = mRevGrainL[r1] * w1 + mRevGrainL[r2] * w2;
            bloomR = mRevGrainR[r1] * w1 + mRevGrainR[r2] * w2;
            mRevGrainWrite = (mRevGrainWrite + 1) % B;
        } else {
            // Zero-lookahead swell: smooth envelope raises wet bloom behind clean pick attack
            const float lvl = std::max(std::fabs(sigL), std::fabs(sigR));
            const float att = 1.0f / std::max(1.0f, 0.14f * mSampleRate);
            const float rel = 1.0f / std::max(1.0f, 0.35f * mSampleRate);
            mSwellEnv += (lvl > mSwellEnv ? att : rel) * (lvl - mSwellEnv);
            const float sw = std::clamp(mSwellEnv * 3.5f, 0.0f, 1.0f);
            bloomL = sigL * sw;
            bloomR = sigR * sw;
        }
    }

    // Helper lambda: Reverb tank (4 parallel damped combs + 2 series allpass)
    auto runReverb = [&](float inL, float inR, float& rL, float& rR) {
        const float fb = std::clamp(0.42f + 0.52f * revDecay, 0.35f, 0.945f);
        const float damp = 0.32f + 0.45f * (1.0f - cabTone);
        const float scale = static_cast<float>(mSampleRate) / 48000.0f;
        float accL = 0.0f, accR = 0.0f;
        for (int c = 0; c < kCombCount; ++c) {
            const int lenL = std::clamp(static_cast<int>(kCombDelays48k[c] * scale), 64, kRevBufLen - 1);
            const int lenR = std::clamp(static_cast<int>((kCombDelays48k[c] + kCombSpreadR[c]) * scale), 64, kRevBufLen - 1);
            const float yL = mCombL[c][mCombIdxL[c]];
            const float yR = mCombR[c][mCombIdxR[c]];
            mCombLpL[c] = yL * (1.0f - damp) + mCombLpL[c] * damp;
            mCombLpR[c] = yR * (1.0f - damp) + mCombLpR[c] * damp;
            mCombL[c][mCombIdxL[c]] = inL + mCombLpL[c] * fb;
            mCombR[c][mCombIdxR[c]] = inR + mCombLpR[c] * fb;
            if (++mCombIdxL[c] >= lenL) mCombIdxL[c] = 0;
            if (++mCombIdxR[c] >= lenR) mCombIdxR[c] = 0;
            accL += yL;
            accR += yR;
        }
        accL *= 0.25f;
        accR *= 0.25f;

        const int ap1Len = std::clamp(static_cast<int>(kAp1Len48k * scale), 32, 1023);
        const int ap2Len = std::clamp(static_cast<int>(kAp2Len48k * scale), 32, 1023);
        const float b1L = mAp1L[mAp1Idx], b1R = mAp1R[mAp1Idx];
        mAp1L[mAp1Idx] = accL + b1L * 0.5f;
        mAp1R[mAp1Idx] = accR + b1R * 0.5f;
        const float o1L = b1L - accL * 0.5f;
        const float o1R = b1R - accR * 0.5f;
        if (++mAp1Idx >= ap1Len) mAp1Idx = 0;

        const float b2L = mAp2L[mAp2Idx], b2R = mAp2R[mAp2Idx];
        mAp2L[mAp2Idx] = o1L + b2L * 0.5f;
        mAp2R[mAp2Idx] = o1R + b2R * 0.5f;
        rL = b2L - o1L * 0.5f;
        rR = b2R - o1R * 0.5f;
        if (++mAp2Idx >= ap2Len) mAp2Idx = 0;
    };

    // Helper lambda: Fuzz/Drive + 2-pole Cabinet Tone filter + DC blocker
    auto runDriveCab = [&](float inL, float inR, float& dL, float& dR) {
        if (driveParam > 0.01f) {
            if (getParam(kInstQualityMode) >= 0.5f) {
                // Lightweight 2x oversampled fuzz to curb aliasing on high chords
                const float midL = 0.5f * (inL + mDriveDcX1L);
                const float midR = 0.5f * (inR + mDriveDcX1R);
                dL = 0.5f * (shapeFuzz(midL, driveParam) + shapeFuzz(inL, driveParam));
                dR = 0.5f * (shapeFuzz(midR, driveParam) + shapeFuzz(inR, driveParam));
            } else {
                dL = shapeFuzz(inL, driveParam);
                dR = shapeFuzz(inR, driveParam);
            }
            const float dcL = dL - mDriveDcX1L + 0.994f * mDriveDcY1L;
            mDriveDcX1L = dL;
            mDriveDcY1L = dcL;
            const float dcR = dR - mDriveDcX1R + 0.994f * mDriveDcY1R;
            mDriveDcX1R = dR;
            mDriveDcY1R = dcR;
            dL = dcL;
            dR = dcR;
        } else {
            dL = inL;
            dR = inR;
        }
        // 2-pole guitar cabinet lowpass tone (900 Hz .. 7500 Hz)
        const float fc = 900.0f + cabTone * cabTone * 6600.0f;
        const float a = std::clamp(kTwoPi * fc * mInvRate / (1.0f + kTwoPi * fc * mInvRate), 0.03f, 0.90f);
        // Slightly different cab resonance L vs R for Wall of Guitars width
        const float aR = std::clamp(a * (1.0f - 0.12f * wallWidth), 0.03f, 0.90f);
        mCabL1 += a * (dL - mCabL1);
        mCabL2 += a * (mCabL1 - mCabL2);
        mCabR1 += aR * (dR - mCabR1);
        mCabR2 += aR * (mCabR1 - mCabR2);
        dL = mCabL2;
        dR = mCabR2;
    };

    // 3. Stereo Chorus
    float chL = sigL, chR = sigR;
    if (chorusWet > 0.01f && chorusDepth > 0.01f) {
        mChorusL[mChorusWrite] = sigL;
        mChorusR[mChorusWrite] = sigR;
        const float lfoRate = (patch == kPatchGlideGuitar) ? 0.42f : 0.65f;
        mChorusPhase += lfoRate * mInvRate;
        if (mChorusPhase >= 1.0f) mChorusPhase -= 1.0f;
        const float modL = std::sin(kTwoPi * mChorusPhase);
        const float modR = std::sin(kTwoPi * mChorusPhase + 1.570796f);
        const float baseMs = 9.0f;
        const float spanMs = 5.5f * chorusDepth;
        const float dSamplesL = std::clamp((baseMs + spanMs * modL) * 0.001f * mSampleRate, 4.0f, 3800.0f);
        const float dSamplesR = std::clamp((baseMs + spanMs * modR) * 0.001f * mSampleRate, 4.0f, 3800.0f);
        auto readCh = [&](const std::array<float, kChorusBufLen>& buf, float d) {
            float p = static_cast<float>(mChorusWrite) - d;
            while (p < 0.0f) p += kChorusBufLen;
            const int i0 = static_cast<int>(p) & (kChorusBufLen - 1);
            const int i1 = (i0 + 1) & (kChorusBufLen - 1);
            return buf[i0] + (p - std::floor(p)) * (buf[i1] - buf[i0]);
        };
        const float wL = readCh(mChorusL, dSamplesL);
        const float wR = readCh(mChorusR, dSamplesR);
        mChorusWrite = (mChorusWrite + 1) & (kChorusBufLen - 1);
        chL = sigL * (1.0f - 0.5f * chorusWet) + wL * (0.65f * chorusWet);
        chR = sigR * (1.0f - 0.5f * chorusWet) + wR * (0.65f * chorusWet);
    }

    // 4. Tempo-synced filtered Stereo Delay (dotted-eighth L / quarter R)
    float delOutL = 0.0f, delOutR = 0.0f;
    if (delayWet > 0.01f || delayFb > 0.01f) {
        const float beatSec = 60.0f / std::max(30.0f, mBpm);
        const int dLenL = std::clamp(static_cast<int>(std::lround(beatSec * 0.75f * mSampleRate)),
                                     64, kDelayBufLen - 2);
        const int dLenR = std::clamp(static_cast<int>(std::lround(beatSec * 0.50f * mSampleRate)),
                                     64, kDelayBufLen - 2);
        const int rL = (mDelayWrite - dLenL + kDelayBufLen) % kDelayBufLen;
        const int rR = (mDelayWrite - dLenR + kDelayBufLen) % kDelayBufLen;
        delOutL = mDelayL[rL];
        delOutR = mDelayR[rR];
        // Lowpass feedback damping for warm tape/shoegaze echoes
        mDelayLpL += 0.28f * (delOutL - mDelayLpL);
        mDelayLpR += 0.28f * (delOutR - mDelayLpR);
        mDelayL[mDelayWrite] = clampFinite(chL + mDelayLpR * delayFb, -2.0f, 2.0f);
        mDelayR[mDelayWrite] = clampFinite(chR + mDelayLpL * delayFb, -2.0f, 2.0f);
        mDelayWrite = (mDelayWrite + 1) % kDelayBufLen;
    }

    // 5. Switchable Reverb-before-Drive vs Drive-before-Reverb + Loudness-Compensated Clean/Wash Blend
    float wetL = 0.0f, wetR = 0.0f;
    if (reverbPreDrive) {
        // Authentic Shoegaze path: Chorus + Bloom + Reverb -> Fuzz/Drive -> Cab Tone
        float rL = 0.0f, rR = 0.0f;
        runReverb(chL + bloomL * 0.75f + delOutL * delayWet,
                  chR + bloomR * 0.75f + delOutR * delayWet, rL, rR);
        const float preL = chL * (1.0f - 0.5f * revWet) + rL * (0.95f * revWet) + bloomL * 0.65f;
        const float preR = chR * (1.0f - 0.5f * revWet) + rR * (0.95f * revWet) + bloomR * 0.65f;
        runDriveCab(preL, preR, wetL, wetR);
    } else {
        // Classic path: Drive -> Cab -> Chorus/Delay -> Reverb
        float dL = 0.0f, dR = 0.0f;
        runDriveCab(chL, chR, dL, dR);
        float rL = 0.0f, rR = 0.0f;
        runReverb(dL + delOutL * delayWet + bloomL * 0.5f,
                  dR + delOutR * delayWet + bloomR * 0.5f, rL, rR);
        wetL = dL + delOutL * delayWet * 0.65f + rL * revWet * 0.85f;
        wetR = dR + delOutR * delayWet * 0.65f + rR * revWet * 0.85f;
    }

    // Track RMS gently for loudness-compensated clean-to-wash morphing (bounded +/-6 dB).
    const float dryE = 0.5f * (dryL * dryL + dryR * dryR);
    const float wetE = 0.5f * (wetL * wetL + wetR * wetR);
    mDryRms += 0.0005f * (dryE - mDryRms);
    mWetRms += 0.0005f * (wetE - mWetRms);
    const float ratio = std::sqrt((mDryRms + 1e-4f) / (mWetRms + 1e-4f));
    const float comp = std::clamp(ratio, 0.55f, 1.45f);
    const float wetGain = 0.65f + 0.35f * comp;

    const float wetMix = washBlend;
    float mixL = dryL * (1.0f - washBlend * 0.82f) + wetL * wetMix * wetGain;
    float mixR = dryR * (1.0f - washBlend * 0.82f) + wetR * wetMix * wetGain;

    // 6. Switchable Vocal-Space EQ (carves 2.2 kHz vocal presence pocket + 110 Hz HPF on instrument only)
    if (vocalSpace > 0.01f && patch != kPatchAnchorBass) {
        const float hpA = std::clamp(kTwoPi * 110.0f * mInvRate, 0.002f, 0.1f);
        mVocalHpL += hpA * (mixL - mVocalHpL);
        mVocalHpR += hpA * (mixR - mVocalHpR);
        const float hpL = mixL - mVocalHpL * vocalSpace * 0.65f;
        const float hpR = mixR - mVocalHpR * vocalSpace * 0.65f;

        // Simple resonant state-variable bandpass around 2.2 kHz subtracted to carve vocal pocket
        const float f = std::clamp(2.0f * std::sin(kPi * 2200.0f * mInvRate), 0.05f, 0.65f);
        const float q = 0.65f;
        const float bpL = mVocalBpL1 + f * (hpL - mVocalBpL2 - q * mVocalBpL1);
        mVocalBpL2 += f * bpL;
        mVocalBpL1 = bpL;
        const float bpR = mVocalBpR1 + f * (hpR - mVocalBpR2 - q * mVocalBpR1);
        mVocalBpR2 += f * bpR;
        mVocalBpR1 = bpR;
        mixL = hpL - bpL * (0.38f * vocalSpace);
        mixR = hpR - bpR * (0.38f * vocalSpace);
    }

    // Soft safety ceiling so lush stacked chords + fuzz never clip harshly or emit NaN.
    outL = clampFinite(std::tanh(mixL * 0.92f) * 0.96f, -0.99f, 0.99f);
    outR = clampFinite(std::tanh(mixR * 0.92f) * 0.96f, -0.99f, 0.99f);
}

void ShoegazeSynth::processSingleSample(float& outL, float& outR) {
    // Smooth controller ramps (prevents zipper noise & smoothly returns tremolo dip to center)
    mPitchBendSmooth += 0.0045f * (mPitchBendTarget - mPitchBendSmooth);
    mModWheelSmooth += 0.0025f * (mModWheelTarget - mModWheelSmooth);

    const float bendCents = std::clamp(getParam(kInstBendRangeCents), 25.0f, 1200.0f);
    const float pitchRatio = std::pow(2.0f, (mPitchBendSmooth * bendCents) / 1200.0f);
    const float bright = getParam(kInstPickBrightness);
    const float muteAmt = getParam(kInstMuteAttack);

    float sumL = 0.0f, sumR = 0.0f;
    for (auto& v : mVoices) {
        if (!v.active) continue;
        float vl = 0.0f, vr = 0.0f;
        renderVoiceSample(v, pitchRatio, bright, muteAmt, vl, vr);
        sumL += vl;
        sumR += vr;
    }

    processEffects(sumL, sumR, outL, outR);
}

void ShoegazeSynth::render(float* outStereo, int frames, bool accumulate) {
    if (!outStereo || frames <= 0) return;
    float peak = 0.0f;
    for (int i = 0; i < frames; ++i) {
        float l = 0.0f, r = 0.0f;
        processSingleSample(l, r);
        if (accumulate) {
            outStereo[2 * i] += l;
            outStereo[2 * i + 1] += r;
        } else {
            outStereo[2 * i] = l;
            outStereo[2 * i + 1] = r;
        }
        peak = std::max(peak, std::max(std::fabs(l), std::fabs(r)));
    }
    mLastPeak = peak;
}

void ShoegazeSynth::chaseSequenceState(const MidiSequence* seq, int64_t pos) {
    allNotesOff();
    mPitchBendTarget = 0.0f;
    mPitchBendSmooth = 0.0f;
    mModWheelTarget = 0.0f;
    mModWheelSmooth = 0.0f;
    mChanPressure = 0.0f;
    mSustainDown = false;
    if (!seq || seq->events.empty()) return;

    // Walk up to `pos` applying non-note state (CC, pitch bend, sustain, pressure, param).
    for (const MidiEvent& ev : seq->events) {
        if (ev.frame > pos) break;
        if (ev.type == kMidiControlChange || ev.type == kMidiPitchBend ||
            ev.type == kMidiChannelPressure || ev.type == kMidiParamSet) {
            handleEvent(ev);
        }
    }
    mPitchBendSmooth = mPitchBendTarget;
    mModWheelSmooth = mModWheelTarget;
}

void ShoegazeSynth::renderScheduled(const MidiSequence* seq, int64_t pos, int frames,
                                    float* outStereo, bool accumulate,
                                    int64_t loopStart, int64_t loopEnd,
                                    bool seekJustHappened) {
    if (!outStereo || frames <= 0) return;
    if (!seq || seq->events.empty()) {
        render(outStereo, frames, accumulate);
        mLastSeqPos = pos + frames;
        return;
    }

    const bool wrapping = (loopStart >= 0 && loopEnd > loopStart && pos < loopEnd && pos + frames > loopEnd);
    if (wrapping) {
        const int head = static_cast<int>(loopEnd - pos);
        renderScheduled(seq, pos, head, outStereo, accumulate, -1, -1, seekJustHappened);
        // Clean loop-boundary release so notes held across loop end never stick!
        allNotesOff();
        chaseSequenceState(seq, loopStart);
        renderScheduled(seq, loopStart, frames - head, outStereo + 2 * head, accumulate, -1, -1, false);
        return;
    }

    if (seekJustHappened || (mLastSeqPos >= 0 && pos != mLastSeqPos)) {
        chaseSequenceState(seq, pos);
    }

    // Binary search for first event >= pos
    const auto& evs = seq->events;
    auto it = std::lower_bound(evs.begin(), evs.end(), pos,
                               [](const MidiEvent& e, int64_t f) { return e.frame < f; });
    int done = 0;
    while (done < frames) {
        const int64_t curFrame = pos + done;
        while (it != evs.end() && it->frame <= curFrame) {
            handleEvent(*it);
            ++it;
        }
        int nextSplit = frames;
        if (it != evs.end() && it->frame < pos + frames) {
            nextSplit = static_cast<int>(it->frame - pos);
        }
        const int seg = std::max(1, nextSplit - done);
        render(outStereo + 2 * done, seg, accumulate);
        done += seg;
    }
    mLastSeqPos = pos + frames;
}
