// SPDX-License-Identifier: GPL-3.0-or-later
// Pure C++17 inference engine for SwiftF0 v0.3.0 (MIT-licensed pretrained weights in
// vendor/SwiftF0Weights.h, Copyright (c) 2025-2026 Lars Nieradzik).
// Uses signalsmith-linear RealFFT (MIT) with zero external ML runtime dependencies.
#pragma once

#include "vendor/SwiftF0Weights.h"
#include "vendor/signalsmith-linear/fft.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <complex>
#include <cstdint>
#include <functional>
#include <vector>

namespace swiftf0 {

constexpr int kSampleRate = 16000;
constexpr int kHop = 256;          // 16 ms
constexpr int kNBins = 95;         // pitch bins
constexpr int kNLog = 128;         // log-frequency spectrogram bins (46.875..8000 Hz)
constexpr float kMinHz = 46.875f;
constexpr float kMaxHz = 2093.75f;
constexpr float kSpecFloor = 1e-8f;
constexpr float kSilencePeak = 1e-3f;
constexpr int kWindowFrames = 1875; // 30 s chunks for bounded RAM
constexpr int kLeftFrames = 11;
constexpr int kLookaheadFrames = 10;

struct Result {
    std::vector<float> pitchHz;
    std::vector<float> confidence;
    int hopSamples16k = kHop;
    int sampleRate16k = kSampleRate;
};

namespace detail {

inline double besselI0(double x) {
    double sum = 1.0, term = 1.0, y = 0.25 * x * x;
    for (int k = 1; k <= 20; ++k) {
        term *= y / (k * k);
        sum += term;
        if (term < 1e-12 * sum) break;
    }
    return sum;
}

// Fast anti-aliased Kaiser-windowed sinc resampler from srcRate -> 16 kHz
// using a precomputed polyphase table (exact 3:1 FIR fast path for 48 kHz).
inline std::vector<float> resampleTo16k(const float* src, size_t srcLen, int srcRate) {
    if (srcLen == 0 || srcRate <= 0) return {};
    if (srcRate == kSampleRate) return std::vector<float>(src, src + srcLen);
    const double ratio = double(kSampleRate) / double(srcRate);
    const size_t dstLen = std::max<size_t>(1, size_t(std::llround(double(srcLen) * ratio)));
    std::vector<float> dst(dstLen, 0.f);
    const double cutoff = std::min(1.0, ratio) * 0.94;
    const int halfTaps = std::clamp(int(std::ceil(12.0 / std::max(0.15, cutoff))), 12, 48);
    const int taps = 2 * halfTaps + 1;
    const double beta = 6.5;
    const double invI0 = 1.0 / besselI0(beta);
    const double pi = 3.14159265358979323846;

    // Exact integer decimation fast path (e.g. 48 kHz -> 16 kHz = 3:1, 32 kHz -> 16 kHz = 2:1)
    if (srcRate > kSampleRate && (srcRate % kSampleRate) == 0) {
        const int step = srcRate / kSampleRate;
        std::vector<float> fir(taps, 0.f);
        double wsum = 0.0;
        for (int k = -halfTaps; k <= halfTaps; ++k) {
            const double norm = double(k) / double(halfTaps + 1);
            const double kw = besselI0(beta * std::sqrt(std::max(0.0, 1.0 - norm * norm))) * invI0;
            const double sx = pi * cutoff * double(k);
            const double sinc = (k == 0) ? cutoff : (std::sin(sx) / (pi * double(k)));
            const double w = sinc * kw;
            fir[k + halfTaps] = float(w);
            wsum += w;
        }
        const float invSum = wsum > 1e-12 ? float(1.0 / wsum) : 1.f;
        for (float& w : fir) w *= invSum;
        const int64_t n = int64_t(srcLen);
        for (size_t i = 0; i < dstLen; ++i) {
            const int64_t center = int64_t(i) * step;
            float acc = 0.f;
            if (center >= halfTaps && center + halfTaps < n) {
                const float* sp = src + (center - halfTaps);
                for (int t = 0; t < taps; ++t) acc += fir[t] * sp[t];
            } else {
                float localW = 0.f;
                for (int t = 0; t < taps; ++t) {
                    const int64_t idx = center + (t - halfTaps);
                    if (idx >= 0 && idx < n) {
                        acc += fir[t] * src[idx];
                        localW += fir[t];
                    }
                }
                if (localW > 1e-6f) acc /= localW;
            }
            dst[i] = acc;
        }
        return dst;
    }

    // General rational/non-integer rate: precompute 256 polyphase rows once.
    constexpr int kPhases = 256;
    std::vector<float> table(size_t(kPhases + 1) * taps, 0.f);
    for (int ph = 0; ph <= kPhases; ++ph) {
        const double frac = double(ph) / double(kPhases); // center - floor(center) in [0, 1]
        float* row = table.data() + size_t(ph) * taps;
        double wsum = 0.0;
        for (int t = 0; t < taps; ++t) {
            const double dx = double(t - halfTaps) - frac;
            const double norm = dx / double(halfTaps + 1);
            if (std::abs(norm) >= 1.0) continue;
            const double kw = besselI0(beta * std::sqrt(std::max(0.0, 1.0 - norm * norm))) * invI0;
            const double sx = pi * cutoff * dx;
            const double sinc = std::abs(sx) < 1e-9 ? cutoff : (std::sin(sx) / (pi * dx));
            const double w = sinc * kw;
            row[t] = float(w);
            wsum += w;
        }
        const float invSum = wsum > 1e-12 ? float(1.0 / wsum) : 1.f;
        for (int t = 0; t < taps; ++t) row[t] *= invSum;
    }

    const int64_t n = int64_t(srcLen);
    const double invRatio = double(srcRate) / double(kSampleRate);
    for (size_t i = 0; i < dstLen; ++i) {
        const double center = double(i) * invRatio;
        const int64_t base = int64_t(std::floor(center));
        const double frac = center - double(base);
        const int ph = std::clamp(int(std::llround(frac * kPhases)), 0, kPhases);
        const float* row = table.data() + size_t(ph) * taps;
        float acc = 0.f;
        if (base >= halfTaps && base + halfTaps < n) {
            const float* sp = src + (base - halfTaps);
            for (int t = 0; t < taps; ++t) acc += row[t] * sp[t];
        } else {
            float localW = 0.f;
            for (int t = 0; t < taps; ++t) {
                const int64_t idx = base + (t - halfTaps);
                if (idx >= 0 && idx < n) {
                    acc += row[t] * src[idx];
                    localW += row[t];
                }
            }
            if (localW > 1e-6f) acc /= localW;
        }
        dst[i] = acc;
    }
    return dst;
}

struct SparseFilterRow {
    int startBin = 0;
    std::vector<float> weights;
};

struct Tables {
    double effBpo = 0.0;
    std::array<double, kNLog> centers{};
    std::array<double, kNBins> logPitchCenters{};
    std::array<std::vector<float>, 3> hann{};
    std::array<std::vector<SparseFilterRow>, 3> filterbank{};
    static constexpr int kWin[3] = {1024, 2048, 512};

