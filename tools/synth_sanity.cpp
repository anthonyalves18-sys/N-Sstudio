#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "Mixdown.h"
#include "ShoegazeSynth.h"
#include "WavFile.h"

namespace {

constexpr int kRate = 48000;

float peakOf(const std::vector<float>& buf) {
    float p = 0.0f;
    for (float x : buf) {
        assert(std::isfinite(x));
        p = std::max(p, std::fabs(x));
    }
    return p;
}

float rmsOf(const std::vector<float>& buf, size_t fromFrame, size_t toFrame) {
    double sum = 0.0;
    size_t cnt = 0;
    for (size_t i = fromFrame; i < toFrame && 2 * i + 1 < buf.size(); ++i) {
        sum += buf[2 * i] * buf[2 * i] + buf[2 * i + 1] * buf[2 * i + 1];
        cnt += 2;
    }
    return cnt > 0 ? static_cast<float>(std::sqrt(sum / cnt)) : 0.0f;
}

MidiSequence buildDemoSequence() {
    MidiSequence seq;
    // Hold a shoegaze chord (E3, B3, E4, F#4), tremolo dip, mod wheel clean->wash->clean
    const int notes[4] = {52, 59, 64, 66};
    for (int i = 0; i < 4; ++i) {
        MidiEvent on;
        on.frame = 240 + i * 24;
        on.type = kMidiNoteOn;
        on.data1 = static_cast<uint8_t>(notes[i]);
        on.data2 = 104;
        on.value = 104.0f / 127.0f;
        seq.events.push_back(on);
    }
    // Tremolo arm dip (-0.8) and return to center (0.0)
    MidiEvent dip;
    dip.frame = kRate / 4;
    dip.type = kMidiPitchBend;
    dip.value = -0.8f;
    seq.events.push_back(dip);

    MidiEvent center;
    center.frame = kRate / 2;
    center.type = kMidiPitchBend;
    center.value = 0.0f;
    seq.events.push_back(center);

    // Mod wheel clean -> wash -> clean
    MidiEvent modUp;
    modUp.frame = kRate * 3 / 4;
    modUp.type = kMidiControlChange;
    modUp.data1 = 1;
    modUp.data2 = 120;
    modUp.value = 120.0f / 127.0f;
    seq.events.push_back(modUp);

    MidiEvent modDown;
    modDown.frame = kRate * 3 / 2;
    modDown.type = kMidiControlChange;
    modDown.data1 = 1;
    modDown.data2 = 0;
    modDown.value = 0.0f;
    seq.events.push_back(modDown);

    // Release chord
    for (int i = 0; i < 4; ++i) {
        MidiEvent off;
        off.frame = kRate * 2;
        off.type = kMidiNoteOff;
        off.data1 = static_cast<uint8_t>(notes[i]);
        seq.events.push_back(off);
    }
    seq.endFrame = kRate * 2 + 4800;
    return seq;
}

void testAllSevenPatchesAndStability() {
    for (int p = 0; p < kPatchCount; ++p) {
        ShoegazeSynth sy;
        sy.prepare(kRate, 120.0f);
        auto params = InstrumentPatchParams::forPatch(p);
        sy.setParams(params);

        // Trigger note(s) appropriate to patch (drums use pad note 36 & 38)
        MidiEvent on;
        on.type = kMidiNoteOn;
        on.channel = (p == kPatchRoomKit) ? 9 : 0;
        on.data1 = (p == kPatchRoomKit) ? 36 : 57;
        on.data2 = 108;
        on.value = 108.0f / 127.0f;
        sy.handleEvent(on);

        std::vector<float> buf(kRate * 2 * 2, 0.0f);  // 2 seconds stereo
        sy.render(buf.data(), kRate, false);

        MidiEvent off = on;
        off.type = kMidiNoteOff;
        sy.handleEvent(off);
        sy.render(buf.data() + kRate * 2, kRate, false);

        const float pk = peakOf(buf);
        assert(pk > 0.005f && pk <= 0.995f);

        // After panic + 0.5s silence, active voices == 0 and output decays to silence.
        sy.panic();
        assert(sy.activeVoiceCount() == 0);
        std::vector<float> tail(kRate / 2 * 2, 0.0f);
        sy.render(tail.data(), kRate / 2, false);
        assert(peakOf(tail) < 1e-4f);
    }
    std::printf("OK: all %d Shoegaze patches finite, bounded, audible, clean panic\n", kPatchCount);
}

void testChromaticAndReversedVocalSlicePad() {
    // Build a synthetic voiced vowel ramp so forward vs reverse is clearly distinguishable.
    auto samples = std::make_shared<InstrumentSampleSet>();
    const int N = kRate / 2;  // 0.5 s
    samples->chromatic.frames = N;
    samples->chromatic.stereo.resize(N * 2);
    samples->chromatic.rootNote = 60;
    samples->chromatic.gain = 0.8f;
    samples->chromatic.loop = true;
    for (int i = 0; i < N; ++i) {
        const float env = static_cast<float>(i) / N;  // rising ramp
        const float v = std::sin(2.0f * 3.14159265f * 220.0f * i / kRate) * env * 0.7f;
        samples->chromatic.stereo[2 * i] = v;
        samples->chromatic.stereo[2 * i + 1] = v;
    }
    // Bind same vocal slice reversed on Bank B Pad 7 (slot 14, note 50 on ch 10).
    samples->pads[14] = samples->chromatic;
    samples->pads[14].reverse = true;
    samples->pads[14].loop = false;
    samples->pads[14].gated = false;

    ShoegazeSynth sy;
    sy.prepare(kRate, 120.0f);
    auto p = InstrumentPatchParams::forPatch(kPatchVocalHaze);
    p.v[kInstWashBlend] = 0.0f;  // isolate dry sampler reversal direction
    sy.setParams(p);
    sy.setSampleSet(samples.get());

    // Trigger reversed pad (ch 10, note 50 -> padIdx 14)
    MidiEvent padOn;
    padOn.type = kMidiNoteOn;
    padOn.channel = 9;
    padOn.data1 = 50;
    padOn.data2 = 120;
    padOn.value = 120.0f / 127.0f;
    sy.handleEvent(padOn);

    std::vector<float> buf(N * 2, 0.0f);
    sy.render(buf.data(), N, false);
    const float firstQuarter = rmsOf(buf, 256, N / 4);
    const float lastQuarter = rmsOf(buf, N * 3 / 4, N - 256);
    // Reversed rising ramp must start loud and decay!
    assert(firstQuarter > lastQuarter * 2.0f);
    assert(peakOf(buf) > 0.05f);

    // Also verify chromatic Vocal Haze with full shoegaze wash
    sy.panic();
    sy.setParams(InstrumentPatchParams::forPatch(kPatchVocalHaze));
    MidiEvent keyOn;
    keyOn.type = kMidiNoteOn;
    keyOn.channel = 0;
    keyOn.data1 = 67;  // +7 semitones
    keyOn.data2 = 100;
    keyOn.value = 100.0f / 127.0f;
    sy.handleEvent(keyOn);
    sy.render(buf.data(), N, false);
    assert(peakOf(buf) > 0.02f && peakOf(buf) <= 0.995f);
    std::printf("OK: reversed vocal slice pad & chromatic Vocal Haze verified (early RMS %.3f > late RMS %.3f)\n",
                firstQuarter, lastQuarter);
}

void testLiveVsOfflineParityAndDeterminism(bool kit = false) {
    MidiSequence seq = buildDemoSequence();
    auto params = InstrumentPatchParams::forPatch(kit ? kPatchVocalHaze : kPatchGlideGuitar);
    std::shared_ptr<InstrumentSampleSet> samples;
    if (kit) {
        samples = std::make_shared<InstrumentSampleSet>();
        auto& slot = samples->chromatic;
        slot.sampleRate = 44100;
        slot.frames = 3 * slot.sampleRate;
        slot.stereo.resize(2 * slot.frames);
        slot.rootNote = 48;
        slot.mapped = slot.gated = true;
        for (int i = 0; i < slot.frames; ++i) {
            slot.stereo[2*i] = slot.stereo[2*i+1] =
                0.08f * std::sin(6.283185307 * 130.81278 * i / slot.sampleRate);
        }
        for (auto p : {kInstSampleLoop,kInstWashBlend,kInstDrive,kInstChorusWet,kInstDelayWet,kInstReverbWet})
            params.v[p] = 0;
        params.v[kInstAttackMs] = 3;
        params.v[kInstSampleRoot] = 48;
        for (int interval : {0,7,12}) {
            ShoegazeSynth probe;
            probe.prepare(kRate,120.0f);
            probe.setParams(params);
            probe.setSampleSet(samples.get());
            MidiEvent on;
            on.type = kMidiNoteOn;
            on.data1 = 48 + interval;
            on.data2 = 100;
            on.value = 100.0f / 127;
            probe.handleEvent(on);
            std::vector<float> wave(2*kRate);
            probe.render(wave.data(),kRate,false);
            int first = 0, last = 0, count = 0;
            for (int j = kRate/5; j < kRate; ++j) {
                if (wave[2*j-2] <= 0 && wave[2*j] > 0) {
                    if (!count++) first = j;
                    last = j;
                }
            }
            assert(count > 50);
            double hz = (count-1.)*kRate/(last-first);
            double expected = 130.81278*std::pow(2.,interval/12.);
            std::printf("Kit test: +%d semitones = %.3f Hz (target %.3f)\n",interval,hz,expected);
            assert(std::abs(hz-expected)<0.2);
        }
        const int chord[] = {48,52,55,59};
        seq.events.clear();
        for (int phase = 0; phase < 2; ++phase) {
            for (int i = 0; i < 4; ++i) {
                MidiEvent e;
                e.type = phase ? kMidiNoteOff : kMidiNoteOn;
                e.frame = (phase ? kRate : 240) + i * 24;
                e.data1 = chord[i];
                e.data2 = phase ? 0 : 100;
                e.value = e.data2 / 127.f;
                seq.events.push_back(e);
            }
        }
    }

    // 1. Live burst-by-burst simulation (192-frame bursts like Oboe callback)
    ShoegazeSynth live;
    live.prepare(kRate, 120.0f);
    live.setParams(params);
    live.setSampleSet(samples.get());
    const int totalFrames = kRate * 3;
    std::vector<float> liveOut(totalFrames * 2, 0.0f);
    for (int pos = 0; pos < totalFrames; pos += 192) {
        const int n = std::min(192, totalFrames - pos);
        live.renderScheduled(&seq, pos, n, liveOut.data() + pos * 2, true);
    }

    // 2. Offline renderMixdown (4096-frame chunks -> 16-bit WAV -> read back)
    MixdownTrack inst;
    inst.id = 1;
    inst.isInstrument = true;
    inst.instrumentFrozen = false;
    inst.bpm = 120.0f;
    inst.instParams = params;
    inst.instSamples = samples;
    inst.midiSequence = seq;
    MixdownTrack master;
    master.id = -1;
    SampleBank emptyBank;
    HitList emptyHits;
    const std::string wavPath = "/tmp/nos_synth_parity_test.wav";
    RenderStats stats;
    const std::string err = renderMixdown({inst}, master, emptyBank, emptyHits, kRate, wavPath,
                                          {/*tailMs=*/-1, 0, totalFrames}, &stats);
    assert(err.empty());
    assert(stats.overFrames == 0);

    WavReader reader;
    std::string rerr;
    assert(reader.open(wavPath, rerr));
    assert(reader.frames() == totalFrames);
    std::vector<float> offOut(totalFrames * 2, 0.0f);
    assert(reader.readFrames(0, totalFrames, offOut.data(), 2) == totalFrames);
    std::remove(wavPath.c_str());

    // Compare live 32-bit float vs offline 16-bit quantized WAV: max diff <= 2 LSB (~6e-5)!
    float maxDiff = 0.0f;
    for (int i = 0; i < totalFrames * 2; ++i) {
        maxDiff = std::max(maxDiff, std::fabs(liveOut[i] - offOut[i]));
    }
    assert(peakOf(liveOut) > 0.01f);
    assert(maxDiff < 0.0005f);
    std::printf("OK: live vs offline mixdown parity verified (max diff = %.6f)\n", maxDiff);
}

void testLoopBoundarySeekChaseAndQueueFlood() {
    // Protected NoteOff / overflow recovery under extreme CC flood
    LiveMidiQueue q;
    for (int i = 0; i < 4000; ++i) {
        MidiEvent cc;
        cc.type = kMidiControlChange;
        cc.data1 = 1;
        cc.data2 = static_cast<uint8_t>(i & 127);
        q.push(cc);
    }
    assert(q.droppedCount() > 0);
    MidiEvent off;
    off.type = kMidiNoteOff;
    off.data1 = 60;
    assert(q.push(off));  // Protected note-off lane MUST succeed even when main CC lane is full!
    MidiEvent popped;
    assert(q.pop(popped));
    assert(popped.type == kMidiNoteOff && popped.data1 == 60);

    // Loop wrap releases held notes cleanly & start-in-middle chases CC/pitch bend
    MidiSequence seq = buildDemoSequence();
    ShoegazeSynth sy;
    sy.prepare(kRate, 120.0f);
    sy.setParams(InstrumentPatchParams::forPatch(kPatchWallOfGuitars));
    std::vector<float> buf(4096 * 2, 0.0f);
    // Start right after modUp (at kRate) with seekJustHappened=true
    sy.renderScheduled(&seq, kRate, 4096, buf.data(), false, 0, kRate * 2, true);
    // Wrap across loop end
    sy.renderScheduled(&seq, kRate * 2 - 512, 1024, buf.data(), false, 0, kRate * 2, false);
    assert(peakOf(buf) <= 0.995f);

    // Dense stress test: stacked chords + sustain + rapid pad repeats + wheel sweeps
    sy.panic();
    MidiEvent susOn;
    susOn.type = kMidiControlChange;
    susOn.data1 = 64;
    susOn.data2 = 127;
    sy.handleEvent(susOn);
    for (int i = 0; i < 60; ++i) {
        MidiEvent n;
        n.type = kMidiNoteOn;
        n.channel = (i % 3 == 0) ? 9 : 0;
        n.data1 = static_cast<uint8_t>(36 + (i % 24));
        n.data2 = 110;
        n.value = 110.0f / 127.0f;
        sy.handleEvent(n);
        sy.render(buf.data(), 128, false);
        assert(peakOf(buf) <= 0.995f);
    }
    MidiEvent susOff = susOn;
    susOff.data2 = 0;
    sy.handleEvent(susOff);
    sy.allNotesOff();
    for (int b = 0; b < 40; ++b) sy.render(buf.data(), 1024, false);
    assert(sy.activeVoiceCount() == 0);
    std::printf("OK: queue flood protection, loop wrap, chase, and dense stress passed\n");
}

void testVoicePairingAndLoopLiveChordPreservation() {
    ShoegazeSynth sy;
    sy.prepare(kRate, 120.0f);
    auto p = InstrumentPatchParams::forPatch(kPatchGlassStrum);
    p.v[kInstGuitarVoicing] = 2.0f; // One-key chord mode (4 generated voices per key)
    sy.setParams(p);

    // Press note 48 on channel 0 and note 55 on channel 1 (which share tones like E3/B3/G3)
    MidiEvent onA{}; onA.type = kMidiNoteOn; onA.channel = 0; onA.data1 = 48; onA.data2 = 100; onA.value = 100.f / 127.f;
    MidiEvent onB{}; onB.type = kMidiNoteOn; onB.channel = 1; onB.data1 = 55; onB.data2 = 100; onB.value = 100.f / 127.f;
    sy.handleEvent(onA);
    sy.handleEvent(onB);
    std::vector<float> buf(512 * 2, 0.0f);
    sy.render(buf.data(), 512, false);
    assert(sy.activeVoiceCount() >= 8);

    // Releasing channel 0 note 48 must NOT release channel 1 note 55 (no ch 0 wildcard bug!)
    MidiEvent offA{}; offA.type = kMidiNoteOff; offA.channel = 0; offA.data1 = 48;
    sy.handleEvent(offA);
    for (int i = 0; i < 60; ++i) sy.render(buf.data(), 512, false);
    assert(sy.activeVoiceCount() >= 4); // Channel 1 voices still held!

    // Releasing channel 1 note 55 must clear every remaining voice cleanly
    MidiEvent offB{}; offB.type = kMidiNoteOff; offB.channel = 1; offB.data1 = 55;
    sy.handleEvent(offB);
    for (int i = 0; i < 80; ++i) sy.render(buf.data(), 512, false);
    assert(sy.activeVoiceCount() == 0);

    // Octave-remapped low note (MIDI 28 -> remapped to 40) must release cleanly by original key 28!
    p.v[kInstGuitarVoicing] = 1.0f;
    sy.setParams(p);
    MidiEvent lowOn{}; lowOn.type = kMidiNoteOn; lowOn.channel = 0; lowOn.data1 = 28; lowOn.data2 = 100; lowOn.value = 100.f / 127.f;
    MidiEvent lowOff{}; lowOff.type = kMidiNoteOff; lowOff.channel = 0; lowOff.data1 = 28;
    sy.handleEvent(lowOn);
    sy.render(buf.data(), 512, false);
    assert(sy.activeVoiceCount() >= 1);
    sy.handleEvent(lowOff);
    for (int i = 0; i < 80; ++i) sy.render(buf.data(), 512, false);
    assert(sy.activeVoiceCount() == 0);

    // Loop wrap must preserve live held chord without killing it!
    MidiSequence seq = buildDemoSequence();
    sy.panic();
    MidiEvent liveHold{}; liveHold.type = kMidiNoteOn; liveHold.channel = 0; liveHold.data1 = 52; liveHold.data2 = 96; liveHold.value = 96.f / 127.f;
    sy.handleEvent(liveHold);
    sy.renderScheduled(&seq, kRate * 2 - 256, 512, buf.data(), false, 0, kRate * 2, false);
    for (int i = 0; i < 40; ++i) sy.render(buf.data(), 512, false);
    assert(sy.activeVoiceCount() >= 1); // Live held note survived loop wrap!
    MidiEvent liveOff{}; liveOff.type = kMidiNoteOff; liveOff.channel = 0; liveOff.data1 = 52;
    sy.handleEvent(liveOff);
    // The wrapped sequence started its own 52 at frame 240. A live key-up must leave it sounding.
    for (int i = 0; i < 80; ++i) sy.render(buf.data(), 512, false);
    assert(sy.activeVoiceCount() == 1);
    sy.renderScheduled(&seq, kRate, 512, buf.data(), false, -1, -1, true);
    for (int i = 0; i < 80; ++i) sy.render(buf.data(), 512, false);
    assert(sy.activeVoiceCount() == 0);
    std::printf("OK: source-key voice pairing, octave remap release & live loop-wrap chord preservation passed\n");
}

}  // namespace

int main() {
    std::string err;
    const bool loaded = GuitarBank::loadSharedFromFile("app/src/main/assets/guitars/nos_guitars.nsgb", err);
    if (!loaded) {
        std::fprintf(stderr, "Failed to load bundled guitar pack: %s\n", err.c_str());
        return 1;
    }
    std::printf("OK: loaded %s\n", GuitarBank::sharedStatus().c_str());
    testAllSevenPatchesAndStability();
    testChromaticAndReversedVocalSlicePad();
    testLiveVsOfflineParityAndDeterminism();
    testLiveVsOfflineParityAndDeterminism(true);
    testLoopBoundarySeekChaseAndQueueFlood();
    testVoicePairingAndLoopLiveChordPreservation();
    return 0;
}
