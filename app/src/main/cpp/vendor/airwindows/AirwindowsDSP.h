/* ============================================================================
 * Airwindows DSP Cores (Drive, Density3, Galactic, GalacticVibe)
 *
 * Upstream repository: https://github.com/airwindows/airwindows
 * Pinned upstream revision: 2b01569fde968f0ff7cd6c8caa0cbb5bea7eff89
 * Upstream source files:
 *   - plugins/LinuxVST/src/Drive/{Drive.h, Drive.cpp, DriveProc.cpp}
 *   - plugins/LinuxVST/src/Density3/{Density3.h, Density3.cpp, Density3Proc.cpp}
 *   - plugins/LinuxVST/src/Galactic/{Galactic.h, Galactic.cpp, GalacticProc.cpp}
 *   - plugins/LinuxVST/src/GalacticVibe/{GalacticVibe.h, GalacticVibe.cpp, GalacticVibeProc.cpp}
 *
 * Copyright (c) 2016-2024 Chris Johnson / Airwindows
 * Licensed under the MIT License (see LICENSE-airwindows.txt).
 *
 * Adaptations for NôS Studio native audio engine:
 *   1. Stripped Steinberg VST2 AudioEffectX wrapper boilerplate (no VST SDK).
 *   2. Preserved exact upstream per-sample DSP algorithms and constants.
 *   3. Replaced rand() seed initialization with deterministic non-zero PRNG seeds
 *      and full zero-initialization of every delay buffer in reset().
 *   4. Added non-finite (NaN/Inf) input guards before sample processing.
 *   5. Heap-allocated Galactic delay storage once on construction (control thread)
 *      with zero allocations inside process().
 *   6. Fixed internal wet = 1.0 when hosted inside NôS Studio's EffectChain so
 *      the single host MixRow blends Dry/Wet without duplicate wet/dry stages;
 *      optional internal wet parameter remains available for upstream validation.
 * ============================================================================ */

#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>

#ifndef M_PI_2
#define M_PI_2 1.57079632679489661923
#endif

namespace airwindows {

inline double sanitizeSample(float x) {
    return std::isfinite(x) ? static_cast<double>(x) : 0.0;
}

inline float clampOut(double x) {
    if (!std::isfinite(x) || std::fabs(x) < 1e-18) return 0.0f;
    return static_cast<float>(std::clamp(x, -8.0, 8.0));
}

inline double flushDenormal(double x) {
    return std::fabs(x) < 1e-20 ? 0.0 : x;
}

// ----------------------------------------------------------------- Drive --
class DriveCore {
public:
    explicit DriveCore(double sampleRate = 48000.0) : mRate(sampleRate > 0.0 ? sampleRate : 48000.0) {
        reset();
    }

    void setSampleRate(double sampleRate) {
        mRate = sampleRate > 0.0 ? sampleRate : 48000.0;
        reset();
    }

    void reset() {
        iirSampleAL = 0.0;
        iirSampleBL = 0.0;
        iirSampleAR = 0.0;
        iirSampleBR = 0.0;
        fpFlip = true;
        fpdL = 0x1A2B3C4Du;
        fpdR = 0x5E6F7A8Bu;
    }

