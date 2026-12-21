// PAW built-in effects: 3-band EQ, compressor, stereo delay, reverb,
// chorus, noise gate, peak limiter, resonant filter.
//
// Copyright (C) 2026 PAW contributors
//
// This program is free software: you can redistribute it and/or modify it
// under the terms of the GNU General Public License as published by the Free
// Software Foundation, either version 3 of the License, or (at your option)
// any later version.
//
// This program is distributed in the hope that it will be useful, but WITHOUT
// ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
// FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for
// more details. You should have received a copy of the GNU General Public
// License along with this program. If not, see <https://www.gnu.org/licenses/>.
//
// SPDX-License-Identifier: GPL-3.0-or-later

#include "BuiltinEffects.h"

#include <algorithm>
#include <atomic>
#include <complex>
#include <cmath>
#include <cstring>
#include <initializer_list>
#include <new>
#include <utility>

#include "../vendor/airwindows/AirwindowsDSP.h"
#include "../vendor/daisysp/Effects/chorus.h"
#include "../vendor/daisysp/Effects/decimator.h"

namespace {

constexpr float kPi = 3.14159265358979f;
constexpr float kTwoPi = 6.28318530717959f;
constexpr float kSqrt2 = 1.41421356237309f;

// run() is chopped into chunks this long; parameters are re-smoothed once per
// chunk (0.67 ms at 48 kHz) and, where a jump would be audible, ramped per
// sample across it. Keeps glide times independent of the host's block size.
constexpr unsigned long kChunk = 32;
constexpr float kSmoothSec = 0.01f;

// Denormals cost hundreds of cycles on some ARM cores; snap filter and delay
// state to zero once it stops mattering.
constexpr float kTiny = 1e-20f;

inline float flush(float v) {
    return (v > -kTiny && v < kTiny) ? 0.0f : v;
}

inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline float dbToGain(float db) {
    return std::pow(10.0f, db * 0.05f);
}

// Fractional read from a circular line of `len` frames whose next write goes to
// `write`. `d` is the delay in samples and must be >= 1 and <= len - 2, so the
// interpolated pair never straddles the write cursor.
inline float tapLine(const float* buf, unsigned long len, unsigned long write, float d) {
    const unsigned long di = static_cast<unsigned long>(d);
    const float frac = d - static_cast<float>(di);
    unsigned long i0 = write + len - di;
    if (i0 >= len) i0 -= len;
    const unsigned long i1 = i0 == 0 ? len - 1 : i0 - 1;
    return buf[i0] + (buf[i1] - buf[i0]) * frac;
}

inline unsigned long wrapInc(unsigned long i, unsigned long len) {
    return i + 1 == len ? 0 : i + 1;
}

// One-pole smoother stepped once per chunk. Callers that need sample-accurate
// motion take value() before step() and ramp between the two.
class Smooth {
public:
    void configure(float coeff) { mCoeff = coeff; }
    void snap(float v) { mPrevious = mValue = v; }
    float value(unsigned long phase) const { return phase ? mPrevious : mValue; }

    float step(float target, unsigned long phase) {
        if (phase) return mValue;
        mPrevious = mValue;
        mValue = target + mCoeff * (mValue - target);
        return mValue;
    }

private:
    float mPrevious = 0.0f, mValue = 0.0f;
    float mCoeff = 0.0f;
};

// RBJ cookbook biquad, transposed direct form II, state for two channels.
// Coefficients are normalised by division so a 0 dB setting yields b == a and
// therefore bit-exact unity gain.
struct Biquad {
    float mB0 = 1.0f, mB1 = 0.0f, mB2 = 0.0f, mA1 = 0.0f, mA2 = 0.0f;
    float mZ1[2] = {0.0f, 0.0f};
    float mZ2[2] = {0.0f, 0.0f};

    void reset() { mZ1[0] = mZ1[1] = mZ2[0] = mZ2[1] = 0.0f; }

    inline float process(int ch, float x) {
        const float y = mB0 * x + mZ1[ch];
        mZ1[ch] = flush(mB1 * x - mA1 * y + mZ2[ch]);
        mZ2[ch] = flush(mB2 * x - mA2 * y);
        return y;
    }

    void setLowShelf(float freq, float gainDb, float rate, float q = 0.f) {
        const float A = std::pow(10.0f, gainDb * 0.025f);
        const float w0 = 2.0f * kPi * freq / rate;
        const float cw = std::cos(w0);
        const float alpha = q>0 ? std::sin(w0)/(2.f*q) : std::sin(w0)*.5f*kSqrt2;
        const float beta = 2.0f * std::sqrt(A) * alpha;
        const float ap1 = A + 1.0f, am1 = A - 1.0f;
        normalise(A * (ap1 - am1 * cw + beta),
                  2.0f * A * (am1 - ap1 * cw),
                  A * (ap1 - am1 * cw - beta),
                  ap1 + am1 * cw + beta,
                  -2.0f * (am1 + ap1 * cw),
                  ap1 + am1 * cw - beta);
    }

    void setHighShelf(float freq, float gainDb, float rate, float q = 0.f) {
        const float A = std::pow(10.0f, gainDb * 0.025f);
        const float w0 = 2.0f * kPi * freq / rate;
        const float cw = std::cos(w0);
        const float alpha = q>0 ? std::sin(w0)/(2.f*q) : std::sin(w0)*.5f*kSqrt2;
        const float beta = 2.0f * std::sqrt(A) * alpha;
        const float ap1 = A + 1.0f, am1 = A - 1.0f;
        normalise(A * (ap1 + am1 * cw + beta),
                  -2.0f * A * (am1 + ap1 * cw),
                  A * (ap1 + am1 * cw - beta),
                  ap1 - am1 * cw + beta,
                  2.0f * (am1 - ap1 * cw),
                  ap1 - am1 * cw - beta);
    }

    void setPeaking(float freq, float gainDb, float q, float rate) {
        const float A = std::pow(10.0f, gainDb * 0.025f);
        const float w0 = 2.0f * kPi * freq / rate;
        const float cw = std::cos(w0);
        const float alpha = std::sin(w0) / (2.0f * q);
        normalise(1.0f + alpha * A, -2.0f * cw, 1.0f - alpha * A,
                  1.0f + alpha / A, -2.0f * cw, 1.0f - alpha / A);
    }

    void normalise(float b0, float b1, float b2, float a0, float a1, float a2) {
        // Explicit identity avoids cancellation error on FMA-capable targets.
        if (b0==a0 && b1==a1 && b2==a2) {
            mB0=1;
            mB1=mB2=mA1=mA2=0;
            return;
        }
        mB0 = b0 / a0;
        mB1 = b1 / a0;
        mB2 = b2 / a0;
        mA1 = a1 / a0;
        mA2 = a2 / a0;
    }
};

// The four audio ports every built-in ends with, fetched in one go. A unit the
// host has not fully connected yields the null object, so run() bails on one
// test.
struct AudioPorts {
    const float* inL = nullptr;
    const float* inR = nullptr;
    float* outL = nullptr;
    float* outR = nullptr;

    bool connected() const { return inL && inR && outL && outR; }
};

// Shared plumbing: port pointers, sample rate, smoothing coefficient, and the
// "snap parameters on the first run after activate" flag (connect_port may
// arrive either side of activate, so targets are only readable in run()).
template <unsigned long N>
struct EffectBase {
    static constexpr unsigned long kPortCount = N;
    // Audio ports are the last four of every built-in: In L/R, Out L/R.
    static constexpr unsigned long kFirstAudioPort = N - 4;

    LADSPA_Data* mPort[N] = {};
    float mRate = 48000.0f;
    float mSmoothCoeff = 0.0f;
    bool mSnap = true;
    // A host buffer can end inside a 32-frame smoothing interval. Only an
    // automated chain supplies a phase. Resume that interval once, including
    // its partially consumed ramp, without advancing a control twice.
    int mRunPhase = -1;
    unsigned long chunkPhase(unsigned long done) const {
        return mRunPhase < 0 ? 0 : (mRunPhase+done)%kChunk;
    }
    float rampFrames(unsigned long n) const { return static_cast<float>(mRunPhase < 0 ? n : kChunk); }
    static float resumeRamp(float from, float increment, unsigned long phase) {
        for (unsigned long i=0; i<phase; ++i) from+=increment;
        return from;
    }

    void initBase(float rate) {
        mRate = rate;
        mSmoothCoeff = std::exp(-static_cast<float>(kChunk) / (kSmoothSec * rate));
    }

    float ctl(unsigned long port) const { return mPort[port] ? *mPort[port] : 0.0f; }

    AudioPorts ports() const {
        AudioPorts p;
        for (unsigned long i = kFirstAudioPort; i < N; ++i)
            if (!mPort[i]) return p;
        p.inL = mPort[kFirstAudioPort];
        p.inR = mPort[kFirstAudioPort + 1];
        p.outL = mPort[kFirstAudioPort + 2];
        p.outR = mPort[kFirstAudioPort + 3];
        return p;
    }

    // One-pole coefficient for a time constant in milliseconds. Attack,
    // release and detector ballistics across three effects are all this.
    float ballistic(float ms) const { return std::exp(-1000.0f / (ms * mRate)); }

    // Parameter smoothers start settled on the first run after activate rather
    // than gliding up from zero, which would fade every effect in.
    void snapAll(std::initializer_list<std::pair<Smooth*, float>> targets) {
        if (!mSnap) return;
        for (const auto& [smooth, value] : targets) smooth->snap(value);
        mSnap = false;
    }
};

/*** 3-band EQ *************************************************************/

constexpr float kLowShelfHz = 200.0f;
constexpr float kHighShelfHz = 4000.0f;
constexpr float kMidQ = 1.0f;
constexpr float kMaxEqDb = 24.0f;

struct Eq3 : EffectBase<8> {
    enum Port { kLowDb, kMidDb, kMidHz, kHighDb, kInL, kInR, kOutL, kOutR };

    Biquad mLow, mMid, mHigh;
    Smooth mLowDb, mMidDb, mMidHz, mHighDb;
    // Sentinel forces a coefficient update on the first chunk.
    float mSetLowDb = 1e30f, mSetMidDb = 1e30f, mSetMidHz = 1e30f, mSetHighDb = 1e30f;

    bool init(float rate) {
        initBase(rate);
        mLowDb.configure(mSmoothCoeff);
        mMidDb.configure(mSmoothCoeff);
        mMidHz.configure(mSmoothCoeff);
        mHighDb.configure(mSmoothCoeff);
        return true;
    }

    void activate() {
        mLow.reset();
        mMid.reset();
        mHigh.reset();
        mSetLowDb = mSetMidDb = mSetMidHz = mSetHighDb = 1e30f;
        mSnap = true;
    }

    void run(unsigned long count) {
        const AudioPorts io = ports();
        if (!io.connected()) return;

        const float maxHz = 0.45f * mRate;
        const float lowTarget = clampf(ctl(kLowDb), -kMaxEqDb, kMaxEqDb);
        const float midTarget = clampf(ctl(kMidDb), -kMaxEqDb, kMaxEqDb);
        const float hzTarget = clampf(ctl(kMidHz), 30.0f, maxHz);
        const float highTarget = clampf(ctl(kHighDb), -kMaxEqDb, kMaxEqDb);
        snapAll({{&mLowDb, lowTarget},
                 {&mMidDb, midTarget},
                 {&mMidHz, hzTarget},
                 {&mHighDb, highTarget}});

        for (unsigned long done = 0; done < count;) {
            const unsigned long phase = chunkPhase(done);
            const unsigned long n = std::min<unsigned long>(kChunk-phase, count - done);

            // Coefficients update at chunk rate off smoothed gains; only the
            // filters whose setting moved are recomputed.
            const float lowDb = mLowDb.step(lowTarget,phase);
            const float midDb = mMidDb.step(midTarget,phase);
            const float midHz = mMidHz.step(hzTarget,phase);
            const float highDb = mHighDb.step(highTarget,phase);
            if (lowDb != mSetLowDb) {
                mLow.setLowShelf(kLowShelfHz, lowDb, mRate);
                mSetLowDb = lowDb;
            }
            if (midDb != mSetMidDb || midHz != mSetMidHz) {
                mMid.setPeaking(midHz, midDb, kMidQ, mRate);
                mSetMidDb = midDb;
                mSetMidHz = midHz;
            }
            if (highDb != mSetHighDb) {
                mHigh.setHighShelf(kHighShelfHz, highDb, mRate);
                mSetHighDb = highDb;
            }

            for (unsigned long i = done; i < done + n; ++i) {
                const float l = io.inL[i];
                const float r = io.inR[i];
                const float yl = mHigh.process(0, mMid.process(0, mLow.process(0, l)));
                const float yr = mHigh.process(1, mMid.process(1, mLow.process(1, r)));
                io.outL[i] = yl;
                io.outR[i] = yr;
            }
            done += n;
        }
    }
};

/*** Compressor ************************************************************/

struct Comp : EffectBase<9> {
    static_assert(std::atomic<float>::is_always_lock_free);
    std::atomic<float> reduction{1.f};
    enum Port {
        kThreshDb, kRatio, kAttackMs, kReleaseMs, kMakeupDb, kInL, kInR, kOutL, kOutR
    };

    float mEnv = 0.0f;  // linear peak envelope of the stereo max
    Smooth mThresh, mRatioS, mMakeup;
    float mSetAttack = -1.0f, mSetRelease = -1.0f;
    float mAttackCoeff = 0.0f, mReleaseCoeff = 0.0f;

    bool init(float rate) {
        initBase(rate);
        mThresh.configure(mSmoothCoeff);
        mRatioS.configure(mSmoothCoeff);
        mMakeup.configure(mSmoothCoeff);
        return true;
    }

    void activate() {
        mEnv = 0.0f;
        mSetAttack = mSetRelease = -1.0f;
        mSnap = true;
    }

