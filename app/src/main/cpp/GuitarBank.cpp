#include "GuitarBank.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <fstream>
#include <mutex>
#include <sstream>

#include "WavFile.h"

namespace {

constexpr float kPi = 3.14159265358979323846f;

uint32_t readU32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

float readF32(const uint8_t* p) {
    uint32_t u = readU32(p);
    float f = 0.0f;
    std::memcpy(&f, &u, sizeof(float));
    return f;
}

uint32_t calcCrc32(const uint8_t* data, size_t len) {
    static uint32_t table[256];
    static bool init = false;
    if (!init) {
        for (uint32_t i = 0; i < 256; ++i) {
            uint32_t c = i;
            for (int k = 0; k < 8; ++k) {
                c = (c & 1u) ? (0xEDB88320u ^ (c >> 1)) : (c >> 1);
            }
            table[i] = c;
        }
        init = true;
    }
    uint32_t crc = 0xFFFFFFFFu;
    for (size_t i = 0; i < len; ++i) {
        crc = table[(crc ^ data[i]) & 0xFFu] ^ (crc >> 8);
    }
    return crc ^ 0xFFFFFFFFu;
}

std::atomic<const GuitarBank*> gSharedBank{nullptr};
std::mutex gBankMutex;
std::vector<std::unique_ptr<GuitarBank>> gRetainedBanks;
std::string gSharedStatus = "not loaded";

}  // namespace

bool GuitarBank::loadFromMemory(const uint8_t* data, size_t size, std::string& errOut) {
    if (!data || size < 64) {
        errOut = "Guitar pack too small or empty";
        mLastStatus = errOut;
        return false;
    }
    if (std::memcmp(data, "NSGB", 4) != 0) {
        errOut = "Invalid guitar pack header (expected NSGB)";
        mLastStatus = errOut;
        return false;
    }
    const uint32_t version = readU32(data + 4);
    if (version != 1) {
        errOut = "Unsupported guitar pack version " + std::to_string(version);
        mLastStatus = errOut;
        return false;
    }
    const uint32_t sr = readU32(data + 8);
    const uint32_t irSr = readU32(data + 12);
    const uint32_t regionCount = readU32(data + 16);
    const uint32_t irCount = readU32(data + 20);
    const uint32_t pcmSamples = readU32(data + 24);
    const uint32_t expectedCrc = readU32(data + 32);

    if (sr < 8000 || sr > 192000 || irSr < 8000 || irSr > 192000 ||
        regionCount == 0 || regionCount > 4096 || irCount > 64) {
        errOut = "Corrupt guitar pack metadata";
        mLastStatus = errOut;
        return false;
    }

    const size_t regBytes = static_cast<size_t>(regionCount) * 40;
    const size_t irDescBytes = static_cast<size_t>(irCount) * 44;
    const size_t irTapBytes = static_cast<size_t>(irCount) * CabinetIrData::kTapCount * sizeof(float);
    const size_t pcmBytes = static_cast<size_t>(pcmSamples) * sizeof(int16_t);
    const size_t expectedSize = 64 + regBytes + irDescBytes + irTapBytes + pcmBytes;
    if (size < expectedSize) {
        errOut = "Truncated guitar pack (expected " + std::to_string(expectedSize) +
                 " bytes, got " + std::to_string(size) + ")";
        mLastStatus = errOut;
        return false;
    }

    const uint32_t actualCrc = calcCrc32(data + 64, expectedSize - 64);
    if (actualCrc != expectedCrc) {
        errOut = "Guitar pack CRC32 mismatch (corrupt archive)";
        mLastStatus = errOut;
        return false;
    }

    char nameBuf[29]{};
    std::memcpy(nameBuf, data + 36, 28);
    mPackName = std::string(nameBuf);
    mSampleRate = static_cast<int>(sr);
    mIrSampleRate = static_cast<int>(irSr);

    mRegions.clear();
    mRegions.reserve(regionCount);
    const uint8_t* ptr = data + 64;
    for (uint32_t i = 0; i < regionCount; ++i) {
        GuitarRegion r;
        r.bankId = ptr[0];
        r.articulation = ptr[1];
        r.rootNote = ptr[2];
        r.loKey = ptr[3];
        r.hiKey = ptr[4];
        r.loVel = ptr[5];
        r.hiVel = ptr[6];
        r.rrIndex = ptr[7];
        r.pcmOffset = readU32(ptr + 8);
        r.pcmFrames = readU32(ptr + 12);
        r.loopStart = readU32(ptr + 16);
        r.loopEnd = readU32(ptr + 20);
        r.gainLinear = readF32(ptr + 24);
        r.tuneCents = readF32(ptr + 28);
        if (static_cast<uint64_t>(r.pcmOffset) + r.pcmFrames > pcmSamples) {
            errOut = "Guitar pack region out of PCM bounds";
            mLastStatus = errOut;
            mRegions.clear();
            return false;
        }
        if (r.loopEnd > r.pcmFrames || r.loopStart >= r.loopEnd) {
            r.loopStart = 0;
            r.loopEnd = 0;
        }
        mRegions.push_back(r);
        ptr += 40;
    }

    mIrs.clear();
    mIrs.reserve(irCount);
    for (uint32_t i = 0; i < irCount; ++i) {
        CabinetIrData ir;
        ir.irId = readU32(ptr + 0);
        // tapCount at ptr + 4 (expected 1024)
        ir.gainLinear = readF32(ptr + 8);
        char irName[33]{};
        std::memcpy(irName, ptr + 12, 32);
        ir.name = std::string(irName);
        mIrs.push_back(std::move(ir));
        ptr += 44;
    }

    for (uint32_t i = 0; i < irCount; ++i) {
        for (int t = 0; t < CabinetIrData::kTapCount; ++t) {
            mIrs[i].taps[t] = readF32(ptr);
            ptr += 4;
        }
    }

    mPcm.resize(pcmSamples);
    std::memcpy(mPcm.data(), ptr, pcmBytes);

    mLastStatus = "loaded " + mPackName + " (" + std::to_string(mRegions.size()) +
                  " regions, " + std::to_string(mIrs.size()) + " IRs)";
    errOut.clear();
    return true;
}

