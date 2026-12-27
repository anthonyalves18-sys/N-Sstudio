#pragma once
#include <algorithm>
#include <cmath>

// Detector reads dry stereo before any track processes its own bus. All routes
// prepare before any apply, so track order and reciprocal routes are safe.
struct VocalPocket {
    float power = 0, amount = 0, broadband = 0;
    float z1[2]{}, z2[2]{};
    bool active = false;

    // Signed depth in dB: negative selects full-band, positive selects presence.
    // channel 0/1 selects a single live mic channel, -1 uses stereo.
    void prepare(float* curve, int frames, int rate, const float* key, int valid,
                 int depth, int channel = -1) {
        if (!key || !depth) {
            if (active) *this = {};
            return;
        }
        active = true;
        const float limit = 1.f - std::pow(10.f, -std::min(6.f, std::abs(float(depth))) / 20.f);
        const float attack = 1.f - std::exp(-1.f / (.008f * rate));
        const float release = 1.f - std::exp(-1.f / (.155f * rate));
        const float rms = 1.f - std::exp(-1.f / (.006f * rate));
        for (int i = 0; i < frames; ++i) {
            float x = 0;
            if (i < valid) {
                const float* p = key + 2*i;
                x = channel < 0 ? std::max(std::abs(p[0]), std::abs(p[1])) : std::abs(p[channel]);
            }
            power += rms * (x*x - power);
            // Suppress room noise below -46 dBFS, full reduction near -23 dBFS.
            const float target = limit * std::clamp((std::sqrt(std::max(0.f,power))-.005f)/.065f,0.f,1.f);
            amount += (target > amount ? attack : release) * (target - amount);
            curve[i] = amount;
        }
        broadband = depth < 0 ? 1.f : 0.f;
    }

    void apply(float* audio, const float* curve, int frames, int rate) {
        if (!active) return;
        // Subtract a unity-peak bandpass centered at 2.4 kHz (Q 0.8).
        const float w = 6.28318530718f * std::min(2400.f / rate, .4f);
        const float alpha = std::sin(w) / 1.6f;
        const float b = alpha / (1.f + alpha);
        const float a1 = -2.f * std::cos(w) / (1.f + alpha);
        const float a2 = (1.f - alpha) / (1.f + alpha);
        for (int i = 0; i < frames; ++i) {
            for (int c = 0; c < 2; ++c) {
                float& x = audio[2*i+c];
                const float band = b*x + z1[c];
                z1[c] = z2[c] - a1*band;
                z2[c] = -b*x - a2*band;
                x -= curve[i] * (broadband ? x : band);
            }
        }
    }
};
