// Host-side before/after audio comparison generator for NôS Studio 0.18.0.
// Produces a level-matched (-18 dBFS RMS per segment) stereo WAV + companion report:
//   build/v018-compare/nos-0.18.0-vocal-comparison.wav
//   build/v018-compare/nos-0.18.0-vocal-comparison.txt
//
// Segments:
//   1. Vocal Tune: Dry expressive vocal -> Hard Tune (0ms/100%/0% human)
//                  -> 0.18.0 Natural (45ms/65%/65% human) -> 0.18.0 Balanced (25ms/82%/45% human)
//   2. De-esser (ESS-1): Dry harsh sibilant vocal -> 0.18.0 Split-Band De-esser
//   3. Vocal Color (CLR-5): Dry smooth vocal -> Tape -> Tube -> Drive -> Amp -> Lo-Fi
//   4. Vocal Doubler (DBL-2): Dry vocal -> 0.18.0 Micro-Pitch Stereo Doubler

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <random>
#include <string>
#include <vector>

#include "Tune.h"
#include "WavFile.h"
#include "effects/BuiltinEffects.h"

namespace {

constexpr int kRate = 48000;
constexpr float kPi = 3.14159265358979323846f;
constexpr float kTargetRms = 0.1259f;  // -18 dBFS

struct FormantResonator {
    float b0 = 0, a1 = 0, a2 = 0, y1 = 0, y2 = 0;
    void set(float freq, float bw, float rate) {
        const float r = std::exp(-kPi * bw / rate);
        const float w = 2.f * kPi * freq / rate;
        a1 = -2.f * r * std::cos(w);
        a2 = r * r;
        b0 = (1.f - r) * std::sqrt(std::max(1e-4f, 1.f - 2.f * r * std::cos(2.f * w) + r * r));
    }
    float process(float x) {
        const float y = b0 * x - a1 * y1 - a2 * y2;
        y2 = y1;
        y1 = y;
        return y;
    }
};

// Synthesizes a realistic multi-formant vocal phrase (glottal pulse + 3 vocal formants
// + breath aspiration + natural slow drift + 5.5 Hz vibrato + sharp 7.2 kHz /s/ sibilant bursts).
std::vector<float> makeVocalPhrase(float seconds, bool includeSibilance) {
    const size_t n = static_cast<size_t>(seconds * kRate);
    std::vector<float> out(n, 0.f);
    std::mt19937 rng(180);
    std::normal_distribution<float> gauss(0.f, 1.f);

    FormantResonator f1, f2, f3, sibBp;
    f1.set(620.f, 75.f, kRate);
    f2.set(1380.f, 110.f, kRate);
    f3.set(2750.f, 160.f, kRate);
    sibBp.set(7200.f, 1800.f, kRate);

    double phase = 0.0;
    for (size_t i = 0; i < n; ++i) {
        const float t = static_cast<float>(i) / kRate;
        // 3-note melodic phrase (A3=220 -> C4=261.63 -> B3=246.94) with slight flat/sharp human drift + vibrato
        float baseHz = 220.f;
        float driftCt = -18.f + 22.f * std::sin(2.f * kPi * 0.45f * t);
        if (t > seconds * 0.36f && t <= seconds * 0.70f) {
            baseHz = 261.63f;
            driftCt = +24.f - 18.f * std::sin(2.f * kPi * 0.6f * t);
        } else if (t > seconds * 0.70f) {
            baseHz = 246.94f;
            driftCt = -14.f + 16.f * std::sin(2.f * kPi * 0.5f * t);
        }
        const float vibCt = 28.f * std::sin(2.f * kPi * 5.5f * t) * std::min(1.f, t * 2.5f);
        const float hz = baseHz * std::pow(2.f, (driftCt + vibCt) / 1200.f);

        phase += hz / kRate;
        if (phase >= 1.0) phase -= 1.0;
        // Soft Rosenberg-style glottal pulse + harmonic richness
        const float p = static_cast<float>(phase);
        const float glottal = (p < 0.45f ? std::sin(kPi * p / 0.45f) : -0.25f * std::sin(kPi * (p - 0.45f) / 0.55f))
                              + 0.18f * std::sin(4.f * kPi * p)
                              + 0.08f * std::sin(6.f * kPi * p);
        const float noise = gauss(rng);
        const float voiced = 0.55f * f1.process(glottal) + 0.32f * f2.process(glottal)
                           + 0.16f * f3.process(glottal) + 0.015f * noise;

        // Smooth phrase envelope + optional sharp /s/ bursts at 0.32s and 0.67s
        float env = std::min(1.f, t / 0.04f) * std::min(1.f, (seconds - t) / 0.08f);
        float sib = 0.f;
        if (includeSibilance) {
            const float s1 = std::exp(-std::pow((t - seconds * 0.33f) / 0.055f, 2.f));
            const float s2 = std::exp(-std::pow((t - seconds * 0.68f) / 0.055f, 2.f));
            const float sEnv = std::max(s1, s2);
            sib = sibBp.process(noise) * sEnv * 0.62f;
            env *= (1.f - 0.85f * sEnv);
        }
        out[i] = voiced * env + sib;
    }

    // Normalize phrase to -18 dBFS RMS
    double sq = 0.0;
    for (float s : out) sq += static_cast<double>(s) * s;
    const float r = static_cast<float>(std::sqrt(sq / std::max<size_t>(1, n)));
    const float g = kTargetRms / std::max(r, 1e-6f);
    for (float& s : out) s *= g;
    return out;
}

float measureRmsStereo(const std::vector<float>& L, const std::vector<float>& R) {
    double sq = 0.0;
    const size_t n = std::min(L.size(), R.size());
    for (size_t i = 0; i < n; ++i) {
        sq += 0.5 * (static_cast<double>(L[i]) * L[i] + static_cast<double>(R[i]) * R[i]);
    }
    return static_cast<float>(std::sqrt(sq / std::max<size_t>(1, n)));
}

void runFx(unsigned long idx, const std::vector<std::pair<unsigned long, float>>& params,
           const std::vector<float>& in, std::vector<float>& outL, std::vector<float>& outR) {
    const LADSPA_Descriptor* d = pawBuiltinDescriptor(idx);
    LADSPA_Handle h = d->instantiate(d, kRate);
    std::vector<float> ctl(d->PortCount, 0.f);
    std::vector<unsigned long> inP, outP;
    for (unsigned long p = 0; p < d->PortCount; ++p) {
        const LADSPA_PortDescriptor pd = d->PortDescriptors[p];
        if (LADSPA_IS_PORT_CONTROL(pd)) {
            const auto& hint = d->PortRangeHints[p];
            float def = hint.LowerBound;
            if (LADSPA_IS_HINT_DEFAULT_MIDDLE(hint.HintDescriptor)) def = 0.5f * (hint.LowerBound + hint.UpperBound);
            else if (LADSPA_IS_HINT_DEFAULT_HIGH(hint.HintDescriptor)) def = hint.LowerBound + 0.75f * (hint.UpperBound - hint.LowerBound);
            else if (LADSPA_IS_HINT_DEFAULT_LOW(hint.HintDescriptor)) def = hint.LowerBound + 0.25f * (hint.UpperBound - hint.LowerBound);
            else if (LADSPA_IS_HINT_DEFAULT_0(hint.HintDescriptor)) def = 0.f;
            else if (LADSPA_IS_HINT_DEFAULT_1(hint.HintDescriptor)) def = 1.f;
            ctl[p] = def;
            d->connect_port(h, p, &ctl[p]);
        } else if (LADSPA_IS_PORT_INPUT(pd)) {
            inP.push_back(p);
        } else {
            outP.push_back(p);
        }
    }
    for (const auto& kv : params) ctl[kv.first] = kv.second;
    if (d->activate) d->activate(h);
    outL.assign(in.size(), 0.f);
    outR.assign(in.size(), 0.f);
    constexpr size_t kBlock = 128;
    for (size_t off = 0; off < in.size(); off += kBlock) {
        const size_t n = std::min(kBlock, in.size() - off);
        d->connect_port(h, inP[0], const_cast<float*>(in.data() + off));
        d->connect_port(h, inP[1], const_cast<float*>(in.data() + off));
        d->connect_port(h, outP[0], outL.data() + off);
        d->connect_port(h, outP[1], outR.data() + off);
        d->run(h, n);
    }
    d->cleanup(h);
}

void appendMatchedSegment(std::vector<float>& interleaved, std::ostream& log,
                          const std::string& label, const std::vector<float>& L, const std::vector<float>& R) {
    const float rawRms = measureRmsStereo(L, R);
    const float matchGain = kTargetRms / std::max(rawRms, 1e-6f);
    float pk = 0.f;
    double sideSq = 0.0, midSq = 0.0;
    const size_t n = std::min(L.size(), R.size());
    const float startSec = static_cast<float>(interleaved.size() / 2) / kRate;
    for (size_t i = 0; i < n; ++i) {
        const float l = std::clamp(L[i] * matchGain, -0.98f, 0.98f);
        const float r = std::clamp(R[i] * matchGain, -0.98f, 0.98f);
        pk = std::max(pk, std::max(std::fabs(l), std::fabs(r)));
        const float m = 0.5f * (l + r), s = 0.5f * (l - r);
        midSq += m * m;
        sideSq += s * s;
        interleaved.push_back(l);
        interleaved.push_back(r);
    }
    // 0.35s silence gap between segments
    interleaved.insert(interleaved.end(), static_cast<size_t>(0.35f * kRate) * 2, 0.f);
    const float sideRatio = static_cast<float>(std::sqrt(sideSq / std::max(midSq, 1e-9)));
    char line[256];
    std::snprintf(line, sizeof(line),
                  "  @%5.2fs  %-36s rawRms=%+6.2f dBFS  matchGain=%+5.2f dB  peak=%+6.2f dBFS  side/mid=%.3f\n",
                  static_cast<double>(startSec), label.c_str(),
                  20.0 * std::log10(std::max(rawRms, 1e-6f)),
                  20.0 * std::log10(std::max(matchGain, 1e-6f)),
                  20.0 * std::log10(std::max(pk, 1e-6f)),
                  static_cast<double>(sideRatio));
    log << line;
    std::printf("%s", line);
}

}  // namespace

