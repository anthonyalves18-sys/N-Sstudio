// Host-side sanity check for the built-in LADSPA effects. No Android, no Oboe.
//
//   g++ -O2 -std=c++17 -Wall -Wextra -Iapp/src/main/cpp tools/effects_sanity.cpp
//       app/src/main/cpp/effects/BuiltinEffects.cpp -o /tmp/fx_sanity && /tmp/fx_sanity
//
// (one line; wrapped here for readability)
//
// Exits nonzero if any check fails.

#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <random>
#include <vector>

#include "effects/BuiltinEffects.h"

namespace {

int gFailures = 0;

__attribute__((format(printf, 2, 3)))
void check(bool ok, const char* fmt, ...) {
    char msg[256];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof msg, fmt, ap);
    va_end(ap);
    printf("%s  %s\n", ok ? "PASS" : "FAIL", msg);
    if (!ok) ++gFailures;
}

// The LADSPA v1.1 default rules, exactly as the header specifies them. The
// app's parameter UI has to do the same thing, so exercising it here keeps the
// descriptors honest.
float defaultOf(const LADSPA_PortRangeHint& h, unsigned long rate) {
    const LADSPA_PortRangeHintDescriptor hd = h.HintDescriptor;
    float lo = h.LowerBound;
    float hi = h.UpperBound;
    if (LADSPA_IS_HINT_SAMPLE_RATE(hd)) {
        lo *= static_cast<float>(rate);
        hi *= static_cast<float>(rate);
    }
    const bool log = LADSPA_IS_HINT_LOGARITHMIC(hd) && lo > 0.0f && hi > 0.0f;
    auto blend = [&](float a, float b) {
        return log ? std::exp(std::log(lo) * a + std::log(hi) * b) : lo * a + hi * b;
    };

    float v = 0.0f;
    if (LADSPA_IS_HINT_DEFAULT_MINIMUM(hd)) v = lo;
    else if (LADSPA_IS_HINT_DEFAULT_LOW(hd)) v = blend(0.75f, 0.25f);
    else if (LADSPA_IS_HINT_DEFAULT_MIDDLE(hd)) v = blend(0.5f, 0.5f);
    else if (LADSPA_IS_HINT_DEFAULT_HIGH(hd)) v = blend(0.25f, 0.75f);
    else if (LADSPA_IS_HINT_DEFAULT_MAXIMUM(hd)) v = hi;
    else if (LADSPA_IS_HINT_DEFAULT_0(hd)) v = 0.0f;
    else if (LADSPA_IS_HINT_DEFAULT_1(hd)) v = 1.0f;
    else if (LADSPA_IS_HINT_DEFAULT_100(hd)) v = 100.0f;
    else if (LADSPA_IS_HINT_DEFAULT_440(hd)) v = 440.0f;
    if (LADSPA_IS_HINT_INTEGER(hd)) v = std::round(v);
    return v;
}

bool isControlIn(const LADSPA_Descriptor* d, unsigned long p) {
    return LADSPA_IS_PORT_CONTROL(d->PortDescriptors[p]) &&
           LADSPA_IS_PORT_INPUT(d->PortDescriptors[p]);
}

// Instantiates one plugin, holds its control values, and drives audio through
// it in host-sized blocks (re-connecting the audio ports per block, which the
// LADSPA contract allows).
class Fx {
public:
    Fx(const LADSPA_Descriptor* d, unsigned long rate) : mDesc(d), mCtl(d->PortCount, 0.0f) {
        mHandle = d->instantiate(d, rate);
        if (!mHandle) return;
        for (unsigned long p = 0; p < d->PortCount; ++p) {
            if (isControlIn(d, p)) {
                mCtl[p] = defaultOf(d->PortRangeHints[p], rate);
                d->connect_port(mHandle, p, &mCtl[p]);
            } else if (LADSPA_IS_PORT_AUDIO(d->PortDescriptors[p])) {
                (LADSPA_IS_PORT_INPUT(d->PortDescriptors[p]) ? mAudioIn : mAudioOut)
                        .push_back(p);
            }
        }
    }

    ~Fx() {
        if (!mHandle) return;
        if (mDesc->deactivate) mDesc->deactivate(mHandle);
        mDesc->cleanup(mHandle);
    }

    Fx(const Fx&) = delete;
    Fx& operator=(const Fx&) = delete;

    bool valid() const { return mHandle != nullptr && mAudioIn.size() == 2 && mAudioOut.size() == 2; }
    void set(unsigned long port, float v) { mCtl[port] = v; }

    void activate() {
        if (mDesc->activate) mDesc->activate(mHandle);
    }

    void process(const float* inL, const float* inR, float* outL, float* outR,
                 size_t frames, size_t block) {
        for (size_t off = 0; off < frames; off += block) {
            const size_t n = std::min(block, frames - off);
            mDesc->connect_port(mHandle, mAudioIn[0], const_cast<float*>(inL) + off);
            mDesc->connect_port(mHandle, mAudioIn[1], const_cast<float*>(inR) + off);
            mDesc->connect_port(mHandle, mAudioOut[0], outL + off);
            mDesc->connect_port(mHandle, mAudioOut[1], outR + off);
            mDesc->run(mHandle, n);
        }
    }

    LADSPA_Handle handle() const { return mHandle; }

private:
    const LADSPA_Descriptor* mDesc;
    LADSPA_Handle mHandle = nullptr;
    std::vector<float> mCtl;
    std::vector<unsigned long> mAudioIn, mAudioOut;
};

std::vector<float> sine(size_t frames, float hz, float rate, float amp) {
    std::vector<float> v(frames);
    for (size_t i = 0; i < frames; ++i)
        v[i] = amp * std::sin(2.0f * 3.14159265f * hz * static_cast<float>(i) / rate);
    return v;
}

float rms(const std::vector<float>& v, size_t from, size_t to) {
    double acc = 0.0;
    for (size_t i = from; i < to; ++i) acc += static_cast<double>(v[i]) * v[i];
    return static_cast<float>(std::sqrt(acc / static_cast<double>(to - from)));
}

float peak(const std::vector<float>& v, size_t from, size_t to) {
    float p = 0.0f;
    for (size_t i = from; i < to; ++i) p = std::fmax(p, std::fabs(v[i]));
    return p;
}

bool allFinite(const std::vector<float>& v) {
    for (float x : v)
        if (!std::isfinite(x)) return false;
    return true;
}

float maxDiff(const std::vector<float>& a, const std::vector<float>& b) {
    float m = 0.0f;
    for (size_t i = 0; i < a.size(); ++i) m = std::fmax(m, std::fabs(a[i] - b[i]));
    return m;
}

// Largest sample-to-sample jump. A gain that steps instead of ramping shows up
// here as a discontinuity the input never had.
float maxStep(const std::vector<float>& v, size_t from, size_t to) {
    float m = 0.0f;
    for (size_t i = from + 1; i < to; ++i) m = std::fmax(m, std::fabs(v[i] - v[i - 1]));
    return m;
}

// White noise normalised to an exact peak amplitude, so tests that care about a
// signal sitting just under a threshold can rely on it.
std::vector<float> noiseBuf(size_t frames, float amp, unsigned seed) {
    std::vector<float> v(frames);
    std::mt19937 rng(seed);
    std::normal_distribution<float> d(0.0f, 1.0f);
    for (auto& x : v) x = d(rng);
    const float p = peak(v, 0, frames);
    for (auto& x : v) x *= amp / p;
    return v;
}

// dB gain of a steady tone measured over the tail, after the filter settles.
float toneGainDb(const LADSPA_Descriptor* d, unsigned long rate,
                 const std::vector<std::pair<unsigned long, float>>& params, float hz) {
    const size_t frames = rate / 2;
    const std::vector<float> in = sine(frames, hz, static_cast<float>(rate), 0.25f);
    std::vector<float> outL(frames, 0.0f), outR(frames, 0.0f);
    Fx fx(d, rate);
    for (const auto& p : params) fx.set(p.first, p.second);
    fx.activate();
    fx.process(in.data(), in.data(), outL.data(), outR.data(), frames, 128);
    const size_t from = frames / 2;
    const float ref = rms(in, from, frames);
    const float got = rms(outL, from, frames);
    return 20.0f * std::log10(std::fmax(got, 1e-12f) / ref);
}

void printPortTable() {
    for (unsigned long i = 0; i < kPawBuiltinCount; ++i) {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(i);
        printf("\n%s  [%s]  id=0x%lX  ports=%lu\n", d->Name, d->Label, d->UniqueID,
               d->PortCount);
        for (unsigned long p = 0; p < d->PortCount; ++p) {
            const LADSPA_PortDescriptor pd = d->PortDescriptors[p];
            const LADSPA_PortRangeHint& h = d->PortRangeHints[p];
            const char* kind = LADSPA_IS_PORT_CONTROL(pd)
                                       ? "control in"
                                       : (LADSPA_IS_PORT_INPUT(pd) ? "audio in   " : "audio out  ");
            if (isControlIn(d, p)) {
                printf("  [%lu] %-15s %s  %9.2f .. %9.2f  default %8.2f%s\n", p,
                       d->PortNames[p], kind, h.LowerBound, h.UpperBound,
                       defaultOf(h, 48000), LADSPA_IS_HINT_LOGARITHMIC(h.HintDescriptor)
                                                    ? "  (log)" : "");
            } else {
                printf("  [%lu] %-15s %s\n", p, d->PortNames[p], kind);
            }
        }
    }
    printf("\n");
}