    // A: Drive [0..1], B: Highpass [0..1], C: Out Level [0..1], D: Dry/Wet [0..1]
    void process(const float* in1, const float* in2, float* out1, float* out2,
                 int sampleFrames, double A, double B, double C, double D = 1.0) {
        A = std::clamp(A, 0.0, 1.0);
        B = std::clamp(B, 0.0, 1.0);
        C = std::clamp(C, 0.0, 1.0);
        D = std::clamp(D, 0.0, 1.0);

        double overallscale = 1.0;
        overallscale /= 44100.0;
        overallscale *= mRate;

        const double driveone = std::pow(A * 2.0, 2.0);
        const double iirAmount = std::clamp(std::pow(B, 3.0) / overallscale, 0.0, 1.0);
        const double output = C;
        const double wet = D;
        const double dry = 1.0 - wet;
        const double glitch = 0.60;

        for (int i = 0; i < sampleFrames; ++i) {
            double inputSampleL = sanitizeSample(in1[i]);
            double inputSampleR = sanitizeSample(in2[i]);
            const double drySampleL = inputSampleL;
            const double drySampleR = inputSampleR;

            if (fpFlip) {
                iirSampleAL = flushDenormal((iirSampleAL * (1.0 - iirAmount)) + (inputSampleL * iirAmount));
                inputSampleL -= iirSampleAL;
                iirSampleAR = flushDenormal((iirSampleAR * (1.0 - iirAmount)) + (inputSampleR * iirAmount));
                inputSampleR -= iirSampleAR;
            } else {
                iirSampleBL = flushDenormal((iirSampleBL * (1.0 - iirAmount)) + (inputSampleL * iirAmount));
                inputSampleL -= iirSampleBL;
                iirSampleBR = flushDenormal((iirSampleBR * (1.0 - iirAmount)) + (inputSampleR * iirAmount));
                inputSampleR -= iirSampleBR;
            }
            fpFlip = !fpFlip;

            if (inputSampleL > 1.0) inputSampleL = 1.0;
            if (inputSampleL < -1.0) inputSampleL = -1.0;
            if (inputSampleR > 1.0) inputSampleR = 1.0;
            if (inputSampleR < -1.0) inputSampleR = -1.0;

            double out = driveone;
            while (out > glitch) {
                out -= glitch;
                inputSampleL -= (inputSampleL * (std::fabs(inputSampleL) * glitch) * (std::fabs(inputSampleL) * glitch));
                inputSampleL *= (1.0 + glitch);
                inputSampleR -= (inputSampleR * (std::fabs(inputSampleR) * glitch) * (std::fabs(inputSampleR) * glitch));
                inputSampleR *= (1.0 + glitch);
            }
            inputSampleL -= (inputSampleL * (std::fabs(inputSampleL) * out) * (std::fabs(inputSampleL) * out));
            inputSampleL *= (1.0 + out);
            inputSampleR -= (inputSampleR * (std::fabs(inputSampleR) * out) * (std::fabs(inputSampleR) * out));
            inputSampleR *= (1.0 + out);

            if (output < 1.0) {
                inputSampleL *= output;
                inputSampleR *= output;
            }
            if (wet < 1.0) {
                inputSampleL = (drySampleL * dry) + (inputSampleL * wet);
                inputSampleR = (drySampleR * dry) + (inputSampleR * wet);
            }

            // 32-bit stereo floating point dither (skipped on exact silence)
            if (std::fabs(inputSampleL) > 1e-15) {
                int expon;
                std::frexp(static_cast<float>(inputSampleL), &expon);
                fpdL ^= fpdL << 13; fpdL ^= fpdL >> 17; fpdL ^= fpdL << 5;
                inputSampleL += ((static_cast<double>(fpdL) - static_cast<double>(uint32_t(0x7fffffff))) * 5.5e-36 * std::pow(2.0, expon + 62));
            }
            if (std::fabs(inputSampleR) > 1e-15) {
                int expon;
                std::frexp(static_cast<float>(inputSampleR), &expon);
                fpdR ^= fpdR << 13; fpdR ^= fpdR >> 17; fpdR ^= fpdR << 5;
                inputSampleR += ((static_cast<double>(fpdR) - static_cast<double>(uint32_t(0x7fffffff))) * 5.5e-36 * std::pow(2.0, expon + 62));
            }

            out1[i] = clampOut(inputSampleL);
            out2[i] = clampOut(inputSampleR);
        }
    }

private:
    double mRate = 48000.0;
    double iirSampleAL = 0.0, iirSampleBL = 0.0;
    double iirSampleAR = 0.0, iirSampleBR = 0.0;
    bool fpFlip = true;
    uint32_t fpdL = 0x1A2B3C4Du;
    uint32_t fpdR = 0x5E6F7A8Bu;
};

// -------------------------------------------------------------- Density3 --
class Density3Core {
public:
    explicit Density3Core(double sampleRate = 48000.0) : mRate(sampleRate > 0.0 ? sampleRate : 48000.0) {
        reset();
    }

    void setSampleRate(double sampleRate) {
        mRate = sampleRate > 0.0 ? sampleRate : 48000.0;
        reset();
    }

    void reset() {
        iirSampleL = 0.0;
        iirSampleR = 0.0;
        fpdL = 0x2B3C4D5Eu;
        fpdR = 0x6F7A8B9Cu;
    }

