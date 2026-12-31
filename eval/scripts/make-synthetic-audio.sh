#!/usr/bin/env bash
# Generate audio.ogg for each synthetic voice sample from speech.txt, using macOS `say`.
# Ogg/Opus mono 48 kHz, like WhatsApp voice notes. Audio is git-ignored; meta.json is the ground truth.
set -euo pipefail
cd "$(dirname "$0")/../synthetic"
for d in */; do
  d=${d%/}; [[ -f "$d/speech.txt" ]] || continue
  voice=$(python3 -c "import json;print(json.load(open('$d/meta.json'))['tts_voice'])")
  tmp=$(mktemp -t "$d").aiff
  say -v "$voice" -o "$tmp" -f "$d/speech.txt"
  ffmpeg -loglevel error -y -i "$tmp" -c:a libopus -b:a 24k -ac 1 -ar 48000 "$d/audio.ogg"
  rm -f "$tmp"; echo "$d/audio.ogg"
done
