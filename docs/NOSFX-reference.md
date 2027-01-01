# NôS Studio FX Exchange Format (`NOSFX` v1)

- **Format marker:** `"NOSFX"`
- **Schema version:** `1`
- **App version:** `0.18.1`
- **Machine-validatable schema:** [`docs/NOSFX-schema-v1.json`](NOSFX-schema-v1.json)

## Rules & Validation
- Paste raw JSON or a single Markdown ```` ```json ```` fenced block.
- Limits: max `64 KB` payload, `1..32` effects, preset name max `80` chars.
- Strict validation: unknown effects/parameters, wrong JSON types, invalid enum values, non-finite numbers, and out-of-range numbers are **rejected** with explicit field-level errors (never silently clamped or substituted).
- Omitted parameters inside `params` initialize to the documented catalog defaults and are explicitly listed in the import preview.
- **Bypass & Wet/Dry:** `enabled` (`true`/`false`) maps to `!Effect.bypass`. `wet_pct` (`0..100`, default `100`) maps to host `Effect.mix = wet_pct / 100.0`. Effects with an internal mix parameter (`paw_delay`, `paw_reverb`, `paw_chorus`, `nos_doubler`, `nos_color`) expose that internal mix inside `params`; keep `wet_pct: 100` unless you also want separate host parallel blending.
- **Optional sections:** `vocal_tune` and `vocal_pocket` are optional. Omitting them leaves the target track's existing Vocal Tune and Vocal Pocket settings untouched. No recordings or file paths are ever exported or imported.

## Built-in Effects Catalog (24 Processors)

### `builtin:paw_eq3` — PAW 3-Band EQ (Equalization)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `low_db` | Low | number | `-24` .. `24` | `0` | dB |
| `mid_db` | Mid | number | `-24` .. `24` | `0` | dB |
| `mid_freq_hz` | Mid Freq | number | `125` .. `8000` | `1000` | Hz |
| `high_db` | High | number | `-24` .. `24` | `0` | dB |

### `builtin:paw_comp` — PAW Compressor (Dynamics)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).
- **Read-only telemetry (not writable in NOSFX):** gain_reduction_db (live meter).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `threshold_db` | Threshold | number | `-60` .. `0` | `-15` | dB |
| `ratio` | Ratio | number | `1` .. `16` | `4` | :1 |
| `attack_ms` | Attack | number | `1` .. `100` | `10` | ms |
| `release_ms` | Release | number | `10` .. `1000` | `100` | ms |
| `makeup_db` | Makeup | number | `0` .. `24` | `0` | dB |

### `builtin:paw_delay` — PAW Delay (Space)
- **Internal wet/dry parameter:** `mix_pct` (host `wet_pct` is separate; leave `wet_pct: 100` normally).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `time_ms` | Time | number | `20` .. `2000` | `200` | ms |
| `feedback_pct` | Feedback | number | `0` .. `95` | `23.75` | % |
| `mix_pct` | Mix | number | `0` .. `100` | `25` | % |

### `builtin:paw_reverb` — PAW Reverb (Space)
- **Internal wet/dry parameter:** `mix_pct` (host `wet_pct` is separate; leave `wet_pct: 100` normally).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `size_pct` | Size | number | `0` .. `100` | `50` | % |
| `damping_pct` | Damping | number | `0` .. `100` | `50` | % |
| `predelay_ms` | Pre-delay | number | `0` .. `200` | `0` | ms |
| `mix_pct` | Mix | number | `0` .. `100` | `25` | % |

### `builtin:paw_chorus` — PAW Chorus (Modulation)
- **Internal wet/dry parameter:** `mix_pct` (host `wet_pct` is separate; leave `wet_pct: 100` normally).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `rate_hz` | Rate | number | `0.05` .. `10` | `0.7071` | Hz |
| `depth_pct` | Depth | number | `0` .. `100` | `50` | % |
| `mix_pct` | Mix | number | `0` .. `100` | `25` | % |

### `builtin:paw_gate` — PAW Noise Gate (Dynamics)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `threshold_db` | Threshold | number | `-80` .. `0` | `-60` | dB |
| `attack_ms` | Attack | number | `0.1` .. `100` | `0.5623` | ms |
| `hold_ms` | Hold | number | `0` .. `500` | `125` | ms |
| `release_ms` | Release | number | `10` .. `1000` | `100` | ms |

### `builtin:paw_limiter` — PAW Limiter (Dynamics)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `threshold_db` | Threshold | number | `-24` .. `0` | `0` | dB |
| `ceiling_db` | Ceiling | number | `-24` .. `0` | `0` | dB |
| `release_ms` | Release | number | `1` .. `1000` | `31.62` | ms |

### `builtin:paw_filter` — PAW Filter (Equalization)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `mode` | Mode | string | `LowPass` / `HighPass` | `LowPass` | — |
| `cutoff_hz` | Cutoff | number | `20` .. `20000` | `20000` | Hz |
| `resonance_q` | Resonance (Q) | number | `0.707` .. `16` | `0.707` | Q |

### `builtin:nos_eq7` — Parametric EQ (7-Band) (Equalization)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `b1_enabled` | Band 1 Enabled | boolean | `true` / `false` | `true` | — |
| `b1_type` | Band 1 Type | string | `Bell` / `LowShelf` / `HighShelf` / `HighPass` / `LowPass` | `Bell` | — |
| `b1_freq_hz` | Band 1 Frequency | number | `20` .. `20000` | `60` | Hz |
| `b1_gain_db` | Band 1 Gain | number | `-18` .. `18` | `0` | dB |
| `b1_q` | Band 1 Q | number | `0.3` .. `10` | `1` | Q |
| `b2_enabled` | Band 2 Enabled | boolean | `true` / `false` | `true` | — |
| `b2_type` | Band 2 Type | string | `Bell` / `LowShelf` / `HighShelf` / `HighPass` / `LowPass` | `Bell` | — |
| `b2_freq_hz` | Band 2 Frequency | number | `20` .. `20000` | `150` | Hz |
| `b2_gain_db` | Band 2 Gain | number | `-18` .. `18` | `0` | dB |
| `b2_q` | Band 2 Q | number | `0.3` .. `10` | `1` | Q |
| `b3_enabled` | Band 3 Enabled | boolean | `true` / `false` | `true` | — |
| `b3_type` | Band 3 Type | string | `Bell` / `LowShelf` / `HighShelf` / `HighPass` / `LowPass` | `Bell` | — |
| `b3_freq_hz` | Band 3 Frequency | number | `20` .. `20000` | `400` | Hz |
| `b3_gain_db` | Band 3 Gain | number | `-18` .. `18` | `0` | dB |
| `b3_q` | Band 3 Q | number | `0.3` .. `10` | `1` | Q |
| `b4_enabled` | Band 4 Enabled | boolean | `true` / `false` | `true` | — |
| `b4_type` | Band 4 Type | string | `Bell` / `LowShelf` / `HighShelf` / `HighPass` / `LowPass` | `Bell` | — |
| `b4_freq_hz` | Band 4 Frequency | number | `20` .. `20000` | `1000` | Hz |
| `b4_gain_db` | Band 4 Gain | number | `-18` .. `18` | `0` | dB |
| `b4_q` | Band 4 Q | number | `0.3` .. `10` | `1` | Q |
| `b5_enabled` | Band 5 Enabled | boolean | `true` / `false` | `true` | — |
| `b5_type` | Band 5 Type | string | `Bell` / `LowShelf` / `HighShelf` / `HighPass` / `LowPass` | `Bell` | — |
| `b5_freq_hz` | Band 5 Frequency | number | `20` .. `20000` | `2500` | Hz |
| `b5_gain_db` | Band 5 Gain | number | `-18` .. `18` | `0` | dB |
| `b5_q` | Band 5 Q | number | `0.3` .. `10` | `1` | Q |
| `b6_enabled` | Band 6 Enabled | boolean | `true` / `false` | `true` | — |
| `b6_type` | Band 6 Type | string | `Bell` / `LowShelf` / `HighShelf` / `HighPass` / `LowPass` | `Bell` | — |
| `b6_freq_hz` | Band 6 Frequency | number | `20` .. `20000` | `6000` | Hz |
| `b6_gain_db` | Band 6 Gain | number | `-18` .. `18` | `0` | dB |
| `b6_q` | Band 6 Q | number | `0.3` .. `10` | `1` | Q |
| `b7_enabled` | Band 7 Enabled | boolean | `true` / `false` | `true` | — |
| `b7_type` | Band 7 Type | string | `Bell` / `LowShelf` / `HighShelf` / `HighPass` / `LowPass` | `Bell` | — |
| `b7_freq_hz` | Band 7 Frequency | number | `20` .. `20000` | `12000` | Hz |
| `b7_gain_db` | Band 7 Gain | number | `-18` .. `18` | `0` | dB |
| `b7_q` | Band 7 Q | number | `0.3` .. `10` | `1` | Q |

### `builtin:nos_ess` — De-esser (Dynamics)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).
- **Read-only telemetry (not writable in NOSFX):** gain_reduction_db (live meter).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `freq_hz` | Frequency | number | `2500` .. `11500` | `7000` | Hz |
| `threshold_db` | Threshold | number | `-54` .. `-6` | `-30` | dB |
| `range_db` | Range | number | `0` .. `18` | `9` | dB |
| `bandwidth_q` | Bandwidth (Q) | number | `0.7` .. `6` | `2.049` | Q |
| `attack_ms` | Attack | number | `0.2` .. `15` | `1.732` | ms |
| `release_ms` | Release | number | `10` .. `250` | `50` | ms |
| `listen` | Listen Sibilance | boolean | `true` / `false` | `false` | — |

### `builtin:nos_sat` — Saturation (Distortion)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `drive_db` | Drive | number | `0` .. `24` | `6` | dB |
| `output_db` | Output | number | `-24` .. `0` | `-6` | dB |

### `builtin:nos_dyneq` — Dynamic EQ (Equalization)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `freq_hz` | Frequency | number | `20` .. `20000` | `3557` | Hz |
| `q` | Q | number | `0.4` .. `12` | `2.191` | Q |
| `max_gain_db` | Max Gain | number | `-18` .. `12` | `0` | dB |
| `threshold_db` | Threshold | number | `-60` .. `0` | `-30` | dB |
| `attack_ms` | Attack | number | `0.5` .. `100` | `7.071` | ms |
| `release_ms` | Release | number | `10` .. `500` | `70.71` | ms |
| `response_pct` | Response | number | `0` .. `100` | `50` | % |
| `output_db` | Output | number | `-12` .. `12` | `0` | dB |

### `builtin:nos_soothe` — Resonance Suppressor (Equalization)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `intensity_pct` | Intensity | number | `0` .. `100` | `25` | % |
| `min_freq_hz` | Min Freq | number | `80` .. `4000` | `212.7` | Hz |
| `max_freq_hz` | Max Freq | number | `1500` .. `16000` | `8853` | Hz |
| `sensitivity_pct` | Sensitivity | number | `0` .. `100` | `50` | % |
| `selectivity_pct` | Selectivity | number | `0` .. `100` | `50` | % |
| `attack_ms` | Attack | number | `1` .. `80` | `8.944` | ms |
| `release_ms` | Release | number | `15` .. `400` | `77.46` | ms |
| `max_cut_db` | Max Cut | number | `0` .. `18` | `9` | dB |

### `builtin:nos_air` — Harmonic Exciter (Distortion)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `mid_air_pct` | Mid Air | number | `0` .. `100` | `25` | % |
| `high_air_pct` | High Air | number | `0` .. `100` | `25` | % |
| `harmonic_drive_pct` | Harmonic Drive | number | `0` .. `100` | `50` | % |
| `de_harsh_pct` | De-Harsh | number | `0` .. `100` | `50` | % |
| `output_db` | Output | number | `-12` .. `12` | `0` | dB |

### `builtin:nos_doubler` — Vocal Doubler (Modulation)
- **Internal wet/dry parameter:** `double_level_pct` (host `wet_pct` is separate; leave `wet_pct: 100` normally).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `delay_ms` | Delay | number | `5` .. `35` | `20` | ms |
| `detune_ct` | Detune | number | `0` .. `24` | `6` | cents |
| `modulation_pct` | Modulation | number | `0` .. `100` | `25` | % |
| `width_pct` | Width | number | `0` .. `100` | `75` | % |
| `tone_hz` | Tone | number | `2000` .. `16000` | `5657` | Hz |
| `double_level_pct` | Double Level | number | `0` .. `100` | `25` | % |

### `builtin:nos_formant` — Formant Shifter (Pitch)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `shift_st` | Formant Shift | number | `-6` .. `6` | `0` | semitones |
| `character_pct` | Character | number | `0` .. `100` | `50` | % |
| `warmth_db` | Warmth | number | `-6` .. `6` | `0` | dB |
| `output_db` | Output | number | `-12` .. `12` | `0` | dB |

### `builtin:nos_mbcomp` — Multiband Dynamics (Dynamics)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `low_xover_hz` | Low Crossover | number | `80` .. `600` | `219.1` | Hz |
| `high_xover_hz` | High Crossover | number | `1200` .. `8000` | `3098` | Hz |
| `low_thresh_db` | Low Threshold | number | `-48` .. `0` | `-12` | dB |
| `low_ratio` | Low Ratio | number | `1` .. `10` | `1.778` | :1 |
| `low_gain_db` | Low Gain | number | `-12` .. `12` | `0` | dB |
| `mid_thresh_db` | Mid Threshold | number | `-48` .. `0` | `-12` | dB |
| `mid_ratio` | Mid Ratio | number | `1` .. `10` | `1.778` | :1 |
| `mid_gain_db` | Mid Gain | number | `-12` .. `12` | `0` | dB |
| `high_thresh_db` | High Threshold | number | `-48` .. `0` | `-12` | dB |
| `high_ratio` | High Ratio | number | `1` .. `10` | `1.778` | :1 |
| `high_gain_db` | High Gain | number | `-12` .. `12` | `0` | dB |
| `output_db` | Output | number | `-12` .. `12` | `0` | dB |

### `builtin:aw_drive` — Airwindows Drive (Distortion)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `drive_pct` | Drive | number | `0` .. `100` | `25` | % |
| `highpass_pct` | Highpass | number | `0` .. `100` | `25` | % |
| `output_pct` | Output | number | `0` .. `100` | `75` | % |

### `builtin:aw_density3` — Airwindows Density3 (Distortion)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `density` | Density | number | `-1` .. `4` | `1` | — |
| `highpass_pct` | Highpass | number | `0` .. `100` | `0` | % |
| `output_pct` | Output | number | `0` .. `100` | `75` | % |

### `builtin:aw_galactic` — Airwindows Galactic (Space)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `replace_pct` | Replace | number | `0` .. `100` | `75` | % |
| `brightness_pct` | Brightness | number | `0` .. `100` | `50` | % |
| `detune_pct` | Detune | number | `0` .. `100` | `25` | % |
| `bigness_pct` | Bigness | number | `0` .. `100` | `50` | % |
| `output_db` | Output | number | `-24` .. `6` | `0` | dB |

### `builtin:aw_galactic_vibe` — Airwindows GalacticVibe (Modulation)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `drift_pct` | Drift | number | `0` .. `100` | `25` | % |
| `output_db` | Output | number | `-12` .. `6` | `0` | dB |

### `builtin:dsp_chorus` — DaisySP Chorus (Modulation)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `lfo_rate_hz` | LFO Rate | number | `0.1` .. `10` | `0.3162` | Hz |
| `lfo_depth_pct` | LFO Depth | number | `0` .. `100` | `50` | % |
| `delay_ms` | Delay | number | `0.5` .. `32` | `4` | ms |
| `feedback_pct` | Feedback | number | `0` .. `85` | `21.25` | % |
| `stereo_width_pct` | Stereo Width | number | `0` .. `100` | `75` | % |
| `output_db` | Output | number | `-12` .. `6` | `0` | dB |

### `builtin:dsp_decimator` — DaisySP Decimator (Distortion)
- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `downsample_pct` | Downsample | number | `0` .. `100` | `25` | % |
| `bitcrush_pct` | Bitcrush | number | `0` .. `95` | `23.75` | % |
| `smooth_crush` | Smooth Crush | boolean | `true` / `false` | `true` | — |
| `output_db` | Output | number | `-24` .. `6` | `0` | dB |

### `builtin:nos_color` — Vocal Color (Distortion)
- **Internal wet/dry parameter:** `mix_pct` (host `wet_pct` is separate; leave `wet_pct: 100` normally).

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `mode` | Mode | string | `Tape` / `Tube` / `Drive` / `Amp` / `Lo-Fi` | `Tape` | — |
| `drive_pct` | Drive | number | `0` .. `100` | `25` | % |
| `tone_pct` | Tone | number | `-100` .. `100` | `0` | % |
| `low_cut_hz` | Low Cut | number | `20` .. `1000` | `141.4` | Hz |
| `high_cut_hz` | High Cut | number | `1500` .. `18000` | `9671` | Hz |
| `mix_pct` | Mix | number | `0` .. `100` | `50` | % |
| `output_db` | Output | number | `-18` .. `12` | `0` | dB |
| `auto_level` | Auto Level | boolean | `true` / `false` | `true` | — |
| `band_split` | Band Split | boolean | `true` / `false` | `true` | — |

## Optional `vocal_tune` Section
Engine conversions: `key` maps `C=0..B=11`, `scale` maps `Chromatic=0, Major=1, NaturalMinor=2`, `engine` maps `Legacy=0, StudioPSOLA=1, StudioStretch=2`, `preserve_formants` maps `false=0, true=1`.

| Parameter ID | Label | Type | Range / Values | Default | Unit |
|---|---|---|---|---|---|
| `key` | Key | string | `C` / `C#` / `D` / `D#` / `E` / `F` / `F#` / `G` / `G#` / `A` / `A#` / `B` | `C` | — |
| `scale` | Scale | string | `Chromatic` / `Major` / `NaturalMinor` | `Chromatic` | — |
| `strength_pct` | Strength | number | `0` .. `100` | `85` | % |
| `retune_ms` | Retune Speed | number | `0` .. `400` | `45` | ms |
| `humanize_pct` | Humanize | number | `0` .. `100` | `45` | % |
| `tolerance_ct` | Tolerance | number | `0` .. `50` | `8` | cents |
| `preserve_formants` | Preserve Formants | boolean | `true` / `false` | `true` | — |
| `formant_shift_st` | Formant Shift | number | `-6` .. `6` | `0` | semitones |
| `engine` | Engine | string | `Legacy` / `StudioPSOLA` / `StudioStretch` | `StudioPSOLA` | — |

