#include "EffectHost.h"

#include <dirent.h>
#include <dlfcn.h>

#include <algorithm>
#include <cmath>
#include <cstring>

#include "effects/BuiltinEffects.h"

namespace {

std::string jsonEscape(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    for (char c : s) {
        if (c == '"' || c == '\\') out += '\\';
        if (static_cast<unsigned char>(c) >= 0x20) out += c;
    }
    return out;
}

float hintDefault(const LADSPA_PortRangeHint& hint, int sampleRate) {
    const LADSPA_PortRangeHintDescriptor d = hint.HintDescriptor;
    const float rate = LADSPA_IS_HINT_SAMPLE_RATE(d) ? static_cast<float>(sampleRate) : 1.0f;
    float lo = LADSPA_IS_HINT_BOUNDED_BELOW(d) ? hint.LowerBound * rate : 0.0f;
    float hi = LADSPA_IS_HINT_BOUNDED_ABOVE(d) ? hint.UpperBound * rate : 1.0f;
    switch (d & LADSPA_HINT_DEFAULT_MASK) {
        case LADSPA_HINT_DEFAULT_MINIMUM: return lo;
        case LADSPA_HINT_DEFAULT_MAXIMUM: return hi;
        case LADSPA_HINT_DEFAULT_0: return 0.0f;
        case LADSPA_HINT_DEFAULT_1: return 1.0f;
        case LADSPA_HINT_DEFAULT_100: return 100.0f;
        case LADSPA_HINT_DEFAULT_440: return 440.0f;
        case LADSPA_HINT_DEFAULT_LOW:
            return LADSPA_IS_HINT_LOGARITHMIC(d) ? std::exp(0.75f * std::log(std::max(lo, 1e-6f)) +
                                                            0.25f * std::log(std::max(hi, 1e-6f)))
                                                 : lo * 0.75f + hi * 0.25f;
        case LADSPA_HINT_DEFAULT_HIGH:
            return LADSPA_IS_HINT_LOGARITHMIC(d) ? std::exp(0.25f * std::log(std::max(lo, 1e-6f)) +
                                                            0.75f * std::log(std::max(hi, 1e-6f)))
                                                 : lo * 0.25f + hi * 0.75f;
        case LADSPA_HINT_DEFAULT_MIDDLE:
            return LADSPA_IS_HINT_LOGARITHMIC(d) ? std::exp(0.5f * (std::log(std::max(lo, 1e-6f)) +
                                                                    std::log(std::max(hi, 1e-6f))))
                                                 : 0.5f * (lo + hi);
        default: return lo;
    }
}

}  // namespace

EffectUnit::~EffectUnit() {
    if (!info || !info->descriptor) return;
    const LADSPA_Descriptor* d = info->descriptor;
    for (LADSPA_Handle h : {handleL, handleR}) {
        if (!h) continue;
        if (d->deactivate) d->deactivate(h);
        if (d->cleanup) d->cleanup(h);
    }
}

EffectHost& EffectHost::instance() {
    static EffectHost host;
    return host;
}

