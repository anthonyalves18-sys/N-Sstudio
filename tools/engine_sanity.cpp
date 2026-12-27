#include "VocalPocket.h"
// Host-side sanity checks for the engine layers that don't need Android:
// WavReader, TimelineRenderer, peaks, the LADSPA host with the built-in
// effects, and the offline mixdown. Build and run:
//
//   g++ -O2 -std=c++17 -Wall -Wextra -Iapp/src/main/cpp tools/engine_sanity.cpp
//       app/src/main/cpp/{WavFile,Timeline,Peaks,EffectHost,Mixdown,Sampler}.cpp
//       app/src/main/cpp/effects/BuiltinEffects.cpp -ldl
//       -o /tmp/engine_sanity && /tmp/engine_sanity   (one line)
//
// Exits nonzero on any failure. Temp files land in /tmp.

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "EffectHost.h"
#include "Mix.h"
#include "Audition.h"
#include "effects/BuiltinEffects.h"
#include "Mixdown.h"
#include "Peaks.h"
#include "Timeline.h"
#include "WavFile.h"

static int gFailures = 0;

static void check(bool ok, const std::string& name) {
    printf("%s  %s\n", ok ? "PASS" : "FAIL", name.c_str());
    if (!ok) ++gFailures;
}

// Writes a mono 16-bit WAV whose sample at frame i is (i % 1000) / 1000.0
// scaled to int16, so the content is position-identifiable for placement tests.
static std::string writeRampTake(const std::string& path, int frames) {
    WavWriter w;
    w.open(path, 48000, WavWriter::Format::I16, 1);
    std::vector<int16_t> data(frames);
    for (int i = 0; i < frames; ++i)
        data[i] = static_cast<int16_t>(std::lround((i % 1000) / 1000.0 * 32767.0));
    w.writeSamples(reinterpret_cast<const uint8_t*>(data.data()), data.size() * 2);
    w.finalize();
    return path;
}

static float rampValue(int frame) {
    return static_cast<float>(std::lround((frame % 1000) / 1000.0 * 32767.0)) / 32768.0f;
}

static void testWavRoundTrip() {
    // Stereo 16-bit round trip, sample-exact.
    const std::string path = "/tmp/ov_rt.wav";
    WavWriter w;
    w.open(path, 48000, WavWriter::Format::I16, 2);
    std::vector<int16_t> data;
    for (int i = 0; i < 300; ++i) {
        data.push_back(static_cast<int16_t>(i * 100 - 15000));
        data.push_back(static_cast<int16_t>(-i * 100 + 15000));
    }
    w.writeSamples(reinterpret_cast<const uint8_t*>(data.data()), data.size() * 2);
    check(w.finalize(), "WavWriter finalize (stereo)");

    WavReader r;
    std::string err;
    check(r.open(path, err), "WavReader open: " + err);
    check(r.channels() == 2 && r.frames() == 300 && r.sampleRate() == 48000,
          "WavReader header fields");

    std::vector<float> buf(300 * 2, -9.0f);
    const int64_t got = r.readFrames(0, 300, buf.data(), 2);
    bool exact = (got == 300);
    for (int i = 0; i < 300 && exact; ++i) {
        exact = buf[2 * i] == data[2 * i] / 32768.0f && buf[2 * i + 1] == data[2 * i + 1] / 32768.0f;
    }
    check(exact, "WavReader 16-bit stereo bit-exact");

    // Offset read + EOF clamp.
    const int64_t got2 = r.readFrames(290, 100, buf.data(), 2);
    check(got2 == 10 && buf[0] == data[580] / 32768.0f, "WavReader offset read + EOF clamp");

    // Mono source duplicated to stereo.
    writeRampTake("/tmp/ov_mono.wav", 100);
    WavReader rm;
    check(rm.open("/tmp/ov_mono.wav", err), "WavReader mono open");
    std::vector<float> sbuf(100 * 2, -9.0f);
    rm.readFrames(0, 100, sbuf.data(), 2);
    check(sbuf[0] == sbuf[1] && sbuf[42 * 2] == sbuf[42 * 2 + 1] && sbuf[42 * 2] == rampValue(42),
          "mono take duplicated to both channels");
}

static void testTimelineRender() {
    writeRampTake("/tmp/ov_take.wav", 48000);
    TimelineRenderer renderer;

    // One clip: take frames [1000, 3000) placed at timeline 5000.
    std::vector<ClipRef> clips = {{"/tmp/ov_take.wav", 1000, 2000, 5000}};
    std::vector<float> buf(512 * 2);

    // Window fully inside the clip: timeline 6000 -> take frame 2000.
    renderer.render(clips, 6000, 512, buf.data());
    bool ok = true;
    for (int i = 0; i < 512 && ok; ++i) ok = buf[2 * i] == rampValue(2000 + i);
    check(ok, "clip window maps timeline to take frames (srcStart + trim)");

    // Window straddling the clip start: silence before, content from exactly
    // frame 5000 (timeline) == take frame 1000.
    renderer.render(clips, 4800, 512, buf.data());
    ok = true;
    for (int i = 0; i < 200 && ok; ++i) ok = buf[2 * i] == 0.0f;
    check(ok, "silence before clip start");
    ok = true;
    for (int i = 200; i < 512 && ok; ++i) ok = buf[2 * i] == rampValue(1000 + i - 200);
    check(ok, "content begins exactly at clip start");

    // Window straddling the clip end (timeline 7000): content then silence.
    renderer.render(clips, 6900, 512, buf.data());
    ok = true;
    for (int i = 0; i < 100 && ok; ++i) ok = buf[2 * i] == rampValue(2900 + i);
    for (int i = 100; i < 512 && ok; ++i) ok = buf[2 * i] == 0.0f;
    check(ok, "content ends exactly at clip end");

    // Split invariant: [1000,3000)@5000 == [1000,1500)@5000 + [1500,3000)@5500.
    std::vector<ClipRef> split = {{"/tmp/ov_take.wav", 1000, 500, 5000},
                                  {"/tmp/ov_take.wav", 1500, 1500, 5500}};
    std::vector<float> whole(1024 * 2), parts(1024 * 2);
    renderer.render(clips, 5200, 1024, whole.data());
    renderer.render(split, 5200, 1024, parts.data());
    check(std::memcmp(whole.data(), parts.data(), sizeof(float) * 1024 * 2) == 0,
          "split clips render identically to the original");

    // Overlapping duplicates do not sum: the top one plays alone.
    std::vector<ClipRef> dup = {{"/tmp/ov_take.wav", 1000, 500, 5000},
                                {"/tmp/ov_take.wav", 1000, 500, 5000}};
    renderer.render(dup, 5000, 256, buf.data());
    ok = true;
    for (int i = 0; i < 256 && ok; ++i) ok = buf[2 * i] == rampValue(1000 + i);
    check(ok, "identical overlapping clips play once");

    // Missing take renders silence, engine keeps going.
    std::vector<ClipRef> missing = {{"/tmp/ov_nope.wav", 0, 500, 0}};
    renderer.render(missing, 0, 256, buf.data());
    ok = true;
    for (int i = 0; i < 512 && ok; ++i) ok = buf[i] == 0.0f;
    check(ok && renderer.missingTakes() == 1, "missing take renders silence and is counted");

    // Fades: linear ramps over clip-relative frames; first fade-in sample and
    // last fade-out sample are exactly zero, the middle is untouched.
    std::vector<ClipRef> faded = {{"/tmp/ov_take.wav", 1000, 2000, 5000, 100, 200}};
    std::vector<float> fbuf(2048 * 2);
    renderer.render(faded, 5000, 2000, fbuf.data());
    ok = fbuf[0] == 0.0f && fbuf[2 * 1999] == 0.0f;
    check(ok, "fade edges are exactly silent");
    ok = true;
    for (int i = 0; i < 100 && ok; ++i) {
        const float expect = rampValue(1000 + i) * (static_cast<float>(i) / 100.0f);
        ok = std::fabs(fbuf[2 * i] - expect) < 1e-6f;
    }
    check(ok, "fade-in is a linear ramp");
    ok = true;
    for (int i = 1800; i < 2000 && ok; ++i) {
        const float expect = rampValue(1000 + i) * (static_cast<float>(1999 - i) / 200.0f);
        ok = std::fabs(fbuf[2 * i] - expect) < 1e-6f;
    }
    check(ok, "fade-out is a linear ramp");
    ok = true;
    for (int i = 100; i < 1799 && ok; ++i) ok = fbuf[2 * i] == rampValue(1000 + i);
    check(ok, "between fades the clip is bit-exact");

    // A fade applies identically when rendered in windows (the ramp is a
    // function of clip-relative position, not of the render window).
    std::vector<float> w1(1000 * 2), w2(1000 * 2);
    renderer.render(faded, 5000, 1000, w1.data());
    renderer.render(faded, 6000, 1000, w2.data());
    ok = std::memcmp(w1.data(), fbuf.data(), sizeof(float) * 1000 * 2) == 0 &&
         std::memcmp(w2.data(), fbuf.data() + 1000 * 2, sizeof(float) * 1000 * 2) == 0;
    check(ok, "fades are window-invariant");
}

