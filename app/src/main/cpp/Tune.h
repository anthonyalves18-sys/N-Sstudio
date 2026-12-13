// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "WavFile.h"
#include "vendor/signalsmith-stretch.h"
#include <cmath>
#include <algorithm>

namespace tune {
// Adapted from aubio pitchyin.c (Paul Brossier, 2003-2009, GPLv3+).
// Difference and cumulative normalization at a reduced analysis rate.
// Reject aperiodic frames instead of returning the global minimum.
inline float detect(const float *x, int n, int rate) {
    const int stride = std::max(1, rate/10000);
    const int size = n/(2*stride);
    if (size < 8 || size > 512) return 0;
    float samples[1024], yin[512];
    float energy = 0;
    for (int i=0; i<2*size; ++i) {
        float sum=0;
        for (int k=0; k<stride; ++k) sum += x[i*stride+k];
        samples[i]=sum/stride;
        energy += samples[i]*samples[i];
    }
    if (energy < 2*size*1e-6f) return 0;
    float total=0;
    yin[0]=1;
    for (int lag=1; lag<size; ++lag) {
        float diff=0;
        for (int j=0; j<size; ++j) {
            float d=samples[j]-samples[j+lag];
            diff += d*d;
        }
        total += diff;
        yin[lag]=total>0 ? diff*lag/total : 1;
        if (lag<4) continue;
        float a=yin[lag-2], b=yin[lag-1], c=yin[lag];
        if (b<0.14f && b<=a && b<c) {
            float hz=rate/(stride*(lag-1+0.5f*(a-c)/(a+c-2*b)));
            return hz>=55 && hz<=1100 ? hz : 0;
        }
    }
    return 0;
}

inline int target(float midi, int key, int scale) {
    constexpr int masks[]={0xfff, 0xab5, 0x5ad};
    int note=std::lround(midi);
    float best=100;
    for (int k=int(midi)-2; k<=int(midi)+3; ++k) {
        float d=std::abs(midi-k);
        if (d<best && (masks[std::clamp(scale,0,2)] & (1<<((k-key+120)%12)))) {
            note=k;
            best=d;
        }
    }
    return note;
}

struct Frame { float hz=0, shift=0, wet=0; int note=0; };

// Worker only. Analyse once, then drive the shifter at its processing time.
// Keep dry and wet samples on the original take clock including both ends.
inline bool render(const std::string& input, const std::string& output, const float *p,
                   float mix, std::vector<float>& indicators, const std::function<bool()>& cancelled = {},
                   size_t editCount=0, bool measureOutput=false) {
    // The worker receives sorted, non-overlapping source-frame ranges.
    const float *edits=p+7;
    for(size_t i=0;i<editCount;++i) {
        const float *r=edits+i*5;
        for(int k=0;k<5;++k) if(!std::isfinite(r[k])) return false;
        if(r[0]<0 || r[1]<=r[0] || (i && r[0]<r[-4]) || r[2]<24 || r[2]>96 ||
           r[3]<0 || r[3]>100 || r[4]<10 || r[4]>350) return false;
    }
    size_t region=0;
    WavReader reader;
    WavWriter writer;
    std::string error;
    if (!reader.open(input,error)) return false;
    int rate=reader.sampleRate(), hop=rate/100;
    int64_t frames=reader.frames();
    if (rate<16000 || rate>192000 || frames<1 || frames>500000000) return false;
    int channels=std::min(2, reader.channels());
    if (!writer.open(output,rate,WavWriter::Format::Float32,channels)) return false;
    std::vector<Frame> curve((frames+hop-1)/hop);
    std::vector<float> window(4*hop);
    float shift=0, wetSmooth=0;
    int last=0, held=0, unvoiced=0;
    indicators.clear();
    indicators.push_back(float(hop));
    for (size_t i=0; i<curve.size(); ++i) {
        if (cancelled && i%32==0 && cancelled()) return false;
        Frame& f=curve[i];
        int64_t start=std::clamp<int64_t>(int64_t(i)*hop-2*hop,0,std::max<int64_t>(0,frames-4*hop));
        if (reader.readFrames(start,4*hop,window.data(),1)!=std::min<int64_t>(frames,4*hop)) return false;
        f.hz=detect(window.data(),4*hop,rate);
        if (f.hz) {
            unvoiced=0;
            float midi=69+12*std::log2(f.hz/440);
            f.note=target(midi,int(p[0]),int(p[1]));
            if (last && std::abs(midi-last)<std::abs(midi-f.note)+0.06f) f.note=last;
            held=last==f.note ? held+1 : 0;
            last=f.note;
            float delta=f.note-midi;
            float human=p[4]*0.01f*std::min(1.f,held/25.f);
            // Continuous soft deadzone avoids step-jump warble when vibrato crosses tolerance.
            float tol=p[5]*0.01f;
            float mag=std::abs(delta);
            float desired=mag<=tol ? 0.f : std::copysign((mag-tol)*p[2]*0.01f,delta);
            float speed=p[3]+human*110;
            shift += (desired-shift)*(speed<=0 ? 1.f : -std::expm1(-10.f/speed));
            // Keep the automatic trajectory running independently so that
            // leaving a lock returns exactly to the original correction.
            const float tick=float(i*hop);
            while(region<editCount && edits[region*5+1]<=tick) ++region;
            float manual=0, weight=0;
            if(region<editCount && tick>=edits[region*5]) {
                const float *r=edits+region*5;
                const float width=std::min((r[1]-r[0])*.5f,r[4]*rate*.001f);
                auto ease=[](float a) { return a*a*(3-2*a); };
                auto correction=[&](const float *q) {
                    return std::clamp(q[2]-midi,-12.f,12.f)*q[3]*.01f;
                };
                manual=correction(r);
                weight=1;
                // Adjacent locks meet at the same midpoint. Outside a lock
                // there is no extra transposition and no second shifter.
                if(tick-r[0]<width) {
                    float t=ease((tick-r[0])/width);
                    if(region && r[-4]==r[0]) manual+=(correction(r-5)-manual)*.5f*(1-t);
                    else weight=t;
                } else if(r[1]-tick<width) {
                    float t=ease((r[1]-tick)/width);
                    if(region+1<editCount && r[5]==r[1]) manual+=(correction(r+5)-manual)*.5f*(1-t);
                    else weight=t;
                }
                f.note=std::lround(r[2]);
            }
            f.shift=shift+(manual-shift)*weight;
            float targetWet=mix*std::min(1.f,std::abs(f.shift)*100.f);
            if (targetWet==0.f && wetSmooth==0.f) {
                f.wet=0.f;
            } else {
                wetSmooth += (targetWet-wetSmooth)*(targetWet>wetSmooth ? 0.55f : 0.35f);
                if (wetSmooth<1e-4f && targetWet==0.f) wetSmooth=0.f;
                f.wet=wetSmooth;
            }
        } else if (last && (std::abs(shift)>1e-4f || wetSmooth>1e-4f) && ++unvoiced<=3) {
            // Smooth brief 10-30 ms breathy/raspy YIN dropouts instead of snapping dry/shift to 0.
            shift *= 0.82f;
            wetSmooth *= 0.72f;
            f.shift=shift;
            f.wet=wetSmooth;
        } else {
            last=held=unvoiced=0;
            shift=0.f;
            wetSmooth=0.f;
        }
        indicators.push_back(f.hz);
        indicators.push_back(float(f.note));
    }
    signalsmith::stretch::SignalsmithStretch<float> stretch(42);
    stretch.configure(channels,16*hop,2*hop);
    const int delay=stretch.inputLatency()+stretch.outputLatency();
    std::vector<float> inputBlock(hop*channels),dry(hop*channels),result(hop*channels);
    std::vector<std::vector<float>> src(channels,std::vector<float>(hop)),dst=src;
    for (int64_t pos=0; pos<frames+delay; pos+=hop) {
        if (cancelled && (pos/hop)%32==0 && cancelled()) return false;
        std::fill(inputBlock.begin(),inputBlock.end(),0.f);
        if (pos<frames && reader.readFrames(pos,hop,inputBlock.data(),channels)!=std::min<int64_t>(hop,frames-pos)) return false;
        for (int i=0;i<hop;i++) for (int c=0;c<channels;c++) src[c][i]=inputBlock[i*channels+c];
        const Frame& f=curve[std::clamp<int64_t>((pos-stretch.inputLatency())/hop,0,curve.size()-1)];
        stretch.setTransposeSemitones(f.shift);
        stretch.setFormantFactor(1.f,p[6]>0.5f && f.hz>0);
        stretch.setFormantBase(f.hz/rate);
        stretch.process(src,hop,dst,hop);
        int skip=int(std::max<int64_t>(0,delay-pos));
        if (skip>=hop) continue;
        int64_t at=pos-delay+skip;
        int count=int(std::min<int64_t>(frames-at,hop-skip));
        if (reader.readFrames(at,count,dry.data(),channels)!=count) return false;
        for (int i=0;i<count;i++) {
            size_t j=(at+i)/hop;
            float t=float((at+i)%hop)/hop;
            float w=curve[j].wet*(1-t)+curve[std::min(j+1,curve.size()-1)].wet*t;
            for (int c=0;c<channels;c++) {
                int k=i*channels+c;
                float v=dry[k]+w*(dst[c][i+skip]-dry[k]);
                if (!std::isfinite(v)) return false;
                result[k]=v;
            }
        }
        writer.writeSamples(reinterpret_cast<const uint8_t*>(result.data()),count*channels*sizeof(float));
    }
    if(!writer.finalize()) return false;
    if(measureOutput) {
        // Preserve the pair layout used by the original indicator, then
        // append an independent YIN pass over the actual mixed output.
        WavReader measured;
        if(!measured.open(output,error) || measured.frames()!=frames) return false;
        std::fill(window.begin(),window.end(),0.f);
        for(size_t i=0;i<curve.size();++i) {
            if(cancelled && i%32==0 && cancelled()) return false;
            auto start=std::clamp<int64_t>(int64_t(i)*hop-2*hop,0,std::max<int64_t>(0,frames-4*hop));
            if(measured.readFrames(start,4*hop,window.data(),1)!=std::min<int64_t>(frames,4*hop)) return false;
            indicators.push_back(detect(window.data(),4*hop,rate));
        }
    }
    return true;
}
}