void EffectHost::registerDescriptor(const LADSPA_Descriptor* d, const std::string& source) {
    if (!d || !d->run || !d->instantiate) return;
    int audioIn = 0, audioOut = 0;
    for (unsigned long p = 0; p < d->PortCount; ++p) {
        const LADSPA_PortDescriptor pd = d->PortDescriptors[p];
        if (LADSPA_IS_PORT_AUDIO(pd)) {
            if (LADSPA_IS_PORT_INPUT(pd)) ++audioIn;
            else ++audioOut;
        }
    }
    const bool stereo = (audioIn == 2 && audioOut == 2);
    const bool mono = (audioIn == 1 && audioOut == 1);
    if (!stereo && !mono) return;  // unsupported topology

    EffectInfo info;
    info.id = source + ":" + (d->Label ? d->Label : "?");
    info.name = d->Name ? d->Name : info.id;
    info.stereo = stereo;
    info.descriptor = d;
    for (unsigned long p = 0; p < d->PortCount; ++p) {
        const LADSPA_PortDescriptor pd = d->PortDescriptors[p];
        if (!LADSPA_IS_PORT_CONTROL(pd) || !LADSPA_IS_PORT_INPUT(pd)) continue;
        EffectControlPort port;
        port.name = d->PortNames[p] ? d->PortNames[p] : "?";
        port.portIndex = static_cast<int>(p);
        const LADSPA_PortRangeHint& hint = d->PortRangeHints[p];
        const LADSPA_PortRangeHintDescriptor hd = hint.HintDescriptor;
        port.min = LADSPA_IS_HINT_BOUNDED_BELOW(hd) ? hint.LowerBound : 0.0f;
        port.max = LADSPA_IS_HINT_BOUNDED_ABOVE(hd) ? hint.UpperBound : 1.0f;
        if (LADSPA_IS_HINT_SAMPLE_RATE(hd)) {
            port.min *= 48000.0f;
            port.max *= 48000.0f;
        }
        port.def = hintDefault(hint, 48000);
        if (info.id=="builtin:nos_eq7" && p%5==2) {
            constexpr float centres[]={60,150,400,1000,2500,6000,12000};
            port.def=centres[p/5];
        }
        port.logarithmic = LADSPA_IS_HINT_LOGARITHMIC(hd);
        port.integer = LADSPA_IS_HINT_INTEGER(hd);
        port.toggled = LADSPA_IS_HINT_TOGGLED(hd);
        info.controls.push_back(std::move(port));
    }
    mCatalog[info.id] = std::move(info);
}

void EffectHost::scan(const std::string& dir) {
    std::lock_guard<std::mutex> lock(mMutex);
    if (!mBuiltinsDone) {
        for (unsigned long i = 0;; ++i) {
            const LADSPA_Descriptor* d = pawBuiltinDescriptor(i);
            if (!d) break;
            registerDescriptor(d, "builtin");
        }
        mBuiltinsDone = true;
    }
    if (dir.empty()) return;

    DIR* dp = opendir(dir.c_str());
    if (!dp) return;
    while (dirent* entry = readdir(dp)) {
        const std::string name = entry->d_name;
        if (name.size() < 3 || name.substr(name.size() - 3) != ".so") continue;
        const std::string path = dir + "/" + name;
        if (std::find(mScannedFiles.begin(), mScannedFiles.end(), path) != mScannedFiles.end())
            continue;
        mScannedFiles.push_back(path);
        void* handle = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
        if (!handle) continue;
        auto entryFn = reinterpret_cast<LADSPA_Descriptor_Function>(
                dlsym(handle, "ladspa_descriptor"));
        if (!entryFn) {
            dlclose(handle);
            continue;
        }
        mDlHandles.push_back(handle);  // held for the process lifetime
        for (unsigned long i = 0;; ++i) {
            const LADSPA_Descriptor* d = entryFn(i);
            if (!d) break;
            registerDescriptor(d, path);
        }
    }
    closedir(dp);
}

const EffectInfo* EffectHost::findLocked(const std::string& id) {
    auto it = mCatalog.find(id);
    return it == mCatalog.end() ? nullptr : &it->second;
}

const EffectInfo* EffectHost::find(const std::string& id) {
    std::lock_guard<std::mutex> lock(mMutex);
    return findLocked(id);
}

std::string EffectHost::catalogJson() {
    std::lock_guard<std::mutex> lock(mMutex);
    std::string s = "[";
    bool first = true;
    for (auto& [id, info] : mCatalog) {
        if (!first) s += ",";
        first = false;
        s += "{\"id\":\"" + jsonEscape(id) + "\",\"name\":\"" + jsonEscape(info.name) +
             "\",\"stereo\":" + (info.stereo ? "true" : "false") + ",\"ports\":[";
        for (size_t p = 0; p < info.controls.size(); ++p) {
            const EffectControlPort& port = info.controls[p];
            if (p) s += ",";
            char buf[256];
            snprintf(buf, sizeof(buf),
                     "{\"name\":\"%s\",\"def\":%g,\"min\":%g,\"max\":%g,"
                     "\"log\":%s,\"int\":%s,\"toggle\":%s}",
                     jsonEscape(port.name).c_str(), port.def, port.min, port.max,
                     port.logarithmic ? "true" : "false", port.integer ? "true" : "false",
                     port.toggled ? "true" : "false");
            s += buf;
        }
        s += "]}";
    }
    s += "]";
    return s;
}

