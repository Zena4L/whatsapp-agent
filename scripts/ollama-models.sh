#!/usr/bin/env bash
# Create the 8k-context model aliases (idempotent) and warm them up.
# Load order matters: qwen3 first, then gemma4, or Ollama may evict one (see docs/SETUP.md).
set -euo pipefail
cd "$(dirname "$0")/.."
OLLAMA="${OLLAMA_BASE_URL:-http://localhost:11434}"

create() { ollama create "$1" -f "ollama/$1.Modelfile" >/dev/null && echo "alias ready: $1"; }
warm()   {
  curl -sSf "$OLLAMA/api/chat" -o /dev/null \
    -d "{\"model\":\"$1\",\"stream\":false,\"think\":false,\"messages\":[{\"role\":\"user\",\"content\":\"OK\"}]}" \
    || { echo "could not warm $1 at $OLLAMA (is Ollama running? does the alias exist?)" >&2; return 1; }
  echo "warm: $1"
}

if [[ "${1:-}" != "--warm-only" ]]; then
  create qwen3-8b-8k
  create gemma4-e4b-8k
fi
warm qwen3-8b-8k
warm gemma4-e4b-8k
ollama ps