    // A: Density param [0..1] (maps to density = A*5.0, display -1..+4)
    // B: Highpass [0..1], C: Output [0..1], D: Dry/Wet [0..1]
    void process(const float* in1, const float* in2, float* out1, float* out2,
                 int sampleFrames, double A, double B, double C, double D = 1.0) {
        A = std::clamp(A, 0.0, 1.0);
        B = std::clamp(B, 0.0, 1.0);
        C = std::clamp(C, 0.0, 1.0);
        D = std::clamp(D, 0.0, 1.0);

        double overallscale = 1.0;
        overallscale /= 44100.0;
        overallscale *= mRate;
        const double density = A * 5.0;
        const double iirAmount = std::clamp(std::pow(B, 3.0) / overallscale, 0.0, 1.0);
        if (iirAmount == 0.0) {
            iirSampleL = 0.0;
            iirSampleR = 0.0;
        }
        const double output = C;
        const double wet = D;

        for (int i = 0; i < sampleFrames; ++i) {
            double inputSampleL = sanitizeSample(in1[i]);
            double inputSampleR = sanitizeSample(in2[i]);
            const double drySampleL = inputSampleL;
            const double drySampleR = inputSampleR;

            iirSampleL = flushDenormal((iirSampleL * (1.0 - iirAmount)) + (inputSampleL * iirAmount));
            inputSampleL -= iirSampleL;
            iirSampleR = flushDenormal((iirSampleR * (1.0 - iirAmount)) + (inputSampleR * iirAmount));
            inputSampleR -= iirSampleR;

            auto shapeChannel = [density](double s) -> double {
                double altered = s;
                if (density > 1.0) {
                    altered = std::fmax(std::fmin(s * density * M_PI_2, M_PI_2), -M_PI_2);
                    const double X = altered * altered;
                    double temp = altered * X;
                    altered -= (temp / 6.0); temp *= X;
                    altered += (temp / 120.0); temp *= X;
                    altered -= (temp / 5040.0); temp *= X;
                    altered += (temp / 362880.0); temp *= X;
                    altered -= (temp / 39916800.0);
                }
                if (density < 1.0) {
                    altered = std::fmax(std::fmin(s, 1.0), -1.0);
                    const double polarity = altered;
                    const double X = s * altered;
                    double temp = X;
                    altered = (temp / 2.0); temp *= X;
                    altered -= (temp / 24.0); temp *= X;
                    altered += (temp / 720.0); temp *= X;
                    altered -= (temp / 40320.0); temp *= X;
                    altered += (temp / 3628800.0);
                    altered *= ((polarity < 0.0) ? -1.0 : 1.0);
                }
                if (density > 2.0) return altered;
                const double blend = std::fabs(density - 1.0);
                return (s * (1.0 - blend)) + (altered * blend);
            };

            inputSampleL = shapeChannel(inputSampleL);
            inputSampleR = shapeChannel(inputSampleR);

            inputSampleL = (drySampleL * (1.0 - wet)) + (inputSampleL * output * wet);
            inputSampleR = (drySampleR * (1.0 - wet)) + (inputSampleR * output * wet);

            // 32-bit stereo floating point dither (skipped on exact silence)
            if (std::fabs(inputSampleL) > 1e-15) {
                int expon;
                std::frexp(static_cast<float>(inputSampleL), &expon);
                fpdL ^= fpdL << 13; fpdL ^= fpdL >> 17; fpdL ^= fpdL << 5;
                inputSampleL += ((static_cast<double>(fpdL) - static_cast<double>(uint32_t(0x7fffffff))) * 3.553e-44 * std::pow(2.0, expon + 62));
            }
            if (std::fabs(inputSampleR) > 1e-15) {
                int expon;
                std::frexp(static_cast<float>(inputSampleR), &expon);
                fpdR ^= fpdR << 13; fpdR ^= fpdR >> 17; fpdR ^= fpdR << 5;
                if ((fpdL > fpdR && fpdL - fpdR < 1073741824u) || (fpdR > fpdL && fpdR - fpdL < 1073741824u)) {
                    fpdR ^= fpdR << 13; fpdR ^= fpdR >> 17; fpdR ^= fpdR << 5;
                }
                inputSampleR += ((static_cast<double>(fpdR) - static_cast<double>(uint32_t(0x7fffffff))) * 3.553e-44 * std::pow(2.0, expon + 62));
            }

            out1[i] = clampOut(inputSampleL);
            out2[i] = clampOut(inputSampleR);
        }
    }

private:
    double mRate = 48000.0;
    double iirSampleL = 0.0, iirSampleR = 0.0;
    uint32_t fpdL = 0x2B3C4D5Eu;
    uint32_t fpdR = 0x6F7A8B9Cu;
};

// -------------------------------------------------------------- Galactic --
class GalacticCore {
public:
    explicit GalacticCore(double sampleRate = 48000.0)
            : mRate(sampleRate > 0.0 ? sampleRate : 48000.0),
              mState(std::make_unique<State>()) {
        reset();
    }