EffectChain* EffectHost::buildChain(const std::vector<std::string>& ids,
                                    const std::vector<std::vector<float>>& controlValues,
                                    const std::vector<uint8_t>& bypasses,
                                    const std::vector<float>& mixes,
                                    int sampleRate, int maxFrames) {
    std::lock_guard<std::mutex> lock(mMutex);
    auto chain = std::make_unique<EffectChain>();
    chain->mMaxFrames = maxFrames;
    // ~15 ms control smoothing regardless of sample rate.
    const float sr = static_cast<float>(sampleRate > 0 ? sampleRate : 48000);
    chain->mCtlCoef = 1.0f - std::exp(-static_cast<float>(EffectChain::kCtlBlock) / (0.015f * sr));
    chain->mRmsCoef = 1.0f - std::exp(-1.0f / (0.300f * sr));
    chain->mMatchGainCoef = 1.0f - std::exp(-1.0f / (0.050f * sr));
    for (int c = 0; c < 2; ++c) {
        chain->mBufA[c].assign(static_cast<size_t>(maxFrames), 0.0f);
        chain->mBufB[c].assign(static_cast<size_t>(maxFrames), 0.0f);
    }

    for (size_t i = 0; i < ids.size(); ++i) {
        const EffectInfo* info = findLocked(ids[i]);
        if (!info) continue;  // plugin gone: skip, never fatal
        const LADSPA_Descriptor* d = info->descriptor;

        auto unit = std::make_unique<EffectUnit>();
        unit->sourceIndex = i;
        unit->info = info;
        if (info->id.compare(0,8,"builtin:")==0 && d->ImplementationData)
            unit->setPhase = static_cast<const BuiltinClock*>(d->ImplementationData)->setPhase;
        unit->controlValues.resize(info->controls.size());
        unit->overrides.assign(info->controls.size(), NAN);
        unit->controlTargets = std::vector<std::atomic<float>>(info->controls.size());
        unit->controlSnap.resize(info->controls.size());
        for (size_t p = 0; p < info->controls.size(); ++p) {
            unit->controlValues[p] =
                    (i < controlValues.size() && p < controlValues[i].size())
                            ? controlValues[i][p]
                            : info->controls[p].def;
            unit->controlTargets[p].store(unit->controlValues[p], std::memory_order_relaxed);
            unit->controlSnap[p] =
                    (info->controls[p].integer || info->controls[p].toggled) ? 1 : 0;
        }
        const bool bypass = i < bypasses.size() && bypasses[i] != 0;
        const float mix = i < mixes.size() ? std::min(std::max(mixes[i], 0.0f), 1.0f) : 1.0f;
        unit->bypass.store(bypass, std::memory_order_relaxed);
        unit->mix.store(mix, std::memory_order_relaxed);
        // A rebuilt chain starts at its settled state, with no fade-in.
        unit->wet = bypass ? 0.0f : mix;
        unit->wetTarget.store(unit->wet, std::memory_order_relaxed);
        unit->controlOutputs.assign(d->PortCount, 0.0f);

        // Audio port indices, once: in descriptor order, inputs then outputs.
        // A mono unit contributes one of each and runs both handles on them.
        for (unsigned long p = 0, in = 0, out = 0; p < d->PortCount; ++p) {
            const LADSPA_PortDescriptor pd = d->PortDescriptors[p];
            if (!LADSPA_IS_PORT_AUDIO(pd)) continue;
            if (LADSPA_IS_PORT_INPUT(pd)) {
                if (in < 2) unit->audioIn[in++] = p;
            } else {
                if (out < 2) unit->audioOut[out++] = p;
            }
        }

        unit->handleL = d->instantiate(d, static_cast<unsigned long>(sampleRate));
        if (!unit->handleL) continue;
        if (!info->stereo) {
            unit->handleR = d->instantiate(d, static_cast<unsigned long>(sampleRate));
            if (!unit->handleR) continue;  // unit dtor cleans up handleL
        }

        // Audio buffers are connected per-process() call (ping-pong); control
        // ports connect once, here.
        for (LADSPA_Handle h : {unit->handleL, unit->handleR}) {
            if (!h) continue;
            for (unsigned long p = 0; p < d->PortCount; ++p) {
                const LADSPA_PortDescriptor pd = d->PortDescriptors[p];
                if (!LADSPA_IS_PORT_CONTROL(pd)) continue;
                if (LADSPA_IS_PORT_INPUT(pd)) {
                    // Find our control slot for this port index.
                    for (size_t ci = 0; ci < info->controls.size(); ++ci) {
                        if (info->controls[ci].portIndex == static_cast<int>(p)) {
                            d->connect_port(h, p, &unit->controlValues[ci]);
                            break;
                        }
                    }
                } else {
                    d->connect_port(h, p, &unit->controlOutputs[p]);
                }
            }
            if (d->activate) d->activate(h);
        }
        chain->mUnits.push_back(std::move(unit));
    }
    return chain.release();
}