int main() {
    namespace fs = std::filesystem;
    const fs::path outDir = "build/v018-compare";
    fs::create_directories(outDir);
    const std::string wavPath = (outDir / "nos-0.18.0-vocal-comparison.wav").string();
    const std::string txtPath = (outDir / "nos-0.18.0-vocal-comparison.txt").string();

    std::ofstream report(txtPath);
    report << "NôS Studio 0.18.0 — Level-Matched (-18 dBFS RMS) Before/After Vocal DSP Comparison\n";
    report << "Generated offline at 48 kHz stereo from a synthetic multi-formant vocal phrase.\n";
    report << "Each segment is RMS-matched to -18.0 dBFS so loudness differences do not bias listening.\n\n";

    std::vector<float> out;
    const std::vector<float> dryPhrase = makeVocalPhrase(2.2f, true);
    const std::vector<float> smoothPhrase = makeVocalPhrase(1.8f, false);

    // ---- 1. Vocal Tune comparison (Dry -> Hard Tune -> 0.18.0 Natural -> 0.18.0 Balanced) ----
    report << "[1] Vocal Tune (A3-C4-B3 phrase with slow drift, vibrato, and /s/ consonants)\n";
    appendMatchedSegment(out, report, "1a. Vocal Tune: Dry (unprocessed)", dryPhrase, dryPhrase);
    {
        const std::string inW = "/tmp/v18-tune-in.wav";
        WavWriter w;
        if (!w.open(inW, kRate, WavWriter::Format::Float32, 1)) return 1;
        w.writeSamples(reinterpret_cast<const uint8_t*>(dryPhrase.data()), dryPhrase.size() * sizeof(float));
        w.finalize();

        auto runTunePreset = [&](const char* label, float retuneMs, float strength, float human, float tol) {
            const std::string outW = "/tmp/v18-tune-out.wav";
            // Params: [key=A(9), scale=Minor(2), retuneMs, strength, human, tolerance, preserveFormants=1]
            const float params[7] = {9.f, 2.f, retuneMs, strength, human, tol, 1.f};
            std::vector<float> ind;
            tune::render(inW, outW, params, 1.f, ind, [] { return false; },
                         0, false, 0.f, 7, tune::kEngineStudioPsola, true);
            WavReader rd;
            std::string err;
            if (!rd.open(outW, err)) return;
            std::vector<float> buf(static_cast<size_t>(rd.frames()));
            rd.readFrames(0, rd.frames(), buf.data(), 1);
            appendMatchedSegment(out, report, label, buf, buf);
            std::remove(outW.c_str());
        };
        runTunePreset("1b. Vocal Tune: Hard Tune (0ms/100%)", 0.f, 100.f, 0.f, 0.f);
        runTunePreset("1c. Vocal Tune: 0.18.0 Natural", 45.f, 65.f, 65.f, 18.f);
        runTunePreset("1d. Vocal Tune: 0.18.0 Balanced", 25.f, 82.f, 45.f, 10.f);
        std::remove(inW.c_str());
    }

    // ---- 2. De-esser (ESS-1) comparison ----
    report << "\n[2] De-esser (ESS-1 split-band sibilance control)\n";
    appendMatchedSegment(out, report, "2a. De-esser: Dry sibilant vocal", dryPhrase, dryPhrase);
    {
        std::vector<float> oL, oR;
        runFx(9, {{0, 7000.f}, {1, -34.f}, {2, 12.f}, {3, 2.0f}, {4, 1.2f}, {5, 45.f}, {6, 0.f}},
              dryPhrase, oL, oR);
        appendMatchedSegment(out, report, "2b. De-esser: 0.18.0 Split-Band", oL, oR);
    }

    // ---- 3. Vocal Color (CLR-5) 5-mode comparison ----
    report << "\n[3] Vocal Color (CLR-5: 5 distinct saturation topologies, Band Split + Auto Level)\n";
    appendMatchedSegment(out, report, "3a. Vocal Color: Dry smooth vocal", smoothPhrase, smoothPhrase);
    const char* kModes[5] = {
        "3b. Vocal Color: Tape (warm/rounded)",
        "3c. Vocal Color: Tube (rich/even)",
        "3d. Vocal Color: Drive (gritty/edge)",
        "3e. Vocal Color: Amp (mid cab bite)",
        "3f. Vocal Color: Lo-Fi (degraded)"
    };
    for (int m = 0; m < 5; ++m) {
        std::vector<float> oL, oR;
        runFx(23, {{0, static_cast<float>(m)}, {1, 58.f}, {2, 0.f}, {3, 180.f}, {4, 7200.f},
                   {5, 55.f}, {6, 0.f}, {7, 1.f}, {8, 1.f}},
              smoothPhrase, oL, oR);
        appendMatchedSegment(out, report, kModes[m], oL, oR);
    }

    // ---- 4. Vocal Doubler (DBL-2) comparison ----
    report << "\n[4] Vocal Doubler (DBL-2: independent L/R micro-pitch + Haas width)\n";
    appendMatchedSegment(out, report, "4a. Vocal Doubler: Dry mono vocal", smoothPhrase, smoothPhrase);
    {
        std::vector<float> oL, oR;
        runFx(14, {{0, 17.f}, {1, 9.f}, {2, 18.f}, {3, 82.f}, {4, 6800.f}, {5, 34.f}},
              smoothPhrase, oL, oR);
        appendMatchedSegment(out, report, "4b. Vocal Doubler: 0.18.0 MicroPitch", oL, oR);
    }

    WavWriter wav;
    if (!wav.open(wavPath, kRate, WavWriter::Format::I16, 2)) {
        std::fprintf(stderr, "Failed to open %s\n", wavPath.c_str());
        return 1;
    }
    std::vector<int16_t> pcm(out.size());
    for (size_t i = 0; i < out.size(); ++i) {
        pcm[i] = static_cast<int16_t>(std::lrint(std::clamp(out[i], -1.f, 1.f) * 32767.f));
    }
    wav.writeSamples(reinterpret_cast<const uint8_t*>(pcm.data()), pcm.size() * sizeof(int16_t));
    wav.finalize();

    const double totalSec = static_cast<double>(out.size() / 2) / kRate;
    report << "\nTotal duration: " << totalSec << " s\n";
    report.close();
    std::printf("OK: wrote %s (%.1fs) and %s\n", wavPath.c_str(), totalSec, txtPath.c_str());
    return 0;
}
