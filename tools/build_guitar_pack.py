#!/usr/bin/env python3
"""
Reproducible NôS Studio 0.15.0 Sampled Electric Guitar & Cabinet IR Pack Builder.

Sources (all authorized, license-verified):
  1. Karoryfer Shinyguitar v1.002 (CC0 1.0 Universal)
     https://github.com/sfzinstruments/karoryfer.shinyguitar/releases/download/v1.002/Karoryfer.Shinyguitar.v1.002.zip
     Direct magnetic pickup recordings (Samples/electric/*) + string release noises.
  2. Karoryfer Black and Green Guitars v1.000 (CC0 1.0 Universal)
     https://github.com/sfzinstruments/karoryfer.black-and-green-guitars/releases/download/v1.000/Karoryfer_Black_And_Green_Guitars_1000.zip
     Two distinct hollowbody electric guitars: Green Gretsch Anniversary (Samples/green/*)
     and Black Hofner Club (Samples/black/*) with sustained, staccato/muted, and release takes.
  3. Darwin's Cat Guitar Cabinet IRs (CC BY 4.0 — Credit: IR: Darwin's Cat, darwinscat.com)
     - Orange PPC212V (darwinscat-orange-ppc212v-irs-028bd381.zip)
     - Rock Cabinet IR Pack v1.1 (darwinscat-guitar-cab-irs-rock-320a400c.zip)

Output binary format (NSGB v1, little-endian):
  Header (64 bytes):
    char     magic[4]      = "NSGB"
    uint32_t version       = 1
    uint32_t sampleRate    = 32000 (for guitar regions)
    uint32_t irSampleRate  = 48000 (for cabinet IRs)
    uint32_t regionCount
    uint32_t irCount
    uint32_t pcmSampleCount (total int16_t samples across all regions)
    uint32_t flags
    uint32_t crc32         (CRC32 over regions + irs + pcm payload)
    char     packName[28]
  RegionDesc[regionCount] (each 40 bytes):
    uint8_t  bankId        (0=Shinyguitar Pickup, 1=Green Gretsch, 2=Black Hofner)
    uint8_t  articulation  (0=Sustain, 1=Muted/Staccato, 2=ReleaseNoise)
    uint8_t  rootNote      (0..127)
    uint8_t  loKey
    uint8_t  hiKey
    uint8_t  loVel
    uint8_t  hiVel
    uint8_t  rrIndex       (0..3)
    uint32_t pcmOffset     (in int16_t samples)
    uint32_t pcmFrames
    uint32_t loopStart     (0 = no loop)
    uint32_t loopEnd       (0 = no loop)
    float    gainLinear    (normalized loudness balance)
    float    tuneCents
    uint32_t reserved[2]
  IrDesc[irCount] (each 44 bytes):
    uint32_t irId
    uint32_t tapCount      (1024)
    float    gainLinear
    char     name[32]
  float irTaps[irCount * 1024]
  int16_t pcmData[pcmSampleCount]
"""

import argparse
import hashlib
import io
import json
import math
import os
import re
import struct
import wave
import zipfile
import zlib
from pathlib import Path

TARGET_SR = 32000
IR_SR = 48000
IR_TAPS = 1024

NOTE_TO_MIDI = {
    "c": 0, "cs": 1, "db": 1, "d": 2, "ds": 3, "eb": 3,
    "e": 4, "f": 5, "fs": 6, "gb": 6, "g": 7, "gs": 8,
    "ab": 8, "a": 9, "as": 10, "bb": 10, "b": 11,
}


def decode_wav_mono_float(raw_bytes: bytes):
    with wave.open(io.BytesIO(raw_bytes)) as w:
        sr = w.getframerate()
        ch = w.getnchannels()
        sw = w.getsampwidth()
        n = w.getnframes()
        data = w.readframes(n)
    out = [0.0] * n
    if sw == 3:
        stride = 3 * ch
        for i in range(n):
            acc = 0.0
            base = i * stride
            for c in range(ch):
                o = base + c * 3
                b0, b1, b2 = data[o], data[o + 1], data[o + 2]
                v = b0 | (b1 << 8) | (b2 << 16)
                if v & 0x800000:
                    v -= 0x1000000
                acc += v / 8388608.0
            out[i] = acc / ch
    elif sw == 2:
        vals = struct.unpack(f"<{n * ch}h", data)
        if ch == 1:
            out = [v / 32768.0 for v in vals]
        else:
            for i in range(n):
                out[i] = sum(vals[i * ch:(i + 1) * ch]) / (ch * 32768.0)
    else:
        raise ValueError(f"Unsupported WAV sample width: {sw}")
    return out, sr


