// SPDX-License-Identifier: GPL-3.0-or-later
// Studio-grade monophonic, formant-preserving TD-PSOLA vocal resynthesis engine.
// Features:
//  - Zero-phase Butterworth bandpass GCI pre-filtering (zero group delay)
//  - Per-island dominant glottal polarity lock
//  - Peak-energy anchor + bidirectional waveform-correlation epoch tracking
//  - Phase-coherent synthesis mark placement (0-sample latency, bit-transparent at 0 shift)
//  - GCI-aligned dual-grain morphing on steady vowels (eliminates down-shift buzz)
//  - Exact zero-echo grain support clamping + Catmull-Rom cubic resampling
//  - Independent formant preservation & formant shift via grain time-scaling (beta)
//  - Optional zero-phase LR4 harmonic/air band split for natural vocal breathiness
//  - Stereo-coherent mono-derived epochs & bit-exact unvoiced/consonant passthrough
#pragma once

#include "StudioPitch.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <functional>
#include <vector>

namespace studio_psola {

inline float readCubic(const float* x, int64_t len, double pos) {
    if (pos <= 0.0) return x[0];
    if (pos >= double(len - 1)) return x[len - 1];
    const int64_t i = int64_t(std::floor(pos));
    const float t = float(pos - double(i));
    const float xm1 = x[std::max<int64_t>(0, i - 1)];
    const float x0 = x[i];
    const float x1 = x[std::min<int64_t>(len - 1, i + 1)];
    const float x2 = x[std::min<int64_t>(len - 1, i + 2)];
    const float c0 = x0;
    const float c1 = 0.5f * (x1 - xm1);
    const float c2 = xm1 - 2.5f * x0 + 2.f * x1 - 0.5f * x2;
    const float c3 = 0.5f * (x2 - xm1) + 1.5f * (x0 - x1);
    return ((c3 * t + c2) * t + c1) * t + c0;
}

inline double parabolicPeak(const float* y, int idx, int len) {
    if (idx <= 0 || idx + 1 >= len) return double(idx);
    const double a = y[idx - 1], b = y[idx], c = y[idx + 1];
    const double denom = a + c - 2.0 * b;
    if (denom >= -1e-12) return double(idx);  // not a concave peak
    return double(idx) + std::clamp(0.5 * (a - c) / denom, -0.5, 0.5);
}

struct PitchMarks {
    std::vector<double> pos;       // exact sample positions in full-take coordinates
    std::vector<float> cycleCorr;  // normalized correlation with previous cycle [0..1]
};

// Extract phase-coherent GCI pitch marks across a contiguous voiced island [islStartFrame, islEndFrame).
inline PitchMarks extractIslandMarks(const float* mono, int64_t totalFrames, int rate, int hop,
                                     const std::vector<studio_pitch::ContourFrame>& contour,
                                     size_t islStartFrame, size_t islEndFrame) {
    PitchMarks out;
    if (islEndFrame <= islStartFrame) return out;

    // Collect median F0 & pick cleanest high-energy interior anchor frame
    std::vector<float> hzList;
    hzList.reserve(islEndFrame - islStartFrame);
    size_t anchorFrame = islStartFrame;
    float bestAnchorScore = -1.f;
    for (size_t f = islStartFrame; f < islEndFrame; ++f) {
        const auto& cf = contour[f];
        if (cf.inHz > 40.f) hzList.push_back(cf.inHz);
        // Prefer interior frames away from onset/offset transients
        const float edgeMargin = std::min(float(f - islStartFrame), float(islEndFrame - 1 - f));
        const float interiorW = std::min(1.f, (edgeMargin + 1.f) / 4.f);
        const int64_t sampleC = std::clamp<int64_t>(int64_t(f) * hop, 0, totalFrames - 1);
        const int64_t s0 = std::max<int64_t>(0, sampleC - hop / 2);
        const int64_t s1 = std::min<int64_t>(totalFrames, sampleC + hop / 2);
        double sq = 0.0;
        for (int64_t s = s0; s < s1; ++s) sq += double(mono[s]) * double(mono[s]);
        const float rms = std::sqrt(float(sq / std::max<int64_t>(1, s1 - s0)));
        const float score = rms * (0.5f + 0.5f * cf.periodicity) * (0.4f + 0.6f * interiorW);
        if (score > bestAnchorScore) {
            bestAnchorScore = score;
            anchorFrame = f;
        }
    }
    if (hzList.empty()) return out;
    std::nth_element(hzList.begin(), hzList.begin() + hzList.size() / 2, hzList.end());
    const float medianHz = hzList[hzList.size() / 2];

    // Slice island with generous padding for zero-phase filtering and boundary marks
    const int pad = std::max(int(std::ceil(rate * 0.045)), int(std::ceil(double(rate) / std::max(45.f, medianHz) * 2.5)));
    const int64_t islStartSample = std::max<int64_t>(0, int64_t(islStartFrame) * hop);
    const int64_t islEndSample = std::min<int64_t>(totalFrames, int64_t(islEndFrame) * hop);
    const int64_t sliceStart = std::max<int64_t>(0, islStartSample - pad);
    const int64_t sliceEnd = std::min<int64_t>(totalFrames, islEndSample + pad);
    const int sliceLen = int(sliceEnd - sliceStart);
    if (sliceLen < 16) return out;

    // Zero-phase bandpass filter for clean single-peak-per-cycle GCI tracking
    std::vector<float> bp(sliceLen), tmp(sliceLen);
    const double lpFc = std::clamp(double(medianHz) * 2.6, 260.0,
                                   std::min(double(rate) * 0.35, std::max(950.0, double(medianHz) * 1.8)));
    studio_pitch::zeroPhaseFilter(mono + sliceStart, tmp.data(), sliceLen,
                                  studio_pitch::butterworth2Highpass(42.0, double(rate)));
    studio_pitch::zeroPhaseFilter(tmp.data(), bp.data(), sliceLen,
                                  studio_pitch::butterworth2Lowpass(lpFc, double(rate)));

    // Dominant glottal polarity lock across the entire island (never flips mid-vowel)
    const int innerLo = int(islStartSample - sliceStart);
    const int innerHi = int(islEndSample - sliceStart);
    double posSkew = 0.0, negSkew = 0.0;
    for (int i = innerLo; i < innerHi; ++i) {
        const double v = bp[i];
        if (v > 0.0) posSkew += v * v * v;
        else negSkew += (-v) * (-v) * (-v);
    }
    if (negSkew > posSkew) {
        for (float& v : bp) v = -v;
    }

    // Continuous local period helper in samples
    auto periodAt = [&](double globalSample) -> double {
        const double fPos = globalSample / double(hop);
        const int f0 = std::clamp(int(std::floor(fPos)), int(islStartFrame), int(islEndFrame) - 1);
        const int f1 = std::min(int(islEndFrame) - 1, f0 + 1);
        const float frac = float(std::clamp(fPos - double(f0), 0.0, 1.0));
        const float h0 = contour[f0].inHz > 40.f ? contour[f0].inHz : medianHz;
        const float h1 = contour[f1].inHz > 40.f ? contour[f1].inHz : h0;
        const float hz = std::exp(std::log(h0) * (1.f - frac) + std::log(h1) * frac);
        return std::clamp(double(rate) / double(hz), double(rate) / 1400.0, double(rate) / 42.0);
    };

    // Place anchor mark at the cleanest glottal peak near anchorFrame
    const double anchorGlobal = std::clamp(double(int64_t(anchorFrame) * hop),
                                           double(islStartSample), double(islEndSample - 1));
    const double anchorT = periodAt(anchorGlobal);
    const int aCenter = int(std::llround(anchorGlobal - double(sliceStart)));
    const int aLo = std::max(1, int(std::floor(aCenter - 0.55 * anchorT)));
    const int aHi = std::min(sliceLen - 2, int(std::ceil(aCenter + 0.55 * anchorT)));
    int bestA = std::clamp(aCenter, 1, sliceLen - 2);
    float bestVal = -1e30f;
    for (int i = aLo; i <= aHi; ++i) {
        if (bp[i] > bestVal) { bestVal = bp[i]; bestA = i; }
    }
    const double anchorLocal = parabolicPeak(bp.data(), bestA, sliceLen);

    // Bidirectional waveform-correlation + peak-prominence epoch tracker
    auto stepOne = [&](double curLocal, int dir, float& outCorr) -> double {
        const double curGlobal = double(sliceStart) + curLocal;
        const double T = periodAt(curGlobal);
        const double expected = curLocal + double(dir) * T;
        const int sLo = std::max(1, int(std::floor(curLocal + double(dir) * (dir > 0 ? 0.80 : 1.20) * T)));
        const int sHi = std::min(sliceLen - 2, int(std::ceil(curLocal + double(dir) * (dir > 0 ? 1.20 : 0.80) * T)));
        if (sLo > sHi) {
            outCorr = 0.f;
            return expected;
        }

        const int halfW = std::clamp(int(std::lround(0.45 * T)), 8, 360);
        const int refIdx = std::clamp(int(std::llround(curLocal)), 0, sliceLen - 1);

        // Find local positive peak amplitude in search window for normalization
        float maxY = 1e-9f;
        for (int c = sLo; c <= sHi; ++c) maxY = std::max(maxY, bp[c]);

        // Reference cycle energy
        const int refLo = std::max(-halfW, -refIdx);
        const int refHi = std::min(halfW, sliceLen - 1 - refIdx);
        double refE = 0.0;
        for (int d = refLo; d <= refHi; ++d) {
            const double v = bp[refIdx + d];
            refE += v * v;
        }
        const double invSqrtRefE = refE > 1e-18 ? (1.0 / std::sqrt(refE)) : 0.0;

        int bestCand = std::clamp(int(std::llround(expected)), sLo, sHi);
        double bestScore = -1e30;
        float bestCorr = 0.f;

        for (int cand = sLo; cand <= sHi; ++cand) {
            const int dLo = std::max(refLo, -cand);
            const int dHi = std::min(refHi, sliceLen - 1 - cand);
            double dot = 0.0, candE = 0.0;
            for (int d = dLo; d <= dHi; ++d) {
                const double a = bp[refIdx + d];
                const double b = bp[cand + d];
                dot += a * b;
                candE += b * b;
            }
            const double corr = (candE > 1e-18 && invSqrtRefE > 0.0)
                                ? std::clamp(dot * invSqrtRefE / std::sqrt(candE), -1.0, 1.0)
                                : 0.0;
            const double peakNorm = std::clamp(double(bp[cand]) / double(maxY), -1.0, 1.0);
            const double dev = (double(cand) - expected) / std::max(1.0, T);
            const double score = 0.65 * corr + 0.35 * peakNorm - 0.25 * dev * dev;
            if (score > bestScore) {
                bestScore = score;
                bestCand = cand;
                bestCorr = float(std::max(0.0, corr));
            }
        }
        outCorr = bestCorr;
        // Parabolic refinement on bp if bestCand is near a local peak of bp
        if (bestCand > 0 && bestCand + 1 < sliceLen &&
            bp[bestCand] >= bp[bestCand - 1] && bp[bestCand] >= bp[bestCand + 1]) {
            return parabolicPeak(bp.data(), bestCand, sliceLen);
        }
        return double(bestCand);
    };

    // Track backward from anchor to just before islStartSample
    std::vector<double> bwdPos;
    std::vector<float> bwdCorr;
    {
        double cur = anchorLocal;
        const double limitLo = std::max(0.0, double(islStartSample - sliceStart) - anchorT * 0.5);
        while (cur > limitLo) {
            float corr = 0.f;
            const double nxt = stepOne(cur, -1, corr);
            if (nxt >= cur - 4.0) break;
            cur = nxt;
            bwdPos.push_back(double(sliceStart) + cur);
            bwdCorr.push_back(corr);
            if (double(sliceStart) + cur <= double(islStartSample)) break;
        }
    }

    // Track forward from anchor to just past islEndSample
    std::vector<double> fwdPos;
    std::vector<float> fwdCorr;
    {
        double cur = anchorLocal;
        const double limitHi = std::min(double(sliceLen - 1), double(islEndSample - sliceStart) + anchorT * 0.5);
        while (cur < limitHi) {
            float corr = 0.f;
            const double nxt = stepOne(cur, +1, corr);
            if (nxt <= cur + 4.0) break;
            cur = nxt;
            fwdPos.push_back(double(sliceStart) + cur);
            fwdCorr.push_back(corr);
            if (double(sliceStart) + cur >= double(islEndSample)) break;
        }
    }

    // Assemble strictly increasing pitch marks & inter-cycle correlations
    out.pos.reserve(bwdPos.size() + 1 + fwdPos.size());
    out.cycleCorr.reserve(bwdPos.size() + 1 + fwdPos.size());
    for (size_t i = bwdPos.size(); i-- > 0;) {
        out.pos.push_back(bwdPos[i]);
        out.cycleCorr.push_back(i + 1 < bwdCorr.size() ? bwdCorr[i + 1] : bwdCorr[i]);
    }
    out.pos.push_back(double(sliceStart) + anchorLocal);
    out.cycleCorr.push_back(!bwdCorr.empty() ? bwdCorr[0] : 1.f);
    for (size_t i = 0; i < fwdPos.size(); ++i) {
        out.pos.push_back(fwdPos[i]);
        out.cycleCorr.push_back(fwdCorr[i]);
    }
    return out;
}

// Render full-take TD-PSOLA resynthesis across all voiced islands.
// `hfAirSplit`: when true (default on), splits off ultra-high breath/air above
// clamp(14*medianF0, 5000, 7500) Hz via zero-phase LR4 crossover so high breathiness
// never takes on metallic pitch coloration (disabled automatically when Formant Shift != 0).
inline bool render(const std::vector<float>& mono,
                   const std::vector<std::vector<float>>& inCh,
                   int rate, int hop,
                   const std::vector<studio_pitch::ContourFrame>& contour,
                   bool preserveFormants, float formantShiftSt, float mix,
                   std::vector<std::vector<float>>& outCh,
                   const std::function<bool()>& cancelled = {},
                   bool hfAirSplit = false) {
    const int channels = int(inCh.size());
    if (channels <= 0) return false;
    const int64_t totalFrames = int64_t(inCh[0].size());
    if (totalFrames <= 0 || contour.empty()) return false;

    // Start with an exact dry copy so all unvoiced consonants, breaths, and silence stay bit-exact
    outCh = inCh;
    if (mix <= 1e-5f) return true;

    const bool doFormantShift = std::abs(formantShiftSt) > 0.01f;
    const float formantMul = std::pow(2.f, formantShiftSt / 12.f);
    const size_t N = contour.size();

    auto shiftAt = [&](double globalSample) -> float {
        const double fPos = globalSample / double(hop);
        const int f0 = std::clamp(int(std::floor(fPos)), 0, int(N) - 1);
        const int f1 = std::min(int(N) - 1, f0 + 1);
        const float frac = float(std::clamp(fPos - double(f0), 0.0, 1.0));
        return contour[f0].shiftSt * (1.f - frac) + contour[f1].shiftSt * frac;
    };

    size_t idx = 0;
    while (idx < N) {
        if (cancelled && cancelled()) return false;
        if (!contour[idx].voiced) { ++idx; continue; }
        size_t islEnd = idx;
        float maxAbsShift = 0.f;
        std::vector<float> hzList;
        while (islEnd < N && contour[islEnd].voiced) {
            maxAbsShift = std::max(maxAbsShift, std::abs(contour[islEnd].shiftSt));
            if (contour[islEnd].inHz > 40.f) hzList.push_back(contour[islEnd].inHz);
            ++islEnd;
        }
        // Skip island completely if zero shift AND zero formant shift -> bit-exact passthrough!
        if (maxAbsShift < 1e-4f && !doFormantShift) {
            idx = islEnd;
            continue;
        }

        PitchMarks pm = extractIslandMarks(mono.data(), totalFrames, rate, hop, contour, idx, islEnd);
        if (pm.pos.size() < 3) {
            idx = islEnd;
            continue;
        }

        // Determine whether to run harmonic/air split on this island
        const float medianHz = hzList.empty() ? 200.f : [&]() {
            std::nth_element(hzList.begin(), hzList.begin() + hzList.size() / 2, hzList.end());
            return hzList[hzList.size() / 2];
        }();
        const bool useAirSplit = hfAirSplit && preserveFormants && !doFormantShift && rate >= 24000;

        // Island sample span covered by pitch marks
        const int64_t regStart = std::max<int64_t>(0, int64_t(std::floor(pm.pos.front())));
        const int64_t regEnd = std::min<int64_t>(totalFrames, int64_t(std::ceil(pm.pos.back())) + 1);
        const int64_t regLen = regEnd - regStart;
        if (regLen < 16) { idx = islEnd; continue; }

        // Optional zero-phase LR4 harmonic/air split on padded island slice
        const int splitPad = useAirSplit ? std::max(128, int(std::ceil(rate * 0.025))) : 0;
        const int64_t slStart = std::max<int64_t>(0, regStart - splitPad);
        const int64_t slEnd = std::min<int64_t>(totalFrames, regEnd + splitPad);
        const int64_t slLen = slEnd - slStart;
        std::vector<std::vector<float>> harmonicSrc(channels);
        std::vector<std::vector<float>> airResidual(channels);
        if (useAirSplit) {
            const double splitFc = std::clamp(double(medianHz) * 14.0, 5200.0,
                                              std::min(7500.0, double(rate) * 0.38));
            const auto lpfC = studio_pitch::butterworth2Lowpass(splitFc, double(rate));
            for (int c = 0; c < channels; ++c) {
                harmonicSrc[c].resize(slLen);
                studio_pitch::zeroPhaseFilter(inCh[c].data() + slStart, harmonicSrc[c].data(), slLen, lpfC);
                airResidual[c].resize(regLen);
                const int64_t off = regStart - slStart;
                for (int64_t n = 0; n < regLen; ++n) {
                    airResidual[c][n] = inCh[c][regStart + n] - harmonicSrc[c][off + n];
                }
            }
        }

        // Build phase-coherent synthesis pitch marks starting at exact pm.pos[0]
        const size_t M = pm.pos.size();
        std::vector<double> synPos;
        synPos.reserve(size_t(double(M) * 1.6) + 8);
        double tSyn = pm.pos[0];
        size_t anaCursor = 0;
        const double minStep = double(rate) / 1600.0;
        const double maxStep = double(rate) / 38.0;
        while (tSyn <= pm.pos.back() + 0.5) {
            synPos.push_back(tSyn);
            while (anaCursor + 2 < M && pm.pos[anaCursor + 1] <= tSyn) ++anaCursor;
            const double tAna = std::max(minStep, pm.pos[anaCursor + 1] - pm.pos[anaCursor]);
            const float st = shiftAt(tSyn);
            const double alpha = std::pow(2.0, double(st) / 12.0);
            const double tStep = std::clamp(tAna / alpha, minStep, maxStep);
            // Midpoint RK2 refinement when pitch shift changes rapidly (prevents step drift)
            const float stMid = shiftAt(tSyn + 0.5 * tStep);
            const double alphaMid = std::pow(2.0, double(stMid) / 12.0);
            const double tStepRefined = std::clamp(tAna / alphaMid, minStep, maxStep);
            tSyn += tStepRefined;
            if (synPos.size() > M * 4 + 32) break;  // safety bound
        }

        // Overlap-add Hann grains into island-local accumulators
        std::vector<std::vector<double>> acc(channels, std::vector<double>(regLen, 0.0));
        std::vector<double> winSum(regLen, 0.0);

        size_t k = 0;
        for (size_t j = 0; j < synPos.size(); ++j) {
            const double sPos = synPos[j];
            while (k + 2 < M && pm.pos[k + 1] <= sPos) ++k;
            const double spanA = std::max(1.0, pm.pos[k + 1] - pm.pos[k]);
            const double u = std::clamp((sPos - pm.pos[k]) / spanA, 0.0, 1.0);

            const float st = shiftAt(sPos);
            const double alpha = std::pow(2.0, double(st) / 12.0);
            const double beta = std::clamp(preserveFormants ? double(formantMul) : (alpha * double(formantMul)),
                                           0.5, 2.0);

            // Use phase-aligned dual-grain morphing on steady vowels (cycleCorr > 0.68)
            // to eliminate down-shift grain-repeat buzz; single grain on rapid transitions.
            const bool dual = (k + 1 < M) && (pm.cycleCorr[k + 1] > 0.68f) && (u > 0.02 && u < 0.98);

            auto addGrain = [&](size_t aIdx, double weight) {
                const double mA = pm.pos[aIdx];
                const double lAna = (aIdx > 0) ? (mA - pm.pos[aIdx - 1]) : (pm.pos[aIdx + 1] - mA);
                const double rAna = (aIdx + 1 < M) ? (pm.pos[aIdx + 1] - mA) : (mA - pm.pos[aIdx - 1]);
                // Zero-echo support: never read past neighboring GCI marks (mA - lAna, mA + rAna)
                const double lWin = std::max(4.0, lAna / beta);
                const double rWin = std::max(4.0, rAna / beta);
                const int64_t nLo = std::max<int64_t>(regStart, int64_t(std::ceil(sPos - lWin)));
                const int64_t nHi = std::min<int64_t>(regEnd - 1, int64_t(std::floor(sPos + rWin)));
                if (nLo > nHi) return;

                const double invL = 3.14159265358979323846 / lWin;
                const double invR = 3.14159265358979323846 / rWin;

                for (int64_t n = nLo; n <= nHi; ++n) {
                    const double d = double(n) - sPos;
                    const double w = weight * 0.5 * (1.0 + std::cos(d < 0.0 ? (d * invL) : (d * invR)));
                    if (w <= 1e-9) continue;
                    const double srcGlobal = mA + d * beta;
                    const int64_t loc = n - regStart;
                    winSum[loc] += w;
                    for (int c = 0; c < channels; ++c) {
                        const float sample = useAirSplit
                                             ? readCubic(harmonicSrc[c].data(), slLen, srcGlobal - double(slStart))
                                             : readCubic(inCh[c].data(), totalFrames, srcGlobal);
                        acc[c][loc] += w * double(sample);
                    }
                }
            };

            if (dual) {
                addGrain(k, 1.0 - u);
                addGrain(k + 1, u);
            } else {
                const size_t nearest = (u < 0.5 || k + 1 >= M) ? k : (k + 1);
                addGrain(nearest, 1.0);
            }
        }

        // Normalize OLA output cleanly + phase-coherent boundary crossfades strictly inside
        // the voiced island [islStartSample, islEndSample) so adjacent consonants stay bit-exact!
        const int64_t islStartSample = std::max<int64_t>(0, int64_t(idx) * hop);
        const int64_t islEndSample = std::min<int64_t>(totalFrames, int64_t(islEnd) * hop);
        const int64_t writeStart = std::max(regStart, islStartSample);
        const int64_t writeEnd = std::min(regEnd, islEndSample);
        const int64_t writeLen = writeEnd - writeStart;
        if (writeLen < 8) { idx = islEnd; continue; }

        const int64_t fadeIn = std::clamp<int64_t>(int64_t(std::lround(rate * 0.008)), 16, std::max<int64_t>(16, writeLen / 4));
        const int64_t fadeOut = std::clamp<int64_t>(int64_t(std::lround(rate * 0.010)), 16, std::max<int64_t>(16, writeLen / 4));

        // Check whether island touches file boundaries (avoid dry fade-in/out on continuous test signals)
        const bool touchStart = (idx == 0);
        const bool touchEnd = (islEnd >= N);

        for (int64_t gIdx = writeStart; gIdx < writeEnd; ++gIdx) {
            const int64_t n = gIdx - regStart;
            const int64_t wn = gIdx - writeStart;
            const double ws = winSum[n];
            // Safe denominator: exact normalization for ws >= 0.65 (all shifts >= -6 st & all up-shifts),
            // smooth decay without noise amplification on extreme down-shifts.
            const double invW = ws > 1e-6 ? (1.0 / std::max(0.65, ws)) : 0.0;

            float edge = 1.f;
            if (!touchStart && wn < fadeIn) {
                const float u = float(wn) / float(fadeIn);
                edge = std::min(edge, 0.5f * (1.f - std::cos(studio_pitch::kPi * u)));
            }
            if (!touchEnd && (writeLen - 1 - wn) < fadeOut) {
                const float u = float(writeLen - 1 - wn) / float(fadeOut);
                edge = std::min(edge, 0.5f * (1.f - std::cos(studio_pitch::kPi * u)));
            }
            const float blend = edge * mix;
            for (int c = 0; c < channels; ++c) {
                const float dry = inCh[c][gIdx];
                float wet = float(acc[c][n] * invW);
                if (useAirSplit) wet += airResidual[c][n];
                if (!std::isfinite(wet)) return false;
                outCh[c][gIdx] = dry + blend * (wet - dry);
            }
        }

        idx = islEnd;
    }
    return true;
}

}  // namespace studio_psola