// Writes a mono 16-bit WAV holding one constant value, so whichever take is
// audible at a frame can be read straight off the render.
static std::string writeDcTake(const std::string& path, int frames, int16_t value) {
    WavWriter w;
    w.open(path, 48000, WavWriter::Format::I16, 1);
    std::vector<int16_t> data(frames, value);
    w.writeSamples(reinterpret_cast<const uint8_t*>(data.data()), data.size() * 2);
    w.finalize();
    return path;
}

// Left channel of a render of [0, frames), in one window.
static std::vector<float> renderLeft(TimelineRenderer& r, const std::vector<ClipRef>& clips,
                                     int frames) {
    std::vector<float> st(static_cast<size_t>(frames) * 2), left(frames);
    r.render(clips, 0, frames, st.data());
    for (int i = 0; i < frames; ++i) left[i] = st[2 * i];
    return left;
}

static bool flat(const std::vector<float>& v, int from, int to, float value) {
    for (int i = from; i < to; ++i)
        if (std::fabs(v[i] - value) > 1e-6f) return false;
    return true;
}

// Largest sample-to-sample change in v over [from, to), whole vector by default.
static float maxStep(const std::vector<float>& v, size_t from = 0, size_t to = SIZE_MAX) {
    float m = 0.0f;
    for (size_t i = std::max<size_t>(from, 1); i < std::min(to, v.size()); ++i)
        m = std::max(m, std::fabs(v[i] - v[i - 1]));
    return m;
}

// Overlapping clips stack: the clip later in the list is the only one heard
// where they overlap, the older one plays wherever it is uncovered, and every
// change of audible take crossfades so the output never jumps.
static void testTakeStacking() {
    const float hi = 16384 / 32768.0f, lo = -16384 / 32768.0f, mid = 8192 / 32768.0f;
    const std::string a = writeDcTake("/tmp/ov_dc_hi.wav", 8000, 16384);
    const std::string b = writeDcTake("/tmp/ov_dc_lo.wav", 8000, -16384);
    const std::string c = writeDcTake("/tmp/ov_dc_mid.wav", 8000, 8192);
    const int x = static_cast<int>(TimelineRenderer::kTakeCrossfadeFrames);
    // A full-scale swing (hi to lo) over the crossfade moves 1 / x per frame.
    const float stepLimit = 1.0f / x + 1e-4f;
    TimelineRenderer r;

    // Top clip fully inside an older one.
    std::vector<float> v = renderLeft(r, {{a, 0, 4000, 0}, {b, 0, 1000, 1000}}, 4000);
    check(flat(v, 0, 1000, hi) && flat(v, 2000, 4000, hi), "older clip audible outside the overlap");
    check(flat(v, 1000 + x, 2000 - x, lo), "only the top clip audible inside the overlap");
    check(v[1000] == hi && std::fabs(v[1000 + x / 2] - 0.0f) < 1e-3f,
          "crossfade into the top clip starts at its first frame and is linear");
    check(maxStep(v) <= stepLimit, "no jump at either boundary of an inner take");

    // Order is the stack, not timing: listing the inner clip first buries it.
    v = renderLeft(r, {{b, 0, 1000, 1000}, {a, 0, 4000, 0}}, 4000);
    check(flat(v, 0, 4000, hi), "a clip earlier in the list is hidden by one later");

    // Top clip extending beyond the older one: crossfade in, then the top clip
    // alone to its own end, which has nothing under it and keeps its hard edge.
    v = renderLeft(r, {{a, 0, 2000, 0}, {b, 0, 3000, 1000}}, 4500);
    check(flat(v, 0, 1000, hi) && flat(v, 1000 + x, 4000, lo) && flat(v, 4000, 4500, 0.0f),
          "top clip extending past the older one");
    check(maxStep(v, 0, 3990) <= stepLimit, "crossfade into an extending top clip is bounded");

    // Three deep: a, then b over it, then c over both.
    v = renderLeft(r, {{a, 0, 6000, 0}, {b, 0, 4000, 1000}, {c, 0, 1000, 2000}}, 6000);
    check(flat(v, 0, 1000, hi) && flat(v, 1000 + x, 2000, lo) && flat(v, 2000 + x, 3000 - x, mid) &&
                  flat(v, 3000, 5000 - x, lo) && flat(v, 5000, 6000, hi),
          "three-deep stack plays the top of each region");
    check(maxStep(v) <= stepLimit, "three-deep stack has no jump at any boundary");

    // Abutting clips are not an overlap: no crossfade, the edit stays exact.
    v = renderLeft(r, {{a, 0, 1000, 0}, {b, 0, 1000, 1000}}, 2000);
    check(flat(v, 0, 1000, hi) && flat(v, 1000, 2000, lo), "abutting clips get no crossfade");

    // A top clip's fade-in crossfades from the take under it instead of
    // dipping to silence: halfway through, the two weigh the same.
    std::vector<ClipRef> faded = {{a, 0, 4000, 0}, {b, 0, 2000, 1000, 1000, 0}};
    v = renderLeft(r, faded, 4000);
    check(std::fabs(v[1500]) < 1e-3f && std::fabs(v[1250] - (0.75f * hi + 0.25f * lo)) < 1e-3f,
          "a fade-in over an older clip crossfades from it");
    check(flat(v, 3000, 4000, hi) && maxStep(v, 2000) <= stepLimit,
          "the unfaded end of the same clip still crossfades back");

    // A top take that cannot be opened is transparent, not a hole.
    v = renderLeft(r, {{a, 0, 2000, 0}, {"/tmp/ov_dc_gone.wav", 0, 1000, 500}}, 2000);
    check(flat(v, 0, 2000, hi), "a missing top take leaves the older one audible");

    // Window invariance of the whole stack, which live playback (4096-frame
    // chunks cut at loop wraps) and the mixdown both rely on.
    const std::vector<ClipRef> stack = {{a, 0, 6000, 0}, {b, 0, 4000, 1000, 300, 0},
                                        {c, 0, 1000, 2000, 0, 500}, {b, 0, 50, 5900}};
    std::vector<float> whole(7000 * 2), pieces(7000 * 2);
    r.render(stack, 0, 7000, whole.data());
    for (int pos = 0; pos < 7000; pos += 333)
        r.render(stack, pos, std::min(333, 7000 - pos), pieces.data() + pos * 2);
    check(std::memcmp(whole.data(), pieces.data(), sizeof(float) * 7000 * 2) == 0,
          "stacked render is window-invariant");

    // The offline mixdown goes through the same renderer: at unity gain and
    // centre pan its 16-bit output is the live render, quantized.
    MixdownTrack t;
    t.clips = stack;
    MixdownTrack master;
    const std::string out = "/tmp/ov_mix_stack.wav";
    std::string err = renderMixdown({t}, master, SampleBank{}, HitList{}, 48000, out);
    WavReader wr;
    bool same = err.empty() && wr.open(out, err);
    std::vector<float> back(7000 * 2);
    same = same && wr.readFrames(0, 6000, back.data(), 2) == 6000;
    for (int i = 0; i < 6000 * 2 && same; ++i) {
        const float q = std::lround(std::clamp(whole[i], -1.0f, 1.0f) * 32767.0f) / 32768.0f;
        same = back[i] == q;
    }
    check(same, "mixdown equals the live render of a stack");
}

