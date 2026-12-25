#pragma once

#include <array>
#include <atomic>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

// Real-time-safe Sampled Electric Guitar Bank (NSGB + external SFZ subset)
// and Zero-Latency 1024-Tap Hybrid Partitioned FFT Cabinet IR Convolver.
//
// Zero heap allocations, zero locks, zero file I/O during audio rendering.
// Bank loading happens off the audio thread (app startup / control thread / test setup).

struct GuitarRegion {
    uint8_t bankId = 0;        // 0=Shinyguitar Pickup, 1=Green Gretsch, 2=Black Hofner
    uint8_t articulation = 0;  // 0=Sustain, 1=Muted/Staccato, 2=ReleaseNoise
    uint8_t rootNote = 60;
    uint8_t loKey = 28;
    uint8_t hiKey = 96;
    uint8_t loVel = 1;
    uint8_t hiVel = 127;
    uint8_t rrIndex = 0;
    uint32_t pcmOffset = 0;
    uint32_t pcmFrames = 0;
    uint32_t loopStart = 0;
    uint32_t loopEnd = 0;
    float gainLinear = 1.0f;
    float tuneCents = 0.0f;
};

struct CabinetIrData {
    static constexpr int kTapCount = 1024;
    uint32_t irId = 0;
    float gainLinear = 1.0f;
    std::string name;
    std::array<float, kTapCount> taps{};
};

class GuitarBank {
public:
    static constexpr uint8_t kBankShinyPickup = 0;
    static constexpr uint8_t kBankGreenGretsch = 1;
    static constexpr uint8_t kBankBlackHofner = 2;

    static constexpr uint8_t kArticSustain = 0;
    static constexpr uint8_t kArticMuted = 1;
    static constexpr uint8_t kArticRelease = 2;

    static constexpr int kIrOrangeDark = 0;
    static constexpr int kIrRock4x12Grit = 1;
    static constexpr int kIrRock2x12Tower = 2;
    static constexpr int kIrRock4x12Shine = 3;

    bool loadFromMemory(const uint8_t* data, size_t size, std::string& errOut);
    bool loadFromFile(const std::string& path, std::string& errOut);
    // External SFZ subset loader (supports lokey/hikey/lovel/hivel/pitch_keycenter/
    // seq_position/trigger=release/loop_start/loop_end/volume/tune; reports unsupported opcodes).
    bool loadFromSfzFile(const std::string& sfzPath, uint8_t targetBankId,
                         std::string& reportOut, std::string& errOut);

    bool isLoaded() const { return !mRegions.empty() && !mPcm.empty(); }
    int sampleRate() const { return mSampleRate; }
    int irSampleRate() const { return mIrSampleRate; }
    const std::string& packName() const { return mPackName; }
    const std::string& lastStatus() const { return mLastStatus; }
    int regionCount() const { return static_cast<int>(mRegions.size()); }
    int irCount() const { return static_cast<int>(mIrs.size()); }
    const int16_t* pcmData() const { return mPcm.data(); }
    size_t pcmSize() const { return mPcm.size(); }

    // RT-safe region lookup (zero allocation, deterministic round-robin).
    const GuitarRegion* findRegion(uint8_t bankId, uint8_t articulation,
                                   uint8_t note, uint8_t velocity,
                                   uint32_t rrCounter) const;

    const CabinetIrData* getIr(int index) const;

    // Shared process-wide read-only bank pointer (published once on startup / pack reload).
    // Retired banks are retained in a small static vector for process lifetime so RT threads
    // never read freed memory.
    static const GuitarBank* shared();
    static bool loadSharedFromMemory(const uint8_t* data, size_t size, std::string& errOut);
    static bool loadSharedFromFile(const std::string& path, std::string& errOut);
    static std::string sharedStatus();

private:
    int mSampleRate = 32000;
    int mIrSampleRate = 48000;
    std::string mPackName;
    std::string mLastStatus = "unloaded";
    std::vector<GuitarRegion> mRegions;
    std::vector<CabinetIrData> mIrs;
    std::vector<int16_t> mPcm;
};

// Zero-latency 1024-tap mono Cabinet IR Convolver (64-tap direct FIR head +
// 15x64-sample frequency-domain partitioned overlap-add tail using 128-pt radix-2 FFT).
// Strictly RT-safe: fixed arrays, zero allocations, zero locks.
class CabinetIrConvolver {
public:
    static constexpr int kBlock = 64;
    static constexpr int kFftSize = 128;
    static constexpr int kBins = kFftSize / 2 + 1;  // 65
    static constexpr int kParts = 15;               // 15 * 64 = 960 tail taps (+ 64 direct = 1024)

    CabinetIrConvolver();
    void reset();
    void setIr(const CabinetIrData* ir, int hostSampleRate);
    bool hasIr() const { return mLoaded; }

    // Process one sample with zero algorithmic latency.
    float processSample(float x);

private:
    struct Complex {
        float r = 0.0f;
        float i = 0.0f;
    };

    static void fft128(Complex* buf, bool inverse);
    void computeTailBlock();

    bool mLoaded = false;
    uint32_t mCurrentIrId = 0xFFFFFFFFu;
    int mPreparedRate = 48000;

    // Direct 64-tap head
    std::array<float, kBlock> mHeadTaps{};
    std::array<float, kBlock> mDirectHist{};
    int mDirectIdx = 0;

    // Frequency-domain IR partitions (1..15)
    std::array<std::array<Complex, kBins>, kParts> mIrSpec{};
    // Frequency-domain input history ring (15 recent 64-sample input blocks)
    std::array<std::array<Complex, kBins>, kParts> mFdl{};
    int mFdlPos = 0;

    // Block accumulator & overlap-add output
    std::array<float, kBlock> mInBlock{};
    std::array<float, kBlock> mOutBlock{};
    std::array<float, kBlock> mOverlap{};
    std::array<Complex, kFftSize> mScratch{};
    int mBlockPos = 0;
};