void testDescriptors() {
    check(pawBuiltinDescriptor(kPawBuiltinCount) == nullptr,
          "descriptor index %lu returns nullptr", kPawBuiltinCount);
    check(pawBuiltinDescriptor(99) == nullptr, "descriptor index 99 returns nullptr");

    for (unsigned long i = 0; i < kPawBuiltinCount; ++i) {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(i);
        if (!d) {
            check(false, "descriptor %lu is non-null", i);
            continue;
        }
        unsigned ain = 0, aout = 0, cin = 0;
        bool hintsOk = true;
        for (unsigned long p = 0; p < d->PortCount; ++p) {
            const LADSPA_PortDescriptor pd = d->PortDescriptors[p];
            if (LADSPA_IS_PORT_AUDIO(pd)) {
                LADSPA_IS_PORT_INPUT(pd) ? ++ain : ++aout;
            } else if (isControlIn(d, p)) {
                ++cin;
                const LADSPA_PortRangeHint& h = d->PortRangeHints[p];
                const float def = defaultOf(h, 48000);
                if (!LADSPA_IS_HINT_BOUNDED_BELOW(h.HintDescriptor) ||
                    !LADSPA_IS_HINT_BOUNDED_ABOVE(h.HintDescriptor) ||
                    !LADSPA_IS_HINT_HAS_DEFAULT(h.HintDescriptor) ||
                    def < h.LowerBound || def > h.UpperBound || !d->PortNames[p][0]) {
                    hintsOk = false;
                }
            }
        }
        check(ain == 2 && aout == 2, "%s: 2 audio in / 2 audio out (got %u/%u)", d->Label,
              ain, aout);
        check(hintsOk, "%s: all %u control ports bounded, named and defaulted", d->Label,
              cin);
        check(LADSPA_IS_HARD_RT_CAPABLE(d->Properties) &&
                      !LADSPA_IS_INPLACE_BROKEN(d->Properties),
              "%s: hard-RT capable, in-place supported", d->Label);
        check(d->instantiate && d->connect_port && d->run && d->cleanup,
              "%s: mandatory entry points present", d->Label);
    }
}

void testRobustness() {
    std::mt19937 rng(7);
    std::normal_distribution<float> noise(0.0f, 0.3f);

    for (unsigned long rate : {32000u, 44100u, 48000u, 96000u}) {
        const size_t frames = rate / 4;
        std::vector<float> nL(frames), nR(frames), silence(frames, 0.0f);
        for (size_t i = 0; i < frames; ++i) {
            nL[i] = noise(rng);
            nR[i] = noise(rng);
        }

        for (unsigned long i = 0; i < kPawBuiltinCount; ++i) {
            const LADSPA_Descriptor* d = pawBuiltinDescriptor(i);
            bool ok = true;
            for (size_t block : {1u, 37u, 64u, 1024u}) {
                std::vector<float> outL(frames, 0.0f), outR(frames, 0.0f);
                Fx fx(d, rate);
                if (!fx.valid()) {
                    ok = false;
                    break;
                }
                fx.activate();
                fx.process(nL.data(), nR.data(), outL.data(), outR.data(), frames, block);
                ok = ok && allFinite(outL) && allFinite(outR);
                // Silence straight after loud noise: must decay clean, no NaN
                // and no denormal-fed garbage.
                fx.process(silence.data(), silence.data(), outL.data(), outR.data(), frames,
                           block);
                ok = ok && allFinite(outL) && allFinite(outR);
            }
            check(ok, "%s @ %lu Hz: noise + silence finite at blocks 1/37/64/1024", d->Label,
                  rate);
        }
    }
}

void testStudio() {
    const auto eq=pawBuiltinDescriptor(8);
    for (int rate : {44100,48000}) {
        for (int type=0;type<5;type++) {
            float settings[35]={1.f,float(type),2000,6.f,.707f};
            float db[181];
            eqCurve(settings,rate,db,181);
            for (int i:{60,120,162}) {
                float hz=20*std::pow(1000.,i/180.);
                float measured=toneGainDb(eq,rate,{{1,float(type)},{2,2000},{3,6},{4,.707f}},hz);
                check(std::abs(db[i]-measured)<.15f,"EQ type %d at %.0f Hz graph %.2f vs measured %.2f",type,hz,db[i],measured);
            }
            if (type==0) check(std::abs(db[120]-6)<.02,"bell at centre +6 dB");
            if (type==3) check(db[60]<-35,"HP rejects low frequencies");
            if (type==4) check(db[162]<-25,"LP rejects highs");
        }
        check(std::abs(toneGainDb(eq,rate,{{30,0},{33,15}},440))<.01,"band 7 bypass");
        check(toneGainDb(pawBuiltinDescriptor(9),rate,{},10000)<-5,"de-esser controls sibilant tone");
        check(std::abs(toneGainDb(pawBuiltinDescriptor(9),rate,{},200))<.1,"de-esser spares 200 Hz");
        check(toneGainDb(pawBuiltinDescriptor(10),rate,{{0,24},{1,0}},440)<15,"hot saturation bounded");
    }
}

void testEq() {
    const LADSPA_Descriptor* d = pawBuiltinDescriptor(0);
    enum { kLowDb, kMidDb, kMidHz, kHighDb };

    const float lowBoost100 = toneGainDb(d, 48000, {{kLowDb, 12.0f}}, 100.0f);
    const float lowBoost8k = toneGainDb(d, 48000, {{kLowDb, 12.0f}}, 8000.0f);
    check(lowBoost100 > 9.0f, "EQ +12 dB low shelf: 100 Hz gain %+.2f dB (> +9)", lowBoost100);
    check(std::fabs(lowBoost8k) < 0.5f, "EQ +12 dB low shelf: 8 kHz gain %+.2f dB (|.| < 0.5)",
          lowBoost8k);

    const float highBoost8k = toneGainDb(d, 48000, {{kHighDb, 12.0f}}, 8000.0f);
    const float highBoost100 = toneGainDb(d, 48000, {{kHighDb, 12.0f}}, 100.0f);
    check(highBoost8k > 9.0f, "EQ +12 dB high shelf: 8 kHz gain %+.2f dB (> +9)", highBoost8k);
    check(std::fabs(highBoost100) < 0.5f,
          "EQ +12 dB high shelf: 100 Hz gain %+.2f dB (|.| < 0.5)", highBoost100);

    const float cut100 = toneGainDb(d, 48000, {{kLowDb, -12.0f}}, 100.0f);
    check(cut100 < -9.0f, "EQ -12 dB low shelf: 100 Hz gain %+.2f dB (< -9)", cut100);

    const float midOn = toneGainDb(d, 48000, {{kMidDb, 12.0f}, {kMidHz, 1000.0f}}, 1000.0f);
    const float midOff = toneGainDb(d, 48000, {{kMidDb, 12.0f}, {kMidHz, 1000.0f}}, 100.0f);
    check(std::fabs(midOn - 12.0f) < 0.5f, "EQ +12 dB mid @1 kHz: 1 kHz gain %+.2f dB", midOn);
    check(std::fabs(midOff) < 1.0f, "EQ +12 dB mid @1 kHz: 100 Hz gain %+.2f dB", midOff);

    // Flat EQ must be transparent: identical coefficients top and bottom.
    const size_t frames = 8192;
    std::mt19937 rng(11);
    std::normal_distribution<float> noise(0.0f, 0.3f);
    std::vector<float> in(frames), outL(frames, 0.0f), outR(frames, 0.0f);
    for (auto& v : in) v = noise(rng);
    Fx fx(d, 48000);
    fx.set(kLowDb, 0.0f);
    fx.set(kMidDb, 0.0f);
    fx.set(kHighDb, 0.0f);
    fx.activate();
    fx.process(in.data(), in.data(), outL.data(), outR.data(), frames, 128);
    const float diff = maxDiff(in, outL);
    check(diff <= 1e-7f, "EQ flat at 0 dB is unity (max diff %.3g)", static_cast<double>(diff));
}

void testCompressor() {
    const LADSPA_Descriptor* d = pawBuiltinDescriptor(1);
    enum { kThreshDb, kRatio, kAttackMs, kReleaseMs, kMakeupDb };
    const unsigned long rate = 48000;

    // 300 ms loud, then 800 ms quiet well under the threshold, long enough for
    // a 200 ms release to run all the way back to unity.
    const size_t loud = rate * 300 / 1000;
    const size_t quiet = rate * 800 / 1000;
    std::vector<float> in = sine(loud, 1000.0f, rate, 0.9f);
    const std::vector<float> tail = sine(quiet, 1000.0f, rate, 0.05f);
    in.insert(in.end(), tail.begin(), tail.end());
    std::vector<float> outL(in.size(), 0.0f), outR(in.size(), 0.0f);

    Fx fx(d, rate);
    fx.set(kThreshDb, -20.0f);
    fx.set(kRatio, 8.0f);
    fx.set(kAttackMs, 5.0f);
    fx.set(kReleaseMs, 200.0f);
    fx.set(kMakeupDb, 0.0f);
    fx.activate();
    fx.process(in.data(), in.data(), outL.data(), outR.data(), in.size(), 64);

    const float burstPeak = peak(outL, loud - rate / 10, loud);
    check(burstPeak < 0.45f && burstPeak > 0.02f,
          "comp: 0.9 burst squashed to %.3f peak (thr -20 dB, 8:1)",
          static_cast<double>(burstPeak));

    const float justAfter = peak(outL, loud, loud + rate / 100);          // first 10 ms
    const float recovered = peak(outL, in.size() - rate / 10, in.size()); // last 100 ms
    check(recovered > 2.0f * justAfter,
          "comp: releases after burst (%.4f -> %.4f over 800 ms)",
          static_cast<double>(justAfter), static_cast<double>(recovered));
    check(std::fabs(recovered - 0.05f) < 0.005f,
          "comp: recovers to unity below threshold (%.4f vs 0.05)",
          static_cast<double>(recovered));
    check(allFinite(outL) && allFinite(outR), "comp: output finite");

    // Ratio 1:1 at 0 dB threshold with no makeup is a straight wire.
    std::mt19937 rng(13);
    std::normal_distribution<float> noise(0.0f, 0.2f);
    const size_t frames = 8192;
    std::vector<float> dry(frames), dL(frames, 0.0f), dR(frames, 0.0f);
    for (auto& v : dry) v = noise(rng);
    Fx unity(d, rate);
    unity.set(kThreshDb, 0.0f);
    unity.set(kRatio, 1.0f);
    unity.set(kMakeupDb, 0.0f);
    unity.activate();
    unity.process(dry.data(), dry.data(), dL.data(), dR.data(), frames, 128);
    const float diff = maxDiff(dry, dL);
    check(diff <= 1e-7f, "comp: 1:1 ratio, 0 dB makeup is unity (max diff %.3g)",
          static_cast<double>(diff));
}

