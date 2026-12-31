#!/usr/bin/env bash
# Generate audio.ogg for each synthetic voice sample from speech.txt, using macOS `say`.
# Ogg/Opus mono 48 kHz, like WhatsApp voice notes. Audio is git-ignored; meta.json is the ground truth.
set -euo pipefail
cd "$(dirname "$0")/../synthetic"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
for d in */; do
  d=${d%/}; [[ -f "$d/speech.txt" ]] || continue
  voice=$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["tts_voice"])' "$d/meta.json")
  say -v "$voice" -o "$tmp/$d.aiff" -f "$d/speech.txt"
  ffmpeg -loglevel error -y -i "$tmp/$d.aiff" -c:a libopus -b:a 24k -ac 1 -ar 48000 "$d/audio.ogg"
  echo "$d/audio.ogg"
done