bool GuitarBank::loadFromFile(const std::string& path, std::string& errOut) {
    std::ifstream f(path, std::ios::binary | std::ios::ate);
    if (!f.is_open()) {
        errOut = "Cannot open guitar pack: " + path;
        mLastStatus = errOut;
        return false;
    }
    const std::streamsize sz = f.tellg();
    if (sz <= 0 || sz > 256 * 1024 * 1024) {
        errOut = "Invalid guitar pack file size";
        mLastStatus = errOut;
        return false;
    }
    std::vector<uint8_t> buf(static_cast<size_t>(sz));
    f.seekg(0, std::ios::beg);
    if (!f.read(reinterpret_cast<char*>(buf.data()), sz)) {
        errOut = "Failed reading guitar pack: " + path;
        mLastStatus = errOut;
        return false;
    }
    return loadFromMemory(buf.data(), buf.size(), errOut);
}

bool GuitarBank::loadFromSfzFile(const std::string& sfzPath, uint8_t targetBankId,
                                 std::string& reportOut, std::string& errOut) {
    std::ifstream in(sfzPath);
    if (!in.is_open()) {
        errOut = "Cannot open SFZ file: " + sfzPath;
        return false;
    }
    const size_t slash = sfzPath.find_last_of("/\\");
    const std::string dir = (slash == std::string::npos) ? "" : sfzPath.substr(0, slash + 1);

    struct GroupDefaults {
        int loKey = 0, hiKey = 127, loVel = 1, hiVel = 127, root = 60;
        int artic = 0;
        float gainDb = 0.0f;
        float tuneCents = 0.0f;
    };
    GroupDefaults grp;
    std::vector<std::string> unsupported;
    std::string line;
    enum Section { kNone, kGroup, kRegion };
    Section sec = kNone;

    struct PendingReg {
        GroupDefaults d;
        std::string sample;
        int rr = 0;
        uint32_t loopStart = 0, loopEnd = 0;
    };
    std::vector<PendingReg> pending;
    PendingReg cur;

    auto flushReg = [&]() {
        if (sec == kRegion && !cur.sample.empty()) {
            pending.push_back(cur);
        }
    };

    while (std::getline(in, line)) {
        const size_t cpos = line.find("//");
        if (cpos != std::string::npos) line.resize(cpos);
        if (line.find("<group>") != std::string::npos) {
            flushReg();
            sec = kGroup;
            grp = GroupDefaults{};
            continue;
        }
        if (line.find("<region>") != std::string::npos) {
            flushReg();
            sec = kRegion;
            cur = PendingReg{grp, "", 0, 0, 0};
            continue;
        }
        std::istringstream ss(line);
        std::string tok;
        while (ss >> tok) {
            const size_t eq = tok.find('=');
            if (eq == std::string::npos) continue;
            const std::string k = tok.substr(0, eq);
            const std::string v = tok.substr(eq + 1);
            GroupDefaults& dst = (sec == kRegion) ? cur.d : grp;
            if (k == "lokey") dst.loKey = std::clamp(std::atoi(v.c_str()), 0, 127);
            else if (k == "hikey") dst.hiKey = std::clamp(std::atoi(v.c_str()), 0, 127);
            else if (k == "key") { dst.loKey = dst.hiKey = dst.root = std::clamp(std::atoi(v.c_str()), 0, 127); }
            else if (k == "lovel") dst.loVel = std::clamp(std::atoi(v.c_str()), 0, 127);
            else if (k == "hivel") dst.hiVel = std::clamp(std::atoi(v.c_str()), 0, 127);
            else if (k == "pitch_keycenter") dst.root = std::clamp(std::atoi(v.c_str()), 0, 127);
            else if (k == "volume") dst.gainDb = std::strtof(v.c_str(), nullptr);
            else if (k == "tune") dst.tuneCents = std::strtof(v.c_str(), nullptr);
            else if (k == "trigger") dst.artic = (v == "release") ? kArticRelease : kArticSustain;
            else if (k == "seq_position" && sec == kRegion) cur.rr = std::max(0, std::atoi(v.c_str()) - 1);
            else if (k == "loop_start" && sec == kRegion) cur.loopStart = static_cast<uint32_t>(std::max(0, std::atoi(v.c_str())));
            else if (k == "loop_end" && sec == kRegion) cur.loopEnd = static_cast<uint32_t>(std::max(0, std::atoi(v.c_str())));
            else if (k == "sample" && sec == kRegion) {
                std::string rel = v;
                std::replace(rel.begin(), rel.end(), '\\', '/');
                cur.sample = rel;
            } else if (unsupported.size() < 12 &&
                       std::find(unsupported.begin(), unsupported.end(), k) == unsupported.end()) {
                unsupported.push_back(k);
            }
        }
    }
    flushReg();

    if (pending.empty()) {
        errOut = "No playable <region> entries in SFZ: " + sfzPath;
        return false;
    }

    int loaded = 0;
    for (const auto& pr : pending) {
        if (pr.sample.empty() || pr.sample[0] == '*') continue;
        WavReader reader;
        std::string werr;
        if (!reader.open(dir + pr.sample, werr)) continue;
        const int64_t frames = std::min<int64_t>(reader.frames(), static_cast<int64_t>(reader.sampleRate()) * 4);
        if (frames <= 0) continue;
        std::vector<float> tmp(static_cast<size_t>(frames), 0.0f);
        reader.readFrames(0, static_cast<int>(frames), tmp.data(), 1);
        const uint32_t offset = static_cast<uint32_t>(mPcm.size());
        mPcm.reserve(mPcm.size() + static_cast<size_t>(frames));
        for (int64_t i = 0; i < frames; ++i) {
            mPcm.push_back(static_cast<int16_t>(std::clamp(tmp[i] * 32767.0f, -32767.0f, 32767.0f)));
        }
        GuitarRegion r;
        r.bankId = targetBankId;
        r.articulation = static_cast<uint8_t>(pr.d.artic);
        r.rootNote = static_cast<uint8_t>(pr.d.root);
        r.loKey = static_cast<uint8_t>(pr.d.loKey);
        r.hiKey = static_cast<uint8_t>(pr.d.hiKey);
        r.loVel = static_cast<uint8_t>(pr.d.loVel);
        r.hiVel = static_cast<uint8_t>(pr.d.hiVel);
        r.rrIndex = static_cast<uint8_t>(pr.rr & 3);
        r.pcmOffset = offset;
        r.pcmFrames = static_cast<uint32_t>(frames);
        r.loopStart = pr.loopStart < r.pcmFrames ? pr.loopStart : 0;
        r.loopEnd = (pr.loopEnd > r.loopStart && pr.loopEnd <= r.pcmFrames) ? pr.loopEnd : 0;
        r.gainLinear = std::pow(10.0f, pr.d.gainDb / 20.0f);
        r.tuneCents = pr.d.tuneCents;
        mSampleRate = reader.sampleRate();
        mRegions.push_back(r);
        ++loaded;
    }

    if (loaded == 0) {
        errOut = "Failed to load any WAV regions from SFZ: " + sfzPath;
        return false;
    }
    reportOut = "Loaded " + std::to_string(loaded) + " SFZ regions";
    if (!unsupported.empty()) {
        reportOut += " (ignored opcodes:";
        for (const auto& u : unsupported) reportOut += " " + u;
        reportOut += ")";
    }
    mPackName = "Custom SFZ";
    mLastStatus = reportOut;
    return true;
}