void testDelay() {
    const LADSPA_Descriptor* d = pawBuiltinDescriptor(2);
    enum { kTimeMs, kFeedbackPct, kMixPct };
    const unsigned long rate = 48000;
    const float timeMs = 100.0f;
    const float feedback = 0.5f;

    const size_t frames = rate * 350 / 1000;
    std::vector<float> in(frames, 0.0f), outL(frames, 0.0f), outR(frames, 0.0f);
    in[0] = 1.0f;

    Fx fx(d, rate);
    fx.set(kTimeMs, timeMs);
    fx.set(kFeedbackPct, feedback * 100.0f);
    fx.set(kMixPct, 100.0f);
    fx.activate();
    fx.process(in.data(), in.data(), outL.data(), outR.data(), frames, 64);

    const size_t expect = static_cast<size_t>(timeMs * 0.001f * rate);
    const size_t tolerance = rate / 1000;  // 1 ms
    bool ok = true;
    for (int echo = 1; echo <= 3; ++echo) {
        const size_t centre = expect * static_cast<size_t>(echo);
        const size_t from = centre - 2 * tolerance;
        const size_t to = std::min(frames, centre + 2 * tolerance);
        size_t at = from;
        float best = 0.0f;
        for (size_t i = from; i < to; ++i) {
            if (std::fabs(outL[i]) > best) {
                best = std::fabs(outL[i]);
                at = i;
            }
        }
        const float want = std::pow(feedback, static_cast<float>(echo - 1));
        const bool hit = at >= centre - tolerance && at <= centre + tolerance &&
                         std::fabs(best - want) < 0.02f * want + 1e-4f;
        check(hit, "delay: echo %d at %.2f ms amp %.4f (want %.2f ms, %.4f)", echo,
              1000.0 * static_cast<double>(at) / rate, static_cast<double>(best),
              static_cast<double>(timeMs * echo), static_cast<double>(want));
        ok = ok && hit;
    }
    check(peak(outL, 0, tolerance) < 1e-6f, "delay: 100%% wet passes no dry signal");

    // Mix at 0 % is a straight wire.
    std::mt19937 rng(17);
    std::normal_distribution<float> noise(0.0f, 0.25f);
    const size_t n = 8192;
    std::vector<float> dry(n), dL(n, 0.0f), dR(n, 0.0f);
    for (auto& v : dry) v = noise(rng);
    Fx unity(d, rate);
    unity.set(kTimeMs, 250.0f);
    unity.set(kFeedbackPct, 60.0f);
    unity.set(kMixPct, 0.0f);
    unity.activate();
    unity.process(dry.data(), dry.data(), dL.data(), dR.data(), n, 128);
    const float diff = maxDiff(dry, dL);
    check(diff <= 1e-7f, "delay: 0 %% mix is unity (max diff %.3g)", static_cast<double>(diff));

    // A long tail at high feedback must stay bounded and decay away.
    std::vector<float> impulse(rate * 3, 0.0f), tL(rate * 3, 0.0f), tR(rate * 3, 0.0f);
    impulse[0] = 1.0f;
    Fx tail(d, rate);
    tail.set(kTimeMs, 2000.0f);
    tail.set(kFeedbackPct, 95.0f);
    tail.set(kMixPct, 100.0f);
    tail.activate();
    tail.process(impulse.data(), impulse.data(), tL.data(), tR.data(), impulse.size(), 256);
    check(allFinite(tL) && peak(tL, 0, tL.size()) <= 1.0f,
          "delay: 2000 ms / 95 %% feedback tail bounded (peak %.3f)",
          static_cast<double>(peak(tL, 0, tL.size())));
}

void testReverb() {
    const LADSPA_Descriptor* d = pawBuiltinDescriptor(3);
    enum { kSizePct, kDampPct, kPredelayMs, kMixPct };
    const unsigned long rate = 48000;

    // An impulse into a 100 % wet tank: energy has to build, then decay away.
    const size_t frames = rate * 3;
    std::vector<float> impulse(frames, 0.0f), outL(frames, 0.0f), outR(frames, 0.0f);
    impulse[0] = 1.0f;
    Fx fx(d, rate);
    fx.set(kSizePct, 70.0f);
    fx.set(kDampPct, 30.0f);
    fx.set(kPredelayMs, 0.0f);
    fx.set(kMixPct, 100.0f);
    fx.activate();
    fx.process(impulse.data(), impulse.data(), outL.data(), outR.data(), frames, 128);

    const float early = rms(outL, rate / 20, rate * 3 / 20);         // 50..150 ms
    const float mid = rms(outL, rate / 2, rate * 6 / 10);            // 500..600 ms
    const float late = rms(outL, rate * 24 / 10, rate * 25 / 10);    // 2.4..2.5 s
    check(early > 1e-4f, "reverb: impulse builds a tail (early rms %.5f)",
          static_cast<double>(early));
    check(mid < early && late < mid && late < 0.2f * early,
          "reverb: tail decays (%.5f -> %.5f -> %.5f over 50 ms / 550 ms / 2.45 s)",
          static_cast<double>(early), static_cast<double>(mid),
          static_cast<double>(late));
    check(allFinite(outL) && allFinite(outR), "reverb: tail finite");

    // Left and right run different line lengths, so the tank decorrelates.
    check(maxDiff(outL, outR) > 1e-3f, "reverb: left and right tails differ (%.4f)",
          static_cast<double>(maxDiff(outL, outR)));

    // Pre-delay holds the whole wet signal off for its duration.
    const size_t preFrames = rate / 2;
    std::vector<float> pIn(preFrames, 0.0f), pL(preFrames, 0.0f), pR(preFrames, 0.0f);
    pIn[0] = 1.0f;
    Fx pre(d, rate);
    pre.set(kSizePct, 70.0f);
    pre.set(kDampPct, 30.0f);
    pre.set(kPredelayMs, 50.0f);
    pre.set(kMixPct, 100.0f);
    pre.activate();
    pre.process(pIn.data(), pIn.data(), pL.data(), pR.data(), preFrames, 128);
    const size_t preAt = rate * 50 / 1000;
    check(peak(pL, 0, preAt - rate / 500) < 1e-6f &&
                  peak(pL, preAt, preFrames) > 1e-4f,
          "reverb: 50 ms pre-delay silent before, wet after (%.3g / %.3g)",
          static_cast<double>(peak(pL, 0, preAt - rate / 500)),
          static_cast<double>(peak(pL, preAt, preFrames)));

    // Mix at 0 % is a straight wire.
    const std::vector<float> dry = noiseBuf(8192, 0.5f, 29);
    std::vector<float> dL(dry.size(), 0.0f), dR(dry.size(), 0.0f);
    Fx unity(d, rate);
    unity.set(kSizePct, 80.0f);
    unity.set(kDampPct, 20.0f);
    unity.set(kPredelayMs, 30.0f);
    unity.set(kMixPct, 0.0f);
    unity.activate();
    unity.process(dry.data(), dry.data(), dL.data(), dR.data(), dry.size(), 128);
    check(maxDiff(dry, dL) <= 1e-7f, "reverb: 0 %% mix is unity (max diff %.3g)",
          static_cast<double>(maxDiff(dry, dL)));

    // Longest tail, no damping, fully wet: 1 s of loud noise then silence.
    // Must stay bounded, and 95 % feedback still has to run down to nothing
    // (RT60 is about 5 s at this setting, so 10 s of silence is the honest
    // window to ask that in).
    const size_t loud = rate, quiet = rate * 10;
    std::vector<float> hot = noiseBuf(loud, 0.9f, 31);
    hot.resize(loud + quiet, 0.0f);
    std::vector<float> xL(hot.size(), 0.0f), xR(hot.size(), 0.0f);
    Fx big(d, rate);
    big.set(kSizePct, 100.0f);
    big.set(kDampPct, 0.0f);
    big.set(kPredelayMs, 200.0f);
    big.set(kMixPct, 100.0f);
    big.activate();
    big.process(hot.data(), hot.data(), xL.data(), xR.data(), hot.size(), 256);
    const float hotPeak = peak(xL, 0, xL.size());
    const float hotTail = rms(xL, hot.size() - rate / 2, hot.size());
    check(allFinite(xL) && allFinite(xR) && hotPeak < 4.0f,
          "reverb: size 100 %%, no damping stays bounded (peak %.3f)",
          static_cast<double>(hotPeak));
    const float hotMid = rms(xL, loud + rate, loud + rate + rate / 2);
    check(hotTail < 1e-4f && hotTail < 0.01f * hotMid,
          "reverb: extreme tail decays into silence (%.3g -> %.3g)",
          static_cast<double>(hotMid), static_cast<double>(hotTail));
}

