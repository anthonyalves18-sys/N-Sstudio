#pragma once

#include <memory>
#include <string>
#include <vector>

#include "Automation.h"
#include "MidiTypes.h"
#include "Sampler.h"
#include "Timeline.h"

// Offline render of the master bus: same clip render, gain/pan law and effect
// hosting as live playback, pulled straight from the take files with no
// real-time constraint. Output is a 16-bit stereo WAV for the share sheet.

struct MixdownTrack {
    int id = 0;  // what the sampler's samples name as their track
    std::vector<ClipRef> clips;
    float gain = 1.0f;
    float pan = 0.0f;
    int pocketSource = 0, pocketDepth = 3;
    bool mute = false;
    bool solo = false;
    std::vector<std::string> effectIds;
    std::vector<std::vector<float>> effectValues;
    std::vector<uint8_t> effectBypasses;
    std::vector<float> effectMixes;
    AutoSet automation;
    bool isInstrument = false;
    bool instrumentFrozen = false;
    float bpm = 120.0f;
    InstrumentPatchParams instParams = InstrumentPatchParams::forPatch(kPatchGlassStrum);
    MidiSequence midiSequence;
    std::shared_ptr<InstrumentSampleSet> instSamples;
};

// -1 preserves the original fixed internal preview length. A positive tail
// is an explicit export, 0 waits for decay. A bounded span takes precedence
// and rolls the processors from zero to preserve delay and compressor state.
struct RenderOptions {
    int tailMs = -1;
    int64_t from = 0, until = 0;
};
struct RenderStats {
    int64_t overFrames = 0, firstOver = -1;
    bool limitReached = false;
};

// Blocking; call off the UI thread. The sampler's hits play
// through the same voice pool the callback uses, into their track ahead of its
// chain. Returns "" on success, else an error.
std::string renderMixdown(const std::vector<MixdownTrack>& tracks, const MixdownTrack& master,
                          const SampleBank& bank, const HitList& hits, int sampleRate,
                          const std::string& outPath, RenderOptions options = {}, RenderStats* stats = nullptr);
