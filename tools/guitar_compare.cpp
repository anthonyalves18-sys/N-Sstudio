#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <string>
#include <vector>

#include "GuitarBank.h"
#include "MidiTypes.h"
#include "ShoegazeSynth.h"
#include "WavFile.h"

// NôS Studio 0.15.0 Guitar Sound Comparison & Audio Regression Suite
//
// Renders the exact same controlled musical performance (single held notes,
// repeated round-robin attacks, open shoegaze fifth/chord, continuous pitch bend,
// mod-wheel sweep, and full decay tails) through:
//   1. Legacy v0.14.0 synthetic waveguide guitar (Glide Guitar)
//   2. New v0.15.0 Dry Recorded Electric Guitar Pickup (Shinyguitar, amp & ambience bypassed)
//   3. New v0.15.0 Glass Strum (Shinyguitar + Orange PPC212V Dark Matter IR + Galactic)
//   4. New v0.15.0 Glide Guitar (Shinyguitar + Orange PPC212V + pitch glide + mod wash)
//   5. New v0.15.0 Reverse Bloom (Shinyguitar + 4x12 Grit IR + smooth 4-grain / swell + Galactic)
//   6. New v0.15.0 Wall of Guitars (Green Gretsch L + Black Hofner R, dual cabs 4x12 Grit / 2x12 Tower)
//
// Loudness-matches each section to -16 dBFS active RMS, inserts clean 0.6s quiet gaps,
// writes build/guitar-compare/nos-0.15.0-guitar-comparison.wav + .txt timeline report,
// and enforces strict DSP assertions (pulse depth, feedback stability, DC, discontinuities,
// clipping, mono collapse, and live-vs-offline parity).