void testChorus() {
    const LADSPA_Descriptor* d = pawBuiltinDescriptor(4);
    enum { kRateHz, kDepthPct, kMixPct };
    const unsigned long rate = 48000;

    // Half wet, sweeping: the comb notch walks across the tone, so the level
    // has to move. A chorus that isn't modulating gives a flat envelope.
    const size_t frames = rate * 2;
    const std::vector<float> tone = sine(frames, 1000.0f, rate, 0.5f);
    std::vector<float> outL(frames, 0.0f), outR(frames, 0.0f);
    Fx fx(d, rate);
    fx.set(kRateHz, 2.0f);
    fx.set(kDepthPct, 100.0f);
    fx.set(kMixPct, 50.0f);
    fx.activate();
    fx.process(tone.data(), tone.data(), outL.data(), outR.data(), frames, 128);

    const size_t win = rate / 50;  // 20 ms
    float lo = 1e9f, hi = 0.0f;
    for (size_t off = frames / 2; off + win <= frames; off += win) {
        const float w = rms(outL, off, off + win);
        lo = std::fmin(lo, w);
        hi = std::fmax(hi, w);
    }
    check(hi > 1.5f * lo, "chorus: 2 Hz sweep modulates level (%.4f .. %.4f rms)",
          static_cast<double>(lo), static_cast<double>(hi));
    check(allFinite(outL) && allFinite(outR), "chorus: output finite");

    // Depth 0 is a plain 12 ms delay: fully wet, the impulse lands there.
    const size_t n = rate / 10;
    std::vector<float> impulse(n, 0.0f), iL(n, 0.0f), iR(n, 0.0f);
    impulse[0] = 1.0f;
    Fx flat(d, rate);
    flat.set(kRateHz, 1.0f);
    flat.set(kDepthPct, 0.0f);
    flat.set(kMixPct, 100.0f);
    flat.activate();
    flat.process(impulse.data(), impulse.data(), iL.data(), iR.data(), n, 128);
    size_t at = 0;
    float best = 0.0f;
    for (size_t i = 0; i < n; ++i) {
        if (std::fabs(iL[i]) > best) {
            best = std::fabs(iL[i]);
            at = i;
        }
    }
    const size_t want = rate * 12 / 1000;
    check(at + 2 >= want && at <= want + 2 && best > 0.99f,
          "chorus: depth 0 is a flat 12 ms tap (%.2f ms, amp %.4f)",
          1000.0 * static_cast<double>(at) / rate, static_cast<double>(best));

    // The LFO runs a quarter cycle apart per channel, so identical inputs come
    // out decorrelated, which is the whole point of the stereo spread.
    std::vector<float> sL(frames, 0.0f), sR(frames, 0.0f);
    Fx wide(d, rate);
    wide.set(kRateHz, 2.0f);
    wide.set(kDepthPct, 100.0f);
    wide.set(kMixPct, 100.0f);
    wide.activate();
    wide.process(tone.data(), tone.data(), sL.data(), sR.data(), frames, 128);
    check(maxDiff(sL, sR) > 0.05f, "chorus: stereo spread decorrelates L/R (%.3f)",
          static_cast<double>(maxDiff(sL, sR)));

    // Mix at 0 % is a straight wire.
    const std::vector<float> dry = noiseBuf(8192, 0.5f, 37);
    std::vector<float> dL(dry.size(), 0.0f), dR(dry.size(), 0.0f);
    Fx unity(d, rate);
    unity.set(kRateHz, 5.0f);
    unity.set(kDepthPct, 100.0f);
    unity.set(kMixPct, 0.0f);
    unity.activate();
    unity.process(dry.data(), dry.data(), dL.data(), dR.data(), dry.size(), 128);
    check(maxDiff(dry, dL) <= 1e-7f, "chorus: 0 %% mix is unity (max diff %.3g)",
          static_cast<double>(maxDiff(dry, dL)));
}

void testGate() {
    const LADSPA_Descriptor* d = pawBuiltinDescriptor(5);
    enum { kThreshDb, kAttackMs, kHoldMs, kReleaseMs };
    const unsigned long rate = 48000;

    // 300 ms well over the threshold, then 900 ms well under it.
    const size_t loud = rate * 300 / 1000;
    const size_t quiet = rate * 900 / 1000;
    std::vector<float> in = sine(loud, 1000.0f, rate, 0.5f);
    const std::vector<float> tail = sine(quiet, 1000.0f, rate, 0.002f);
    in.insert(in.end(), tail.begin(), tail.end());
    std::vector<float> outL(in.size(), 0.0f), outR(in.size(), 0.0f);

    Fx fx(d, rate);
    fx.set(kThreshDb, -40.0f);
    fx.set(kAttackMs, 1.0f);
    fx.set(kHoldMs, 10.0f);
    fx.set(kReleaseMs, 50.0f);
    fx.activate();
    fx.process(in.data(), in.data(), outL.data(), outR.data(), in.size(), 64);

    const float openRatio = rms(outL, loud - rate / 10, loud) / rms(in, loud - rate / 10, loud);
    check(openRatio > 0.995f && openRatio < 1.001f,
          "gate: -6 dBFS tone passes at unity (ratio %.4f)",
          static_cast<double>(openRatio));

    const size_t from = in.size() - rate * 3 / 10;
    const float closedDb = 20.0f * std::log10(std::fmax(rms(outL, from, in.size()), 1e-12f) /
                                              rms(in, from, in.size()));
    check(closedDb < -40.0f, "gate: -54 dBFS tone gated %+.1f dB (< -40)",
          static_cast<double>(closedDb));

    // The gain envelope has to glide. If it stepped, the close would put a
    // discontinuity in the output that the input never had.
    check(maxStep(outL, 0, outL.size()) <= 1.2f * maxStep(in, 0, in.size()),
          "gate: no click at open/close (max step %.5f vs input %.5f)",
          static_cast<double>(maxStep(outL, 0, outL.size())),
          static_cast<double>(maxStep(in, 0, in.size())));

    // Fastest ballistics, threshold hard against the top, noise that just
    // reaches it: the gate chatters open and shut and must stay finite, and it
    // must never add gain.
    const std::vector<float> noise = noiseBuf(rate, 1.0f, 41);
    std::vector<float> nL(noise.size(), 0.0f), nR(noise.size(), 0.0f);
    Fx hot(d, rate);
    hot.set(kThreshDb, 0.0f);
    hot.set(kAttackMs, 0.1f);
    hot.set(kHoldMs, 0.0f);
    hot.set(kReleaseMs, 10.0f);
    hot.activate();
    hot.process(noise.data(), noise.data(), nL.data(), nR.data(), noise.size(), 64);
    check(allFinite(nL) && allFinite(nR) &&
                  peak(nL, 0, nL.size()) <= peak(noise, 0, noise.size()),
          "gate: extreme settings finite and never boost (peak %.4f <= %.4f)",
          static_cast<double>(peak(nL, 0, nL.size())),
          static_cast<double>(peak(noise, 0, noise.size())));
}

void testLimiter() {
    const LADSPA_Descriptor* d = pawBuiltinDescriptor(6);
    enum { kThreshDb, kCeilingDb, kReleaseMs };
    const unsigned long rate = 48000;

    // Threshold and ceiling together: no makeup, just a wall at -6 dBFS.
    const size_t frames = rate / 2;
    const std::vector<float> hotTone = sine(frames, 1000.0f, rate, 0.9f);
    std::vector<float> outL(frames, 0.0f), outR(frames, 0.0f);
    Fx fx(d, rate);
    fx.set(kThreshDb, -6.0f);
    fx.set(kCeilingDb, -6.0f);
    fx.set(kReleaseMs, 50.0f);
    fx.activate();
    fx.process(hotTone.data(), hotTone.data(), outL.data(), outR.data(), frames, 64);
    const float ceiling = std::pow(10.0f, -6.0f / 20.0f);
    const float capped = peak(outL, frames / 2, frames);
    check(capped <= ceiling * 1.0001f && capped > ceiling * 0.99f,
          "limiter: 0.9 tone capped at %.4f (ceiling %.4f)", static_cast<double>(capped),
          static_cast<double>(ceiling));

    // Threshold below the ceiling is makeup: -12 dB threshold into a 0 dB
    // ceiling lifts anything under the threshold by exactly 12 dB.
    const std::vector<float> soft = sine(frames, 1000.0f, rate, 0.05f);
    std::vector<float> mL(frames, 0.0f), mR(frames, 0.0f);
    Fx makeup(d, rate);
    makeup.set(kThreshDb, -12.0f);
    makeup.set(kCeilingDb, 0.0f);
    makeup.set(kReleaseMs, 50.0f);
    makeup.activate();
    makeup.process(soft.data(), soft.data(), mL.data(), mR.data(), frames, 64);
    const float lifted = peak(mL, frames / 2, frames);
    const float wantLift = 0.05f * std::pow(10.0f, 12.0f / 20.0f);
    check(std::fabs(lifted - wantLift) < 0.01f * wantLift,
          "limiter: below threshold is +12 dB makeup (%.4f vs %.4f)",
          static_cast<double>(lifted), static_cast<double>(wantLift));

    // 0 dB threshold, 0 dB ceiling, nothing over full scale: straight wire.
    const std::vector<float> dry = noiseBuf(8192, 0.5f, 43);
    std::vector<float> dL(dry.size(), 0.0f), dR(dry.size(), 0.0f);
    Fx unity(d, rate);
    unity.set(kThreshDb, 0.0f);
    unity.set(kCeilingDb, 0.0f);
    unity.set(kReleaseMs, 50.0f);
    unity.activate();
    unity.process(dry.data(), dry.data(), dL.data(), dR.data(), dry.size(), 128);
    check(maxDiff(dry, dL) <= 1e-7f, "limiter: 0 dB threshold/ceiling is unity (max diff %.3g)",
          static_cast<double>(maxDiff(dry, dL)));

    // Deepest threshold, fastest release, full-scale noise: +24 dB of drive
    // must still come out under 0 dBFS, on every sample.
    const std::vector<float> hot = noiseBuf(rate, 1.0f, 47);
    std::vector<float> hL(hot.size(), 0.0f), hR(hot.size(), 0.0f);
    Fx brick(d, rate);
    brick.set(kThreshDb, -24.0f);
    brick.set(kCeilingDb, 0.0f);
    brick.set(kReleaseMs, 1.0f);
    brick.activate();
    brick.process(hot.data(), hot.data(), hL.data(), hR.data(), hot.size(), 64);
    const float brickPeak = std::fmax(peak(hL, 0, hL.size()), peak(hR, 0, hR.size()));
    check(allFinite(hL) && allFinite(hR) && brickPeak <= 1.0f && brickPeak > 0.9f,
          "limiter: +24 dB of drive still peaks at %.6f (<= 1.0)",
          static_cast<double>(brickPeak));
}