// Control thread. Both setters only publish atomics: the callback owns every
// write to controlValues (the storage the plugin reads) and to wet.
void EffectChain::setControl(size_t unitIdx, size_t controlIdx, float value) {
    // Offline processors and unavailable plugins have no live instance.
    auto slot = std::find_if(mUnits.begin(),mUnits.end(),[unitIdx](const auto& u){ return u->sourceIndex == unitIdx; });
    if (slot == mUnits.end()) return;
    EffectUnit& unit = **slot;
    if (controlIdx >= unit.controlTargets.size()) return;
    unit.controlTargets[controlIdx].store(value, std::memory_order_relaxed);
}

void EffectChain::setUnitState(size_t unitIdx, bool bypass, float mix) {
    // Offline processors and unavailable plugins have no live instance.
    auto slot = std::find_if(mUnits.begin(),mUnits.end(),[unitIdx](const auto& u){ return u->sourceIndex == unitIdx; });
    if (slot == mUnits.end()) return;
    EffectUnit& unit = **slot;
    const float clamped = std::min(std::max(mix, 0.0f), 1.0f);
    unit.bypass.store(bypass, std::memory_order_relaxed);
    unit.mix.store(clamped, std::memory_order_relaxed);
    unit.wetTarget.store(bypass ? 0.0f : clamped, std::memory_order_relaxed);
}

void EffectChain::setUnitLevelMatch(size_t unitIdx, bool enabled) {
    auto slot = std::find_if(mUnits.begin(), mUnits.end(),
                             [unitIdx](const auto& u) { return u->sourceIndex == unitIdx; });
    if (slot == mUnits.end()) return;
    EffectUnit& unit = **slot;
    unit.levelMatch.store(enabled, std::memory_order_relaxed);
    if (!enabled) unit.levelMatchDb.store(0.0f, std::memory_order_relaxed);
}

float EffectChain::unitLevelMatchDb(size_t sourceIndex) const {
    for (const auto& u : mUnits) {
        if (u->sourceIndex == sourceIndex) {
            return u->levelMatchDb.load(std::memory_order_relaxed);
        }
    }
    return 0.0f;
}

void EffectChain::clearOverrides() {
    for (auto& u : mUnits) {
        u->mixOverride = -1;
        std::fill(u->overrides.begin(), u->overrides.end(), NAN);
    }
}

void EffectChain::automateMix(size_t slot, float mix) {
    for (auto& u : mUnits) if (u->sourceIndex == slot)
        u->mixOverride = std::clamp(mix, 0.f, 1.f);
}

void EffectChain::automateControl(size_t slot, size_t port, float value) {
    for (auto& u : mUnits) if (u->sourceIndex == slot && port < u->overrides.size()) {
        const auto& hint = u->info->controls[port];
        if (!u->controlSnap[port] && hint.min < hint.max)
            u->overrides[port] = std::clamp(value, hint.min, hint.max);
    }
}

bool EffectChain::settled(const EffectUnit& unit) {
    if (unit.wet != unit.wetGoal()) return false;
    for (size_t ci = 0; ci < unit.controlValues.size(); ++ci) {
        if (unit.controlValues[ci] != unit.target(ci))
            return false;
    }
    return true;
}

void EffectChain::smoothControls(EffectUnit& unit) const {
    for (size_t ci = 0; ci < unit.controlValues.size(); ++ci) {
        const float target = unit.target(ci);
        // Mode switches must not glide through in-between values.
        if (unit.controlSnap[ci]) {
            unit.controlValues[ci] = target;
            continue;
        }
        float v = unit.controlValues[ci] + mCtlCoef * (target - unit.controlValues[ci]);
        if (std::fabs(v - target) < 1e-6f * (1.0f + std::fabs(target))) v = target;
        unit.controlValues[ci] = v;
    }
}