    void run(unsigned long count) {
        const AudioPorts io = ports();
        if (!io.connected()) return;

        const float threshTarget = clampf(ctl(kThreshDb), -60.0f, 0.0f);
        const float ratioTarget = clampf(ctl(kRatio), 1.0f, 16.0f);
        const float attackMs = clampf(ctl(kAttackMs), 0.1f, 500.0f);
        const float releaseMs = clampf(ctl(kReleaseMs), 1.0f, 5000.0f);
        const float makeupTarget = clampf(ctl(kMakeupDb), 0.0f, 24.0f);
        snapAll({{&mThresh, threshTarget}, {&mRatioS, ratioTarget}, {&mMakeup, makeupTarget}});
        if (attackMs != mSetAttack) {
            mAttackCoeff = ballistic(attackMs);
            mSetAttack = attackMs;
        }
        if (releaseMs != mSetRelease) {
            mReleaseCoeff = ballistic(releaseMs);
            mSetRelease = releaseMs;
        }

        for (unsigned long done = 0; done < count;) {
            const unsigned long phase = chunkPhase(done);
            const unsigned long n = std::min<unsigned long>(kChunk-phase, count - done);
            const float threshLin = dbToGain(mThresh.step(threshTarget,phase));
            const float slope = 1.0f - 1.0f / mRatioS.step(ratioTarget,phase);
            // Makeup is a straight gain, so ramp it per sample. The envelope
            // ballistics already keep the compression gain itself smooth.
            const float makeupFrom = dbToGain(mMakeup.value(phase));
            const float makeupTo = dbToGain(mMakeup.step(makeupTarget,phase));
            const float makeupInc = (makeupTo - makeupFrom) / rampFrames(n);
            float makeup = resumeRamp(makeupFrom, makeupInc, phase);

            for (unsigned long i = done; i < done + n; ++i) {
                const float l = io.inL[i];
                const float r = io.inR[i];
                const float det = std::fmax(std::fabs(l), std::fabs(r));
                const float coeff = det > mEnv ? mAttackCoeff : mReleaseCoeff;
                mEnv = flush(det + coeff * (mEnv - det));

                // At ratio 1:1 slope is 0 and pow(x, -0) is exactly 1, so the
                // straight-wire case stays bit-exact.
                float g = makeup;
                const float gain = mEnv > threshLin ? std::pow(mEnv / threshLin, -slope) : 1.f;
                g *= gain;
                if (i+1==count) reduction.store(gain,std::memory_order_relaxed);
                io.outL[i] = l * g;
                io.outR[i] = r * g;
                makeup += makeupInc;
            }
            done += n;
        }
    }
};

/*** Delay *****************************************************************/

constexpr float kMaxDelaySec = 2.0f;
constexpr float kMaxFeedback = 0.95f;  // guarantees the tail decays

struct Delay : EffectBase<7> {
    enum Port { kTimeMs, kFeedbackPct, kMixPct, kInL, kInR, kOutL, kOutR };

    float* mBuf = nullptr;  // two channels, mLen frames each, laid end to end
    unsigned long mLen = 0;
    unsigned long mWrite = 0;
    Smooth mDelay, mFb, mMix;

    ~Delay() { delete[] mBuf; }

    bool init(float rate) {
        initBase(rate);
        mDelay.configure(mSmoothCoeff);
        mFb.configure(mSmoothCoeff);
        mMix.configure(mSmoothCoeff);
        mLen = static_cast<unsigned long>(kMaxDelaySec * rate) + 8;
        mBuf = new (std::nothrow) float[mLen * 2];
        if (!mBuf) return false;
        std::memset(mBuf, 0, sizeof(float) * mLen * 2);
        return true;
    }

    void activate() {
        std::memset(mBuf, 0, sizeof(float) * mLen * 2);
        mWrite = 0;
        mSnap = true;
    }

    inline float tap(const float* buf, float d) const {
        return tapLine(buf, mLen, mWrite, d);
    }

    void run(unsigned long count) {
        const AudioPorts io = ports();
        if (!io.connected() || !mBuf) return;

        const float maxDelay = static_cast<float>(mLen - 2);
        const float delayTarget =
                clampf(ctl(kTimeMs) * 0.001f * mRate, 1.0f, maxDelay);
        const float fbTarget = clampf(ctl(kFeedbackPct) * 0.01f, 0.0f, kMaxFeedback);
        const float mixTarget = clampf(ctl(kMixPct) * 0.01f, 0.0f, 1.0f);
        snapAll({{&mDelay, delayTarget}, {&mFb, fbTarget}, {&mMix, mixTarget}});

        float* bufL = mBuf;
        float* bufR = mBuf + mLen;

        for (unsigned long done = 0; done < count;) {
            const unsigned long phase = chunkPhase(done);
            const unsigned long n = std::min<unsigned long>(kChunk-phase, count - done);
            const float fn = rampFrames(n);
            // Everything ramps per sample: a stepped delay time clicks, and a
            // stepped mix or feedback zippers.
            float d = mDelay.value(phase);
            float fb = mFb.value(phase);
            float mix = mMix.value(phase);
            const float dInc = (mDelay.step(delayTarget,phase) - d) / fn;
            d = resumeRamp(d, dInc, phase);
            const float fbInc = (mFb.step(fbTarget,phase) - fb) / fn;
            fb = resumeRamp(fb, fbInc, phase);
            const float mixInc = (mMix.step(mixTarget,phase) - mix) / fn;
            mix = resumeRamp(mix, mixInc, phase);

            for (unsigned long i = done; i < done + n; ++i) {
                d += dInc;
                fb += fbInc;
                mix += mixInc;
                const float dc = clampf(d, 1.0f, maxDelay);

                const float l = io.inL[i];
                const float r = io.inR[i];
                const float wl = tap(bufL, dc);
                const float wr = tap(bufR, dc);
                bufL[mWrite] = flush(l + wl * fb);
                bufR[mWrite] = flush(r + wr * fb);
                io.outL[i] = l + (wl - l) * mix;
                io.outR[i] = r + (wr - r) * mix;
                mWrite = wrapInc(mWrite, mLen);
            }
            done += n;
        }
    }
};

/*** Reverb ****************************************************************/

// Freeverb topology (Jezar at Dreampoint, public domain): eight parallel
// damped comb filters into four series allpasses, per channel, with the right
// channel's lines lengthened by a fixed spread so the two decorrelate. The
// tunings are quoted at 44.1 kHz and scaled to whatever rate we're given.
constexpr int kCombCount = 8;
constexpr int kAllpassCount = 4;
constexpr int kCombTuning[kCombCount] = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617};
constexpr int kAllpassTuning[kAllpassCount] = {556, 441, 341, 225};
constexpr int kStereoSpread = 23;
constexpr float kTuningRate = 44100.0f;

constexpr float kReverbInGain = 0.015f;   // freeverb's fixed send level
constexpr float kAllpassFeedback = 0.5f;
// Comb feedback runs 0.70 .. 0.95. The upper end is short of freeverb's 0.98:
// a minute-long tail is not a musical setting and the extra headroom keeps the
// wet path from piling up at extreme sizes.
constexpr float kRoomScale = 0.25f;
constexpr float kRoomOffset = 0.70f;
constexpr float kDampScale = 0.4f;
constexpr float kMaxPredelaySec = 0.2f;

struct Reverb : EffectBase<8> {
    enum Port { kSizePct, kDampPct, kPredelayMs, kMixPct, kInL, kInR, kOutL, kOutR };

    float* mBuf = nullptr;  // every line, laid end to end
    float* mComb[2][kCombCount] = {};
    unsigned long mCombLen[2][kCombCount] = {};
    unsigned long mCombIdx[2][kCombCount] = {};
    float mCombStore[2][kCombCount] = {};  // one-pole damping state per comb
    float* mAllpass[2][kAllpassCount] = {};
    unsigned long mAllpassLen[2][kAllpassCount] = {};
    unsigned long mAllpassIdx[2][kAllpassCount] = {};
    float* mPre[2] = {};
    unsigned long mPreLen = 0;
    unsigned long mPreWrite = 0;
    unsigned long mTotal = 0;
    Smooth mSize, mDamp, mPredelay, mMix;

    ~Reverb() { delete[] mBuf; }

    bool init(float rate) {
        initBase(rate);
        mSize.configure(mSmoothCoeff);
        mDamp.configure(mSmoothCoeff);
        mPredelay.configure(mSmoothCoeff);
        mMix.configure(mSmoothCoeff);

        const float scale = rate / kTuningRate;
        const unsigned long spread =
                static_cast<unsigned long>(kStereoSpread * scale + 0.5f);
        auto scaled = [scale](int tuning, int ch, unsigned long spr) {
            const unsigned long n =
                    static_cast<unsigned long>(tuning * scale + 0.5f) + (ch ? spr : 0);
            return n < 4 ? 4ul : n;
        };

        mTotal = 0;
        for (int c = 0; c < 2; ++c) {
            for (int k = 0; k < kCombCount; ++k) {
                mCombLen[c][k] = scaled(kCombTuning[k], c, spread);
                mTotal += mCombLen[c][k];
            }
            for (int k = 0; k < kAllpassCount; ++k) {
                mAllpassLen[c][k] = scaled(kAllpassTuning[k], c, spread);
                mTotal += mAllpassLen[c][k];
            }
        }
        mPreLen = static_cast<unsigned long>(kMaxPredelaySec * rate) + 8;
        mTotal += 2 * mPreLen;

        mBuf = new (std::nothrow) float[mTotal];
        if (!mBuf) return false;
        std::memset(mBuf, 0, sizeof(float) * mTotal);

        float* p = mBuf;
        for (int c = 0; c < 2; ++c) {
            for (int k = 0; k < kCombCount; ++k) {
                mComb[c][k] = p;
                p += mCombLen[c][k];
            }
            for (int k = 0; k < kAllpassCount; ++k) {
                mAllpass[c][k] = p;
                p += mAllpassLen[c][k];
            }
        }
        mPre[0] = p;
        p += mPreLen;
        mPre[1] = p;
        return true;
    }

    void activate() {
        std::memset(mBuf, 0, sizeof(float) * mTotal);
        for (int c = 0; c < 2; ++c) {
            for (int k = 0; k < kCombCount; ++k) {
                mCombIdx[c][k] = 0;
                mCombStore[c][k] = 0.0f;
            }
            for (int k = 0; k < kAllpassCount; ++k) mAllpassIdx[c][k] = 0;
        }
        mPreWrite = 0;
        mSnap = true;
    }

    // One channel of the comb bank + allpass chain, advanced by one sample.
    inline float tank(int c, float send, float feedback, float damp1, float damp2) {
        float acc = 0.0f;
        for (int k = 0; k < kCombCount; ++k) {
            float* b = mComb[c][k];
            const unsigned long idx = mCombIdx[c][k];
            const float out = b[idx];
            mCombStore[c][k] = flush(out * damp2 + mCombStore[c][k] * damp1);
            b[idx] = flush(send + mCombStore[c][k] * feedback);
            mCombIdx[c][k] = wrapInc(idx, mCombLen[c][k]);
            acc += out;
        }
        for (int k = 0; k < kAllpassCount; ++k) {
            float* b = mAllpass[c][k];
            const unsigned long idx = mAllpassIdx[c][k];
            const float stored = b[idx];
            b[idx] = flush(acc + stored * kAllpassFeedback);
            acc = stored - acc;
            mAllpassIdx[c][k] = wrapInc(idx, mAllpassLen[c][k]);
        }
        return acc;
    }

    void run(unsigned long count) {
        const AudioPorts io = ports();
        if (!io.connected() || !mBuf) return;

        const float maxPre = static_cast<float>(mPreLen - 2);
        const float sizeTarget = clampf(ctl(kSizePct) * 0.01f, 0.0f, 1.0f);
        const float dampTarget = clampf(ctl(kDampPct) * 0.01f, 0.0f, 1.0f);
        const float preTarget =
                clampf(ctl(kPredelayMs) * 0.001f * mRate, 1.0f, maxPre);
        const float mixTarget = clampf(ctl(kMixPct) * 0.01f, 0.0f, 1.0f);
        snapAll({{&mSize, sizeTarget},
                 {&mDamp, dampTarget},
                 {&mPredelay, preTarget},
                 {&mMix, mixTarget}});

        for (unsigned long done = 0; done < count;) {
            const unsigned long phase = chunkPhase(done);
            const unsigned long n = std::min<unsigned long>(kChunk-phase, count - done);
            const float fn = rampFrames(n);
            // Size and damping are filter coefficients, so chunk rate is enough.
            // Pre-delay and mix ramp per sample, same as the delay's do.
            const float feedback = mSize.step(sizeTarget,phase) * kRoomScale + kRoomOffset;
            const float damp1 = mDamp.step(dampTarget,phase) * kDampScale;
            const float damp2 = 1.0f - damp1;
            float pre = mPredelay.value(phase);
            float mix = mMix.value(phase);
            const float preInc = (mPredelay.step(preTarget,phase) - pre) / fn;
            pre = resumeRamp(pre, preInc, phase);
            const float mixInc = (mMix.step(mixTarget,phase) - mix) / fn;
            mix = resumeRamp(mix, mixInc, phase);

            for (unsigned long i = done; i < done + n; ++i) {
                pre += preInc;
                mix += mixInc;
                const float pd = clampf(pre, 1.0f, maxPre);

                const float l = io.inL[i];
                const float r = io.inR[i];
                const float pl = tapLine(mPre[0], mPreLen, mPreWrite, pd);
                const float pr = tapLine(mPre[1], mPreLen, mPreWrite, pd);
                mPre[0][mPreWrite] = flush(l);
                mPre[1][mPreWrite] = flush(r);
                mPreWrite = wrapInc(mPreWrite, mPreLen);

                const float send = (pl + pr) * kReverbInGain;
                const float wl = tank(0, send, feedback, damp1, damp2);
                const float wr = tank(1, send, feedback, damp1, damp2);
                io.outL[i] = l + (wl - l) * mix;
                io.outR[i] = r + (wr - r) * mix;
            }
            done += n;
        }
    }
};

/*** Chorus ****************************************************************/

// Delay of kChorusBaseMs, swept +/- depth * kChorusSwingMs by a sine LFO. The
// right channel reads a quarter-cycle ahead, which is what opens the image up.
constexpr float kChorusBaseMs = 12.0f;
constexpr float kChorusSwingMs = 7.0f;
constexpr float kChorusMaxSec = 0.05f;
constexpr float kChorusPhaseOffset = 0.25f;

struct Chorus : EffectBase<7> {
    enum Port { kRateHz, kDepthPct, kMixPct, kInL, kInR, kOutL, kOutR };

    float* mBuf = nullptr;  // two channels, mLen frames each, end to end
    unsigned long mLen = 0;
    unsigned long mWrite = 0;
    float mPhase = 0.0f;  // LFO position in cycles, [0, 1)
    Smooth mRateS, mDepth, mMix;