void testFilter() {
    const LADSPA_Descriptor* d = pawBuiltinDescriptor(7);
    enum { kMode, kCutoffHz, kResonance };
    const unsigned long rate = 48000;
    const float lp = 0.0f, hp = 1.0f;

    const float lpPass = toneGainDb(d, rate, {{kMode, lp}, {kCutoffHz, 1000.0f}}, 200.0f);
    const float lpStop = toneGainDb(d, rate, {{kMode, lp}, {kCutoffHz, 1000.0f}}, 8000.0f);
    check(std::fabs(lpPass) < 1.0f, "filter: LP 1 kHz passes 200 Hz at %+.2f dB", lpPass);
    check(lpStop < -30.0f, "filter: LP 1 kHz stops 8 kHz at %+.2f dB (< -30)", lpStop);

    const float hpPass = toneGainDb(d, rate, {{kMode, hp}, {kCutoffHz, 1000.0f}}, 8000.0f);
    const float hpStop = toneGainDb(d, rate, {{kMode, hp}, {kCutoffHz, 1000.0f}}, 100.0f);
    check(std::fabs(hpPass) < 1.0f, "filter: HP 1 kHz passes 8 kHz at %+.2f dB", hpPass);
    check(hpStop < -30.0f, "filter: HP 1 kHz stops 100 Hz at %+.2f dB (< -30)", hpStop);

    const float flat = toneGainDb(
            d, rate, {{kMode, lp}, {kCutoffHz, 1000.0f}, {kResonance, 0.707f}}, 1000.0f);
    const float peaky = toneGainDb(
            d, rate, {{kMode, lp}, {kCutoffHz, 1000.0f}, {kResonance, 8.0f}}, 1000.0f);
    check(std::fabs(flat + 3.0f) < 1.0f, "filter: Q 0.707 is -3 dB at cutoff (%+.2f dB)",
          flat);
    check(peaky > 12.0f, "filter: Q 8 resonates %+.2f dB at cutoff (> +12)", peaky);

    // Sweep the cutoff across the whole range, at maximum resonance, while
    // full-scale noise runs through. A filter that recomputes coefficients
    // badly blows up here.
    const size_t frames = rate;
    const std::vector<float> noise = noiseBuf(frames, 1.0f, 53);
    std::vector<float> outL(frames, 0.0f), outR(frames, 0.0f);
    Fx fx(d, rate);
    fx.set(kResonance, 16.0f);
    fx.activate();
    const size_t block = 256;
    for (size_t off = 0; off < frames; off += block) {
        const float t = static_cast<float>(off) / static_cast<float>(frames);
        fx.set(kMode, (off / block) % 8 < 4 ? lp : hp);
        fx.set(kCutoffHz, 20.0f * std::pow(1000.0f, t));  // 20 Hz .. 20 kHz
        const size_t n = std::min(block, frames - off);
        fx.process(noise.data() + off, noise.data() + off, outL.data() + off,
                   outR.data() + off, n, n);
    }
    const float sweptPeak = peak(outL, 0, frames);
    check(allFinite(outL) && allFinite(outR) && sweptPeak < 32.0f,
          "filter: 20 Hz..20 kHz sweep at Q 16 stays bounded (peak %.3f)",
          static_cast<double>(sweptPeak));
}

// Every effect snaps its filter and delay state to zero once it stops
// mattering (flush()). testRobustness only proves the output stays finite;
// this proves the state reaches zero rather than idling on denormals, which
// costs hundreds of cycles a sample on some ARM cores.
void testDenormalFlush() {
    const unsigned long rate = 48000;
    const size_t burst = rate / 10;
    const size_t silence = rate * 12;  // the reverb's tail is the long pole
    std::vector<float> in = noiseBuf(burst, 0.5f, 59);
    in.resize(burst + silence, 0.0f);

    for (unsigned long i = 0; i < kPawBuiltinCount; ++i) {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(i);
        std::vector<float> outL(in.size(), 0.0f), outR(in.size(), 0.0f);
        Fx fx(d, rate);  // default control values
        if (std::strcmp(d->Label, "aw_galactic") == 0) {
            fx.set(0, 95.f);  // shorter decay so the 3-stage FDN tail finishes inside 12 s
            fx.set(3, 25.f);  // smaller Bigness
        }
        fx.activate();
        fx.process(in.data(), in.data(), outL.data(), outR.data(), in.size(), 128);
        const size_t from = in.size() - rate / 100;  // last 10 ms
        check(peak(outL, from, in.size()) == 0.0f && peak(outR, from, in.size()) == 0.0f,
              "%s: state flushes to exact zero after silence", d->Label);
    }
}

// Hosts hand us the same buffer for input and output; the result must not
// change.
void testInPlace() {
    const size_t frames = 12000;
    std::mt19937 rng(23);
    std::normal_distribution<float> noise(0.0f, 0.4f);
    std::vector<float> inL(frames), inR(frames);
    for (size_t i = 0; i < frames; ++i) {
        inL[i] = noise(rng);
        inR[i] = noise(rng);
    }

    const std::vector<std::vector<std::pair<unsigned long, float>>> params = {
            {{0, 9.0f}, {1, -6.0f}, {2, 2500.0f}, {3, 6.0f}},
            {{0, -24.0f}, {1, 6.0f}, {2, 3.0f}, {3, 150.0f}, {4, 6.0f}},
            {{0, 123.0f}, {1, 55.0f}, {2, 40.0f}},
            {{0, 70.0f}, {1, 35.0f}, {2, 27.0f}, {3, 65.0f}},
            {{0, 1.3f}, {1, 80.0f}, {2, 60.0f}},
            {{0, -30.0f}, {1, 2.0f}, {2, 50.0f}, {3, 120.0f}},
            {{0, -12.0f}, {1, -3.0f}, {2, 60.0f}},
            {{0, 1.0f}, {1, 900.0f}, {2, 4.0f}},
            {{3, 6.f}}, {{0,6000.f}}, {{0,9.f}},
            {{0, 2800.f}, {1, 3.f}, {2, -9.f}, {3, -30.f}, {6, 80.f}},
            {{0, 75.f}, {3, 70.f}, {4, 65.f}, {7, 12.f}},
            {{0, 50.f}, {1, 60.f}, {2, 70.f}, {3, 60.f}},
            {{0, 18.f}, {1, 10.f}, {2, 35.f}, {3, 85.f}, {5, 55.f}},
            {{0, -2.5f}, {1, 70.f}, {2, 2.f}},
            {{2, -24.f}, {3, 4.f}, {5, -24.f}, {6, 4.f}, {8, -24.f}, {9, 4.f}},
            {{0, 65.f}, {1, 15.f}, {2, 85.f}},
            {{0, 2.2f}, {1, 10.f}, {2, 85.f}},
            {{0, 55.f}, {1, 60.f}, {2, 35.f}, {3, 70.f}, {4, -3.f}},
            {{0, 50.f}, {1, 0.f}},
            {{0, 1.4f}, {1, 45.f}, {2, 12.f}, {3, 25.f}, {4, 80.f}, {5, 0.f}},
            {{0, 35.f}, {1, 40.f}, {2, 1.f}, {3, -3.f}},
            {{0, 2.f}, {1, 55.f}, {2, 60.f}, {3, 180.f}, {4, 7500.f}, {5, 65.f}, {6, 0.f}, {7, 1.f}, {8, 1.f}}};

    check(params.size() == kPawBuiltinCount, "in-place params covers all %lu builtins", kPawBuiltinCount);
    for (unsigned long i = 0; i < kPawBuiltinCount; ++i) {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(i);
        std::vector<float> refL(frames, 0.0f), refR(frames, 0.0f);
        Fx a(d, 48000);
        for (const auto& p : params[i]) a.set(p.first, p.second);
        a.activate();
        a.process(inL.data(), inR.data(), refL.data(), refR.data(), frames, 96);

        std::vector<float> ipL = inL, ipR = inR;
        Fx b(d, 48000);
        for (const auto& p : params[i]) b.set(p.first, p.second);
        b.activate();
        b.process(ipL.data(), ipR.data(), ipL.data(), ipR.data(), frames, 96);

        const float diff = std::fmax(maxDiff(refL, ipL), maxDiff(refR, ipR));
        check(diff == 0.0f, "%s: in-place matches out-of-place (max diff %.3g)", d->Label,
              static_cast<double>(diff));
    }
}

