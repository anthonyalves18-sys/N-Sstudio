// SPDX-License-Identifier: GPL-3.0-or-later
// Studio-grade vocal pitch analysis, acoustic consonant/sibilant/plosive guard,
// pYIN reference detector (Mauch & Dixon 2014), SwiftF0 + 48 kHz sub-cent hybrid
// front-end, and note-aware contour separation for NôS Studio.
#pragma once

#include "SwiftF0.h"
#include "vendor/signalsmith-linear/fft.h"

#include <algorithm>
#include <cmath>
#include <complex>
#include <cstdint>
#include <functional>
#include <limits>
#include <vector>

namespace studio_pitch {

constexpr float kPi = 3.14159265358979323846f;

inline float hzToMidi(float hz) {
    return hz > 0.f ? (69.f + 12.f * std::log2(hz / 440.f)) : 0.f;
}

inline float midiToHz(float midi) {
    return 440.f * std::pow(2.f, (midi - 69.f) / 12.f);
}

inline int scaleTarget(float midi, int key, int scale) {
    constexpr int kMasks[] = {0xfff, 0xab5, 0x5ad};
    const int mask = kMasks[std::clamp(scale, 0, 2)];
    int note = int(std::lround(midi));
    float best = 100.f;
    for (int k = int(std::floor(midi)) - 2; k <= int(std::ceil(midi)) + 3; ++k) {
        const float d = std::abs(midi - float(k));
        if (d < best && (mask & (1 << ((k - key + 120) % 12)))) {
            note = k;
            best = d;
        }
    }
    return note;
}

// ---------------------------------------------------------------------------
// Zero-phase 2nd-order Butterworth IIR filters (filtfilt with mirror padding).
// Running forward + backward produces exact 0-sample group delay and an LR4
// (-24 dB/oct, -6 dB at fc) magnitude response so low + (x - low) == x exactly.
// ---------------------------------------------------------------------------
struct BiquadCoeffs {
    double b0 = 1.0, b1 = 0.0, b2 = 0.0, a1 = 0.0, a2 = 0.0;
};

inline BiquadCoeffs butterworth2Lowpass(double fc, double fs) {
    fc = std::clamp(fc, 10.0, fs * 0.45);
    const double k = std::tan(3.14159265358979323846 * fc / fs);
    const double k2 = k * k;
    const double s2 = 1.4142135623730950488;
    const double norm = 1.0 / (1.0 + s2 * k + k2);
    return {k2 * norm, 2.0 * k2 * norm, k2 * norm, 2.0 * (k2 - 1.0) * norm,
            (1.0 - s2 * k + k2) * norm};
}

inline BiquadCoeffs butterworth2Highpass(double fc, double fs) {
    fc = std::clamp(fc, 10.0, fs * 0.45);
    const double k = std::tan(3.14159265358979323846 * fc / fs);
    const double k2 = k * k;
    const double s2 = 1.4142135623730950488;
    const double norm = 1.0 / (1.0 + s2 * k + k2);
    return {norm, -2.0 * norm, norm, 2.0 * (k2 - 1.0) * norm, (1.0 - s2 * k + k2) * norm};
}

inline void zeroPhaseFilter(const float* in, float* out, size_t n, const BiquadCoeffs& c) {
    if (n == 0) return;
    if (n < 4) {
        std::copy(in, in + n, out);
        return;
    }
    const size_t pad = std::min<size_t>(n - 1, 96);
    std::vector<float> tmp(n + 2 * pad);
    const float edgeL = in[0], edgeR = in[n - 1];
    for (size_t i = 0; i < pad; ++i) tmp[i] = 2.f * edgeL - in[pad - i];
    std::copy(in, in + n, tmp.data() + pad);
    for (size_t i = 0; i < pad; ++i) tmp[pad + n + i] = 2.f * edgeR - in[n - 2 - i];

    const size_t total = tmp.size();
    // Forward pass (DF2T)
    double z1 = 0.0, z2 = 0.0;
    for (size_t i = 0; i < total; ++i) {
        const double x = double(tmp[i]);
        const double y = c.b0 * x + z1;
        z1 = c.b1 * x - c.a1 * y + z2;
        z2 = c.b2 * x - c.a2 * y;
        tmp[i] = float(y);
    }
    // Backward pass (DF2T)
    z1 = 0.0;
    z2 = 0.0;
    for (size_t i = total; i-- > 0;) {
        const double x = double(tmp[i]);
        const double y = c.b0 * x + z1;
        z1 = c.b1 * x - c.a1 * y + z2;
        z2 = c.b2 * x - c.a2 * y;
        tmp[i] = float(y);
    }
    std::copy(tmp.data() + pad, tmp.data() + pad + n, out);
}

// ---------------------------------------------------------------------------
// Per-frame analysis & contour data structures (5 ms internal grid)
// ---------------------------------------------------------------------------
struct PitchFrame {
    float hz = 0.f;          // refined fundamental frequency (0 = unvoiced)
    float conf = 0.f;        // neural / HMM voicing confidence [0..1]
    float periodicity = 0.f; // full-rate local normalized autocorrelation r(T0) [0..1]
    float rms = 0.f;         // local RMS amplitude
    float hfRatio = 0.f;     // HF (>3.2 kHz) / LF (<2.4 kHz) energy ratio
    float zcr = 0.f;         // local zero-crossing rate [0..1]
    bool voiced = false;
};

struct ContourFrame {
    float inHz = 0.f;        // analyzed voiced Hz (0 if unvoiced)
    float conf = 0.f;
    float periodicity = 0.f;
    float shiftSt = 0.f;     // pitch shift in semitones [-12..+12]
    float formantHz = 0.f;   // smooth fundamental estimate for formant preservation
    int targetNote = 0;      // intended MIDI note (0 if unvoiced)
    bool voiced = false;     // true inside periodic voiced islands
    bool inRegion = false;   // true when overridden by a Vocal Editor PitchRegion
};

struct AnalysisResult {
    int hop = 240;           // samples per frame (~5 ms)
    int rate = 48000;
    std::vector<PitchFrame> frames;
};

struct ContourParams {
    int key = 0;             // 0..11
    int scale = 0;           // 0=Chromatic, 1=Major, 2=Natural minor
    float strengthPct = 85.f;
    float retuneMs = 45.f;
    float humanizePct = 40.f;
    float toleranceCt = 8.f;
    bool preserveFormants = true;
    float formantShiftSt = 0.f;
};

// ---------------------------------------------------------------------------
// Reference pYIN Detector (Mauch & Dixon 2014):
// 64 ms FFT-accelerated YIN + Beta(2,18) candidate probabilities + Viterbi HMM.
// Implemented cleanly in C++17 for head-to-head real-vocal benchmarking vs SwiftF0.
// ---------------------------------------------------------------------------
inline AnalysisResult analyzePyin(const float* mono, size_t len, int rate,
                                  const std::function<bool()>& cancelled = {}) {
    AnalysisResult res;
    res.rate = rate;
    res.hop = std::max(1, rate / 100);  // 10 ms hop for pYIN
    if (!mono || len == 0 || rate <= 0) return res;

    const size_t N = (len + res.hop - 1) / res.hop;
    res.frames.resize(N);

    // 64 ms analysis window -> W = power-of-2 >= 0.064 * rate (e.g. 4096 @ 48 kHz = 85 ms, L = 2048 = 42.7 ms)
    int W = 1024;
    while (W < int(std::ceil(rate * 0.064))) W <<= 1;
    W = std::min(W, 8192);
    const int L = W / 2;  // correlation integration window & max lag span
    const int minLag = std::max(8, int(std::floor(double(rate) / 1200.0)));
    const int maxLag = std::min(L - 2, int(std::ceil(double(rate) / 50.0)));

    // 50..1200 Hz pitch grid at 1/5 semitone (20 cents) resolution: ~276 states + 1 unvoiced state
    constexpr float kMinMidi = 31.0f;  // ~49 Hz
    constexpr float kMaxMidi = 87.0f;  // ~1244 Hz
    constexpr float kStepSt = 0.2f;    // 20 cents per HMM state
    const int nPitch = int(std::round((kMaxMidi - kMinMidi) / kStepSt)) + 1;
    const int nStates = nPitch + 1;    // last state = unvoiced
    const int unvState = nPitch;

    // Precompute FFT engine (size 2*W for linear cross-correlation without circular wrap)
    const int fftN = W;
    signalsmith::linear::RealFFT<float> fft(fftN);
    std::vector<float> bufA(fftN, 0.f), bufB(fftN, 0.f), corr(fftN, 0.f);
    std::vector<std::complex<float>> specA(fftN / 2), specB(fftN / 2), prod(fftN / 2);
    std::vector<float> cumSq(W + 1, 0.f), diff(L, 0.f), cmnd(L, 1.f);

    float trackPeak = 0.f;
    for (size_t k = 0; k < len; ++k) trackPeak = std::max(trackPeak, std::abs(mono[k]));
    const float silThresh = std::max(1e-4f, trackPeak * 1.2e-3f);

    // Per-frame refined pitch observation per HMM bin (to recover exact continuous Hz after Viterbi)
    struct ObsCand { int state; float hz; float prob; float cmndVal; };
    std::vector<std::vector<ObsCand>> allCands(N);

    // Precompute Beta(2,18) CDF on [0, 1] via 256-bin table (pYIN threshold prior)
    constexpr int kBetaN = 256;
    std::array<float, kBetaN + 1> betaTail{};
    {
        double sum = 0.0;
        std::array<double, kBetaN + 1> pdf{};
        for (int i = 0; i <= kBetaN; ++i) {
            const double x = double(i) / kBetaN;
            pdf[i] = x * std::pow(1.0 - x, 17.0);
            sum += pdf[i];
        }
        double acc = 0.0;
        for (int i = kBetaN; i >= 0; --i) {
            acc += pdf[i];
            betaTail[i] = float(acc / std::max(sum, 1e-12));
        }
    }

    for (size_t i = 0; i < N; ++i) {
        if (cancelled && (i & 31) == 0 && cancelled()) { res.frames.clear(); return res; }
        const int64_t center = int64_t(i) * res.hop;
        const int64_t start = center - W / 2;

        double sqSum = 0.0;
        cumSq[0] = 0.f;
        for (int k = 0; k < W; ++k) {
            const int64_t idx = start + k;
            const float v = (idx >= 0 && idx < int64_t(len)) ? mono[idx] : 0.f;
            bufB[k] = v;
            bufA[k] = (k < L) ? v : 0.f;
            sqSum += double(v) * double(v);
            cumSq[k + 1] = float(sqSum);
        }
        const float rms = std::sqrt(float(sqSum / W));
        res.frames[i].rms = rms;
        if (rms < silThresh) continue;

        // Cross-correlation r(tau) = sum_{j=0}^{L-1} x[j] * x[j + tau] via RealFFT
        fft.fft(bufA.data(), specA.data());
        fft.fft(bufB.data(), specB.data());
        // DC and Nyquist packed in [0].real and [0].imag
        prod[0] = std::complex<float>(specA[0].real() * specB[0].real(),
                                      specA[0].imag() * specB[0].imag());
        for (int b = 1; b < fftN / 2; ++b) prod[b] = std::conj(specA[b]) * specB[b];
        fft.ifft(prod.data(), corr.data());
        const float invN = 1.f / float(fftN);

        const float E0 = cumSq[L];
        double running = 0.0;
        cmnd[0] = 1.f;
        for (int tau = 1; tau < L; ++tau) {
            const float E1 = cumSq[tau + L] - cumSq[tau];
            const float r = corr[tau] * invN;
            const float d = std::max(0.f, E0 + E1 - 2.f * r);
            diff[tau] = d;
            running += double(d);
            cmnd[tau] = running > 1e-12 ? float(double(d) * tau / running) : 1.f;
        }

        // Collect local minima using exact Mauch & Dixon (2014) Eq. 5:
        // A minimum at lag tau is selected by YIN iff threshold theta falls in [cmnd[tau], prevMin),
        // giving exact marginal probability betaCdf(prevMin) - betaCdf(cmnd[tau]) (sums <= 1.0!).
        float pVoicedTotal = 0.f;
        float prevMin = 0.45f;
        std::vector<ObsCand> cands;
        for (int tau = minLag + 1; tau < maxLag; ++tau) {
            const float a = cmnd[tau - 1], b = cmnd[tau], c = cmnd[tau + 1];
            if (b <= a && b < c && b < 0.45f) {
                const float denom = a + c - 2.f * b;
                const float delta = std::abs(denom) > 1e-7f ? std::clamp(0.5f * (a - c) / denom, -0.5f, 0.5f) : 0.f;
                const float hz = float(rate) / (float(tau) + delta);
                const float midi = hzToMidi(hz);
                const int st = std::clamp(int(std::lround((midi - kMinMidi) / kStepSt)), 0, nPitch - 1);
                float p = 0.f;
                if (b < prevMin) {
                    const int iLo = std::clamp(int(std::floor(b * kBetaN)), 0, kBetaN);
                    const int iHi = std::clamp(int(std::floor(prevMin * kBetaN)), 0, kBetaN);
                    // betaTail[x] = P(theta >= x), so P(b <= theta < prevMin) = betaTail[iLo] - betaTail[iHi]
                    p = std::max(0.f, betaTail[iLo] - betaTail[iHi]);
                    prevMin = b;
                }
                // Small secondary probability mass for clean subharmonics (handles strong 2nd harmonic)
                p = std::max(p, b < 0.12f ? 0.04f : 0.005f);
                cands.push_back({st, hz, p, b});
                pVoicedTotal += p;
            }
        }
        if (!cands.empty()) {
            const float targetV = std::min(0.96f, pVoicedTotal);
            const float scaleP = targetV / std::max(pVoicedTotal, 1e-6f);
            for (auto& c : cands) c.prob *= scaleP;
            allCands[i] = std::move(cands);
        }
    }

    // Viterbi HMM decoding (log-domain)
    const float kNegInf = -1e20f;
    const float kFloorLogP = std::log(1e-6f);
    std::vector<float> prev(nStates, kFloorLogP), curr(nStates, kNegInf);
    prev[unvState] = std::log(0.6f);
    std::vector<int16_t> back(N * nStates, int16_t(unvState));

    const float logStayUnv = std::log(0.95f);
    // Mauch & Dixon (2014) pair one unvoiced state per pitch state so entering voiced
    // pays log(p_uv_to_v) rather than dividing by nPitch.
    const float logUnvToVoiced = std::log(0.05f);
    const float logVoicedToUnv = std::log(0.04f);
    constexpr int kMaxJumpStates = 12; // +/- 2.4 semitones per 10 ms hop
    std::array<float, kMaxJumpStates + 1> transLog{};
    {
        double sum = 0.0;
        for (int d = -kMaxJumpStates; d <= kMaxJumpStates; ++d) {
            sum += std::exp(-0.5 * std::abs(double(d)) * 0.65);
        }
        for (int d = 0; d <= kMaxJumpStates; ++d) {
            transLog[d] = float(std::log(0.96 * std::exp(-0.5 * double(d) * 0.65) / sum));
        }
    }

    std::vector<float> obsLog(nStates);
    for (size_t t = 0; t < N; ++t) {
        if (cancelled && (t & 63) == 0 && cancelled()) { res.frames.clear(); return res; }
        std::fill(obsLog.begin(), obsLog.end(), kFloorLogP);
        float sumV = 0.f;
        for (const auto& c : allCands[t]) {
            const float lp0 = std::log(std::max(1e-6f, c.prob * 0.70f));
            if (lp0 > obsLog[c.state]) obsLog[c.state] = lp0;
            const float lp1 = std::log(std::max(1e-6f, c.prob * 0.15f));
            if (c.state > 0 && lp1 > obsLog[c.state - 1]) obsLog[c.state - 1] = lp1;
            if (c.state + 1 < nPitch && lp1 > obsLog[c.state + 1]) obsLog[c.state + 1] = lp1;
            sumV += c.prob;
        }
        obsLog[unvState] = std::log(std::clamp(1.f - sumV, 0.02f, 0.999f));

        // Transition into pitch states
        for (int s = 0; s < nPitch; ++s) {
            float best = prev[unvState] + logUnvToVoiced;
            int bestPrev = unvState;
            const int lo = std::max(0, s - kMaxJumpStates);
            const int hi = std::min(nPitch - 1, s + kMaxJumpStates);
            for (int ps = lo; ps <= hi; ++ps) {
                const float v = prev[ps] + transLog[std::abs(s - ps)];
                if (v > best) { best = v; bestPrev = ps; }
            }
            curr[s] = best + obsLog[s];
            back[t * nStates + s] = int16_t(bestPrev);
        }
        // Transition into unvoiced state
        {
            float best = prev[unvState] + logStayUnv;
            int bestPrev = unvState;
            for (int ps = 0; ps < nPitch; ++ps) {
                const float v = prev[ps] + logVoicedToUnv;
                if (v > best) { best = v; bestPrev = ps; }
            }
            curr[unvState] = best + obsLog[unvState];
            back[t * nStates + unvState] = int16_t(bestPrev);
        }
        // Normalize log-probs to avoid numeric drift
        float maxV = *std::max_element(curr.begin(), curr.end());
        for (float& v : curr) v -= maxV;
        prev.swap(curr);
    }

    int st = int(std::max_element(prev.begin(), prev.end()) - prev.begin());
    std::vector<int> path(N, unvState);
    for (size_t t = N; t-- > 0;) {
        path[t] = st;
        st = back[t * nStates + st];
    }

    for (size_t t = 0; t < N; ++t) {
        if (path[t] == unvState) continue;
        // Recover continuous sub-cent Hz from closest matching candidate, else state center
        float bestHz = midiToHz(kMinMidi + path[t] * kStepSt);
        float bestConf = 0.55f;
        int bestDist = 4;
        for (const auto& c : allCands[t]) {
            const int dist = std::abs(c.state - path[t]);
            if (dist < bestDist) {
                bestDist = dist;
                bestHz = c.hz;
                bestConf = std::clamp(1.f - c.cmndVal, 0.f, 1.f);
            }
        }
        res.frames[t].hz = bestHz;
        res.frames[t].conf = bestConf;
        res.frames[t].periodicity = bestConf;
        res.frames[t].voiced = true;
    }
    return res;
}

// ---------------------------------------------------------------------------
// Studio Hybrid Front-End:
//   1. SwiftF0 v0.3.0 (octave-proof harmonic ConvNet + neural voicing confidence)
//   2. 48 kHz Sub-Cent Guided Parabolic YIN Refiner inside +/-14% of SwiftF0 period
//   3. Full-band 5 ms Acoustic Consonant / Sibilant / Plosive / Breath Guard
// ---------------------------------------------------------------------------
inline AnalysisResult analyzeStudioHybrid(const float* mono, size_t len, int rate,
                                          const std::function<bool()>& cancelled = {}) {
    AnalysisResult res;
    res.rate = rate;
    res.hop = std::max(1, rate / 200);  // 5 ms grid (240 samples @ 48 kHz)
    if (!mono || len == 0 || rate <= 0) return res;

    // 1. Run SwiftF0 (16 kHz, 16 ms hop, octave-proof)
    swiftf0::Result sf = swiftf0::detect(mono, len, rate, 50.f, 1200.f, cancelled);
    if (sf.pitchHz.empty() || (cancelled && cancelled())) return res;

    // 2. Zero-phase band-splits:
    //    - lf950 (<950 Hz): immune to HF breathiness/formants for low-register F0 (<320 Hz) refinement
    //    - lf (<2.4 kHz): high-register F0 refinement & LF voiced energy
    //    - hf (>3.2 kHz): crisp sibilant/fricative detection
    std::vector<float> lf950(len), lf(len), hf(len);
    zeroPhaseFilter(mono, lf950.data(), len, butterworth2Lowpass(950.0, double(rate)));
    zeroPhaseFilter(mono, lf.data(), len, butterworth2Lowpass(2400.0, double(rate)));
    zeroPhaseFilter(mono, hf.data(), len, butterworth2Highpass(3200.0, double(rate)));

    float trackPeak = 0.f;
    for (size_t k = 0; k < len; ++k) trackPeak = std::max(trackPeak, std::abs(mono[k]));
    const float silThresh = std::max(1e-4f, trackPeak * 1.2e-3f);

    const size_t N = (len + res.hop - 1) / res.hop;
    res.frames.resize(N);

    const int halfMeas = std::max(16, int(std::lround(rate * 0.007)));  // +/- 7 ms = 14 ms acoustic window
    const double sfStep = (double(swiftf0::kSampleRate) / double(rate)) / double(swiftf0::kHop);
    const int sfN = int(sf.pitchHz.size());

    // Local buffer for small guided YIN search
    std::vector<float> dNormBuf;
    std::vector<float> rNormBuf;

    for (size_t i = 0; i < N; ++i) {
        if (cancelled && (i & 63) == 0 && cancelled()) { res.frames.clear(); return res; }
        const int64_t center = int64_t(i) * res.hop;
        const int64_t lo = std::max<int64_t>(0, center - halfMeas);
        const int64_t hi = std::min<int64_t>(int64_t(len), center + halfMeas);
        const int64_t cnt = std::max<int64_t>(1, hi - lo);

        double sq = 0.0, lfSq = 0.0, hfSq = 0.0;
        int zc = 0;
        float prevS = mono[lo];
        for (int64_t k = lo; k < hi; ++k) {
            const float s = mono[k];
            const float l = lf[k];
            const float h = hf[k];
            sq += double(s) * double(s);
            lfSq += double(l) * double(l);
            hfSq += double(h) * double(h);
            if ((s >= 0.f && prevS < 0.f) || (s < 0.f && prevS >= 0.f)) ++zc;
            prevS = s;
        }
        PitchFrame& pf = res.frames[i];
        pf.rms = std::sqrt(float(sq / double(cnt)));
        pf.hfRatio = float(hfSq / (lfSq + 1e-12));
        pf.zcr = float(zc) / float(cnt);

        // Interpolate SwiftF0 confidence & log-Hz at this exact 5 ms timestamp
        const double posSf = double(center) * sfStep;
        const int idx0 = std::clamp(int(std::floor(posSf)), 0, sfN - 1);
        const int idx1 = std::min(sfN - 1, idx0 + 1);
        const float frac = float(std::clamp(posSf - double(idx0), 0.0, 1.0));
        const float c0 = sf.confidence[idx0], c1 = sf.confidence[idx1];
        const float h0 = sf.pitchHz[idx0], h1 = sf.pitchHz[idx1];
        const float confSf = c0 * (1.f - frac) + c1 * frac;
        float hzSf = 0.f;
        if (c0 >= 0.25f && c1 >= 0.25f && h0 > 45.f && h1 > 45.f &&
            std::abs(std::log2(h1 / h0)) < 0.5f) {
            hzSf = std::exp(std::log(h0) * (1.f - frac) + std::log(h1) * frac);
        } else if (c0 >= c1 && h0 > 45.f) {
            hzSf = h0;
        } else if (h1 > 45.f) {
            hzSf = h1;
        }
        pf.conf = confSf;

        if (pf.rms < silThresh || confSf < 0.28f || hzSf < 48.f || hzSf > 1250.f) {
            continue;
        }

        // 48 kHz Guided Sub-Cent Parabolic YIN Refinement strictly within +/-14% of SwiftF0 period.
        // Uses lf950 + 1.35*T0 for low registers (<320 Hz) so breathy/raspy low male voices with
        // vibrato retain >0.9 periodicity without dropping frames mid-vowel.
        const float tEst = float(rate) / hzSf;
        const int tauLo = std::max(8, int(std::floor(tEst * 0.86f)));
        const int tauHi = std::min(int(rate / 42), int(std::ceil(tEst * 1.14f)));
        if (tauHi <= tauLo + 2) {
            pf.hz = hzSf;
            continue;
        }
        const float* refSig = (hzSf < 320.f) ? lf950.data() : lf.data();
        const float periodMult = (hzSf < 320.f) ? 1.35f : 1.75f;
        const int winLen = std::clamp(int(std::lround(tEst * periodMult)), rate / 120, rate / 24);
        const int span = tauHi - tauLo + 1;
        dNormBuf.resize(span);
        rNormBuf.resize(span);

        int bestIdx = -1;
        float bestD = 1e9f;
        for (int tau = tauLo; tau <= tauHi; ++tau) {
            const int64_t s0 = std::clamp<int64_t>(center - (winLen + tau) / 2, 0,
                                                   std::max<int64_t>(0, int64_t(len) - winLen - tau));
            if (s0 + winLen + tau > int64_t(len)) {
                dNormBuf[tau - tauLo] = 2.f;
                rNormBuf[tau - tauLo] = 0.f;
                continue;
            }
            const float* __restrict__ p0 = refSig + s0;
            const float* __restrict__ p1 = p0 + tau;
            double e0 = 0.0, e1 = 0.0, dot = 0.0;
            for (int k = 0; k < winLen; ++k) {
                const double a = p0[k];
                const double b = p1[k];
                e0 += a * a;
                e1 += b * b;
                dot += a * b;
            }
            const double denomE = e0 + e1 + 1e-18;
            const float dN = float(std::max(0.0, e0 + e1 - 2.0 * dot) / denomE);
            const float rN = float(dot / std::sqrt(e0 * e1 + 1e-24));
            dNormBuf[tau - tauLo] = dN;
            rNormBuf[tau - tauLo] = rN;
            const float dev = (float(tau) - tEst) / tEst;
            const float score = dN + 0.02f * dev * dev;
            if (score < bestD) {
                bestD = score;
                bestIdx = tau - tauLo;
            }
        }

        if (bestIdx >= 0) {
            float refLag = float(tauLo + bestIdx);
            if (bestIdx > 0 && bestIdx + 1 < span) {
                const float a = dNormBuf[bestIdx - 1];
                const float b = dNormBuf[bestIdx];
                const float c = dNormBuf[bestIdx + 1];
                const float denom = a + c - 2.f * b;
                if (denom > 1e-7f) {
                    refLag += std::clamp(0.5f * (a - c) / denom, -0.5f, 0.5f);
                }
            }
            const float rPeak = std::clamp(rNormBuf[bestIdx], 0.f, 1.f);
            pf.periodicity = rPeak;
            if (rPeak >= 0.35f) {
                pf.hz = float(rate) / refLag;
            } else {
                pf.hz = hzSf;
            }
        }
    }

    // 3. Acoustic Consonant / Sibilant / Plosive / Breath Guard + Hysteresis Voicing
    std::vector<uint8_t> strong(N, 0), weak(N, 0), voiced(N, 0);
    for (size_t i = 0; i < N; ++i) {
        const PitchFrame& pf = res.frames[i];
        if (pf.hz < 48.f || pf.hz > 1250.f || pf.rms < silThresh) continue;
        // Sibilant / unvoiced fricative rejection (/s/, /sh/, /f/, /th/, /ch/) while allowing breathy vowels
        const bool sibilant = (pf.hfRatio > 2.25f && pf.zcr > 0.15f) || (pf.hfRatio > 3.6f);
        if (sibilant) continue;

        if ((pf.conf >= 0.48f && pf.periodicity >= 0.38f && pf.hfRatio < 2.15f) ||
            (pf.conf >= 0.62f && pf.periodicity >= 0.22f && pf.hfRatio < 1.85f) ||
            (pf.conf >= 0.36f && pf.periodicity >= 0.72f && pf.hfRatio < 1.65f)) {
            strong[i] = 1;
        }
        if ((pf.conf >= 0.30f && pf.periodicity >= 0.28f && pf.hfRatio < 2.55f && pf.zcr < 0.24f) ||
            (pf.conf >= 0.50f && pf.hfRatio < 1.95f)) {
            weak[i] = 1;
        }
    }
    // Hysteresis flood-fill from strong cores into adjacent weak frames
    for (size_t i = 0; i < N; ++i) {
        if (!strong[i] || voiced[i]) continue;
        voiced[i] = 1;
        for (int j = int(i) - 1; j >= 0 && weak[j] && !voiced[j]; --j) voiced[j] = 1;
        for (size_t j = i + 1; j < N && weak[j] && !voiced[j]; ++j) voiced[j] = 1;
    }

    // Plosive onset & trailing fricative edge trimming per voiced island
    size_t pos = 0;
    while (pos < N) {
        if (!voiced[pos]) { ++pos; continue; }
        size_t end = pos;
        while (end < N && voiced[end]) ++end;
        // Trim leading plosive / burst frames (up to 3 frames = 15 ms)
        size_t s = pos;
        while (s < end && (s - pos) < 3) {
            const PitchFrame& pf = res.frames[s];
            const float prevRms = s > 0 ? res.frames[s - 1].rms : 0.f;
            const bool bursty = (pf.periodicity < 0.50f && (pf.hfRatio > 1.15f || pf.rms > prevRms * 2.4f)) ||
                                (pf.conf < 0.45f && pf.periodicity < 0.40f);
            if (bursty) { voiced[s] = 0; ++s; } else break;
        }
        // Trim trailing breath/consonant smear frames (up to 3 frames = 15 ms)
        size_t e = end;
        while (e > s && (end - e) < 3) {
            const PitchFrame& pf = res.frames[e - 1];
            if (pf.hfRatio > 1.75f || (pf.conf < 0.45f && pf.periodicity < 0.40f)) {
                voiced[e - 1] = 0;
                --e;
            } else break;
        }
        pos = end;
    }

    // Bridge brief (up to 4-frame = 20 ms) intra-vowel glottal-creak / breath dips when pitch agrees
    for (size_t i = 1; i + 1 < N; ++i) {
        if (voiced[i]) continue;
        int l = -1, r = -1;
        for (int back = 1; back <= 4 && int(i) - back >= 0; ++back) {
            if (voiced[i - back]) { l = int(i) - back; break; }
        }
        for (int fwd = 1; fwd <= 4 && i + fwd < N; ++fwd) {
            if (voiced[i + fwd]) { r = int(i) + fwd; break; }
        }
        if (l >= 0 && r >= 0 && (r - l) <= 5) {
            const PitchFrame& pf = res.frames[i];
            const float mL = hzToMidi(res.frames[l].hz);
            const float mR = hzToMidi(res.frames[r].hz);
            if (std::abs(mL - mR) < 0.90f && pf.hfRatio < 1.25f && pf.rms > silThresh * 1.5f) {
                const float frac = float(int(i) - l) / float(r - l);
                res.frames[i].hz = midiToHz(mL + frac * (mR - mL));
                res.frames[i].conf = std::max(res.frames[i].conf, 0.45f);
                res.frames[i].periodicity = std::max(res.frames[i].periodicity, 0.45f);
                voiced[i] = 1;
            }
        }
    }

    // Discard tiny isolated islands (< 20 ms = 4 frames) unless ultra-clean periodic tone
    pos = 0;
    while (pos < N) {
        if (!voiced[pos]) { ++pos; continue; }
        size_t end = pos;
        float maxPer = 0.f, maxConf = 0.f;
        while (end < N && voiced[end]) {
            maxPer = std::max(maxPer, res.frames[end].periodicity);
            maxConf = std::max(maxConf, res.frames[end].conf);
            ++end;
        }
        if ((end - pos) < 4 && !(maxPer > 0.88f && maxConf > 0.85f)) {
            for (size_t k = pos; k < end; ++k) voiced[k] = 0;
        }
        pos = end;
    }

    // Finalize voiced flags and repair 1-to-3-frame isolated octave or pitch glitch runs
    for (size_t i = 0; i < N; ++i) {
        res.frames[i].voiced = (voiced[i] != 0);
        if (!res.frames[i].voiced) res.frames[i].hz = 0.f;
    }
    for (size_t i = 1; i + 1 < N; ++i) {
        if (!res.frames[i].voiced || !res.frames[i - 1].voiced) continue;
        const float mL = hzToMidi(res.frames[i - 1].hz);
        // Check 1..3 frame isolated octave/pitch spikes bounded by consistent neighbors
        for (size_t run = 1; run <= 3 && i + run < N; ++run) {
            if (!res.frames[i + run].voiced) break;
            const float mR = hzToMidi(res.frames[i + run].hz);
            if (std::abs(mL - mR) < 0.70f) {
                const float midRef = 0.5f * (mL + mR);
                bool allOutliers = true;
                for (size_t k = 0; k < run; ++k) {
                    if (!res.frames[i + k].voiced) { allOutliers = false; break; }
                    const float diff = std::abs(hzToMidi(res.frames[i + k].hz) - midRef);
                    if (diff < (run == 1 ? 1.5f : 10.5f)) { allOutliers = false; break; }
                }
                if (allOutliers) {
                    for (size_t k = 0; k < run; ++k) {
                        const float frac = float(k + 1) / float(run + 1);
                        res.frames[i + k].hz = midiToHz(mL + frac * (mR - mL));
                    }
                    break;
                }
            }
        }
    }
    return res;
}

// ---------------------------------------------------------------------------
// Note-Aware Target Selection, Vibrato/Drift Decomposition & Region Override
// Solves Legacy bugs #6 (cross-note yip/overshoot + attack flattening) and #7
// (PitchRegion interaction with global note `held` counter).
// ---------------------------------------------------------------------------
inline std::vector<ContourFrame> computeStudioContour(
        const AnalysisResult& analysis, const ContourParams& cp,
        const float* edits, size_t editCount) {
    const size_t N = analysis.frames.size();
    std::vector<ContourFrame> out(N);
    if (N == 0) return out;

    const float hopMs = 1000.f * float(analysis.hop) / float(analysis.rate);
    const float strength = std::clamp(cp.strengthPct * 0.01f, 0.f, 1.f);
    const float human = std::clamp(cp.humanizePct * 0.01f, 0.f, 1.f);
    const float retuneMs = std::max(0.f, cp.retuneMs);
    const float tolSt = std::max(0.f, cp.toleranceCt * 0.01f);

    std::vector<float> rawMidi(N, 0.f);
    for (size_t i = 0; i < N; ++i) {
        out[i].inHz = analysis.frames[i].hz;
        out[i].conf = analysis.frames[i].conf;
        out[i].periodicity = analysis.frames[i].periodicity;
        out[i].voiced = analysis.frames[i].voiced && analysis.frames[i].hz > 0.f;
        if (out[i].voiced) rawMidi[i] = hzToMidi(out[i].inHz);
    }

    // Helper: zero-phase Tukey smoother over [lo, hi) clamped strictly inside bounds.
    // (+/-105 ms spans ~1 full 4.8-5.5 Hz vibrato cycle, attenuating vibrato by >98%.)
    // When edgePreserving is true (note segmentation pass), applies a continuous
    // Gaussian bilateral pitch-range kernel (sigma = 0.45 st) weighted by voiced
    // confidence instead of an abrupt hard-cutoff cliff, preventing inconsistent
    // target flips across small pitch differences (e.g. 250 Hz vs 252 Hz plateaus)
    // while keeping boundary vibrato centered cleanly on its sustained note.
    const int vibHalf = std::max(4, int(std::lround(105.0f / hopMs)));
    constexpr float kBilateralSigmaSt = 0.45f;
    constexpr float kInvTwoSigmaSq = 0.5f / (kBilateralSigmaSt * kBilateralSigmaSt);
    auto tukeySmooth = [&](size_t idx, size_t lo, size_t hi, bool edgePreserving) -> float {
        const float centerMidi = rawMidi[idx];
        const float centerConf = std::clamp(out[idx].conf, 0.15f, 1.0f);
        double wsum = double(centerConf);
        double vsum = double(centerConf) * double(centerMidi);
        for (int dir : {-1, 1}) {
            for (int step = 1; step <= vibHalf; ++step) {
                const int j = int(idx) + dir * step;
                if (j < int(lo) || j >= int(hi) || !out[j].voiced) break;
                const float norm = float(step) / float(vibHalf + 1);
                float w = norm <= 0.65f ? 1.f : 0.5f * (1.f + std::cos(kPi * (norm - 0.65f) / 0.35f));
                if (edgePreserving) {
                    const float diff = rawMidi[j] - centerMidi;
                    const float rangeW = std::exp(-diff * diff * kInvTwoSigmaSq);
                    const float confW = std::clamp(out[j].conf, 0.15f, 1.0f);
                    w *= rangeW * confW;
                }
                wsum += double(w);
                vsum += double(w) * double(rawMidi[j]);
            }
        }
        return float(vsum / wsum);
    };

    // Process each contiguous voiced island independently
    struct NoteSeg { size_t start, end; int target; };
    std::vector<float> autoShift(N, 0.f);

    size_t idx = 0;
    float lastVoicedHz = 0.f;
    while (idx < N) {
        if (!out[idx].voiced) {
            out[idx].formantHz = lastVoicedHz;
            ++idx;
            continue;
        }
        size_t islEnd = idx;
        while (islEnd < N && out[islEnd].voiced) ++islEnd;

        // Pass A: Edge-preserving pitch trend inside this island for stable note segmentation
        std::vector<float> trend(islEnd - idx);
        for (size_t i = idx; i < islEnd; ++i) {
            trend[i - idx] = tukeySmooth(i, idx, islEnd, true);
            lastVoicedHz = out[i].inHz;
            out[i].formantHz = out[i].inHz;
        }

        // Pass B: Note segmentation with continuous hysteresis
        const float hyst = 0.08f + 0.10f * human;
        std::vector<int> segNote(islEnd - idx, 0);
        int curNote = 0;
        const float trendBlend = std::clamp(std::max(human * 2.5f, retuneMs / 8.f), 0.f, 1.f);
        for (size_t k = 0; k < islEnd - idx; ++k) {
            const float basis = rawMidi[idx + k] + trendBlend * (trend[k] - rawMidi[idx + k]);
            int cand = scaleTarget(basis, cp.key, cp.scale);
            if (curNote != 0 && cand != curNote) {
                if (std::abs(basis - float(curNote)) < std::abs(basis - float(cand)) + hyst) {
                    cand = curNote;
                }
            }
            segNote[k] = cand;
            curNote = cand;
        }

        // Build segments & merge brief transient crossings (eliminates rapid note chatter on slides)
        std::vector<NoteSeg> segs;
        for (size_t k = 0; k < segNote.size();) {
            size_t e = k + 1;
            while (e < segNote.size() && segNote[e] == segNote[k]) ++e;
            segs.push_back({idx + k, idx + e, segNote[k]});
            k = e;
        }
        const float minSegMs = 20.f + 25.f * std::clamp(retuneMs / 15.f, 0.f, 1.f);
        const size_t minSegFrames = size_t(std::lround(minSegMs / hopMs));
        bool merged = true;
        while (merged && segs.size() > 1) {
            merged = false;
            for (size_t s = 0; s < segs.size(); ++s) {
                if (segs[s].end - segs[s].start >= minSegFrames) continue;
                // Merge tiny transient note into whichever neighbor is longer (or closer in pitch)
                if (s > 0 && s + 1 < segs.size() && segs[s - 1].target == segs[s + 1].target) {
                    segs[s - 1].end = segs[s + 1].end;
                    segs.erase(segs.begin() + s, segs.begin() + s + 2);
                    merged = true;
                    break;
                } else if (s > 0 && (s + 1 == segs.size() ||
                                     (segs[s - 1].end - segs[s - 1].start) >= (segs[s + 1].end - segs[s + 1].start))) {
                    segs[s - 1].end = segs[s].end;
                    segs.erase(segs.begin() + s);
                    merged = true;
                    break;
                } else if (s + 1 < segs.size()) {
                    segs[s + 1].start = segs[s].start;
                    segs.erase(segs.begin() + s);
                    merged = true;
                    break;
                }
            }
        }

        // Pass C: Separate note-level pitch offset, slow expressive drift, and vibrato.
        // Preserving slow drift + vibrato proportional to Humanize keeps sustained singing alive
        // instead of flattening relaxed notes to a robotic horizontal line, while Tolerance
        // genuinely leaves already in-tune micro-movements untouched.
        const float effRetuneMs = retuneMs + (retuneMs > 0.5f ? human * 35.f : human * 10.f);
        for (size_t s = 0; s < segs.size(); ++s) {
            const NoteSeg& seg = segs[s];
            // Confidence-weighted average pitch over the note segment anchors note-level tuning.
            double wSum = 0.0, mSum = 0.0;
            for (size_t i = seg.start; i < seg.end; ++i) {
                const double w = std::max(0.1, double(analysis.frames[i].conf));
                wSum += w;
                mSum += w * double(rawMidi[i]);
            }
            const float segMeanMidi = wSum > 0.0 ? float(mSum / wSum) : float(seg.target);

            for (size_t i = seg.start; i < seg.end; ++i) {
                out[i].targetNote = seg.target;
                const float center = tukeySmooth(i, seg.start, seg.end, false);
                const float vibratoDev = rawMidi[i] - center;
                // Slow intra-note drift around the segment's mean (capped to ±0.45 st so big off-pitch
                // scoops still get pulled into tune while subtle phrasing/expressive curves breathe).
                const float slowDrift = std::clamp(center - segMeanMidi, -0.45f, 0.45f);
                const float anchor = segMeanMidi + slowDrift * (1.f - 0.65f * human);
                const float centerErr = float(seg.target) - anchor;

                // Continuous soft deadzone applied to BOTH center correction and flattening so
                // Tolerance genuinely leaves in-tune expressive singing untouched.
                const float mag = std::abs(centerErr);
                const float corrCenter = (mag <= tolSt) ? 0.f
                                                        : std::copysign((mag - tolSt) * strength, centerErr);
                const float tolGate = (tolSt <= 1e-4f)
                        ? 1.f
                        : std::clamp((mag - 0.35f * tolSt) / std::max(0.05f, 0.65f * tolSt), 0.f, 1.f);

                // Keep `human` fraction of vibrato and slow natural drift; at human=0, flatten fully.
                const float naturalDev = vibratoDev + slowDrift * (0.65f * human);
                const float desired = corrCenter - naturalDev * strength * (1.f - human) * tolGate;

                // Continuous per-note engagement ramp (preserves natural onset scoop; zero cliff).
                float engage = 1.f;
                if (effRetuneMs > 0.5f) {
                    const float tInNoteMs = float(i - seg.start) * hopMs;
                    const float tauMs = effRetuneMs * 0.55f;
                    engage = (s == 0) ? (1.f - std::exp(-tInNoteMs / std::max(1.f, tauMs)))
                                      : (1.f - std::exp(-(tInNoteMs + hopMs) / std::max(1.f, tauMs * 0.85f)));
                    if (s > 0) engage = 0.35f + 0.65f * engage;
                }
                autoShift[i] = std::clamp(desired * engage, -12.f, 12.f);
            }
        }

        // Pass D: Smooth contiguous note boundaries symmetrically (prevents clicks/steps between legato notes)
        if (effRetuneMs > 1.5f && segs.size() > 1) {
            const int transHalf = std::clamp(int(std::lround(effRetuneMs * 0.30f / hopMs)), 2, 10);
            std::vector<float> blended(autoShift.begin() + idx, autoShift.begin() + islEnd);
            for (size_t s = 1; s < segs.size(); ++s) {
                const size_t bnd = segs[s].start;
                const size_t lo = std::max(segs[s - 1].start, bnd > size_t(transHalf) ? bnd - transHalf : 0);
                const size_t hi = std::min(segs[s].end, bnd + size_t(transHalf));
                const float leftVal = autoShift[lo];
                const float rightVal = autoShift[hi > 0 ? hi - 1 : 0];
                const float denom = float(std::max<size_t>(1, hi - lo));
                for (size_t i = lo; i < hi; ++i) {
                    const float u = float(i - lo) / denom;
                    const float c = 0.5f * (1.f - std::cos(kPi * u));
                    blended[i - idx] = leftVal + c * (rightVal - leftVal);
                }
            }
            std::copy(blended.begin(), blended.end(), autoShift.begin() + idx);
        }

        // Pass E: Gentle 3-tap zero-phase polish on natural mode shifts (eliminates frame-grid stair-stepping)
        if (effRetuneMs > 4.f && islEnd - idx >= 3) {
            std::vector<float> sm(islEnd - idx);
            sm[0] = autoShift[idx];
            sm.back() = autoShift[islEnd - 1];
            for (size_t k = 1; k + 1 < islEnd - idx; ++k) {
                sm[k] = 0.2f * autoShift[idx + k - 1] + 0.6f * autoShift[idx + k] + 0.2f * autoShift[idx + k + 1];
            }
            std::copy(sm.begin(), sm.end(), autoShift.begin() + idx);
        }

        idx = islEnd;
    }

    // Pass F: Vocal Editor PitchRegion authority (single-pass override, zero double-correction!)
    size_t region = 0;
    for (size_t i = 0; i < N; ++i) {
        if (!out[i].voiced) {
            out[i].shiftSt = 0.f;
            continue;
        }
        const float tick = float(int64_t(i) * analysis.hop);
        while (region < editCount && edits[region * 5 + 1] <= tick) ++region;

        float finalShift = autoShift[i];
        if (region < editCount && tick >= edits[region * 5]) {
            const float* r = edits + region * 5;
            const float width = std::min((r[1] - r[0]) * 0.5f, r[4] * float(analysis.rate) * 0.001f);
            auto ease = [](float a) {
                a = std::clamp(a, 0.f, 1.f);
                return a * a * (3.f - 2.f * a);
            };
            auto regionCorrection = [&](const float* q) -> float {
                const size_t qLo = std::min(N, size_t(std::max(0.f, std::floor(q[0] / float(analysis.hop)))));
                const size_t qHi = std::min(N, size_t(std::max(float(qLo + 1), std::ceil(q[1] / float(analysis.hop)))));
                const float rCenter = (human > 0.f) ? tukeySmooth(i, qLo, qHi, false) : rawMidi[i];
                const float rVibDev = rawMidi[i] - rCenter;
                const float regErr = (q[2] - rCenter) - rVibDev * (1.f - human);
                return std::clamp(regErr, -12.f, 12.f) * (q[3] * 0.01f);
            };

            float manual = regionCorrection(r);
            float weight = 1.f;
            if (width > 1e-3f && tick - r[0] < width) {
                const float t = ease((tick - r[0]) / width);
                if (region > 0 && std::abs(r[-4] - r[0]) < 1.f) {
                    manual += (regionCorrection(r - 5) - manual) * 0.5f * (1.f - t);
                } else {
                    weight = t;
                }
            } else if (width > 1e-3f && r[1] - tick < width) {
                const float t = ease((r[1] - tick) / width);
                if (region + 1 < editCount && std::abs(r[5] - r[1]) < 1.f) {
                    manual += (regionCorrection(r + 5) - manual) * 0.5f * (1.f - t);
                } else {
                    weight = t;
                }
            }
            finalShift = autoShift[i] + (manual - autoShift[i]) * weight;
            out[i].inRegion = true;
            if (weight >= 0.5f) out[i].targetNote = int(std::lround(r[2]));
        }
        out[i].shiftSt = std::clamp(finalShift, -12.f, 12.f);
    }

    // Back-fill formantHz before first voiced frame so formant base never jumps from 0
    float firstHz = 0.f;
    for (size_t i = 0; i < N; ++i) {
        if (out[i].inHz > 0.f) { firstHz = out[i].inHz; break; }
    }
    if (firstHz > 0.f) {
        for (size_t i = 0; i < N; ++i) {
            if (out[i].formantHz <= 0.f) out[i].formantHz = firstHz;
            else break;
        }
    }
    return out;
}

}  // namespace studio_pitch