    ~Chorus() { delete[] mBuf; }

    bool init(float rate) {
        initBase(rate);
        mRateS.configure(mSmoothCoeff);
        mDepth.configure(mSmoothCoeff);
        mMix.configure(mSmoothCoeff);
        mLen = static_cast<unsigned long>(kChorusMaxSec * rate) + 8;
        mBuf = new (std::nothrow) float[mLen * 2];
        if (!mBuf) return false;
        std::memset(mBuf, 0, sizeof(float) * mLen * 2);
        return true;
    }

    void activate() {
        std::memset(mBuf, 0, sizeof(float) * mLen * 2);
        mWrite = 0;
        mPhase = 0.0f;
        mSnap = true;
    }

    void run(unsigned long count) {
        const AudioPorts io = ports();
        if (!io.connected() || !mBuf) return;

        const float maxDelay = static_cast<float>(mLen - 2);
        const float base = clampf(kChorusBaseMs * 0.001f * mRate, 1.0f, maxDelay);
        const float swing = kChorusSwingMs * 0.001f * mRate;
        const float rateTarget = clampf(ctl(kRateHz), 0.0f, 20.0f);
        const float depthTarget = clampf(ctl(kDepthPct) * 0.01f, 0.0f, 1.0f);
        const float mixTarget = clampf(ctl(kMixPct) * 0.01f, 0.0f, 1.0f);
        snapAll({{&mRateS, rateTarget}, {&mDepth, depthTarget}, {&mMix, mixTarget}});

        float* bufL = mBuf;
        float* bufR = mBuf + mLen;

        for (unsigned long done = 0; done < count;) {
            const unsigned long phase = chunkPhase(done);
            const unsigned long n = std::min<unsigned long>(kChunk-phase, count - done);
            const float fn = rampFrames(n);
            float depth = mDepth.value(phase);
            float mix = mMix.value(phase);
            const float step = mRateS.step(rateTarget,phase) / mRate;
            const float depthInc = (mDepth.step(depthTarget,phase) - depth) / fn;
            depth = resumeRamp(depth, depthInc, phase);
            const float mixInc = (mMix.step(mixTarget,phase) - mix) / fn;
            mix = resumeRamp(mix, mixInc, phase);

            for (unsigned long i = done; i < done + n; ++i) {
                depth += depthInc;
                mix += mixInc;
                const float dl = clampf(base + swing * depth * std::sin(kTwoPi * mPhase),
                                        1.0f, maxDelay);
                const float dr = clampf(
                        base + swing * depth *
                                       std::sin(kTwoPi * (mPhase + kChorusPhaseOffset)),
                        1.0f, maxDelay);
                mPhase += step;
                if (mPhase >= 1.0f) mPhase -= 1.0f;

                const float l = io.inL[i];
                const float r = io.inR[i];
                const float wl = tapLine(bufL, mLen, mWrite, dl);
                const float wr = tapLine(bufR, mLen, mWrite, dr);
                bufL[mWrite] = flush(l);
                bufR[mWrite] = flush(r);
                io.outL[i] = l + (wl - l) * mix;
                io.outR[i] = r + (wr - r) * mix;
                mWrite = wrapInc(mWrite, mLen);
            }
            done += n;
        }
    }
};

/*** Noise gate ************************************************************/

// Below the open threshold by this much, the gate commits to closing. The
// deadband stops a signal sitting on the threshold from chattering.
constexpr float kGateHysteresis = 0.708f;  // -3 dB
constexpr float kGateDetectRelMs = 10.0f;

struct Gate : EffectBase<8> {
    enum Port {
        kThreshDb, kAttackMs, kHoldMs, kReleaseMs, kInL, kInR, kOutL, kOutR
    };

    float mEnv = 0.0f;    // peak detector, instant attack
    float mGain = 0.0f;   // smoothed gate gain; never steps, so never clicks
    unsigned long mHold = 0;
    bool mOpen = false;
    Smooth mThresh;
    float mSetAttack = -1.0f, mSetRelease = -1.0f;
    float mAttackCoeff = 0.0f, mReleaseCoeff = 0.0f, mDetectCoeff = 0.0f;

    bool init(float rate) {
        initBase(rate);
        mThresh.configure(mSmoothCoeff);
        mDetectCoeff = ballistic(kGateDetectRelMs);
        return true;
    }

    void activate() {
        mEnv = 0.0f;
        mGain = 0.0f;
        mHold = 0;
        mOpen = false;
        mSetAttack = mSetRelease = -1.0f;
        mSnap = true;
    }

    void run(unsigned long count) {
        const AudioPorts io = ports();
        if (!io.connected()) return;

        const float threshTarget = clampf(ctl(kThreshDb), -80.0f, 0.0f);
        const float attackMs = clampf(ctl(kAttackMs), 0.1f, 100.0f);
        const float holdMs = clampf(ctl(kHoldMs), 0.0f, 500.0f);
        const float releaseMs = clampf(ctl(kReleaseMs), 1.0f, 1000.0f);
        snapAll({{&mThresh, threshTarget}});
        if (attackMs != mSetAttack) {
            mAttackCoeff = ballistic(attackMs);
            mSetAttack = attackMs;
        }
        if (releaseMs != mSetRelease) {
            mReleaseCoeff = ballistic(releaseMs);
            mSetRelease = releaseMs;
        }
        const unsigned long holdSamples =
                static_cast<unsigned long>(holdMs * 0.001f * mRate);

        for (unsigned long done = 0; done < count;) {
            const unsigned long phase = chunkPhase(done);
            const unsigned long n = std::min<unsigned long>(kChunk-phase, count - done);
            const float openAt = dbToGain(mThresh.step(threshTarget,phase));
            const float closeAt = openAt * kGateHysteresis;

            for (unsigned long i = done; i < done + n; ++i) {
                const float l = io.inL[i];
                const float r = io.inR[i];
                const float det = std::fmax(std::fabs(l), std::fabs(r));
                mEnv = det > mEnv ? det : flush(det + mDetectCoeff * (mEnv - det));

                if (mEnv >= openAt) {
                    mOpen = true;
                    mHold = holdSamples;
                } else if (mEnv < closeAt) {
                    if (mHold > 0) {
                        --mHold;
                    } else {
                        mOpen = false;
                    }
                }

                const float target = mOpen ? 1.0f : 0.0f;
                const float coeff = target > mGain ? mAttackCoeff : mReleaseCoeff;
                mGain = flush(target + coeff * (mGain - target));
                io.outL[i] = l * mGain;
                io.outR[i] = r * mGain;
            }
            done += n;
        }
    }
};

/*** Limiter ***************************************************************/

// Peak limiter for the master bus. The detector attacks instantly, so the gain
// is already down on the sample that needs it: no lookahead, and no overshoot
// to clip afterwards. Only the recovery is smoothed.
struct Limiter : EffectBase<7> {
    enum Port { kThreshDb, kCeilingDb, kReleaseMs, kInL, kInR, kOutL, kOutR };

    float mEnv = 0.0f;
    Smooth mThresh, mCeiling;
    float mSetRelease = -1.0f;
    float mReleaseCoeff = 0.0f;

    bool init(float rate) {
        initBase(rate);
        mThresh.configure(mSmoothCoeff);
        mCeiling.configure(mSmoothCoeff);
        return true;
    }

    void activate() {
        mEnv = 0.0f;
        mSetRelease = -1.0f;
        mSnap = true;
    }

    void run(unsigned long count) {
        const AudioPorts io = ports();
        if (!io.connected()) return;

        const float threshTarget = clampf(ctl(kThreshDb), -24.0f, 0.0f);
        const float ceilTarget = clampf(ctl(kCeilingDb), -24.0f, 0.0f);
        const float releaseMs = clampf(ctl(kReleaseMs), 1.0f, 1000.0f);
        snapAll({{&mThresh, threshTarget}, {&mCeiling, ceilTarget}});
        if (releaseMs != mSetRelease) {
            mReleaseCoeff = ballistic(releaseMs);
            mSetRelease = releaseMs;
        }

        for (unsigned long done = 0; done < count;) {
            const unsigned long phase = chunkPhase(done);
            const unsigned long n = std::min<unsigned long>(kChunk-phase, count - done);
            const float threshLin = dbToGain(mThresh.step(threshTarget,phase));
            // Threshold maps to ceiling, so lowering the threshold makes the
            // whole signal louder rather than just squashing the top off.
            const float ceilFrom = dbToGain(mCeiling.value(phase));
            const float ceilTo = dbToGain(mCeiling.step(ceilTarget,phase));
            const float ceilInc = (ceilTo - ceilFrom) / rampFrames(n);
            float ceiling = resumeRamp(ceilFrom, ceilInc, phase);

            for (unsigned long i = done; i < done + n; ++i) {
                const float l = io.inL[i];
                const float r = io.inR[i];
                const float det = std::fmax(std::fabs(l), std::fabs(r));
                mEnv = det > mEnv ? det : flush(det + mReleaseCoeff * (mEnv - det));

                float g = ceiling / threshLin;
                if (mEnv > threshLin) g *= threshLin / mEnv;
                // Exact by construction; the clamp only catches a control
                // value that moved mid-chunk.
                io.outL[i] = clampf(l * g, -ceiling, ceiling);
                io.outR[i] = clampf(r * g, -ceiling, ceiling);
                ceiling += ceilInc;
            }
            done += n;
        }
    }
};

/*** Resonant filter *******************************************************/

// Topology-preserving 2-pole state variable filter (Zavalishin / Simper),
// stable for any cutoff and Q the user can dial in, including cutoffs pushed
// at Nyquist, where a naive Chamberlin SVF is not.
struct Filter : EffectBase<7> {
    enum Port { kMode, kCutoffHz, kResonance, kInL, kInR, kOutL, kOutR };

    float mIc1[2] = {0.0f, 0.0f};
    float mIc2[2] = {0.0f, 0.0f};
    Smooth mCutoff, mRes;
    float mSetCutoff = -1.0f, mSetRes = -1.0f;
    float mA1 = 0.0f, mA2 = 0.0f, mA3 = 0.0f, mK = 0.0f;

    bool init(float rate) {
        initBase(rate);
        mCutoff.configure(mSmoothCoeff);
        mRes.configure(mSmoothCoeff);
        return true;
    }

    void activate() {
        mIc1[0] = mIc1[1] = mIc2[0] = mIc2[1] = 0.0f;
        mSetCutoff = mSetRes = -1.0f;
        mSnap = true;
    }

    void setCoeffs(float hz, float q) {
        const float g = std::tan(kPi * hz / mRate);
        mK = 1.0f / q;
        mA1 = 1.0f / (1.0f + g * (g + mK));
        mA2 = g * mA1;
        mA3 = g * mA2;
    }

    inline float process(int ch, float x, bool highPass) {
        const float v3 = x - mIc2[ch];
        const float v1 = mA1 * mIc1[ch] + mA2 * v3;
        const float v2 = mIc2[ch] + mA2 * mIc1[ch] + mA3 * v3;
        mIc1[ch] = flush(2.0f * v1 - mIc1[ch]);
        mIc2[ch] = flush(2.0f * v2 - mIc2[ch]);
        return highPass ? x - mK * v1 - v2 : v2;
    }

    void run(unsigned long count) {
        const AudioPorts io = ports();
        if (!io.connected()) return;

        // 0.49 * rate keeps tan() well short of its pole at Nyquist.
        const float maxHz = 0.49f * mRate;
        const bool highPass = ctl(kMode) >= 0.5f;
        const float cutoffTarget = clampf(ctl(kCutoffHz), 10.0f, maxHz);
        const float resTarget = clampf(ctl(kResonance), 0.5f, 16.0f);
        snapAll({{&mCutoff, cutoffTarget}, {&mRes, resTarget}});

        for (unsigned long done = 0; done < count;) {
            const unsigned long phase = chunkPhase(done);
            const unsigned long n = std::min<unsigned long>(kChunk-phase, count - done);
            const float hz = mCutoff.step(cutoffTarget,phase);
            const float q = mRes.step(resTarget,phase);
            if (hz != mSetCutoff || q != mSetRes) {
                setCoeffs(hz, q);
                mSetCutoff = hz;
                mSetRes = q;
            }

            for (unsigned long i = done; i < done + n; ++i) {
                const float l = io.inL[i];
                const float r = io.inR[i];
                io.outL[i] = process(0, l, highPass);
                io.outR[i] = process(1, r, highPass);
            }
            done += n;
        }
    }
};

// Studio EQ shares its exact biquad coefficients with the response plot.
void configureBand(Biquad& b, int mode, float hz, float gain, float q, float rate) {
    hz = clampf(hz, 20, std::min(20000.f, .475f*rate));
    gain = clampf(gain,-18,18);
    q = clampf(q,.3f,10);
    if (mode==1) b.setLowShelf(hz,gain,rate,q);
    else if (mode==2) b.setHighShelf(hz,gain,rate,q);
    else if (mode==3 || mode==4) {
        float w=kTwoPi*hz/rate, a=std::sin(w)/(2*q), c=std::cos(w);
        float sign=mode==3 ? -1.f : 1.f;
        float v=(1-sign*c)*.5f;
        b.normalise(v,sign*2*v,v,1+a,-2*c,1-a);
    } else b.setPeaking(hz,gain,q,rate);
}

struct StudioEQ : EffectBase<39> {
    Biquad band[7];
    int mode[7];
    bool init(float rate) { initBase(rate); activate(); return true; }
    void activate() { for (int i=0;i<7;i++) { band[i].reset(); mode[i]=-1; } }
    void run(unsigned long count) {
        const auto io=ports();
        if (!io.connected()) return;
        for (int i=0;i<7;i++) {
            int p=i*5;
            int kind=ctl(p)>.5f ? int(ctl(p+1)) : -1;
            if (kind!=mode[i]) band[i].reset();
            mode[i]=kind;
            if (kind>=0) configureBand(band[i],kind,ctl(p+2),ctl(p+3),ctl(p+4),mRate);
        }
        for (unsigned long j=0;j<count;j++) {
            float l=io.inL[j], r=io.inR[j];
            for (int i=0;i<7;i++) if (mode[i]>=0) {
                l=band[i].process(0,l);
                r=band[i].process(1,r);
            }
            io.outL[j]=l;
            io.outR[j]=r;
        }
    }
};