    void setSampleRate(double sampleRate) {
        mRate = sampleRate > 0.0 ? sampleRate : 48000.0;
        reset();
    }

    void reset() {
        std::memset(mState.get(), 0, sizeof(State));
        countI = countJ = countK = countL = 1;
        countA = countB = countC = countD = 1;
        countE = countF = countG = countH = 1;
        countM = 1;
        cycle = 0;
        vibM = 3.0;
        oldfpd = 429496.7295;
        fpdL = 0x3C4D5E6Fu;
        fpdR = 0x7A8B9CADu;
    }

    // A: Replace [0..1], B: Brightness [0..1], C: Detune [0..1],
    // D: Bigness [0..1], E: Dry/Wet [0..1]
    void process(const float* in1, const float* in2, float* out1, float* out2,
                 int sampleFrames, double A, double B, double C, double D, double E = 1.0,
                 double outGain = 1.0) {
        A = std::clamp(A, 0.0, 1.0);
        B = std::clamp(B, 0.0, 1.0);
        C = std::clamp(C, 0.0, 1.0);
        D = std::clamp(D, 0.0, 1.0);
        E = std::clamp(E, 0.0, 1.0);

        State& st = *mState;

        double overallscale = 1.0;
        overallscale /= 44100.0;
        overallscale *= mRate;

        int cycleEnd = static_cast<int>(std::floor(overallscale));
        if (cycleEnd < 1) cycleEnd = 1;
        if (cycleEnd > 4) cycleEnd = 4;
        if (cycle > cycleEnd - 1) cycle = cycleEnd - 1;

        const double regen = 0.0625 + ((1.0 - A) * 0.0625);
        const double attenuate = (1.0 - (regen / 0.125)) * 1.333;
        const double lowpass = std::clamp(std::pow(1.00001 - (1.0 - B), 2.0) / std::sqrt(overallscale), 1e-6, 1.0);
        const double drift = std::pow(C, 3.0) * 0.001;
        const double size = (D * 1.77) + 0.1;
        const double wet = 1.0 - std::pow(1.0 - E, 3.0);

        const int delayI = std::clamp(static_cast<int>(3407.0 * size), 1, 6478);
        const int delayJ = std::clamp(static_cast<int>(1823.0 * size), 1, 3658);
        const int delayK = std::clamp(static_cast<int>(859.0 * size), 1, 1718);
        const int delayL = std::clamp(static_cast<int>(331.0 * size), 1, 678);
        const int delayA = std::clamp(static_cast<int>(4801.0 * size), 1, 9698);
        const int delayB = std::clamp(static_cast<int>(2909.0 * size), 1, 5998);
        const int delayC = std::clamp(static_cast<int>(1153.0 * size), 1, 2318);
        const int delayD = std::clamp(static_cast<int>(461.0 * size), 1, 938);
        const int delayE = std::clamp(static_cast<int>(7607.0 * size), 1, 15218);
        const int delayF = std::clamp(static_cast<int>(4217.0 * size), 1, 8458);
        const int delayG = std::clamp(static_cast<int>(2269.0 * size), 1, 4538);
        const int delayH = std::clamp(static_cast<int>(1597.0 * size), 1, 3198);
        const int delayM = 256;

        for (int i = 0; i < sampleFrames; ++i) {
            double inputSampleL = sanitizeSample(in1[i]);
            double inputSampleR = sanitizeSample(in2[i]);
            const double drySampleL = inputSampleL;
            const double drySampleR = inputSampleR;

            vibM += (oldfpd * drift);
            if (vibM > (3.141592653589793238 * 2.0)) {
                vibM = 0.0;
                oldfpd = 0.4294967295 + (fpdL * 0.0000000000618);
            }

            st.aML[countM] = inputSampleL * attenuate;
            st.aMR[countM] = inputSampleR * attenuate;
            countM++;
            if (countM < 0 || countM > delayM) countM = 0;

            const double offsetML = (std::sin(vibM) + 1.0) * 127.0;
            const double offsetMR = (std::sin(vibM + (3.141592653589793238 / 2.0)) + 1.0) * 127.0;
            const int workingML = countM + static_cast<int>(offsetML);
            const int workingMR = countM + static_cast<int>(offsetMR);
            const double fracML = offsetML - std::floor(offsetML);
            const double fracMR = offsetMR - std::floor(offsetMR);
            double interpolML = (st.aML[workingML - ((workingML > delayM) ? delayM + 1 : 0)] * (1.0 - fracML));
            interpolML += (st.aML[workingML + 1 - ((workingML + 1 > delayM) ? delayM + 1 : 0)] * fracML);
            double interpolMR = (st.aMR[workingMR - ((workingMR > delayM) ? delayM + 1 : 0)] * (1.0 - fracMR));
            interpolMR += (st.aMR[workingMR + 1 - ((workingMR + 1 > delayM) ? delayM + 1 : 0)] * fracMR);
            inputSampleL = interpolML;
            inputSampleR = interpolMR;

            st.iirAL = flushDenormal((st.iirAL * (1.0 - lowpass)) + (inputSampleL * lowpass));
            inputSampleL = st.iirAL;
            st.iirAR = flushDenormal((st.iirAR * (1.0 - lowpass)) + (inputSampleR * lowpass));
            inputSampleR = st.iirAR;

            cycle++;
            if (cycle == cycleEnd) {
                st.aIL[countI] = inputSampleL + (st.feedbackAR * regen);
                st.aJL[countJ] = inputSampleL + (st.feedbackBR * regen);
                st.aKL[countK] = inputSampleL + (st.feedbackCR * regen);
                st.aLL[countL] = inputSampleL + (st.feedbackDR * regen);
                st.aIR[countI] = inputSampleR + (st.feedbackAL * regen);
                st.aJR[countJ] = inputSampleR + (st.feedbackBL * regen);
                st.aKR[countK] = inputSampleR + (st.feedbackCL * regen);
                st.aLR[countL] = inputSampleR + (st.feedbackDL * regen);

                countI++; if (countI < 0 || countI > delayI) countI = 0;
                countJ++; if (countJ < 0 || countJ > delayJ) countJ = 0;
                countK++; if (countK < 0 || countK > delayK) countK = 0;
                countL++; if (countL < 0 || countL > delayL) countL = 0;

                const double outIL = st.aIL[countI - ((countI > delayI) ? delayI + 1 : 0)];
                const double outJL = st.aJL[countJ - ((countJ > delayJ) ? delayJ + 1 : 0)];
                const double outKL = st.aKL[countK - ((countK > delayK) ? delayK + 1 : 0)];
                const double outLL = st.aLL[countL - ((countL > delayL) ? delayL + 1 : 0)];
                const double outIR = st.aIR[countI - ((countI > delayI) ? delayI + 1 : 0)];
                const double outJR = st.aJR[countJ - ((countJ > delayJ) ? delayJ + 1 : 0)];
                const double outKR = st.aKR[countK - ((countK > delayK) ? delayK + 1 : 0)];
                const double outLR = st.aLR[countL - ((countL > delayL) ? delayL + 1 : 0)];

                st.aAL[countA] = (outIL - (outJL + outKL + outLL));
                st.aBL[countB] = (outJL - (outIL + outKL + outLL));
                st.aCL[countC] = (outKL - (outIL + outJL + outLL));
                st.aDL[countD] = (outLL - (outIL + outJL + outKL));
                st.aAR[countA] = (outIR - (outJR + outKR + outLR));
                st.aBR[countB] = (outJR - (outIR + outKR + outLR));
                st.aCR[countC] = (outKR - (outIR + outJR + outLR));
                st.aDR[countD] = (outLR - (outIR + outJR + outKR));

                countA++; if (countA < 0 || countA > delayA) countA = 0;
                countB++; if (countB < 0 || countB > delayB) countB = 0;
                countC++; if (countC < 0 || countC > delayC) countC = 0;
                countD++; if (countD < 0 || countD > delayD) countD = 0;

                const double outAL = st.aAL[countA - ((countA > delayA) ? delayA + 1 : 0)];
                const double outBL = st.aBL[countB - ((countB > delayB) ? delayB + 1 : 0)];
                const double outCL = st.aCL[countC - ((countC > delayC) ? delayC + 1 : 0)];
                const double outDL = st.aDL[countD - ((countD > delayD) ? delayD + 1 : 0)];
                const double outAR = st.aAR[countA - ((countA > delayA) ? delayA + 1 : 0)];
                const double outBR = st.aBR[countB - ((countB > delayB) ? delayB + 1 : 0)];
                const double outCR = st.aCR[countC - ((countC > delayC) ? delayC + 1 : 0)];
                const double outDR = st.aDR[countD - ((countD > delayD) ? delayD + 1 : 0)];

                st.aEL[countE] = (outAL - (outBL + outCL + outDL));
                st.aFL[countF] = (outBL - (outAL + outCL + outDL));
                st.aGL[countG] = (outCL - (outAL + outBL + outDL));
                st.aHL[countH] = (outDL - (outAL + outBL + outCL));
                st.aER[countE] = (outAR - (outBR + outCR + outDR));
                st.aFR[countF] = (outBR - (outAR + outCR + outDR));
                st.aGR[countG] = (outCR - (outAR + outBR + outDR));
                st.aHR[countH] = (outDR - (outAR + outBR + outCR));

                countE++; if (countE < 0 || countE > delayE) countE = 0;
                countF++; if (countF < 0 || countF > delayF) countF = 0;
                countG++; if (countG < 0 || countG > delayG) countG = 0;
                countH++; if (countH < 0 || countH > delayH) countH = 0;

                const double outEL = st.aEL[countE - ((countE > delayE) ? delayE + 1 : 0)];
                const double outFL = st.aFL[countF - ((countF > delayF) ? delayF + 1 : 0)];
                const double outGL = st.aGL[countG - ((countG > delayG) ? delayG + 1 : 0)];
                const double outHL = st.aHL[countH - ((countH > delayH) ? delayH + 1 : 0)];
                const double outER = st.aER[countE - ((countE > delayE) ? delayE + 1 : 0)];
                const double outFR = st.aFR[countF - ((countF > delayF) ? delayF + 1 : 0)];
                const double outGR = st.aGR[countG - ((countG > delayG) ? delayG + 1 : 0)];
                const double outHR = st.aHR[countH - ((countH > delayH) ? delayH + 1 : 0)];

                st.feedbackAL = (outEL - (outFL + outGL + outHL));
                st.feedbackBL = (outFL - (outEL + outGL + outHL));
                st.feedbackCL = (outGL - (outEL + outFL + outHL));
                st.feedbackDL = (outHL - (outEL + outFL + outGL));
                st.feedbackAR = (outER - (outFR + outGR + outHR));
                st.feedbackBR = (outFR - (outER + outGR + outHR));
                st.feedbackCR = (outGR - (outER + outFR + outHR));
                st.feedbackAL = flushDenormal(st.feedbackAL);
                st.feedbackBL = flushDenormal(st.feedbackBL);
                st.feedbackCL = flushDenormal(st.feedbackCL);
                st.feedbackDL = flushDenormal(st.feedbackDL);
                st.feedbackAR = flushDenormal(st.feedbackAR);
                st.feedbackBR = flushDenormal(st.feedbackBR);
                st.feedbackCR = flushDenormal(st.feedbackCR);
                st.feedbackDR = flushDenormal(outHR - (outER + outFR + outGR));

                inputSampleL = (outEL + outFL + outGL + outHL) / 8.0;
                inputSampleR = (outER + outFR + outGR + outHR) / 8.0;

                if (cycleEnd == 4) {
                    st.lastRefL[0] = st.lastRefL[4];
                    st.lastRefL[2] = (st.lastRefL[0] + inputSampleL) / 2.0;
                    st.lastRefL[1] = (st.lastRefL[0] + st.lastRefL[2]) / 2.0;
                    st.lastRefL[3] = (st.lastRefL[2] + inputSampleL) / 2.0;
                    st.lastRefL[4] = inputSampleL;
                    st.lastRefR[0] = st.lastRefR[4];
                    st.lastRefR[2] = (st.lastRefR[0] + inputSampleR) / 2.0;
                    st.lastRefR[1] = (st.lastRefR[0] + st.lastRefR[2]) / 2.0;
                    st.lastRefR[3] = (st.lastRefR[2] + inputSampleR) / 2.0;
                    st.lastRefR[4] = inputSampleR;
                } else if (cycleEnd == 3) {
                    st.lastRefL[0] = st.lastRefL[3];
                    st.lastRefL[2] = (st.lastRefL[0] + st.lastRefL[0] + inputSampleL) / 3.0;
                    st.lastRefL[1] = (st.lastRefL[0] + inputSampleL + inputSampleL) / 3.0;
                    st.lastRefL[3] = inputSampleL;
                    st.lastRefR[0] = st.lastRefR[3];
                    st.lastRefR[2] = (st.lastRefR[0] + st.lastRefR[0] + inputSampleR) / 3.0;
                    st.lastRefR[1] = (st.lastRefR[0] + inputSampleR + inputSampleR) / 3.0;
                    st.lastRefR[3] = inputSampleR;
                } else if (cycleEnd == 2) {
                    st.lastRefL[0] = st.lastRefL[2];
                    st.lastRefL[1] = (st.lastRefL[0] + inputSampleL) / 2.0;
                    st.lastRefL[2] = inputSampleL;
                    st.lastRefR[0] = st.lastRefR[2];
                    st.lastRefR[1] = (st.lastRefR[0] + inputSampleR) / 2.0;
                    st.lastRefR[2] = inputSampleR;
                } else {
                    st.lastRefL[0] = inputSampleL;
                    st.lastRefR[0] = inputSampleR;
                }
                cycle = 0;
                inputSampleL = st.lastRefL[cycle];
                inputSampleR = st.lastRefR[cycle];
            } else {
                inputSampleL = st.lastRefL[cycle];
                inputSampleR = st.lastRefR[cycle];
            }

            st.iirBL = flushDenormal((st.iirBL * (1.0 - lowpass)) + (inputSampleL * lowpass));
            inputSampleL = st.iirBL;
            st.iirBR = flushDenormal((st.iirBR * (1.0 - lowpass)) + (inputSampleR * lowpass));
            inputSampleR = st.iirBR;

            inputSampleL *= outGain;
            inputSampleR *= outGain;

            if (wet < 1.0) {
                inputSampleL = (inputSampleL * wet) + (drySampleL * (1.0 - wet));
                inputSampleR = (inputSampleR * wet) + (drySampleR * (1.0 - wet));
            }

            if (std::fabs(inputSampleL) > 1e-15) {
                int expon;
                std::frexp(static_cast<float>(inputSampleL), &expon);
                fpdL ^= fpdL << 13; fpdL ^= fpdL >> 17; fpdL ^= fpdL << 5;
                inputSampleL += ((static_cast<double>(fpdL) - static_cast<double>(uint32_t(0x7fffffff))) * 5.5e-36 * std::pow(2.0, expon + 62));
            }
            if (std::fabs(inputSampleR) > 1e-15) {
                int expon;
                std::frexp(static_cast<float>(inputSampleR), &expon);
                fpdR ^= fpdR << 13; fpdR ^= fpdR >> 17; fpdR ^= fpdR << 5;
                inputSampleR += ((static_cast<double>(fpdR) - static_cast<double>(uint32_t(0x7fffffff))) * 5.5e-36 * std::pow(2.0, expon + 62));
            }

            out1[i] = clampOut(inputSampleL);
            out2[i] = clampOut(inputSampleR);
        }
    }

private:
    struct State {
        double iirAL, iirBL, iirAR, iirBR;
        double aIL[6480], aJL[3660], aKL[1720], aLL[680];
        double aAL[9700], aBL[6000], aCL[2320], aDL[940];
        double aEL[15220], aFL[8460], aGL[4540], aHL[3200];
        double aIR[6480], aJR[3660], aKR[1720], aLR[680];
        double aAR[9700], aBR[6000], aCR[2320], aDR[940];
        double aER[15220], aFR[8460], aGR[4540], aHR[3200];
        double aML[3111], aMR[3111];
        double feedbackAL, feedbackBL, feedbackCL, feedbackDL;
        double feedbackAR, feedbackBR, feedbackCR, feedbackDR;
        double lastRefL[7], lastRefR[7];
    };