void testVocalProductionFx() {
    const unsigned long rate = 48000;
    const size_t frames = rate;
    // 1. Dynamic EQ: quiet 3 kHz tone passes near-unity; loud 3 kHz tone gets dynamically attenuated.
    {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(11);
        auto runLevel = [&](float amp) {
            std::vector<float> in = sine(frames, 3000.f, static_cast<float>(rate), amp);
            std::vector<float> oL(frames), oR(frames);
            Fx fx(d, rate);
            fx.set(0, 3000.f); fx.set(1, 2.5f); fx.set(2, -12.f);
            fx.set(3, -24.f); fx.set(4, 3.f); fx.set(5, 60.f); fx.set(6, 90.f);
            fx.activate();
            fx.process(in.data(), in.data(), oL.data(), oR.data(), frames, 128);
            return 20.f * std::log10(std::max(1e-9f, rms(oL, frames / 2, frames) / rms(in, frames / 2, frames)));
        };
        const float quietDb = runLevel(0.01f);
        const float loudDb = runLevel(0.5f);
        check(std::fabs(quietDb) < 0.8f, "nos_dyneq: quiet below threshold stays near unity (%+.2f dB)", quietDb);
        check(loudDb < -4.5f, "nos_dyneq: loud above threshold attenuates (%+.2f dB < -4.5)", loudDb);
    }
    // 2. Resonance Suppressor: reduces prominent narrowband 2.8 kHz resonance while preserving broadband noise.
    {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(12);
        std::vector<float> noise = noiseBuf(frames, 0.12f, 71);
        std::vector<float> spike = sine(frames, 2800.f, static_cast<float>(rate), 0.45f);
        std::vector<float> resonant(frames);
        for (size_t i = 0; i < frames; ++i) resonant[i] = noise[i] + spike[i];
        std::vector<float> outNoiseL(frames), outNoiseR(frames), outResL(frames), outResR(frames);
        Fx fxN(d, rate);
        fxN.set(0, 85.f); fxN.set(1, 300.f); fxN.set(2, 9000.f); fxN.set(3, 75.f); fxN.set(4, 70.f); fxN.set(7, 14.f);
        fxN.activate();
        fxN.process(noise.data(), noise.data(), outNoiseL.data(), outNoiseR.data(), frames, 128);

        Fx fxR(d, rate);
        fxR.set(0, 85.f); fxR.set(1, 300.f); fxR.set(2, 9000.f); fxR.set(3, 75.f); fxR.set(4, 70.f); fxR.set(7, 14.f);
        fxR.activate();
        fxR.process(resonant.data(), resonant.data(), outResL.data(), outResR.data(), frames, 128);

        const float noiseDeltaDb = 20.f * std::log10(rms(outNoiseL, frames / 2, frames) / rms(noise, frames / 2, frames));
        const float resDeltaDb = 20.f * std::log10(rms(outResL, frames / 2, frames) / rms(resonant, frames / 2, frames));
        check(noiseDeltaDb > -2.5f, "nos_soothe: broadband noise not dulled (%+.2f dB > -2.5)", noiseDeltaDb);
        check(resDeltaDb < -3.0f, "nos_soothe: prominent 2.8 kHz resonance reduced (%+.2f dB < -3.0)", resDeltaDb);
    }
    // 3. Harmonic Exciter: generates upper harmonics from 3 kHz tone while remaining finite and gain-compensated.
    {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(13);
        std::vector<float> in = sine(frames, 3000.f, static_cast<float>(rate), 0.35f);
        std::vector<float> outL(frames), outR(frames);
        Fx fx(d, rate);
        fx.set(0, 70.f); fx.set(1, 80.f); fx.set(2, 80.f); fx.set(3, 50.f);
        fx.activate();
        fx.process(in.data(), in.data(), outL.data(), outR.data(), frames, 128);
        // Project onto 6 kHz (2nd harmonic of 3 kHz) via DFT bin
        double c = 0, s = 0;
        for (size_t i = frames / 2; i < frames; ++i) {
            double ph = 2.0 * 3.14159265358979 * 6000.0 * i / rate;
            c += outL[i] * std::cos(ph); s += outL[i] * std::sin(ph);
        }
        const double h2 = 2.0 * std::hypot(c, s) / (frames / 2);
        check(h2 > 0.002 && allFinite(outL), "nos_air: generates 6 kHz harmonic sheen (amp %.5f)", h2);
    }
    // 4. Vocal Doubler: adds stereo width (L != R) while preserving strong mono compatibility.
    {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(14);
        std::vector<float> in = noiseBuf(frames, 0.25f, 83);
        std::vector<float> outL(frames), outR(frames);
        Fx fx(d, rate);
        fx.set(0, 18.f); fx.set(1, 10.f); fx.set(2, 30.f); fx.set(3, 85.f); fx.set(4, 12000.f); fx.set(5, 65.f);
        fx.activate();
        fx.process(in.data(), in.data(), outL.data(), outR.data(), frames, 128);
        std::vector<float> side(frames), monoSum(frames);
        for (size_t i = 0; i < frames; ++i) {
            side[i] = 0.5f * (outL[i] - outR[i]);
            monoSum[i] = 0.5f * (outL[i] + outR[i]);
        }
        const float inRms = rms(in, frames / 2, frames);
        const float sideRatio = rms(side, frames / 2, frames) / inRms;
        const float monoRatio = rms(monoSum, frames / 2, frames) / inRms;
        check(sideRatio > 0.15f, "nos_doubler: creates stereo width (side/in ratio %.3f)", static_cast<double>(sideRatio));
        check(monoRatio > 0.85f, "nos_doubler: mono sum stays coherent (ratio %.3f)", static_cast<double>(monoRatio));
    }
    // 5. Formant Shifter: shift=0 is unity; negative shift tilts spectral balance darker.
    {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(15);
        std::vector<float> hi = sine(frames, 2900.f, static_cast<float>(rate), 0.3f);
        std::vector<float> out0L(frames), out0R(frames), outDarkL(frames), outDarkR(frames);
        Fx fx0(d, rate); fx0.activate();
        fx0.process(hi.data(), hi.data(), out0L.data(), out0R.data(), frames, 128);
        check(maxDiff(hi, out0L) == 0.0f, "nos_formant: 0 st default is bit-exact unity");
        Fx fxDark(d, rate); fxDark.set(0, -4.f); fxDark.set(1, 80.f); fxDark.activate();
        fxDark.process(hi.data(), hi.data(), outDarkL.data(), outDarkR.data(), frames, 128);
        const float darkDb = 20.f * std::log10(rms(outDarkL, frames / 2, frames) / rms(hi, frames / 2, frames));
        check(darkDb < -1.5f, "nos_formant: -4 st darkens 2.9 kHz formant (%+.2f dB)", darkDb);
    }
    // 6. Multiband Dynamics: compresses loud high band independently without affecting quiet low band.
    {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(16);
        std::vector<float> low = sine(frames, 120.f, static_cast<float>(rate), 0.04f);
        std::vector<float> high = sine(frames, 5000.f, static_cast<float>(rate), 0.6f);
        std::vector<float> outLowL(frames), outLowR(frames), outHighL(frames), outHighR(frames);
        Fx fxL(d, rate); fxL.set(2, -12.f); fxL.set(3, 6.f); fxL.set(8, -24.f); fxL.set(9, 6.f); fxL.activate();
        fxL.process(low.data(), low.data(), outLowL.data(), outLowR.data(), frames, 128);
        Fx fxH(d, rate); fxH.set(2, -12.f); fxH.set(3, 6.f); fxH.set(8, -24.f); fxH.set(9, 6.f); fxH.activate();
        fxH.process(high.data(), high.data(), outHighL.data(), outHighR.data(), frames, 128);
        const float lowDb = 20.f * std::log10(rms(outLowL, frames / 2, frames) / rms(low, frames / 2, frames));
        const float highDb = 20.f * std::log10(rms(outHighL, frames / 2, frames) / rms(high, frames / 2, frames));
        check(std::fabs(lowDb) < 0.8f, "nos_mbcomp: quiet 120 Hz band passes near unity (%+.2f dB)", lowDb);
        check(highDb < -6.0f, "nos_mbcomp: loud 5 kHz band compressed independently (%+.2f dB < -6)", highDb);
    }
}