static void testPeaks() {
    // 1000 frames: first 500 at +0.5, rest at -0.25.
    const std::string path = "/tmp/ov_peaks.wav";
    WavWriter w;
    w.open(path, 48000, WavWriter::Format::I16, 1);
    std::vector<int16_t> data(1000);
    for (int i = 0; i < 1000; ++i) data[i] = (i < 500) ? 16384 : -8192;
    w.writeSamples(reinterpret_cast<const uint8_t*>(data.data()), data.size() * 2);
    w.finalize();

    const std::vector<int8_t> peaks = computePeaks(path, 250);
    check(peaks.size() == 8, "peaks: bucket count");
    if (peaks.size() == 8) {
        // Companded values: lround(sqrt(|v|) * 127) with v's sign.
        check(peaks[0] == 0 && peaks[1] == 90 && peaks[4] == -64 && peaks[5] == 0,
              "peaks: min/max per bucket");
    }
    const WavInfo info = wavInfo(path);
    check(info.frames == 1000 && info.channels == 1 && info.sampleRate == 48000, "wavInfo fields");
}

static void testEffectHost() {
    EffectHost& host = EffectHost::instance();
    host.scan("");
    check(host.find("builtin:paw_eq3") != nullptr &&
                  host.find("builtin:paw_comp") != nullptr &&
                  host.find("builtin:paw_delay") != nullptr,
          "built-in effects registered");
    check(host.catalogJson().find("\"ports\"") != std::string::npos, "catalog JSON has ports");

    // Flat EQ chain is a bit-exact wire; unknown ids are skipped.
    EffectChain* chain =
            host.buildChain({"builtin:paw_eq3", "builtin:gone"}, {}, {}, {}, 48000, 512);
    check(chain != nullptr && chain->unitCount() == 1, "chain built, unknown id skipped");
    std::vector<float> buf(512 * 2), ref(512 * 2);
    for (int i = 0; i < 512; ++i) {
        buf[2 * i] = std::sin(i * 0.01f) * 0.5f;
        buf[2 * i + 1] = std::cos(i * 0.02f) * 0.25f;
    }
    ref = buf;
    chain->process(buf.data(), 512);
    check(std::memcmp(buf.data(), ref.data(), sizeof(float) * 512 * 2) == 0,
          "flat EQ chain is bit-exact unity");
    delete chain;

    chain=host.buildChain({"builtin:nos_tune","builtin:paw_comp"}, {{},{-40,8,1,100,0}}, {}, {}, 48000,512);
    check(chain && chain->unitCount()==1,"offline tuning stays out of real-time chain");
    buf=ref;
    chain->process(buf.data(),512);
    check(chain->compressorLevel(1)<.5f && chain->compressorLevel(0)==1.f,"meter reads the correct slot after offline tuning");
    chain->setUnitState(1,true,1);
    check(chain->compressorLevel(1)==1.f,"bypassed compressor meter is idle");
    delete chain;

    // EQ3 controls: low dB, mid dB, mid Hz, high dB. A hot low shelf makes
    // the unit audibly non-unity for the blend/bypass checks below.
    const std::vector<std::vector<float>> hotEq = {{12.0f, 0.0f, 1000.0f, 0.0f}};

    // A bypassed unit is a bit-exact wire no matter its settings.
    chain = host.buildChain({"builtin:paw_eq3"}, hotEq, {1}, {1.0f}, 48000, 512);
    buf = ref;
    chain->process(buf.data(), 512);
    check(std::memcmp(buf.data(), ref.data(), sizeof(float) * 512 * 2) == 0,
          "bypassed unit is bit-exact passthrough");
    delete chain;

    // mix = 0 (fully dry) likewise.
    chain = host.buildChain({"builtin:paw_eq3"}, hotEq, {0}, {0.0f}, 48000, 512);
    buf = ref;
    chain->process(buf.data(), 512);
    check(std::memcmp(buf.data(), ref.data(), sizeof(float) * 512 * 2) == 0,
          "mix=0 unit is bit-exact passthrough");
    delete chain;

    // The hot EQ changes the signal when active, which guards the checks
    // above against a unit that was never doing anything.
    chain = host.buildChain({"builtin:paw_eq3"}, hotEq, {}, {}, 48000, 512);
    buf = ref;
    chain->process(buf.data(), 512);
    check(std::memcmp(buf.data(), ref.data(), sizeof(float) * 512 * 2) != 0,
          "hot EQ is not unity when active");
    std::vector<float> wet1 = buf;
    delete chain;

    // Wet/dry blend is linear: mix=0.5 == 0.5*dry + 0.5*wet (biquads are LTI
    // and both chains start from identical fresh state).
    chain = host.buildChain({"builtin:paw_eq3"}, hotEq, {0}, {0.5f}, 48000, 512);
    buf = ref;
    chain->process(buf.data(), 512);
    bool blendOk = true;
    for (int i = 0; i < 512 * 2 && blendOk; ++i)
        blendOk = std::fabs(buf[i] - 0.5f * (ref[i] + wet1[i])) < 1e-5f;
    check(blendOk, "mix=0.5 blends half dry, half wet");
    delete chain;

    // Live bypass ramps down and settles to a bit-exact wire.
    chain = host.buildChain({"builtin:paw_eq3"}, hotEq, {}, {}, 48000, 512);
    chain->setUnitState(0, true, 1.0f);
    for (int pass = 0; pass < 200; ++pass) {  // ~2 s of audio: far past settling
        buf = ref;
        chain->process(buf.data(), 512);
    }
    buf = ref;
    chain->process(buf.data(), 512);
    check(std::memcmp(buf.data(), ref.data(), sizeof(float) * 512 * 2) == 0,
          "live bypass settles to bit-exact passthrough");
    // And ramps back in without blowing up.
    chain->setUnitState(0, false, 1.0f);
    bool finiteOk = true;
    for (int pass = 0; pass < 200 && finiteOk; ++pass) {
        buf = ref;
        chain->process(buf.data(), 512);
        for (int i = 0; i < 512 * 2 && finiteOk; ++i) finiteOk = std::isfinite(buf[i]);
    }
    check(finiteOk, "un-bypass ramps back in, output stays finite");
    check(std::memcmp(buf.data(), ref.data(), sizeof(float) * 512 * 2) != 0,
          "un-bypassed unit is processing again");
    delete chain;
}