const GuitarRegion* GuitarBank::findRegion(uint8_t bankId, uint8_t articulation,
                                           uint8_t note, uint8_t velocity,
                                           uint32_t rrCounter) const {
    if (mRegions.empty()) return nullptr;
    const GuitarRegion* candidates[8]{};
    int count = 0;

    // Exact bank + articulation + key + velocity match
    for (const auto& r : mRegions) {
        if (r.bankId == bankId && r.articulation == articulation &&
            note >= r.loKey && note <= r.hiKey &&
            velocity >= r.loVel && velocity <= r.hiVel) {
            if (count < 8) candidates[count++] = &r;
        }
    }
    if (count > 0) {
        return candidates[rrCounter % static_cast<uint32_t>(count)];
    }

    // Fallback 1: relax velocity within same bank + articulation + key
    for (const auto& r : mRegions) {
        if (r.bankId == bankId && r.articulation == articulation &&
            note >= r.loKey && note <= r.hiKey) {
            if (count < 8) candidates[count++] = &r;
        }
    }
    if (count > 0) {
        return candidates[rrCounter % static_cast<uint32_t>(count)];
    }

    // Fallback 2: nearest root note in same bank + articulation
    const GuitarRegion* nearest = nullptr;
    int bestDist = 999;
    for (const auto& r : mRegions) {
        if (r.bankId != bankId || r.articulation != articulation) continue;
        const int dist = std::abs(static_cast<int>(r.rootNote) - static_cast<int>(note));
        if (dist < bestDist) {
            bestDist = dist;
            nearest = &r;
        }
    }
    if (nearest) return nearest;

    // Fallback 3: sustain articulation on same bank (or bank 0)
    if (articulation != kArticSustain) {
        return findRegion(bankId, kArticSustain, note, velocity, rrCounter);
    }
    if (bankId != kBankShinyPickup) {
        return findRegion(kBankShinyPickup, kArticSustain, note, velocity, rrCounter);
    }
    return &mRegions[0];
}

