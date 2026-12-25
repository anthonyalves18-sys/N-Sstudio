#pragma once

#include <array>
#include <atomic>
#include <cstdint>
#include <memory>

#include "MidiTypes.h"

// Native real-time-safe Shoegaze Instrument Synth & Sequencer.
//
// Zero heap allocations, zero mutexes, zero I/O inside handleEvent() / render().
// Identical instance code runs in both AudioEngine (live callback) and
// Mixdown.cpp (offline export / freeze / stem bounce) for strict audio parity.

class ShoegazeSynth {
public:
    static constexpr int kMaxVoices = 24;
    static constexpr int kLowLatencyVoices = 16;
    static constexpr int kMaxStringLen = 2048;   // supports down to ~23.4 Hz at 48 kHz
    static constexpr int kChorusBufLen = 4096;
    static constexpr int kDelayBufLen = 96000;   // up to 2.0 s at 48 kHz
    static constexpr int kRevBufLen = 8192;
    static constexpr int kReverseGrainLen = 8640; // 180 ms at 48 kHz

    ShoegazeSynth();

    void prepare(int sampleRate, float bpm = 120.0f);
    void setTempo(float bpm);

    // Control-side / automation parameter writes (lock-free safe).
    void setParams(const InstrumentPatchParams& p);
    void setParam(int index, float value);
    float getParam(int index) const;
    void setSampleSet(const InstrumentSampleSet* samples);

    // Real-time event handling (called at exact sub-burst sample boundaries).
    void handleEvent(const MidiEvent& ev);
    void allNotesOff();
    void panic();  // immediate voice release + clears FX delay/reverb/reverse tails

    // Renders `frames` stereo interleaved samples into `outStereo` (accumulating
    // when accumulate=true, overwriting when false). Strictly RT-safe.
    void render(float* outStereo, int frames, bool accumulate = true);

    // Scheduled sequence playback over [pos, pos + frames) with optional loop wrap.
    void renderScheduled(const MidiSequence* seq, int64_t pos, int frames,
                         float* outStereo, bool accumulate = true,
                         int64_t loopStart = -1, int64_t loopEnd = -1,
                         bool seekJustHappened = false);

    // Reconstructs CC/PitchBend/Sustain state at timeline frame `pos` on seek.
    void chaseSequenceState(const MidiSequence* seq, int64_t pos);

    // Reported latency in samples (0 in zero-lookahead modes, 180ms grain in
    // buffered Reverse Bloom mode when reverseMode >= 0.5).
    int latencyFrames() const;

    int activeVoiceCount() const;
    float lastPeak() const { return mLastPeak; }

private:
    enum VoiceSource : uint8_t {
        kSrcGuitar = 0,
        kSrcBass = 1,
        kSrcEpiano = 2,
        kSrcPad = 3,
        kSrcChromaticSample = 4,
        kSrcDrum = 5,
        kSrcTexturePad = 6,
        kSrcUserPad = 7,
    };

    struct Voice {
        bool active = false;
        bool released = false;
        bool sustained = false;
        uint8_t source = kSrcGuitar;
        uint8_t note = 60;
        uint8_t channel = 0;
        uint8_t stringIdx = 0;    // 0..5 for guitar string allocation
        uint8_t padIdx = 0;       // 0..15 for drum/pad voices
        uint8_t chokeGroup = 0;
        float velocity = 0.8f;
        float polyPressure = 0.0f;
        float env = 0.0f;
        float envStage = 0.0f;    // 0=attack, 1=decay, 2=sustain, 3=release
        float pan = 0.0f;
        float phase = 0.0f;
        float phase2 = 0.0f;
        float phase3 = 0.0f;
        float lpState = 0.0f;
        float lpState2 = 0.0f;
        float hpState = 0.0f;
        float dcX = 0.0f;
        float dcY = 0.0f;
        int delayCountdown = 0;   // strum spread delay in samples
        int stealFadeLeft = 0;
        int age = 0;
        uint64_t order = 0;
        uint32_t rng = 1;

        // Karplus-Strong / waveguide state (preallocated, zero heap alloc)
        std::array<float, kMaxStringLen> stringBuf{};
        int stringPos = 0;
        int stringLen = 100;
        float stringLp = 0.0f;
        float stringBright = 0.5f;
        float baseFreq = 220.0f;

        // Sampler playback state
        double samplePos = 0.0;
        double sampleStep = 1.0;
        bool sampleReverse = false;
        bool sampleLoop = false;
        bool sampleGated = true;

        // Drum synth state
        float drumPitch = 100.0f;
        float drumNoiseEnv = 0.0f;
    };