def resample_linear_aa(samples, src_sr, dst_sr):
    if src_sr == dst_sr:
        return samples
    # Simple 2-pole zero-phase-ish lowpass before downsampling to suppress aliasing above dst_sr*0.42
    x = list(samples)
    if dst_sr < src_sr:
        fc = dst_sr * 0.42
        rc = 1.0 / (2.0 * math.pi * fc)
        dt = 1.0 / src_sr
        a = dt / (rc + dt)
        # Forward + backward 1-pole = 2-pole zero-phase lowpass
        y = 0.0
        for i in range(len(x)):
            y += a * (x[i] - y)
            x[i] = y
        y = 0.0
        for i in range(len(x) - 1, -1, -1):
            y += a * (x[i] - y)
            x[i] = y
    ratio = src_sr / float(dst_sr)
    dst_len = int(len(x) / ratio)
    out = [0.0] * dst_len
    n_minus = len(x) - 1
    for i in range(dst_len):
        p = i * ratio
        idx = int(p)
        if idx >= n_minus:
            out[i] = x[n_minus]
        else:
            frac = p - idx
            out[i] = x[idx] + frac * (x[idx + 1] - x[idx])
    return out


def trim_and_prepare_sample(samples, sr, max_sec, is_sustain, root_note):
    # Remove DC offset
    if not samples:
        return [], 0, 0, 1.0
    mean = sum(samples) / len(samples)
    samples = [s - mean for s in samples]

    peak = max(abs(s) for s in samples)
    if peak < 1e-5:
        return [0.0] * 64, 0, 0, 1.0

    # Trim leading silence up to 2 ms before first sample exceeding 1.5% of peak
    thresh = peak * 0.015
    onset = 0
    for i, s in enumerate(samples):
        if abs(s) >= thresh:
            onset = i
            break
    lead_in = min(onset, int(sr * 0.002))
    start = max(0, onset - lead_in)
    max_frames = int(sr * max_sec)
    seg = samples[start:start + max_frames]

    # Tiny 1 ms fade-in if start > 0 so there is never a click
    fade_in = min(int(sr * 0.001), len(seg))
    for i in range(fade_in):
        seg[i] *= i / float(max(1, fade_in))

    # Normalize to -1.5 dBFS peak for optimal 16-bit SNR, return playback gain compensation
    # so soft velocity layers stay naturally quieter than loud velocity layers.
    seg_peak = max(abs(s) for s in seg)
    target_peak = 0.84
    norm_scale = target_peak / max(seg_peak, 1e-6)
    seg = [max(-0.999, min(0.999, s * norm_scale)) for s in seg]
    playback_gain = 1.0 / norm_scale

    # Gentle 40 ms end fadeout so unlooped tails never click
    fade_out = min(int(sr * 0.04), len(seg) // 4)
    for i in range(fade_out):
        seg[len(seg) - 1 - i] *= i / float(max(1, fade_out))

    loop_start = 0
    loop_end = 0
    if is_sustain and len(seg) >= int(sr * 1.6):
        # Find a clean pitch-period-aligned sustain loop in the smooth tail (between 0.95s and 2.15s)
        freq = 440.0 * (2.0 ** ((root_note - 69) / 12.0))
        period = sr / max(40.0, freq)
        # Search for rising zero-crossing near 1.05s
        target_start = int(sr * 1.05)
        ls = target_start
        for i in range(target_start, min(len(seg) - 2, target_start + int(period * 2))):
            if seg[i] <= 0.0 and seg[i + 1] > 0.0:
                ls = i
                break
        # Choose an integer number of periods (~0.75s loop) and refine via correlation
        approx_periods = max(16, int(round((sr * 0.72) / period)))
        le_guess = min(len(seg) - int(sr * 0.12), int(round(ls + approx_periods * period)))
        if le_guess > ls + int(sr * 0.25):
            # Refine loop end within +/- 1 period for minimum mismatch over 64 samples
            best_le = le_guess
            best_err = 1e9
            search_rad = max(8, int(period * 0.6))
            win = 64
            for cand in range(max(ls + win * 2, le_guess - search_rad),
                              min(len(seg) - win - 2, le_guess + search_rad)):
                if not (seg[cand] <= 0.0 and seg[cand + 1] > 0.0):
                    continue
                err = 0.0
                for k in range(win):
                    d = seg[ls + k] - seg[cand + k]
                    err += d * d
                if err < best_err:
                    best_err = err
                    best_le = cand
            loop_start = ls
            loop_end = best_le
            # Short 8 ms crossfade into loop_end so loop wrap is guaranteed click-free
            xf = min(int(sr * 0.008), (loop_end - loop_start) // 4)
            for k in range(xf):
                t = k / float(max(1, xf))
                dst_i = loop_end - xf + k
                src_i = loop_start - xf + k
                if src_i >= 0:
                    seg[dst_i] = seg[dst_i] * (1.0 - t) + seg[src_i] * t

    return seg, loop_start, loop_end, playback_gain


def parse_shinyguitar_sfz(z: zipfile.ZipFile):
    sfz = z.read("Shinyguitar/Programs/electric_one.sfz").decode("utf-8", errors="ignore")
    groups = sfz.split("<group>")[1:]
    parsed = []
    for g in groups:
        parts = g.split("<region>")
        hdr = parts[0]
        def get_int(txt, k, default):
            m = re.search(rf'\b{k}=(-?\d+)', txt)
            return int(m.group(1)) if m else default
        lokey = get_int(hdr, "lokey", 33)
        hikey = get_int(hdr, "hikey", 86)
        lovel = get_int(hdr, "lovel", 1)
        hivel = get_int(hdr, "hivel", 127)
        root = get_int(hdr, "pitch_keycenter", 60)
        regs = []
        for r in parts[1:]:
            m = re.search(r'sample=([^\r\n]+)', r)
            if m:
                rel = m.group(1).strip().replace("\\", "/")
                regs.append("Shinyguitar/Samples/" + rel)
        parsed.append({
            "lokey": lokey, "hikey": hikey,
            "lovel": lovel, "hivel": hivel,
            "root": root, "samples": regs,
        })
    # Also parse electric_release.sfz
    rsfz = z.read("Shinyguitar/Programs/electric_release.sfz").decode("utf-8", errors="ignore")
    rgroups = rsfz.split("<group>")[1:]
    rels = []
    for g in rgroups:
        parts = g.split("<region>")
        hdr = parts[0]
        def get_int(txt, k, default):
            m = re.search(rf'\b{k}=(-?\d+)', txt)
            return int(m.group(1)) if m else default
        lokey = get_int(hdr, "lokey", 33)
        hikey = get_int(hdr, "hikey", 86)
        root = get_int(hdr, "pitch_keycenter", 60)
        m = re.search(r'sample=([^\r\n]+)', parts[1]) if len(parts) > 1 else None
        if m:
            rel = m.group(1).strip().replace("\\", "/")
            rels.append({"lokey": lokey, "hikey": hikey, "root": root, "sample": "Shinyguitar/Samples/" + rel})
    return parsed, rels


def parse_black_green_sfz(z: zipfile.ZipFile, sfz_path: str):
    sfz = z.read(sfz_path).decode("utf-8", errors="ignore")
    # Group by (pitch_keycenter, hivel) -> list of unique sample paths
    by_key = {}
    for r in sfz.split("<region>")[1:]:
        sm = re.search(r'sample=([^\r\n]+)', r)
        km = re.search(r'pitch_keycenter=(\d+)', r)
        if not sm or not km:
            continue
        root = int(km.group(1))
        hm = re.search(r'hivel=(\d+)', r)
        hivel = int(hm.group(1)) if hm else 127
        rel = sm.group(1).strip().replace("\\", "/")
        # Relative to Programs/modules/maps_xxx/ -> ../Samples/... becomes Samples/...
        if rel.startswith("../"):
            rel = rel[3:]
        by_key.setdefault((root, hivel), [])
        if rel not in by_key[(root, hivel)]:
            by_key[(root, hivel)].append(rel)
    return by_key


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--assets-dir", default="/tmp/nos-assets")
    ap.add_argument("--out", default="app/src/main/assets/guitars/nos_guitars.nsgb")
    ap.add_argument("--manifest", default="app/src/main/assets/guitars/manifest.json")
    args = ap.parse_args()

    assets_dir = Path(args.assets_dir)
    shiny_zip = assets_dir / "Karoryfer.Shinyguitar.v1.002.zip"
    bg_zip = assets_dir / "Karoryfer_Black_And_Green_Guitars_1000.zip"
    orange_zip = assets_dir / "darwinscat-orange-ppc212v.zip"
    rock_zip = assets_dir / "darwinscat-rock-irs.zip"

    regions = []
    pcm_all = []
    manifest_sources = []

    def add_region(bank_id, artic, root, lo_key, hi_key, lo_vel, hi_vel, rr, samples, sr, max_sec, gain_boost=1.0):
        rs = resample_linear_aa(samples, sr, TARGET_SR)
        seg, ls, le, p_gain = trim_and_prepare_sample(rs, TARGET_SR, max_sec, artic == 0, root)
        offset = len(pcm_all)
        for s in seg:
            pcm_all.append(int(max(-32767, min(32767, round(s * 32767.0)))))
        regions.append({
            "bankId": bank_id,
            "articulation": artic,
            "rootNote": root,
            "loKey": lo_key,
            "hiKey": hi_key,
            "loVel": lo_vel,
            "hiVel": hi_vel,
            "rrIndex": rr,
            "pcmOffset": offset,
            "pcmFrames": len(seg),
            "loopStart": ls,
            "loopEnd": le,
            "gainLinear": float(p_gain * gain_boost),
            "tuneCents": 0.0,
        })

    # ---- BANK 0: Karoryfer Shinyguitar (Direct Magnetic Pickup) ----
    with zipfile.ZipFile(shiny_zip) as z:
        groups, rels = parse_shinyguitar_sfz(z)
        # Keep 2 velocity layers: vl2 (soft/mid 1..84) and vl4 (strong pick 85..127), 2 round-robins each
        # across all 16 roots covering MIDI 33..86!
        by_root = {}
        for g in groups:
            by_root.setdefault(g["root"], []).append(g)
        roots = sorted(by_root.keys())
        for idx, root in enumerate(roots):
            lo_k = 28 if idx == 0 else (roots[idx - 1] + root) // 2 + 1
            hi_k = 96 if idx == len(roots) - 1 else (root + roots[idx + 1]) // 2
            gs = sorted(by_root[root], key=lambda x: x["hivel"])
            # Pick vl2 (index 1 if available) and vl4 (last)
            soft_g = gs[1] if len(gs) >= 3 else gs[0]
            hard_g = gs[-1]
            for (g_sel, lo_v, hi_v, gboost) in [(soft_g, 1, 84, 1.35), (hard_g, 85, 127, 1.15)]:
                for rr in range(min(2, len(g_sel["samples"]))):
                    raw, sr = decode_wav_mono_float(z.read(g_sel["samples"][rr]))
                    add_region(0, 0, root, lo_k, hi_k, lo_v, hi_v, rr, raw, sr, 2.35, gain_boost=gboost)
        # Release noises (1 per root, short 0.22s)
        for r in rels:
            raw, sr = decode_wav_mono_float(z.read(r["sample"]))
            add_region(0, 2, r["root"], r["lokey"], r["hikey"], 1, 127, 0, raw, sr, 0.22, gain_boost=0.55)
        manifest_sources.append({
            "name": "Karoryfer Shinyguitar v1.002 (Direct Pickup)",
            "license": "CC0-1.0",
            "url": "https://github.com/sfzinstruments/karoryfer.shinyguitar/releases/download/v1.002/Karoryfer.Shinyguitar.v1.002.zip",
            "sha256": hashlib.sha256(shiny_zip.read_bytes()).hexdigest(),
        })

    # ---- BANK 1 (Green Gretsch) & BANK 2 (Black Hofner): Karoryfer Black & Green Guitars ----
    # Sampled every 3-4 semitones across MIDI 40..79 (12 roots), 2 RRs sustained + 1 RR staccato/muted + release noises
    bg_roots = [40, 43, 46, 49, 52, 55, 58, 61, 64, 67, 71, 75]
    with zipfile.ZipFile(bg_zip) as z:
        for bank_id, color in [(1, "green"), (2, "black")]:
            ord_map = parse_black_green_sfz(z, f"Programs/modules/maps_{color}/ord.sfz")
            stac_map = parse_black_green_sfz(z, f"Programs/modules/maps_{color}/stac.sfz")
            rel_sfz = f"Programs/modules/maps_{color}/rel.sfz"
            if rel_sfz not in z.namelist():
                rel_sfz = f"Programs/modules/maps_{color}/rel_tp.sfz"
            rel_map = parse_black_green_sfz(z, rel_sfz)
            for idx, root in enumerate(bg_roots):
                lo_k = 28 if idx == 0 else (bg_roots[idx - 1] + root) // 2 + 1
                hi_k = 96 if idx == len(bg_roots) - 1 else (root + bg_roots[idx + 1]) // 2
                # Sustained forte (hivel=127) with 2 round-robins
                ord_samples = ord_map.get((root, 127)) or next(
                    (v for (rk, _), v in ord_map.items() if rk == root), []
                )
                for rr in range(min(2, len(ord_samples))):
                    raw, sr = decode_wav_mono_float(z.read(ord_samples[rr]))
                    add_region(bank_id, 0, root, lo_k, hi_k, 1, 127, rr, raw, sr, 2.25, gain_boost=1.15)
                # Staccato / palm-muted (2 RRs, very compact 0.40s each!)
                stac_samples = stac_map.get((root, 127)) or next(
                    (v for (rk, _), v in stac_map.items() if rk == root), []
                )
                for rr in range(min(2, len(stac_samples))):
                    raw, sr = decode_wav_mono_float(z.read(stac_samples[rr]))
                    add_region(bank_id, 1, root, lo_k, hi_k, 1, 127, rr, raw, sr, 0.40, gain_boost=1.10)
                # Release noise (every 2nd root to keep compact)
                if idx % 2 == 0:
                    rel_lo = 28 if idx == 0 else (bg_roots[idx - 2] + root) // 2 + 1
                    rel_hi = 96 if idx >= len(bg_roots) - 2 else (root + bg_roots[idx + 2]) // 2
                    rel_samples = rel_map.get((root, 127)) or next(
                        (v for (rk, _), v in rel_map.items() if rk == root), []
                    )
                    if rel_samples:
                        raw, sr = decode_wav_mono_float(z.read(rel_samples[0]))
                        add_region(bank_id, 2, root, rel_lo, rel_hi, 1, 127, 0, raw, sr, 0.22, gain_boost=0.50)

        manifest_sources.append({
            "name": "Karoryfer Black and Green Guitars v1.000 (Green Gretsch & Black Hofner)",
            "license": "CC0-1.0",
            "url": "https://github.com/sfzinstruments/karoryfer.black-and-green-guitars/releases/download/v1.000/Karoryfer_Black_And_Green_Guitars_1000.zip",
            "sha256": hashlib.sha256(bg_zip.read_bytes()).hexdigest(),
        })

    # ---- CABINET IRs: Darwin's Cat (CC BY 4.0) ----
    ir_specs = [
        (0, "Orange PPC212V Dark Matter", orange_zip, "darwinscat-orange-ppc212v-irs/02-dark-matter.wav"),
        (1, "4x12 Grit (Rock)", rock_zip, "darwinscat-guitar-cab-irs-rock-v1.1/48k/rock-02-4x12-grit.wav"),
        (2, "2x12 Tower (Rock)", rock_zip, "darwinscat-guitar-cab-irs-rock-v1.1/48k/rock-09-2x12-tower.wav"),
        (3, "4x12 Shine (Rock)", rock_zip, "darwinscat-guitar-cab-irs-rock-v1.1/48k/rock-06-4x12-shine.wav"),
    ]
    ir_descs = []
    ir_taps_all = []
    for ir_id, name, zpath, member in ir_specs:
        with zipfile.ZipFile(zpath) as z:
            raw, sr = decode_wav_mono_float(z.read(member))
        if sr != IR_SR:
            raw = resample_linear_aa(raw, sr, IR_SR)
        # Keep first 1024 taps with gentle 64-tap cosine tail fadeout
        taps = raw[:IR_TAPS]
        if len(taps) < IR_TAPS:
            taps = taps + [0.0] * (IR_TAPS - len(taps))
        for k in range(64):
            w = 0.5 * (1.0 + math.cos(math.pi * k / 64.0))
            taps[IR_TAPS - 64 + k] *= w
        # Normalize IR to unit RMS energy (~unity loudness through broadband signal)
        rms = math.sqrt(sum(t * t for t in taps))
        scale = 1.0 / max(rms, 1e-6)
        taps = [t * scale for t in taps]
        ir_descs.append({"irId": ir_id, "tapCount": IR_TAPS, "gainLinear": 1.0, "name": name})
        ir_taps_all.extend(taps)

    manifest_sources.append({
        "name": "Darwin's Cat Orange PPC212V & Rock Guitar Cabinet IRs",
        "license": "CC-BY-4.0",
        "credit": "IR: Darwin's Cat, darwinscat.com",
        "urls": [
            "https://darwinscat.com/felitronics/ir/orange-ppc212v",
            "https://darwinscat.com/audio-tools/guitar-cab-builder",
        ],
        "sha256": {
            "orange_ppc212v": hashlib.sha256(orange_zip.read_bytes()).hexdigest(),
            "rock_v1.1": hashlib.sha256(rock_zip.read_bytes()).hexdigest(),
        },
    })

    # Pack binary payload
    payload = bytearray()
    for r in regions:
        payload += struct.pack(
            "<BBBBBBBBIIIIffII",
            r["bankId"], r["articulation"], r["rootNote"],
            r["loKey"], r["hiKey"], r["loVel"], r["hiVel"], r["rrIndex"],
            r["pcmOffset"], r["pcmFrames"], r["loopStart"], r["loopEnd"],
            r["gainLinear"], r["tuneCents"], 0, 0
        )
    for d in ir_descs:
        name_b = d["name"].encode("utf-8")[:31]
        name_b += b"\x00" * (32 - len(name_b))
        payload += struct.pack("<IIf32s", d["irId"], d["tapCount"], d["gainLinear"], name_b)
    payload += struct.pack(f"<{len(ir_taps_all)}f", *ir_taps_all)
    payload += struct.pack(f"<{len(pcm_all)}h", *pcm_all)

    crc = zlib.crc32(payload) & 0xFFFFFFFF
    pack_name = b"NoS Sampled Guitars v1"
    pack_name += b"\x00" * (28 - len(pack_name))
    header = struct.pack(
        "<4sIIIIIIII28s",
        b"NSGB", 1, TARGET_SR, IR_SR,
        len(regions), len(ir_descs), len(pcm_all), 0, crc, pack_name
    )
    assert len(header) == 64

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_bytes = header + bytes(payload)
    out_path.write_bytes(out_bytes)

    manifest = {
        "format": "NSGB",
        "version": 1,
        "file": out_path.name,
        "bytes": len(out_bytes),
        "sha256": hashlib.sha256(out_bytes).hexdigest(),
        "crc32": f"{crc:08x}",
        "sampleRate": TARGET_SR,
        "irSampleRate": IR_SR,
        "regionCount": len(regions),
        "banks": {
            "0": "Karoryfer Shinyguitar Pickup (Archtop Direct Magnetic Pickup)",
            "1": "Karoryfer Green Gretsch Anniversary (Hollowbody Electric, Sustain + Muted + Release)",
            "2": "Karoryfer Black Hofner Club (Hollowbody Electric, Sustain + Muted + Release)",
        },
        "cabinetIrs": [d["name"] for d in ir_descs],
        "sources": manifest_sources,
    }
    Path(args.manifest).write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"Built {out_path} ({len(out_bytes) / (1024 * 1024):.2f} MB), regions={len(regions)}, irs={len(ir_descs)}, sha256={manifest['sha256'][:16]}...")


if __name__ == "__main__":
    main()