const CabinetIrData* GuitarBank::getIr(int index) const {
    if (mIrs.empty()) return nullptr;
    const int clamped = std::clamp(index, 0, static_cast<int>(mIrs.size()) - 1);
    return &mIrs[clamped];
}

const GuitarBank* GuitarBank::shared() {
    return gSharedBank.load(std::memory_order_acquire);
}

bool GuitarBank::loadSharedFromMemory(const uint8_t* data, size_t size, std::string& errOut) {
    auto bank = std::make_unique<GuitarBank>();
    if (!bank->loadFromMemory(data, size, errOut)) {
        std::lock_guard<std::mutex> lk(gBankMutex);
        gSharedStatus = "error: " + errOut;
        return false;
    }
    std::lock_guard<std::mutex> lk(gBankMutex);
    gSharedStatus = bank->lastStatus();
    const GuitarBank* raw = bank.get();
    gRetainedBanks.push_back(std::move(bank));
    gSharedBank.store(raw, std::memory_order_release);
    return true;
}

bool GuitarBank::loadSharedFromFile(const std::string& path, std::string& errOut) {
    auto bank = std::make_unique<GuitarBank>();
    if (!bank->loadFromFile(path, errOut)) {
        std::lock_guard<std::mutex> lk(gBankMutex);
        gSharedStatus = "error: " + errOut;
        return false;
    }
    std::lock_guard<std::mutex> lk(gBankMutex);
    gSharedStatus = bank->lastStatus();
    const GuitarBank* raw = bank.get();
    gRetainedBanks.push_back(std::move(bank));
    gSharedBank.store(raw, std::memory_order_release);
    return true;
}