void testThirdPartyEffects() {
    const unsigned long rate = 48000;
    const size_t frames = rate;
    auto harmonicAmp = [&](const std::vector<float>& buf, float hz) {
        double c = 0.0, s = 0.0;
        const size_t start = buf.size() / 2;
        const size_t n = buf.size() - start;
        for (size_t i = start; i < buf.size(); ++i) {
            const double ph = 2.0 * 3.14159265358979323846 * hz * static_cast<double>(i) / rate;
            c += buf[i] * std::cos(ph);
            s += buf[i] * std::sin(ph);
        }
        return static_cast<float>(2.0 * std::hypot(c, s) / static_cast<double>(n));
    };

    // 1. Airwindows Drive (index 17): verify upstream cubic-saturator formula & highpass
    {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(17);
        const std::vector<float> in = sine(frames, 1000.f, static_cast<float>(rate), 0.5f);
        std::vector<float> outL(frames), outR(frames);
        Fx fx(d, rate);
        fx.set(0, 75.f);  // Drive = 0.75 -> driveone = (1.5)^2 = 2.25
        fx.set(1, 0.f);   // HP = 0
        fx.set(2, 100.f); // Out = 1.0
        fx.activate();
        fx.process(in.data(), in.data(), outL.data(), outR.data(), frames, 128);
        // Exact upstream waveshaper on x = 0.5, driveone = 2.25, glitch = 0.60:
        auto awDriveRef = [](double x, double A) {
            double out = std::pow(A * 2.0, 2.0);
            const double glitch = 0.60;
            while (out > glitch) {
                out -= glitch;
                x -= (x * (std::fabs(x) * glitch) * (std::fabs(x) * glitch));
                x *= (1.0 + glitch);
            }
            x -= (x * (std::fabs(x) * out) * (std::fabs(x) * out));
            x *= (1.0 + out);
            return x;
        };
        float maxErr = 0.0f;
        for (size_t i = 256; i < 1024; ++i) {
            const float ref = static_cast<float>(awDriveRef(in[i], 0.75));
            maxErr = std::fmax(maxErr, std::fabs(outL[i] - ref));
        }
        const float h3 = harmonicAmp(outL, 3000.f);
        check(maxErr < 1e-4f, "aw_drive: matches upstream Airwindows Drive formula (max err %.2e)", static_cast<double>(maxErr));
        check(h3 > 0.03f && allFinite(outL), "aw_drive: generates strong 3rd harmonic (amp %.4f)", static_cast<double>(h3));
        // Highpass removes low-frequency energy
        const float lowDb = toneGainDb(d, rate, {{0, 20.f}, {1, 80.f}, {2, 100.f}}, 60.f);
        const float hiDb = toneGainDb(d, rate, {{0, 20.f}, {1, 80.f}, {2, 100.f}}, 4000.f);
        check(lowDb < hiDb - 6.0f, "aw_drive: highpass attenuates 60 Hz relative to 4 kHz (%.1f vs %.1f dB)",
              static_cast<double>(lowDb), static_cast<double>(hiDb));
    }

    // 2. Airwindows Density3 (index 18): verify upstream sin() saturation (+drive) and asymmetry (-drive)
    {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(18);
        const std::vector<float> in = sine(frames, 1000.f, static_cast<float>(rate), 0.45f);
        std::vector<float> outL(frames), outR(frames);
        Fx fx(d, rate);
        fx.set(0, 2.5f);  // Density = +2.5
        fx.set(1, 0.f);   // HP = 0
        fx.set(2, 100.f); // Out = 1.0
        fx.activate();
        fx.process(in.data(), in.data(), outL.data(), outR.data(), frames, 128);
        auto awDensity3Ref = [](double x, double displayDensity) {
            // Upstream Density3: A = (display + 1.0) / 5.0, density = A * 5.0 = display + 1.0
            const double density = displayDensity + 1.0;
            const double pi2 = 1.57079632679489661923;
            const double clamped = std::fmax(std::fmin(x * density * pi2, pi2), -pi2);
            return std::sin(clamped);
        };
        float maxErr = 0.0f;
        for (size_t i = 256; i < 1024; ++i) {
            const float ref = static_cast<float>(awDensity3Ref(in[i], 2.5));
            maxErr = std::fmax(maxErr, std::fabs(outL[i] - ref));
        }
        check(maxErr < 1e-4f, "aw_density3: matches upstream Airwindows Density3 formula (max err %.2e)", static_cast<double>(maxErr));
        // Negative density produces inverse (1-cos) expansion/thinning without blowing up
        Fx fxNeg(d, rate);
        fxNeg.set(0, -0.75f); fxNeg.set(1, 0.f); fxNeg.set(2, 100.f);
        fxNeg.activate();
        fxNeg.process(in.data(), in.data(), outL.data(), outR.data(), frames, 128);
        check(allFinite(outL) && peak(outL, 0, frames) < peak(in, 0, frames),
              "aw_density3: negative density (-0.75) applies upstream 1-cos thinning cleanly (peak %.3f)",
              static_cast<double>(peak(outL, 0, frames)));
    }

    // 3. Airwindows Galactic (index 19): lush stereo tail from impulse, finite and decaying
    {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(19);
        const size_t total = rate * 4;
        std::vector<float> in(total, 0.0f);
        for (size_t i = 0; i < 256; ++i) in[i] = 0.5f * std::sin(2.0f * 3.14159265f * 440.f * i / rate);
        std::vector<float> outL(total), outR(total);
        Fx fx(d, rate);
        fx.set(0, 60.f); fx.set(1, 55.f); fx.set(2, 30.f); fx.set(3, 65.f); fx.set(4, 0.f);
        fx.activate();
        fx.process(in.data(), in.data(), outL.data(), outR.data(), total, 128);
        const float early = rms(outL, rate / 4, rate / 2);
        const float late = rms(outL, total - rate / 4, total);
        const float stereoDiff = maxDiff(outL, outR);
        check(allFinite(outL) && allFinite(outR) && early > 0.005f,
              "aw_galactic: builds dense reverb tail (early rms %.4f)", static_cast<double>(early));
        check(late < early * 0.6f, "aw_galactic: tail decays stably (%.4f -> %.4f)",
              static_cast<double>(early), static_cast<double>(late));
        check(stereoDiff > 0.01f, "aw_galactic: produces decorrelated stereo image (L/R diff %.4f)",
              static_cast<double>(stereoDiff));
    }

    // 4. Airwindows GalacticVibe (index 20): quadrature stereo spatial vibrato
    {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(20);
        const std::vector<float> in = sine(frames, 1000.f, static_cast<float>(rate), 0.35f);
        std::vector<float> outL(frames), outR(frames);
        Fx fx(d, rate);
        fx.set(0, 75.f); fx.set(1, 0.f);
        fx.activate();
        fx.process(in.data(), in.data(), outL.data(), outR.data(), frames, 128);
        const float stereoDiff = maxDiff(outL, outR);
        check(allFinite(outL) && allFinite(outR) && stereoDiff > 0.05f,
              "aw_galactic_vibe: quadrature modulation creates stereo motion (L/R diff %.4f)",
              static_cast<double>(stereoDiff));
    }

    // 5. DaisySP Chorus (index 21): stereo modulation across 48 kHz and 96 kHz
    {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(21);
        const std::vector<float> in = sine(frames, 660.f, static_cast<float>(rate), 0.35f);
        std::vector<float> outL(frames), outR(frames);
        Fx fx(d, rate);
        fx.set(0, 1.5f); fx.set(1, 60.f); fx.set(2, 10.f); fx.set(3, 30.f); fx.set(4, 90.f); fx.set(5, 0.f);
        fx.activate();
        fx.process(in.data(), in.data(), outL.data(), outR.data(), frames, 128);
        const float stereoDiff = maxDiff(outL, outR);
        const float outRms = rms(outL, frames / 2, frames);
        check(allFinite(outL) && allFinite(outR) && outRms > 0.05f && stereoDiff > 0.05f,
              "dsp_chorus: modulates stereo image cleanly (rms %.3f, L/R diff %.3f)",
              static_cast<double>(outRms), static_cast<double>(stereoDiff));
    }

    // 6. DaisySP Decimator (index 22): downsample + bitcrush alters waveform with bounded output
    {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(22);
        const std::vector<float> in = sine(frames, 440.f, static_cast<float>(rate), 0.4f);
        std::vector<float> cleanL(frames), cleanR(frames), crushL(frames), crushR(frames);
        Fx fxClean(d, rate);
        fxClean.set(0, 0.f); fxClean.set(1, 0.f); fxClean.set(2, 0.f); fxClean.set(3, 0.f);
        fxClean.activate();
        fxClean.process(in.data(), in.data(), cleanL.data(), cleanR.data(), frames, 128);
        Fx fxCrush(d, rate);
        fxCrush.set(0, 50.f); fxCrush.set(1, 60.f); fxCrush.set(2, 1.f); fxCrush.set(3, 0.f);
        fxCrush.activate();
        fxCrush.process(in.data(), in.data(), crushL.data(), crushR.data(), frames, 128);
        const float cleanDiff = maxDiff(in, cleanL);
        const float crushDiff = maxDiff(in, crushL);
        check(cleanDiff < 0.01f, "dsp_decimator: 0%% downsample/bitcrush passes clean signal (max diff %.4f)",
              static_cast<double>(cleanDiff));
        check(allFinite(crushL) && crushDiff > 0.05f && peak(crushL, 0, frames) <= 1.0f,
              "dsp_decimator: downsample+bitcrush degrades waveform cleanly (diff %.3f, peak %.3f)",
              static_cast<double>(crushDiff), static_cast<double>(peak(crushL, 0, frames)));
    }
}

float toneAmp(const std::vector<float>& v, size_t from, size_t to, float hz, float rate) {
    double c = 0.0, s = 0.0;
    const double w = 2.0 * 3.14159265358979323846 * hz / rate;
    for (size_t i = from; i < to; ++i) {
        const double ph = w * static_cast<double>(i);
        c += static_cast<double>(v[i]) * std::cos(ph);
        s += static_cast<double>(v[i]) * std::sin(ph);
    }
    return static_cast<float>(2.0 * std::hypot(c, s) / static_cast<double>(std::max<size_t>(1, to - from)));
}