    Tables() {
        effBpo = double(kNBins - 1) / std::log2(double(kMaxHz) / double(kMinHz));
        for (int i = 0; i < kNLog; ++i) {
            centers[i] = double(kMinHz) * std::pow(2.0, double(i) / effBpo);
            if (i < kNBins) logPitchCenters[i] = std::log(centers[i]);
        }
        const double twoPi = 6.28318530717958647692;
        for (int wi = 0; wi < 3; ++wi) {
            const int w = kWin[wi];
            hann[wi].resize(w);
            for (int k = 0; k < w; ++k) {
                hann[wi][k] = float(0.5 * (1.0 - std::cos(twoPi * double(k) / double(w))));
            }
            const int nLin = w / 2 + 1;
            const double binHz = (double(kSampleRate) * 0.5) / double(nLin - 1);
            filterbank[wi].resize(kNLog);
            for (int i = 0; i < kNLog; ++i) {
                const double fc = centers[i];
                const double lo = i > 0 ? centers[i - 1] : fc * fc / centers[1];
                const double hi = i + 1 < kNLog ? centers[i + 1] : fc * fc / centers[kNLog - 2];
                std::vector<float> tri(nLin, 0.f);
                double sum = 0.0;
                for (int b = 0; b < nLin; ++b) {
                    const double hz = b * binHz;
                    const double up = (hz - lo) / (fc - lo + 1e-9);
                    const double dn = (hi - hz) / (hi - fc + 1e-9);
                    const double v = std::max(0.0, std::min(up, dn));
                    tri[b] = float(v);
                    sum += v;
                }
                if (sum < 1e-6) {
                    int best = std::clamp(int(std::llround(fc / binHz)), 0, nLin - 1);
                    tri.assign(nLin, 0.f);
                    tri[best] = 1.f;
                    sum = 1.0;
                }
                int first = -1, last = -1;
                for (int b = 0; b < nLin; ++b) {
                    if (tri[b] > 0.f) {
                        if (first < 0) first = b;
                        last = b;
                    }
                }
                SparseFilterRow row;
                row.startBin = first;
                row.weights.resize(last - first + 1);
                const float inv = float(1.0 / sum);
                for (int b = first; b <= last; ++b) row.weights[b - first] = tri[b] * inv;
                filterbank[wi][i] = std::move(row);
            }
        }
    }
};

inline const Tables& tables() {
    static const Tables t;
    return t;
}

// 2D Convolution: input [Cin, Fin, T], output [Cout, Fout, T]
// Layout: tensor[c * F * T + f * T + t]
inline void conv2d(const float* __restrict__ in, int Cin, int Fin, int T,
                   const float* __restrict__ weight, const float* __restrict__ bias,
                   int Cout, int kF, int kT, int dilF, int padFTop, int padT,
                   int Fout, bool applyRelu, const float* __restrict__ residual,
                   float* __restrict__ out) {
    // Initialize with bias (and optional residual)
    for (int oc = 0; oc < Cout; ++oc) {
        const float b = bias[oc];
        float* __restrict__ oPlane = out + size_t(oc) * Fout * T;
        if (residual) {
            const float* __restrict__ rPlane = residual + size_t(oc) * Fout * T;
            for (int i = 0; i < Fout * T; ++i) oPlane[i] = b + rPlane[i];
        } else {
            std::fill(oPlane, oPlane + size_t(Fout) * T, b);
        }
    }
    for (int oc = 0; oc < Cout; ++oc) {
        float* __restrict__ oPlane = out + size_t(oc) * Fout * T;
        for (int ic = 0; ic < Cin; ++ic) {
            const float* __restrict__ iPlane = in + size_t(ic) * Fin * T;
            const float* __restrict__ wBase = weight + (size_t(oc) * Cin + ic) * kF * kT;
            for (int kf = 0; kf < kF; ++kf) {
                const int fShift = kf * dilF - padFTop;
                const int fStart = std::max(0, -fShift);
                const int fEnd = std::min(Fout, Fin - fShift);
                if (fStart >= fEnd) continue;
                for (int kt = 0; kt < kT; ++kt) {
                    const float w = wBase[kf * kT + kt];
                    if (w == 0.f) continue;
                    const int tShift = kt - padT;
                    const int tStart = std::max(0, -tShift);
                    const int tEnd = std::min(T, T - tShift);
                    if (tStart >= tEnd) continue;
                    const int len = tEnd - tStart;
                    for (int f = fStart; f < fEnd; ++f) {
                        float* __restrict__ dst = oPlane + size_t(f) * T + tStart;
                        const float* __restrict__ src = iPlane + size_t(f + fShift) * T + (tStart + tShift);
                        for (int t = 0; t < len; ++t) dst[t] += w * src[t];
                    }
                }
            }
        }
        if (applyRelu) {
            for (int i = 0; i < Fout * T; ++i) oPlane[i] = std::max(0.f, oPlane[i]);
        }
    }
}

// 1D Convolution: input [Cin, T], output [Cout, T]
inline void conv1d(const float* in, int Cin, int T,
                   const float* weight, const float* bias,
                   int Cout, int kT, int padT, bool applyRelu, float* out) {
    for (int oc = 0; oc < Cout; ++oc) {
        float* dst = out + size_t(oc) * T;
        std::fill(dst, dst + T, bias[oc]);
        for (int ic = 0; ic < Cin; ++ic) {
            const float* src = in + size_t(ic) * T;
            const float* wBase = weight + (size_t(oc) * Cin + ic) * kT;
            for (int kt = 0; kt < kT; ++kt) {
                const float w = wBase[kt];
                const int tShift = kt - padT;
                const int tStart = std::max(0, -tShift);
                const int tEnd = std::min(T, T - tShift);
                for (int t = tStart; t < tEnd; ++t) dst[t] += w * src[t + tShift];
            }
        }
        if (applyRelu) {
            for (int t = 0; t < T; ++t) dst[t] = std::max(0.f, dst[t]);
        }
    }
}

inline void runChunk(const float* audio16k, size_t len, int T,
                     float fmin, float fmax, float silenceFloor,
                     float* outHz, float* outConf) {
    using namespace swiftf0_weights;
    const Tables& tab = tables();
    if (T <= 0) return;

    // 1. Multi-resolution log-frequency spectrogram features: [3, 128, T]
    std::vector<float> feat(size_t(3) * kNLog * T, 0.f);
    for (int wi = 0; wi < 3; ++wi) {
        const int W = Tables::kWin[wi];
        const int half = W / 2;
        const int nLin = half + 1;
        signalsmith::linear::RealFFT<float> fft(W);
        std::vector<float> frame(W);
        std::vector<std::complex<float>> spec(half);
        std::vector<float> mag(nLin);
        const float* win = tab.hann[wi].data();
        const auto& fb = tab.filterbank[wi];
        float* fPlane = feat.data() + size_t(wi) * kNLog * T;
        for (int t = 0; t < T; ++t) {
            const int64_t center = int64_t(t) * kHop;
            const int64_t start = center - half;
            for (int k = 0; k < W; ++k) {
                const int64_t idx = start + k;
                frame[k] = (idx >= 0 && idx < int64_t(len)) ? audio16k[idx] * win[k] : 0.f;
            }
            fft.fft(frame.data(), spec.data());
            mag[0] = std::abs(spec[0].real());
            mag[half] = std::abs(spec[0].imag());
            for (int b = 1; b < half; ++b) mag[b] = std::abs(spec[b]);
            for (int f = 0; f < kNLog; ++f) {
                const auto& row = fb[f];
                float acc = 0.f;
                const float* mp = mag.data() + row.startBin;
                const float* wp = row.weights.data();
                const size_t nw = row.weights.size();
                for (size_t k = 0; k < nw; ++k) acc += wp[k] * mp[k];
                fPlane[size_t(f) * T + t] = std::log(acc + kSpecFloor);
            }
        }
    }

    // 2. Neural backbone: stem -> 6 residual harmonic blocks -> slice[:96] -> proj -> heads
    const size_t n12 = size_t(12) * kNLog * T;
    std::vector<float> h(n12), tmp(n12), outBuf(n12);

    // Stem: 3 -> 12, 3x3, pad (1,1)
    conv2d(feat.data(), 3, kNLog, T, stem_w, stem_b, 12, 3, 3, 1, 1, 1, kNLog, true, nullptr, h.data());

    auto runBlock = [&](const float* w1, const float* b1, const float* w2, const float* b2,
                        int kF, int kT, int dilF) {
        const int padF = dilF * (kF / 2);
        const int padT = kT / 2;
        conv2d(h.data(), 12, kNLog, T, w1, b1, 12, kF, kT, dilF, padF, padT, kNLog, true, nullptr, tmp.data());
        conv2d(tmp.data(), 12, kNLog, T, w2, b2, 12, kF, kT, dilF, padF, padT, kNLog, true, h.data(), outBuf.data());
        h.swap(outBuf);
    };

    runBlock(b0_c1_w, b0_c1_b, b0_c2_w, b0_c2_b, 7, 3, 1);
    runBlock(b1_c1_w, b1_c1_b, b1_c2_w, b1_c2_b, 7, 1, 17);
    runBlock(b2_c1_w, b2_c1_b, b2_c2_w, b2_c2_b, 5, 1, 27);
    runBlock(b3_c1_w, b3_c1_b, b3_c2_w, b3_c2_b, 3, 1, 40);
    runBlock(b4_c1_w, b4_c1_b, b4_c2_w, b4_c2_b, 3, 1, 48);
    runBlock(b5_c1_w, b5_c1_b, b5_c2_w, b5_c2_b, 7, 3, 2);

    // Slice [:96] along frequency axis (compact copy into [12, 96, T])
    constexpr int kSliceF = kNBins + 1; // 96
    std::vector<float> hSlice(size_t(12) * kSliceF * T);
    for (int c = 0; c < 12; ++c) {
        const float* srcC = h.data() + size_t(c) * kNLog * T;
        float* dstC = hSlice.data() + size_t(c) * kSliceF * T;
        std::copy(srcC, srcC + size_t(kSliceF) * T, dstC);
    }

    // Proj: 12 -> 4, 3x3, pads=[1, 1, 0, 1] -> Fout = 95
    std::vector<float> projOut(size_t(4) * kNBins * T);
    conv2d(hSlice.data(), 12, kSliceF, T, proj_w, proj_b, 4, 3, 3, 1, 1, 1, kNBins, true, nullptr, projOut.data());

    // Pitch head: 4 -> 1, 1x1 -> [kNBins, T]
    std::vector<float> pitchLogits(size_t(kNBins) * T);
    conv2d(projOut.data(), 4, kNBins, T, pitch_head_w, pitch_head_b, 1, 1, 1, 1, 0, 0, kNBins, false, nullptr, pitchLogits.data());

    // Correctness projection: 4 -> 4, 5x1, padF=2 -> ReduceMax over F -> [4, T]
    std::vector<float> corrProj(size_t(4) * kNBins * T);
    conv2d(projOut.data(), 4, kNBins, T, corr_proj_w, corr_proj_b, 4, 5, 1, 1, 2, 0, kNBins, false, nullptr, corrProj.data());

    std::vector<float> corrIn(size_t(5) * T, 0.f);
    for (int c = 0; c < 4; ++c) {
        const float* cp = corrProj.data() + size_t(c) * kNBins * T;
        float* dst = corrIn.data() + size_t(c) * T;
        for (int t = 0; t < T; ++t) {
            float m = cp[t];
            for (int f = 1; f < kNBins; ++f) m = std::max(m, cp[size_t(f) * T + t]);
            dst[t] = m;
        }
    }
    // Channel 4: mean over [3, 128] of input spectrogram features
    {
        float* dst = corrIn.data() + size_t(4) * T;
        const float inv = 1.f / float(3 * kNLog);
        for (int t = 0; t < T; ++t) {
            double s = 0.0;
            for (int ch = 0; ch < 3; ++ch) {
                const float* fp = feat.data() + size_t(ch) * kNLog * T + t;
                for (int f = 0; f < kNLog; ++f) s += fp[size_t(f) * T];
            }
            dst[t] = float(s * inv);
        }
    }

    // Correctness head: Conv1d 5->16 k=3 pad=1 ReLU -> Conv1d 16->1 k=1 -> sigmoid
    std::vector<float> corrMid(size_t(16) * T);
    std::vector<float> corrLogit(T);
    conv1d(corrIn.data(), 5, T, corr_c1_w, corr_c1_b, 16, 3, 1, true, corrMid.data());
    conv1d(corrMid.data(), 16, T, corr_c2_w, corr_c2_b, 1, 1, 0, false, corrLogit.data());

    // 3. Decode pitch (3-bin log-softmax centroid) + confidence + silence gate
    int binLo = 0, binHi = kNBins - 1;
    while (binLo < kNBins && float(tab.centers[binLo]) < fmin) ++binLo;
    while (binHi >= 0 && float(tab.centers[binHi]) > fmax) --binHi;
    if (binLo > binHi) { binLo = 0; binHi = kNBins - 1; }

    for (int t = 0; t < T; ++t) {
        // Peak check over this hop for silence gate
        float hopPeak = 0.f;
        const size_t hStart = size_t(t) * kHop;
        const size_t hEnd = std::min(len, hStart + kHop);
        for (size_t k = hStart; k < hEnd; ++k) hopPeak = std::max(hopPeak, std::abs(audio16k[k]));

        // Global argmax for in-band gate
        int globalBest = 0;
        float globalMax = pitchLogits[t];
        for (int b = 1; b < kNBins; ++b) {
            float v = pitchLogits[size_t(b) * T + t];
            if (v > globalMax) { globalMax = v; globalBest = b; }
        }
        // In-band argmax
        int bandBest = binLo;
        float bandMax = pitchLogits[size_t(binLo) * T + t];
        for (int b = binLo + 1; b <= binHi; ++b) {
            float v = pitchLogits[size_t(b) * T + t];
            if (v > bandMax) { bandMax = v; bandBest = b; }
        }
        // 3-bin log-softmax decode around bandBest (DECODE_WINDOW = 1)
        double w[3] = {0.0, 0.0, 0.0};
        double lc[3] = {0.0, 0.0, 0.0};
        double wsum = 0.0;
        for (int d = -1; d <= 1; ++d) {
            const int b = bandBest + d;
            if (b < binLo || b > binHi) continue;
            const double val = std::exp(double(pitchLogits[size_t(b) * T + t]) - double(bandMax));
            w[d + 1] = val;
            lc[d + 1] = tab.logPitchCenters[b];
            wsum += val;
        }
        double logHz = 0.0;
        if (wsum > 0.0) {
            for (int k = 0; k < 3; ++k) logHz += (w[k] / wsum) * lc[k];
        } else {
            logHz = tab.logPitchCenters[bandBest];
        }
        outHz[t] = float(std::exp(logHz));
        const bool inBand = (globalBest >= binLo && globalBest <= binHi);
        const float sig = 1.f / (1.f + std::exp(-corrLogit[t]));
        outConf[t] = (inBand && hopPeak >= silenceFloor) ? sig : 0.f;
    }
}

}  // namespace detail

inline Result detect(const float* mono, size_t len, int sampleRate,
                     float fmin = 50.f, float fmax = 1200.f,
                     const std::function<bool()>& cancelled = {}) {
    Result out;
    if (!mono || len == 0 || sampleRate <= 0) return out;
    std::vector<float> sig = detail::resampleTo16k(mono, len, sampleRate);
    if (sig.empty()) return out;

    // Normalize very quiet takes into SwiftF0's trained operating range (-35..-5 dBFS)
    // without magnifying pure digital noise floor.
    float peak = 0.f;
    for (float v : sig) peak = std::max(peak, std::abs(v));
    float scale = 1.f;
    if (peak > 1e-4f && peak < 0.25f) {
        scale = 0.5f / peak;
        for (float& v : sig) v *= scale;
    } else if (peak > 1.0f) {
        scale = 0.8f / peak;
        for (float& v : sig) v *= scale;
    }
    const float silenceFloor = std::max(kSilencePeak, kSilencePeak * scale * 0.5f);

    const int nFrames = std::max(1, int(sig.size() / kHop));
    out.pitchHz.assign(nFrames, 0.f);
    out.confidence.assign(nFrames, 0.f);

    for (int start = 0; start < nFrames; start += kWindowFrames) {
        if (cancelled && cancelled()) { out.pitchHz.clear(); out.confidence.clear(); return out; }
        const int end = std::min(start + kWindowFrames, nFrames);
        const int left = std::max(0, start - kLeftFrames);
        const int rightFrames = (end < nFrames) ? std::min(nFrames, end + kLookaheadFrames) : end;
        const size_t s0 = size_t(left) * kHop;
        const size_t s1 = (end < nFrames) ? std::min(sig.size(), size_t(rightFrames) * kHop) : sig.size();
        const int chunkT = std::max(1, rightFrames - left);
        const size_t chunkSamples = s1 - s0;
        // Soft/breathy phrases inside a dynamic take with loud peaks elsewhere can sit below -35 dBFS.
        // Boost quiet chunks locally (capped at 8x = +18 dB) so SwiftF0 stays in its trained range.
        float chunkPeak = 0.f;
        for (size_t i = s0; i < s1; ++i) chunkPeak = std::max(chunkPeak, std::abs(sig[i]));
        float localGain = 1.f;
        if (chunkPeak > 5e-4f && chunkPeak < 0.14f) {
            localGain = std::min(8.f, 0.35f / chunkPeak);
        }
        std::vector<float> cHz(chunkT, 0.f), cConf(chunkT, 0.f);
        if (localGain > 1.05f) {
            std::vector<float> boosted(chunkSamples);
            for (size_t i = 0; i < chunkSamples; ++i) boosted[i] = sig[s0 + i] * localGain;
            const float localFloor = std::max(silenceFloor, kSilencePeak * localGain * 0.5f);
            detail::runChunk(boosted.data(), chunkSamples, chunkT, fmin, fmax, localFloor, cHz.data(), cConf.data());
        } else {
            detail::runChunk(sig.data() + s0, chunkSamples, chunkT, fmin, fmax, silenceFloor, cHz.data(), cConf.data());
        }
        const int off = start - left;
        for (int i = 0; i < end - start; ++i) {
            out.pitchHz[start + i] = cHz[off + i];
            out.confidence[start + i] = cConf[off + i];
        }
    }
    return out;
}

}  // namespace swiftf0