// Stereo-linked high-band detector drives a dynamic high shelf.
struct DeEss : EffectBase<7> {
    Biquad detector, shelf;
    float envelope=0;
    bool init(float rate) { initBase(rate); return true; }
    void activate() { detector.reset(); shelf.reset(); envelope=0; }
    void run(unsigned long count) {
        auto io=ports();
        if (!io.connected()) return;
        float hz=clampf(ctl(0),2500,11500), threshold=ctl(1), range=ctl(2);
        configureBand(detector,3,hz,0,.707f,mRate);
        float attack=ballistic(1), release=ballistic(65);
        for (unsigned long j=0;j<count;j++) {
            float l=io.inL[j],r=io.inR[j];
            float x=std::max(std::abs(detector.process(0,l)),std::abs(detector.process(1,r)));
            envelope=flush(x+(x>envelope ? attack : release)*(envelope-x));
            if ((j+static_cast<unsigned long>(std::max(mRunPhase,0)))%16==0) {
                float reduction=clampf((20*std::log10(std::max(envelope,1e-7f))-threshold)*.75f,0,range);
                shelf.setHighShelf(hz,-reduction,mRate);
            }
            io.outL[j]=shelf.process(0,l);
            io.outR[j]=shelf.process(1,r);
        }
    }
};

// First-order antiderivative antialiasing for tanh. Stable log(cosh(x)).
struct Saturation : EffectBase<6> {
    float prev[2]={}, integral[2]={};
    bool init(float rate) { initBase(rate); return true; }
    void activate() { prev[0]=prev[1]=integral[0]=integral[1]=0; }
    float shape(int ch,float x) {
        float a=std::abs(x);
        float area=a+std::log1p(std::exp(-2*a))-.69314718f;
        float d=x-prev[ch];
        float y=std::abs(d)<.002f ? std::tanh(.5f*(x+prev[ch])) : (area-integral[ch])/d;
        prev[ch]=x;
        integral[ch]=area;
        return clampf(y,-1,1);
    }
    void run(unsigned long count) {
        auto io=ports();
        if (!io.connected()) return;
        float drive=dbToGain(ctl(0)), output=dbToGain(ctl(1));
        for (unsigned long i=0;i<count;i++) {
            io.outL[i]=output*shape(0,drive*io.inL[i]);
            io.outR[i]=output*shape(1,drive*io.inR[i]);
        }
    }
};

// Constant-skirt bandpass biquad helper for dynamic sidechain detectors.
void setBandpass(Biquad& b, float hz, float q, float rate) {
    hz = clampf(hz, 20.f, std::min(20000.f, .475f * rate));
    q = clampf(q, .3f, 16.f);
    const float w0 = kTwoPi * hz / rate;
    const float alpha = std::sin(w0) / (2.f * q);
    const float cw = std::cos(w0);
    b.normalise(alpha, 0.f, -alpha, 1.f + alpha, -2.f * cw, 1.f - alpha);
}

// 2nd-order all-pass helper for phase-aligned Linkwitz-Riley 3-band crossover.
void setAllpass2(Biquad& b, float hz, float rate) {
    hz = clampf(hz, 20.f, std::min(20000.f, .475f * rate));
    const float w0 = kTwoPi * hz / rate;
    const float alpha = std::sin(w0) / kSqrt2;
    const float cw = std::cos(w0);
    b.normalise(1.f - alpha, -2.f * cw, 1.f + alpha, 1.f + alpha, -2.f * cw, 1.f - alpha);
}

// 11: Precision Vocal Dynamic EQ (attenuates or boosts dynamically by momentary band intensity).
struct DynamicEQ : EffectBase<12> {
    enum Port { kFreq, kQ, kMaxGain, kThresh, kAttack, kRelease, kResponse, kOutput,
                kInL, kInR, kOutL, kOutR };
    Biquad mDetect, mFilter;
    Smooth mOutGain;
    float mEnv = 0.f, mDynDb = 0.f;
    float mSetFreq = -1.f, mSetQ = -1.f;

    bool init(float rate) {
        initBase(rate);
        mOutGain.configure(mSmoothCoeff);
        activate();
        return true;
    }
    void activate() {
        mDetect.reset(); mFilter.reset();
        mEnv = 0.f; mDynDb = 0.f;
        mSetFreq = -1.f; mSetQ = -1.f;
        mSnap = true;
    }
    void run(unsigned long count) {
        const auto io = ports();
        if (!io.connected()) return;
        const float freq = clampf(ctl(kFreq), 20.f, std::min(20000.f, .475f * mRate));
        const float q = clampf(ctl(kQ), .4f, 12.f);
        const float maxGain = clampf(ctl(kMaxGain), -18.f, 12.f);
        const float thresh = clampf(ctl(kThresh), -60.f, 0.f);
        const float att = ballistic(clampf(ctl(kAttack), .5f, 100.f));
        const float rel = ballistic(clampf(ctl(kRelease), 10.f, 500.f));
        const float resp = clampf(ctl(kResponse), 0.f, 100.f) * 0.01f;
        const float outTarget = dbToGain(clampf(ctl(kOutput), -12.f, 12.f));
        snapAll({{&mOutGain, outTarget}});
        if (freq != mSetFreq || q != mSetQ) {
            setBandpass(mDetect, freq, q, mRate);
            mSetFreq = freq; mSetQ = q;
        }
        for (unsigned long done = 0; done < count;) {
            const unsigned long phase = chunkPhase(done);
            const unsigned long n = std::min<unsigned long>(kChunk-phase, count - done);
            const float gFrom = mOutGain.value(phase);
            const float gTo = mOutGain.step(outTarget,phase);
            const float gInc = (gTo - gFrom) / rampFrames(n);
            const float envDb = 20.f * std::log10(std::max(mEnv, 1e-7f));
            const float knee = 6.f;
            const float diff = envDb - thresh;
            float over = 0.f;
            if (diff > knee * 0.5f) over = diff;
            else if (diff > -knee * 0.5f) {
                const float t = diff + knee * 0.5f;
                over = (t * t) / (2.f * knee);
            }
            const float amount = clampf((over / 18.f) * (0.25f + 1.5f * resp), 0.f, 1.f);
            const float targetDb = maxGain * amount;
            mDynDb = flush(mDynDb + (targetDb - mDynDb) * 0.35f);
            if (std::fabs(mDynDb) < 0.01f) mFilter.normalise(1, 0, 0, 1, 0, 0);
            else mFilter.setPeaking(freq, mDynDb, q, mRate);

            float g = resumeRamp(gFrom, gInc, phase);
            for (unsigned long i = done; i < done + n; ++i) {
                const float l = io.inL[i], r = io.inR[i];
                const float sc = std::fmax(std::fabs(mDetect.process(0, l)),
                                           std::fabs(mDetect.process(1, r)));
                mEnv = flush(sc + (sc > mEnv ? att : rel) * (mEnv - sc));
                io.outL[i] = mFilter.process(0, l) * g;
                io.outR[i] = mFilter.process(1, r) * g;
                g += gInc;
            }
            done += n;
        }
    }
};

// 12: Adaptive Spectral Resonance Suppressor (16-band prominence-based dynamic notch bank).
// Reduces unusually prominent narrowband resonances relative to local spectral neighborhood
// while preserving broad harmonic character and avoiding dullness/pumping.
struct ResonanceSuppressor : EffectBase<12> {
    enum Port { kIntensity, kMinFreq, kMaxFreq, kSensitivity, kSelectivity,
                kAttack, kRelease, kMaxCut, kInL, kInR, kOutL, kOutR };
    static constexpr int kBands = 16;
    Biquad mDetect[kBands], mCut[kBands];
    float mFreq[kBands]{};
    float mEnv[kBands]{};
    float mCutDb[kBands]{};
    float mSetMin = -1.f, mSetMax = -1.f, mSetSel = -1.f;

    bool init(float rate) {
        initBase(rate);
        activate();
        return true;
    }
    void activate() {
        for (int b = 0; b < kBands; ++b) {
            mDetect[b].reset(); mCut[b].reset();
            mEnv[b] = 0.f; mCutDb[b] = 0.f;
        }
        mSetMin = mSetMax = mSetSel = -1.f;
    }
    void configureGrid(float minHz, float maxHz, float sel) {
        const float lo = clampf(minHz, 80.f, 4000.f);
        const float hi = clampf(std::fmax(maxHz, lo * 2.0f), 1500.f, std::min(16000.f, .45f * mRate));
        const float detQ = 2.4f + 4.0f * sel;
        const float ratio = hi / lo;
        for (int b = 0; b < kBands; ++b) {
            const float t = static_cast<float>(b) / static_cast<float>(kBands - 1);
            mFreq[b] = lo * std::pow(ratio, t);
            setBandpass(mDetect[b], mFreq[b], detQ, mRate);
        }
        mSetMin = minHz; mSetMax = maxHz; mSetSel = sel;
    }
    void run(unsigned long count) {
        const auto io = ports();
        if (!io.connected()) return;
        const float intensity = clampf(ctl(kIntensity), 0.f, 100.f) * 0.01f;
        const float minHz = clampf(ctl(kMinFreq), 80.f, 4000.f);
        const float maxHz = clampf(ctl(kMaxFreq), 1500.f, 16000.f);
        const float sens = clampf(ctl(kSensitivity), 0.f, 100.f) * 0.01f;
        const float sel = clampf(ctl(kSelectivity), 0.f, 100.f) * 0.01f;
        const float attMs = clampf(ctl(kAttack), 1.f, 80.f);
        const float relMs = clampf(ctl(kRelease), 15.f, 400.f);
        const float maxCut = clampf(ctl(kMaxCut), 0.f, 18.f);
        if (minHz != mSetMin || maxHz != mSetMax || sel != mSetSel) {
            configureGrid(minHz, maxHz, sel);
        }
        const float detAtt = ballistic(3.f);
        const float detRel = ballistic(35.f);
        const float cutQ = 2.5f + 6.5f * sel;
        const float chunkMs = (1000.f * kChunk) / mRate;
        const float gainAtt = 1.f - std::exp(-chunkMs / attMs);
        const float gainRel = 1.f - std::exp(-chunkMs / relMs);
        const float promThresh = 10.f - 8.f * sens; // 2..10 dB above local neighborhood

        for (unsigned long done = 0; done < count;) {
            const unsigned long phase = chunkPhase(done);
            const unsigned long n = std::min<unsigned long>(kChunk-phase, count - done);
            float envDb[kBands];
            for (int b = 0; b < kBands; ++b) {
                envDb[b] = 20.f * std::log10(std::max(mEnv[b], 1e-7f));
            }
            float targetCut[kBands]{};
            float sumCut = 0.f;
            for (int b = 0; b < kBands; ++b) {
                if (envDb[b] <= -68.f || intensity <= 0.f || maxCut <= 0.f) continue;
                float neighSum = 0.f;
                int neighCnt = 0;
                for (int d = -3; d <= 3; ++d) {
                    if (d == 0) continue;
                    const int j = b + d;
                    if (j >= 0 && j < kBands) {
                        neighSum += envDb[j];
                        ++neighCnt;
                    }
                }
                const float localAvg = neighCnt > 0 ? neighSum / static_cast<float>(neighCnt) : envDb[b];
                const float prom = envDb[b] - localAvg;
                if (prom > promThresh) {
                    const float c = clampf((prom - promThresh) * (0.35f + 1.35f * intensity), 0.f, maxCut);
                    targetCut[b] = c;
                    sumCut += c;
                }
            }
            // Safeguard against broadband dullness: cap mean cut across the 16-band span.
            const float capTotal = maxCut * static_cast<float>(kBands) * 0.35f;
            const float scale = (sumCut > capTotal && sumCut > 0.f) ? (capTotal / sumCut) : 1.f;
            bool activeBand[kBands]{};
            for (int b = 0; b < kBands; ++b) {
                const float tgt = targetCut[b] * scale;
                const float coeff = tgt > mCutDb[b] ? gainAtt : gainRel;
                if (!phase) mCutDb[b] = flush(mCutDb[b] + coeff * (tgt - mCutDb[b]));
                if (mCutDb[b] > 0.03f) {
                    mCut[b].setPeaking(mFreq[b], -mCutDb[b], cutQ, mRate);
                    activeBand[b] = true;
                } else {
                    mCutDb[b] = 0.f;
                    mCut[b].normalise(1, 0, 0, 1, 0, 0);
                }
            }
            for (unsigned long i = done; i < done + n; ++i) {
                float l = io.inL[i], r = io.inR[i];
                const float mono = 0.5f * (l + r);
                for (int b = 0; b < kBands; ++b) {
                    const float d = std::fabs(mDetect[b].process(0, mono));
                    mEnv[b] = flush(d + (d > mEnv[b] ? detAtt : detRel) * (mEnv[b] - d));
                }
                for (int b = 0; b < kBands; ++b) {
                    if (activeBand[b]) {
                        l = mCut[b].process(0, l);
                        r = mCut[b].process(1, r);
                    }
                }
                io.outL[i] = l;
                io.outR[i] = r;
            }
            done += n;
        }
    }
};

// 13: Harmonic Exciter (Fresh Air-inspired frequency-selective 2x oversampled harmonic sheen
// with dynamic sibilance/harshness protection and automatic gain compensation).
struct HarmonicExciter : EffectBase<9> {
    enum Port { kMidAir, kHighAir, kDrive, kDeHarsh, kOutput, kInL, kInR, kOutL, kOutR };
    Biquad mMidHp, mMidLp, mHighHp, mPostMidLp, mPostHighHp, mSibHp;
    Smooth mOutGain;
    float mPrevMid[2]{}, mPrevHigh[2]{};
    float mDcXMid[2]{}, mDcYMid[2]{};
    float mDcXHigh[2]{}, mDcYHigh[2]{};
    float mSibEnv = 0.f;