std::string GuitarBank::sharedStatus() {
    std::lock_guard<std::mutex> lk(gBankMutex);
    return gSharedStatus;
}

// ============================================================================
// CabinetIrConvolver — Zero-latency 1024-tap hybrid partitioned FFT convolver
// ============================================================================

CabinetIrConvolver::CabinetIrConvolver() {
    reset();
}

void CabinetIrConvolver::reset() {
    mDirectHist.fill(0.0f);
    mDirectIdx = 0;
    for (auto& slot : mFdl) {
        for (auto& c : slot) c = {0.0f, 0.0f};
    }
    mFdlPos = 0;
    mInBlock.fill(0.0f);
    mOutBlock.fill(0.0f);
    mOverlap.fill(0.0f);
    mBlockPos = 0;
}

void CabinetIrConvolver::fft128(Complex* buf, bool inverse) {
    // Bit-reversal permutation for N = 128
    for (int i = 1, j = 0; i < kFftSize; ++i) {
        int bit = kFftSize >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) std::swap(buf[i], buf[j]);
    }
    const float sign = inverse ? 1.0f : -1.0f;
    for (int len = 2; len <= kFftSize; len <<= 1) {
        const float ang = sign * 2.0f * kPi / static_cast<float>(len);
        const Complex wlen{std::cos(ang), std::sin(ang)};
        for (int i = 0; i < kFftSize; i += len) {
            Complex w{1.0f, 0.0f};
            const int half = len >> 1;
            for (int j = 0; j < half; ++j) {
                const Complex u = buf[i + j];
                const Complex v{
                    buf[i + j + half].r * w.r - buf[i + j + half].i * w.i,
                    buf[i + j + half].r * w.i + buf[i + j + half].i * w.r
                };
                buf[i + j] = {u.r + v.r, u.i + v.i};
                buf[i + j + half] = {u.r - v.r, u.i - v.i};
                const float nr = w.r * wlen.r - w.i * wlen.i;
                const float ni = w.r * wlen.i + w.i * wlen.r;
                w = {nr, ni};
            }
        }
    }
    if (inverse) {
        constexpr float invN = 1.0f / static_cast<float>(kFftSize);
        for (int i = 0; i < kFftSize; ++i) {
            buf[i].r *= invN;
            buf[i].i *= invN;
        }
    }
}

