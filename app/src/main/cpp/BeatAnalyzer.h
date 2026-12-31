#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <functional>
#include <numeric>
#include <string>
#include <vector>

#include "WavFile.h"

// Local, offline, chunked musical beat analysis (Key + BPM).
// Runs strictly off UI and real-time audio threads, reads audio incrementally
// via WavReader in bounded memory, supports cancellation, and never relies on
// filenames, metadata, or network services.
namespace beat {

constexpr int kResultFloats = 12;

// Bitmask flags in out[11]:
constexpr int kFlagSilent        = 1 << 0;
constexpr int kFlagKeyUncertain  = 1 << 1;
constexpr int kFlagBpmUncertain  = 1 << 2;
constexpr int kFlagHalfDoubleAmb = 1 << 3;
constexpr int kFlagTempoUnstable = 1 << 4;

// Minimal in-place iterative radix-2 complex FFT (power-of-two N).
inline void fftRadix2(std::vector<float>& re, std::vector<float>& im) {
    const size_t n = re.size();
    for (size_t i = 1, j = 0; i < n; ++i) {
        size_t bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }
    constexpr double kTwoPi = 6.28318530717958647692;
    for (size_t len = 2; len <= n; len <<= 1) {
        const double ang = -kTwoPi / static_cast<double>(len);
        const float wLenRe = static_cast<float>(std::cos(ang));
        const float wLenIm = static_cast<float>(std::sin(ang));
        const size_t half = len >> 1;
        for (size_t i = 0; i < n; i += len) {
            float wRe = 1.0f, wIm = 0.0f;
            for (size_t j = 0; j < half; ++j) {
                const float uRe = re[i + j];
                const float uIm = im[i + j];
                const float vRe = re[i + j + half] * wRe - im[i + j + half] * wIm;
                const float vIm = re[i + j + half] * wIm + im[i + j + half] * wRe;
                re[i + j] = uRe + vRe;
                im[i + j] = uIm + vIm;
                re[i + j + half] = uRe - vRe;
                im[i + j + half] = uIm - vIm;
                const float nextRe = wRe * wLenRe - wIm * wLenIm;
                wIm = wRe * wLenIm + wIm * wLenRe;
                wRe = nextRe;
            }
        }
    }
}

struct KeyEstimate {
    int tonic = -1;       // 0..11 (C..B)
    int scale = 0;        // 1 = Major, 2 = Natural minor, 0 = uncertain
    float confidence = 0.0f;
    int altTonic = -1;
    int altScale = 0;
    float tuningCents = 0.0f;
    bool uncertain = true;
};

struct BpmEstimate {
    float bpm = 0.0f;
    float confidence = 0.0f;
    float halfBpm = 0.0f;
    float doubleBpm = 0.0f;
    bool uncertain = true;
    bool halfDoubleAmb = false;
    bool unstable = false;
};

// Sha'ath / Temperley balanced major & natural-minor pitch-class profiles.
inline KeyEstimate scoreChroma36(const std::array<double, 36>& chroma36,
                                 const std::vector<std::array<double, 12>>& sectionChromas,
                                 double meanFlatness,
                                 int tonalFrames,
                                 const std::array<double, 12>* bassChroma = nullptr) {
    KeyEstimate est;
    if (tonalFrames < 12) return est;

    // 1) Estimate global tuning offset from the 3 sub-semitone bins per pitch class.
    double subEnergy[3] = {0.0, 0.0, 0.0};
    for (int pc = 0; pc < 12; ++pc) {
        subEnergy[0] += chroma36[pc * 3 + 0];  // -33 ct
        subEnergy[1] += chroma36[pc * 3 + 1];  //   0 ct
        subEnergy[2] += chroma36[pc * 3 + 2];  // +33 ct
    }
    const double totalSub = subEnergy[0] + subEnergy[1] + subEnergy[2];
    if (totalSub <= 1e-12) return est;

    // Circular mean over 3 sub-bins (-1/3, 0, +1/3 semitone).
    constexpr double kTwoPi = 6.28318530717958647692;
    const double cx = subEnergy[1] + (subEnergy[0] + subEnergy[2]) * (-0.5);
    const double cy = (subEnergy[2] - subEnergy[0]) * 0.8660254037844386;
    const double phase = std::atan2(cy, cx);  // -pi..pi maps to -50..+50 cents
    est.tuningCents = static_cast<float>(std::clamp(phase / kTwoPi * 100.0, -50.0, 50.0));

    // Fold 36 bins continuously centered on the circular tuning offset so detuned tracks stay aligned.
    const double centerShift = 1.0 + (static_cast<double>(est.tuningCents) / 100.0) * 3.0;
    auto sample36 = [&](double pos) {
        double p = std::fmod(pos, 36.0);
        if (p < 0.0) p += 36.0;
        const int i0 = static_cast<int>(std::floor(p)) % 36;
        const int i1 = (i0 + 1) % 36;
        const double frac = p - std::floor(p);
        return chroma36[i0] * (1.0 - frac) + chroma36[i1] * frac;
    };
    std::array<double, 12> chroma{};
    for (int pc = 0; pc < 12; ++pc) {
        const double cPos = static_cast<double>(pc * 3) + centerShift;
        chroma[pc] = 0.65 * sample36(cPos) + 0.175 * sample36(cPos - 1.0) + 0.175 * sample36(cPos + 1.0);
    }

    // Check chroma contrast and harmonic richness so drums-only / single-drum-body
    // resonances and broadband noise are flagged uncertain rather than guessed.
    double sum = 0.0, maxVal = 0.0, minVal = 1e30;
    for (double v : chroma) {
        sum += v;
        maxVal = std::max(maxVal, v);
        minVal = std::min(minVal, v);
    }
    if (sum <= 1e-12) return est;
    int richClasses = 0;
    for (double v : chroma) {
        if (v >= maxVal * 0.22) richClasses++;
    }
    const double topShare = maxVal / sum;
    const double mean = sum / 12.0;
    double var = 0.0;
    for (double v : chroma) {
        const double d = v - mean;
        var += d * d;
    }
    const double cv = std::sqrt(var / 12.0) / std::max(mean, 1e-12);
    const double contrast = (maxVal - minVal) / std::max(maxVal, 1e-12);
    if (cv < 0.20 || contrast < 0.35 || meanFlatness > 0.55 || richClasses < 3 || topShare > 0.48) {
        est.uncertain = true;
        est.confidence = static_cast<float>(std::clamp(cv * 0.35, 0.0, 0.24));
        return est;
    }

    // Temperley major and modified natural-minor profiles (C = index 0).
    static constexpr double kMaj[12] = {
        5.0, 2.0, 3.5, 2.0, 4.5, 4.0, 2.0, 4.5, 2.0, 3.5, 1.5, 4.0
    };
    static constexpr double kMin[12] = {
        5.0, 2.0, 3.5, 4.5, 2.0, 4.0, 2.0, 4.5, 3.5, 2.0, 3.0, 2.5
    };

    auto corr = [](const std::array<double, 12>& x, const double* prof, int shift) {
        double mx = 0.0, mp = 0.0;
        for (int i = 0; i < 12; ++i) {
            mx += x[i];
            mp += prof[i];
        }
        mx /= 12.0;
        mp /= 12.0;
        double num = 0.0, dx2 = 0.0, dp2 = 0.0;
        for (int i = 0; i < 12; ++i) {
            const double a = x[(i + shift) % 12] - mx;
            const double b = prof[i] - mp;
            num += a * b;
            dx2 += a * a;
            dp2 += b * b;
        }
        const double den = std::sqrt(dx2 * dp2);
        return den > 1e-12 ? (num / den) : -1.0;
    };

    // Normalized bass-register chroma (65..280 Hz) helps disambiguate relative major/minor roots.
    double bassMean = 0.0, bassMax = 0.0;
    if (bassChroma) {
        for (double v : *bassChroma) {
            bassMean += v;
            bassMax = std::max(bassMax, v);
        }
        bassMean /= 12.0;
    }

    struct Cand {
        int tonic;
        int scale;  // 1 = Maj, 2 = Min
        double score;
    };
    std::vector<Cand> cands;
    cands.reserve(24);
    for (int t = 0; t < 12; ++t) {
        const double chromaRoot = (chroma[t] - mean) / std::max(maxVal - mean, 1e-9);
        const double bassRoot = (bassChroma && bassMax > bassMean + 1e-9)
                ? ((*bassChroma)[t] - bassMean) / (bassMax - bassMean)
                : chromaRoot;
        // Tonic root + bass register weighting separates relative major/minor cleanly.
        const double rootBonus = 0.055 * chromaRoot + 0.045 * bassRoot;
        cands.push_back({t, 1, corr(chroma, kMaj, t) + rootBonus});
        cands.push_back({t, 2, corr(chroma, kMin, t) + rootBonus});
    }
    std::sort(cands.begin(), cands.end(), [](const Cand& a, const Cand& b) {
        return a.score > b.score;
    });

    const Cand best = cands[0];
    const Cand second = cands[1];

    // Check section agreement across active chunks.
    int agreeCount = 0;
    int validSections = 0;
    for (const auto& sc : sectionChromas) {
        double sSum = 0.0;
        for (double v : sc) sSum += v;
        if (sSum <= 1e-9) continue;
        validSections++;
        double bestS = -2.0;
        int bT = -1, bM = 0;
        for (int t = 0; t < 12; ++t) {
            const double s1 = corr(sc, kMaj, t);
            if (s1 > bestS) { bestS = s1; bT = t; bM = 1; }
            const double s2 = corr(sc, kMin, t);
            if (s2 > bestS) { bestS = s2; bT = t; bM = 2; }
        }
        const bool exactMatch = (bT == best.tonic && bM == best.scale);
        const bool relMatch = (best.scale == 1 && bM == 2 && bT == (best.tonic + 9) % 12) ||
                              (best.scale == 2 && bM == 1 && bT == (best.tonic + 3) % 12);
        if (exactMatch || relMatch) agreeCount++;
    }
    const double sectionAgree = validSections > 0
            ? static_cast<double>(agreeCount) / static_cast<double>(validSections)
            : 1.0;

    // Find best non-relative competitor for confidence margin.
    double bestNonRel = second.score;
    for (size_t i = 1; i < cands.size(); ++i) {
        const bool isRel =
                (best.scale == 1 && cands[i].scale == 2 && cands[i].tonic == (best.tonic + 9) % 12) ||
                (best.scale == 2 && cands[i].scale == 1 && cands[i].tonic == (best.tonic + 3) % 12);
        if (!isRel) {
            bestNonRel = cands[i].score;
            break;
        }
    }

    const double margin = std::max(0.0, best.score - bestNonRel);
    const double scoreNorm = std::clamp((best.score - 0.30) / 0.55, 0.0, 1.0);
    const double marginNorm = std::clamp(margin / 0.22, 0.0, 1.0);
    const double tonalNorm = std::clamp((cv - 0.20) / 0.55, 0.0, 1.0);
    const double conf = std::clamp(
            0.48 * scoreNorm + 0.24 * marginNorm + 0.16 * tonalNorm + 0.12 * sectionAgree,
            0.0, 0.99);

    est.tonic = best.tonic;
    est.scale = best.scale;
    est.confidence = static_cast<float>(conf);
    est.uncertain = (best.score < 0.42 || conf < 0.35);

    // Prioritize relative major/minor alternative if close, otherwise expose runner-up.
    if (!est.uncertain) {
        const int relTonic = (best.scale == 1) ? (best.tonic + 9) % 12 : (best.tonic + 3) % 12;
        const int relScale = (best.scale == 1) ? 2 : 1;
        bool foundRel = false;
        for (const auto& c : cands) {
            if (c.tonic == relTonic && c.scale == relScale && (best.score - c.score) < 0.20) {
                est.altTonic = c.tonic;
                est.altScale = c.scale;
                foundRel = true;
                break;
            }
        }
        if (!foundRel && (best.score - second.score) < 0.16) {
            est.altTonic = second.tonic;
            est.altScale = second.scale;
        }
    }
    return est;
}

inline double pulseAlignmentScore(const std::vector<float>& onset, int start, int len, double period) {
    if (period < 4.0 || len < static_cast<int>(period * 2.5)) return 0.0;
    const int pInt = std::max(1, static_cast<int>(std::llround(period)));
    double bestPhase = 0.0;
    double meanPhase = 0.0;
    const int stride = std::max(1, pInt / 24);
    int phaseCount = 0;
    for (int ph = 0; ph < pInt; ph += stride) {
        double sum = 0.0;
        int hits = 0;
        for (double pos = start + ph; pos < start + len - 1; pos += period) {
            const int idx = static_cast<int>(pos);
            // Small ±1 frame window accounts for natural human timing / quantization jitter.
            float peak = onset[idx];
            if (idx > start) peak = std::max(peak, 0.7f * onset[idx - 1]);
            if (idx + 1 < start + len) peak = std::max(peak, 0.7f * onset[idx + 1]);
            sum += peak;
            hits++;
        }
        if (hits > 0) {
            const double val = sum / static_cast<double>(hits);
            bestPhase = std::max(bestPhase, val);
            meanPhase += val;
            phaseCount++;
        }
    }
    if (phaseCount == 0) return 0.0;
    meanPhase /= static_cast<double>(phaseCount);
    return std::max(0.0, bestPhase - 0.65 * meanPhase);
}

inline double estimateSectionBpm(const std::vector<float>& onset,
                                 int start, int len, double frameRate,
                                 double& outStrength,
                                 double& outHalfScore,
                                 double& outDoubleScore) {
    outStrength = 0.0;
    outHalfScore = 0.0;
    outDoubleScore = 0.0;
    if (len < static_cast<int>(frameRate * 2.0)) return 0.0;

    // Mean-removed, normalized onset slice.
    double mean = 0.0;
    for (int i = 0; i < len; ++i) mean += onset[start + i];
    mean /= static_cast<double>(len);
    double energy = 0.0;
    for (int i = 0; i < len; ++i) {
        const double d = std::max(0.0, static_cast<double>(onset[start + i]) - 0.5 * mean);
        energy += d * d;
    }
    if (energy < 1e-6) return 0.0;

    const int minLag = std::max(4, static_cast<int>(std::floor(frameRate * 60.0 / 210.0)));
    const int maxLag = std::min(len / 2 - 1, static_cast<int>(std::ceil(frameRate * 60.0 / 50.0)));
    if (maxLag <= minLag + 2) return 0.0;

    std::vector<double> acf(maxLag + 2, 0.0);
    for (int lag = minLag; lag <= maxLag; ++lag) {
        double sum = 0.0;
        const int count = len - lag;
        for (int i = 0; i < count; ++i) {
            sum += onset[start + i] * onset[start + i + lag];
        }
        acf[lag] = sum / static_cast<double>(count);
    }

    double acfMax = 0.0;
    for (int lag = minLag; lag <= maxLag; ++lag) acfMax = std::max(acfMax, acf[lag]);
    if (acfMax <= 1e-9) return 0.0;
    for (int lag = minLag; lag <= maxLag; ++lag) acf[lag] /= acfMax;

    // Comb-score each candidate BPM in 0.5 BPM grid, then refine locally.
    auto combAt = [&](double bpm) -> double {
        const double period = frameRate * 60.0 / bpm;
        auto sampleAcf = [&](double p) -> double {
            if (p < minLag || p > maxLag) return 0.0;
            const int i0 = static_cast<int>(std::floor(p));
            const double frac = p - i0;
            return acf[i0] * (1.0 - frac) + acf[i0 + 1] * frac;
        };
        const double s1 = sampleAcf(period);
        const double s2 = sampleAcf(period * 2.0);
        const double s3 = sampleAcf(period * 3.0);
        const double sHalf = sampleAcf(period * 0.5);
        // Musical tempo octave prior centered at 112 BPM (favors 70..155 BPM quarter-note
        // pulse over 175+ BPM eighth-note hi-hat subdivisions while keeping 160-170 BPM accessible).
        const double logDist = std::log2(bpm / 112.0);
        const double prior = std::exp(-0.5 * (logDist / 0.45) * (logDist / 0.45));
        const double comb = 0.50 * s1 + 0.28 * s2 + 0.12 * sHalf + 0.10 * s3;
        return comb * (0.62 + 0.38 * prior);
    };

    double bestBpm = 0.0;
    double bestComb = -1.0;
    for (double bpm = 58.0; bpm <= 196.0; bpm += 0.5) {
        const double sc = combAt(bpm);
        if (sc > bestComb) {
            bestComb = sc;
            bestBpm = bpm;
        }
    }
    if (bestBpm <= 0.0) return 0.0;

    // Fine 0.05 BPM refinement using beat-phase alignment + comb around peak.
    double refinedBpm = bestBpm;
    double refinedScore = -1.0;
    for (double bpm = std::max(55.0, bestBpm - 1.5); bpm <= std::min(200.0, bestBpm + 1.5); bpm += 0.05) {
        const double period = frameRate * 60.0 / bpm;
        const double align = pulseAlignmentScore(onset, start, len, period);
        const double sc = combAt(bpm) * (0.65 + 0.35 * align);
        if (sc > refinedScore) {
            refinedScore = sc;
            refinedBpm = bpm;
        }
    }

    // Check exact half and double tempos with the same 0.65 comb / 0.35 pulse formula as main.
    const double pMain = frameRate * 60.0 / refinedBpm;
    const double alignMain = pulseAlignmentScore(onset, start, len, pMain);
    outStrength = std::clamp(combAt(refinedBpm) * 0.65 + alignMain * 0.35, 0.0, 1.0);
    if (refinedBpm * 0.5 >= 50.0) {
        outHalfScore = combAt(refinedBpm * 0.5) * 0.65 +
                       pulseAlignmentScore(onset, start, len, pMain * 2.0) * 0.35;
    }
    if (refinedBpm * 2.0 <= 210.0) {
        outDoubleScore = combAt(refinedBpm * 2.0) * 0.65 +
                         pulseAlignmentScore(onset, start, len, pMain * 0.5) * 0.35;
    }
    return refinedBpm;
}

inline BpmEstimate estimateBpm(const std::vector<float>& onset,
                               const std::vector<float>& frameRms,
                               double frameRate) {
    BpmEstimate est;
    const int n = static_cast<int>(onset.size());
    if (n < static_cast<int>(frameRate * 2.0)) return est;

    // Locate active span (automatically skip quiet intros / trailing silence).
    float maxRms = 0.0f;
    for (float r : frameRms) maxRms = std::max(maxRms, r);
    if (maxRms < 1.5e-3f) return est;

    const float activeThresh = maxRms * 0.14f;
    int firstActive = 0;
    while (firstActive < n && frameRms[firstActive] < activeThresh) firstActive++;
    int lastActive = n - 1;
    while (lastActive > firstActive && frameRms[lastActive] < activeThresh) lastActive--;
    const int activeLen = lastActive - firstActive + 1;
    if (activeLen < static_cast<int>(frameRate * 2.0)) return est;

    // Remove local baseline so sustained chords/distorted guitars don't drown out attacks.
    std::vector<float> cleanOnset(n, 0.0f);
    const int win = std::max(4, static_cast<int>(frameRate * 0.16));
    double maxOnset = 0.0;
    for (int i = firstActive; i <= lastActive; ++i) {
        const int a = std::max(firstActive, i - win);
        const int b = std::min(lastActive, i + win);
        double loc = 0.0;
        for (int j = a; j <= b; ++j) loc += onset[j];
        loc /= static_cast<double>(b - a + 1);
        const float v = std::max(0.0f, onset[i] - static_cast<float>(loc));
        cleanOnset[i] = v;
        maxOnset = std::max(maxOnset, static_cast<double>(v));
    }
    if (maxOnset <= 1e-6) return est;
    for (int i = firstActive; i <= lastActive; ++i) {
        cleanOnset[i] = static_cast<float>(cleanOnset[i] / maxOnset);
    }

    // Global estimate over active span (capped to 90 s middle if very long).
    const int maxSpan = static_cast<int>(frameRate * 90.0);
    const int spanStart = activeLen > maxSpan ? firstActive + (activeLen - maxSpan) / 2 : firstActive;
    const int spanLen = std::min(activeLen, maxSpan);

    double mainStrength = 0.0, halfScore = 0.0, doubleScore = 0.0;
    double globalBpm = estimateSectionBpm(cleanOnset, spanStart, spanLen, frameRate,
                                          mainStrength, halfScore, doubleScore);

    // Multi-region analysis across up to 5 overlapping windows handles long ambient intros,
    // breakdown bridges, and dense distorted guitar tracks cleanly.
    double agreeRatio = 1.0;
    if (activeLen >= static_cast<int>(frameRate * 10.0)) {
        const int numSec = activeLen >= static_cast<int>(frameRate * 20.0) ? 5 : 3;
        const int secLen = std::max(static_cast<int>(frameRate * 6.0), activeLen / (numSec == 5 ? 3 : 2));
        struct SecRes { double bpm, strength, hs, ds; };
        std::vector<SecRes> secs;
        secs.reserve(numSec);
        for (int s = 0; s < numSec; ++s) {
            const int sStart = firstActive + (s * std::max(0, activeLen - secLen)) / std::max(1, numSec - 1);
            const int sLen = std::min(secLen, lastActive - sStart + 1);
            double st = 0.0, hs = 0.0, ds = 0.0;
            const double sb = estimateSectionBpm(cleanOnset, sStart, sLen, frameRate, st, hs, ds);
            if (sb > 0.0 && st >= 0.14) secs.push_back({sb, st, hs, ds});
        }
        // If global span was diluted by a long quiet/arhythmic intro, adopt the strongest
        // rhythmic region consensus when multiple sections agree tightly with higher strength.
        if (secs.size() >= 2) {
            int bestIdx = -1;
            double bestClusterScore = -1.0;
            for (size_t i = 0; i < secs.size(); ++i) {
                double clusterW = 0.0;
                for (size_t j = 0; j < secs.size(); ++j) {
                    const double r = secs[j].bpm / secs[i].bpm;
                    if (std::abs(r - 1.0) < 0.03) clusterW += secs[j].strength;
                }
                if (clusterW > bestClusterScore) {
                    bestClusterScore = clusterW;
                    bestIdx = static_cast<int>(i);
                }
            }
            if (bestIdx >= 0 && (globalBpm <= 0.0 || secs[bestIdx].strength > mainStrength * 1.18)) {
                const double rGlob = globalBpm > 0.0 ? secs[bestIdx].bpm / globalBpm : 0.0;
                if (std::abs(rGlob - 1.0) >= 0.03) {
                    globalBpm = secs[bestIdx].bpm;
                    mainStrength = secs[bestIdx].strength;
                    halfScore = secs[bestIdx].hs;
                    doubleScore = secs[bestIdx].ds;
                }
            }
            int agree = 0;
            for (const auto& sc : secs) {
                const double r = sc.bpm / globalBpm;
                const bool close = std::abs(r - 1.0) < 0.035 ||
                                   std::abs(r - 2.0) < 0.07 ||
                                   std::abs(r - 0.5) < 0.025;
                if (close) agree++;
            }
            agreeRatio = static_cast<double>(agree) / static_cast<double>(secs.size());
            if (agreeRatio < 0.55) est.unstable = true;
        }
    }

    if (globalBpm <= 0.0 || mainStrength < 0.16) {
        est.uncertain = true;
        est.confidence = static_cast<float>(std::clamp(mainStrength, 0.0, 0.25));
        return est;
    }

    const double mainScore = mainStrength;
    const double altBest = std::max(halfScore, doubleScore);
    est.halfDoubleAmb = (altBest >= mainScore * 0.70);

    double conf = std::clamp(mainStrength * 1.15 * (0.45 + 0.55 * agreeRatio), 0.0, 0.99);
    if (est.unstable) conf *= 0.65;

    est.bpm = static_cast<float>(globalBpm);
    est.confidence = static_cast<float>(conf);
    est.halfBpm = (globalBpm * 0.5 >= 45.0) ? static_cast<float>(globalBpm * 0.5) : 0.0f;
    est.doubleBpm = (globalBpm * 2.0 <= 220.0) ? static_cast<float>(globalBpm * 2.0) : 0.0f;
    est.uncertain = (conf < 0.30);
    return est;
}

/**
 * Analyzes [path] over [startFrame, startFrame + frameCount) (frameCount <= 0 means
 * full file). Fills [out] with kResultFloats values. Returns false only on open/read
 * failure or cancellation.
 */
inline bool analyze(const std::string& path,
                    int64_t startFrame,
                    int64_t frameCount,
                    std::array<float, kResultFloats>& out,
                    const std::function<bool()>& stop) {
    out.fill(0.0f);
    WavReader reader;
    std::string err;
    if (!reader.open(path, err) || reader.frames() <= 0 || reader.sampleRate() <= 0) {
        return false;
    }
    const int sr = reader.sampleRate();
    const int ch = std::max(1, reader.channels());
    const int64_t totalFrames = reader.frames();
    const int64_t begin = std::clamp<int64_t>(startFrame, 0, totalFrames);
    const int64_t maxSpan = std::min<int64_t>(totalFrames - begin, static_cast<int64_t>(sr) * 240);
    const int64_t len = (frameCount > 0) ? std::min<int64_t>(frameCount, maxSpan) : maxSpan;
    if (len < sr / 2) {
        out[0] = 1.0f;
        out[1] = -1.0f;
        out[11] = static_cast<float>(kFlagSilent | kFlagKeyUncertain | kFlagBpmUncertain);
        return true;
    }

    constexpr int kFftSize = 4096;
    constexpr int kHalfFft = kFftSize / 2;
    // ~10.67 ms hop at 48 kHz (scaled for other sample rates)
    const int hop = std::max(128, (sr + 46) / 93);
    const double frameRate = static_cast<double>(sr) / static_cast<double>(hop);

    // Precompute Hann window.
    std::vector<float> hann(kFftSize);
    constexpr double kTwoPi = 6.28318530717958647692;
    for (int i = 0; i < kFftSize; ++i) {
        hann[i] = static_cast<float>(0.5 - 0.5 * std::cos(kTwoPi * i / (kFftSize - 1)));
    }
    const double binHz = static_cast<double>(sr) / static_cast<double>(kFftSize);
    const int chromaLoBin = std::max(2, static_cast<int>(std::floor(65.0 / binHz)));
    const int chromaHiBin = std::min(kHalfFft - 2, static_cast<int>(std::ceil(2400.0 / binHz)));

    // Frequency band boundaries for multi-band onset strength.
    const int bLowEnd = std::clamp(static_cast<int>(180.0 / binHz), 2, kHalfFft - 1);
    const int bMidEnd = std::clamp(static_cast<int>(2500.0 / binHz), bLowEnd + 1, kHalfFft - 1);
    const int bHighEnd = std::clamp(static_cast<int>(8000.0 / binHz), bMidEnd + 1, kHalfFft - 1);

    // Bounded streaming buffers.
    std::vector<float> readInterleaved(static_cast<size_t>(4096) * ch);
    std::vector<float> ring(kFftSize, 0.0f);
    std::vector<float> re(kFftSize, 0.0f);
    std::vector<float> im(kFftSize, 0.0f);
    std::vector<float> magBuf(kHalfFft, 0.0f);
    std::vector<float> prevLogMag(kHalfFft, 0.0f);

    const int estHops = static_cast<int>(len / hop) + 4;
    std::vector<float> onset;
    std::vector<float> frameRms;
    onset.reserve(estHops);
    frameRms.reserve(estHops);

    std::array<double, 36> chroma36{};
    std::array<double, 12> bassChroma{};
    constexpr int kSections = 3;
    std::vector<std::array<double, 12>> secChromas(kSections);
    for (auto& sc : secChromas) sc.fill(0.0);

    double flatnessSum = 0.0;
    int tonalFrames = 0;
    int activeFrames = 0;
    float peakAbs = 0.0f;

    int ringFilled = 0;
    int sinceHop = 0;
    int hopCount = 0;
    int64_t pos = 0;
    int chunkCounter = 0;

    while (pos < len) {
        if ((chunkCounter++ & 7) == 0 && stop()) return false;
        const int want = static_cast<int>(std::min<int64_t>(4096, len - pos));
        const int got = reader.readFrames(begin + pos, want, readInterleaved.data(), ch);
        if (got <= 0) break;

        for (int i = 0; i < got; ++i) {
            float mono = 0.0f;
            for (int c = 0; c < ch; ++c) mono += readInterleaved[i * ch + c];
            mono /= static_cast<float>(ch);
            peakAbs = std::max(peakAbs, std::fabs(mono));

            if (ringFilled < kFftSize) {
                ring[ringFilled++] = mono;
            } else {
                ring[static_cast<size_t>((pos + i) % kFftSize)] = mono;
            }
            sinceHop++;

            if (sinceHop >= hop && ringFilled >= kFftSize) {
                sinceHop -= hop;
                const int64_t curEnd = pos + i + 1;
                const size_t startIdx = static_cast<size_t>(curEnd % kFftSize);

                double rmsAcc = 0.0;
                for (int k = 0; k < kFftSize; ++k) {
                    const float s = ring[(startIdx + k) % kFftSize];
                    re[k] = s * hann[k];
                    im[k] = 0.0f;
                    if (k >= kFftSize - hop) rmsAcc += static_cast<double>(s) * s;
                }
                const float rms = static_cast<float>(std::sqrt(rmsAcc / static_cast<double>(hop)));
                frameRms.push_back(rms);

                fftRadix2(re, im);

                // Multi-band log-compressed spectral flux for BPM onset envelope (cuts through dense guitars).
                double fluxLow = 0.0, fluxMid = 0.0, fluxHigh = 0.0;
                const bool isActive = rms > 2.0e-3f;
                const bool doChroma = isActive && ((hopCount % 4) == 0);
                const int secIdx = std::clamp(
                        static_cast<int>((curEnd * kSections) / std::max<int64_t>(1, len)),
                        0, kSections - 1);

                for (int k = 1; k < bHighEnd; ++k) {
                    const float mag = std::sqrt(re[k] * re[k] + im[k] * im[k]);
                    magBuf[k] = mag;
                    const float lm = std::log1pf(18.0f * mag);
                    const float diff = std::max(0.0f, lm - prevLogMag[k]);
                    prevLogMag[k] = lm;
                    if (k < bLowEnd) fluxLow += diff;
                    else if (k < bMidEnd) fluxMid += diff;
                    else fluxHigh += diff;
                }
                const float flux = static_cast<float>(
                        1.45 * (fluxLow / std::max(1, bLowEnd - 1)) +
                        1.05 * (fluxMid / std::max(1, bMidEnd - bLowEnd)) +
                        0.45 * (fluxHigh / std::max(1, bHighEnd - bMidEnd)));
                onset.push_back(flux);

                if (isActive) activeFrames++;
                if (doChroma) {
                    double logGeo = 0.0, arith = 0.0;
                    int flatBins = 0;
                    for (int k = chromaLoBin; k <= chromaHiBin; ++k) {
                        const double pwr = static_cast<double>(magBuf[k]) * magBuf[k] + 1e-12;
                        logGeo += std::log(pwr);
                        arith += pwr;
                        flatBins++;
                    }
                    double frameFlat = 1.0;
                    if (flatBins > 0) {
                        const double geo = std::exp(logGeo / static_cast<double>(flatBins));
                        const double meanPwr = arith / static_cast<double>(flatBins);
                        frameFlat = meanPwr > 1e-15 ? std::clamp(geo / meanPwr, 0.0, 1.0) : 1.0;
                        flatnessSum += frameFlat;
                        tonalFrames++;
                    }
                    // Extract parabolic-interpolated local spectral peaks so chord harmonics
                    // map with sub-cent accuracy and broadband snare/hat transients don't smear chroma.
                    const double tonalGate = std::clamp(1.0 - frameFlat * 1.4, 0.0, 1.0);
                    if (tonalGate > 0.05) {
                        for (int k = chromaLoBin; k <= chromaHiBin; ++k) {
                            const float mC = magBuf[k];
                            const float mL = magBuf[k - 1];
                            const float mR = magBuf[k + 1];
                            if (mC <= mL || mC < mR || mC < 1e-3f) continue;
                            const float denom = mL - 2.0f * mC + mR;
                            const float delta = std::fabs(denom) > 1e-9f
                                    ? std::clamp(0.5f * (mL - mR) / denom, -0.5f, 0.5f)
                                    : 0.0f;
                            const double hz = (static_cast<double>(k) + delta) * binHz;
                            if (hz < 65.0 || hz > 2400.0) continue;
                            const double midi = 69.0 + 12.0 * std::log2(hz / 440.0);
                            const double shifted = midi * 3.0 + 1.5;
                            int c36 = static_cast<int>(std::floor(shifted)) % 36;
                            if (c36 < 0) c36 += 36;
                            const double bandW = (hz >= 110.0 && hz <= 1200.0) ? 1.0 : 0.65;
                            // Prominence above local neighbors rejects flat noise floor.
                            const double prom = std::max(0.0, static_cast<double>(mC) - 0.5 * (mL + mR));
                            const double wMag = std::sqrt(prom * static_cast<double>(mC)) * bandW * tonalGate;
                            chroma36[c36] += wMag;
                            secChromas[secIdx][c36 / 3] += wMag;
                            if (hz <= 280.0) {
                                bassChroma[c36 / 3] += wMag;
                            }
                        }
                    }
                }
                hopCount++;
            }
        }
        pos += got;
    }

    if (stop()) return false;

    int flags = 0;
    if (peakAbs < 2.0e-3f || activeFrames < static_cast<int>(frameRate * 0.6)) {
        flags = kFlagSilent | kFlagKeyUncertain | kFlagBpmUncertain;
        out[0] = 1.0f;
        out[1] = -1.0f;
        out[2] = 0.0f;
        out[3] = 0.0f;
        out[4] = -1.0f;
        out[5] = 0.0f;
        out[6] = 0.0f;
        out[7] = 0.0f;
        out[8] = 0.0f;
        out[9] = 0.0f;
        out[10] = 0.0f;
        out[11] = static_cast<float>(flags);
        return true;
    }

    const double meanFlatness = tonalFrames > 0 ? (flatnessSum / static_cast<double>(tonalFrames)) : 1.0;
    const KeyEstimate key = scoreChroma36(chroma36, secChromas, meanFlatness, tonalFrames, &bassChroma);
    const BpmEstimate bpm = estimateBpm(onset, frameRms, frameRate);

    if (key.uncertain) flags |= kFlagKeyUncertain;
    if (bpm.uncertain) flags |= kFlagBpmUncertain;
    if (bpm.halfDoubleAmb) flags |= kFlagHalfDoubleAmb;
    if (bpm.unstable) flags |= kFlagTempoUnstable;

    out[0] = 1.0f;
    out[1] = key.uncertain ? -1.0f : static_cast<float>(key.tonic);
    out[2] = key.uncertain ? 0.0f : static_cast<float>(key.scale);
    out[3] = key.confidence;
    out[4] = static_cast<float>(key.altTonic);
    out[5] = static_cast<float>(key.altScale);
    out[6] = key.tuningCents;
    out[7] = bpm.uncertain ? 0.0f : bpm.bpm;
    out[8] = bpm.confidence;
    out[9] = bpm.uncertain ? 0.0f : bpm.halfBpm;
    out[10] = bpm.uncertain ? 0.0f : bpm.doubleBpm;
    out[11] = static_cast<float>(flags);
    return true;
}

}  // namespace beat