    bool init(float rate) {
        initBase(rate);
        mOutGain.configure(mSmoothCoeff);
        configureBand(mMidHp, 3, 1800.f, 0.f, 0.707f, rate);
        configureBand(mMidLp, 4, 5500.f, 0.f, 0.707f, rate);
        configureBand(mHighHp, 3, 5500.f, 0.f, 0.707f, rate);
        configureBand(mPostMidLp, 4, 9500.f, 0.f, 0.707f, rate);
        configureBand(mPostHighHp, 3, 5000.f, 0.f, 0.707f, rate);
        configureBand(mSibHp, 3, 5800.f, 0.f, 0.707f, rate);
        activate();
        return true;
    }
    void activate() {
        mMidHp.reset(); mMidLp.reset(); mHighHp.reset();
        mPostMidLp.reset(); mPostHighHp.reset(); mSibHp.reset();
        for (int c = 0; c < 2; ++c) {
            mPrevMid[c] = mPrevHigh[c] = 0.f;
            mDcXMid[c] = mDcYMid[c] = 0.f;
            mDcXHigh[c] = mDcYHigh[c] = 0.f;
        }
        mSibEnv = 0.f;
        mSnap = true;
    }
    static inline float exciteSample(float x, float drive) {
        const float d = x * drive;
        const float t = std::tanh(d);
        // Subtle 2nd-order even + 3rd-order odd harmonic enrichment.
        return (t + 0.22f * t * t) / std::fmax(1.f, drive * 0.75f);
    }
    inline float shape2x(float x, float& prev, float& dcX, float& dcY, float drive) {
        const float mid = 0.5f * (prev + x);
        prev = flush(x);
        const float y = 0.5f * (exciteSample(mid, drive) + exciteSample(x, drive));
        const float dc = flush(y - dcX + 0.992f * dcY);
        dcX = flush(y);
        dcY = dc;
        return dc;
    }
    void run(unsigned long count) {
        const auto io = ports();
        if (!io.connected()) return;
        const float midAmt = clampf(ctl(kMidAir), 0.f, 100.f) * 0.01f;
        const float highAmt = clampf(ctl(kHighAir), 0.f, 100.f) * 0.01f;
        const float drive = 1.2f + clampf(ctl(kDrive), 0.f, 100.f) * 0.048f;
        const float deHarsh = clampf(ctl(kDeHarsh), 0.f, 100.f) * 0.01f;
        // Automatic loudness compensation prevents artificial brightness from merely sounding louder.
        const float comp = 1.f / (1.f + 0.14f * midAmt + 0.12f * highAmt);
        const float outTarget = dbToGain(clampf(ctl(kOutput), -12.f, 12.f)) * comp;
        snapAll({{&mOutGain, outTarget}});
        const float sibAtt = ballistic(1.5f);
        const float sibRel = ballistic(55.f);

        for (unsigned long done = 0; done < count;) {
            const unsigned long phase = chunkPhase(done);
            const unsigned long n = std::min<unsigned long>(kChunk-phase, count - done);
            const float gFrom = mOutGain.value(phase);
            const float gTo = mOutGain.step(outTarget,phase);
            const float gInc = (gTo - gFrom) / rampFrames(n);
            const float sibDb = 20.f * std::log10(std::max(mSibEnv, 1e-7f));
            const float sibDuck = dbToGain(-clampf((sibDb + 22.f) * 0.65f * deHarsh, 0.f, 9.f));
            const float midGain = midAmt * 0.65f;
            const float highGain = highAmt * 0.70f * sibDuck;

            float g = resumeRamp(gFrom, gInc, phase);
            for (unsigned long i = done; i < done + n; ++i) {
                const float in[2] = {io.inL[i], io.inR[i]};
                const float sib = std::fmax(std::fabs(mSibHp.process(0, in[0])),
                                            std::fabs(mSibHp.process(1, in[1])));
                mSibEnv = flush(sib + (sib > mSibEnv ? sibAtt : sibRel) * (mSibEnv - sib));
                float out[2];
                for (int c = 0; c < 2; ++c) {
                    const float midBand = mMidLp.process(c, mMidHp.process(c, in[c]));
                    const float highBand = mHighHp.process(c, in[c]);
                    const float midEx = mPostMidLp.process(c, shape2x(midBand, mPrevMid[c], mDcXMid[c], mDcYMid[c], drive));
                    const float highEx = mPostHighHp.process(c, shape2x(highBand, mPrevHigh[c], mDcXHigh[c], mDcYHigh[c], drive));
                    out[c] = (in[c] + midGain * midEx + highGain * highEx) * g;
                }
                io.outL[i] = out[0];
                io.outR[i] = out[1];
                g += gInc;
            }
            done += n;
        }
    }
};

// 14: Stereo Vocal Doubler (asymmetric Haas timing + subtle micro-pitch modulation + mono-safe HPF/LPF).
struct VocalDoubler : EffectBase<10> {
    enum Port { kDelayMs, kDetuneCt, kMod, kWidth, kToneHz, kLevel, kInL, kInR, kOutL, kOutR };
    float* mBufL = nullptr;
    float* mBufR = nullptr;
    unsigned long mLen = 0;
    unsigned long mWrite = 0;
    double mPhaseL = 0.0, mPhaseR = 0.37;
    Biquad mHp, mLp;
    Smooth mDelay, mLevel;
    float mSetTone = -1.f;

    ~VocalDoubler() {
        delete[] mBufL;
        delete[] mBufR;
    }
    bool init(float rate) {
        initBase(rate);
        mLen = static_cast<unsigned long>(std::ceil(rate * 0.065f)) + 8;
        mBufL = new (std::nothrow) float[mLen];
        mBufR = new (std::nothrow) float[mLen];
        if (!mBufL || !mBufR) return false;
        mDelay.configure(mSmoothCoeff);
        mLevel.configure(mSmoothCoeff);
        configureBand(mHp, 3, 180.f, 0.f, 0.707f, rate);
        activate();
        return true;
    }
    void activate() {
        if (mBufL) std::memset(mBufL, 0, sizeof(float) * mLen);
        if (mBufR) std::memset(mBufR, 0, sizeof(float) * mLen);
        mWrite = 0;
        mPhaseL = 0.0; mPhaseR = 0.37;
        mHp.reset(); mLp.reset();
        mSetTone = -1.f;
        mSnap = true;
    }
    void run(unsigned long count) {
        const auto io = ports();
        if (!io.connected()) return;
        const float delayTarget = clampf(ctl(kDelayMs), 5.f, 35.f);
        const float detuneCt = clampf(ctl(kDetuneCt), 0.f, 24.f);
        const float modPct = clampf(ctl(kMod), 0.f, 100.f) * 0.01f;
        const float width = clampf(ctl(kWidth), 0.f, 100.f) * 0.01f;
        const float toneHz = clampf(ctl(kToneHz), 2000.f, std::min(16000.f, .475f * mRate));
        const float levelTarget = clampf(ctl(kLevel), 0.f, 100.f) * 0.01f;
        snapAll({{&mDelay, delayTarget}, {&mLevel, levelTarget}});
        if (toneHz != mSetTone) {
            configureBand(mLp, 4, toneHz, 0.f, 0.707f, mRate);
            mSetTone = toneHz;
        }
        // Slow subtle drift (0.28..0.68 Hz) keeps doubles lush without chorusy warble.
        const double incL = (0.28 + 0.34 * modPct) / static_cast<double>(mRate);
        const double incR = (0.37 + 0.39 * modPct) / static_cast<double>(mRate);
        const float maxD = static_cast<float>(mLen - 3);
        // Convert micro-detune (cents) into proportional smooth delay-excursion depth in samples.
        const float excursionMs = (detuneCt / 24.f) * (1.2f + 1.8f * modPct);

        for (unsigned long done = 0; done < count;) {
            const unsigned long phase = chunkPhase(done);
            const unsigned long n = std::min<unsigned long>(kChunk-phase, count - done);
            const float dMs = mDelay.step(delayTarget,phase);
            const float lvFrom = mLevel.value(phase);
            const float lvTo = mLevel.step(levelTarget,phase);
            const float lvInc = (lvTo - lvFrom) / rampFrames(n);
            const float baseL = dMs * 0.82f;
            const float baseR = dMs * 1.18f;

            float lv = resumeRamp(lvFrom, lvInc, phase);
            for (unsigned long i = done; i < done + n; ++i) {
                const float inL = io.inL[i], inR = io.inR[i];
                const float mono = 0.5f * (inL + inR);
                const float modL = std::sin(static_cast<float>(mPhaseL) * kTwoPi);
                const float modR = std::sin(static_cast<float>(mPhaseR) * kTwoPi);
                mPhaseL += incL; if (mPhaseL >= 1.0) mPhaseL -= 1.0;
                mPhaseR += incR; if (mPhaseR >= 1.0) mPhaseR -= 1.0;

                const float tapL = clampf((baseL + excursionMs * modL) * 0.001f * mRate, 1.f, maxD);
                const float tapR = clampf((baseR + excursionMs * modR) * 0.001f * mRate, 1.f, maxD);
                const float rawL = tapLine(mBufL, mLen, mWrite, tapL);
                const float rawR = tapLine(mBufR, mLen, mWrite, tapR);
                mBufL[mWrite] = flush(mono);
                mBufR[mWrite] = flush(mono);
                mWrite = wrapInc(mWrite, mLen);

                // Shape doubled voices (180 Hz HPF + Tone LPF) for mono-safe low-end & crisp center.
                const float dL = mLp.process(0, mHp.process(0, rawL));
                const float dR = mLp.process(1, mHp.process(1, rawR));
                const float mid = 0.5f * (dL + dR);
                const float side = 0.5f * (dL - dR);
                const float wideL = mid * (1.f - 0.55f * width) + side * (0.4f + 1.1f * width);
                const float wideR = mid * (1.f - 0.55f * width) - side * (0.4f + 1.1f * width);
                const float blend = lv * 0.72f;
                io.outL[i] = inL + blend * wideL;
                io.outR[i] = inR + blend * wideR;
                lv += lvInc;
            }
            done += n;
        }
    }
};

// 15: Zero-latency Vocal-Tract Formant Shaper (shifts perceived F1/F2/F3/F4 vocal resonance
// darker/fuller or lighter/more intimate without altering fundamental pitch or timing).
struct FormantShifter : EffectBase<8> {
    enum Port { kShiftSt, kCharacter, kWarmth, kOutput, kInL, kInR, kOutL, kOutR };
    Biquad mF[6], mWarm;
    Smooth mShift, mChar, mWarmDb, mOutGain;

    bool init(float rate) {
        initBase(rate);
        mShift.configure(mSmoothCoeff);
        mChar.configure(mSmoothCoeff);
        mWarmDb.configure(mSmoothCoeff);
        mOutGain.configure(mSmoothCoeff);
        activate();
        return true;
    }
    void activate() {
        for (int i = 0; i < 6; ++i) mF[i].reset();
        mWarm.reset();
        mSnap = true;
    }
    void run(unsigned long count) {
        const auto io = ports();
        if (!io.connected()) return;
        const float shiftTarget = clampf(ctl(kShiftSt), -6.f, 6.f);
        const float charTarget = clampf(ctl(kCharacter), 0.f, 100.f) * 0.01f;
        const float warmTarget = clampf(ctl(kWarmth), -6.f, 6.f);
        const float outTarget = dbToGain(clampf(ctl(kOutput), -12.f, 12.f));
        snapAll({{&mShift, shiftTarget}, {&mChar, charTarget},
                 {&mWarmDb, warmTarget}, {&mOutGain, outTarget}});

        for (unsigned long done = 0; done < count;) {
            const unsigned long phase = chunkPhase(done);
            const unsigned long n = std::min<unsigned long>(kChunk-phase, count - done);
            const float st = mShift.step(shiftTarget,phase);
            const float ch = mChar.step(charTarget,phase);
            const float wm = mWarmDb.step(warmTarget,phase);
            const float gFrom = mOutGain.value(phase);
            const float gTo = mOutGain.step(outTarget,phase);
            const float gInc = (gTo - gFrom) / rampFrames(n);

            const float ratio = std::pow(2.f, st / 12.f);
            const float depth = (std::fabs(st) / 6.f) * (4.8f + 5.2f * ch);
            const bool active = depth > 0.02f;
            if (active) {
                // Complementary vocal-tract spectral warp across F1 (550), F2 (1550), F3 (2900) Hz:
                // cut original formant centers gently and lift target shifted centers.
                constexpr float baseF[3] = {550.f, 1550.f, 2900.f};
                constexpr float qVal[3] = {1.6f, 2.0f, 2.2f};
                for (int k = 0; k < 3; ++k) {
                    const float shifted = clampf(baseF[k] * ratio, 140.f, std::min(12000.f, .42f * mRate));
                    mF[2 * k].setPeaking(baseF[k], -depth * 0.65f, qVal[k], mRate);
                    mF[2 * k + 1].setPeaking(shifted, depth * 0.75f, qVal[k], mRate);
                }
            }
            const bool warmOn = std::fabs(wm) > 0.02f;
            if (warmOn) mWarm.setLowShelf(280.f, wm, mRate, 0.707f);

            float g = resumeRamp(gFrom, gInc, phase);
            for (unsigned long i = done; i < done + n; ++i) {
                float l = io.inL[i], r = io.inR[i];
                if (active) {
                    for (int k = 0; k < 6; ++k) {
                        l = mF[k].process(0, l);
                        r = mF[k].process(1, r);
                    }
                }
                if (warmOn) {
                    l = mWarm.process(0, l);
                    r = mWarm.process(1, r);
                }
                io.outL[i] = l * g;
                io.outR[i] = r * g;
                g += gInc;
            }
            done += n;
        }
    }
};

// 16: 3-Band Phase-Coherent Linkwitz-Riley Multiband Dynamics Compressor.
struct MultibandComp : EffectBase<16> {
    enum Port { kLowXo, kHighXo, kLowThresh, kLowRatio, kLowGain,
                kMidThresh, kMidRatio, kMidGain, kHighThresh, kHighRatio, kHighGain, kOutput,
                kInL, kInR, kOutL, kOutR };
    // LR4 = two cascaded Butterworth 2nd-order sections (Q = 0.7071).
    Biquad mLoLp1, mLoLp2, mLoHp1, mLoHp2;
    Biquad mHiLp1, mHiLp2, mHiHp1, mHiHp2;
    Biquad mLoAp; // phase-aligns Low band with High crossover
    float mEnv[3]{};
    Smooth mBandGain[3], mOutGain;
    float mSetLo = -1.f, mSetHi = -1.f;