void CabinetIrConvolver::setIr(const CabinetIrData* ir, int hostSampleRate) {
    if (!ir) {
        mLoaded = false;
        mCurrentIrId = 0xFFFFFFFFu;
        return;
    }
    if (mLoaded && mCurrentIrId == ir->irId && mPreparedRate == hostSampleRate) {
        return;
    }
    mCurrentIrId = ir->irId;
    mPreparedRate = std::max(8000, hostSampleRate);

    // Resample 48 kHz IR taps if host sample rate differs (e.g., 44.1 kHz)
    std::array<float, CabinetIrData::kTapCount> taps{};
    if (mPreparedRate == 48000) {
        taps = ir->taps;
    } else {
        const float ratio = 48000.0f / static_cast<float>(mPreparedRate);
        for (int i = 0; i < CabinetIrData::kTapCount; ++i) {
            const float p = i * ratio;
            const int i0 = static_cast<int>(p);
            if (i0 >= CabinetIrData::kTapCount - 1) {
                taps[i] = 0.0f;
            } else {
                const float f = p - static_cast<float>(i0);
                taps[i] = ir->taps[i0] + f * (ir->taps[i0 + 1] - ir->taps[i0]);
            }
        }
        // Re-normalize RMS after rate change
        float e = 0.0f;
        for (float t : taps) e += t * t;
        const float scale = (e > 1e-8f) ? (1.0f / std::sqrt(e)) : 1.0f;
        for (float& t : taps) t *= scale;
    }

    // Partition 0 (taps 0..63): direct zero-latency FIR head
    for (int i = 0; i < kBlock; ++i) {
        mHeadTaps[i] = taps[i] * ir->gainLinear;
    }

    // Partitions 1..15 (taps 64..1023): precomputed 128-pt FFTs
    for (int p = 0; p < kParts; ++p) {
        const int base = (p + 1) * kBlock;
        for (int i = 0; i < kBlock; ++i) {
            mScratch[i] = {taps[base + i] * ir->gainLinear, 0.0f};
        }
        for (int i = kBlock; i < kFftSize; ++i) {
            mScratch[i] = {0.0f, 0.0f};
        }
        fft128(mScratch.data(), false);
        for (int k = 0; k < kBins; ++k) {
            mIrSpec[p][k] = mScratch[k];
        }
    }
    mLoaded = true;
}

void CabinetIrConvolver::computeTailBlock() {
    // FFT the just-completed 64-sample input block into current FDL slot
    for (int i = 0; i < kBlock; ++i) {
        mScratch[i] = {mInBlock[i], 0.0f};
    }
    for (int i = kBlock; i < kFftSize; ++i) {
        mScratch[i] = {0.0f, 0.0f};
    }
    fft128(mScratch.data(), false);
    for (int k = 0; k < kBins; ++k) {
        mFdl[mFdlPos][k] = mScratch[k];
    }

    // Accumulate frequency-domain products across all 15 tail partitions
    for (int k = 0; k < kBins; ++k) {
        float accR = 0.0f;
        float accI = 0.0f;
        int idx = mFdlPos;
        for (int p = 0; p < kParts; ++p) {
            const Complex& x = mFdl[idx][k];
            const Complex& h = mIrSpec[p][k];
            accR += x.r * h.r - x.i * h.i;
            accI += x.r * h.i + x.i * h.r;
            if (--idx < 0) idx = kParts - 1;
        }
        mScratch[k] = {accR, accI};
    }
    // Hermitian symmetry for real inverse FFT
    for (int k = 1; k < kFftSize / 2; ++k) {
        mScratch[kFftSize - k] = {mScratch[k].r, -mScratch[k].i};
    }
    fft128(mScratch.data(), true);

    // Overlap-add into output block for the next 64 samples
    for (int i = 0; i < kBlock; ++i) {
        mOutBlock[i] = mScratch[i].r + mOverlap[i];
        mOverlap[i] = mScratch[kBlock + i].r;
    }

    mFdlPos = (mFdlPos + 1) % kParts;
}

float CabinetIrConvolver::processSample(float x) {
    if (!mLoaded) return x;
    if (!std::isfinite(x)) x = 0.0f;

    // 1. Zero-latency 64-tap direct FIR head
    mDirectHist[mDirectIdx] = x;
    float head = 0.0f;
    int idx = mDirectIdx;
    for (int i = 0; i < kBlock; ++i) {
        head += mDirectHist[idx] * mHeadTaps[i];
        idx = (idx - 1) & (kBlock - 1);
    }
    mDirectIdx = (mDirectIdx + 1) & (kBlock - 1);

    // 2. Partitioned FFT tail (already aligned to delay >= 64 samples!)
    const float tail = mOutBlock[mBlockPos];
    mInBlock[mBlockPos] = x;
    if (++mBlockPos >= kBlock) {
        mBlockPos = 0;
        computeTailBlock();
    }
    return head + tail;
}
