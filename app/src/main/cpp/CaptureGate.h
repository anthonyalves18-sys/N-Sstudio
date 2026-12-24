#pragma once

#include <cstring>

#include "RingBuffer.h"

// Real-time track playback vs. capture suppression helper shared by AudioEngine::mixTracks
// and host audio tests. Allocates nothing, takes no locks, does no I/O.
//
// When rolling && suppressPlayback:
//   - Drains the playback ring so it stays time-aligned with the playhead across punch-out.
//   - Zeroes the dry track scratch buffer so no pre-existing timeline audio, tuned render,
//     take audition, or prebuffered sample leaks into the mix or FX chain.
//   - Returns true when !monitor, signaling processBus to smoothly ramp the track output
//     to zero while draining any pre-capture FX tail silently.
//   - When monitor is true, returns false so only live monitored input (added by the caller
//     into scratch) passes through the track FX and fader.
inline bool prepareTrackPlayback(RingBuffer* ring, float* scratch, int frames,
                                 bool rolling, bool suppressPlayback, bool monitor) {
    auto* dst = reinterpret_cast<uint8_t*>(scratch);
    const size_t wantBytes = static_cast<size_t>(frames) * 2 * sizeof(float);
    if (rolling && ring) {
        const size_t got = ring->read(dst, wantBytes);
        if (got < wantBytes) std::memset(dst + got, 0, wantBytes - got);
        if (suppressPlayback) {
            std::memset(dst, 0, wantBytes);
            return !monitor;
        }
        return false;
    }
    std::memset(dst, 0, wantBytes);
    return false;
}