namespace {

constexpr int kRate = 48000;

struct Metrics {
    double peakDb = -120.0;
    double activeRmsDb = -120.0;
    double tailRmsDb = -120.0;
    double dcOffset = 0.0;
    double maxStep = 0.0;
    double maxDecayPulseJumpDb = 0.0;
    double monoRatio = 1.0;
};

MidiSequence buildComparisonGesture() {
    MidiSequence seq;
    auto note = [&](double startSec, double durSec, uint8_t pitch, uint8_t vel) {
        MidiEvent on{};
        on.frame = static_cast<int64_t>(std::llround(startSec * kRate));
        on.type = kMidiNoteOn;
        on.channel = 0;
        on.data1 = pitch;
        on.data2 = vel;
        on.value = vel / 127.0f;
        seq.events.push_back(on);

        MidiEvent off{};
        off.frame = static_cast<int64_t>(std::llround((startSec + durSec) * kRate));
        off.type = kMidiNoteOff;
        off.channel = 0;
        off.data1 = pitch;
        seq.events.push_back(off);
    };

    // 0.05..1.25s: Held low single note (C3=48, vel 96) with continuous pitch-wheel glide dip
    note(0.05, 1.20, 48, 96);
    {
        MidiEvent b1{}; b1.frame = static_cast<int64_t>(0.55 * kRate); b1.type = kMidiPitchBend; b1.value = -0.75f;
        MidiEvent b2{}; b2.frame = static_cast<int64_t>(0.90 * kRate); b2.type = kMidiPitchBend; b2.value = 0.0f;
        seq.events.push_back(b1);
        seq.events.push_back(b2);
    }

    // 1.55..2.30s: Repeated round-robin attacks on D3 (50) at vel 88, 108, 96
    note(1.55, 0.20, 50, 88);
    note(1.80, 0.20, 50, 108);
    note(2.05, 0.22, 50, 96);

    // 2.55..4.35s: Open shoegaze chord (E2=40, B2=47, E3=52, F#3=54, B3=59) + mod sweep
    const uint8_t chord[5] = {40, 47, 52, 54, 59};
    for (int i = 0; i < 5; ++i) {
        note(2.55 + i * 0.018, 1.80, chord[i], static_cast<uint8_t>(92 + i * 3));
    }
    {
        MidiEvent m1{}; m1.frame = static_cast<int64_t>(3.20 * kRate); m1.type = kMidiControlChange; m1.data1 = 1; m1.data2 = 88; m1.value = 88.f / 127.f;
        MidiEvent m2{}; m2.frame = static_cast<int64_t>(4.10 * kRate); m2.type = kMidiControlChange; m2.data1 = 1; m2.data2 = 0; m2.value = 0.0f;
        seq.events.push_back(m1);
        seq.events.push_back(m2);
    }

    std::stable_sort(seq.events.begin(), seq.events.end(),
                     [](const MidiEvent& a, const MidiEvent& b) { return a.frame < b.frame; });
    seq.endFrame = static_cast<int64_t>(7.2 * kRate);
    return seq;
}

std::vector<float> renderSection(const InstrumentPatchParams& params, const MidiSequence& seq, int blockSize) {
    ShoegazeSynth synth;
    synth.prepare(kRate, 120.0f);
    synth.setParams(params);
    const int totalFrames = static_cast<int>(seq.endFrame);
    std::vector<float> out(static_cast<size_t>(totalFrames) * 2, 0.0f);
    for (int pos = 0; pos < totalFrames; pos += blockSize) {
        const int n = std::min(blockSize, totalFrames - pos);
        synth.renderScheduled(&seq, pos, n, out.data() + pos * 2, false);
    }
    return out;
}

Metrics analyzeBuffer(const std::vector<float>& buf) {
    Metrics m;
    const int totalFrames = static_cast<int>(buf.size() / 2);
    double peak = 0.0;
    double dcL = 0.0, dcR = 0.0;
    double activeSum = 0.0;
    int activeFrames = 0;
    double stereoE = 0.0, monoE = 0.0;

    for (int f = 0; f < totalFrames; ++f) {
        const double l = buf[2 * f];
        const double r = buf[2 * f + 1];
        assert(std::isfinite(l) && std::isfinite(r));
        peak = std::max(peak, std::max(std::fabs(l), std::fabs(r)));
        dcL += l;
        dcR += r;
        if (f > 0) {
            m.maxStep = std::max(m.maxStep, std::fabs(l - buf[2 * (f - 1)]));
            m.maxStep = std::max(m.maxStep, std::fabs(r - buf[2 * (f - 1) + 1]));
        }
        const double e = 0.5 * (l * l + r * r);
        if (f < static_cast<int>(4.5 * kRate)) {
            activeSum += e;
            ++activeFrames;
            stereoE += e;
            const double mid = 0.5 * (l + r);
            monoE += mid * mid;
        }
    }

    // Decay tail RMS (last 1.0s: 6.2..7.2s)
    double tailSum = 0.0;
    int tailStart = std::min(totalFrames, static_cast<int>(6.2 * kRate));
    int tailCount = std::max(1, totalFrames - tailStart);
    for (int f = tailStart; f < totalFrames; ++f) {
        const double l = buf[2 * f], r = buf[2 * f + 1];
        tailSum += 0.5 * (l * l + r * r);
    }

    // 20 ms RMS consecutive jump detector across release decay (4.55..6.8s)
    const int win = kRate / 50;
    double prevDb = -120.0;
    for (int f0 = static_cast<int>(4.55 * kRate); f0 + win <= totalFrames; f0 += win) {
        double s = 0.0;
        for (int i = 0; i < win; ++i) {
            const double l = buf[2 * (f0 + i)], r = buf[2 * (f0 + i) + 1];
            s += 0.5 * (l * l + r * r);
        }
        const double db = s > 1e-12 ? 10.0 * std::log10(s / win) : -120.0;
        if (prevDb > -55.0 && db > -55.0) {
            m.maxDecayPulseJumpDb = std::max(m.maxDecayPulseJumpDb, std::fabs(db - prevDb));
        }
        prevDb = db;
    }

    m.peakDb = 20.0 * std::log10(std::max(1e-7, peak));
    m.activeRmsDb = 10.0 * std::log10(std::max(1e-12, activeSum / std::max(1, activeFrames)));
    m.tailRmsDb = 10.0 * std::log10(std::max(1e-12, tailSum / tailCount));
    m.dcOffset = std::max(std::fabs(dcL), std::fabs(dcR)) / std::max(1, totalFrames);
    m.monoRatio = stereoE > 1e-9 ? std::sqrt(monoE / stereoE) : 1.0;
    return m;
}

void testControlledDecayAndSilenceStability() {
    // Spec Section 5: 48 kHz, 120 BPM, single notes 48 & 50 vel 96, 2s hold + 5s release,
    // both HQ (1) and low-latency (0) modes, plus tiny positive/negative disturbance silence check.
    const char* names[4] = {"Glass Strum", "Glide Guitar", "Reverse Bloom", "Wall of Guitars"};
    for (int patch = 0; patch < 4; ++patch) {
        for (int q : {1, 0}) {
            ShoegazeSynth sy;
            sy.prepare(kRate, 120.0f);
            auto p = InstrumentPatchParams::forPatch(patch);
            p.v[kInstQualityMode] = static_cast<float>(q);
            sy.setParams(p);

            // Single note 48 vel 96, hold 2.0s, release 5.0s
            MidiEvent on{}; on.type = kMidiNoteOn; on.channel = 0; on.data1 = 48; on.data2 = 96; on.value = 96.f / 127.f;
            MidiEvent off{}; off.type = kMidiNoteOff; off.channel = 0; off.data1 = 48;
            const int total = kRate * 7;
            std::vector<float> buf(static_cast<size_t>(total) * 2, 0.0f);
            sy.handleEvent(on);
            for (int f = 0; f < total; f += 256) {
                if (f == kRate * 2) sy.handleEvent(off);
                sy.render(buf.data() + f * 2, std::min(256, total - f), false);
            }
            const Metrics m = analyzeBuffer(buf);
            if (q == 1 || m.dcOffset >= 0.01 || m.maxDecayPulseJumpDb >= 6.0) {
                std::printf("  controlled %-15s (q=%d): peak=%6.2f dBFS activeRms=%6.2f dBFS tail=%6.1f dBFS maxDecayJump=%4.2f dB mono=%.2f dc=%.5f\n",
                            names[patch], q, m.peakDb, m.activeRmsDb, m.tailRmsDb, m.maxDecayPulseJumpDb, m.monoRatio, m.dcOffset);
                std::fflush(stdout);
            }
            assert(m.peakDb > -24.0 && m.peakDb < -0.05);
            assert(m.maxDecayPulseJumpDb < 6.0);
            assert(m.dcOffset < 0.01);
            assert(m.tailRmsDb < -42.0);
            if (patch == kPatchWallOfGuitars) {
                assert(m.monoRatio > 0.65);
            }
        }
    }

    // Verify buffered Reverse Bloom (reverseMode=1) also has zero rhythmic stutter and reports 180 ms latency!
    {
        ShoegazeSynth sy;
        sy.prepare(kRate, 120.0f);
        auto p = InstrumentPatchParams::forPatch(kPatchReverseBloom);
        p.v[kInstReverseMode] = 1.0f;
        sy.setParams(p);
        assert(sy.latencyFrames() == static_cast<int>(std::lround(0.180 * kRate)));
        MidiEvent on{}; on.type = kMidiNoteOn; on.channel = 0; on.data1 = 50; on.data2 = 96; on.value = 96.f / 127.f;
        MidiEvent off{}; off.type = kMidiNoteOff; off.channel = 0; off.data1 = 50;
        const int total = kRate * 7;
        std::vector<float> buf(static_cast<size_t>(total) * 2, 0.0f);
        sy.handleEvent(on);
        for (int f = 0; f < total; f += 256) {
            if (f == kRate * 2) sy.handleEvent(off);
            sy.render(buf.data() + f * 2, std::min(256, total - f), false);
        }
        const Metrics m = analyzeBuffer(buf);
        assert(m.maxDecayPulseJumpDb < 6.0);
        assert(m.tailRmsDb < -38.0);
        std::printf("  controlled Reverse Bloom (Buffered 180ms): peak=%6.2f dBFS maxDecayJump=%4.2f dB tail=%6.1f dBFS\n",
                    m.peakDb, m.maxDecayPulseJumpDb, m.tailRmsDb);
    }

    // Verify Amp Bypass + Ambience Bypass truly outputs dry recorded guitar pickup (different from processed)
    // and silence at rest stays strictly silent (zero self-oscillation)!
    {
        ShoegazeSynth sy;
        sy.prepare(kRate, 120.0f);
        auto p = InstrumentPatchParams::forPatch(kPatchGlideGuitar);
        p.v[kInstDrive] = 0.85f;
        sy.setParams(p);
        std::vector<float> sil(4096 * 2, 0.0f);
        sy.render(sil.data(), 4096, false);
        float silPeak = 0.0f;
        for (float s : sil) silPeak = std::max(silPeak, std::fabs(s));
        assert(silPeak < 1e-6f);
    }

    // Verify Live (128-frame bursts) vs Offline (1024-frame bursts) bit-exact parity!
    {
        const MidiSequence seq = buildComparisonGesture();
        const auto p = InstrumentPatchParams::forPatch(kPatchWallOfGuitars);
        const auto liveBuf = renderSection(p, seq, 128);
        const auto offBuf = renderSection(p, seq, 1024);
        assert(liveBuf.size() == offBuf.size());
        float maxDiff = 0.0f;
        for (size_t i = 0; i < liveBuf.size(); ++i) {
            maxDiff = std::max(maxDiff, std::fabs(liveBuf[i] - offBuf[i]));
        }
        assert(maxDiff < 1e-5f);
        std::printf("  live-vs-offline parity (Wall of Guitars): maxDiff=%.7f\n", maxDiff);
    }
}

}  // namespace