void testVocalColorAndUpgradedFx() {
    const unsigned long rate = 48000;
    const size_t frames = rate;  // 1 second

    // 1. Vocal Color (index 23): all 5 modes produce distinct harmonic/spectral profiles
    {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(23);
        const std::vector<float> in = sine(frames, 440.f, static_cast<float>(rate), 0.30f);
        std::vector<float> modeOut[5];
        float h2[5]{}, h3[5]{};
        for (int m = 0; m < 5; ++m) {
            modeOut[m].resize(frames);
            std::vector<float> oR(frames);
            Fx fx(d, rate);
            fx.set(0, static_cast<float>(m));  // Mode
            fx.set(1, 68.f);   // Drive
            fx.set(2, 0.f);    // Tone
            fx.set(3, 120.f);  // Low Cut
            fx.set(4, 9500.f); // High Cut
            fx.set(5, 100.f);  // Mix
            fx.set(6, 0.f);    // Output dB
            fx.set(7, 1.f);    // Auto Level ON
            fx.set(8, 0.f);    // Full band for clean harmonic measure
            fx.activate();
            fx.process(in.data(), in.data(), modeOut[m].data(), oR.data(), frames, 128);
            const float f1 = toneAmp(modeOut[m], frames / 2, frames, 440.f, static_cast<float>(rate));
            h2[m] = toneAmp(modeOut[m], frames / 2, frames, 880.f, static_cast<float>(rate)) / std::max(f1, 1e-6f);
            h3[m] = toneAmp(modeOut[m], frames / 2, frames, 1320.f, static_cast<float>(rate)) / std::max(f1, 1e-6f);
            check(allFinite(modeOut[m]) && peak(modeOut[m], 0, frames) <= 1.2f && rms(modeOut[m], frames / 2, frames) > 0.05f,
                  "nos_color mode %d: finite & audible (h2=%.3f, h3=%.3f)", m,
                  static_cast<double>(h2[m]), static_cast<double>(h3[m]));
        }
        // Every pair of modes must differ measurably on a multi-partial vocal-like signal (220 + 880 + 2400 Hz)
        std::vector<float> vocalTone(frames);
        for (size_t i = 0; i < frames; ++i) {
            const float t = static_cast<float>(i) / static_cast<float>(rate);
            vocalTone[i] = 0.22f * std::sin(6.2831853f * 220.f * t)
                         + 0.14f * std::sin(6.2831853f * 880.f * t)
                         + 0.08f * std::sin(6.2831853f * 2400.f * t);
        }
        std::vector<float> multiOut[5];
        for (int m = 0; m < 5; ++m) {
            multiOut[m].resize(frames);
            std::vector<float> oR(frames);
            Fx fx(d, rate);
            fx.set(0, static_cast<float>(m));
            fx.set(1, 68.f); fx.set(2, 0.f); fx.set(3, 120.f); fx.set(4, 9500.f);
            fx.set(5, 100.f); fx.set(6, 0.f); fx.set(7, 1.f); fx.set(8, 0.f);
            fx.activate();
            fx.process(vocalTone.data(), vocalTone.data(), multiOut[m].data(), oR.data(), frames, 128);
        }
        float minPairDiff = 1e9f;
        for (int a = 0; a < 5; ++a) {
            for (int b = a + 1; b < 5; ++b) {
                float acc = 0.f;
                for (size_t i = frames / 2; i < frames; ++i) {
                    const float df = multiOut[a][i] - multiOut[b][i];
                    acc += df * df;
                }
                const float pairRms = std::sqrt(acc / static_cast<float>(frames / 2));
                minPairDiff = std::min(minPairDiff, pairRms);
            }
        }
        check(minPairDiff > 0.020f, "nos_color: all 5 modes are sonically distinct (min pairwise RMS diff %.4f)",
              static_cast<double>(minPairDiff));
        // Tube (mode 1) asymmetric stage produces meaningful 2nd harmonic
        check(h2[1] > 0.03f, "nos_color Tube mode generates even 2nd harmonic (h2/f1=%.3f)",
              static_cast<double>(h2[1]));

        // Auto Level Compensation keeps Drive=10% vs Drive=80% loudness closely matched
        auto runDriveRms = [&](float drivePct) {
            std::vector<float> oL(frames), oR(frames);
            Fx fx(d, rate);
            fx.set(0, 2.f);       // Drive mode
            fx.set(1, drivePct);
            fx.set(2, 0.f);
            fx.set(3, 120.f);
            fx.set(4, 10000.f);
            fx.set(5, 100.f);
            fx.set(6, 0.f);
            fx.set(7, 1.f);       // Auto Level ON
            fx.set(8, 1.f);       // Band Split ON
            fx.activate();
            fx.process(in.data(), in.data(), oL.data(), oR.data(), frames, 128);
            return rms(oL, frames / 2, frames);
        };
        const float r10 = runDriveRms(10.f);
        const float r80 = runDriveRms(80.f);
        const float deltaDb = std::fabs(20.f * std::log10(std::max(r80, 1e-6f) / std::max(r10, 1e-6f)));
        check(deltaDb < 2.2f, "nos_color Auto Level matches Drive 10%% vs 80%% loudness (delta %.2f dB)",
              static_cast<double>(deltaDb));

        // Band Split preserves 80 Hz low-end body below 300 Hz Low Cut cleanly
        const std::vector<float> lowIn = sine(frames, 80.f, static_cast<float>(rate), 0.30f);
        std::vector<float> bsL(frames), bsR(frames);
        Fx fxBs(d, rate);
        fxBs.set(0, 2.f); fxBs.set(1, 85.f); fxBs.set(2, 0.f);
        fxBs.set(3, 350.f); fxBs.set(4, 6000.f); fxBs.set(5, 100.f);
        fxBs.set(6, 0.f); fxBs.set(7, 0.f); fxBs.set(8, 1.f);
        fxBs.activate();
        fxBs.process(lowIn.data(), lowIn.data(), bsL.data(), bsR.data(), frames, 128);
        const float lowGainDb = 20.f * std::log10(rms(bsL, frames / 2, frames) / rms(lowIn, frames / 2, frames));
        const float lowH3 = toneAmp(bsL, frames / 2, frames, 240.f, static_cast<float>(rate)) /
                            std::max(toneAmp(bsL, frames / 2, frames, 80.f, static_cast<float>(rate)), 1e-6f);
        check(std::fabs(lowGainDb) < 2.0f && lowH3 < 0.08f,
              "nos_color Band Split preserves 80 Hz body cleanly (gain %+.2f dB, h3=%.4f)",
              static_cast<double>(lowGainDb), static_cast<double>(lowH3));
    }

    // 2. Upgraded De-esser (index 9): split-band sibilance cut, Listen audition, and live GR telemetry
    {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(9);
        const std::vector<float> sib = sine(frames, 7000.f, static_cast<float>(rate), 0.35f);
        const std::vector<float> body = sine(frames, 250.f, static_cast<float>(rate), 0.35f);
        std::vector<float> mixIn(frames), outL(frames), outR(frames), lisL(frames), lisR(frames);
        for (size_t i = 0; i < frames; ++i) mixIn[i] = 0.5f * (sib[i] + body[i]);

        Fx fx(d, rate);
        fx.set(0, 7000.f); fx.set(1, -32.f); fx.set(2, 12.f);
        fx.set(3, 2.2f); fx.set(4, 1.5f); fx.set(5, 45.f); fx.set(6, 0.f);
        fx.activate();
        fx.process(mixIn.data(), mixIn.data(), outL.data(), outR.data(), frames, 128);
        const float inSib = toneAmp(mixIn, frames / 2, frames, 7000.f, static_cast<float>(rate));
        const float outSib = toneAmp(outL, frames / 2, frames, 7000.f, static_cast<float>(rate));
        const float inBody = toneAmp(mixIn, frames / 2, frames, 250.f, static_cast<float>(rate));
        const float outBody = toneAmp(outL, frames / 2, frames, 250.f, static_cast<float>(rate));
        const float sibCutDb = 20.f * std::log10(std::max(outSib, 1e-6f) / std::max(inSib, 1e-6f));
        const float bodyDeltaDb = 20.f * std::log10(std::max(outBody, 1e-6f) / std::max(inBody, 1e-6f));
        const float grGain = deEsserGain(fx.handle());
        check(sibCutDb < -6.0f && std::fabs(bodyDeltaDb) < 0.6f,
              "nos_ess split-band cuts 7 kHz (%+.2f dB) while sparing 250 Hz (%+.2f dB)",
              static_cast<double>(sibCutDb), static_cast<double>(bodyDeltaDb));
        check(grGain < 0.65f, "nos_ess live gain-reduction atomic reports attenuation (gain=%.3f)",
              static_cast<double>(grGain));

        // Listen mode isolates sidechain sibilance band and rejects 250 Hz body
        Fx fxLis(d, rate);
        fxLis.set(0, 7000.f); fxLis.set(1, -32.f); fxLis.set(2, 12.f);
        fxLis.set(3, 2.2f); fxLis.set(4, 1.5f); fxLis.set(5, 45.f); fxLis.set(6, 1.f);
        fxLis.activate();
        fxLis.process(mixIn.data(), mixIn.data(), lisL.data(), lisR.data(), frames, 128);
        const float lisSib = toneAmp(lisL, frames / 2, frames, 7000.f, static_cast<float>(rate));
        const float lisBody = toneAmp(lisL, frames / 2, frames, 250.f, static_cast<float>(rate));
        const float rejectDb = 20.f * std::log10(std::max(lisBody, 1e-6f) / std::max(lisSib, 1e-6f));
        check(rejectDb < -20.0f, "nos_ess Listen isolates 7 kHz sidechain (250 Hz rejected %.1f dB)",
              static_cast<double>(rejectDb));
    }

    // 3. Upgraded Vocal Doubler (index 14): Mod=0% still produces micro-pitch stereo without LFO warble
    {
        const LADSPA_Descriptor* d = pawBuiltinDescriptor(14);
        const std::vector<float> in = sine(frames, 330.f, static_cast<float>(rate), 0.35f);
        std::vector<float> oL(frames), oR(frames);
        Fx fx(d, rate);
        fx.set(0, 16.f); fx.set(1, 10.f); fx.set(2, 0.f);  // Mod=0%, Detune=10 ct
        fx.set(3, 85.f); fx.set(4, 7000.f); fx.set(5, 40.f);
        fx.activate();
        fx.process(in.data(), in.data(), oL.data(), oR.data(), frames, 128);
        float sideAcc = 0.f, midAcc = 0.f;
        for (size_t i = frames / 2; i < frames; ++i) {
            const float m = 0.5f * (oL[i] + oR[i]);
            const float s = 0.5f * (oL[i] - oR[i]);
            midAcc += m * m;
            sideAcc += s * s;
        }
        const float sideRatio = std::sqrt(sideAcc / std::max(midAcc, 1e-9f));
        check(sideRatio > 0.10f && allFinite(oL) && allFinite(oR),
              "nos_doubler Mod=0%% produces true micro-pitch stereo (side/mid=%.3f)",
              static_cast<double>(sideRatio));
    }
}

}  // namespace

int main() {
    printPortTable();
    testDescriptors();
    testRobustness();
    testEq();
    testStudio();
    testCompressor();
    testDelay();
    testReverb();
    testChorus();
    testGate();
    testLimiter();
    testFilter();
    testVocalProductionFx();
    testThirdPartyEffects();
    testVocalColorAndUpgradedFx();
    testDenormalFlush();
    testInPlace();

    if (gFailures) {
        printf("\n== %d FAILURE(S) ==\n", gFailures);
        return 1;
    }
    printf("\n== ALL PASS ==\n");
    return 0;
}
