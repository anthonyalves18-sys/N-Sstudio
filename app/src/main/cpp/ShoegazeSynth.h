#pragma once

#include <array>
#include <atomic>
#include <cstdint>
#include <memory>

#include "GuitarBank.h"
#include "MidiTypes.h"
#include "vendor/airwindows/AirwindowsDSP.h"

// Native real-time-safe NôS Studio Instrument Engine & Sequencer.
//
// v0.15.0 replaces the four synthetic guitar presets (Glass Strum, Glide Guitar,
// Reverse Bloom, Wall of Guitars) with licensed recorded electric guitar
// multisamples (Karoryfer Shinyguitar Pickup + Black & Green Guitars),
// Airwindows Drive/Density3 amp saturation, zero-latency 1024-tap Darwin's Cat
// cabinet IR convolution, and Airwindows Galactic diffuse reverb.
// Legacy v0.14.0 waveguide playback is preserved strictly for older projects
// tagged with kInstGuitarEngine == 1.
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
    void setGuitarBank(const GuitarBank* bank);

    // Real-time event handling (called at exact sub-burst sample boundaries).
    void handleEvent(const MidiEvent& ev);
    void allNotesOff();
    void releaseSequenceVoices();  // releases scheduled sequence voices without killing live held chords
    void panic();                  // immediate voice release + clears FX delay/reverb/reverse tails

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
        kSrcGuitar = 0,            // Legacy v0.14.0 waveguide (compat projects only)
        kSrcBass = 1,
        kSrcEpiano = 2,
        kSrcPad = 3,
        kSrcChromaticSample = 4,
        kSrcDrum = 5,
        kSrcTexturePad = 6,
        kSrcUserPad = 7,
        kSrcSampledGuitar = 8,     // v0.15.0 licensed electric guitar multisample
        kSrcReleaseNoise = 9,      // v0.15.0 recorded string release transient
    };

    struct Voice {
        bool active = false;
        bool released = false;
        bool sustained = false;
        uint64_t press = 0;
        bool fromSequence = false;
        uint8_t source = kSrcSampledGuitar;
        uint8_t note = 60;           // sounding pitch
        uint8_t sourceNote = 60;     // triggering key pitch (for exact Note-Off pairing!)
        uint8_t channel = 0;         // sounding channel
        uint8_t sourceChannel = 0;   // triggering channel (no ch 0 wildcard!)
        uint8_t stringIdx = 0;       // 0..5 for guitar string allocation
        uint8_t padIdx = 0;          // 0..15 for drum/pad voices
        uint8_t chokeGroup = 0;
        float velocity = 0.8f;
        float polyPressure = 0.0f;
        float env = 0.0f;
        float envStage = 0.0f;       // 0=attack, 1=decay, 2=sustain, 3=release
        float pan = 0.0f;
        float phase = 0.0f;
        float phase2 = 0.0f;
        float phase3 = 0.0f;
        float lpState = 0.0f;
        float lpState2 = 0.0f;
        float hpState = 0.0f;
        float dcX = 0.0f;
        float dcY = 0.0f;
        int delayCountdown = 0;      // strum / dual-take spread delay in samples
        int stealFadeLeft = 0;
        int age = 0;
        uint64_t order = 0;
        uint32_t rng = 1;

        // Sampled electric guitar playback state (zero heap alloc)
        const GuitarRegion* guitarRegion = nullptr;
        uint8_t guitarBankId = 0;
        double guitarPos = 0.0;
        double guitarBaseStep = 1.0;
        float guitarGain = 1.0f;
        float guitarToneLp = 0.0f;

        // Legacy Karplus-Strong / Bass waveguide state (preallocated, zero heap alloc)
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

    static float nextRandSigned(uint32_t& s);
    const GuitarBank* activeGuitarBank() const;

    void handleEventInternal(const MidiEvent& ev, bool fromSequence);
    void triggerNoteOn(uint8_t channel, uint8_t note, float velocity, bool fromSequence);
    void triggerNoteOff(uint8_t channel, uint8_t note, bool fromSequence);
    void triggerSingleVoice(uint8_t channel, uint8_t sourceNote, uint8_t soundNote, float velocity,
                            uint8_t source, uint8_t stringIdx, int strumDelaySamples,
                            float panOffset, uint8_t padIdx, bool fromSequence,
                            uint8_t guitarBankId = 0, uint8_t guitarArtic = 0);
    void triggerReleaseNoise(const Voice& releasedVoice);
    int allocateVoice(uint8_t source, uint8_t stringIdx, uint8_t note, bool isGuitar);
    void initGuitarString(Voice& v, float freq, float velocity, float brightness, float muteAmt);
    void processSingleSample(float& outL, float& outR);
    void renderVoiceSample(Voice& v, float pitchRatio, float brightness, float muteAmt,
                           float& l, float& r);
    void processEffects(float dryL, float dryR, float& outL, float& outR);
    void processSampledGuitarEffects(float dryL, float dryR, float& outL, float& outR, int patch);
    void processLegacyEffects(float dryL, float dryR, float& outL, float& outR, int patch);
    void resetFxBuffers();

    // Parameters (atomic array for lock-free updates)
    std::array<std::atomic<float>, kInstParamCount> mParams{};
    std::atomic<uint32_t> mSeed{0x5EED140u};
    std::atomic<const InstrumentSampleSet*> mSamples{nullptr};
    std::atomic<const GuitarBank*> mGuitarBankOverride{nullptr};

    int mSampleRate = 48000;
    float mInvRate = 1.0f / 48000.0f;
    float mBpm = 120.0f;
    uint64_t mVoiceOrder = 1;
    uint32_t mStrumRng = 0x5EED140u;
    uint32_t mRrCounter = 0;
    int mStrumToggle = 0;

    // Live controller state (callback owned)
    std::array<unsigned, 128> mAlternates{};
    uint64_t mPress = 0;
    std::array<std::array<bool, 16>, 2> mSustainDown{};
    float mPitchBendTarget = 0.0f;  // -1..1
    float mPitchBendSmooth = 0.0f;
    float mModWheelTarget = 0.0f;   // 0..1 (clean -> swelling filtered wash)
    float mModWheelSmooth = 0.0f;
    float mChanPressure = 0.0f;     // 0..1
    float mLastPeak = 0.0f;

    // Smooth routing / bypass / level-match state
    float mPreDriveMix = 0.0f;
    float mAmpBypassMix = 0.0f;
    float mAmbBypassMix = 0.0f;
    float mLevelMatchGain = 1.0f;
    float mDryMatchE = 0.0f;
    float mWetMatchE = 0.0f;

    // Preallocated voice pool
    std::array<Voice, kMaxVoices> mVoices{};

    // Proven v0.15.0 DSP cores (fixed storage, zero alloc in render)
    CabinetIrConvolver mCabIrL;
    CabinetIrConvolver mCabIrR;
    airwindows::GalacticCore mGalactic;
    airwindows::DriveCore mAwDriveL;
    airwindows::DriveCore mAwDriveR;
    airwindows::Density3Core mAwDensityR;

    // Legacy / shared FX buffers (all fixed-size, zero heap allocations)
    std::array<float, 1024> mWallDelayL{};
    std::array<float, 1024> mWallDelayR{};
    int mWallWrite = 0;

    // Buffered Reverse Bloom (4 overlapping Hann-windowed 180ms reverse grains -> zero stutter!)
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

    // Legacy 4-comb + 2-allpass reverb (used only for non-guitar / legacy compat)
    static constexpr int kCombCount = 4;
    std::array<std::array<float, kRevBufLen>, kCombCount> mCombL{};
    std::array<std::array<float, kRevBufLen>, kCombCount> mCombR{};
    std::array<int, kCombCount> mCombIdxL{};
    std::array<int, kCombCount> mCombIdxR{};
    std::array<float, kCombCount> mCombLpL{};
    std::array<float, kCombCount> mCombLpR{};
    std::array<float, 1024> mAp1L{}, mAp1R{}, mAp2L{}, mAp2R{};
    int mAp1Idx = 0, mAp2Idx = 0;

    // Separated dry previous input vs DC-blocker history (fixes v0.14.0 unstable midpoint feedback!)
    float mDrivePrevInL = 0.0f, mDrivePrevInR = 0.0f;
    float mDriveDcX1L = 0.0f, mDriveDcY1L = 0.0f;
    float mDriveDcX1R = 0.0f, mDriveDcY1R = 0.0f;
    float mToneLpL = 0.0f, mToneLpR = 0.0f;
    float mCabL1 = 0.0f, mCabL2 = 0.0f;
    float mCabR1 = 0.0f, mCabR2 = 0.0f;
    float mVocalHpL = 0.0f, mVocalHpR = 0.0f;
    float mVocalBpL1 = 0.0f, mVocalBpL2 = 0.0f;
    float mVocalBpR1 = 0.0f, mVocalBpR2 = 0.0f;
    float mWetRms = 0.1f, mDryRms = 0.1f;

    int64_t mLastSeqPos = -1;
};
