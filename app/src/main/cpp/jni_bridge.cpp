#include <jni.h>

#include <algorithm>
#include <memory>
#include <string>
#include <vector>

#include "AudioEngine.h"
#include "EffectHost.h"
#include "Mixdown.h"
#include "Peaks.h"
#include "Tune.h"

namespace {

std::string toStdString(JNIEnv* env, jstring s) {
    if (!s) return "";
    const char* chars = env->GetStringUTFChars(s, nullptr);
    std::string out(chars ? chars : "");
    if (chars) env->ReleaseStringUTFChars(s, chars);
    return out;
}

std::vector<std::string> toStringVector(JNIEnv* env, jobjectArray arr) {
    std::vector<std::string> out;
    if (!arr) return out;
    const jsize n = env->GetArrayLength(arr);
    out.reserve(n);
    for (jsize i = 0; i < n; ++i) {
        auto s = static_cast<jstring>(env->GetObjectArrayElement(arr, i));
        out.push_back(toStdString(env, s));
        env->DeleteLocalRef(s);
    }
    return out;
}

std::vector<int64_t> toLongVector(JNIEnv* env, jlongArray arr) {
    std::vector<int64_t> out;
    if (!arr) return out;
    const jsize n = env->GetArrayLength(arr);
    out.resize(n);
    env->GetLongArrayRegion(arr, 0, n, reinterpret_cast<jlong*>(out.data()));
    return out;
}

std::vector<std::vector<float>> toFloatArrays(JNIEnv* env, jobjectArray arr) {
    std::vector<std::vector<float>> out;
    if (!arr) return out;
    const jsize n = env->GetArrayLength(arr);
    out.resize(n);
    for (jsize i = 0; i < n; ++i) {
        auto fa = static_cast<jfloatArray>(env->GetObjectArrayElement(arr, i));
        if (fa) {
            const jsize m = env->GetArrayLength(fa);
            out[i].resize(m);
            env->GetFloatArrayRegion(fa, 0, m, out[i].data());
            env->DeleteLocalRef(fa);
        }
    }
    return out;
}

std::vector<uint8_t> toBoolVector(JNIEnv* env, jbooleanArray arr) {
    std::vector<uint8_t> out;
    if (!arr) return out;
    const jsize n = env->GetArrayLength(arr);
    out.resize(n);
    env->GetBooleanArrayRegion(arr, 0, n, reinterpret_cast<jboolean*>(out.data()));
    return out;
}

std::vector<float> toFloatVector(JNIEnv* env, jfloatArray arr) {
    std::vector<float> out;
    if (!arr) return out;
    const jsize n = env->GetArrayLength(arr);
    out.resize(n);
    env->GetFloatArrayRegion(arr, 0, n, out.data());
    return out;
}

// Keeps the arrays' order: the clip list is a stack (later clips play over
// earlier ones where they overlap, see Timeline.h), so index i here is index i
// of the song's clip list.
std::vector<ClipRef> toClips(JNIEnv* env, jobjectArray paths, jlongArray srcStarts,
                             jlongArray lengths, jlongArray timelineStarts,
                             jlongArray fadeIns, jlongArray fadeOuts, jlongArray gains) {
    const std::vector<std::string> p = toStringVector(env, paths);
    const std::vector<int64_t> ss = toLongVector(env, srcStarts);
    const std::vector<int64_t> ln = toLongVector(env, lengths);
    const std::vector<int64_t> ts = toLongVector(env, timelineStarts);
    const std::vector<int64_t> fi = toLongVector(env, fadeIns);
    const std::vector<int64_t> fo = toLongVector(env, fadeOuts);
    std::vector<ClipRef> clips;
    const size_t n = std::min(std::min(p.size(), ss.size()), std::min(ln.size(), ts.size()));
    clips.reserve(n);
    for (size_t i = 0; i < n; ++i)
        clips.push_back({p[i], ss[i], ln[i], ts[i], i < fi.size() ? fi[i] : 0,
                         i < fo.size() ? fo[i] : 0});
    const auto data = toLongVector(env, gains);
    size_t cursor = 0;
    for (auto& clip : clips) {
        if (cursor + 2 > data.size()) break;
        clip.gainDb = data[cursor++] / 1000.f;
        const auto count = data[cursor++];
        for (int64_t i = 0; i<count && cursor+3 <= data.size(); ++i) {
            clip.ranges.push_back({data[cursor], data[cursor+1], data[cursor+2] / 1000.f});
            cursor += 3;
        }
    }
    return clips;
}

// Mixdown is assembled across several JNI calls (avoids JSON parsing in C++);
// control-side single-threaded by the Kotlin caller.
std::vector<MixdownTrack> gMixTracks;
MixdownTrack gMixMaster;
SampleBank gMixBank;
HitList gMixHits;

std::unique_ptr<SampleBank> loadBank(JNIEnv* env, jintArray trackIds, jobjectArray paths,
                                     jlongArray srcStarts, jlongArray lengths, jint* loaded) {
    const std::vector<std::string> p = toStringVector(env, paths);
    const std::vector<int64_t> ss = toLongVector(env, srcStarts);
    const std::vector<int64_t> ln = toLongVector(env, lengths);
    std::vector<jint> ids(trackIds ? env->GetArrayLength(trackIds) : 0);
    if (!ids.empty()) env->GetIntArrayRegion(trackIds, 0, ids.size(), ids.data());
    const size_t n = std::min(std::min(p.size(), ids.size()), std::min(ss.size(), ln.size()));

    auto bank = std::make_unique<SampleBank>();
    bank->samples.resize(n);
    *loaded = 0;
    for (size_t i = 0; i < n; ++i) {
        bank->samples[i].trackId = ids[i];
        std::string err;
        if (loadSampleSlice(p[i], ss[i], ln[i], bank->samples[i], err)) ++*loaded;
    }
    return bank;
}

// Hits sorted by frame, as the voice pool's search needs.
std::unique_ptr<HitList> toHits(JNIEnv* env, jlongArray frames, jintArray samples,
                                jfloatArray velocities, jlong loopFrames) {
    const std::vector<int64_t> f = toLongVector(env, frames);
    const std::vector<float> v = toFloatVector(env, velocities);
    std::vector<jint> s(samples ? env->GetArrayLength(samples) : 0);
    if (!s.empty()) env->GetIntArrayRegion(samples, 0, s.size(), s.data());
    auto list = std::make_unique<HitList>();
    const size_t n = std::min(std::min(f.size(), s.size()), v.size());
    list->hits.reserve(n);
    for (size_t i = 0; i < n; ++i) list->hits.push_back({f[i], s[i], v[i]});
    std::stable_sort(list->hits.begin(), list->hits.end(),
                     [](const SampleHit& a, const SampleHit& b) { return a.frame < b.frame; });
    list->loopFrames = loopFrames;
    return list;
}

InstrumentPatchParams toInstParams(JNIEnv* env, jfloatArray arr, jint seed) {
    InstrumentPatchParams p = InstrumentPatchParams::forPatch(kPatchGlassStrum);
    const std::vector<float> vals = toFloatVector(env, arr);
    const size_t n = std::min<size_t>(vals.size(), kInstParamCount);
    for (size_t i = 0; i < n; ++i) p.v[i] = vals[i];
    p.seed = static_cast<uint32_t>(seed);
    return p;
}

std::unique_ptr<MidiSequence> toMidiSequence(JNIEnv* env, jint trackId, jlongArray frames,
                                             jintArray types, jintArray channels,
                                             jintArray data1, jintArray data2,
                                             jfloatArray values, jlong endFrame) {
    auto seq = std::make_unique<MidiSequence>();
    const std::vector<int64_t> fr = toLongVector(env, frames);
    const std::vector<float> va = toFloatVector(env, values);
    auto toIntVec = [&](jintArray a) {
        std::vector<jint> v(a ? env->GetArrayLength(a) : 0);
        if (!v.empty()) env->GetIntArrayRegion(a, 0, static_cast<jsize>(v.size()), v.data());
        return v;
    };
    const auto ty = toIntVec(types);
    const auto ch = toIntVec(channels);
    const auto d1 = toIntVec(data1);
    const auto d2 = toIntVec(data2);
    const size_t n = std::min({fr.size(), ty.size(), ch.size(), d1.size(), d2.size(), va.size()});
    seq->events.reserve(n);
    for (size_t i = 0; i < n; ++i) {
        MidiEvent ev;
        ev.frame = fr[i];
        ev.trackId = trackId;
        ev.type = static_cast<uint8_t>(ty[i]);
        ev.channel = static_cast<uint8_t>(ch[i] & 0x0F);
        ev.data1 = static_cast<uint8_t>(d1[i] & 0x7F);
        ev.data2 = static_cast<uint8_t>(d2[i] & 0x7F);
        ev.value = va[i];
        seq->events.push_back(ev);
    }
    std::stable_sort(seq->events.begin(), seq->events.end(),
                     [](const MidiEvent& a, const MidiEvent& b) { return a.frame < b.frame; });
    seq->endFrame = endFrame;
    return seq;
}

std::unique_ptr<InstrumentSampleSet> loadInstrumentSamples(
        JNIEnv* env, jintArray slotIndices, jobjectArray paths, jlongArray srcStarts,
        jlongArray lengths, jintArray rootNotes, jfloatArray fineTunes, jfloatArray gains,
        jbooleanArray reverses, jbooleanArray loops, jbooleanArray gateds, jintArray chokes, jintArray layout,
        jint* loadedCount) {
    auto set = std::make_unique<InstrumentSampleSet>();
    const std::vector<std::string> p = toStringVector(env, paths);
    const std::vector<int64_t> ss = toLongVector(env, srcStarts);
    const std::vector<int64_t> ln = toLongVector(env, lengths);
    const std::vector<float> ft = toFloatVector(env, fineTunes);
    const std::vector<float> gn = toFloatVector(env, gains);
    const std::vector<uint8_t> rv = toBoolVector(env, reverses);
    const std::vector<uint8_t> lp = toBoolVector(env, loops);
    const std::vector<uint8_t> gt = toBoolVector(env, gateds);
    auto toIntVec = [&](jintArray a) {
        std::vector<jint> v(a ? env->GetArrayLength(a) : 0);
        if (!v.empty()) env->GetIntArrayRegion(a, 0, static_cast<jsize>(v.size()), v.data());
        return v;
    };
    const auto slots = toIntVec(slotIndices);
    const auto roots = toIntVec(rootNotes);
    const auto ch = toIntVec(chokes);
    const auto map = toIntVec(layout);
    const size_t n = std::min({slots.size(), p.size(), ss.size(), ln.size()});
    *loadedCount = 0;
    for (size_t i = 0; i < n; ++i) {
        if (p[i].empty()) continue;
        Sample tmp;
        std::string err;
        if (!loadSampleSlice(p[i], ss[i], ln[i], tmp, err)) continue;
        InstrumentSampleSlot* dst = nullptr;
        if (slots[i] < 0) dst = &set->chromatic;
        else if (slots[i] < 16) dst = &set->pads[slots[i]];
        else if (slots[i] < 48) {
            dst = &set->zones[slots[i]-16];
            set->zoneCount = std::max(set->zoneCount, int(slots[i]-15));
        }
        if (!dst) continue;
        dst->mapped = p[i].find("/kits/") != std::string::npos;
        if (map.size() >= (i+1)*7) {
            const auto* spec = map.data()+7*i;
            dst->low = spec[0]; dst->high = spec[1];
            dst->minVelocity = spec[2]; dst->maxVelocity = spec[3];
            dst->pan = std::clamp(spec[4]*0.001f,-1.f,1.f);
            dst->fadeFrames = spec[5]; dst->crossfade = spec[6];
        }
        dst->stereo = std::move(tmp.stereo);
        dst->frames = tmp.frames;
        dst->sampleRate = tmp.sampleRate;
        dst->rootNote = i < roots.size() ? roots[i] : 60;
        dst->fineTuneCents = i < ft.size() ? ft[i] : 0.0f;
        dst->gain = i < gn.size() ? gn[i] : 1.0f;
        dst->reverse = i < rv.size() && rv[i] != 0;
        dst->loop = i < lp.size() && lp[i] != 0;
        dst->gated = i < gt.size() && gt[i] != 0;
        dst->chokeGroup = i < ch.size() ? ch[i] : 0;
        ++*loadedCount;
    }
    return set;
}

}  // namespace

