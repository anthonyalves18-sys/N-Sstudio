#pragma once

#include <algorithm>
#include <cmath>
#include "Mix.h"
#include <cstdint>
#include <vector>

#include "EffectHost.h"

enum AutoKind : int {
    kAutoGain = 0,
    kAutoPan = 1,
    kAutoFxWet = 2,
    kAutoFxParam = 3,
    kAutoInstParam = 4,
};

struct AutoPointC {
    int64_t frame = 0;
    float value = 0.0f;
    int curve = 0;
    double phaseFrom = 0, phaseUntil = 1;
};

struct AutoLaneC {
    int kind = kAutoGain;
    int slot = -1;
    int port = -1;
    std::vector<AutoPointC> points;

    // Real-time safe: O(log N) binary search, zero allocations.
    float eval(int64_t frame, float fallback) const {
        if (points.empty()) return fallback;
        if (points.size() == 1 || frame <= points.front().frame) return points.front().value;
        if (frame >= points.back().frame) return points.back().value;
        size_t lo = 0, hi = points.size() - 1;
        while (lo + 1 < hi) {
            const size_t mid = (lo + hi) >> 1;
            if (points[mid].frame <= frame) lo = mid;
            else hi = mid;
        }
        const AutoPointC& a = points[lo];
        const AutoPointC& b = points[hi];
        const int64_t span = std::max<int64_t>(1, b.frame - a.frame);
        const double t = static_cast<double>(frame-a.frame)/span;
        if (a.curve == 3) return a.value;
        double x = t;
        if (a.curve == 1 || a.curve == 2) {
            auto shape = [&](double u) { return a.curve==1 ? u*u*(3-2*u) : std::expm1(4*u); };
            const double low = shape(a.phaseFrom);
            const double width = shape(a.phaseUntil)-low;
            if (width>1e-14) x = (shape(a.phaseFrom+t*(a.phaseUntil-a.phaseFrom))-low)/width;
        }
        return a.value + (b.value - a.value) * static_cast<float>(x);
    }
};

struct AutoSet {
    std::vector<AutoLaneC> lanes;
    // Capture the corresponding live chain at publication. A callback straddling
    // an insert/reorder must not apply these slots to another chain.
    const EffectChain* owner = nullptr;
};

inline void applyAutomationAt(const AutoSet* set, int64_t frame, float& gain, float& pan,
                              EffectChain* chain) {
    if (!set || set->lanes.empty()) return;
    for (const AutoLaneC& lane : set->lanes) {
        if (lane.points.empty()) continue;
        switch (lane.kind) {
            case kAutoGain:
                gain = std::clamp(lane.eval(frame, gain), 0.0f, 4.0f);
                break;
            case kAutoPan:
                pan = std::clamp(lane.eval(frame, pan), -1.0f, 1.0f);
                break;
            case kAutoFxWet:
                if (chain && lane.slot >= 0) {
                    chain->automateMix(static_cast<size_t>(lane.slot), lane.eval(frame, 1.0f));
                }
                break;
            case kAutoFxParam:
                if (chain && lane.slot >= 0 && lane.port >= 0) {
                    chain->automateControl(static_cast<size_t>(lane.slot),
                                      static_cast<size_t>(lane.port),
                                      lane.eval(frame, 0.0f));
                }
                break;
            default:
                break;
        }
    }
}

// Shared callback and bounce path. Without lanes the fast path retains the
// existing full-buffer processing and static export faders. With lanes, use
// 64-frame control periods and the same 5 ms fader ramp for both consumers.
inline float processBus(float* input, float* out, int frames, int64_t pos,
                        float gain, float pan, bool mute, bool add, EffectChain* chain,
                        const AutoSet* set, float& left, float& right, bool offline = false,
                        int64_t loopStart = -1, int64_t loopEnd = -1, int sampleRate = 48000) {
    const bool automated = set && !set->lanes.empty();
    const float smoothCoef = 1.f - std::exp(-1.f / (0.005f * static_cast<float>(std::max(8000, sampleRate))));
    float peak = 0;
    for (int off = 0; off < frames;) {
        int64_t at = pos+off;
        const bool wrap = automated && loopStart >= 0 && loopEnd > loopStart && pos < loopEnd;
        if (wrap && at >= loopEnd) at = loopStart + (at-loopEnd)%(loopEnd-loopStart);
        int n = automated ? std::min(64 - int(at&63), frames-off) : frames;
        if (wrap) n = static_cast<int>(std::min<int64_t>(n,loopEnd-at));
        float g = gain, p = pan;
        if (chain) chain->clearOverrides();
        if (automated) applyAutomationAt(set, at - (at & 63), g, p, chain);
        if (chain) chain->process(input + 2*off, n, automated ? at : -1);
        const PanGains target = panGains(mute ? 0.f : g, p);
        if (offline && !automated) { left = target.l; right = target.r; }
        for (int i = off; i < off+n; ++i) {
            left += smoothCoef * (target.l - left);
            right += smoothCoef * (target.r - right);
            const float l = input[2*i] * left, r = input[2*i+1] * right;
            out[2*i] = (add ? out[2*i] : 0.f) + l;
            out[2*i+1] = (add ? out[2*i+1] : 0.f) + r;
            peak = std::max(peak, std::max(std::fabs(l), std::fabs(r)));
        }
        off += n;
    }
    return peak;
}
