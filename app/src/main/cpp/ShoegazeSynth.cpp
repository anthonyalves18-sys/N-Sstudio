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

// Asymmetric warm guitar fuzz / overdrive (used with strictly separated dry midpoint history).
inline float shapeFuzz(float x, float drive) {
    const float g = 1.0f + drive * 14.0f;
    const float driven = x * g;
    const float biased = driven + 0.12f * drive;
    const float sat = std::tanh(biased) - std::tanh(0.12f * drive);
    const float comp = 1.0f / (1.0f + drive * 1.35f);
    return sat * comp * 1.25f;
}

// Standard 6-string guitar open string MIDI pitches: E2(40), A2(45), D3(50), G3(55), B3(59), E4(64).
constexpr int kOpenStrings[6] = {40, 45, 50, 55, 59, 64};

// Selectable shoegaze chord shapes (0=Auto uses note%4, 1=Sus2, 2=Maj9, 3=Min9, 4=Power5th, 5=Sus4)
constexpr int kChordShapes[5][4] = {
    {0, 7, 12, 14},  // Sus2 / add9
    {0, 7, 11, 14},  // Maj9 open
    {0, 3, 7, 14},   // Min9 dark
    {0, 7, 12, 19},  // Power 5th + octave
    {0, 5, 7, 12},   // Sus4 wall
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

const GuitarBank* ShoegazeSynth::activeGuitarBank() const {
    const GuitarBank* ov = mGuitarBankOverride.load(std::memory_order_acquire);
    return ov ? ov : GuitarBank::shared();
}

ShoegazeSynth::ShoegazeSynth() {
    setParams(InstrumentPatchParams::forPatch(kPatchGlassStrum));
    prepare(48000, 120.0f);
}

void ShoegazeSynth::prepare(int sampleRate, float bpm) {
    mSampleRate = std::clamp(sampleRate, 8000, 192000);
    mInvRate = 1.0f / static_cast<float>(mSampleRate);
    mGalactic.setSampleRate(static_cast<double>(mSampleRate));
    mAwDriveL.setSampleRate(static_cast<double>(mSampleRate));
    mAwDriveR.setSampleRate(static_cast<double>(mSampleRate));
    mAwDensityR.setSampleRate(static_cast<double>(mSampleRate));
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
    mRrCounter = p.seed;
}

void ShoegazeSynth::setParam(int index, float value) {
    if (index < 0 || index >= kInstParamCount || !std::isfinite(value)) return;
    if (index == kInstDelayFeedback) value = std::clamp(value, 0.0f, 0.85f);
    mParams[index].store(value, std::memory_order_relaxed);
}

float ShoegazeSynth::getParam(int index) const {
    if (index < 0 || index >= kInstParamCount) return 0.0f;
    return mParams[index].load(std::memory_order_relaxed);
}

void ShoegazeSynth::setSampleSet(const InstrumentSampleSet* samples) {
    mSamples.store(samples, std::memory_order_release);
}

void ShoegazeSynth::setGuitarBank(const GuitarBank* bank) {
    mGuitarBankOverride.store(bank, std::memory_order_release);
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
    mCabIrL.reset();
    mCabIrR.reset();
    mGalactic.reset();
    mAwDriveL.reset();
    mAwDriveR.reset();
    mAwDensityR.reset();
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
    mDrivePrevInL = mDrivePrevInR = 0.0f;
    mDriveDcX1L = mDriveDcY1L = mDriveDcX1R = mDriveDcY1R = 0.0f;
    mToneLpL = mToneLpR = 0.0f;
    mCabL1 = mCabL2 = mCabR1 = mCabR2 = 0.0f;
    mVocalHpL = mVocalHpR = 0.0f;
    mVocalBpL1 = mVocalBpL2 = mVocalBpR1 = mVocalBpR2 = 0.0f;
    mWetRms = 0.1f;
    mDryRms = 0.1f;
    mPreDriveMix = std::clamp(getParam(kInstReverbPreDrive), 0.0f, 1.0f);
    mAmpBypassMix = getParam(kInstAmpBypass) >= 0.5f ? 1.0f : 0.0f;
    mAmbBypassMix = getParam(kInstAmbienceBypass) >= 0.5f ? 1.0f : 0.0f;
    mLevelMatchGain = 1.0f;
    mDryMatchE = 0.0f;
    mWetMatchE = 0.0f;
}

void ShoegazeSynth::allNotesOff() {
    mSustainDown = {};
    for (auto& v : mVoices) {
        if (v.active) {
            v.released = true;
            v.sustained = false;
            v.envStage = 3.0f;
        }
    }
}

void ShoegazeSynth::releaseSequenceVoices() {
    for (auto& v : mVoices) {
        if (v.active && v.fromSequence) {
            v.released = true;
            v.sustained = false;
            v.envStage = 3.0f;
        }
    }
}

void ShoegazeSynth::panic() {
    mSustainDown = {};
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
        v.guitarRegion = nullptr;
    }
    resetFxBuffers();
    mLastPeak = 0.0f;
    mLastSeqPos = -1;
}

void ShoegazeSynth::handleEvent(const MidiEvent& ev) {
    handleEventInternal(ev, false);
}

