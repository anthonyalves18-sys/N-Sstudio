#include "BeatAnalyzer.h"

#include <cassert>
#include <cmath>
#include <cstdio>
#include <random>
#include <string>
#include <vector>

namespace {

constexpr int kSr = 48000;
constexpr double kTwoPi = 6.28318530717958647692;
const char* kNotes[12] = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};
const char* kScaleName(int s) { return s == 1 ? "Major" : s == 2 ? "Natural minor" : "Uncertain"; }

double midiHz(double m) { return 440.0 * std::pow(2.0, (m - 69.0) / 12.0); }

void writeMonoWav(const std::string& path, const std::vector<float>& samples) {
    WavWriter w;
    assert(w.open(path, kSr, WavWriter::Format::Float32, 1));
    w.writeSamples(reinterpret_cast<const uint8_t*>(samples.data()), samples.size() * sizeof(float));
    assert(w.finalize());
}

// Synthesizes a realistic harmonic + percussive beat with given chords, BPM, and optional quiet intro.
std::vector<float> synthBeat(double bpm, const std::vector<std::vector<int>>& chords,
                             double durSec, double introSilenceSec = 0.0,
                             bool withChords = true, bool withDrums = true,
                             double secondHalfBpm = 0.0) {
    const int n = static_cast<int>(durSec * kSr);
    const int introN = static_cast<int>(introSilenceSec * kSr);
    std::vector<float> x(n, 0.0f);
    std::mt19937 rng(42);
    std::uniform_real_distribution<float> uni(-1.0f, 1.0f);

    double beatPos = 0.0;
    double prevBeatFloor = -1.0;
    double prevHalfFloor = -1.0;
    int kickAge = kSr, snareAge = kSr, hatAge = kSr;

    for (int i = 0; i < n; ++i) {
        if (i < introN) {
            x[i] = 0.0005f * uni(rng);  // very quiet intro floor
            continue;
        }
        const double curBpm = (secondHalfBpm > 0.0 && i >= (n + introN) / 2) ? secondHalfBpm : bpm;
        const double beatsPerSample = curBpm / (60.0 * kSr);
        beatPos += beatsPerSample;
        const double bf = std::floor(beatPos);
        const double hf = std::floor(beatPos * 2.0);
        if (bf > prevBeatFloor) {
            prevBeatFloor = bf;
            const int bInBar = static_cast<int>(bf) % 4;
            if (bInBar == 0 || bInBar == 2) kickAge = 0;
            if (bInBar == 1 || bInBar == 3) snareAge = 0;
        }
        if (hf > prevHalfFloor) {
            prevHalfFloor = hf;
            hatAge = 0;
        }

        double s = 0.0;
        if (withChords && !chords.empty()) {
            const int chordIdx = (static_cast<int>(beatPos) / 4) % static_cast<int>(chords.size());
            const double t = static_cast<double>(i) / kSr;
            const double beatFrac = beatPos - std::floor(beatPos);
            const double env = 0.45 + 0.55 * std::exp(-beatFrac * 3.0);
            for (int midi : chords[chordIdx]) {
                const double f = midiHz(midi);
                s += 0.14 * env * (std::sin(kTwoPi * f * t) + 0.4 * std::sin(kTwoPi * 2.0 * f * t) +
                                   0.15 * std::sin(kTwoPi * 3.0 * f * t));
            }
        }
        if (withDrums) {
            if (kickAge < kSr / 5) {
                const double kt = static_cast<double>(kickAge) / kSr;
                const double kf = 52.0 + 115.0 * std::exp(-kt * 32.0);
                s += 0.55 * std::exp(-kt * 16.0) * std::sin(kTwoPi * kf * kt);
            }
            if (snareAge < kSr / 6) {
                const double st = static_cast<double>(snareAge) / kSr;
                s += 0.35 * std::exp(-st * 26.0) * (0.35 * std::sin(kTwoPi * 195.0 * st) + 0.65 * uni(rng));
            }
            if (hatAge < kSr / 20) {
                const double ht = static_cast<double>(hatAge) / kSr;
                s += 0.12 * std::exp(-ht * 90.0) * uni(rng);
            }
            kickAge++;
            snareAge++;
            hatAge++;
        }
        x[i] = static_cast<float>(std::clamp(s, -0.95, 0.95));
    }
    return x;
}

}  // namespace