// The pan law lives in one header (Mix.h), called by both the audio callback's
// fader stage and the offline mixdown. Pin it against the formula so the shared
// version can't quietly drift.
static void testPanLaw() {
    bool ok = true;
    for (float pan : {-1.0f, -0.6f, -0.001f, 0.0f, 0.001f, 0.25f, 1.0f}) {
        for (float gain : {0.0f, 0.5f, 1.0f, 2.0f}) {
            const PanGains g = panGains(gain, pan);
            const float wantL = gain * (pan >= 0.0f ? 1.0f - pan : 1.0f);
            const float wantR = gain * (pan <= 0.0f ? 1.0f + pan : 1.0f);
            ok = ok && g.l == wantL && g.r == wantR;
        }
    }
    check(ok, "panGains matches the fader/mixdown law exactly");
    const PanGains centre = panGains(0.8f, 0.0f);
    check(centre.l == 0.8f && centre.r == 0.8f, "centre pan is unity on both channels");
}

// A settled chain hands the plugin the whole burst in one run() instead of a
// string of 64-frame sub-blocks. That shortcut is only sound if the settled
// path is block-size invariant, so pin it: one 512-frame call must equal eight
// 64-frame calls, bit for bit, fully wet and half wet alike.
static void testChainBlockInvariance() {
    EffectHost& host = EffectHost::instance();
    std::vector<float> src(512 * 2);
    for (int i = 0; i < 512; ++i) {
        src[2 * i] = std::sin(i * 0.013f) * 0.4f;
        src[2 * i + 1] = std::cos(i * 0.021f) * 0.3f;
    }
    const std::vector<std::vector<float>> hotEq = {{12.0f, -6.0f, 900.0f, 6.0f}};
    for (float mix : {1.0f, 0.5f}) {
        EffectChain* whole =
                host.buildChain({"builtin:paw_eq3"}, hotEq, {0}, {mix}, 48000, 512);
        EffectChain* split =
                host.buildChain({"builtin:paw_eq3"}, hotEq, {0}, {mix}, 48000, 512);
        std::vector<float> a = src, b = src;
        whole->process(a.data(), 512);
        for (int off = 0; off < 512; off += 64) split->process(b.data() + off * 2, 64);
        check(std::memcmp(a.data(), b.data(), sizeof(float) * 512 * 2) == 0,
              mix == 1.0f ? "settled chain: one 512 burst == eight 64 bursts (wet)"
                          : "settled chain: one 512 burst == eight 64 bursts (mix 0.5)");
        delete whole;
        delete split;
    }
}

// Readers and remembered open failures are scoped to what the clips still
// reference, so a long session cannot run out of file handles and a take that
// failed once is not silent forever.
static void testRendererLifecycle() {
    writeRampTake("/tmp/ov_life.wav", 4800);
    const std::string missing = "/tmp/ov_life_missing.wav";
    std::remove(missing.c_str());
    TimelineRenderer r;
    const std::vector<ClipRef> gone = {{missing, 0, 4800, 0}};
    std::vector<float> buf(256 * 2);

    r.render(gone, 0, 256, buf.data());
    check(r.missingTakes() == 1, "renderer counts a referenced take it cannot open");
    r.retain({"/tmp/ov_life.wav"});
    check(r.missingTakes() == 0, "retain forgets failures no clip references");
    r.render(gone, 0, 256, buf.data());
    check(r.missingTakes() == 1, "a forgotten failure is retried, not remembered");
    r.retain({missing});
    check(r.missingTakes() == 1, "retain keeps failures the clips still reference");
    r.clear();
    check(r.missingTakes() == 0, "clear forgets every reader and failure");
}

static void testMixdown() {
    writeRampTake("/tmp/ov_mix_take.wav", 4800);

    MixdownTrack a;
    a.clips = {{"/tmp/ov_mix_take.wav", 0, 4800, 0}};
    a.gain = 0.5f;
    MixdownTrack b;
    b.clips = {{"/tmp/ov_mix_take.wav", 0, 4800, 2400}};
    b.mute = true;
    MixdownTrack master;

    const std::string out = "/tmp/ov_mixdown.wav";
    std::string err = renderMixdown({a, b}, master, SampleBank{}, HitList{}, 48000, out);
    check(err.empty(), "mixdown renders: " + err);

    WavReader r;
    check(r.open(out, err) && r.channels() == 2 && r.sampleRate() == 48000, "mixdown WAV opens");
    // Track b is muted: at frame 3000 only track a at gain 0.5 sounds.
    std::vector<float> buf(2);
    r.readFrames(3000, 1, buf.data(), 2);
    const float expect = 0.5f * rampValue(3000);
    check(std::fabs(buf[0] - expect) < 2.0f / 32768.0f, "mixdown applies gain and mute");
    // Ends one second (48000 frames) after the last clip end (7200).
    check(r.frames() == 7200 + 48000, "mixdown length = last clip end + 1 s tail");

    err = renderMixdown({}, master, SampleBank{}, HitList{}, 48000, "/tmp/ov_empty.wav");
    check(!err.empty(), "empty mixdown reports an error");
}

// Programmed hits render through their track, at their frame, with the
// track's gain, and stretch the render to the end of the last hit.
static void testMixdownHits() {
    MixdownTrack beats;
    beats.id = 7;
    beats.gain = 0.5f;
    MixdownTrack master;
    SampleBank bank;
    Sample s;
    s.trackId = 7;
    s.frames = 100;
    s.stereo.assign(200, 0.25f);
    bank.samples.push_back(s);
    HitList hits;
    hits.hits = {{1000, 0, 1.0f}, {5000, 0, 0.5f}};

    const std::string out = "/tmp/ov_mixdown_hits.wav";
    std::string err = renderMixdown({beats}, master, bank, hits, 48000, out);
    check(err.empty(), "mixdown with hits renders: " + err);
    WavReader r;
    check(r.open(out, err), "mixdown with hits opens");
    std::vector<float> buf(2);
    r.readFrames(999, 1, buf.data(), 2);
    check(std::fabs(buf[0]) < 1e-4f, "nothing before the first hit");
    r.readFrames(1000, 1, buf.data(), 2);
    const float pan = panGains(0.5f, 0.0f).l;
    check(std::fabs(buf[0] - 0.25f * pan) < 2.0f / 32768.0f, "hit lands on its frame through the fader");
    r.readFrames(5050, 1, buf.data(), 2);
    check(std::fabs(buf[0] - 0.125f * pan) < 2.0f / 32768.0f, "velocity scales the second hit");
    check(r.frames() == 5100 + 48000, "render runs to the last hit's end plus the tail");
}