## Optional `vocal_pocket` Section
- `enabled` (`boolean`): enables/disables Vocal Pocket on the target track.
- `mode` (`"Presence"` | `"Broadband"`): maps to positive (`+depth_db`) vs negative (`-depth_db`) engine pocket depth.
- `depth_db` (`integer`, `1..6`): ducking depth in dB.
- `source_track_name` (`string`, optional): exact name of the key/sidechain track in the open project. Never guessed if missing or ambiguous.

## Tested Example 1 — Single Effect
```json
{
  "format": "NOSFX",
  "version": 1,
  "name": "Warm Tube Color",
  "effects": [
    {
      "id": "builtin:nos_color",
      "enabled": true,
      "wet_pct": 100,
      "params": {
        "mode": "Tube",
        "drive_pct": 42,
        "tone_pct": -12,
        "low_cut_hz": 160,
        "high_cut_hz": 7200,
        "mix_pct": 45,
        "output_db": 0,
        "auto_level": true,
        "band_split": true
      }
    }
  ]
}
```

## Tested Example 2 — Complete Vocal Chain
```json
{
  "format": "NOSFX",
  "version": 1,
  "name": "Dark Shoegaze Vocal",
  "vocal_tune": {
    "enabled": true,
    "wet_pct": 100,
    "follow_project_key": true,
    "params": {
      "key": "A",
      "scale": "NaturalMinor",
      "strength_pct": 80,
      "retune_ms": 55,
      "humanize_pct": 55,
      "tolerance_ct": 10,
      "preserve_formants": true,
      "formant_shift_st": 0,
      "engine": "StudioPSOLA"
    }
  },
  "effects": [
    {
      "id": "builtin:nos_eq7",
      "enabled": true,
      "params": {
        "b1_enabled": true,
        "b1_type": "HighPass",
        "b1_freq_hz": 100,
        "b2_enabled": true,
        "b2_type": "Bell",
        "b2_freq_hz": 280,
        "b2_gain_db": -2.5,
        "b2_q": 1.4,
        "b5_enabled": true,
        "b5_type": "Bell",
        "b5_freq_hz": 2600,
        "b5_gain_db": 2.0,
        "b5_q": 1.1
      }
    },
    {
      "id": "builtin:nos_ess",
      "enabled": true,
      "params": {
        "freq_hz": 6800,
        "threshold_db": -30,
        "range_db": 9,
        "bandwidth_q": 2.1,
        "attack_ms": 1.5,
        "release_ms": 50,
        "listen": false
      }
    },
    {
      "id": "builtin:paw_comp",
      "enabled": true,
      "params": {
        "threshold_db": -22,
        "ratio": 4,
        "attack_ms": 10,
        "release_ms": 95,
        "makeup_db": 3.5
      }
    },
    {
      "id": "builtin:nos_color",
      "enabled": true,
      "params": {
        "mode": "Tape",
        "drive_pct": 48,
        "tone_pct": -15,
        "low_cut_hz": 180,
        "high_cut_hz": 7000,
        "mix_pct": 50,
        "output_db": 0,
        "auto_level": true,
        "band_split": true
      }
    },
    {
      "id": "builtin:aw_galactic",
      "enabled": true,
      "wet_pct": 30,
      "params": {
        "replace_pct": 78,
        "brightness_pct": 38,
        "detune_pct": 30,
        "bigness_pct": 60,
        "output_db": -1.5
      }
    }
  ]
}
```