int main() {
    auto runCase = [](const std::string& name, const std::vector<float>& pcm) {
        const std::string path = "/tmp/nos-beat-" + name + ".wav";
        writeMonoWav(path, pcm);
        std::array<float, beat::kResultFloats> r{};
        assert(beat::analyze(path, 0, 0, r, [] { return false; }));
        const int tonic = static_cast<int>(std::lround(r[1]));
        const int scale = static_cast<int>(std::lround(r[2]));
        const int flags = static_cast<int>(std::lround(r[11]));
        printf("BEAT[%s]: key=%s %s (conf=%.2f) alt=%d/%d bpm=%.2f (conf=%.2f half=%.1f dbl=%.1f) flags=0x%x\n",
               name.c_str(),
               tonic >= 0 ? kNotes[tonic] : "none",
               kScaleName(scale),
               r[3],
               static_cast<int>(std::lround(r[4])),
               static_cast<int>(std::lround(r[5])),
               r[7], r[8], r[9], r[10], flags);
        return r;
    };

    // 1. C Major at 120 BPM (I - V - vi - IV: C, G, Am, F)
    {
        auto pcm = synthBeat(120.0, {{48, 52, 55, 60}, {43, 47, 50, 55}, {45, 48, 52, 57}, {41, 45, 48, 53}}, 16.0);
        auto r = runCase("cmaj-120", pcm);
        assert(static_cast<int>(std::lround(r[1])) == 0 && static_cast<int>(std::lround(r[2])) == 1);
        assert(std::fabs(r[7] - 120.0f) <= 1.0f);
        assert(r[3] >= 0.45f && r[8] >= 0.50f);
    }

    // 2. C Natural Minor at 140 BPM (i - VI - III - VII: Cm, Ab, Eb, Bb)
    {
        auto pcm = synthBeat(140.0, {{48, 51, 55, 60}, {44, 48, 51, 56}, {51, 55, 58, 63}, {46, 50, 53, 58}}, 16.0);
        auto r = runCase("cmin-140", pcm);
        const int tonic = static_cast<int>(std::lround(r[1]));
        const int scale = static_cast<int>(std::lround(r[2]));
        const int altT = static_cast<int>(std::lround(r[4]));
        const int altS = static_cast<int>(std::lround(r[5]));
        const bool exactOrRel = (tonic == 0 && scale == 2) || (tonic == 3 && scale == 1 && altT == 0 && altS == 2);
        assert(exactOrRel);
        assert(std::fabs(r[7] - 140.0f) <= 1.0f);
    }

    // 3. A Natural Minor at 92 BPM
    {
        auto pcm = synthBeat(92.0, {{45, 48, 52, 57}, {41, 45, 48, 53}, {43, 47, 50, 55}, {45, 48, 52, 57}}, 16.0);
        auto r = runCase("amin-92", pcm);
        assert(static_cast<int>(std::lround(r[1])) == 9 && static_cast<int>(std::lround(r[2])) == 2);
        assert(std::fabs(r[7] - 92.0f) <= 1.0f);
    }

    // 4. Half/double ambiguity fixture: 82.5 / 165 BPM
    {
        auto pcm = synthBeat(82.5, {{48, 51, 55, 60}, {46, 50, 53, 58}}, 16.0);
        auto r = runCase("amb-82.5-165", pcm);
        const bool match82 = std::fabs(r[7] - 82.5f) <= 1.0f && std::fabs(r[10] - 165.0f) <= 2.0f;
        const bool match165 = std::fabs(r[7] - 165.0f) <= 1.5f && std::fabs(r[9] - 82.5f) <= 1.0f;
        assert(match82 || match165);
    }

    // 5. Quiet 4-second intro followed by 128 BPM G Major beat
    {
        auto pcm = synthBeat(128.0, {{43, 47, 50, 55}, {50, 54, 57, 62}, {48, 52, 55, 60}, {43, 47, 50, 55}}, 18.0, 4.0);
        auto r = runCase("quiet-intro-gmaj-128", pcm);
        assert(static_cast<int>(std::lround(r[1])) == 7 && static_cast<int>(std::lround(r[2])) == 1);
        assert(std::fabs(r[7] - 128.0f) <= 1.0f);
    }

    // 6. Pure silence -> honest silent + both key & BPM uncertain
    {
        std::vector<float> sil(kSr * 6, 0.0f);
        auto r = runCase("silence", sil);
        const int flags = static_cast<int>(std::lround(r[11]));
        assert((flags & beat::kFlagSilent) != 0);
        assert((flags & beat::kFlagKeyUncertain) != 0);
        assert((flags & beat::kFlagBpmUncertain) != 0);
        assert(r[1] < 0.0f && r[7] == 0.0f);
    }

    // 7. Drums-only at 124 BPM -> confident BPM within ±1 BPM, uncertain key!
    {
        auto pcm = synthBeat(124.0, {}, 14.0, 0.0, /*withChords=*/false, /*withDrums=*/true);
        auto r = runCase("drums-only-124", pcm);
        const int flags = static_cast<int>(std::lround(r[11]));
        assert((flags & beat::kFlagKeyUncertain) != 0);
        assert((flags & beat::kFlagBpmUncertain) == 0);
        assert(std::fabs(r[7] - 124.0f) <= 1.0f);
    }

    // 8. Tempo change (95 BPM -> 135 BPM) -> unstable flag or reduced confidence
    {
        auto pcm = synthBeat(95.0, {{48, 52, 55, 60}}, 18.0, 0.0, true, true, 135.0);
        auto r = runCase("tempo-change-95-135", pcm);
        const int flags = static_cast<int>(std::lround(r[11]));
        assert((flags & beat::kFlagTempoUnstable) != 0 || r[8] < 0.72f);
    }

    // 9. Cancellation works promptly
    {
        auto pcm = synthBeat(120.0, {{48, 52, 55, 60}}, 12.0);
        const std::string path = "/tmp/nos-beat-cancel.wav";
        writeMonoWav(path, pcm);
        std::array<float, beat::kResultFloats> r{};
        assert(!beat::analyze(path, 0, 0, r, [] { return true; }));
    }

    printf("BeatAnalyzer sanity: ALL PASS\n");
    return 0;
}