    // Deterministic SplitMix32 PRNG (seeded per track / gesture for exact parity)
    static float nextRandSigned(uint32_t& s);

    void triggerNoteOn(uint8_t channel, uint8_t note, float velocity);
    void triggerNoteOff(uint8_t channel, uint8_t note);
    void triggerSingleVoice(uint8_t channel, uint8_t note, float velocity,
                            uint8_t source, uint8_t stringIdx, int strumDelaySamples,
                            float panOffset, uint8_t padIdx = 0);
    int allocateVoice(uint8_t source, uint8_t stringIdx, uint8_t note, bool isGuitar);
    void initGuitarString(Voice& v, float freq, float velocity, float brightness, float muteAmt);
    void processSingleSample(float& outL, float& outR);
    void renderVoiceSample(Voice& v, float pitchRatio, float brightness, float muteAmt,
                           float& l, float& r);
    void processEffects(float dryL, float dryR, float& outL, float& outR);
    void resetFxBuffers();

    // Parameters (atomic array for lock-free updates)
    std::array<std::atomic<float>, kInstParamCount> mParams{};
    std::atomic<uint32_t> mSeed{0x5EED140u};
    std::atomic<const InstrumentSampleSet*> mSamples{nullptr};

    int mSampleRate = 48000;
    float mInvRate = 1.0f / 48000.0f;
    float mBpm = 120.0f;
    uint64_t mVoiceOrder = 1;
    uint32_t mStrumRng = 0x5EED140u;
    int mStrumToggle = 0;

    // Live controller state (callback owned)
    bool mSustainDown = false;
    float mPitchBendTarget = 0.0f;  // -1..1
    float mPitchBendSmooth = 0.0f;
    float mModWheelTarget = 0.0f;   // 0..1 (clean -> swelling distorted wash)
    float mModWheelSmooth = 0.0f;
    float mChanPressure = 0.0f;     // 0..1
    float mLastPeak = 0.0f;

    // Preallocated voice pool
    std::array<Voice, kMaxVoices> mVoices{};

    // FX state (all fixed-size, zero heap allocations)
    // Wall of Guitars dual-take micro-delay
    std::array<float, 1024> mWallDelayL{};
    std::array<float, 1024> mWallDelayR{};
    int mWallWrite = 0;

    // Buffered Reverse Bloom (dual overlapping Hann-windowed 180ms reverse grains)
    std::array<float, kReverseGrainLen * 2> mRevGrainL{};
    std::array<float, kReverseGrainLen * 2> mRevGrainR{};
    int mRevGrainWrite = 0;
    float mSwellEnv = 0.0f;

    // Stereo Chorus
    std::array<float, kChorusBufLen> mChorusL{};
    std::array<float, kChorusBufLen> mChorusR{};
    int mChorusWrite = 0;
    float mChorusPhase = 0.0f;

    // Tempo-synced filtered Stereo Delay
    std::array<float, kDelayBufLen> mDelayL{};
    std::array<float, kDelayBufLen> mDelayR{};
    int mDelayWrite = 0;
    float mDelayLpL = 0.0f;
    float mDelayLpR = 0.0f;

    // 4-comb + 2-allpass Dark Hall / Shoegaze Bloom Reverb
    static constexpr int kCombCount = 4;
    std::array<std::array<float, kRevBufLen>, kCombCount> mCombL{};
    std::array<std::array<float, kRevBufLen>, kCombCount> mCombR{};
    std::array<int, kCombCount> mCombIdxL{};
    std::array<int, kCombCount> mCombIdxR{};
    std::array<float, kCombCount> mCombLpL{};
    std::array<float, kCombCount> mCombLpR{};
    std::array<float, 1024> mAp1L{}, mAp1R{}, mAp2L{}, mAp2R{};
    int mAp1Idx = 0, mAp2Idx = 0;

    // Cabinet tone 2-pole filter & Vocal-space mid-carve biquad state
    float mCabL1 = 0.0f, mCabL2 = 0.0f;
    float mCabR1 = 0.0f, mCabR2 = 0.0f;
    float mVocalHpL = 0.0f, mVocalHpR = 0.0f;
    float mVocalBpL1 = 0.0f, mVocalBpL2 = 0.0f;
    float mVocalBpR1 = 0.0f, mVocalBpR2 = 0.0f;
    float mDriveDcX1L = 0.0f, mDriveDcY1L = 0.0f;
    float mDriveDcX1R = 0.0f, mDriveDcY1R = 0.0f;
    float mWetRms = 0.1f, mDryRms = 0.1f;

    // Sequence playback cursor bookkeeping
    int64_t mLastSeqPos = -1;
};
