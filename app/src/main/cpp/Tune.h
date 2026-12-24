// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "WavFile.h"
#include "StudioPitch.h"
#include "StudioPsola.h"
#include "vendor/signalsmith-stretch.h"
#include <cmath>
#include <algorithm>

namespace tune {
enum EngineMode : int {
    kEngineLegacy = 0,
    kEngineStudioPsola = 1,
    kEngineStudioStretch = 2,
};

struct PitchObs { float hz = 0.f; float conf = 0.f; float rms = 0.f; };

// Adapted from aubio pitchyin.c (Paul Brossier, 2003-2009, GPLv3+).
// Difference and cumulative normalization at a reduced analysis rate, extended with
// octave-error disambiguation and confidence scoring for breathy/raspy vocals.
inline PitchObs detectDetailed(const float *x, int n, int rate) {
    const int stride = std::max(1, rate/10000);
    const int size = n/(2*stride);
    if (size < 8 || size > 512) return {};
    float samples[1024], yin[512];
    float energy = 0;
    for (int i=0; i<2*size; ++i) {
        float sum=0;
        for (int k=0; k<stride; ++k) sum += x[i*stride+k];
        samples[i]=sum/stride;
        energy += samples[i]*samples[i];
    }
    if (energy < 2*size*1e-6f) return {};
    const float rms = std::sqrt(energy / (2*size));
    float total=0;
    yin[0]=1;
    const int minLag = std::max(4, int(std::floor(rate / (stride * 1100.f))));
    const int maxLag = std::min(size - 2, int(std::ceil(rate / (stride * 55.f))));
    int primaryLag = 0;
    int bestLag = 0;
    float bestVal = 1.f;
    for (int lag=1; lag<size; ++lag) {
        float diff=0;
        for (int j=0; j<size; ++j) {
            float d=samples[j]-samples[j+lag];
            diff += d*d;
        }
        total += diff;
        yin[lag]=total>0 ? diff*lag/total : 1;
        if (lag < minLag + 1 || lag > maxLag + 1) continue;
        float a=yin[lag-2], b=yin[lag-1], c=yin[lag];
        if (b<=a && b<c) {
            if (!primaryLag && b<0.15f) primaryLag = lag - 1;
            if (b<bestVal) { bestVal = b; bestLag = lag - 1; }
        }
    }
    int pick = primaryLag;
    // Allow slightly noisier breathy/raspy frames when voiced RMS is clear.
    if (!pick && bestLag && bestVal < 0.23f && rms > 0.01f) pick = bestLag;
    if (!pick) return {0.f, 0.f, rms};
    // Octave-error rejection: if periodicity at pick is imperfect (> 0.06) and the
    // subharmonic at 2*pick is substantially cleaner, prefer the true fundamental.
    if (yin[pick] > 0.06f && pick * 2 <= maxLag) {
        int subBest = 0;
        float subVal = yin[pick];
        for (int k = std::max(minLag, pick*2 - 2); k <= std::min(maxLag, pick*2 + 2); ++k) {
            if (yin[k] <= yin[k-1] && yin[k] < yin[k+1] && yin[k] < subVal * 0.72f && yin[k] < 0.16f) {
                subVal = yin[k];
                subBest = k;
            }
        }
        if (subBest) pick = subBest;
    }
    float a = yin[pick - 1], b = yin[pick], c = yin[pick + 1];
    float denom = a + c - 2*b;
    float delta = std::abs(denom) > 1e-7f ? std::clamp(0.5f*(a-c)/denom, -0.5f, 0.5f) : 0.f;
    float hz = rate / (stride * (pick + delta));
    if (hz < 55.f || hz > 1100.f) return {0.f, 0.f, rms};
    return {hz, std::clamp(1.f - b, 0.f, 1.f), rms};
}

inline float detect(const float *x, int n, int rate) {
    return detectDetailed(x, n, rate).hz;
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

struct Frame { float hz=0, conf=0, shift=0, wet=0, formantHz=0; int note=0; };

// Legacy engine (v0.9.6/v0.10.0) preserved intact for A/B comparison & existing projects.
inline bool renderLegacy(const std::string& input, const std::string& output, const float *p,
                         float mix, std::vector<float>& indicators, const std::function<bool()>& cancelled,
                         size_t editCount, bool measureOutput, float formantShiftSt, size_t editOffset) {
    if (!std::isfinite(formantShiftSt)) return false;
    formantShiftSt = std::clamp(formantShiftSt, -6.f, 6.f);
    // The worker receives sorted, non-overlapping source-frame ranges.
    const float *edits=p+editOffset;
    for(size_t i=0;i<editCount;++i) {
        const float *r=edits+i*5;
        for(int k=0;k<5;++k) if(!std::isfinite(r[k])) return false;
        if(r[0]<0 || r[1]<=r[0] || (i && r[0]<r[-4]) || r[2]<24 || r[2]>96 ||
           r[3]<0 || r[3]>100 || r[4]<10 || r[4]>350) return false;
    }
    WavReader reader;
    WavWriter writer;
    std::string error;
    if (!reader.open(input,error)) return false;
    int rate=reader.sampleRate(), hop=rate/100;
    int64_t frames=reader.frames();
    if (rate<16000 || rate>192000 || frames<1 || frames>500000000) return false;
    int channels=std::min(2, reader.channels());
    if (!writer.open(output,rate,WavWriter::Format::Float32,channels)) return false;
    const size_t N = (frames+hop-1)/hop;
    std::vector<Frame> curve(N);
    std::vector<float> rawMidi(N, 0.f);
    std::vector<float> cleanMidi(N, 0.f);
    std::vector<uint8_t> bridged(N, 0);
    std::vector<float> window(4*hop);
    // Pass 1: YIN pitch & confidence extraction across the full take.
    for (size_t i=0; i<N; ++i) {
        if (cancelled && i%32==0 && cancelled()) return false;
        int64_t start=std::clamp<int64_t>(int64_t(i)*hop-2*hop,0,std::max<int64_t>(0,frames-4*hop));
        if (reader.readFrames(start,4*hop,window.data(),1)!=std::min<int64_t>(frames,4*hop)) return false;
        PitchObs obs = detectDetailed(window.data(),4*hop,rate);
        curve[i].hz = obs.hz;
        curve[i].conf = obs.conf;
        if (obs.hz > 0.f) {
            rawMidi[i] = 69.f + 12.f*std::log2(obs.hz/440.f);
            cleanMidi[i] = rawMidi[i];
        }
    }
    // Pass 2: Bidirectional isolated octave-glitch repair & 1-2 hop breathy-dropout bridging.
    for (size_t i=0; i<N; ++i) {
        if (rawMidi[i] > 0.f) {
            int l = -1, r = -1;
            for (int d=1; d<=3 && int(i)-d>=0; ++d) if (rawMidi[i-d] > 0.f) { l = int(i)-d; break; }
            for (int d=1; d<=3 && i+d<N; ++d) if (rawMidi[i+d] > 0.f) { r = int(i)+d; break; }
            if (l >= 0 && r >= 0 && std::abs(rawMidi[l] - rawMidi[r]) < 2.0f) {
                float mid = 0.5f*(rawMidi[l] + rawMidi[r]);
                float diff = rawMidi[i] - mid;
                if (diff > 10.5f && diff < 13.5f) {
                    cleanMidi[i] = rawMidi[i] - 12.f;
                    curve[i].hz *= 0.5f;
                } else if (diff < -10.5f && diff > -13.5f) {
                    cleanMidi[i] = rawMidi[i] + 12.f;
                    curve[i].hz *= 2.f;
                }
            }
        }
    }
    for (size_t i=1; i+1<N; ++i) {
        if (cleanMidi[i] > 0.f) continue;
        int l = -1, r = -1;
        for (int d=1; d<=2 && int(i)-d>=0; ++d) if (cleanMidi[i-d] > 0.f) { l = int(i)-d; break; }
        for (int d=1; d<=2 && i+d<N; ++d) if (cleanMidi[i+d] > 0.f) { r = int(i)+d; break; }
        if (l >= 0 && r >= 0 && (r - l) <= 3 && std::abs(cleanMidi[l] - cleanMidi[r]) < 1.5f) {
            float frac = float(int(i) - l) / float(r - l);
            cleanMidi[i] = cleanMidi[l] + frac*(cleanMidi[r] - cleanMidi[l]);
            bridged[i] = 1;
        }
    }
    // Pass 3: Bidirectional pitch-center decomposition (separates note center & slow drift
    // from ~4.5-7 Hz natural vibrato without hard-cutoff cliffs across short transitions).
    std::vector<float> centerMidi(N, 0.f);
    constexpr float kLegacySigmaSt = 0.45f;
    constexpr float kLegacyInvTwoSigmaSq = 0.5f / (kLegacySigmaSt * kLegacySigmaSt);
    for (size_t i=0; i<N; ++i) {
        if (cleanMidi[i] <= 0.f) continue;
        const float centerConf = std::clamp(curve[i].conf, 0.15f, 1.f);
        float wsum = centerConf, vsum = centerConf * cleanMidi[i];
        const int half = 10; // +/- 100 ms (~210 ms total)
        auto tukey = [](int ad) -> float {
            if (ad <= 7) return 1.f;
            if (ad == 8) return 0.75f;
            if (ad == 9) return 0.50f;
            return 0.25f;
        };
        for (int dir : {-1, 1}) {
            for (int step = 1; step <= half; ++step) {
                int j = int(i) + dir * step;
                if (j < 0 || j >= int(N) || cleanMidi[j] <= 0.f) break;
                const float diff = cleanMidi[j] - cleanMidi[i];
                const float rangeW = std::exp(-diff * diff * kLegacyInvTwoSigmaSq);
                const float confW = std::clamp(curve[j].conf, 0.15f, 1.f);
                const float w = tukey(step) * rangeW * confW;
                wsum += w;
                vsum += w * cleanMidi[j];
            }
        }
        centerMidi[i] = vsum / wsum;
    }

    const bool doFormantShift = std::abs(formantShiftSt) > 0.01f;
    size_t region=0;
    float shift=0, wetSmooth=0, lastVoicedHz=0;
    int last=0, held=0, unvoiced=0;
    indicators.clear();
    indicators.push_back(float(hop));
    for (size_t i=0; i<N; ++i) {
        Frame& f=curve[i];
        const bool active = cleanMidi[i] > 0.f;
        if (active) {
            unvoiced=0;
            const float midi = cleanMidi[i];
            const float center = centerMidi[i];
            if (f.hz > 0.f) lastVoicedHz = f.hz;
            else if (lastVoicedHz <= 0.f) lastVoicedHz = 440.f * std::pow(2.f, (midi - 69.f) / 12.f);
            f.formantHz = lastVoicedHz;
            // Bidirectional target selection with hysteresis + lookahead stability.
            const float targetBasis = p[4] > 0.f ? center : midi;
            f.note = target(targetBasis, int(p[0]), int(p[1]));
            if (last && f.note != last) {
                const float hyst = p[4] > 0.f ? 0.12f : 0.06f;
                if (std::abs(targetBasis - last) < std::abs(targetBasis - f.note) + hyst) {
                    f.note = last;
                } else if (p[4] > 0.f) {
                    // Confirm note change persists into future frames (prevents 1-hop target flicker).
                    int agree = 0, seen = 0;
                    for (int d=1; d<=3 && i+d<N; ++d) {
                        if (cleanMidi[i+d] <= 0.f) continue;
                        seen++;
                        if (target(centerMidi[i+d], int(p[0]), int(p[1])) == f.note) agree++;
                    }
                    if (seen >= 2 && agree < 2) f.note = last;
                }
            }
            held = last==f.note ? held+1 : 0;
            last = f.note;
            // Separate pitch center/drift error from natural vibrato oscillation.
            const float human = p[4]*0.01f*std::min(1.f, held/12.f);
            const float vibratoDev = midi - center;
            const float centerErr = float(f.note) - center;
            const float vibratoKeep = human * 0.85f;
            const float effDelta = centerErr - vibratoDev * (1.f - vibratoKeep);
            // Continuous soft deadzone avoids step-jump warble when vibrato crosses tolerance.
            const float tol = p[5]*0.01f;
            const float mag = std::abs(effDelta);
            const float desired = mag<=tol ? 0.f : std::copysign((mag-tol)*p[2]*0.01f, effDelta);
            const float speed = p[3] + human*45.f;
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
                    // Center-anchored region lock preserves natural vibrato when Humanize > 0,
                    // while staying exact when Humanize == 0.
                    const float regErr = (q[2] - center) - vibratoDev * (1.f - vibratoKeep);
                    return std::clamp(regErr,-12.f,12.f)*q[3]*.01f;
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
            const float shiftWet = std::min(1.f, std::abs(f.shift)*100.f);
            const float targetWet = mix * (doFormantShift ? 1.f : shiftWet);
            if (targetWet==0.f && wetSmooth==0.f) {
                f.wet=0.f;
            } else {
                wetSmooth += (targetWet-wetSmooth)*(targetWet>wetSmooth ? 0.55f : 0.35f);
                if (wetSmooth<1e-4f && targetWet==0.f) wetSmooth=0.f;
                f.wet=wetSmooth;
            }
        } else if (last && (std::abs(shift)>1e-4f || wetSmooth>1e-4f) && ++unvoiced<=3) {
            // Smooth brief 10-30 ms breathy/raspy dropouts while holding formant base pitch.
            shift *= 0.82f;
            wetSmooth *= 0.72f;
            f.shift=shift;
            f.wet=wetSmooth;
            f.formantHz=lastVoicedHz;
        } else {
            last=held=unvoiced=0;
            shift=0.f;
            wetSmooth=0.f;
            f.formantHz=0.f;
        }
        indicators.push_back(f.hz);
        indicators.push_back(float(f.note));
    }
    signalsmith::stretch::SignalsmithStretch<float> stretch(42);
    // 160 ms block / 20 ms hop (8x overlap): required for <10 cent precision on low-register male vocals (82 Hz).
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
        const bool preserveFormants = p[6]>0.5f && f.formantHz>0.f;
        if (doFormantShift && f.formantHz>0.f) {
            stretch.setFormantSemitones(formantShiftSt, preserveFormants);
        } else {
            stretch.setFormantFactor(1.f, preserveFormants);
        }
        stretch.setFormantBase(f.formantHz/rate);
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

// Studio-grade offline vocal tuning (SwiftF0 + 48 kHz sub-cent refiner + consonant guard +
// note-aware contour + selectable TD-PSOLA or vocal-tuned Signalsmith Stretch backend).
inline bool renderStudio(const std::string& input, const std::string& output, const float *p,
                         float mix, std::vector<float>& indicators, const std::function<bool()>& cancelled,
                         size_t editCount, bool measureOutput, float formantShiftSt, size_t editOffset,
                         int engine, bool hfAirSplit = false) {
    if (!std::isfinite(formantShiftSt) || !std::isfinite(mix)) return false;
    formantShiftSt = std::clamp(formantShiftSt, -6.f, 6.f);
    mix = std::clamp(mix, 0.f, 1.f);

    const float *edits = p + editOffset;
    for (size_t i = 0; i < editCount; ++i) {
        const float *r = edits + i * 5;
        for (int k = 0; k < 5; ++k) if (!std::isfinite(r[k])) return false;
        if (r[0] < 0 || r[1] <= r[0] || (i && r[0] < r[-4]) || r[2] < 24 || r[2] > 96 ||
            r[3] < 0 || r[3] > 100 || r[4] < 10 || r[4] > 350) return false;
    }

    WavReader reader;
    WavWriter writer;
    std::string error;
    if (!reader.open(input, error)) return false;
    const int rate = reader.sampleRate();
    const int64_t frames = reader.frames();
    if (rate < 16000 || rate > 192000 || frames < 1 || frames > 500000000) return false;
    const int channels = std::min(2, reader.channels());
    if (!writer.open(output, rate, WavWriter::Format::Float32, channels)) return false;

    // Load full take into de-interleaved channels + mono sum for non-causal analysis & GCI tracking
    std::vector<std::vector<float>> inCh(channels, std::vector<float>(frames, 0.f));
    std::vector<float> mono(frames, 0.f);
    {
        constexpr int64_t kChunk = 65536;
        std::vector<float> inter(size_t(kChunk) * channels);
        for (int64_t pos = 0; pos < frames; pos += kChunk) {
            if (cancelled && cancelled()) return false;
            const int64_t cnt = std::min<int64_t>(kChunk, frames - pos);
            if (reader.readFrames(pos, cnt, inter.data(), channels) != cnt) return false;
            if (channels == 1) {
                std::copy(inter.data(), inter.data() + cnt, inCh[0].data() + pos);
                std::copy(inter.data(), inter.data() + cnt, mono.data() + pos);
            } else {
                for (int64_t i = 0; i < cnt; ++i) {
                    const float l = inter[2 * i];
                    const float r = inter[2 * i + 1];
                    inCh[0][pos + i] = l;
                    inCh[1][pos + i] = r;
                    mono[pos + i] = 0.5f * (l + r);
                }
            }
        }
    }

    // 1. Studio Hybrid Analysis: SwiftF0 v0.3.0 + 48 kHz Sub-Cent Refiner + Consonant/Plosive Guard
    studio_pitch::AnalysisResult analysis = studio_pitch::analyzeStudioHybrid(
            mono.data(), size_t(frames), rate, cancelled);
    if (cancelled && cancelled()) return false;

    // 2. Note-Aware Target Selection, Drift/Vibrato Separation & Vocal Editor Region Override
    studio_pitch::ContourParams cp;
    cp.key = int(std::lround(p[0]));
    cp.scale = int(std::lround(p[1]));
    cp.strengthPct = p[2];
    cp.retuneMs = p[3];
    cp.humanizePct = p[4];
    cp.toleranceCt = p[5];
    cp.preserveFormants = p[6] > 0.5f;
    cp.formantShiftSt = formantShiftSt;
    std::vector<studio_pitch::ContourFrame> contour = studio_pitch::computeStudioContour(
            analysis, cp, edits, editCount);

    // Populate indicators on the standard 10 ms grid (identical layout to Legacy for PitchPlot & UI)
    const int outHop = std::max(1, rate / 100);
    const size_t nOut = size_t((frames + outHop - 1) / outHop);
    indicators.clear();
    indicators.reserve(1 + nOut * (measureOutput ? 3 : 2));
    indicators.push_back(float(outHop));
    for (size_t j = 0; j < nOut; ++j) {
        const size_t k = std::min(contour.size() - 1,
                                  size_t(int64_t(j) * outHop / std::max(1, analysis.hop)));
        const auto& cf = contour[k];
        indicators.push_back(cf.voiced ? cf.inHz : 0.f);
        indicators.push_back(cf.voiced ? float(cf.targetNote) : 0.f);
    }

    // 3. Resynthesis: Studio TD-PSOLA (engine==1) or Vocal-Tuned Studio Stretch (engine==2)
    std::vector<std::vector<float>> outCh;
    if (engine == kEngineStudioPsola) {
        if (!studio_psola::render(mono, inCh, rate, analysis.hop, contour,
                                  cp.preserveFormants, formantShiftSt, mix, outCh,
                                  cancelled, hfAirSplit)) {
            return false;
        }
    } else {
        // Studio Stretch: same StudioPitch front-end + vocal-tuned Signalsmith Stretch
        // (80 ms block / 10 ms hop = 8x overlap, 8 kHz tonality limit, continuous formantBase,
        // NO mid-vowel shiftWet comb-filtering, bit-exact dry passthrough on consonants/unvoiced).
        outCh = inCh;
        const bool doFormantShift = std::abs(formantShiftSt) > 0.01f;
        const size_t N = contour.size();

        // Build per-frame active-island mask (1.0 continuously across voiced islands that need shift/formant)
        std::vector<uint8_t> activeFrame(N, 0);
        bool anyActive = false;
        for (size_t i = 0; i < N;) {
            if (!contour[i].voiced) { ++i; continue; }
            size_t end = i;
            float maxAbsShift = 0.f;
            while (end < N && contour[end].voiced) {
                maxAbsShift = std::max(maxAbsShift, std::abs(contour[end].shiftSt));
                ++end;
            }
            if (maxAbsShift >= 1e-4f || doFormantShift) {
                for (size_t k = i; k < end; ++k) activeFrame[k] = 1;
                anyActive = true;
            }
            i = end;
        }

        if (anyActive && mix > 1e-5f) {
            // Smooth per-sample wet envelope: 1.0 throughout active voiced islands, 0.0 on unvoiced,
            // with 10 ms raised-cosine transitions strictly at island boundaries.
            std::vector<float> wetEnv(frames, 0.f);
            const int64_t fadeLen = std::clamp<int64_t>(int64_t(std::lround(rate * 0.010)), 16, 1024);
            for (size_t i = 0; i < N;) {
                if (!activeFrame[i]) { ++i; continue; }
                size_t end = i;
                while (end < N && activeFrame[end]) ++end;
                const int64_t s0 = std::max<int64_t>(0, int64_t(i) * analysis.hop);
                const int64_t s1 = std::min<int64_t>(frames, int64_t(end) * analysis.hop);
                const bool touchStart = (i == 0);
                const bool touchEnd = (end >= N);
                const int64_t len = s1 - s0;
                const int64_t fIn = touchStart ? 0 : std::min(fadeLen, len / 2);
                const int64_t fOut = touchEnd ? 0 : std::min(fadeLen, len / 2);
                for (int64_t n = 0; n < len; ++n) {
                    float w = 1.f;
                    if (fIn > 0 && n < fIn) {
                        w = std::min(w, 0.5f * (1.f - std::cos(studio_pitch::kPi * float(n) / float(fIn))));
                    }
                    if (fOut > 0 && (len - 1 - n) < fOut) {
                        w = std::min(w, 0.5f * (1.f - std::cos(studio_pitch::kPi * float(len - 1 - n) / float(fOut))));
                    }
                    wetEnv[s0 + n] = std::max(wetEnv[s0 + n], w * mix);
                }
                i = end;
            }

            signalsmith::stretch::SignalsmithStretch<float> stretch(42);
            const int blockSamples = std::max(512, int(std::lround(rate * 0.120)));
            const int intervalSamples = std::max(64, int(std::lround(rate * 0.015)));
            stretch.configure(channels, blockSamples, intervalSamples);
            const int inLat = stretch.inputLatency();
            const int delay = inLat + stretch.outputLatency();
            const int procHop = std::max(1, analysis.hop);  // 5 ms control updates
            const float tonalityLimit = std::min(0.45f, 8000.f / float(rate));

            std::vector<std::vector<float>> src(channels, std::vector<float>(procHop));
            std::vector<std::vector<float>> dst(channels, std::vector<float>(procHop));
            float holdShift = 0.f;
            float holdFormantHz = contour.empty() ? 200.f : contour[0].formantHz;

            for (int64_t pos = 0; pos < frames + delay; pos += procHop) {
                if (cancelled && ((pos / procHop) & 31) == 0 && cancelled()) return false;
                for (int c = 0; c < channels; ++c) {
                    for (int i = 0; i < procHop; ++i) {
                        const int64_t idx = pos + i;
                        src[c][i] = (idx < frames) ? inCh[c][idx] : 0.f;
                    }
                }
                // Align contour lookup to the STFT analysis center (pos - inputLatency)
                const int64_t ctrlSample = std::clamp<int64_t>(pos - inLat + procHop / 2, 0, frames - 1);
                const size_t cIdx = std::min(N - 1, size_t(ctrlSample / analysis.hop));
                const auto& cf = contour[cIdx];
                if (cf.voiced) {
                    holdShift = cf.shiftSt;
                    if (cf.formantHz > 40.f) holdFormantHz = cf.formantHz;
                } else {
                    holdShift *= 0.85f;  // smooth decay in unused unvoiced frames
                }
                stretch.setTransposeSemitones(holdShift, tonalityLimit);
                const bool preserve = cp.preserveFormants && holdFormantHz > 40.f;
                if (doFormantShift && holdFormantHz > 40.f) {
                    stretch.setFormantSemitones(formantShiftSt, preserve);
                } else {
                    stretch.setFormantFactor(1.f, preserve);
                }
                if (holdFormantHz > 40.f) stretch.setFormantBase(holdFormantHz / float(rate));

                stretch.process(src, procHop, dst, procHop);

                const int skip = int(std::max<int64_t>(0, delay - pos));
                if (skip >= procHop) continue;
                const int64_t at = pos - delay + skip;
                const int count = int(std::min<int64_t>(frames - at, procHop - skip));
                for (int i = 0; i < count; ++i) {
                    const float w = wetEnv[at + i];
                    if (w <= 0.f) continue;
                    for (int c = 0; c < channels; ++c) {
                        const float dry = inCh[c][at + i];
                        const float v = dry + w * (dst[c][i + skip] - dry);
                        if (!std::isfinite(v)) return false;
                        outCh[c][at + i] = v;
                    }
                }
            }
        }
    }

    // 4. Write rendered Float32 WAV
    {
        constexpr int64_t kChunk = 65536;
        std::vector<float> inter(size_t(kChunk) * channels);
        for (int64_t pos = 0; pos < frames; pos += kChunk) {
            if (cancelled && cancelled()) return false;
            const int64_t cnt = std::min<int64_t>(kChunk, frames - pos);
            if (channels == 1) {
                std::copy(outCh[0].data() + pos, outCh[0].data() + pos + cnt, inter.data());
            } else {
                for (int64_t i = 0; i < cnt; ++i) {
                    inter[2 * i] = outCh[0][pos + i];
                    inter[2 * i + 1] = outCh[1][pos + i];
                }
            }
            writer.writeSamples(reinterpret_cast<const uint8_t*>(inter.data()),
                                size_t(cnt) * channels * sizeof(float));
        }
    }
    if (!writer.finalize()) return false;

    // 5. Independent high-precision output pitch trace for PitchPlot / Vocal Editor
    if (measureOutput) {
        std::vector<float> outMono(frames);
        if (channels == 1) {
            outMono = outCh[0];
        } else {
            for (int64_t i = 0; i < frames; ++i) outMono[i] = 0.5f * (outCh[0][i] + outCh[1][i]);
        }
        studio_pitch::AnalysisResult outAna = studio_pitch::analyzeStudioHybrid(
                outMono.data(), size_t(frames), rate, cancelled);
        if (cancelled && cancelled()) return false;
        for (size_t j = 0; j < nOut; ++j) {
            const size_t k = std::min(outAna.frames.size() - 1,
                                      size_t(int64_t(j) * outHop / std::max(1, outAna.hop)));
            indicators.push_back(outAna.frames[k].voiced ? outAna.frames[k].hz : 0.f);
        }
    }
    return true;
}

// Worker entry point. Preserves Legacy (engine == 0) bit-for-bit; routes engine 1/2 to Studio DSP.
inline bool render(const std::string& input, const std::string& output, const float *p,
                   float mix, std::vector<float>& indicators, const std::function<bool()>& cancelled = {},
                   size_t editCount=0, bool measureOutput=false, float formantShiftSt=0.f,
                   size_t editOffset=7, int engine = kEngineLegacy, bool hfAirSplit = false) {
    if (engine == kEngineStudioPsola || engine == kEngineStudioStretch) {
        return renderStudio(input, output, p, mix, indicators, cancelled, editCount,
                            measureOutput, formantShiftSt, editOffset, engine, hfAirSplit);
    }
    return renderLegacy(input, output, p, mix, indicators, cancelled, editCount,
                        measureOutput, formantShiftSt, editOffset);
}
}