    double mRate = 48000.0;
    std::unique_ptr<State> mState;
    int countA = 1, countB = 1, countC = 1, countD = 1;
    int countE = 1, countF = 1, countG = 1, countH = 1;
    int countI = 1, countJ = 1, countK = 1, countL = 1, countM = 1;
    int cycle = 0;
    double vibM = 3.0;
    double oldfpd = 429496.7295;
    uint32_t fpdL = 0x3C4D5E6Fu;
    uint32_t fpdR = 0x7A8B9CADu;
};

// ----------------------------------------------------------- GalacticVibe --
class GalacticVibeCore {
public:
    explicit GalacticVibeCore(double sampleRate = 48000.0)
            : mRate(sampleRate > 0.0 ? sampleRate : 48000.0),
              mState(std::make_unique<State>()) {
        reset();
    }

    void setSampleRate(double sampleRate) {
        mRate = sampleRate > 0.0 ? sampleRate : 48000.0;
        reset();
    }

    void reset() {
        std::memset(mState.get(), 0, sizeof(State));
        vibM = 3.0;
        oldfpd = 429496.7295;
        countM = 1;
        fpdL = 0x4D5E6F7Au;
        fpdR = 0x8B9CADBEu;
    }

    // A: Drift [0..1], B: Dry/Wet [0..1]
    void process(const float* in1, const float* in2, float* out1, float* out2,
                 int sampleFrames, double A, double B = 1.0, double outGain = 1.0) {
        A = std::clamp(A, 0.0, 1.0);
        B = std::clamp(B, 0.0, 1.0);
        State& st = *mState;

        const double drift = std::pow(A, 3.0) * 0.001;
        const double wet = B;
        const int delayM = 256;

        for (int i = 0; i < sampleFrames; ++i) {
            double inputSampleL = sanitizeSample(in1[i]);
            double inputSampleR = sanitizeSample(in2[i]);
            const double drySampleL = inputSampleL;
            const double drySampleR = inputSampleR;

            vibM += (oldfpd * drift);
            if (vibM > (3.141592653589793238 * 2.0)) {
                vibM = 0.0;
                oldfpd = 0.4294967295 + (fpdL * 0.0000000000618);
            }

            st.aML[countM] = inputSampleL;
            st.aMR[countM] = inputSampleR;
            countM++;
            if (countM < 0 || countM > delayM) countM = 0;

            const double offsetML = (std::sin(vibM) + 1.0) * 127.0;
            const double offsetMR = (std::sin(vibM + (3.141592653589793238 / 2.0)) + 1.0) * 127.0;
            const int workingML = countM + static_cast<int>(offsetML);
            const int workingMR = countM + static_cast<int>(offsetMR);
            const double fracML = offsetML - std::floor(offsetML);
            const double fracMR = offsetMR - std::floor(offsetMR);
            double interpolML = (st.aML[workingML - ((workingML > delayM) ? delayM + 1 : 0)] * (1.0 - fracML));
            interpolML += (st.aML[workingML + 1 - ((workingML + 1 > delayM) ? delayM + 1 : 0)] * fracML);
            double interpolMR = (st.aMR[workingMR - ((workingMR > delayM) ? delayM + 1 : 0)] * (1.0 - fracMR));
            interpolMR += (st.aMR[workingMR + 1 - ((workingMR + 1 > delayM) ? delayM + 1 : 0)] * fracMR);
            inputSampleL = interpolML * outGain;
            inputSampleR = interpolMR * outGain;

            if (wet != 1.0) {
                inputSampleL = (inputSampleL * wet) + (drySampleL * (1.0 - wet));
                inputSampleR = (inputSampleR * wet) + (drySampleR * (1.0 - wet));
            }

            if (std::fabs(inputSampleL) > 1e-15) {
                int expon;
                std::frexp(static_cast<float>(inputSampleL), &expon);
                fpdL ^= fpdL << 13; fpdL ^= fpdL >> 17; fpdL ^= fpdL << 5;
                inputSampleL += ((static_cast<double>(fpdL) - static_cast<double>(uint32_t(0x7fffffff))) * 5.5e-36 * std::pow(2.0, expon + 62));
            }
            if (std::fabs(inputSampleR) > 1e-15) {
                int expon;
                std::frexp(static_cast<float>(inputSampleR), &expon);
                fpdR ^= fpdR << 13; fpdR ^= fpdR >> 17; fpdR ^= fpdR << 5;
                inputSampleR += ((static_cast<double>(fpdR) - static_cast<double>(uint32_t(0x7fffffff))) * 5.5e-36 * std::pow(2.0, expon + 62));
            }

            out1[i] = clampOut(inputSampleL);
            out2[i] = clampOut(inputSampleR);
        }
    }

private:
    struct State {
        double aML[3111];
        double aMR[3111];
    };

    double mRate = 48000.0;
    std::unique_ptr<State> mState;
    double vibM = 3.0;
    double oldfpd = 429496.7295;
    int countM = 1;
    uint32_t fpdL = 0x4D5E6F7Au;
    uint32_t fpdR = 0x8B9CADBEu;
};

}  // namespace airwindows