// A recorder crash never reaches finalize(). The reader must recover the
// audio anyway: from a periodically-patched header, or, when even that never
// ran, from the file length itself.
static void testCrashRecovery() {
    std::vector<int16_t> data(4800);
    for (size_t i = 0; i < data.size(); ++i) data[i] = static_cast<int16_t>(i);

    // Header patched by flushHeader, then the process "dies" (writer leaks
    // its FILE via destructor; sizes were already on disk).
    const std::string patched = "/tmp/ov_crash_patched.wav";
    {
        WavWriter w;
        w.open(patched, 48000, WavWriter::Format::I16, 1);
        w.writeSamples(reinterpret_cast<const uint8_t*>(data.data()), data.size() * 2);
        check(w.flushHeader(), "flushHeader reports clean I/O");
    }
    WavReader r;
    std::string err;
    check(r.open(patched, err) && r.frames() == 4800,
          "crashed take with flushed header reads full length");

    // No flushHeader at all: the header still says zero frames. The reader
    // derives the count from the bytes actually on disk.
    const std::string bare = "/tmp/ov_crash_bare.wav";
    {
        WavWriter w;
        w.open(bare, 48000, WavWriter::Format::I16, 1);
        w.writeSamples(reinterpret_cast<const uint8_t*>(data.data()), data.size() * 2);
    }
    check(r.open(bare, err) && r.frames() == 4800,
          "crashed take with zero-size header recovers via file length");
    std::vector<float> f(4800);
    check(r.readFrames(0, 4800, f.data(), 1) == 4800 &&
              f[100] == 100 / 32768.0f && f[4799] == 4799 / 32768.0f,
          "recovered take reads sample-exact");

    // A well-formed header with trailing garbage after the data chunk must
    // NOT be second-guessed by the length fallback.
    const std::string trailing = "/tmp/ov_trailing.wav";
    {
        WavWriter w;
        w.open(trailing, 48000, WavWriter::Format::I16, 1);
        w.writeSamples(reinterpret_cast<const uint8_t*>(data.data()), 100 * 2);
        w.finalize();
        FILE* fp = fopen(trailing.c_str(), "ab");
        const char junk[64] = {0};
        fwrite(junk, 1, sizeof junk, fp);
        fclose(fp);
    }
    check(r.open(trailing, err) && r.frames() == 100,
          "valid header with trailing bytes keeps its declared length");
}

static void testMixdownAutomation() {
    const std::string take = "/tmp/ov_auto_take.wav";
    const std::string out = "/tmp/ov_auto_mix.wav";
    const int sr = 48000;
    const int len = sr; // 1.0 s constant 440 Hz tone
    std::vector<int16_t> pcm(len);
    for (int i = 0; i < len; ++i)
        pcm[i] = static_cast<int16_t>(std::lround(12000.0 * std::sin(2.0 * 3.14159265 * 440.0 * i / sr)));
    WavWriter w;
    w.open(take, sr, WavWriter::Format::I16, 1);
    w.writeSamples(reinterpret_cast<const uint8_t*>(pcm.data()), pcm.size() * 2);
    w.finalize();

    MixdownTrack t;
    t.id = 1;
    t.gain = 1.0f;
    t.pan = 0.0f;
    t.clips.push_back({take, 0, len, 0, 0, 0});
    AutoLaneC gainLane;
    gainLane.kind = kAutoGain;
    gainLane.points = {{0, 0.2f}, {sr, 1.0f}};
    AutoLaneC panLane;
    panLane.kind = kAutoPan;
    panLane.points = {{0, -1.0f}, {sr, 1.0f}};
    t.automation.lanes.push_back(gainLane);
    t.automation.lanes.push_back(panLane);

    MixdownTrack master;
    master.id = -1;
    SampleBank bank;
    HitList hits;
    const std::string err = renderMixdown({t}, master, bank, hits, sr, out);
    check(err.empty(), "mixdown with automation renders: " + err);

    WavReader r;
    std::string rerr;
    check(r.open(out, rerr), "automated mixdown opens");
    std::vector<float> early(4800 * 2), late(4800 * 2);
    r.readFrames(2400, 4800, early.data(), 2);
    r.readFrames(40000, 4800, late.data(), 2);
    double eL = 0, eR = 0, lL = 0, lR = 0;
    for (int i = 0; i < 4800; ++i) {
        eL += early[2 * i] * early[2 * i];
        eR += early[2 * i + 1] * early[2 * i + 1];
        lL += late[2 * i] * late[2 * i];
        lR += late[2 * i + 1] * late[2 * i + 1];
    }
    check(lL + lR > (eL + eR) * 8.0, "gain automation ramps energy cleanly");
    check(eL > eR * 10.0 && lR > lL * 10.0, "pan automation sweeps left-to-right cleanly");
}

