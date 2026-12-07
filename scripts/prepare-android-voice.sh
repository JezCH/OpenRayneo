#!/bin/sh
# Copyright 2026 Tobi1chi
# SPDX-License-Identifier: Apache-2.0
set -eu
repo_dir=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
voice_assets="$repo_dir/android/app/src/main/assets/voice-models"
voice_libs="$repo_dir/android/app/libs"
mkdir -p "$voice_assets" "$voice_libs"
fetch() {
    if [ ! -s "$2" ]; then
        # GitHub release redirects can expire in intermediary caches (HTTP 618).
        # Retry the same release asset with a fresh request, never promote a
        # partial file, and leave the existing build validation in place.
        attempt=1
        while :; do
            url="$1"
            if [ "$attempt" -gt 1 ]; then
                url="$1?openrayneo_retry=$(date +%s)-$$-$attempt"
            fi
            printf 'Fetching %s (attempt %s/3)\n' "$(basename "$2")" "$attempt" >&2
            rm -f "$2.part"
            if curl -fL --silent --show-error --connect-timeout 30 --max-time 300 "$url" -o "$2.part" && [ -s "$2.part" ]; then
                mv "$2.part" "$2"
                break
            fi
            rm -f "$2.part"
            if [ "$attempt" -ge 3 ]; then
                printf 'Failed to fetch %s from its pinned release URL\n' "$(basename "$2")" >&2
                return 1
            fi
            sleep "$attempt"
            attempt=$((attempt + 1))
        done
    fi
}
# Only independent files are fetched concurrently; wait for both even on error.
# Preserve pinned URLs, retry limits and atomic promotion of complete downloads.
wait_pair() {
    status=0
    wait "$1" || status=1
    wait "$2" || status=1
    return "$status"
}
prepare_aar() {
    if [ "${OPENRAYNEO_VOICE_MODELS_ONLY:-0}" != 1 ]; then
        fetch https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.1/sherpa-onnx-2.0.1.aar "$voice_libs/sherpa-onnx-2.0.1.aar"
    fi
}
prepare_segmentation() {
    if [ ! -s "$voice_assets/segmentation.int8.onnx" ]; then
        voice_cache="$repo_dir/.build/android-voice-models"
        mkdir -p "$voice_cache"
        fetch https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2 "$voice_cache/segmentation.tar.bz2"
        tar -xOf "$voice_cache/segmentation.tar.bz2" sherpa-onnx-pyannote-segmentation-3-0/model.int8.onnx > "$voice_assets/segmentation.int8.onnx.part"
        mv "$voice_assets/segmentation.int8.onnx.part" "$voice_assets/segmentation.int8.onnx"
    fi
}
prepare_aar &
first=$!
prepare_segmentation &
second=$!
wait_pair "$first" "$second"
fetch https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx "$voice_assets/campplus-zh-16k.onnx" &
first=$!
fetch https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx "$voice_assets/silero-vad.onnx" &
second=$!
wait_pair "$first" "$second"
fetch https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/gtcrn_simple.onnx "$voice_assets/gtcrn-simple.onnx"