    bool init(float rate) {
        initBase(rate);
        for (int b = 0; b < 3; ++b) mBandGain[b].configure(mSmoothCoeff);
        mOutGain.configure(mSmoothCoeff);
        activate();
        return true;
    }
    void activate() {
        mLoLp1.reset(); mLoLp2.reset(); mLoHp1.reset(); mLoHp2.reset();
        mHiLp1.reset(); mHiLp2.reset(); mHiHp1.reset(); mHiHp2.reset();
        mLoAp.reset();
        mEnv[0] = mEnv[1] = mEnv[2] = 0.f;
        mSetLo = mSetHi = -1.f;
        mSnap = true;
    }
    void configureXover(float lo, float hi) {
        configureBand(mLoLp1, 4, lo, 0.f, 0.70710678f, mRate);
        configureBand(mLoLp2, 4, lo, 0.f, 0.70710678f, mRate);
        configureBand(mLoHp1, 3, lo, 0.f, 0.70710678f, mRate);
        configureBand(mLoHp2, 3, lo, 0.f, 0.70710678f, mRate);
        configureBand(mHiLp1, 4, hi, 0.f, 0.70710678f, mRate);
        configureBand(mHiLp2, 4, hi, 0.f, 0.70710678f, mRate);
        configureBand(mHiHp1, 3, hi, 0.f, 0.70710678f, mRate);
        configureBand(mHiHp2, 3, hi, 0.f, 0.70710678f, mRate);
        setAllpass2(mLoAp, hi, mRate);
        mSetLo = lo; mSetHi = hi;
    }
    static inline float compGain(float env, float threshDb, float ratio) {
        if (ratio <= 1.001f) return 1.f;
        const float envDb = 20.f * std::log10(std::max(env, 1e-7f));
        const float over = envDb - threshDb;
        if (over <= 0.f) return 1.f;
        const float redDb = over * (1.f - 1.f / ratio);
        return dbToGain(-clampf(redDb, 0.f, 24.f));
    }
    void run(unsigned long count) {
        const auto io = ports();
        if (!io.connected()) return;
        const float lo = clampf(ctl(kLowXo), 80.f, 600.f);
        const float hi = clampf(std::fmax(ctl(kHighXo), lo * 2.f), 1200.f, std::min(8000.f, .42f * mRate));
        if (lo != mSetLo || hi != mSetHi) configureXover(lo, hi);

        const float thresh[3] = {clampf(ctl(kLowThresh), -48.f, 0.f),
                                 clampf(ctl(kMidThresh), -48.f, 0.f),
                                 clampf(ctl(kHighThresh), -48.f, 0.f)};
        const float ratio[3] = {clampf(ctl(kLowRatio), 1.f, 10.f),
                                clampf(ctl(kMidRatio), 1.f, 10.f),
                                clampf(ctl(kHighRatio), 1.f, 10.f)};
        const float gTarget[3] = {dbToGain(clampf(ctl(kLowGain), -12.f, 12.f)),
                                  dbToGain(clampf(ctl(kMidGain), -12.f, 12.f)),
                                  dbToGain(clampf(ctl(kHighGain), -12.f, 12.f))};
        const float outTarget = dbToGain(clampf(ctl(kOutput), -12.f, 12.f));
        snapAll({{&mBandGain[0], gTarget[0]}, {&mBandGain[1], gTarget[1]},
                 {&mBandGain[2], gTarget[2]}, {&mOutGain, outTarget}});
        const float att[3] = {ballistic(12.f), ballistic(6.f), ballistic(3.f)};
        const float rel[3] = {ballistic(130.f), ballistic(85.f), ballistic(55.f)};

        for (unsigned long done = 0; done < count;) {
            const unsigned long phase = chunkPhase(done);
            const unsigned long n = std::min<unsigned long>(kChunk-phase, count - done);
            const float bg[3] = {mBandGain[0].step(gTarget[0],phase),
                                 mBandGain[1].step(gTarget[1],phase),
                                 mBandGain[2].step(gTarget[2],phase)};
            const float outFrom = mOutGain.value(phase);
            const float outTo = mOutGain.step(outTarget,phase);
            const float outInc = (outTo - outFrom) / rampFrames(n);
            float og = resumeRamp(outFrom, outInc, phase);

            for (unsigned long i = done; i < done + n; ++i) {
                const float inL = io.inL[i], inR = io.inR[i];
                // LR4 low/mid+high split, then LR4 mid/high split + all-pass on low band.
                const float lowL = mLoAp.process(0, mLoLp2.process(0, mLoLp1.process(0, inL)));
                const float lowR = mLoAp.process(1, mLoLp2.process(1, mLoLp1.process(1, inR)));
                const float mhL = mLoHp2.process(0, mLoHp1.process(0, inL));
                const float mhR = mLoHp2.process(1, mLoHp1.process(1, inR));
                const float midL = mHiLp2.process(0, mHiLp1.process(0, mhL));
                const float midR = mHiLp2.process(1, mHiLp1.process(1, mhR));
                const float hiL = mHiHp2.process(0, mHiHp1.process(0, mhL));
                const float hiR = mHiHp2.process(1, mHiHp1.process(1, mhR));

                const float det[3] = {std::fmax(std::fabs(lowL), std::fabs(lowR)),
                                      std::fmax(std::fabs(midL), std::fabs(midR)),
                                      std::fmax(std::fabs(hiL), std::fabs(hiR))};
                float cg[3];
                for (int b = 0; b < 3; ++b) {
                    mEnv[b] = flush(det[b] + (det[b] > mEnv[b] ? att[b] : rel[b]) * (mEnv[b] - det[b]));
                    cg[b] = compGain(mEnv[b], thresh[b], ratio[b]) * bg[b];
                }
                io.outL[i] = (lowL * cg[0] + midL * cg[1] + hiL * cg[2]) * og;
                io.outR[i] = (lowR * cg[0] + midR * cg[1] + hiR * cg[2]) * og;
                og += outInc;
            }
            done += n;
        }
    }
};

/*** Third-party upstream DSP integrations (Airwindows MIT & DaisySP MIT) ***/

// 1. Airwindows Drive (MIT, commit 2b01569)
struct AwDrive : EffectBase<7> {
    airwindows::DriveCore mCore;

    bool init(float rate) {
        initBase(rate);
        mCore.setSampleRate(rate);
        return true;
    }
    void activate() {
        mSnap = true;
        mCore.reset();
    }
    void run(unsigned long count) {
        const AudioPorts io = ports();
        if (!io.connected() || count == 0) return;
        const double drive = clampf(ctl(0), 0.0f, 100.0f) * 0.01;
        const double hp = clampf(ctl(1), 0.0f, 100.0f) * 0.01;
        const double outLvl = clampf(ctl(2), 0.0f, 100.0f) * 0.01;
        mCore.process(io.inL, io.inR, io.outL, io.outR, static_cast<int>(count), drive, hp, outLvl, 1.0);
    }
};

// 2. Airwindows Density3 (MIT, commit 2b01569)
struct AwDensity3 : EffectBase<7> {
    airwindows::Density3Core mCore;

    bool init(float rate) {
        initBase(rate);
        mCore.setSampleRate(rate);
        return true;
    }
    void activate() {
        mSnap = true;
        mCore.reset();
    }
    void run(unsigned long count) {
        const AudioPorts io = ports();
        if (!io.connected() || count == 0) return;
        // Upstream display range is (A * 5.0) - 1.0 in [-1.0, +4.0].
        const double A = (clampf(ctl(0), -1.0f, 4.0f) + 1.0) * 0.2;
        const double hp = clampf(ctl(1), 0.0f, 100.0f) * 0.01;
        const double outLvl = clampf(ctl(2), 0.0f, 100.0f) * 0.01;
        mCore.process(io.inL, io.inR, io.outL, io.outR, static_cast<int>(count), A, hp, outLvl, 1.0);
    }
};

// 3. Airwindows Galactic (MIT, commit 2b01569)
struct AwGalactic : EffectBase<9> {
    airwindows::GalacticCore mCore;

    bool init(float rate) {
        initBase(rate);
        mCore.setSampleRate(rate);
        return true;
    }
    void activate() {
        mSnap = true;
        mCore.reset();
    }
    void run(unsigned long count) {
        const AudioPorts io = ports();
        if (!io.connected() || count == 0) return;
        const double replace = clampf(ctl(0), 0.0f, 100.0f) * 0.01;
        const double bright = clampf(ctl(1), 0.0f, 100.0f) * 0.01;
        const double detune = clampf(ctl(2), 0.0f, 100.0f) * 0.01;
        const double bigness = clampf(ctl(3), 0.0f, 100.0f) * 0.01;
        const double outGain = dbToGain(clampf(ctl(4), -24.0f, 6.0f));
        mCore.process(io.inL, io.inR, io.outL, io.outR, static_cast<int>(count),
                      replace, bright, detune, bigness, 1.0, outGain);
    }
};

// 4. Airwindows GalacticVibe (MIT, commit 2b01569)
struct AwGalacticVibe : EffectBase<6> {
    airwindows::GalacticVibeCore mCore;

    bool init(float rate) {
        initBase(rate);
        mCore.setSampleRate(rate);
        return true;
    }
    void activate() {
        mSnap = true;
        mCore.reset();
    }
    void run(unsigned long count) {
        const AudioPorts io = ports();
        if (!io.connected() || count == 0) return;
        const double drift = clampf(ctl(0), 0.0f, 100.0f) * 0.01;
        const double outGain = dbToGain(clampf(ctl(1), -12.0f, 6.0f));
        mCore.process(io.inL, io.inR, io.outL, io.outR, static_cast<int>(count), drift, 1.0, outGain);
    }
};

// 5. DaisySP Chorus (MIT, commit 2c72eaf) — dual ChorusEngine with stereo width
struct DspChorus : EffectBase<10> {
    daisysp::ChorusEngine mEngineL;
    daisysp::ChorusEngine mEngineR;

    bool init(float rate) {
        initBase(rate);
        activate();
        return true;
    }
    void activate() {
        mSnap = true;
        mEngineL.Init(mRate);
        mEngineR.Init(mRate);
    }
    void run(unsigned long count) {
        const AudioPorts io = ports();
        if (!io.connected() || count == 0) return;
        const float lfoHz = clampf(ctl(0), 0.1f, 10.0f);
        const float depth = clampf(ctl(1), 0.0f, 100.0f) * 0.01f;
        // Clamp delay safely below DaisySP's 2400-sample line across 32k..96k sample rates.
        const float maxSafeMs = std::min(32.0f, (2100.0f / std::max(mRate, 8000.0f)) * 1000.0f);
        const float delayMs = clampf(ctl(2), 0.5f, maxSafeMs);
        const float fb = clampf(ctl(3), 0.0f, 85.0f) * 0.01f;
        const float width = clampf(ctl(4), 0.0f, 100.0f) * 0.01f;
        const float outGain = dbToGain(clampf(ctl(5), -12.0f, 6.0f));

        mEngineL.SetDelayMs(delayMs);
        mEngineR.SetDelayMs(std::min(delayMs * 1.12f, maxSafeMs));
        mEngineL.SetLfoFreq(lfoHz);
        mEngineR.SetLfoFreq(lfoHz * 1.07f);
        mEngineL.SetLfoDepth(depth);
        mEngineR.SetLfoDepth(depth);
        mEngineL.SetFeedback(fb);
        mEngineR.SetFeedback(fb);

        const float keep = 0.5f + 0.5f * width;
        const float cross = 0.5f - 0.5f * width;
        for (unsigned long i = 0; i < count; ++i) {
            const float xL = std::isfinite(io.inL[i]) ? clampf(io.inL[i], -4.0f, 4.0f) : 0.0f;
            const float xR = std::isfinite(io.inR[i]) ? clampf(io.inR[i], -4.0f, 4.0f) : 0.0f;
            const float yL = mEngineL.Process(xL);
            const float yR = mEngineR.Process(xR);
            io.outL[i] = flush((yL * keep + yR * cross) * outGain);
            io.outR[i] = flush((yR * keep + yL * cross) * outGain);
        }
    }
};

// 6. DaisySP Decimator (MIT, commit 2c72eaf)
struct DspDecimator : EffectBase<8> {
    daisysp::Decimator mDecL;
    daisysp::Decimator mDecR;

    bool init(float rate) {
        initBase(rate);
        activate();
        return true;
    }
    void activate() {
        mSnap = true;
        mDecL.Init();
        mDecR.Init();
        // Explicitly initialize bits_to_crush_ (not zeroed in upstream Init()).
        mDecL.SetBitcrushFactor(0.0f);
        mDecR.SetBitcrushFactor(0.0f);
    }
    void run(unsigned long count) {
        const AudioPorts io = ports();
        if (!io.connected() || count == 0) return;
        const float ds = clampf(ctl(0), 0.0f, 100.0f) * 0.01f;
        const float bc = clampf(ctl(1), 0.0f, 95.0f) * 0.01f;
        const bool smooth = ctl(2) >= 0.5f;
        const float outGain = dbToGain(clampf(ctl(3), -24.0f, 6.0f));

        mDecL.SetDownsampleFactor(ds);
        mDecR.SetDownsampleFactor(ds);
        mDecL.SetBitcrushFactor(bc);
        mDecR.SetBitcrushFactor(bc);
        mDecL.SetSmoothCrushing(smooth);
        mDecR.SetSmoothCrushing(smooth);

        for (unsigned long i = 0; i < count; ++i) {
            const float xL = std::isfinite(io.inL[i]) ? clampf(io.inL[i], -4.0f, 4.0f) : 0.0f;
            const float xR = std::isfinite(io.inR[i]) ? clampf(io.inR[i], -4.0f, 4.0f) : 0.0f;
            io.outL[i] = flush(mDecL.Process(xL) * outGain);
            io.outR[i] = flush(mDecR.Process(xR) * outGain);
        }
    }
};

/*** Descriptors ***********************************************************/

constexpr LADSPA_PortDescriptor kCtlIn = LADSPA_PORT_INPUT | LADSPA_PORT_CONTROL;
constexpr LADSPA_PortDescriptor kAudioIn = LADSPA_PORT_INPUT | LADSPA_PORT_AUDIO;
constexpr LADSPA_PortDescriptor kAudioOut = LADSPA_PORT_OUTPUT | LADSPA_PORT_AUDIO;

constexpr LADSPA_PortRangeHintDescriptor kBounded =
        LADSPA_HINT_BOUNDED_BELOW | LADSPA_HINT_BOUNDED_ABOVE;
constexpr LADSPA_PortRangeHintDescriptor kBoundedLog = kBounded | LADSPA_HINT_LOGARITHMIC;

