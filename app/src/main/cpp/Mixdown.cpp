#include "VocalPocket.h"
#include "Mixdown.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <memory>

#include "EffectHost.h"
#include "Mix.h"
#include "ShoegazeSynth.h"
#include "WavFile.h"

namespace {

constexpr int kChunk = 4096;

void applyInstAutomationAt(const AutoSet& set, int64_t frame, ShoegazeSynth& synth) {
    for (const AutoLaneC& lane : set.lanes) {
        if (lane.kind != kAutoInstParam || lane.points.empty() || lane.port < 0) continue;
        synth.setParam(lane.port, lane.eval(frame, synth.getParam(lane.port)));
    }
}

}  // namespace

std::string renderMixdown(const std::vector<MixdownTrack>& tracks, const MixdownTrack& master,
                          const SampleBank& bank, const HitList& hits, int sampleRate,
                          const std::string& outPath, RenderOptions options, RenderStats* stats) {
    int64_t endFrame = 0;
    for (const MixdownTrack& t : tracks) {
        for (const ClipRef& c : t.clips)
            endFrame = std::max(endFrame, c.timelineStart + c.length);
        if (t.isInstrument && !t.instrumentFrozen)
            endFrame = std::max(endFrame, t.midiSequence.endFrame);
    }
    for (const SampleHit& h : hits.hits)
        if (h.sample >= 0 && h.sample < static_cast<int>(bank.samples.size()))
            endFrame = std::max(endFrame, h.frame + bank.samples[h.sample].frames);
    if (endFrame == 0) return "nothing to render";
    if (stats) *stats = {};
    const int64_t eventEnd = endFrame;
    const bool bounded = options.until > 0;
    const bool automatic = options.tailMs == 0 && !bounded;
    const int tailMs = automatic ? 60000 : options.tailMs < 0 ? 1000 : std::clamp(options.tailMs, 50, 120000);
    endFrame = bounded ? options.until : eventEnd + int64_t(sampleRate)*tailMs/1000;
    if (options.from < 0 || options.from >= endFrame || endFrame-options.from > 1073741800LL)
        return "invalid WAV duration";
    // Silence between repeats is not decay. Allow the longest series of
    // two-second taps including a further bus delay and reverb pre-delay.
    auto waitMs = [](const MixdownTrack& t) {
        int wait = 0;
        if (t.isInstrument && !t.instrumentFrozen) wait += 2200;
        for (const auto& id : t.effectIds) {
            if (id == "builtin:paw_delay") wait += 2050;
            else if (id == "builtin:paw_reverb" || id == "builtin:aw_galactic") wait += 600;
            else if (id.find("builtin:") != 0) wait += 3000;
        }
        return wait;
    };
    int longest = 0;
    for (const auto& track : tracks) longest = std::max(longest, waitMs(track));
    const int64_t quietFrames = int64_t(sampleRate)*(500 + longest + waitMs(master))/1000;
    int64_t lastSound = eventEnd;
    const int64_t fade = options.tailMs >= 0 && !bounded ? sampleRate / 50 : 0;

    WavWriter writer;
    if (!writer.open(outPath, sampleRate, WavWriter::Format::I16, 2))
        return "cannot create " + outPath;

    const bool anySolo =
            std::any_of(tracks.begin(), tracks.end(), [](const MixdownTrack& t) { return t.solo; });

    // Fresh effect & instrument instances per render; live chains keep their state.
    struct TrackState {
        const MixdownTrack* model;
        TimelineRenderer renderer;
        float left = 0, right = 0;
        std::unique_ptr<EffectChain> chain;
        std::unique_ptr<ShoegazeSynth> synth;
        bool hasInstAuto = false;
        std::vector<float> buf;
        VocalPocket pocket;
        std::vector<float> curve;
    };
    std::vector<TrackState> states;
    states.reserve(tracks.size());
    for (const MixdownTrack& t : tracks) {
        TrackState st;
        st.model = &t;
        if (t.pocketSource > 0) st.curve.resize(kChunk);
        st.buf.assign(kChunk * 2, 0.0f);
        if (!t.effectIds.empty())
            st.chain.reset(EffectHost::instance().buildChain(t.effectIds, t.effectValues,
                                                             t.effectBypasses, t.effectMixes,
                                                             sampleRate, kChunk));
        if (t.isInstrument && !t.instrumentFrozen) {
            st.synth = std::make_unique<ShoegazeSynth>();
            st.synth->prepare(sampleRate, t.bpm);
            st.synth->setParams(t.instParams);
            st.synth->setSampleSet(t.instSamples.get());
            for (const auto& lane : t.automation.lanes) {
                if (lane.kind == kAutoInstParam && !lane.points.empty()) {
                    st.hasInstAuto = true;
                    break;
                }
            }
        }
        states.push_back(std::move(st));
    }
    std::unique_ptr<EffectChain> masterChain;
    if (!master.effectIds.empty())
        masterChain.reset(EffectHost::instance().buildChain(master.effectIds, master.effectValues,
                                                            master.effectBypasses,
                                                            master.effectMixes,
                                                            sampleRate, kChunk));

    std::vector<float> mixBuf(kChunk * 2);
    float masterL = 0, masterR = 0;
    VoicePool voices;
    voices.adopt(&bank);
    std::vector<int16_t> pcm(kChunk * 2);

    for (int64_t pos = 0; pos < endFrame; pos += kChunk) {
        const int frames = static_cast<int>(std::min<int64_t>(kChunk, endFrame - pos));
        std::memset(mixBuf.data(), 0, sizeof(float) * 2 * frames);

        // Clips first, then instruments and sampler voices on top, then chains and faders:
        // identical order to the live callback.
        for (TrackState& st : states) {
            st.renderer.render(st.model->clips, pos, frames, st.buf.data());
            if (st.synth) {
                if (st.hasInstAuto) {
                    for (int off = 0; off < frames;) {
                        const int64_t at = pos + off;
                        const int n = std::min(64 - static_cast<int>(at & 63), frames - off);
                        applyInstAutomationAt(st.model->automation, at - (at & 63), *st.synth);
                        st.synth->renderScheduled(&st.model->midiSequence, at, n,
                                                  st.buf.data() + 2 * off, true);
                        off += n;
                    }
                } else {
                    st.synth->renderScheduled(&st.model->midiSequence, pos, frames, st.buf.data(), true);
                }
            }
        }
        voices.startHits(hits, pos, frames, 0);
        voices.render(frames, [&states](int trackId) -> float* {
            for (TrackState& st : states)
                if (st.model->id == trackId) return st.buf.data();
            return nullptr;
        });

        for (TrackState& st : states) {
            if (st.curve.empty()) continue;
            for (const auto& src : states) {
                if (src.model->id != st.model->pocketSource || &src == &st ||
                    src.model->mute || (anySolo && !src.model->solo)) continue;
                st.pocket.prepare(st.curve.data(), frames, sampleRate, src.buf.data(), frames,
                                  st.model->pocketDepth);
                break;
            }
        }
        for (TrackState& st : states) {
            st.pocket.apply(st.buf.data(), st.curve.data(), frames, sampleRate);
            const MixdownTrack& t = *st.model;
            if (t.mute || (anySolo && !t.solo)) continue;
            processBus(st.buf.data(), mixBuf.data(), frames, pos, t.gain, t.pan, false, true,
                       st.chain.get(), &t.automation, st.left, st.right, true, -1, -1, sampleRate);
        }
        processBus(mixBuf.data(), mixBuf.data(), frames, pos, master.gain, master.pan, false,
                   false, masterChain.get(), &master.automation, masterL, masterR, true, -1, -1, sampleRate);

        const int first = static_cast<int>(std::clamp<int64_t>(options.from-pos, 0, frames));
        for (int i = first; i < frames; ++i) {
            const int64_t at = pos + i;
            const float scale = master.mute ? 0.f : fade && at >= endFrame-fade
                    ? static_cast<float>(endFrame-1-at)/fade : 1.f;
            const float l = mixBuf[2*i]*scale, r = mixBuf[2*i+1]*scale;
            if (!std::isfinite(l) || !std::isfinite(r)) return "non-finite processing output";
            const float peak = std::max(std::fabs(l), std::fabs(r));
            if (automatic && peak >= 0.000031623f) lastSound = std::max(lastSound, at+1); // -90 dBFS
            if (stats && peak > 1.f) {
                if (!stats->overFrames) stats->firstOver = at;
                ++stats->overFrames;
            }
            pcm[2*i] = static_cast<int16_t>(std::lround(std::clamp(l,-1.f,1.f)*32767.f));
            pcm[2*i+1] = static_cast<int16_t>(std::lround(std::clamp(r,-1.f,1.f)*32767.f));
        }
        if (frames > first)
            writer.writeSamples(reinterpret_cast<const uint8_t*>(pcm.data()+first*2),
                                static_cast<size_t>(frames-first)*4);
        if (automatic && pos+frames-lastSound >= quietFrames) break;
        if (stats && automatic && pos+frames >= endFrame) stats->limitReached = true;
    }

    if (!writer.finalize()) return "failed writing " + outPath;
    return "";
}
