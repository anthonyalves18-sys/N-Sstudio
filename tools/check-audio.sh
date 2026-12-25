#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
cpp=app/src/main/cpp
out=$(mktemp -d)
trap 'rm -f "$out"/{effects,engine,sampler,tune,profile,beat,synth}; rmdir "$out"' EXIT
build() {
    name=$1
    shift
    "${CXX:-g++}" -O2 -std=c++17 -Wall -Wextra -I"$cpp" -I"$cpp/vendor/daisysp" -I"$cpp/vendor/daisysp/Utility" "tools/${name}_sanity.cpp" "$@" -ldl -o "$out/$name"
    "$out/$name"
}
daisysp=("$cpp"/vendor/daisysp/Effects/chorus.cpp "$cpp"/vendor/daisysp/Effects/decimator.cpp)
build effects "$cpp"/effects/BuiltinEffects.cpp "${daisysp[@]}"
build engine "$cpp"/{WavFile,Timeline,Peaks,EffectHost,Mixdown,Sampler,ShoegazeSynth}.cpp "$cpp"/effects/BuiltinEffects.cpp "${daisysp[@]}"
build sampler "$cpp"/{WavFile,Sampler}.cpp
build synth "$cpp"/{WavFile,Timeline,EffectHost,Mixdown,Sampler,ShoegazeSynth}.cpp "$cpp"/effects/BuiltinEffects.cpp "${daisysp[@]}"
build tune "$cpp"/WavFile.cpp
build profile "$cpp"/WavFile.cpp
build beat "$cpp"/WavFile.cpp