static void testManualProduction() {
    constexpr int sr = 48000;
    const std::string take = "/tmp/nos_gain.wav", out = "/tmp/nos_bounce.wav";
    WavWriter writer;
    writer.open(take, sr, WavWriter::Format::I16, 1);
    std::vector<int16_t> data(sr, 16384);
    writer.writeSamples(reinterpret_cast<const uint8_t*>(data.data()), data.size()*2);
    writer.finalize();
    TimelineRenderer renderer;
    ClipRef clip{take,0,sr,0};
    clip.gainDb = -12.f;
    clip.ranges = {{6000,18000,-6.f}};
    std::vector<float> signal(sr*2), split(sr*2);
    renderer.render({clip},0,sr,signal.data());
    check(std::fabs(signal[200]-.1255943f)<1e-5f && std::fabs(signal[14000]-.0629463f)<1e-5f,
          "clip gain and range gain combine in dB before inserts");
    check(signal[11998]==signal[12000] && signal[12002]<signal[12000] && signal[36000]==signal[35998],
          "word boundaries ramp from and return to clip gain");
    auto a=clip, b=clip;
    a.length=12000;
    b.timelineStart=b.srcStart=a.length;
    b.length=sr-a.length;
    renderer.render({a,b},0,sr,split.data());
    check(signal==split,"split through word preserves envelope exactly");
    b.gainDb=0;
    renderer.render({a,b},0,sr,split.data());
    check(split[23998]==split[24000] && split[24002]>split[24000] &&
          std::abs(split[24480]-.2505936f)<1e-5,"separate gains across split use a 5 ms join");
    std::vector<float> seek(300);
    renderer.render({a,b},12032,150,seek.data());
    check(std::equal(seek.begin(),seek.end(),split.begin()+24064),"gain join is seek invariant");
    AutoLaneC lane;
    lane.points={{0,0.f,1},{100,1.f}};
    check(lane.eval(25,0)==.15625f, "S curve interpolation");
    lane.points={{0,0.f,1,0,.4},{40,.352f,3},{60,.648f,1,.6,1},{100,1.f}};
    check(std::abs(lane.eval(25,0)-.15625f)<.000001f && std::abs(lane.eval(75,0)-.84375f)<.000001f,
          "split S-curve preserves both sides of automation punch");
    lane.points={{0,0.f,2},{100,1.f}};
    check(std::fabs(lane.eval(50,0)-.11920292f)<.00001f,"exponential interpolation");
    lane.points[0].curve=3;
    check(lane.eval(99,1)==0 && lane.eval(100,0)==1,"hold changes at point");
    auto& host = EffectHost::instance();
    MixdownTrack t, master;
    t.clips={clip};
    t.effectIds={"builtin:paw_comp"};
    t.effectValues={{-24,8,1,50,0}};
    t.automation.lanes={{kAutoPan,-1,-1,{{0,-.5f,1},{sr,.7f}}}, {kAutoFxParam,0,0,{{0,-18.f},{sr,-35.f}}}};
    check(renderMixdown({t},master,{}, {},sr,out,{-1,0,sr}).empty(),"bounded mix for offline audition");
    WavReader wav;
    std::string err;
    wav.open(out,err);
    wav.readFrames(0,sr,split.data(),2);
    wav.close();
    std::unique_ptr<EffectChain> chain(host.buildChain(t.effectIds,t.effectValues,{}, {},sr,192));
    float l=0,r=0, maxDiff=0;
    for (int i=0;i<sr;i+=192) {
        processBus(signal.data()+2*i,signal.data()+2*i,192,i,1,0,false,false,chain.get(),&t.automation,l,r);
        for (int j=i*2;j<(i+192)*2;++j)
            maxDiff=std::max(maxDiff,std::fabs(signal[j]-split[j]));
    }
    check(maxDiff<.00005f,"192-frame callback and 4096-frame export agree through automation and compression");
    auto irregular = [&](int block) {
        std::vector<float> buf(2*sr);
        renderer.render({clip},0,sr,buf.data());
        std::unique_ptr<EffectChain> insert(host.buildChain(t.effectIds,t.effectValues,{}, {},sr,4096));
        AutoSet automation=t.automation;
        automation.lanes.push_back({kAutoFxWet,0,-1,{{0,1.f,3},{2817,.05f},{35111,.82f,1},{38000,.1f}}});
        float L=0,R=0;
        for(int i=0;i<sr;i+=block)
            processBus(buf.data()+2*i,buf.data()+2*i,std::min(block,sr-i),i,1,0,false,false,
                       insert.get(),&automation,L,R);
        return buf;
    };
    auto reference=irregular(4096);
    for(int len : {96,127,240}) {
        auto result=irregular(len);
        float error=0;
        for(size_t i=0;i<reference.size();i++) error=std::max(error,std::abs(result[i]-reference[i]));
        check(error<.00005f, "automated FX keep timing across "+std::to_string(len)+"-frame callbacks, max diff "+std::to_string(error));
    }
    auto rms=[&](const std::vector<float>& buf,int from,int n){
        double sum=0;
        for(int i=from;i<from+n;++i) sum+=buf[2*i]*buf[2*i];
        return std::sqrt(sum/n);
    };
    chain->setUnitState(0,false,0.f);
    std::fill(signal.begin(),signal.end(),.5f);
    AutoSet wet;
    wet.lanes={{kAutoFxWet,0,-1,{{0,1.f}}}};
    l=r=1;
    for(int i=0;i<sr;i+=192)
        processBus(signal.data()+2*i,signal.data()+2*i,192,i,1,0,false,false,chain.get(),i<sr/2?&wet:nullptr,l,r);
    check(rms(signal,15000,4000)<.2 && rms(signal,42000,4000)>.499,"removing wet automation restores untouched manual dry");
    t.automation={};
    t.effectIds={"builtin:paw_delay"};
    t.effectValues={{2000,40,100}};
    RenderStats stats;
    auto bounce=[&](int ms) {
        const auto error=renderMixdown({t},master,{}, {},sr,out,{ms},&stats);
        WavReader read;
        if (!error.empty() || !read.open(out,err)) return int64_t(0);
        split.resize(2*read.frames());
        return read.readFrames(0,read.frames(),split.data(),2);
    };
    const auto automatic=bounce(0);
    check(automatic>sr*6 && !stats.limitReached && rms(split,sr*4+100,500)>.01,"auto tail survives gaps between two-second echoes");
    for(int ms : {1000,3000,5000,10000,1750}) {
        check(bounce(ms)==sr+48*ms && split.back()==0,"manual tail length and fade " + std::to_string(ms));
    }
    t.effectIds={"builtin:paw_reverb"};
    t.effectValues={{100,0,160,100}};
    const auto reverb=bounce(0);
    check(reverb>sr*2.5 && rms(split,sr*2,10000)>.00003,"long reverb continues past one second");
    t.effectIds.clear();
    t.clips[0].gainDb=12;
    check(bounce(-1)==sr*2 && stats.overFrames>0 && stats.firstOver==0,"legacy duration and pre-clamp overload reporting");
}

static void testControlClock() {
    auto& host = EffectHost::instance();
    constexpr int frames=14431;
    for (unsigned long k=0;k<kPawBuiltinCount;++k) {
        const auto* d=pawBuiltinDescriptor(k);
        const std::string id=std::string("builtin:")+d->Label;
        const auto* info=host.find(id);
        if (!info) { check(false,"missing insert "+id); continue; }
        AutoSet lanes;
        lanes.lanes.push_back({kAutoFxWet,0,-1,{{0,1.f},{7000,.21f,1},{11000,.83f}}});
        std::vector<float> values;
        for (size_t j=0;j<info->controls.size();++j) {
            const auto& p=info->controls[j];
            values.push_back(p.def);
            if (p.integer || p.toggled || p.max<=p.min) continue;
            float target=p.def*.75f+.25f*(p.min+(p.max-p.min)*.57f);
            lanes.lanes.push_back({kAutoFxParam,0,int(j),{{0,p.def,1},{8000,target,2},{13000,p.def}}});
        }
        auto render=[&](int chunk) {
            std::unique_ptr<EffectChain> chain(host.buildChain({id},{values},{},{},48000,4096));
            std::vector<float> samples(2*frames);
            for (int i=0;i<frames;++i) {
                samples[2*i]=.37f*std::sin(.092f*i)+.06f*std::sin(.892f*i);
                samples[2*i+1]=.38f*std::sin(.067f*i);
            }
            float l=1,r=1;
            for (int i=0;i<frames;i+=chunk) {
                processBus(samples.data()+2*i,samples.data()+2*i,std::min(chunk,frames-i),i,
                           1,0,false,false,chain.get(),&lanes,l,r);
            }
            return samples;
        };
        const auto reference=render(4096);
        const auto other=render(127);
        float error=0;
        for (int i=0;i<2*frames;++i) {
            if (!std::isfinite(reference[i]) || !std::isfinite(other[i])) error=1;
            error=std::max(error,std::abs(reference[i]-other[i]));
        }
        check(error<.00005f,id+" automated 127/4096-frame parity, max diff "+std::to_string(error));
    }
}

static void testAudition() {
    auto write = [](const char* path, int level, int size=12288) {
        WavWriter w;
        w.open(path,48000,WavWriter::Format::I16,2);
        std::vector<int16_t> data(size*2,level);
        w.writeSamples(reinterpret_cast<const uint8_t*>(data.data()),data.size()*2);
        w.finalize();
    };
    const char* a = "/tmp/nos-compare-a.wav";
    const char* b = "/tmp/nos-compare-b.wav";
    write(a,16384);
    write(b,-8192);
    Audition pair;
    check(pair.open(a,b,.5f,1,0,256) && pair.fill(),"A/B aligned stereo files prebuffer");
    std::remove(a);
    std::remove(b);
    std::vector<float> out(2048);
    pair.mix(out.data(),1024);
    check(pair.frame()==1280 && std::abs(out[2047]-.25f)<1e-4,"A/B playback offset and audition gain");
    pair.select(1);
    pair.mix(out.data(),1024);
    bool smooth = true;
    for (int i=1;i<1024;++i) smooth &= std::abs(out[2*i]-out[2*i-2]) < .0006f;
    check(pair.frame()==2304 && smooth && std::abs(out[959])<.001 && std::abs(out[2047]+.25)<1e-4,
          "A/B switch crossfades in place over 20 ms");
    pair.select(-1);
    pair.mix(out.data(),1024);
    auto pause = pair.frame();
    pair.mix(out.data(),1024);
    check(pause>=2544 && pause<=2546 && pair.frame()==pause,"A/B pause holds both streams");
    pair.select(0);
    for(int i=0;i<12;i++) { pair.fill(); pair.mix(out.data(),1024); }
    check(pair.frame()==pause,"A/B loops return to same sample across disk queue wrap");
    pair.select(-2);
    pair.mix(out.data(),1024);
    check(!pair.mix(out.data(),1024) && pair.finished.load(),"A/B close fades then retires");
    write(a,16384,512);
    write(b,8192,513);
    Audition mismatch;
    check(!mismatch.open(a,b,1,1,0,0),"A/B rejects misaligned renders");
    std::remove(a);
    std::remove(b);
}