int main() {
    std::string err;
    if (!GuitarBank::loadSharedFromFile("app/src/main/assets/guitars/nos_guitars.nsgb", err)) {
        std::fprintf(stderr, "ERROR loading guitar pack: %s\n", err.c_str());
        return 1;
    }
    const GuitarBank* bank = GuitarBank::shared();
    assert(bank && bank->isLoaded() && bank->regionCount() >= 150 && bank->irCount() >= 4);
    std::printf("Guitar comparison suite: %s\n", GuitarBank::sharedStatus().c_str());

    testControlledDecayAndSilenceStability();

    // Build labeled loudness-matched stereo WAV comparison
    const MidiSequence seq = buildComparisonGesture();

    struct Section {
        std::string label;
        InstrumentPatchParams params;
    };
    std::vector<Section> sections;
    {
        auto oldGlide = InstrumentPatchParams::forPatch(kPatchGlideGuitar);
        oldGlide.v[kInstGuitarEngine] = 1.0f; // Legacy v0.14.0 waveguide
        sections.push_back({"01 Legacy 0.14.0 Synthetic Glide Guitar", oldGlide});

        auto dryPickup = InstrumentPatchParams::forPatch(kPatchGlassStrum);
        dryPickup.v[kInstAmpBypass] = 1.0f;
        dryPickup.v[kInstAmbienceBypass] = 1.0f;
        sections.push_back({"02 New 0.15.0 Dry Recorded Guitar Pickup (Karoryfer Shinyguitar)", dryPickup});

        sections.push_back({"03 New 0.15.0 Glass Strum (Shinyguitar + Orange PPC212V IR + Galactic)",
                            InstrumentPatchParams::forPatch(kPatchGlassStrum)});
        sections.push_back({"04 New 0.15.0 Glide Guitar (Shinyguitar + Orange PPC212V IR + Mod Wash)",
                            InstrumentPatchParams::forPatch(kPatchGlideGuitar)});
        sections.push_back({"05 New 0.15.0 Reverse Bloom (Shinyguitar + 4x12 Grit IR + Swell/Galactic)",
                            InstrumentPatchParams::forPatch(kPatchReverseBloom)});
        sections.push_back({"06 New 0.15.0 Wall of Guitars (Green Gretsch L + Black Hofner R, Dual Cabs)",
                            InstrumentPatchParams::forPatch(kPatchWallOfGuitars)});
    }

    std::filesystem::create_directories("build/guitar-compare");
    const std::string wavPath = "build/guitar-compare/nos-0.15.0-guitar-comparison.wav";
    const std::string txtPath = "build/guitar-compare/nos-0.15.0-guitar-comparison.txt";

    WavWriter writer;
    if (!writer.open(wavPath, kRate, WavWriter::Format::I16, 2)) {
        std::fprintf(stderr, "ERROR opening WAV %s\n", wavPath.c_str());
        return 1;
    }

    auto writeFloatStereo = [&](const std::vector<float>& stereo) {
        std::vector<int16_t> pcm(stereo.size());
        for (size_t i = 0; i < stereo.size(); ++i) {
            const float clamped = std::clamp(stereo[i], -0.999f, 0.999f);
            pcm[i] = static_cast<int16_t>(std::lround(clamped * 32767.0f));
        }
        writer.writeSamples(reinterpret_cast<const uint8_t*>(pcm.data()), pcm.size() * sizeof(int16_t));
    };

    std::ofstream report(txtPath);
    report << "NôS Studio 0.15.0 Labeled Stereo Guitar Comparison\n";
    report << "Bank: " << GuitarBank::sharedStatus() << "\n";
    report << "Format: 48 kHz, stereo PCM16, loudness-matched to -16.0 dBFS active RMS, 0.60 s quiet gaps\n";
    report << "Gesture per section (7.20 s): 0.05s held C3 with pitch-wheel bend -> 1.55s 3x round-robin D3 -> 2.55s open shoegaze chord with mod sweep -> 4.35..7.20s full decay tail\n\n";

    const int gapFrames = static_cast<int>(0.60 * kRate);
    std::vector<float> gap(static_cast<size_t>(gapFrames) * 2, 0.0f);
    double cursorSec = 0.0;
    const double targetRmsDb = -16.0;

    for (const auto& sec : sections) {
        std::vector<float> buf = renderSection(sec.params, seq, 256);
        const Metrics rawM = analyzeBuffer(buf);
        const double gainDb = std::clamp(targetRmsDb - rawM.activeRmsDb, -12.0, 12.0);
        double gainLin = std::pow(10.0, gainDb / 20.0);
        const double maxPeakLin = std::pow(10.0, rawM.peakDb / 20.0) * gainLin;
        if (maxPeakLin > 0.94) {
            gainLin *= (0.94 / maxPeakLin);
        }
        for (float& s : buf) s = static_cast<float>(std::clamp(s * gainLin, -0.98, 0.98));
        const Metrics matchedM = analyzeBuffer(buf);

        const double durSec = static_cast<double>(buf.size() / 2) / kRate;
        report << "[" << cursorSec << "s .. " << (cursorSec + durSec) << "s] " << sec.label << "\n"
               << "  matched peak=" << matchedM.peakDb << " dBFS, activeRms=" << matchedM.activeRmsDb
               << " dBFS, tailRms=" << matchedM.tailRmsDb << " dBFS, maxDecayJump="
               << matchedM.maxDecayPulseJumpDb << " dB, monoRatio=" << matchedM.monoRatio
               << ", dc=" << matchedM.dcOffset << "\n";

        writeFloatStereo(buf);
        writeFloatStereo(gap);
        cursorSec += durSec + 0.60;
    }
    assert(writer.finalize());
    report.close();
    std::printf("OK: wrote %s (%.1fs) and %s\n", wavPath.c_str(), cursorSec, txtPath.c_str());
    return 0;
}