extern "C" {

// ---- Persistent recorder engine ----

JNIEXPORT jstring JNICALL Java_org_paw_app_Engine_openStreams(
        JNIEnv* env, jobject, jint inputDeviceId, jint outputDeviceId, jint sampleRate,
        jboolean builtinMic, jboolean preferMediaOutput) {
    return env->NewStringUTF(AudioEngine::instance()
                                     .openStreams(inputDeviceId, outputDeviceId, sampleRate,
                                                  builtinMic, preferMediaOutput)
                                     .c_str());
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_closeStreams(JNIEnv*, jobject) {
    AudioEngine::instance().closeStreams();
}

JNIEXPORT jint JNICALL Java_org_paw_app_Engine_routeLatencyFrames(JNIEnv*, jobject) {
    return AudioEngine::instance().routeLatencyFrames();
}

JNIEXPORT jfloatArray JNICALL Java_org_paw_app_Engine_routeDiagnostics(JNIEnv* env, jobject) {
    float buf[AudioEngine::kDiagSlots];
    AudioEngine::instance().routeDiagnostics(buf);
    jfloatArray out = env->NewFloatArray(AudioEngine::kDiagSlots);
    if (out) env->SetFloatArrayRegion(out, 0, AudioEngine::kDiagSlots, buf);
    return out;
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_setInputGain(JNIEnv*, jobject, jfloat gain) {
    AudioEngine::instance().setInputGain(gain);
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_setRecordMonitorBalance(
        JNIEnv*, jobject, jfloat backingDimGain, jfloat monitorBoostGain) {
    AudioEngine::instance().setRecordMonitorBalance(backingDimGain, monitorBoostGain);
}

// Song-scoped mutations all carry the caller's song generation: the engine
// drops (and counts) anything issued by a controller whose song has been
// closed. See AudioEngine.h.

JNIEXPORT void JNICALL Java_org_paw_app_Engine_openSong(JNIEnv*, jobject, jlong gen) {
    AudioEngine::instance().openSong(gen);
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_syncClips(
        JNIEnv* env, jobject, jlong gen, jint trackId, jobjectArray paths, jlongArray srcStarts,
        jlongArray lengths, jlongArray timelineStarts, jlongArray fadeIns, jlongArray fadeOuts, jlongArray gains) {
    AudioEngine::instance().syncTrackClips(
            gen, trackId,
            toClips(env, paths, srcStarts, lengths, timelineStarts, fadeIns, fadeOuts, gains));
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_setMetronome(
        JNIEnv*, jobject, jlong gen, jboolean enabled, jfloat bpm, jint beatsPerBar) {
    AudioEngine::instance().setMetronome(gen, enabled, bpm, beatsPerBar);
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_setLoop(
        JNIEnv*, jobject, jlong gen, jboolean enabled, jlong startFrame, jlong endFrame) {
    AudioEngine::instance().setLoop(gen, enabled, startFrame, endFrame);
}

// Reads every slice here, on the caller's thread, before the engine takes its
// lock. A slice that fails to load stays in the bank as silence so the
// indices the UI triggers by still line up. Returns how many loaded.
JNIEXPORT jint JNICALL Java_org_paw_app_Engine_setSamples(
        JNIEnv* env, jobject, jlong gen, jintArray trackIds, jobjectArray paths,
        jlongArray srcStarts, jlongArray lengths) {
    jint loaded = 0;
    AudioEngine::instance().setSamples(
            gen, loadBank(env, trackIds, paths, srcStarts, lengths, &loaded));
    return loaded;
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_setHits(JNIEnv* env, jobject, jlong gen,
                                                           jlongArray frames, jintArray samples,
                                                           jfloatArray velocities) {
    AudioEngine::instance().setHits(gen, toHits(env, frames, samples, velocities, 0));
}

// loopFrames 0 stops the preview.
JNIEXPORT void JNICALL Java_org_paw_app_Engine_setPreview(JNIEnv* env, jobject, jlong gen,
                                                              jlongArray frames, jintArray samples,
                                                              jfloatArray velocities,
                                                              jlong loopFrames) {
    AudioEngine::instance().setPreview(
            gen, loopFrames > 0 ? toHits(env, frames, samples, velocities, loopFrames) : nullptr);
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_triggerSample(JNIEnv*, jobject, jint index,
                                                                 jfloat velocity) {
    AudioEngine::instance().triggerSample(index, velocity);
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_removeTrack(JNIEnv*, jobject, jlong gen,
                                                               jint trackId) {
    AudioEngine::instance().removeTrack(gen, trackId);
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_setTrackParams(
        JNIEnv*, jobject, jlong gen, jint trackId, jfloat gain, jfloat pan, jint pocketSource, jint pocketDepth, jboolean mute,
        jboolean solo, jboolean armed, jint inputMode, jboolean monitor) {
    AudioEngine::instance().setTrackParams(gen, trackId, gain, pan, mute, solo, armed, inputMode,
                                           monitor, pocketSource, pocketDepth);
}

JNIEXPORT jint JNICALL Java_org_paw_app_Engine_transportPlayPause(JNIEnv*, jobject) {
    return AudioEngine::instance().transportPlayPause();
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_transportStopAll(JNIEnv*, jobject) {
    AudioEngine::instance().transportStopAll();
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_transportSeek(JNIEnv*, jobject, jlong frame) {
    AudioEngine::instance().seek(frame);
}

JNIEXPORT jlong JNICALL Java_org_paw_app_Engine_playheadFrame(JNIEnv*, jobject) {
    return AudioEngine::instance().playhead();
}

JNIEXPORT jint JNICALL Java_org_paw_app_Engine_toggleRecordSession(
        JNIEnv* env, jobject, jlong gen, jstring dir, jstring baseName,
        jlong countInFramesIfStopped) {
    return AudioEngine::instance().toggleRecordSession(gen, toStdString(env, dir),
                                                       toStdString(env, baseName),
                                                       countInFramesIfStopped);
}

JNIEXPORT jstring JNICALL Java_org_paw_app_Engine_lastRecordError(JNIEnv* env, jobject) {
    return env->NewStringUTF(AudioEngine::instance().lastRecordError().c_str());
}

JNIEXPORT jboolean JNICALL Java_org_paw_app_Engine_finishRecordAsync(
        JNIEnv*, jobject, jboolean keepRolling) {
    return AudioEngine::instance().finishRecordAsync(keepRolling) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_org_paw_app_Engine_finishRecordSync(
        JNIEnv*, jobject, jboolean keepRolling) {
    return AudioEngine::instance().finishRecordSync(keepRolling) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlongArray JNICALL Java_org_paw_app_Engine_recordResultLongs(JNIEnv* env, jobject) {
    const std::vector<int64_t> vals = AudioEngine::instance().recordResultLongs();
    jlongArray out = env->NewLongArray(static_cast<jsize>(vals.size()));
    env->SetLongArrayRegion(out, 0, static_cast<jsize>(vals.size()),
                            reinterpret_cast<const jlong*>(vals.data()));
    return out;
}

JNIEXPORT jobjectArray JNICALL Java_org_paw_app_Engine_recordResultPaths(JNIEnv* env, jobject) {
    const std::vector<std::string> paths = AudioEngine::instance().recordResultPaths();
    jclass stringClass = env->FindClass("java/lang/String");
    jobjectArray out =
            env->NewObjectArray(static_cast<jsize>(paths.size()), stringClass, nullptr);
    for (size_t i = 0; i < paths.size(); ++i) {
        jstring s = env->NewStringUTF(paths[i].c_str());
        env->SetObjectArrayElement(out, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return out;
}

// Binary state seam: the poll fills caller-allocated arrays, so a tick costs
// no allocation on either side and never touches the engine's control mutex.
JNIEXPORT void JNICALL Java_org_paw_app_Engine_engineState(JNIEnv* env, jobject,
                                                               jlongArray dst) {
    if (!dst || env->GetArrayLength(dst) < AudioEngine::kStateSlots) return;
    int64_t buf[AudioEngine::kStateSlots];
    AudioEngine::instance().stateSnapshot(buf);
    env->SetLongArrayRegion(dst, 0, AudioEngine::kStateSlots,
                            reinterpret_cast<const jlong*>(buf));
}

JNIEXPORT jint JNICALL Java_org_paw_app_Engine_engineMeters(JNIEnv* env, jobject,
                                                                jintArray ids,
                                                                jfloatArray peaks) {
    if (!ids || !peaks) return 0;
    constexpr int kSlots = AudioEngine::kMaxMeters + 1;  // + the master
    jsize cap = std::min(env->GetArrayLength(ids), env->GetArrayLength(peaks));
    if (cap > kSlots) cap = kSlots;
    int idBuf[kSlots];
    float peakBuf[kSlots];
    const int n = AudioEngine::instance().meterSnapshot(idBuf, peakBuf, cap);
    env->SetIntArrayRegion(ids, 0, n, reinterpret_cast<const jint*>(idBuf));
    env->SetFloatArrayRegion(peaks, 0, n, peakBuf);
    return n;
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_engineShutdown(JNIEnv*, jobject) {
    AudioEngine::instance().shutdown();
}

// ---- Peaks / file info ----

JNIEXPORT jbyteArray JNICALL Java_org_paw_app_Engine_computePeaks(
        JNIEnv* env, jobject, jstring path, jint bucketFrames) {
    const std::vector<int8_t> peaks = computePeaks(toStdString(env, path), bucketFrames);
    jbyteArray out = env->NewByteArray(static_cast<jsize>(peaks.size()));
    if (!peaks.empty()) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(peaks.size()),
                                reinterpret_cast<const jbyte*>(peaks.data()));
    }
    return out;
}

JNIEXPORT jlongArray JNICALL Java_org_paw_app_Engine_wavInfo(JNIEnv* env, jobject,
                                                                 jstring path) {
    const WavInfo info = wavInfo(toStdString(env, path));
    const jlong vals[3] = {info.frames, info.channels, info.sampleRate};
    jlongArray out = env->NewLongArray(3);
    env->SetLongArrayRegion(out, 0, 3, vals);
    return out;
}

// ---- Effects ----

JNIEXPORT jstring JNICALL Java_org_paw_app_Engine_scanEffects(JNIEnv* env, jobject,
                                                                  jstring dir) {
    EffectHost::instance().scan(toStdString(env, dir));
    return env->NewStringUTF(EffectHost::instance().catalogJson().c_str());
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_setChain(
        JNIEnv* env, jobject, jlong gen, jint trackId, jint sampleRate, jobjectArray effectIds,
        jobjectArray controlValues, jbooleanArray bypasses, jfloatArray mixes) {
    const std::vector<std::string> ids = toStringVector(env, effectIds);
    EffectChain* chain = nullptr;
    if (!ids.empty()) {
        chain = EffectHost::instance().buildChain(ids, toFloatArrays(env, controlValues),
                                                  toBoolVector(env, bypasses),
                                                  toFloatVector(env, mixes),
                                                  sampleRate, 8192 /* engine kMaxBurst */);
    }
    // Ownership goes to the engine either way; a stale generation deletes it.
    AudioEngine::instance().setTrackChain(gen, trackId, chain);
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_setEffectParam(
        JNIEnv*, jobject, jlong gen, jint trackId, jint unitIdx, jint controlIdx, jfloat value) {
    AudioEngine::instance().setChainControl(gen, trackId, unitIdx, controlIdx, value);
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_setEffectUnitState(
        JNIEnv*, jobject, jlong gen, jint trackId, jint unitIdx, jboolean bypass, jfloat mix) {
    AudioEngine::instance().setChainUnitState(gen, trackId, unitIdx, bypass, mix);
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_setTrackAutomation(
        JNIEnv* env, jobject, jlong gen, jint trackId, jintArray kinds, jintArray slots,
        jintArray ports, jintArray counts, jlongArray frames, jfloatArray values, jintArray curves, jdoubleArray phases) {
    const jsize nLanes = kinds ? env->GetArrayLength(kinds) : 0;
    if (nLanes <= 0) {
        AudioEngine::instance().setTrackAutomation(gen, trackId, nullptr);
        return;
    }
    std::vector<jint> k(nLanes), s(nLanes), p(nLanes), c(nLanes);
    env->GetIntArrayRegion(kinds, 0, nLanes, k.data());
    env->GetIntArrayRegion(slots, 0, nLanes, s.data());
    env->GetIntArrayRegion(ports, 0, nLanes, p.data());
    env->GetIntArrayRegion(counts, 0, nLanes, c.data());
    const std::vector<int64_t> fr = toLongVector(env, frames);
    const std::vector<float> va = toFloatVector(env, values);
    std::vector<jdouble> bounds(2*va.size());
    if (!bounds.empty()) env->GetDoubleArrayRegion(phases,0,bounds.size(),bounds.data());
    std::vector<jint> modes(va.size());
    if (!modes.empty()) env->GetIntArrayRegion(curves, 0, modes.size(), modes.data());
    auto* set = new AutoSet();
    set->lanes.reserve(nLanes);
    size_t off = 0;
    for (jsize i = 0; i < nLanes; ++i) {
        const size_t cnt = c[i] > 0 ? static_cast<size_t>(c[i]) : 0;
        if (off + cnt > fr.size() || off + cnt > va.size()) break;
        AutoLaneC lane;
        lane.kind = k[i];
        lane.slot = s[i];
        lane.port = p[i];
        lane.points.reserve(cnt);
        for (size_t j = 0; j < cnt; ++j) lane.points.push_back({fr[off + j], va[off + j], modes[off + j], bounds[2*(off+j)],bounds[2*(off+j)+1]});
        off += cnt;
        if (!lane.points.empty()) set->lanes.push_back(std::move(lane));
    }
    if (set->lanes.empty()) {
        delete set;
        set = nullptr;
    }
    AudioEngine::instance().setTrackAutomation(gen, trackId, set);
}

JNIEXPORT jboolean JNICALL Java_org_paw_app_Engine_beginAudition(
        JNIEnv* env, jobject, jlong gen, jstring a, jstring b, jfloat ga, jfloat gb, jint startSide, jlong frame) {
    auto pair = std::make_shared<Audition>();
    if (!pair->open(toStdString(env,a),toStdString(env,b),ga,gb,startSide,frame) || !pair->fill()) return false;
    return AudioEngine::instance().beginAudition(gen,std::move(pair));
}

JNIEXPORT jlong JNICALL Java_org_paw_app_Engine_controlAudition(JNIEnv*, jobject, jlong gen,jint side) {
    return AudioEngine::instance().controlAudition(gen,side);
}

// ---- Mixdown ----

JNIEXPORT void JNICALL Java_org_paw_app_Engine_mixdownBegin(JNIEnv*, jobject) {
    gMixTracks.clear();
    gMixMaster = MixdownTrack{};
    gMixBank = SampleBank{};
    gMixHits = HitList{};
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_mixdownSetSampler(
        JNIEnv* env, jobject, jintArray trackIds, jobjectArray paths, jlongArray srcStarts,
        jlongArray lengths, jlongArray hitFrames, jintArray hitSamples, jfloatArray hitVelocities) {
    jint loaded = 0;
    gMixBank = std::move(*loadBank(env, trackIds, paths, srcStarts, lengths, &loaded));
    gMixHits = std::move(*toHits(env, hitFrames, hitSamples, hitVelocities, 0));
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_mixdownAddTrack(
        JNIEnv* env, jobject, jint trackId, jboolean isMaster, jfloat gain, jfloat pan, jint pocketSource, jint pocketDepth, jboolean mute,
        jboolean solo, jobjectArray paths, jlongArray srcStarts, jlongArray lengths,
        jlongArray timelineStarts, jlongArray fadeIns, jlongArray fadeOuts, jlongArray gains,
        jobjectArray effectIds, jobjectArray controlValues,
        jbooleanArray effectBypasses, jfloatArray effectMixes) {
    MixdownTrack t;
    t.id = trackId;
    t.gain = gain;
    t.pan = pan;
    t.pocketSource = pocketSource;
    t.pocketDepth = pocketDepth;
    t.mute = mute;
    t.solo = solo;
    t.clips = toClips(env, paths, srcStarts, lengths, timelineStarts, fadeIns, fadeOuts, gains);
    t.effectIds = toStringVector(env, effectIds);
    t.effectValues = toFloatArrays(env, controlValues);
    t.effectBypasses = toBoolVector(env, effectBypasses);
    t.effectMixes = toFloatVector(env, effectMixes);
    if (isMaster) gMixMaster = std::move(t);
    else gMixTracks.push_back(std::move(t));
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_mixdownSetTrackAutomation(
        JNIEnv* env, jobject, jboolean isMaster, jintArray kinds, jintArray slots,
        jintArray ports, jintArray counts, jlongArray frames, jfloatArray values, jintArray curves, jdoubleArray phases) {
    MixdownTrack* target = isMaster ? &gMixMaster : (gMixTracks.empty() ? nullptr : &gMixTracks.back());
    if (!target) return;
    target->automation.lanes.clear();
    const jsize nLanes = kinds ? env->GetArrayLength(kinds) : 0;
    if (nLanes <= 0) return;
    std::vector<jint> k(nLanes), s(nLanes), p(nLanes), c(nLanes);
    env->GetIntArrayRegion(kinds, 0, nLanes, k.data());
    env->GetIntArrayRegion(slots, 0, nLanes, s.data());
    env->GetIntArrayRegion(ports, 0, nLanes, p.data());
    env->GetIntArrayRegion(counts, 0, nLanes, c.data());
    const std::vector<int64_t> fr = toLongVector(env, frames);
    const std::vector<float> va = toFloatVector(env, values);
    std::vector<jdouble> bounds(2*va.size());
    if (!bounds.empty()) env->GetDoubleArrayRegion(phases,0,bounds.size(),bounds.data());
    std::vector<jint> modes(va.size());
    if (!modes.empty()) env->GetIntArrayRegion(curves, 0, modes.size(), modes.data());
    size_t off = 0;
    for (jsize i = 0; i < nLanes; ++i) {
        const size_t cnt = c[i] > 0 ? static_cast<size_t>(c[i]) : 0;
        if (off + cnt > fr.size() || off + cnt > va.size()) break;
        AutoLaneC lane;
        lane.kind = k[i];
        lane.slot = s[i];
        lane.port = p[i];
        lane.points.reserve(cnt);
        for (size_t j = 0; j < cnt; ++j) lane.points.push_back({fr[off + j], va[off + j], modes[off + j], bounds[2*(off+j)],bounds[2*(off+j)+1]});
        off += cnt;
        if (!lane.points.empty()) target->automation.lanes.push_back(std::move(lane));
    }
}

JNIEXPORT jstring JNICALL Java_org_paw_app_Engine_mixdownRun(
        JNIEnv* env, jobject, jint sampleRate, jstring outPath, jint tailMs,
        jlong from, jlong until, jlongArray report) {
    RenderStats stats;
    const std::string err =
            renderMixdown(gMixTracks, gMixMaster, gMixBank, gMixHits, sampleRate,
                          toStdString(env, outPath), {tailMs, from, until}, &stats);
    const jlong data[] = {stats.overFrames, stats.firstOver, stats.limitReached ? 1 : 0};
    if (report && env->GetArrayLength(report) >= 3) env->SetLongArrayRegion(report, 0, 3, data);
    gMixTracks.clear();
    gMixBank = SampleBank{};
    gMixHits = HitList{};
    return env->NewStringUTF(err.c_str());
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_setTrackInstrument(
        JNIEnv* env, jobject, jlong gen, jint trackId, jboolean enabled, jboolean frozen,
        jfloatArray params, jint seed) {
    AudioEngine::instance().setTrackInstrument(
            gen, trackId, enabled != JNI_FALSE, frozen != JNI_FALSE,
            toInstParams(env, params, seed));
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_setTrackInstrumentParam(
        JNIEnv*, jobject, jlong gen, jint trackId, jint paramIdx, jfloat value) {
    AudioEngine::instance().setTrackInstrumentParam(gen, trackId, paramIdx, value);
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_setTrackMidiSequence(
        JNIEnv* env, jobject, jlong gen, jint trackId, jlongArray frames, jintArray types,
        jintArray channels, jintArray data1, jintArray data2, jfloatArray values, jlong endFrame) {
    AudioEngine::instance().setTrackMidiSequence(
            gen, trackId,
            toMidiSequence(env, trackId, frames, types, channels, data1, data2, values, endFrame));
}

JNIEXPORT jint JNICALL Java_org_paw_app_Engine_setTrackInstrumentSamples(
        JNIEnv* env, jobject, jlong gen, jint trackId, jintArray slotIndices, jobjectArray paths,
        jlongArray srcStarts, jlongArray lengths, jintArray rootNotes, jfloatArray fineTunes,
        jfloatArray gains, jbooleanArray reverses, jbooleanArray loops, jbooleanArray gateds,
        jintArray chokes, jintArray layout) {
    jint loaded = 0;
    AudioEngine::instance().setTrackInstrumentSamples(
            gen, trackId,
            loadInstrumentSamples(env, slotIndices, paths, srcStarts, lengths, rootNotes,
                                  fineTunes, gains, reverses, loops, gateds, chokes, layout, &loaded));
    return loaded;
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_pushMidiEvent(
        JNIEnv*, jobject, jint trackId, jint type, jint channel, jint data1, jint data2,
        jfloat value) {
    MidiEvent ev;
    ev.trackId = trackId;
    ev.type = static_cast<uint8_t>(type);
    ev.channel = static_cast<uint8_t>(channel & 0x0F);
    ev.data1 = static_cast<uint8_t>(data1 & 0x7F);
    ev.data2 = static_cast<uint8_t>(data2 & 0x7F);
    ev.value = value;
    AudioEngine::instance().pushMidiEvent(ev);
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_panicInstruments(JNIEnv*, jobject) {
    AudioEngine::instance().panicAllInstruments();
}

JNIEXPORT void JNICALL Java_org_paw_app_Engine_mixdownSetTrackInstrument(
        JNIEnv* env, jobject, jfloatArray params, jint seed, jfloat bpm, jboolean frozen,
        jlongArray frames, jintArray types, jintArray channels, jintArray data1, jintArray data2,
        jfloatArray values, jlong endFrame, jintArray slotIndices, jobjectArray paths,
        jlongArray srcStarts, jlongArray lengths, jintArray rootNotes, jfloatArray fineTunes,
        jfloatArray gains, jbooleanArray reverses, jbooleanArray loops, jbooleanArray gateds,
        jintArray chokes, jintArray layout) {
    if (gMixTracks.empty()) return;
    MixdownTrack& t = gMixTracks.back();
    t.isInstrument = true;
    t.instrumentFrozen = (frozen != JNI_FALSE);
    t.bpm = bpm;
    t.instParams = toInstParams(env, params, seed);
    auto seq = toMidiSequence(env, t.id, frames, types, channels, data1, data2, values, endFrame);
    t.midiSequence = std::move(*seq);
    jint loaded = 0;
    auto samples = loadInstrumentSamples(env, slotIndices, paths, srcStarts, lengths, rootNotes,
                                         fineTunes, gains, reverses, loops, gateds, chokes, layout, &loaded);
    t.instSamples = std::shared_ptr<InstrumentSampleSet>(std::move(samples));
}

JNIEXPORT jstring JNICALL Java_org_paw_app_Engine_loadGuitarBankBytes(
        JNIEnv* env, jobject, jbyteArray data) {
    if (!data) return env->NewStringUTF("Empty guitar bank byte array");
    const jsize n = env->GetArrayLength(data);
    if (n <= 0) return env->NewStringUTF("Empty guitar bank byte array");
    std::vector<uint8_t> buf(static_cast<size_t>(n));
    env->GetByteArrayRegion(data, 0, n, reinterpret_cast<jbyte*>(buf.data()));
    std::string err;
    if (GuitarBank::loadSharedFromMemory(buf.data(), buf.size(), err)) {
        return env->NewStringUTF("");
    }
    return env->NewStringUTF(err.c_str());
}

JNIEXPORT jstring JNICALL Java_org_paw_app_Engine_loadGuitarBankFile(
        JNIEnv* env, jobject, jstring path) {
    std::string err;
    if (GuitarBank::loadSharedFromFile(toStdString(env, path), err)) {
        return env->NewStringUTF("");
    }
    return env->NewStringUTF(err.c_str());
}

JNIEXPORT jstring JNICALL Java_org_paw_app_Engine_guitarBankStatus(
        JNIEnv* env, jobject) {
    return env->NewStringUTF(GuitarBank::sharedStatus().c_str());
}

}  // extern "C"

extern "C" JNIEXPORT jfloatArray JNICALL Java_org_paw_app_Engine_tuneTake(
        JNIEnv* env, jobject, jstring input, jstring output, jfloatArray settings, jfloat mix, jobject stop) {
    auto method=env->GetMethodID(env->GetObjectClass(stop),"getAsBoolean","()Z");
    if (!method) return nullptr;
    try {
        auto p = toFloatVector(env, settings);
        std::vector<float> data;
        size_t header = 0;
        if (p.size()>=9 && (p.size()-9)%5==0) header = 9;
        else if (p.size()>=8 && (p.size()-8)%5==0) header = 8;
        else if (p.size()>=7 && (p.size()-7)%5==0) header = 7;
        else return nullptr;
        const float formantShift = header>=8 ? p[7] : 0.f;
        const int engine = header>=9 ? std::clamp(int(std::lround(p[8])), 0, 2) : tune::kEngineLegacy;
        if (!tune::render(toStdString(env,input), toStdString(env,output),
                          p.data(), mix, data, [=]{return env->CallBooleanMethod(stop,method);},
                          (p.size()-header)/5, true, formantShift, header, engine)) return nullptr;
        auto a = env->NewFloatArray(data.size());
        if (a) env->SetFloatArrayRegion(a,0,data.size(),data.data());
        return a;
    } catch (...) { return nullptr; }
}

#include "effects/BuiltinEffects.h"
extern "C" JNIEXPORT jfloat JNICALL Java_org_paw_app_Engine_compression(
        JNIEnv*, jobject, jlong gen, jint trackId, jint index) {
    return AudioEngine::instance().compression(gen,trackId,index);
}

extern "C" JNIEXPORT void JNICALL Java_org_paw_app_Engine_setEffectLevelMatch(
        JNIEnv*, jobject, jlong gen, jint trackId, jint unitIdx, jboolean enabled) {
    AudioEngine::instance().setChainUnitLevelMatch(gen, trackId, unitIdx, enabled != JNI_FALSE);
}

extern "C" JNIEXPORT jfloat JNICALL Java_org_paw_app_Engine_effectLevelMatchDb(
        JNIEnv*, jobject, jlong gen, jint trackId, jint index) {
    return AudioEngine::instance().unitLevelMatchDb(gen, trackId, index);
}

extern "C" JNIEXPORT jfloatArray JNICALL Java_org_paw_app_Engine_eqResponse(
        JNIEnv* env, jobject, jfloatArray settings, jint rate) {
    float curve[181]={};
    auto v=toFloatVector(env,settings);
    if (v.size()==35 && rate>0) eqCurve(v.data(),rate,curve,181);
    auto result=env->NewFloatArray(181);
    if (result) env->SetFloatArrayRegion(result,0,181,curve);
    return result;
}

#include "OfflineProfile.h"
extern "C" JNIEXPORT jfloatArray JNICALL Java_org_paw_app_Engine_offlineProfile(
        JNIEnv* env,jobject,jstring path,jboolean voice,jobject stop) {
    auto method=env->GetMethodID(env->GetObjectClass(stop),"getAsBoolean","()Z");
    if(!method) return nullptr;
    try {
        std::vector<float> data;
        if(!profile::analyze(toStdString(env,path),voice,data,[=]{return env->CallBooleanMethod(stop,method);})) return nullptr;
        auto out=env->NewFloatArray(data.size());
        if(out) env->SetFloatArrayRegion(out,0,data.size(),data.data());
        return out;
    } catch(...) {return nullptr;}
}

#include "BeatAnalyzer.h"
extern "C" JNIEXPORT jfloatArray JNICALL Java_org_paw_app_Engine_analyzeBeat(
        JNIEnv* env, jobject, jstring path, jlong startFrame, jlong frameCount, jobject stop) {
    auto method = env->GetMethodID(env->GetObjectClass(stop), "getAsBoolean", "()Z");
    if (!method) return nullptr;
    try {
        std::array<float, beat::kResultFloats> res{};
        const bool ok = beat::analyze(
                toStdString(env, path),
                static_cast<int64_t>(startFrame),
                static_cast<int64_t>(frameCount),
                res,
                [=] { return env->CallBooleanMethod(stop, method) != JNI_FALSE; });
        if (!ok) return nullptr;
        auto out = env->NewFloatArray(beat::kResultFloats);
        if (out) env->SetFloatArrayRegion(out, 0, beat::kResultFloats, res.data());
        return out;
    } catch (...) {
        return nullptr;
    }
}