static void testLevelMatchedAudition() {
    auto& host = EffectHost::instance();
    const int sr = 48000;
    const int frames = sr * 2;
    // Build a hot +9 dB low-shelf EQ on 100 Hz tone -> output is ~+8.5 dB louder than dry.
    std::unique_ptr<EffectChain> chain(
        host.buildChain({"builtin:paw_eq3"}, {{9.0f, 0.0f, 1000.0f, 0.0f}}, {}, {}, sr, 256));
    check(chain != nullptr, "level-match: built EQ chain");
    if (!chain) return;

    std::vector<float> dry(frames * 2);
    for (int i = 0; i < frames; ++i) {
        const float s = 0.20f * std::sin(2.0f * 3.14159265f * 100.0f * i / sr);
        dry[2 * i] = s;
        dry[2 * i + 1] = s;
    }
    auto measureRms = [](const std::vector<float>& buf, int from, int to) {
        double acc = 0.0;
        for (int i = from; i < to; ++i) acc += double(buf[2 * i]) * buf[2 * i];
        return std::sqrt(acc / std::max(1, to - from));
    };

    // Unmatched processed RMS should be clearly louder (> +6 dB) than dry.
    std::vector<float> rawOut = dry;
    for (int off = 0; off < frames; off += 256)
        chain->process(rawOut.data() + off * 2, std::min(256, frames - off));
    const double dryRms = measureRms(dry, sr, frames);
    const double rawRms = measureRms(rawOut, sr, frames);
    const double rawDiffDb = 20.0 * std::log10(rawRms / dryRms);
    check(rawDiffDb > 6.0, "level-match: unmatched +9 dB EQ boosts tone (+" + std::to_string(rawDiffDb) + " dB)");

    // Enable Level Match: processed RMS settles to match dry RMS within 0.8 dB.
    chain->setUnitLevelMatch(0, true);
    std::vector<float> matchedOut = dry;
    for (int off = 0; off < frames; off += 256)
        chain->process(matchedOut.data() + off * 2, std::min(256, frames - off));
    const double matchedRms = measureRms(matchedOut, sr, frames);
    const double matchedErrDb = std::fabs(20.0 * std::log10(matchedRms / dryRms));
    const float reportedDb = chain->unitLevelMatchDb(0);
    check(matchedErrDb < 0.8, "level-match: compensated output matches dry RMS (err " + std::to_string(matchedErrDb) + " dB)");
    check(reportedDb < -5.0f && reportedDb >= -12.1f, "level-match: reports bounded negative dB compensation (" + std::to_string(reportedDb) + " dB)");

    // Silence safety: feeding silence never produces NaN/Inf or runaway boost (check after 50 ms EQ tail).
    std::vector<float> silence(sr * 2, 0.0f);
    for (int off = 0; off < sr; off += 256)
        chain->process(silence.data() + off * 2, std::min(256, sr - off));
    bool allFiniteZero = true;
    for (size_t i = 0; i < silence.size(); ++i) {
        if (!std::isfinite(silence[i])) { allFiniteZero = false; break; }
        if (i >= static_cast<size_t>(sr / 10) * 2 && std::fabs(silence[i]) > 1e-5f) {
            allFiniteZero = false;
            break;
        }
    }
    check(allFiniteZero, "level-match: silence stays finite and quiet with no runaway gain");

    // Hard ±12 dB clamp: +24 dB boost never exceeds -12.0 dB compensation.
    std::unique_ptr<EffectChain> extreme(
        host.buildChain({"builtin:paw_eq3"}, {{24.0f, 0.0f, 1000.0f, 0.0f}}, {}, {}, sr, 256));
    extreme->setUnitLevelMatch(0, true);
    std::vector<float> extBuf = dry;
    for (int off = 0; off < frames; off += 256)
        extreme->process(extBuf.data() + off * 2, std::min(256, frames - off));
    const float clampedDb = extreme->unitLevelMatchDb(0);
    check(clampedDb >= -12.1f && clampedDb <= -11.5f,
          "level-match: hard -12 dB bound enforced on +24 dB boost (" + std::to_string(clampedDb) + " dB)");

    // Disabling level match cleanly restores full uncompensated output and resets readout to 0 dB.
    chain->setUnitLevelMatch(0, false);
    std::vector<float> restoredOut = dry;
    for (int off = 0; off < frames; off += 256)
        chain->process(restoredOut.data() + off * 2, std::min(256, frames - off));
    const double restoredRms = measureRms(restoredOut, sr, frames);
    check(std::fabs(restoredRms - rawRms) < 1e-3 && chain->unitLevelMatchDb(0) == 0.0f,
          "level-match: disabling restores exact uncompensated level and 0 dB telemetry");
}

#include "CaptureGate.h"