void ShoegazeSynth::handleEventInternal(const MidiEvent& ev, bool fromSequence) {
    switch (ev.type) {
        case kMidiNoteOn: {
            const float vel = ev.value > 0.0f ? std::clamp(ev.value, 0.01f, 1.0f)
                                              : (ev.data2 > 0 ? ev.data2 / 127.0f : 0.0f);
            if (vel <= 0.0f) {
                triggerNoteOff(ev.channel, ev.data1, fromSequence);
            } else {
                triggerNoteOn(ev.channel, ev.data1, vel, fromSequence);
            }
            break;
        }
        case kMidiNoteOff:
            triggerNoteOff(ev.channel, ev.data1, fromSequence);
            break;
        case kMidiPitchBend:
            mPitchBendTarget = std::clamp(ev.value, -1.0f, 1.0f);
            break;
        case kMidiControlChange: {
            const float norm = (ev.value >= 0.0f && ev.value <= 1.0f && ev.data2 == 0 && ev.value > 0.0f)
                                       ? ev.value
                                       : std::clamp(ev.data2 / 127.0f, 0.0f, 1.0f);
            if (ev.data1 == 1) {
                mModWheelTarget = norm;
            } else if (ev.data1 == 64) {
                const bool down = ev.data2 >= 64 || ev.value >= 0.5f;
                if (mSustainDown[fromSequence][ev.channel & 15] && !down) {
                    for (auto& v : mVoices) {
                        if (v.active && v.sustained && v.sourceChannel == ev.channel && v.fromSequence == fromSequence) {
                            v.sustained = false;
                            v.released = true;
                            v.envStage = 3.0f;
                            if (v.source == kSrcSampledGuitar) {
                                triggerReleaseNoise(v);
                            }
                        }
                    }
                }
                mSustainDown[fromSequence][ev.channel & 15] = down;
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
                if (v.active && (v.note == ev.data1 || v.sourceNote == ev.data1)) v.polyPressure = p;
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

    // Legacy 6-string guitar voice limit per string (only when NOT dual-take Wall of Guitars)
    if (isGuitar && source == kSrcGuitar) {
        for (int i = 0; i < limit; ++i) {
            if (mVoices[i].active && mVoices[i].source == kSrcGuitar &&
                mVoices[i].stringIdx == stringIdx) {
                mVoices[i].stealFadeLeft = std::max(1, mSampleRate / 250);
            }
        }
    }

    // Free slot first.
    for (int i = 0; i < limit; ++i) {
        if (!mVoices[i].active) return i;
    }

    // Prefer stealing release noises first, then oldest released voice, then oldest active voice.
    int victim = 0;
    int bestPrio = -1;
    uint64_t bestOrder = UINT64_MAX;
    for (int i = 0; i < limit; ++i) {
        const int prio = (mVoices[i].source == kSrcReleaseNoise) ? 2 : (mVoices[i].released ? 1 : 0);
        if (prio > bestPrio || (prio == bestPrio && mVoices[i].order < bestOrder)) {
            bestPrio = prio;
            bestOrder = mVoices[i].order;
            victim = i;
        }
    }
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
        const float env = 0.35f + 0.65f * std::sin(kPi * static_cast<float>(i) / len);
        v.stringBuf[i] = comb * env * (0.45f + 0.55f * velocity);
    }
}

void ShoegazeSynth::triggerSingleVoice(uint8_t channel, uint8_t sourceNote, uint8_t soundNote,
                                       float velocity, uint8_t source, uint8_t stringIdx,
                                       int strumDelaySamples, float panOffset, uint8_t padIdx,
                                       bool fromSequence, uint8_t guitarBankId, uint8_t guitarArtic) {
    const GuitarBank* gbank = activeGuitarBank();
    if (source == kSrcSampledGuitar) {
        // Never silently relabel the old synthetic oscillator as a sampled guitar!
        if (!gbank || !gbank->isLoaded()) return;
    }

    const int idx = allocateVoice(source, stringIdx, soundNote,
                                  source == kSrcGuitar || source == kSrcSampledGuitar);
    Voice& v = mVoices[idx];
    const InstrumentSampleSet* sset = mSamples.load(std::memory_order_acquire);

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
    v.fromSequence = fromSequence;
    v.press = mPress;
    v.source = source;
    v.note = soundNote;
    v.sourceNote = sourceNote;
    v.channel = channel;
    v.sourceChannel = channel;
    v.stringIdx = stringIdx;
    v.padIdx = padIdx;
    v.chokeGroup = choke;
    v.velocity = std::clamp(velocity, 0.02f, 1.0f);
    v.polyPressure = 0.0f;
    v.env = (source == kSrcGuitar || source == kSrcSampledGuitar ||
             source == kSrcReleaseNoise || source == kSrcDrum) ? 1.0f : 0.0f;
    v.envStage = (source == kSrcGuitar || source == kSrcSampledGuitar ||
                  source == kSrcReleaseNoise || source == kSrcDrum) ? 1.0f : 0.0f;
    v.pan = std::clamp(panOffset, -0.88f, 0.88f);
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
            (static_cast<uint32_t>(soundNote) << 16);
    v.guitarRegion = nullptr;
    v.guitarBankId = guitarBankId;
    v.guitarPos = 0.0;
    v.guitarBaseStep = 1.0;
    v.guitarGain = 1.0f;
    v.guitarToneLp = 0.0f;

    const float bright = getParam(kInstPickBrightness);
    const float muteAmt = getParam(kInstMuteAttack);
    v.baseFreq = midiToFreq(static_cast<float>(soundNote));

    if (source == kSrcSampledGuitar && gbank) {
        const uint8_t midiVel = static_cast<uint8_t>(std::clamp(std::lround(v.velocity * 127.0f), 1L, 127L));
        const uint32_t rr = mRrCounter++;
        const GuitarRegion* reg = gbank->findRegion(guitarBankId, guitarArtic, soundNote, midiVel, rr);
        if (!reg || reg->pcmFrames < 4) {
            v.active = false;
            return;
        }
        v.guitarRegion = reg;
        const double semi = (static_cast<double>(soundNote) - static_cast<double>(reg->rootNote)) +
                            static_cast<double>(reg->tuneCents) * 0.01;
        const double srScale = static_cast<double>(gbank->sampleRate()) / static_cast<double>(mSampleRate);
        v.guitarBaseStep = std::pow(2.0, semi / 12.0) * srScale;
        v.guitarPos = 0.0;
        // Musical velocity curve (expressive dynamics without burying quiet notes)
        const float velGain = 0.30f + 0.70f * std::pow(v.velocity, 0.85f);
        v.guitarGain = reg->gainLinear * velGain * 0.62f;
    } else if (source == kSrcReleaseNoise && gbank) {
        const GuitarRegion* reg = gbank->findRegion(guitarBankId, GuitarBank::kArticRelease,
                                                    soundNote, 96, mRrCounter++);
        if (!reg || reg->articulation != GuitarBank::kArticRelease || reg->pcmFrames < 4) {
            v.active = false;
            return;
        }
        v.guitarRegion = reg;
        const double srScale = static_cast<double>(gbank->sampleRate()) / static_cast<double>(mSampleRate);
        v.guitarBaseStep = srScale;
        v.guitarPos = 0.0;
        v.guitarGain = reg->gainLinear * v.velocity * 0.28f;
    } else if (source == kSrcGuitar) {
        initGuitarString(v, v.baseFreq, v.velocity, bright, muteAmt);
    } else if (source == kSrcBass) {
        initGuitarString(v, midiToFreq(static_cast<float>(std::clamp<int>(soundNote - 12, 24, 67))),
                         v.velocity, bright * 0.65f, muteAmt * 0.5f);
    } else if (source == kSrcChromaticSample && sset) {
        const auto& sl = padIdx == 0 ? sset->chromatic : sset->zones[padIdx-1];
        const float root = padIdx == 0 ? getParam(kInstSampleRoot) : sl.rootNote;
        const float semi = (static_cast<float>(soundNote) - root) + sl.fineTuneCents * 0.01f;
        v.sampleStep = std::pow(2.0, semi / 12.0) * (sl.sampleRate > 0 ? double(sl.sampleRate) / mSampleRate : 1.0);
        v.sampleReverse = (getParam(kInstSampleReverse) >= 0.5f) || sl.reverse;
        v.sampleLoop = (getParam(kInstSampleLoop) >= 0.5f) || sl.loop;
        v.sampleGated = !sl.mapped || sl.gated || sl.loop;
        v.samplePos = v.sampleReverse ? std::max(0.0, static_cast<double>(sl.frames - 2)) : 0.0;
    } else if (source == kSrcUserPad && sset && padIdx < 16 && sset->pads[padIdx].frames > 0) {
        const auto& sl = sset->pads[padIdx];
        v.sampleStep = std::pow(2.0, sl.fineTuneCents / 1200.0) * (sl.sampleRate > 0 ? double(sl.sampleRate) / mSampleRate : 1.0);
        v.sampleReverse = sl.reverse;
        v.sampleLoop = sl.loop;
        v.sampleGated = sl.gated;
        v.samplePos = v.sampleReverse ? std::max(0.0, static_cast<double>(sl.frames - 2)) : 0.0;
        v.env = 1.0f;
        v.envStage = 1.0f;
    } else if (source == kSrcDrum) {
        v.drumNoiseEnv = 1.0f;
        switch (padIdx) {
            case 0: v.drumPitch = 148.0f; break;
            case 1: v.drumPitch = 210.0f; break;
            case 2: v.drumPitch = 520.0f; break;
            case 3: v.drumPitch = 520.0f; break;
            case 4: v.drumPitch = 128.0f; break;
            case 5: v.drumPitch = 188.0f; break;
            case 6: v.drumPitch = 390.0f; break;
            default: v.drumPitch = 460.0f; break;
        }
    }
}

void ShoegazeSynth::triggerReleaseNoise(const Voice& releasedVoice) {
    if (releasedVoice.age < mSampleRate / 12) return; // skip on ultra-short staccato notes
    const float decayAtten = std::exp(-static_cast<float>(releasedVoice.age) * mInvRate * 0.45f);
    if (decayAtten < 0.08f) return;
    triggerSingleVoice(releasedVoice.sourceChannel, releasedVoice.sourceNote, releasedVoice.note,
                       releasedVoice.velocity * decayAtten, kSrcReleaseNoise,
                       releasedVoice.stringIdx, 0, releasedVoice.pan, 0,
                       releasedVoice.fromSequence, releasedVoice.guitarBankId,
                       GuitarBank::kArticRelease);
}

void ShoegazeSynth::triggerNoteOn(uint8_t channel, uint8_t note, float velocity, bool fromSequence) {
    ++mPress;
    const int patch = static_cast<int>(std::lround(getParam(kInstPatch)));
    const InstrumentSampleSet* sset = mSamples.load(std::memory_order_acquire);

    // Channel 10 (index 9) OR Room Kit patch triggers Pad Bank A (36..43) & Bank B (44..51).
    const bool isPadChannel = (channel == 9) || (patch == kPatchRoomKit);
    if (isPadChannel && note >= 36 && note <= 51) {
        const uint8_t padIdx = static_cast<uint8_t>(note - 36);
        if (sset && sset->pads[padIdx].frames > 0) {
            triggerSingleVoice(channel, note, note, velocity, kSrcUserPad, 0, 0, 0.0f, padIdx, fromSequence);
            return;
        }
        if (padIdx < 8) {
            const float drumPan[8] = {0.0f, -0.08f, -0.32f, -0.30f, -0.22f, 0.22f, -0.45f, 0.42f};
            triggerSingleVoice(channel, note, note, velocity, kSrcDrum, 0, 0, drumPan[padIdx], padIdx, fromSequence);
        } else {
            const float texPan = (padIdx % 2 == 0) ? -0.28f : 0.28f;
            triggerSingleVoice(channel, note, note, velocity, kSrcTexturePad, 0, 0, texPan, padIdx, fromSequence);
        }
        return;
    }

    // Non-guitar instrument patches (preserved untouched!)
    if (patch == kPatchAnchorBass) {
        triggerSingleVoice(channel, note, note, velocity, kSrcBass, 0, 0, 0.0f, 0, fromSequence);
        return;
    }
    if (patch == kPatchQuietBridge) {
        triggerSingleVoice(channel, note, note, velocity, kSrcEpiano, 0, 0, -0.10f, 0, fromSequence);
        triggerSingleVoice(channel, note, static_cast<uint8_t>(std::max(36, note - 12)),
                           velocity * 0.45f, kSrcPad, 1, 0, 0.14f, 0, fromSequence);
        return;
    }
    if (patch == kPatchVocalHaze) {
        if (sset && sset->zoneCount) {
            int candidates[32], count = 0, nearest = 128;
            const int vel = std::lround(velocity * 127);
            for (int i = 0; i < sset->zoneCount; ++i) {
                const auto& sl = sset->zones[i];
                if (!sl.frames || note < sl.low || note > sl.high || vel < sl.minVelocity || vel > sl.maxVelocity) continue;
                const int dist = std::abs(sl.rootNote - note);
                if (dist < nearest) { nearest = dist; count = 0; }
                if (dist == nearest) candidates[count++] = i;
            }
            if (count > 0) {
                const int index = candidates[mAlternates[note & 127]++ % count];
                triggerSingleVoice(channel,note,note,velocity,kSrcChromaticSample,0,0,0.f,index+1,fromSequence);
            }
            return;
        }
        if (sset && sset->chromatic.frames > 0) {
            if (note < sset->chromatic.low || note > sset->chromatic.high) return;
            triggerSingleVoice(channel, note, note, velocity, kSrcChromaticSample, 0, 0, 0.0f, 0, fromSequence);
        } else {
            triggerSingleVoice(channel, note, note, velocity, kSrcPad, 0, 0, 0.0f, 0, fromSequence);
        }
        return;
    }

    // ---- Four Electric Guitar Presets (Sampled default; Legacy Waveguide only for old v0.14.0 tracks) ----
    const bool useLegacyWaveguide = getParam(kInstGuitarEngine) >= 0.5f;
    const uint8_t voiceSrc = useLegacyWaveguide ? kSrcGuitar : kSrcSampledGuitar;

    const int articParam = static_cast<int>(std::lround(getParam(kInstArticulation)));
    const bool mutedArtic = (articParam == 1) || (getParam(kInstMuteAttack) >= 0.48f);
    const uint8_t artic = mutedArtic ? GuitarBank::kArticMuted : GuitarBank::kArticSustain;

    // Choose bank per patch:
    //   Glass Strum / Glide Guitar / Reverse Bloom -> Shinyguitar Direct Pickup (or Green Gretsch for muted)
    //   Wall of Guitars -> Dual genuinely distinct real guitars: Green Gretsch (L) + Black Hofner (R)!
    const bool dualTakeWall = (!useLegacyWaveguide && patch == kPatchWallOfGuitars);
    const uint8_t primaryBank = (mutedArtic && !dualTakeWall)
                                        ? GuitarBank::kBankGreenGretsch
                                        : GuitarBank::kBankShinyPickup;

    const int voicing = static_cast<int>(std::lround(getParam(kInstGuitarVoicing)));
    const float spreadMs = std::clamp(getParam(kInstStrumSpreadMs), 0.0f, 90.0f);
    const int strumDirMode = static_cast<int>(std::lround(getParam(kInstStrumDir)));
    const bool upStrum = (strumDirMode == 1) || (strumDirMode == 2 && (mStrumToggle & 1));
    ++mStrumToggle;

    auto emitGuitarPitch = [&](uint8_t soundPitch, float vel, uint8_t strIdx, int baseDelay, float basePan) {
        if (dualTakeWall) {
            const float width = std::clamp(getParam(kInstWallWidth), 0.15f, 1.0f);
            const float spreadPan = 0.62f * width;
            // Take L: Green Gretsch Anniversary
            triggerSingleVoice(channel, note, soundPitch, vel * 0.58f, voiceSrc,
                               strIdx, baseDelay, std::clamp(basePan - spreadPan, -0.85f, 0.85f),
                               0, fromSequence, GuitarBank::kBankGreenGretsch, artic);
            // Take R: Black Hofner Club (distinct guitar, distinct RR, subtle deterministic 4..7ms human take offset)
            const int takeOffset = static_cast<int>(std::lround((0.0045f + 0.0025f * std::fabs(nextRandSigned(mStrumRng))) * mSampleRate));
            triggerSingleVoice(channel, note, soundPitch, vel * 0.56f, voiceSrc,
                               static_cast<uint8_t>((strIdx + 3) % 6), baseDelay + takeOffset,
                               std::clamp(basePan + spreadPan, -0.85f, 0.85f),
                               0, fromSequence, GuitarBank::kBankBlackHofner, artic);
        } else {
            triggerSingleVoice(channel, note, soundPitch, vel, voiceSrc,
                               strIdx, baseDelay, basePan, 0, fromSequence, primaryBank, artic);
        }
    };

    if (voicing == 0) {
        // Exact Keyboard mode
        emitGuitarPitch(note, velocity, static_cast<uint8_t>(note % 6), 0, 0.0f);
        return;
    }

    if (voicing == 2) {
        // NôS One-Key Chord mode with selectable chord shape & inversion
        const int shapeParam = static_cast<int>(std::lround(getParam(kInstChordShape)));
        const int shapeIdx = (shapeParam >= 1 && shapeParam <= 5) ? (shapeParam - 1) : (note % 4);
        const int inv = std::clamp(static_cast<int>(std::lround(getParam(kInstChordInversion))), 0, 2);
        const int base = std::clamp<int>(note, 38, 64);
        const int spreadSamples = static_cast<int>(std::lround(spreadMs * 0.001f * mSampleRate));
        int pitches[4];
        for (int s = 0; s < 4; ++s) {
            int p = base + kChordShapes[shapeIdx][s];
            if (s < inv) p += 12;
            pitches[s] = std::clamp(p, 36, 86);
        }
        std::sort(pitches, pitches + 4);
        for (int s = 0; s < 4; ++s) {
            const int orderIdx = upStrum ? (3 - s) : s;
            const float jitter = nextRandSigned(mStrumRng) * 0.0018f * mSampleRate;
            const int delay = std::max(0, static_cast<int>(orderIdx * spreadSamples / 3.0f + jitter));
            const float velVar = std::clamp(velocity * (0.90f + 0.12f * nextRandSigned(mStrumRng)), 0.08f, 1.0f);
            const float pan = (s - 1.5f) * 0.10f;
            emitGuitarPitch(static_cast<uint8_t>(pitches[s]), velVar, static_cast<uint8_t>(s + 1), delay, pan);
        }
        return;
    }

    // Guitar 6-String Voicing mode: preserve usable low register (down to Drop-A / C#2 = MIDI 37)
    int gNote = static_cast<int>(note);
    if (gNote < 36) gNote += 12 * ((36 - gNote + 11) / 12);
    if (gNote > 84) gNote -= 12 * ((gNote - 84 + 11) / 12);

    int bestString = 0;
    for (int s = 0; s < 6; ++s) {
        if (gNote >= kOpenStrings[s]) bestString = s;
    }
    const int spreadStep = static_cast<int>(std::lround((spreadMs / 5.0f) * 0.001f * mSampleRate));
    const int strumIndex = upStrum ? (5 - bestString) : bestString;
    const float microJitter = std::fabs(nextRandSigned(mStrumRng)) * 0.0012f * mSampleRate;
    const int delay = std::max(0, strumIndex * spreadStep / 2 + static_cast<int>(microJitter));
    const float pan = (bestString - 2.5f) * 0.06f;
    emitGuitarPitch(static_cast<uint8_t>(gNote), velocity, static_cast<uint8_t>(bestString), delay, pan);
}

void ShoegazeSynth::triggerNoteOff(uint8_t channel, uint8_t note, bool fromSequence) {
    // FIFO per key, preserving the entire fan-out of a legacy voicing.
    uint64_t oldest = UINT64_MAX;
    for (const auto& v : mVoices)
        if (v.active && !v.released && !v.sustained && v.fromSequence == fromSequence &&
            v.source != kSrcReleaseNoise && v.sourceChannel == channel && v.sourceNote == note)
            oldest = std::min(oldest, v.press);
    // CRITICAL v0.15.0 FIX:
    // Match against sourceNote & sourceChannel (NEVER channel==0 wildcard, NEVER transposed v.note)
    // so shared chord tones and octave-remapped voices release cleanly and independently!
    for (auto& v : mVoices) {
        if (!v.active || v.released) continue;
        if (v.source == kSrcReleaseNoise) continue;
        if (v.press == oldest && v.fromSequence == fromSequence && v.sourceNote == note && v.sourceChannel == channel) {
            if (v.source == kSrcDrum) continue;
            if ((v.source == kSrcUserPad || v.source == kSrcChromaticSample) && !v.sampleGated) continue;
            if (mSustainDown[fromSequence][channel & 15]) {
                v.sustained = true;
            } else {
                v.released = true;
                v.envStage = 3.0f;
                if (v.source == kSrcSampledGuitar) {
                    triggerReleaseNoise(v);
                }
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
    const GuitarBank* gbank = activeGuitarBank();
    const float attackSec = std::clamp(getParam(kInstAttackMs), 1.0f, 2000.0f) * 0.001f;
    const float decaySec = std::clamp(getParam(kInstDecayMs), 20.0f, 4000.0f) * 0.001f;
    const float sustainLvl = std::clamp(getParam(kInstSustain), 0.05f, 1.0f);
    const float releaseSec = std::clamp(getParam(kInstReleaseMs), 15.0f, 4000.0f) * 0.001f;

    if (v.source != kSrcGuitar && v.source != kSrcSampledGuitar && v.source != kSrcReleaseNoise &&
        v.source != kSrcDrum && v.source != kSrcUserPad) {
        if (v.envStage < 0.5f) {
            v.env += 1.0f / std::max(1.0f, attackSec * mSampleRate);
            if (v.env >= 1.0f) { v.env = 1.0f; v.envStage = 1.0f; }
        } else if (v.envStage < 1.5f) {
            v.env -= (1.0f - sustainLvl) / std::max(1.0f, decaySec * mSampleRate);
            if (v.env <= sustainLvl) { v.env = sustainLvl; v.envStage = 2.0f; }
        } else if (v.envStage > 2.5f) {
            v.env *= std::exp(-4.6f / std::max(1.0f, releaseSec * mSampleRate));
            if (v.env < 1e-4f) { v.active = false; l = r = 0.0f; return; }
        }
    }

    float sL = 0.0f, sR = 0.0f;
    const float pressMod = std::max(v.polyPressure, mChanPressure);

    switch (v.source) {
        case kSrcSampledGuitar:
        case kSrcReleaseNoise: {
            const GuitarRegion* reg = v.guitarRegion;
            if (!gbank || !reg || reg->pcmFrames < 2 ||
                static_cast<size_t>(reg->pcmOffset + reg->pcmFrames) > gbank->pcmSize()) {
                v.active = false;
                l = r = 0.0f;
                return;
            }
            const int16_t* pcm = gbank->pcmData() + reg->pcmOffset;
            const double N = static_cast<double>(reg->pcmFrames);
            // Continuous pitch bend without retriggering attack!
            const double step = (v.source == kSrcReleaseNoise)
                                        ? v.guitarBaseStep
                                        : (v.guitarBaseStep * static_cast<double>(pitchRatio));
            if (v.guitarPos >= N - 1.0) {
                if (v.source == kSrcSampledGuitar && reg->loopEnd > reg->loopStart && !v.released) {
                    const double loopLen = static_cast<double>(reg->loopEnd - reg->loopStart);
                    while (v.guitarPos >= static_cast<double>(reg->loopEnd)) v.guitarPos -= loopLen;
                } else {
                    v.active = false;
                    l = r = 0.0f;
                    return;
                }
            }
            // Seamless sustain loop wrap while held
            if (v.source == kSrcSampledGuitar && reg->loopEnd > reg->loopStart && !v.released &&
                v.guitarPos >= static_cast<double>(reg->loopEnd)) {
                const double loopLen = static_cast<double>(reg->loopEnd - reg->loopStart);
                while (v.guitarPos >= static_cast<double>(reg->loopEnd)) v.guitarPos -= loopLen;
            }

            // 4-point Hermite interpolation for clean continuous pitch-wheel glide
            const int64_t i1 = std::clamp<int64_t>(static_cast<int64_t>(v.guitarPos), 0, static_cast<int64_t>(reg->pcmFrames) - 2);
            const int64_t i0 = std::max<int64_t>(0, i1 - 1);
            const int64_t i2 = std::min<int64_t>(static_cast<int64_t>(reg->pcmFrames) - 1, i1 + 1);
            const int64_t i3 = std::min<int64_t>(static_cast<int64_t>(reg->pcmFrames) - 1, i1 + 2);
            const float f = static_cast<float>(v.guitarPos - static_cast<double>(i1));
            constexpr float inv32768 = 1.0f / 32768.0f;
            const float y0 = pcm[i0] * inv32768;
            const float y1 = pcm[i1] * inv32768;
            const float y2 = pcm[i2] * inv32768;
            const float y3 = pcm[i3] * inv32768;
            const float c0 = y1;
            const float c1 = 0.5f * (y2 - y0);
            const float c2 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3;
            const float c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2);
            float sig = ((c3 * f + c2) * f + c1) * f + c0;

            // Gentle tone knob shaping on magnetic pickup (zero aliasing, preserves pick transient)
            const float toneCut = 1800.0f + std::clamp(brightness + 0.15f * pressMod, 0.0f, 1.0f) * 9000.0f;
            const float toneA = std::clamp(kTwoPi * toneCut * mInvRate / (1.0f + kTwoPi * toneCut * mInvRate), 0.08f, 0.96f);
            v.guitarToneLp += toneA * (sig - v.guitarToneLp);
            sig = v.guitarToneLp;

            // Natural slow string energy decay during looped sustain, smooth palm-damp on release
            if (v.source == kSrcSampledGuitar) {
                if (!v.released) {
                    const float holdDecay = (reg->articulation == GuitarBank::kArticMuted)
                                                    ? 0.99975f
                                                    : (0.99993f + 0.000045f * sustainLvl);
                    v.env *= holdDecay;
                    if (muteAmt > 0.05f && reg->articulation != GuitarBank::kArticMuted) {
                        v.env *= (1.0f - muteAmt * 0.00028f);
                    }
                } else {
                    const float relTau = std::max(0.035f, releaseSec * 0.35f);
                    v.env *= std::exp(-4.6f / std::max(32.0f, relTau * mSampleRate));
                }
                if (v.env < 1e-4f) {
                    v.active = false;
                    l = r = 0.0f;
                    return;
                }
            }

            // Soft 1 ms attack anti-click guard
            const float edge = (v.age < 32) ? (static_cast<float>(v.age) / 32.0f) : 1.0f;
            sL = sR = sig * v.guitarGain * v.env * edge;
            v.guitarPos += step;
            break;
        }
        case kSrcGuitar:
        case kSrcBass: {
            const float targetDelay = std::clamp(mSampleRate / (v.baseFreq * pitchRatio),
                                                 4.0f, static_cast<float>(kMaxStringLen - 3));
            float readPos = static_cast<float>(v.stringPos) - targetDelay;
            while (readPos < 0.0f) readPos += static_cast<float>(kMaxStringLen);
            const int i0 = static_cast<int>(readPos) % kMaxStringLen;
            const int i1 = (i0 + 1) % kMaxStringLen;
            const float frac = readPos - std::floor(readPos);
            const float delayed = v.stringBuf[i0] + frac * (v.stringBuf[i1] - v.stringBuf[i0]);

            const float dampAlpha = std::clamp(0.18f + 0.72f * v.stringBright + 0.15f * pressMod,
                                               0.10f, 0.94f);
            v.stringLp += dampAlpha * (delayed - v.stringLp);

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
                v.phase += v.baseFreq * 0.5f * pitchRatio * mInvRate;
                if (v.phase >= 1.0f) v.phase -= 1.0f;
                sig = sig * 0.65f + std::sin(kTwoPi * v.phase) * v.velocity * v.env * 0.48f *
                                            std::exp(-static_cast<float>(v.age) * mInvRate * 0.9f);
            }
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
                               ? (v.padIdx == 0 ? &sset->chromatic : &sset->zones[v.padIdx-1])
                               : (v.padIdx < 16 ? &sset->pads[v.padIdx] : nullptr);
            }
            if (!slot || slot->frames <= 1 || slot->stereo.size() < static_cast<size_t>(slot->frames * 2)) {
                v.active = false;
                l = r = 0.0f;
                return;
            }
            const int64_t N = slot->frames;
            const double step = v.sampleStep * pitchRatio;
            const bool looping = v.sampleLoop && !v.released && N > 128;
            if (looping && !v.sampleReverse && v.samplePos >= N * 0.85) {
                const double blend = std::min(double(slot->crossfade), N * 0.14);
                v.samplePos = N * .15 + blend + std::fmod(v.samplePos - N * .85, N * .70 - blend);
            }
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
            if (looping) {
                const double loopStart = N * 0.15;
                const double loopEnd = N * 0.85;
                const double xfade = std::min(double(slot->crossfade), (loopEnd - loopStart) * 0.20);
                if (!v.sampleReverse && v.samplePos > loopEnd - xfade && v.samplePos < loopEnd) {
                    const float t = static_cast<float>((v.samplePos - (loopEnd - xfade)) / xfade);
                    const int64_t j0 = std::clamp<int64_t>(static_cast<int64_t>(loopStart + (v.samplePos - (loopEnd - xfade))), 0, N - 2);
                    aL = aL * (1.0f - t) + slot->stereo[2 * j0] * t;
                    aR = aR * (1.0f - t) + slot->stereo[2 * j0 + 1] * t;
                }
            }
            if (v.source == kSrcUserPad && v.released) {
                v.env *= std::exp(-4.6f / std::max(64.0f, releaseSec * mSampleRate));
                if (v.env < 1e-4f) { v.active = false; l = r = 0.0f; return; }
            }
            float edge = (v.age < 64) ? (static_cast<float>(v.age) / 64.0f) : 1.0f;
            if (slot->mapped) {
                const float fade = std::max(1, slot->fadeFrames);
                const double tail = v.sampleReverse ? v.samplePos : N - 1 - v.samplePos;
                edge = std::min(1.f, std::min(v.age / fade, float(tail / step / fade)));
                aL *= std::min(1.f, 1.f - slot->pan);
                aR *= std::min(1.f, 1.f + slot->pan);
            }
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
                case 0: {
                    const float pitch = 46.0f + 115.0f * std::exp(-t * 36.0f);
                    v.phase += pitch * mInvRate;
                    if (v.phase >= 1.0f) v.phase -= 1.0f;
                    const float env = std::exp(-t * 7.8f);
                    const float click = noise * std::exp(-t * 240.0f) * 0.35f;
                    sig = (std::sin(kTwoPi * v.phase) * 0.92f + click) * env;
                    if (env < 1e-4f) v.active = false;
                    break;
                }
                case 1: {
                    v.phase += (185.0f + 60.0f * std::exp(-t * 45.0f)) * mInvRate;
                    if (v.phase >= 1.0f) v.phase -= 1.0f;
                    const float body = std::sin(kTwoPi * v.phase) * std::exp(-t * 16.0f) * 0.55f;
                    v.lpState += 0.38f * (noise - v.lpState);
                    const float wires = (noise - v.lpState * 0.45f) * std::exp(-t * 11.5f) * 0.72f;
                    sig = body + wires;
                    if (t > 0.45f) v.active = false;
                    break;
                }
                case 2:
                case 3: {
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
                case 4:
                case 5: {
                    const float f0 = (v.padIdx == 4) ? 92.0f : 142.0f;
                    v.phase += (f0 + 48.0f * std::exp(-t * 28.0f)) * mInvRate;
                    if (v.phase >= 1.0f) v.phase -= 1.0f;
                    const float env = std::exp(-t * 6.5f);
                    sig = (std::sin(kTwoPi * v.phase) * 0.85f + noise * std::exp(-t * 120.0f) * 0.22f) * env;
                    if (env < 1e-4f) v.active = false;
                    break;
                }
                default: {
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
            const float t = static_cast<float>(v.age) * mInvRate;
            const int tex = v.padIdx - 8;
            float sigL = 0.0f, sigR = 0.0f;
            if (tex == 0) {
                const float dur = 0.65f;
                const float env = (t < dur) ? (t / dur) * (t / dur) : std::exp(-(t - dur) * 24.0f);
                v.phase += 220.0f * pitchRatio * mInvRate;
                v.phase2 += 330.0f * pitchRatio * mInvRate;
                if (v.phase >= 1.0f) v.phase -= 1.0f;
                if (v.phase2 >= 1.0f) v.phase2 -= 1.0f;
                sigL = (std::sin(kTwoPi * v.phase) + 0.5f * std::sin(kTwoPi * v.phase2)) * env * 0.5f;
                sigR = sigL * 0.92f;
                if (t > dur + 0.25f) v.active = false;
            } else if (tex == 1) {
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
            } else if (tex == 2) {
                const float env = std::exp(-t * 22.0f);
                const float n = nextRandSigned(v.rng);
                v.lpState += 0.22f * (n - v.lpState);
                v.phase += 246.94f * pitchRatio * mInvRate;
                if (v.phase >= 1.0f) v.phase -= 1.0f;
                sigL = sigR = (v.lpState * 0.7f + std::sin(kTwoPi * v.phase) * 0.4f) * env * 0.7f;
                if (env < 1e-4f) v.active = false;
            } else if (tex == 3) {
                const float dur = 0.85f;
                const float env = (t < dur) ? (t / dur) * (t / dur) : std::exp(-(t - dur) * 5.0f);
                const float n = nextRandSigned(v.rng);
                v.lpState += 0.42f * (n - v.lpState);
                sigL = (n - v.lpState) * env * 0.45f;
                sigR = -sigL * 0.85f;
                if (t > dur + 0.9f) v.active = false;
            } else {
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

    if (v.stealFadeLeft > 0) {
        const float fade = static_cast<float>(v.stealFadeLeft) / std::max(1, mSampleRate / 250);
        sL *= fade;
        sR *= fade;
        if (--v.stealFadeLeft == 0) v.active = false;
    }

    const float ang = (v.pan + 1.0f) * 0.25f * kPi;
    l = sL * std::cos(ang);
    r = sR * std::sin(ang);
}

void ShoegazeSynth::processSampledGuitarEffects(float dryL, float dryR, float& outL, float& outR, int patch) {
    const GuitarBank* gbank = activeGuitarBank();
    const float mod = mModWheelSmooth;
    const float driveParam = std::clamp(getParam(kInstDrive) + mod * 0.28f, 0.0f, 1.0f);
    const float cabTone = std::clamp(getParam(kInstCabTone) - mod * 0.12f, 0.08f, 0.98f);
    const float chorusDepth = std::clamp(getParam(kInstChorusDepth) + mod * 0.10f, 0.0f, 1.0f);
    const float chorusWet = std::clamp(getParam(kInstChorusWet) + mod * 0.10f, 0.0f, 1.0f);
    const float delayFb = std::clamp(getParam(kInstDelayFeedback), 0.0f, 0.80f);
    const float delayWet = std::clamp(getParam(kInstDelayWet) + mod * 0.08f, 0.0f, 1.0f);
    const float revDecay = std::clamp(getParam(kInstReverbDecay) + mod * 0.16f, 0.0f, 0.94f);
    const float revWet = std::clamp(getParam(kInstReverbWet) + mod * 0.28f, 0.0f, 1.0f);
    const float washBlend = std::clamp(getParam(kInstWashBlend) + mod * 0.42f, 0.0f, 1.0f);
    const float vocalSpace = std::clamp(getParam(kInstVocalSpace), 0.0f, 1.0f);
    const bool isWall = (patch == kPatchWallOfGuitars);

    // Smooth crossfade targets (eliminates clicks & hard routing flip at mod > 0.35!)
    const float preDriveTarget = std::clamp(getParam(kInstReverbPreDrive) + mod * 0.45f, 0.0f, 1.0f);
    const float ampBypassTarget = getParam(kInstAmpBypass) >= 0.5f ? 1.0f : 0.0f;
    const float ambBypassTarget = getParam(kInstAmbienceBypass) >= 0.5f ? 1.0f : 0.0f;
    const float rampA = 1.0f / std::max(1.0f, 0.015f * mSampleRate);
    mPreDriveMix += rampA * (preDriveTarget - mPreDriveMix);
    mAmpBypassMix += rampA * (ampBypassTarget - mAmpBypassMix);
    mAmbBypassMix += rampA * (ambBypassTarget - mAmbBypassMix);

    // Configure licensed Darwin's Cat Cabinet IRs (Wall of Guitars uses complementary L/R cabs!)
    if (gbank && gbank->irCount() > 0) {
        const int baseIr = std::clamp(static_cast<int>(std::lround(getParam(kInstCabIr))),
                                      0, gbank->irCount() - 1);
        const int irL = isWall ? GuitarBank::kIrRock4x12Grit : baseIr;
        const int irR = isWall ? GuitarBank::kIrRock2x12Tower : baseIr;
        mCabIrL.setIr(gbank->getIr(irL), mSampleRate);
        mCabIrR.setIr(gbank->getIr(irR), mSampleRate);
    }

    // Amp + Licensed Cabinet IR helper (Airwindows Drive/Density3 + clean 2x oversampled stage +
    // Darwin's Cat 1024-tap Cabinet IR, NO double cab lowpass filtering!)
    auto runAmpAndCab = [&](float inL, float inR, float& aL, float& aR) {
        float xL = inL;
        float xR = inR;
        if (driveParam > 0.01f) {
            // Stage 1: Airwindows Drive (L) & complementary Density3 + Drive (R for Wall of Guitars)
            // Gain-compensated so sweeping Drive adds harmonic saturation without blowing up headroom.
            const float preBoost = 0.72f + driveParam * 0.55f;
            float tmpL = xL * preBoost;
            float tmpR = xR * preBoost;
            float dL = tmpL, dR = tmpR;
            const double awDrive = std::clamp(0.14 + 0.62 * static_cast<double>(driveParam), 0.0, 0.85);
            const double awHp = isWall ? 0.24 : 0.16;
            const double awOut = 0.58 / (1.0 + 0.85 * static_cast<double>(driveParam));
            mAwDriveL.process(&tmpL, &tmpR, &dL, &dR, 1, awDrive, awHp, awOut, 1.0);
            if (isWall) {
                float densInL = 0.0f, densInR = dR;
                float densOutL = 0.0f, densOutR = dR;
                mAwDensityR.process(&densInL, &densInR, &densOutL, &densOutR, 1,
                                    0.28 + 0.28 * static_cast<double>(driveParam), 0.18, 0.72, 0.55);
                dR = densOutR;
            }
            // Stage 2: Clean 2x oversampled soft amp saturation with STRICTLY SEPARATED dry midpoint!
            const float prevInL = mDrivePrevInL;
            const float prevInR = mDrivePrevInR;
            mDrivePrevInL = dL;
            mDrivePrevInR = dR;
            const float stageDrive = driveParam * 0.45f;
            if (getParam(kInstQualityMode) >= 0.5f) {
                const float midL = 0.5f * (dL + prevInL);
                const float midR = 0.5f * (dR + prevInR);
                xL = 0.5f * (shapeFuzz(midL, stageDrive) + shapeFuzz(dL, stageDrive));
                xR = 0.5f * (shapeFuzz(midR, stageDrive) + shapeFuzz(dR, stageDrive));
            } else {
                xL = shapeFuzz(dL, stageDrive);
                xR = shapeFuzz(dR, stageDrive);
            }
        } else {
            mDrivePrevInL = inL;
            mDrivePrevInR = inR;
        }

        // Real Cabinet IR Convolution (Darwin's Cat 1024-tap zero-latency FFT convolver)
        // Normalized to leave healthy musical headroom before the safety ceiling.
        const float cabGain = isWall ? 0.44f : 0.48f;
        if (mCabIrL.hasIr() && mCabIrR.hasIr()) {
            aL = mCabIrL.processSample(xL) * cabGain;
            aR = mCabIrR.processSample(xR) * cabGain;
        } else {
            aL = xL * cabGain;
            aR = xR * cabGain;
        }

        // Dedicated post-cab DC blocker (ensures zero DC from asymmetric amp/IR stages)
        const float dcL = aL - mDriveDcX1L + 0.996f * mDriveDcY1L;
        mDriveDcX1L = aL;
        mDriveDcY1L = dcL;
        const float dcR = aR - mDriveDcX1R + 0.996f * mDriveDcY1R;
        mDriveDcX1R = aR;
        mDriveDcY1R = dcR;
        aL = dcL;
        aR = dcR;

        // Gentle tone presence trim (3.5 kHz .. 11 kHz — subtle darkness trim, NOT a second cab filter)
        const float fc = 3200.0f + cabTone * cabTone * 8200.0f;
        const float a = std::clamp(kTwoPi * fc * mInvRate / (1.0f + kTwoPi * fc * mInvRate), 0.18f, 0.96f);
        mToneLpL += a * (aL - mToneLpL);
        mToneLpR += a * (aR - mToneLpR);
        aL = mToneLpL;
        aR = mToneLpR;
    };

    // 1. Subtle Stereo Chorus (pre-amp/ambience, restrained by default)
    float chL = dryL, chR = dryR;
    if (chorusWet > 0.01f && chorusDepth > 0.01f) {
        mChorusL[mChorusWrite] = dryL;
        mChorusR[mChorusWrite] = dryR;
        const float lfoRate = (patch == kPatchGlideGuitar) ? 0.34f : 0.48f;
        mChorusPhase += lfoRate * mInvRate;
        if (mChorusPhase >= 1.0f) mChorusPhase -= 1.0f;
        const float modL = std::sin(kTwoPi * mChorusPhase);
        const float modR = std::sin(kTwoPi * mChorusPhase + 1.570796f);
        const float baseMs = 8.5f;
        const float spanMs = 3.8f * chorusDepth;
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
        const float cw = chorusWet * (1.0f - mAmbBypassMix);
        chL = dryL * (1.0f - 0.35f * cw) + wL * (0.45f * cw);
        chR = dryR * (1.0f - 0.35f * cw) + wR * (0.45f * cw);
    }

    // 2. Reverse Bloom / Zero-Lookahead Swell (4 overlapping Hann grains -> zero rhythmic stutter!)
    float bloomL = 0.0f, bloomR = 0.0f;
    if (patch == kPatchReverseBloom) {
        const bool bufferedRev = getParam(kInstReverseMode) >= 0.5f;
        if (bufferedRev) {
            const int G = std::min(kReverseGrainLen, static_cast<int>(std::lround(0.180 * mSampleRate)));
            const int B = G * 2;
            mRevGrainL[mRevGrainWrite] = chL;
            mRevGrainR[mRevGrainWrite] = chR;
            // 4 overlapping Hann-windowed reverse grains offset by G/4:
            // Sum of 4 Hann windows shifted by 1/4 period is identically 2.0 (zero stutter!).
            float accL = 0.0f, accR = 0.0f;
            for (int k = 0; k < 4; ++k) {
                const int pk = (mRevGrainWrite + (k * G) / 4) % G;
                const int rk = (mRevGrainWrite - 2 * pk + B) % B;
                const float wk = 0.5f * (1.0f - std::cos(kTwoPi * static_cast<float>(pk) / static_cast<float>(G)));
                accL += mRevGrainL[rk] * wk;
                accR += mRevGrainR[rk] * wk;
            }
            bloomL = accL * 0.5f;
            bloomR = accR * 0.5f;
            mRevGrainWrite = (mRevGrainWrite + 1) % B;
        } else {
            // Playable zero-lookahead swell behind preserved dry onset
            const float lvl = std::max(std::fabs(chL), std::fabs(chR));
            const float att = 1.0f / std::max(1.0f, 0.22f * mSampleRate);
            const float rel = 1.0f / std::max(1.0f, 0.45f * mSampleRate);
            mSwellEnv += (lvl > mSwellEnv ? att : rel) * (lvl - mSwellEnv);
            const float sw = std::clamp(mSwellEnv * 2.8f, 0.0f, 1.0f);
            bloomL = chL * sw * 0.85f;
            bloomR = chR * sw * 0.85f;
        }
    }

    // 3. Restrained Tempo-Synced Filtered Delay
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
        mDelayLpL += 0.24f * (delOutL - mDelayLpL);
        mDelayLpR += 0.24f * (delOutR - mDelayLpR);
        mDelayL[mDelayWrite] = clampFinite(chL + mDelayLpR * delayFb * 0.85f, -1.8f, 1.8f);
        mDelayR[mDelayWrite] = clampFinite(chR + mDelayLpL * delayFb * 0.85f, -1.8f, 1.8f);
        mDelayWrite = (mDelayWrite + 1) % kDelayBufLen;
    }

    // 4. Proven Airwindows Galactic Diffuse Reverb + Smooth Continuous Pre/Post Drive Blend
    // Compute Galactic diffuse wash from chorus + bloom + light delay feed.
    const float revInL = chL + bloomL * 0.75f + delOutL * delayWet * 0.55f;
    const float revInR = chR + bloomR * 0.75f + delOutR * delayWet * 0.55f;
    float galL = 0.0f, galR = 0.0f;
    // Map revDecay [0..1] -> Galactic Replace (lower replace = longer diffuse tail, 0.28..0.82 so tail always decays cleanly!)
    const double galReplace = std::clamp(0.84 - 0.54 * static_cast<double>(revDecay), 0.26, 0.86);
    const double galBright = std::clamp(0.28 + 0.44 * static_cast<double>(cabTone), 0.20, 0.78);
    const double galDetune = (patch == kPatchGlideGuitar || patch == kPatchReverseBloom) ? 0.22 : 0.14;
    const double galBigness = std::clamp(0.25 + 0.55 * static_cast<double>(revDecay), 0.20, 0.85);
    mGalactic.process(&revInL, &revInR, &galL, &galR, 1,
                      galReplace, galBright, galDetune, galBigness, 1.0, 1.0);

    // Smoothly blend how much diffuse wash enters BEFORE the amp+cab vs AFTER the amp+cab
    // (zero abrupt switch when sweeping Mod Wheel!).
    const float ambActive = 1.0f - mAmbBypassMix;
    const float preWashAmt = mPreDriveMix * revWet * ambActive * 0.55f;
    const float postWashAmt = (1.0f - 0.55f * mPreDriveMix) * revWet * ambActive * 0.85f;

    const float ampInL = chL + galL * preWashAmt + bloomL * (0.35f * mPreDriveMix * ambActive);
    const float ampInR = chR + galR * preWashAmt + bloomR * (0.35f * mPreDriveMix * ambActive);

    float ampL = 0.0f, ampR = 0.0f;
    runAmpAndCab(ampInL, ampInR, ampL, ampR);

    // Smooth true Amp+Cab bypass (lets user hear pure recorded guitar pickup!)
    const float coreL = ampL * (1.0f - mAmpBypassMix) + dryL * mAmpBypassMix;
    const float coreR = ampR * (1.0f - mAmpBypassMix) + dryR * mAmpBypassMix;

    // Independent clean attack, driven amp, and diffuse return levels (no mix-pumping RMS comp!)
    const float cleanAttackAmt = std::clamp((1.0f - washBlend) * 0.18f * (1.0f - driveParam * 0.65f), 0.0f, 0.22f);
    float mixL = coreL * (1.0f - cleanAttackAmt) + dryL * cleanAttackAmt +
                 (galL * postWashAmt + delOutL * delayWet * ambActive * 0.45f +
                  bloomL * (0.45f * (1.0f - mPreDriveMix) * ambActive)) *
                         (0.45f + 0.75f * washBlend);
    float mixR = coreR * (1.0f - cleanAttackAmt) + dryR * cleanAttackAmt +
                 (galR * postWashAmt + delOutR * delayWet * ambActive * 0.45f +
                  bloomR * (0.45f * (1.0f - mPreDriveMix) * ambActive)) *
                         (0.45f + 0.75f * washBlend);

    // 5. Vocal-Space EQ (only when amp/FX not bypassed; carves gentle 2.2 kHz vocal pocket + 95 Hz HPF)
    if (vocalSpace > 0.01f && mAmpBypassMix < 0.99f) {
        const float vs = vocalSpace * (1.0f - mAmpBypassMix);
        const float hpA = std::clamp(kTwoPi * 95.0f * mInvRate, 0.002f, 0.08f);
        mVocalHpL += hpA * (mixL - mVocalHpL);
        mVocalHpR += hpA * (mixR - mVocalHpR);
        const float hpL = mixL - mVocalHpL * vs * 0.55f;
        const float hpR = mixR - mVocalHpR * vs * 0.55f;

        const float f = std::clamp(2.0f * std::sin(kPi * 2200.0f * mInvRate), 0.05f, 0.65f);
        const float q = 0.72f;
        const float bpL = mVocalBpL1 + f * (hpL - mVocalBpL2 - q * mVocalBpL1);
        mVocalBpL2 += f * bpL;
        mVocalBpL1 = bpL;
        const float bpR = mVocalBpR1 + f * (hpR - mVocalBpR2 - q * mVocalBpR1);
        mVocalBpR2 += f * bpR;
        mVocalBpR1 = bpR;
        mixL = hpL - bpL * (0.30f * vs);
        mixR = hpR - bpR * (0.30f * vs);
    }

    // 6. Optional Level-Matched Audition (strict silence floor, bounded +/-9 dB, smooth gain)
    if (getParam(kInstLevelMatch) >= 0.5f) {
        const float dE = 0.5f * (dryL * dryL + dryR * dryR);
        const float wE = 0.5f * (mixL * mixL + mixR * mixR);
        const float envA = 1.0f / std::max(1.0f, 0.12f * mSampleRate);
        mDryMatchE += envA * (dE - mDryMatchE);
        mWetMatchE += envA * (wE - mWetMatchE);
        // Only update gain compensation when both signals exceed -50 dBFS (never boost silence!)
        float targetGain = mLevelMatchGain;
        if (mDryMatchE > 1e-5f && mWetMatchE > 1e-5f) {
            targetGain = std::clamp(std::sqrt(mDryMatchE / mWetMatchE), 0.35f, 2.82f);
        }
        mLevelMatchGain += (1.0f / std::max(1.0f, 0.08f * mSampleRate)) * (targetGain - mLevelMatchGain);
        mixL *= mLevelMatchGain;
        mixR *= mLevelMatchGain;
    } else {
        mLevelMatchGain += (1.0f / std::max(1.0f, 0.04f * mSampleRate)) * (1.0f - mLevelMatchGain);
        mixL *= mLevelMatchGain;
        mixR *= mLevelMatchGain;
    }

    // Transparent soft safety ceiling (unity below 0.90, smooth saturation only near full scale)
    auto softLimit = [](float x) -> float {
        if (!std::isfinite(x)) return 0.0f;
        const float ax = std::fabs(x);
        if (ax <= 0.88f) return x;
        const float excess = ax - 0.88f;
        const float limited = 0.88f + 0.11f * std::tanh(excess / 0.11f);
        return x < 0.0f ? -limited : limited;
    };
    outL = softLimit(mixL);
    outR = softLimit(mixR);
}

void ShoegazeSynth::processLegacyEffects(float dryL, float dryR, float& outL, float& outR, int patch) {
    // Used ONLY for non-guitar patches (Bass, Quiet Bridge, Vocal Haze, Room Kit)
    // and explicit legacy v0.14.0 guitar compat tracks (with dry/DC history fixed!).
    const float mod = mModWheelSmooth;
    const float driveParam = std::clamp(getParam(kInstDrive) + mod * 0.50f, 0.0f, 1.0f);
    const float cabTone = std::clamp(getParam(kInstCabTone) - mod * 0.14f, 0.08f, 0.98f);
    const float chorusDepth = std::clamp(getParam(kInstChorusDepth) + mod * 0.16f, 0.0f, 1.0f);
    const float chorusWet = std::clamp(getParam(kInstChorusWet) + mod * 0.14f, 0.0f, 1.0f);
    const float delayFb = std::clamp(getParam(kInstDelayFeedback), 0.0f, 0.85f);
    const float delayWet = std::clamp(getParam(kInstDelayWet) + mod * 0.12f, 0.0f, 1.0f);
    const float revDecay = std::clamp(getParam(kInstReverbDecay) + mod * 0.18f, 0.0f, 0.94f);
    const float revWet = std::clamp(getParam(kInstReverbWet) + mod * 0.28f, 0.0f, 1.0f);
    const float washBlend = std::clamp(getParam(kInstWashBlend) + mod * 0.45f, 0.0f, 1.0f);
    const float vocalSpace = std::clamp(getParam(kInstVocalSpace), 0.0f, 1.0f);

    float sigL = dryL, sigR = dryR;

    auto runReverb = [&](float inL, float inR, float& rL, float& rR) {
        const float fb = std::clamp(0.42f + 0.50f * revDecay, 0.35f, 0.93f);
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

    // Fixed oversampling midpoint using separated mDrivePrevInL/R!
    auto runDriveCab = [&](float inL, float inR, float& dL, float& dR) {
        const float prevInL = mDrivePrevInL;
        const float prevInR = mDrivePrevInR;
        mDrivePrevInL = inL;
        mDrivePrevInR = inR;
        if (driveParam > 0.01f) {
            if (getParam(kInstQualityMode) >= 0.5f) {
                const float midL = 0.5f * (inL + prevInL);
                const float midR = 0.5f * (inR + prevInR);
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
        const float fc = 900.0f + cabTone * cabTone * 6600.0f;
        const float a = std::clamp(kTwoPi * fc * mInvRate / (1.0f + kTwoPi * fc * mInvRate), 0.03f, 0.90f);
        mCabL1 += a * (dL - mCabL1);
        mCabL2 += a * (mCabL1 - mCabL2);
        mCabR1 += a * (dR - mCabR1);
        mCabR2 += a * (mCabR1 - mCabR2);
        dL = mCabL2;
        dR = mCabR2;
    };

    float chL = sigL, chR = sigR;
    if (chorusWet > 0.01f && chorusDepth > 0.01f) {
        mChorusL[mChorusWrite] = sigL;
        mChorusR[mChorusWrite] = sigR;
        mChorusPhase += 0.60f * mInvRate;
        if (mChorusPhase >= 1.0f) mChorusPhase -= 1.0f;
        const float dSamplesL = std::clamp((9.0f + 5.0f * chorusDepth * std::sin(kTwoPi * mChorusPhase)) * 0.001f * mSampleRate, 4.0f, 3800.0f);
        const float dSamplesR = std::clamp((9.0f + 5.0f * chorusDepth * std::sin(kTwoPi * mChorusPhase + 1.570796f)) * 0.001f * mSampleRate, 4.0f, 3800.0f);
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

    float delOutL = 0.0f, delOutR = 0.0f;
    if (delayWet > 0.01f || delayFb > 0.01f) {
        const float beatSec = 60.0f / std::max(30.0f, mBpm);
        const int dLenL = std::clamp(static_cast<int>(std::lround(beatSec * 0.75f * mSampleRate)), 64, kDelayBufLen - 2);
        const int dLenR = std::clamp(static_cast<int>(std::lround(beatSec * 0.50f * mSampleRate)), 64, kDelayBufLen - 2);
        delOutL = mDelayL[(mDelayWrite - dLenL + kDelayBufLen) % kDelayBufLen];
        delOutR = mDelayR[(mDelayWrite - dLenR + kDelayBufLen) % kDelayBufLen];
        mDelayLpL += 0.28f * (delOutL - mDelayLpL);
        mDelayLpR += 0.28f * (delOutR - mDelayLpR);
        mDelayL[mDelayWrite] = clampFinite(chL + mDelayLpR * delayFb, -2.0f, 2.0f);
        mDelayR[mDelayWrite] = clampFinite(chR + mDelayLpL * delayFb, -2.0f, 2.0f);
        mDelayWrite = (mDelayWrite + 1) % kDelayBufLen;
    }

    float dL = 0.0f, dR = 0.0f;
    runDriveCab(chL, chR, dL, dR);
    float rL = 0.0f, rR = 0.0f;
    runReverb(dL + delOutL * delayWet, dR + delOutR * delayWet, rL, rR);
    float wetL = dL + delOutL * delayWet * 0.60f + rL * revWet * 0.85f;
    float wetR = dR + delOutR * delayWet * 0.60f + rR * revWet * 0.85f;
    float mixL = dryL * (1.0f - washBlend * 0.75f) + wetL * (0.35f + 0.65f * washBlend);
    float mixR = dryR * (1.0f - washBlend * 0.75f) + wetR * (0.35f + 0.65f * washBlend);

    if (vocalSpace > 0.01f && patch != kPatchAnchorBass) {
        const float hpA = std::clamp(kTwoPi * 110.0f * mInvRate, 0.002f, 0.1f);
        mVocalHpL += hpA * (mixL - mVocalHpL);
        mVocalHpR += hpA * (mixR - mVocalHpR);
        mixL -= mVocalHpL * vocalSpace * 0.55f;
        mixR -= mVocalHpR * vocalSpace * 0.55f;
    }

    outL = clampFinite(std::tanh(mixL * 0.92f) * 0.96f, -0.99f, 0.99f);
    outR = clampFinite(std::tanh(mixR * 0.92f) * 0.96f, -0.99f, 0.99f);
}

void ShoegazeSynth::processEffects(float dryL, float dryR, float& outL, float& outR) {
    const int patch = static_cast<int>(std::lround(getParam(kInstPatch)));
    const bool isGuitarPatch = (patch >= kPatchGlassStrum && patch <= kPatchWallOfGuitars);
    const bool useLegacy = getParam(kInstGuitarEngine) >= 0.5f;
    if (isGuitarPatch && !useLegacy) {
        processSampledGuitarEffects(dryL, dryR, outL, outR, patch);
    } else {
        processLegacyEffects(dryL, dryR, outL, outR, patch);
    }
}

void ShoegazeSynth::processSingleSample(float& outL, float& outR) {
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
    releaseSequenceVoices();
    mPitchBendTarget = 0.0f;
    mPitchBendSmooth = 0.0f;
    mModWheelTarget = 0.0f;
    mModWheelSmooth = 0.0f;
    mChanPressure = 0.0f;
    mSustainDown[1] = {};
    if (!seq || seq->events.empty()) return;

    for (const MidiEvent& ev : seq->events) {
        if (ev.frame > pos) break;
        if (ev.type == kMidiControlChange || ev.type == kMidiPitchBend ||
            ev.type == kMidiChannelPressure || ev.type == kMidiParamSet) {
            handleEventInternal(ev, true);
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
        // Release ONLY sequence voices across loop wrap, preserving live held chords!
        releaseSequenceVoices();
        chaseSequenceState(seq, loopStart);
        renderScheduled(seq, loopStart, frames - head, outStereo + 2 * head, accumulate, -1, -1, false);
        return;
    }

    if (seekJustHappened || (mLastSeqPos >= 0 && pos != mLastSeqPos)) {
        chaseSequenceState(seq, pos);
    }

    const auto& evs = seq->events;
    auto it = std::lower_bound(evs.begin(), evs.end(), pos,
                               [](const MidiEvent& e, int64_t f) { return e.frame < f; });
    int done = 0;
    while (done < frames) {
        const int64_t curFrame = pos + done;
        while (it != evs.end() && it->frame <= curFrame) {
            handleEventInternal(*it, true);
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