// Ranges are chosen so the LADSPA default rules land on the intended value: a
// logarithmic 125..8000 Hz port with DEFAULT_MIDDLE is 1 kHz.
const LADSPA_PortDescriptor kEq3Ports[Eq3::kPortCount] = {
        kCtlIn, kCtlIn, kCtlIn, kCtlIn, kAudioIn, kAudioIn, kAudioOut, kAudioOut};
const char* const kEq3PortNames[Eq3::kPortCount] = {
        "Low (dB)", "Mid (dB)", "Mid Freq (Hz)", "High (dB)",
        "Input L", "Input R", "Output L", "Output R"};
const LADSPA_PortRangeHint kEq3Hints[Eq3::kPortCount] = {
        {kBounded | LADSPA_HINT_DEFAULT_0, -24.0f, 24.0f},
        {kBounded | LADSPA_HINT_DEFAULT_0, -24.0f, 24.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 125.0f, 8000.0f},
        {kBounded | LADSPA_HINT_DEFAULT_0, -24.0f, 24.0f},
        {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

const LADSPA_PortDescriptor kCompPorts[Comp::kPortCount] = {
        kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn,
        kAudioIn, kAudioIn, kAudioOut, kAudioOut};
const char* const kCompPortNames[Comp::kPortCount] = {
        "Threshold (dB)", "Ratio (:1)", "Attack (ms)", "Release (ms)", "Makeup (dB)",
        "Input L", "Input R", "Output L", "Output R"};
const LADSPA_PortRangeHint kCompHints[Comp::kPortCount] = {
        {kBounded | LADSPA_HINT_DEFAULT_HIGH, -60.0f, 0.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 1.0f, 16.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 1.0f, 100.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 10.0f, 1000.0f},
        {kBounded | LADSPA_HINT_DEFAULT_0, 0.0f, 24.0f},
        {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

const LADSPA_PortDescriptor kDelayPorts[Delay::kPortCount] = {
        kCtlIn, kCtlIn, kCtlIn, kAudioIn, kAudioIn, kAudioOut, kAudioOut};
const char* const kDelayPortNames[Delay::kPortCount] = {
        "Time (ms)", "Feedback (%)", "Mix (%)",
        "Input L", "Input R", "Output L", "Output R"};
const LADSPA_PortRangeHint kDelayHints[Delay::kPortCount] = {
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 20.0f, 2000.0f},
        {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 95.0f},
        {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 100.0f},
        {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

const LADSPA_PortDescriptor kReverbPorts[Reverb::kPortCount] = {
        kCtlIn, kCtlIn, kCtlIn, kCtlIn, kAudioIn, kAudioIn, kAudioOut, kAudioOut};
const char* const kReverbPortNames[Reverb::kPortCount] = {
        "Size (%)", "Damping (%)", "Pre-delay (ms)", "Mix (%)",
        "Input L", "Input R", "Output L", "Output R"};
const LADSPA_PortRangeHint kReverbHints[Reverb::kPortCount] = {
        {kBounded | LADSPA_HINT_DEFAULT_MIDDLE, 0.0f, 100.0f},
        {kBounded | LADSPA_HINT_DEFAULT_MIDDLE, 0.0f, 100.0f},
        {kBounded | LADSPA_HINT_DEFAULT_0, 0.0f, 200.0f},
        {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 100.0f},
        {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

const LADSPA_PortDescriptor kChorusPorts[Chorus::kPortCount] = {
        kCtlIn, kCtlIn, kCtlIn, kAudioIn, kAudioIn, kAudioOut, kAudioOut};
const char* const kChorusPortNames[Chorus::kPortCount] = {
        "Rate (Hz)", "Depth (%)", "Mix (%)",
        "Input L", "Input R", "Output L", "Output R"};
const LADSPA_PortRangeHint kChorusHints[Chorus::kPortCount] = {
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 0.05f, 10.0f},
        {kBounded | LADSPA_HINT_DEFAULT_MIDDLE, 0.0f, 100.0f},
        {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 100.0f},
        {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

const LADSPA_PortDescriptor kGatePorts[Gate::kPortCount] = {
        kCtlIn, kCtlIn, kCtlIn, kCtlIn, kAudioIn, kAudioIn, kAudioOut, kAudioOut};
const char* const kGatePortNames[Gate::kPortCount] = {
        "Threshold (dB)", "Attack (ms)", "Hold (ms)", "Release (ms)",
        "Input L", "Input R", "Output L", "Output R"};
const LADSPA_PortRangeHint kGateHints[Gate::kPortCount] = {
        {kBounded | LADSPA_HINT_DEFAULT_LOW, -80.0f, 0.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_LOW, 0.1f, 100.0f},
        {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 500.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 10.0f, 1000.0f},
        {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

// Threshold and ceiling both default to 0 dB: out of the box the limiter is a
// transparent brick wall that only ever stops the master clipping.
const LADSPA_PortDescriptor kLimiterPorts[Limiter::kPortCount] = {
        kCtlIn, kCtlIn, kCtlIn, kAudioIn, kAudioIn, kAudioOut, kAudioOut};
const char* const kLimiterPortNames[Limiter::kPortCount] = {
        "Threshold (dB)", "Ceiling (dB)", "Release (ms)",
        "Input L", "Input R", "Output L", "Output R"};
const LADSPA_PortRangeHint kLimiterHints[Limiter::kPortCount] = {
        {kBounded | LADSPA_HINT_DEFAULT_0, -24.0f, 0.0f},
        {kBounded | LADSPA_HINT_DEFAULT_0, -24.0f, 0.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 1.0f, 1000.0f},
        {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

// Mode is an INTEGER port rather than TOGGLED: LADSPA forbids combining
// TOGGLED with bounds, and the UI renders every control port off its bounds.
const LADSPA_PortDescriptor kFilterPorts[Filter::kPortCount] = {
        kCtlIn, kCtlIn, kCtlIn, kAudioIn, kAudioIn, kAudioOut, kAudioOut};
const char* const kFilterPortNames[Filter::kPortCount] = {
        "Mode (0=LP 1=HP)", "Cutoff (Hz)", "Resonance (Q)",
        "Input L", "Input R", "Output L", "Output R"};
const LADSPA_PortRangeHint kFilterHints[Filter::kPortCount] = {
        {kBounded | LADSPA_HINT_INTEGER | LADSPA_HINT_DEFAULT_0, 0.0f, 1.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_MAXIMUM, 20.0f, 20000.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_MINIMUM, 0.707f, 16.0f},
        {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

#define BAND_P kCtlIn,kCtlIn,kCtlIn,kCtlIn,kCtlIn
#define BAND_N "Enabled","Type","Frequency (Hz)","Gain (dB)","Q"
#define BAND_H {kBounded|LADSPA_HINT_INTEGER|LADSPA_HINT_DEFAULT_1,0,1}, {kBounded|LADSPA_HINT_INTEGER|LADSPA_HINT_DEFAULT_0,0,4}, {kBoundedLog|LADSPA_HINT_DEFAULT_440,20,20000}, {kBounded|LADSPA_HINT_DEFAULT_0,-18,18}, {kBoundedLog|LADSPA_HINT_DEFAULT_1,.3f,10}
const LADSPA_PortDescriptor eqP[]={BAND_P,BAND_P,BAND_P,BAND_P,BAND_P,BAND_P,BAND_P,kAudioIn,kAudioIn,kAudioOut,kAudioOut};
const char* const eqN[]={BAND_N,BAND_N,BAND_N,BAND_N,BAND_N,BAND_N,BAND_N,"In L","In R","Out L","Out R"};
const LADSPA_PortRangeHint eqH[]={BAND_H,BAND_H,BAND_H,BAND_H,BAND_H,BAND_H,BAND_H,{},{},{},{}};
#undef BAND_P
#undef BAND_N
#undef BAND_H
const LADSPA_PortDescriptor essP[]={kCtlIn,kCtlIn,kCtlIn,kAudioIn,kAudioIn,kAudioOut,kAudioOut};
const char* const essN[]={"Frequency (Hz)","Threshold (dB)","Range (dB)","In L","In R","Out L","Out R"};
const LADSPA_PortRangeHint essH[]={{kBounded|LADSPA_HINT_DEFAULT_MIDDLE,2500,11500},{kBounded|LADSPA_HINT_DEFAULT_MIDDLE,-54,-6},{kBounded|LADSPA_HINT_DEFAULT_MIDDLE,0,16},{},{},{},{}};
const LADSPA_PortDescriptor satP[]={kCtlIn,kCtlIn,kAudioIn,kAudioIn,kAudioOut,kAudioOut};
const char* const satN[]={"Drive (dB)","Output (dB)","In L","In R","Out L","Out R"};
const LADSPA_PortRangeHint satH[]={{kBounded|LADSPA_HINT_DEFAULT_LOW,0,24},{kBounded|LADSPA_HINT_DEFAULT_HIGH,-24,0},{},{},{},{}};

const LADSPA_PortDescriptor kDynEqPorts[DynamicEQ::kPortCount] = {
        kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn,
        kAudioIn, kAudioIn, kAudioOut, kAudioOut};
const char* const kDynEqNames[DynamicEQ::kPortCount] = {
        "Frequency (Hz)", "Q", "Max Gain (dB)", "Threshold (dB)",
        "Attack (ms)", "Release (ms)", "Response (%)", "Output (dB)",
        "In L", "In R", "Out L", "Out R"};
const LADSPA_PortRangeHint kDynEqHints[DynamicEQ::kPortCount] = {
        {kBoundedLog | LADSPA_HINT_DEFAULT_HIGH, 20.0f, 20000.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 0.4f, 12.0f},
        {kBounded | LADSPA_HINT_DEFAULT_0, -18.0f, 12.0f},
        {kBounded | LADSPA_HINT_DEFAULT_MIDDLE, -60.0f, 0.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 0.5f, 100.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 10.0f, 500.0f},
        {kBounded | LADSPA_HINT_DEFAULT_MIDDLE, 0.0f, 100.0f},
        {kBounded | LADSPA_HINT_DEFAULT_0, -12.0f, 12.0f},
        {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

const LADSPA_PortDescriptor kSoothePorts[ResonanceSuppressor::kPortCount] = {
        kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn,
        kAudioIn, kAudioIn, kAudioOut, kAudioOut};
const char* const kSootheNames[ResonanceSuppressor::kPortCount] = {
        "Intensity (%)", "Min Freq (Hz)", "Max Freq (Hz)", "Sensitivity (%)",
        "Selectivity (%)", "Attack (ms)", "Release (ms)", "Max Cut (dB)",
        "In L", "In R", "Out L", "Out R"};
const LADSPA_PortRangeHint kSootheHints[ResonanceSuppressor::kPortCount] = {
        {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 100.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_LOW, 80.0f, 4000.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_HIGH, 1500.0f, 16000.0f},
        {kBounded | LADSPA_HINT_DEFAULT_MIDDLE, 0.0f, 100.0f},
        {kBounded | LADSPA_HINT_DEFAULT_MIDDLE, 0.0f, 100.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 1.0f, 80.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 15.0f, 400.0f},
        {kBounded | LADSPA_HINT_DEFAULT_MIDDLE, 0.0f, 18.0f},
        {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

const LADSPA_PortDescriptor kAirPorts[HarmonicExciter::kPortCount] = {
        kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn,
        kAudioIn, kAudioIn, kAudioOut, kAudioOut};
const char* const kAirNames[HarmonicExciter::kPortCount] = {
        "Mid Air (%)", "High Air (%)", "Harmonic Drive (%)", "De-Harsh (%)", "Output (dB)",
        "In L", "In R", "Out L", "Out R"};
const LADSPA_PortRangeHint kAirHints[HarmonicExciter::kPortCount] = {
        {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 100.0f},
        {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 100.0f},
        {kBounded | LADSPA_HINT_DEFAULT_MIDDLE, 0.0f, 100.0f},
        {kBounded | LADSPA_HINT_DEFAULT_MIDDLE, 0.0f, 100.0f},
        {kBounded | LADSPA_HINT_DEFAULT_0, -12.0f, 12.0f},
        {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

const LADSPA_PortDescriptor kDoublerPorts[VocalDoubler::kPortCount] = {
        kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn,
        kAudioIn, kAudioIn, kAudioOut, kAudioOut};
const char* const kDoublerNames[VocalDoubler::kPortCount] = {
        "Delay (ms)", "Detune (ct)", "Modulation (%)", "Width (%)", "Tone (Hz)", "Double Level (%)",
        "In L", "In R", "Out L", "Out R"};
const LADSPA_PortRangeHint kDoublerHints[VocalDoubler::kPortCount] = {
        {kBounded | LADSPA_HINT_DEFAULT_MIDDLE, 5.0f, 35.0f},
        {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 24.0f},
        {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 100.0f},
        {kBounded | LADSPA_HINT_DEFAULT_HIGH, 0.0f, 100.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 2000.0f, 16000.0f},
        {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 100.0f},
        {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

const LADSPA_PortDescriptor kFormantPorts[FormantShifter::kPortCount] = {
        kCtlIn, kCtlIn, kCtlIn, kCtlIn,
        kAudioIn, kAudioIn, kAudioOut, kAudioOut};
const char* const kFormantNames[FormantShifter::kPortCount] = {
        "Formant Shift (st)", "Character (%)", "Warmth (dB)", "Output (dB)",
        "In L", "In R", "Out L", "Out R"};
const LADSPA_PortRangeHint kFormantHints[FormantShifter::kPortCount] = {
        {kBounded | LADSPA_HINT_DEFAULT_0, -6.0f, 6.0f},
        {kBounded | LADSPA_HINT_DEFAULT_MIDDLE, 0.0f, 100.0f},
        {kBounded | LADSPA_HINT_DEFAULT_0, -6.0f, 6.0f},
        {kBounded | LADSPA_HINT_DEFAULT_0, -12.0f, 12.0f},
        {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

const LADSPA_PortDescriptor kMbCompPorts[MultibandComp::kPortCount] = {
        kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn,
        kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn,
        kAudioIn, kAudioIn, kAudioOut, kAudioOut};
const char* const kMbCompNames[MultibandComp::kPortCount] = {
        "Low Xover (Hz)", "High Xover (Hz)",
        "Low Thresh (dB)", "Low Ratio (:1)", "Low Gain (dB)",
        "Mid Thresh (dB)", "Mid Ratio (:1)", "Mid Gain (dB)",
        "High Thresh (dB)", "High Ratio (:1)", "High Gain (dB)",
        "Output (dB)", "In L", "In R", "Out L", "Out R"};
const LADSPA_PortRangeHint kMbCompHints[MultibandComp::kPortCount] = {
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 80.0f, 600.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 1200.0f, 8000.0f},
        {kBounded | LADSPA_HINT_DEFAULT_HIGH, -48.0f, 0.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_LOW, 1.0f, 10.0f},
        {kBounded | LADSPA_HINT_DEFAULT_0, -12.0f, 12.0f},
        {kBounded | LADSPA_HINT_DEFAULT_HIGH, -48.0f, 0.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_LOW, 1.0f, 10.0f},
        {kBounded | LADSPA_HINT_DEFAULT_0, -12.0f, 12.0f},
        {kBounded | LADSPA_HINT_DEFAULT_HIGH, -48.0f, 0.0f},
        {kBoundedLog | LADSPA_HINT_DEFAULT_LOW, 1.0f, 10.0f},
        {kBounded | LADSPA_HINT_DEFAULT_0, -12.0f, 12.0f},
        {kBounded | LADSPA_HINT_DEFAULT_0, -12.0f, 12.0f},
        {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

template <class T>
LADSPA_Handle instantiateEffect(const LADSPA_Descriptor*, unsigned long rate) {
    T* self = new (std::nothrow) T();
    if (!self) return nullptr;
    if (!self->init(static_cast<float>(rate))) {
        delete self;
        return nullptr;
    }
    return self;
}

template <class T>
void connectEffectPort(LADSPA_Handle handle, unsigned long port, LADSPA_Data* data) {
    if (port < T::kPortCount) static_cast<T*>(handle)->mPort[port] = data;
}

template <class T>
void activateEffect(LADSPA_Handle handle) {
    static_cast<T*>(handle)->activate();
}

template <class T>
void runEffect(LADSPA_Handle handle, unsigned long count) {
    static_cast<T*>(handle)->run(count);
}

template <class T>
void cleanupEffect(LADSPA_Handle handle) {
    delete static_cast<T*>(handle);
}

template <class T>
LADSPA_Descriptor describe(unsigned long id, const char* label, const char* name,
                           const LADSPA_PortDescriptor* ports,
                           const char* const* portNames,
                           const LADSPA_PortRangeHint* hints) {
    LADSPA_Descriptor d = {};
    static BuiltinClock clock{[](LADSPA_Handle handle, int phase) { static_cast<T*>(handle)->mRunPhase = phase; }};
    d.ImplementationData = &clock;
    d.UniqueID = id;
    d.Label = label;
    d.Properties = LADSPA_PROPERTY_HARD_RT_CAPABLE;
    d.Name = name;
    d.Maker = "PAW";
    d.Copyright = "GPL-3.0-or-later";
    d.PortCount = T::kPortCount;
    d.PortDescriptors = ports;
    d.PortNames = portNames;
    d.PortRangeHints = hints;
    d.instantiate = &instantiateEffect<T>;
    d.connect_port = &connectEffectPort<T>;
    d.activate = &activateEffect<T>;
    d.run = &runEffect<T>;
    d.cleanup = &cleanupEffect<T>;
    return d;
}

}  // namespace

const LADSPA_Descriptor* pawBuiltinDescriptor(unsigned long index) {
    // IDs are local to the built-in set; nothing dlopens these, so they need
    // no registration with the LADSPA ID authority.
    static const LADSPA_Descriptor kEq3 = describe<Eq3>(
            0xD0B01, "paw_eq3", "PAW 3-Band EQ",
            kEq3Ports, kEq3PortNames, kEq3Hints);
    static const LADSPA_Descriptor kComp = describe<Comp>(
            0xD0B02, "paw_comp", "PAW Compressor",
            kCompPorts, kCompPortNames, kCompHints);
    static const LADSPA_Descriptor kDelay = describe<Delay>(
            0xD0B03, "paw_delay", "PAW Delay",
            kDelayPorts, kDelayPortNames, kDelayHints);
    static const LADSPA_Descriptor kReverb = describe<Reverb>(
            0xD0B04, "paw_reverb", "PAW Reverb",
            kReverbPorts, kReverbPortNames, kReverbHints);
    static const LADSPA_Descriptor kChorus = describe<Chorus>(
            0xD0B05, "paw_chorus", "PAW Chorus",
            kChorusPorts, kChorusPortNames, kChorusHints);
    static const LADSPA_Descriptor kGate = describe<Gate>(
            0xD0B06, "paw_gate", "PAW Noise Gate",
            kGatePorts, kGatePortNames, kGateHints);
    static const LADSPA_Descriptor kLimiter = describe<Limiter>(
            0xD0B07, "paw_limiter", "PAW Limiter",
            kLimiterPorts, kLimiterPortNames, kLimiterHints);
    static const LADSPA_Descriptor kFilter = describe<Filter>(
            0xD0B08, "paw_filter", "PAW Filter",
            kFilterPorts, kFilterPortNames, kFilterHints);

    static const auto eq=describe<StudioEQ>(0xD0B09,"nos_eq7","7-band Parametric EQ",eqP,eqN,eqH);
    static const auto ess=describe<DeEss>(0xD0B0A,"nos_ess","De-esser",essP,essN,essH);
    static const auto sat=describe<Saturation>(0xD0B0B,"nos_sat","Saturation",satP,satN,satH);
    static const auto dyneq=describe<DynamicEQ>(0xD0B0C,"nos_dyneq","Dynamic EQ",kDynEqPorts,kDynEqNames,kDynEqHints);
    static const auto soothe=describe<ResonanceSuppressor>(0xD0B0D,"nos_soothe","Resonance Suppressor",kSoothePorts,kSootheNames,kSootheHints);
    static const auto air=describe<HarmonicExciter>(0xD0B0E,"nos_air","Harmonic Exciter",kAirPorts,kAirNames,kAirHints);
    static const auto doubler=describe<VocalDoubler>(0xD0B0F,"nos_doubler","Vocal Doubler",kDoublerPorts,kDoublerNames,kDoublerHints);
    static const auto formant=describe<FormantShifter>(0xD0B10,"nos_formant","Formant Shifter",kFormantPorts,kFormantNames,kFormantHints);
    static const auto mbcomp=describe<MultibandComp>(0xD0B11,"nos_mbcomp","Multiband Dynamics",kMbCompPorts,kMbCompNames,kMbCompHints);

    static const LADSPA_PortDescriptor kAwDrivePorts[AwDrive::kPortCount] = {
            kCtlIn, kCtlIn, kCtlIn, kAudioIn, kAudioIn, kAudioOut, kAudioOut};
    static const char* const kAwDriveNames[AwDrive::kPortCount] = {
            "Drive (%)", "Highpass (%)", "Output (%)", "Input L", "Input R", "Output L", "Output R"};
    static const LADSPA_PortRangeHint kAwDriveHints[AwDrive::kPortCount] = {
            {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 100.0f},
            {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 100.0f},
            {kBounded | LADSPA_HINT_DEFAULT_HIGH, 0.0f, 100.0f},
            {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

    static const LADSPA_PortDescriptor kAwDensity3Ports[AwDensity3::kPortCount] = {
            kCtlIn, kCtlIn, kCtlIn, kAudioIn, kAudioIn, kAudioOut, kAudioOut};
    static const char* const kAwDensity3Names[AwDensity3::kPortCount] = {
            "Density", "Highpass (%)", "Output (%)", "Input L", "Input R", "Output L", "Output R"};
    static const LADSPA_PortRangeHint kAwDensity3Hints[AwDensity3::kPortCount] = {
            {kBounded | LADSPA_HINT_DEFAULT_1, -1.0f, 4.0f},
            {kBounded | LADSPA_HINT_DEFAULT_0, 0.0f, 100.0f},
            {kBounded | LADSPA_HINT_DEFAULT_HIGH, 0.0f, 100.0f},
            {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

    static const LADSPA_PortDescriptor kAwGalacticPorts[AwGalactic::kPortCount] = {
            kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn, kAudioIn, kAudioIn, kAudioOut, kAudioOut};
    static const char* const kAwGalacticNames[AwGalactic::kPortCount] = {
            "Replace (%)", "Brightness (%)", "Detune (%)", "Bigness (%)", "Output (dB)",
            "Input L", "Input R", "Output L", "Output R"};
    static const LADSPA_PortRangeHint kAwGalacticHints[AwGalactic::kPortCount] = {
            {kBounded | LADSPA_HINT_DEFAULT_HIGH, 0.0f, 100.0f},
            {kBounded | LADSPA_HINT_DEFAULT_MIDDLE, 0.0f, 100.0f},
            {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 100.0f},
            {kBounded | LADSPA_HINT_DEFAULT_MIDDLE, 0.0f, 100.0f},
            {kBounded | LADSPA_HINT_DEFAULT_0, -24.0f, 6.0f},
            {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

    static const LADSPA_PortDescriptor kAwGalVibePorts[AwGalacticVibe::kPortCount] = {
            kCtlIn, kCtlIn, kAudioIn, kAudioIn, kAudioOut, kAudioOut};
    static const char* const kAwGalVibeNames[AwGalacticVibe::kPortCount] = {
            "Drift (%)", "Output (dB)", "Input L", "Input R", "Output L", "Output R"};
    static const LADSPA_PortRangeHint kAwGalVibeHints[AwGalacticVibe::kPortCount] = {
            {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 100.0f},
            {kBounded | LADSPA_HINT_DEFAULT_0, -12.0f, 6.0f},
            {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

    static const LADSPA_PortDescriptor kDspChorusPorts[DspChorus::kPortCount] = {
            kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn, kCtlIn,
            kAudioIn, kAudioIn, kAudioOut, kAudioOut};
    static const char* const kDspChorusNames[DspChorus::kPortCount] = {
            "LFO Rate (Hz)", "LFO Depth (%)", "Delay (ms)", "Feedback (%)",
            "Stereo Width (%)", "Output (dB)", "Input L", "Input R", "Output L", "Output R"};
    static const LADSPA_PortRangeHint kDspChorusHints[DspChorus::kPortCount] = {
            {kBoundedLog | LADSPA_HINT_DEFAULT_LOW, 0.1f, 10.0f},
            {kBounded | LADSPA_HINT_DEFAULT_MIDDLE, 0.0f, 100.0f},
            {kBoundedLog | LADSPA_HINT_DEFAULT_MIDDLE, 0.5f, 32.0f},
            {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 85.0f},
            {kBounded | LADSPA_HINT_DEFAULT_HIGH, 0.0f, 100.0f},
            {kBounded | LADSPA_HINT_DEFAULT_0, -12.0f, 6.0f},
            {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

    static const LADSPA_PortDescriptor kDspDecPorts[DspDecimator::kPortCount] = {
            kCtlIn, kCtlIn, kCtlIn, kCtlIn, kAudioIn, kAudioIn, kAudioOut, kAudioOut};
    static const char* const kDspDecNames[DspDecimator::kPortCount] = {
            "Downsample (%)", "Bitcrush (%)", "Smooth Crush", "Output (dB)",
            "Input L", "Input R", "Output L", "Output R"};
    static const LADSPA_PortRangeHint kDspDecHints[DspDecimator::kPortCount] = {
            {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 100.0f},
            {kBounded | LADSPA_HINT_DEFAULT_LOW, 0.0f, 95.0f},
            {kBounded | LADSPA_HINT_TOGGLED | LADSPA_HINT_DEFAULT_1, 0.0f, 1.0f},
            {kBounded | LADSPA_HINT_DEFAULT_0, -24.0f, 6.0f},
            {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}, {0, 0.0f, 0.0f}};

    static const auto awDrive = describe<AwDrive>(0xD0B12, "aw_drive", "Airwindows Drive", kAwDrivePorts, kAwDriveNames, kAwDriveHints);
    static const auto awDensity3 = describe<AwDensity3>(0xD0B13, "aw_density3", "Airwindows Density3", kAwDensity3Ports, kAwDensity3Names, kAwDensity3Hints);
    static const auto awGalactic = describe<AwGalactic>(0xD0B14, "aw_galactic", "Airwindows Galactic", kAwGalacticPorts, kAwGalacticNames, kAwGalacticHints);
    static const auto awGalVibe = describe<AwGalacticVibe>(0xD0B15, "aw_galactic_vibe", "Airwindows GalacticVibe", kAwGalVibePorts, kAwGalVibeNames, kAwGalVibeHints);
    static const auto dspChorus = describe<DspChorus>(0xD0B16, "dsp_chorus", "DaisySP Chorus", kDspChorusPorts, kDspChorusNames, kDspChorusHints);
    static const auto dspDecimator = describe<DspDecimator>(0xD0B17, "dsp_decimator", "DaisySP Decimator", kDspDecPorts, kDspDecNames, kDspDecHints);

    switch (index) {
        case 0: return &kEq3;
        case 1: return &kComp;
        case 2: return &kDelay;
        case 3: return &kReverb;
        case 4: return &kChorus;
        case 5: return &kGate;
        case 6: return &kLimiter;
        case 7: return &kFilter;
        case 8: return &eq;
        case 9: return &ess;
        case 10: return &sat;
        case 11: return &dyneq;
        case 12: return &soothe;
        case 13: return &air;
        case 14: return &doubler;
        case 15: return &formant;
        case 16: return &mbcomp;
        case 17: return &awDrive;
        case 18: return &awDensity3;
        case 19: return &awGalactic;
        case 20: return &awGalVibe;
        case 21: return &dspChorus;
        case 22: return &dspDecimator;
        default: return nullptr;
    }
}

float compressorGain(LADSPA_Handle h) {
    return static_cast<Comp*>(h)->reduction.load(std::memory_order_relaxed);
}

void eqCurve(const float* values, float rate, float* db, int count) {
    Biquad filters[7];
    for (int b=0;b<7;b++) {
        auto v=values+b*5;
        if (v[0]>.5f) configureBand(filters[b],int(v[1]),v[2],v[3],v[4],rate);
    }
    for (int i=0;i<count;i++) {
        double hz=20*std::pow(1000.,double(i)/(count-1));
        auto z=std::polar(1.,-double(kTwoPi)*hz/rate);
        double gain=1;
        for (auto& b:filters) {
            auto num=double(b.mB0)+z*(double(b.mB1)+z*double(b.mB2));
            auto den=1.+z*(double(b.mA1)+z*double(b.mA2));
            gain*=std::abs(num/den);
        }
        db[i]=20*std::log10(std::max(1e-9,gain));
    }
}