static void testCaptureSuppression() {
    const int sr = 48000;
    const int block = 256;
    auto& host = EffectHost::instance();

    // Vocal track has a delay FX chain that produces an audible tail.
    std::unique_ptr<EffectChain> vocalFx(
        host.buildChain({"builtin:paw_delay"}, {{120.0f, 0.65f, 0.7f}}, {}, {}, sr, block));
    RingBuffer vocalRing(1u << 20);
    RingBuffer beatRing(1u << 20);

    // Pre-fill 2 seconds of loud audio into both vocal and backing rings.
    const int totalFrames = sr * 2;
    std::vector<float> vocalTone(totalFrames * 2), beatTone(totalFrames * 2);
    for (int i = 0; i < totalFrames; ++i) {
        const float v = 0.6f * std::sin(2.0 * 3.14159265 * 440.0 * i / sr);
        const float b = 0.5f * std::sin(2.0 * 3.14159265 * 110.0 * i / sr);
        vocalTone[2 * i] = vocalTone[2 * i + 1] = v;
        beatTone[2 * i] = beatTone[2 * i + 1] = b;
    }
    check(vocalRing.write(reinterpret_cast<const uint8_t*>(vocalTone.data()), vocalTone.size() * sizeof(float)),
          "vocal ring primed");
    check(beatRing.write(reinterpret_cast<const uint8_t*>(beatTone.data()), beatTone.size() * sizeof(float)),
          "backing ring primed");

    std::vector<float> vScratch(block * 2), bScratch(block * 2), mixOut(block * 2), vOnly(block * 2);
    float vSmoothL = 0.f, vSmoothR = 0.f, bSmoothL = 0.f, bSmoothR = 0.f;

    // 1. Pre-punch playback (0..250 ms): both vocal and backing are audible.
    double preVocalRms = 0.0, preBeatRms = 0.0;
    int preN = 0;
    bool preFlagsOk = true;
    for (int f = 0; f < sr / 4; f += block) {
        bool vSilent = prepareTrackPlayback(&vocalRing, vScratch.data(), block, true, false, false);
        bool bSilent = prepareTrackPlayback(&beatRing, bScratch.data(), block, true, false, false);
        preFlagsOk = preFlagsOk && !vSilent && !bSilent;
        std::fill(vOnly.begin(), vOnly.end(), 0.f);
        std::fill(mixOut.begin(), mixOut.end(), 0.f);
        processBus(vScratch.data(), vOnly.data(), block, f, 1.f, 0.f, vSilent, true, vocalFx.get(), nullptr, vSmoothL, vSmoothR);
        processBus(bScratch.data(), mixOut.data(), block, f, 1.f, 0.f, bSilent, true, nullptr, nullptr, bSmoothL, bSmoothR);
        for (int i = 0; i < block * 2; ++i) {
            preVocalRms += vOnly[i] * vOnly[i];
            preBeatRms += mixOut[i] * mixOut[i];
        }
        preN += block * 2;
    }
    check(preFlagsOk, "pre-punch neither track suppressed");
    check(std::sqrt(preVocalRms / preN) > 0.2, "pre-punch existing vocal is audible");
    check(std::sqrt(preBeatRms / preN) > 0.2, "pre-punch backing track is audible");

    // 2. Active capture with monitor OFF (250..1000 ms):
    //    Vocal dry audio + stale delay tail suppressed; backing track stays full level.
    double capVocalTailRms = 0.0, capBeatRms = 0.0;
    int capN = 0;
    bool capFlagsOk = true;
    float maxDryDuringCapture = 0.f;
    for (int f = sr / 4; f < sr; f += block) {
        bool vSilent = prepareTrackPlayback(&vocalRing, vScratch.data(), block, true, true, false);
        bool bSilent = prepareTrackPlayback(&beatRing, bScratch.data(), block, true, false, false);
        capFlagsOk = capFlagsOk && vSilent && !bSilent;
        for (float x : vScratch) maxDryDuringCapture = std::max(maxDryDuringCapture, std::fabs(x));

        std::fill(vOnly.begin(), vOnly.end(), 0.f);
        std::fill(mixOut.begin(), mixOut.end(), 0.f);
        processBus(vScratch.data(), vOnly.data(), block, f, 1.f, 0.f, vSilent, true, vocalFx.get(), nullptr, vSmoothL, vSmoothR);
        processBus(bScratch.data(), mixOut.data(), block, f, 1.f, 0.f, bSilent, true, nullptr, nullptr, bSmoothL, bSmoothR);
        if (f >= sr / 4 + sr / 20) {  // after ~50 ms anti-click ramp
            for (int i = 0; i < block * 2; ++i) {
                capVocalTailRms += vOnly[i] * vOnly[i];
                capBeatRms += mixOut[i] * mixOut[i];
            }
            capN += block * 2;
        }
    }
    check(capFlagsOk, "capture suppresses armed track only");
    check(maxDryDuringCapture == 0.f, "capture dry vocal scratch is strictly zero from 1st frame");
    check(std::sqrt(capVocalTailRms / capN) < 1e-4, "capture suppresses old vocal & FX tail on armed track");
    check(std::sqrt(capBeatRms / capN) > 0.2, "backing track stays audible throughout capture");

    // 3. Active capture with monitor ON: dry timeline audio stays zero, live mic passes through.
    bool monSilent = prepareTrackPlayback(&vocalRing, vScratch.data(), block, true, true, true);
    check(!monSilent, "monitor ON leaves track bus open for live mic only");
    float monDryPeak = 0.f;
    for (float x : vScratch) monDryPeak = std::max(monDryPeak, std::fabs(x));
    check(monDryPeak == 0.f, "monitor ON still zeroes existing timeline audio");

    // 4. Post-punch playback (1000..1500 ms): existing track playback resumes aligned!
    double postVocalRms = 0.0;
    int postN = 0;
    for (int f = sr; f < sr + sr / 2; f += block) {
        bool vSilent = prepareTrackPlayback(&vocalRing, vScratch.data(), block, true, false, false);
        std::fill(vOnly.begin(), vOnly.end(), 0.f);
        processBus(vScratch.data(), vOnly.data(), block, f, 1.f, 0.f, vSilent, true, vocalFx.get(), nullptr, vSmoothL, vSmoothR);
        if (f >= sr + sr / 10) {
            for (int i = 0; i < block * 2; ++i) postVocalRms += vOnly[i] * vOnly[i];
            postN += block * 2;
        }
    }
    check(std::sqrt(postVocalRms / postN) > 0.2, "post-punch playback resumes cleanly");
}

static void testPocket() {
    auto ratio = [](int hz, int depth, int channel) {
        VocalPocket p;
        float key[256]{}, x[256], curve[128];
        for(int i=0; i<128; ++i) key[2*i] = .2f;
        double before=0, after=0;
        for(int block=0; block<375; ++block) {
            p.prepare(curve,128,48000,key,128,depth,channel);
            for(int i=0; i<128; ++i) {
                x[2*i] = x[2*i+1] = std::sin(6.28318530718*hz*(block*128+i)/48000);
                if(block>=225) before += x[2*i]*x[2*i];
            }
            p.apply(x,curve,128,48000);
            if(block>=225) for(int i=0;i<128;++i) after += x[2*i]*x[2*i];
        }
        return 10*std::log10(after/before);
    };
    check(std::abs(ratio(2400,3,-1)+3)<.01, "Pocket normal cuts 3 dB at 2.4 kHz");
    check(std::abs(ratio(100,6,0))<.05, "Pocket preserves bass");
    check(std::abs(ratio(100,-6,0)+6)<.01, "Whole beat reduces bass by 6 dB");
    check(std::abs(ratio(2400,6,1))<.001, "Silent selected mic leaves beat untouched");

    writeRampTake("/tmp/pocket.wav", 9600);
    MixdownTrack a, b;
    a.id=1; a.clips={{"/tmp/pocket.wav",0,9600,0}}; a.gain=.5f;
    b=a; b.id=2; b.gain=.25f;
    a.pocketSource=2; a.pocketDepth=-6;
    auto sample = [](std::vector<MixdownTrack> tracks) {
        std::string out="/tmp/pocket-out.wav", err;
        auto result=renderMixdown(tracks,MixdownTrack{},SampleBank{},HitList{},48000,out);
        WavReader r;
        check(result.empty() && r.open(out,err),"Pocket export renders");
        float x[2]{};
        r.readFrames(8500,1,x,2);
        return x[0];
    };
    float ducked=sample({a,b});
    check(std::abs(ducked-.2503f)<.002 && ducked==sample({b,a}),"Export respects routing in either track order");
    b.mute=true;
    check(std::abs(sample({a,b})-.25f)<.001 && std::abs(sample({a})-.25f)<.001,"Muted or missing source bypasses pocket");
}

int main() {
    testPocket();
    testAudition();
    EffectHost::instance().scan("");
    testManualProduction();
    testControlClock();
    testWavRoundTrip();
    testCrashRecovery();
    testTimelineRender();
    testTakeStacking();
    testRendererLifecycle();
    testPeaks();
    testEffectHost();
    testLevelMatchedAudition();
    testChainBlockInvariance();
    testPanLaw();
    testMixdown();
    testMixdownHits();
    testMixdownAutomation();
    testCaptureSuppression();
    printf(gFailures ? "\n== %d FAILURE(S) ==\n" : "\n== ALL PASS ==\n", gFailures);
    return gFailures ? 1 : 0;
}
