#pragma once

#include <algorithm>
#include <cstdint>
#include <vector>

#include "EffectHost.h"

enum AutoKind : int {
    kAutoGain = 0,
    kAutoPan = 1,
    kAutoFxWet = 2,
    kAutoFxParam = 3,
};

struct AutoPointC {
    int64_t frame = 0;
    float value = 0.0f;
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
        const float t = std::clamp(static_cast<float>(frame - a.frame) / static_cast<float>(span), 0.0f, 1.0f);
        return a.value + (b.value - a.value) * t;
    }
};

struct AutoSet {
    std::vector<AutoLaneC> lanes;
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
                    chain->setUnitMix(static_cast<size_t>(lane.slot), lane.eval(frame, 1.0f));
                }
                break;
            case kAutoFxParam:
                if (chain && lane.slot >= 0 && lane.port >= 0) {
                    chain->setControl(static_cast<size_t>(lane.slot),
                                      static_cast<size_t>(lane.port),
                                      lane.eval(frame, 0.0f));
                }
                break;
            default:
                break;
        }
    }
}