void EffectChain::runUnit(const EffectUnit& unit, float* const src[2], float* const dst[2],
                          int off, int n) {
    const LADSPA_Descriptor* d = unit.info->descriptor;
    if (unit.info->stereo) {
        d->connect_port(unit.handleL, unit.audioIn[0], src[0] + off);
        d->connect_port(unit.handleL, unit.audioIn[1], src[1] + off);
        d->connect_port(unit.handleL, unit.audioOut[0], dst[0] + off);
        d->connect_port(unit.handleL, unit.audioOut[1], dst[1] + off);
        d->run(unit.handleL, static_cast<unsigned long>(n));
        return;
    }
    const LADSPA_Handle handles[2] = {unit.handleL, unit.handleR};
    for (int c = 0; c < 2; ++c) {
        d->connect_port(handles[c], unit.audioIn[0], src[c] + off);
        d->connect_port(handles[c], unit.audioOut[0], dst[c] + off);
        d->run(handles[c], static_cast<unsigned long>(n));
    }
}

void EffectChain::process(float* stereoInterleaved, int frames, int64_t timeline) {
    // USB and phone routes can split a 64-frame period across two callbacks.
    // Resume the old ramp and step control smoothing only once per period.
    const int phase = timeline < 0 ? 0 : int(timeline % kCtlBlock);
    const bool resume = phase != 0 && timeline == nextFrame;
    nextFrame = timeline < 0 ? -1 : timeline + frames;
    if (mUnits.empty() || frames > mMaxFrames) return;

    float* src[2] = {mBufA[0].data(), mBufA[1].data()};
    float* dst[2] = {mBufB[0].data(), mBufB[1].data()};
    for (int i = 0; i < frames; ++i) {
        src[0][i] = stereoInterleaved[2 * i];
        src[1][i] = stereoInterleaved[2 * i + 1];
    }

    for (auto& unitPtr : mUnits) {
        EffectUnit& unit = *unitPtr;

        const bool matchOn = unit.levelMatch.load(std::memory_order_relaxed);
        const bool matchActive = matchOn || std::fabs(unit.matchGain - 1.0f) > 1e-4f;

        // Keep delay and reverb state moving through automated dry sections.
        // Explicit bypass and static dry inserts retain the legacy fast path.
        if ((unit.mixOverride < 0 || unit.bypass.load(std::memory_order_relaxed)) &&
            unit.wetGoal() <= 0.0f && unit.wet < 1e-3f) {
            unit.wet = 0.0f;
            if (matchActive) {
                // Smoothly relax compensation back to unity when bypassed so dry passes untouched.
                unit.matchTargetGain = 1.0f;
                for (int i = 0; i < frames; ++i) {
                    unit.matchGain += mMatchGainCoef * (1.0f - unit.matchGain);
                }
                if (std::fabs(unit.matchGain - 1.0f) < 1e-4f) unit.matchGain = 1.0f;
                unit.levelMatchDb.store(0.0f, std::memory_order_relaxed);
            }
            continue;
        }

        // Nothing moving means nothing to re-smooth: one full-length run
        // instead of frames/kCtlBlock of them. This is the normal case; a chain
        // only leaves it while a knob moves.
        const bool isSettled = settled(unit);
        const int block = isSettled ? frames : kCtlBlock;

        for (int off = 0; off < frames; off += block) {
            const int n = std::min(block, frames - off);

            float w0 = unit.wet;
            float w1 = w0;
            if (!isSettled) {
                if (!resume) {
                    smoothControls(unit);
                    const float target = unit.wetGoal();
                    unit.wetAtBoundary = w0 + mCtlCoef * (target - w0);
                    if (std::fabs(unit.wetAtBoundary - target) < 1e-4f) unit.wetAtBoundary = target;
                }
                w1 = unit.wetAtBoundary;
                if (timeline >= 0 && phase + n < kCtlBlock)
                    w1 = w0 + (w1-w0)*float(n)/float(kCtlBlock-phase);
                unit.wet = w1;
            }

            if (unit.setPhase) unit.setPhase(unit.handleL, timeline < 0 ? -1 : (resume ? phase : 0));
            runUnit(unit, src, dst, off, n);

            // Fully wet must stay bit-exact. A settled blend has w0 == w1, so
            // the ramp collapses to a constant factor.
            if (w0 < 1.0f || w1 < 1.0f) {
                const float step = n > 0 ? (w1 - w0) / static_cast<float>(n) : 0.0f;
                for (int c = 0; c < 2; ++c) {
                    float w = w0;
                    float* wetBuf = dst[c] + off;
                    const float* dryBuf = src[c] + off;
                    for (int i = 0; i < n; ++i) {
                        w += step;
                        wetBuf[i] = w * wetBuf[i] + (1.0f - w) * dryBuf[i];
                    }
                }
            }
        }
        // Optional runtime-only level-matched audition: matches processed output RMS to
        // dry input RMS (silence-gated at -60 dBFS, bounded ±12 dB, ~50 ms smoothed).
        if (matchActive) {
            constexpr float kSilenceMeanSq = 1e-6f;     // -60 dBFS RMS gate
            constexpr float kDeepSilenceSq = 1e-7f;     // -70 dBFS decay back to unity
            constexpr float kMinGain = 0.25118864f;     // -12 dB
            constexpr float kMaxGain = 3.9810717f;      // +12 dB
            const bool activeNow = matchOn && unit.wet > 1e-3f;
            for (int i = 0; i < frames; ++i) {
                const float dL = src[0][i], dR = src[1][i];
                const float wL = dst[0][i], wR = dst[1][i];
                const float dryP = 0.5f * (dL * dL + dR * dR);
                const float wetP = 0.5f * (wL * wL + wR * wR);
                if (std::isfinite(dryP)) unit.dryMeanSq += mRmsCoef * (dryP - unit.dryMeanSq);
                if (std::isfinite(wetP)) unit.wetMeanSq += mRmsCoef * (wetP - unit.wetMeanSq);
                if (unit.dryMeanSq < 1e-20f) unit.dryMeanSq = 0.0f;
                if (unit.wetMeanSq < 1e-20f) unit.wetMeanSq = 0.0f;
                if (activeNow) {
                    if (unit.dryMeanSq > kSilenceMeanSq && unit.wetMeanSq > kSilenceMeanSq) {
                        const float ratio = std::sqrt(unit.dryMeanSq / unit.wetMeanSq);
                        unit.matchTargetGain = std::clamp(ratio, kMinGain, kMaxGain);
                    } else if (unit.dryMeanSq < kDeepSilenceSq && unit.wetMeanSq < kDeepSilenceSq) {
                        unit.matchTargetGain += mRmsCoef * (1.0f - unit.matchTargetGain);
                    }
                } else {
                    unit.matchTargetGain = 1.0f;
                }
                unit.matchGain += mMatchGainCoef * (unit.matchTargetGain - unit.matchGain);
                dst[0][i] = wL * unit.matchGain;
                dst[1][i] = wR * unit.matchGain;
            }
            if (!matchOn && std::fabs(unit.matchGain - 1.0f) < 1e-4f) unit.matchGain = 1.0f;
            const float db = activeNow
                    ? 20.0f * std::log10(std::max(unit.matchGain, 1e-6f))
                    : 0.0f;
            unit.levelMatchDb.store(std::isfinite(db) ? db : 0.0f, std::memory_order_relaxed);
        }
        std::swap(src[0], dst[0]);
        std::swap(src[1], dst[1]);
    }

    // After the last swap, src holds the processed audio.
    for (int i = 0; i < frames; ++i) {
        stereoInterleaved[2 * i] = src[0][i];
        stereoInterleaved[2 * i + 1] = src[1][i];
    }
}

float EffectChain::compressorLevel(size_t sourceIndex) const {
    for (auto& u : mUnits) {
        if (u->sourceIndex == sourceIndex && u->wetTarget.load(std::memory_order_relaxed) > 0) {
            if (u->info->descriptor == pawBuiltinDescriptor(1)) return compressorGain(u->handleL);
            if (u->info->descriptor == pawBuiltinDescriptor(9)) return deEsserGain(u->handleL);
        }
    }
    return 1;
}
