#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
cpp=app/src/main/cpp
out=$(mktemp -d)
trap 'rm -f "$out"/{effects,engine,sampler,tune,profile}; rmdir "$out"' EXIT
build() {
    name=$1
    shift
    "${CXX:-g++}" -O2 -std=c++17 -Wall -Wextra -I"$cpp" "tools/${name}_sanity.cpp" "$@" -ldl -o "$out/$name"
    "$out/$name"
}
build effects "$cpp"/effects/BuiltinEffects.cpp
build engine "$cpp"/{WavFile,Timeline,Peaks,EffectHost,Mixdown,Sampler}.cpp "$cpp"/effects/BuiltinEffects.cpp
build sampler "$cpp"/{WavFile,Sampler}.cpp
build tune "$cpp"/WavFile.cpp
build profile "$cpp"/WavFile.cpp
