#pragma once
#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <memory>
#include <string>
#include "WavFile.h"
#include "RingBuffer.h"

// A and B are printed from the same timeline interval. Keep each stereo pair
// together, including through underruns. fill() is a single IO worker. Only
// mix() runs on Oboe. Neither switching nor matching touches the live graph.
class Audition {
    struct Frame { float al, ar, bl, br; };
    static constexpr int block = 2048;
    WavReader a, b;
    RingBuffer queue{1u<<19};
    std::array<float,2*block> bufA{}, bufB{};
    std::array<Frame,block> input{}, output{};
    int64_t length = 0, next = 0;
    std::atomic<int> command{0}; // 0/1 = A/B, -1 = pause, -2 = close
    std::atomic<int64_t> position{0};
    std::atomic<bool> ready{false};
    float ga = 1, gb = 1;
    // Callback-owned, including the fractional crossfade when switching rapidly.
    float blend = 0, amplitude = 0;
public:
    std::atomic<bool> finished{false};
    bool open(const std::string& left, const std::string& right, float matchA, float matchB,
              int initial, int64_t start) {
        std::string error;
        if (!a.open(left,error) || !b.open(right,error) || a.frames()!=b.frames() ||
            a.sampleRate()!=48000 || b.sampleRate()!=48000 || a.channels()!=2 || b.channels()!=2)
            return false;
        length = a.frames();
        if (length<480 || start<0 || start>=length) return false;
        ga = std::clamp(matchA,0.f,1.f);
        gb = std::clamp(matchB,0.f,1.f);
        command.store(initial);
        blend = initial==1 ? 1.f : 0.f;
        next = start;
        position.store(start);
        return true;
    }
    int64_t frame() const { return position.load(std::memory_order_relaxed); }
    void select(int side) { command.store(side,std::memory_order_release); }
    bool fill() {
        // At most four reads per service call, even for short loops.
        for (int burst=0; burst<4 && queue.freeSpace()>=block*sizeof(Frame); ++burst) {
            const int n = static_cast<int>(std::min<int64_t>(block,length-next));
            if (a.readFrames(next,n,bufA.data(),2)!=n || b.readFrames(next,n,bufB.data(),2)!=n)
                return false;
            for (int i=0;i<n;++i) {
                const float edge = std::min<int64_t>({144,next+i,length-1-next-i})/144.f;
                input[i]={bufA[2*i]*ga*edge,bufA[2*i+1]*ga*edge,
                          bufB[2*i]*gb*edge,bufB[2*i+1]*gb*edge};
            }
            if (!queue.write(reinterpret_cast<const uint8_t*>(input.data()),n*sizeof(Frame))) return false;
            next = (next+n)%length;
        }
        if (queue.availableToRead()>=block*4*sizeof(Frame)) ready.store(true,std::memory_order_release);
        return true;
    }
    bool mix(float* out, int frames) {
        const int side = command.load(std::memory_order_acquire);
        if (side == -2 && amplitude<=0.f) { finished.store(true,std::memory_order_release); return false; }
        if (!ready.load(std::memory_order_acquire)) return true;
        const float step = 1.f/960; // 20 ms unity-sum crossfade
        int used = 0;
        while (used<frames && (side>=0 || amplitude>0.f)) {
            const int n = std::min(block,frames-used);
            const int request = side>=0 ? n : std::min(n,static_cast<int>(amplitude*240)+1);
            const int got = static_cast<int>(queue.read(reinterpret_cast<uint8_t*>(output.data()),
                                                  request*sizeof(Frame))/sizeof(Frame));
            for (int i=0;i<got;++i) {
                if (side>=0) blend += std::clamp(float(side)-blend,-step,step);
                amplitude = std::clamp(amplitude + (side>=0 ? 1.f : -1.f)/240,0.f,1.f);
                const auto& p = output[i];
                out[2*used] = amplitude*(p.al+(p.bl-p.al)*blend);
                out[2*used+1] = amplitude*(p.ar+(p.br-p.ar)*blend);
                ++used;
            }
            if (got<request) { amplitude=0; break; }
        }
        position.store((position.load(std::memory_order_relaxed)+used)%length,std::memory_order_relaxed);
        return true;
    }
};
