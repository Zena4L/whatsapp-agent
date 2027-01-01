#!/usr/bin/env bash
# Runs the app for local chat testing with scripts/dev-chat.py: agent on, sample shop seeded, replies sent
# to dev-chat's fake Graph API instead of Meta. Nothing reaches real WhatsApp numbers.
# Needs: docker compose up -d, Ollama running with the -8k aliases (./scripts/ollama-models.sh).
set -euo pipefail
cd "$(dirname "$0")/.."

# Fixed, dev-only values. They win over .env (see run-app.sh), so real Meta settings are never used here.
export WHATSAPP_APP_SECRET=local-dev-chat-secret   # must match DEV_CHAT_SECRET in scripts/dev-chat.py
export WHATSAPP_VERIFY_TOKEN=local-dev-chat-verify
export WHATSAPP_ACCESS_TOKEN=local-dev-chat-token
export WHATSAPP_PHONE_NUMBER_ID=DEV_PNID
export WHATSAPP_GRAPH_API_VERSION=v0.0
export DEV_ENABLED=true                                             # the dev seed below runs only with this (SEC.8)
export AGENT_ENABLED="${AGENT_ENABLED:-true}"
export DEV_SEED_CATALOG="${DEV_SEED_CATALOG:-eval/catalog.json}"
export CONSOLE_MANUAL_CONNECT="${CONSOLE_MANUAL_CONNECT:-true}"   # seller console: connect a number by hand (dev-chat.py answers Meta's check)
export WHATSAPP_EXTRA_MEDIA_HOSTS=localhost                        # media comes from dev-chat's fake Graph API
export LLM_CHEAPEST_MODEL="${LLM_CHEAPEST_MODEL:-gemma4-e4b-8k:latest}"
export LLM_BEST_MODEL="${LLM_BEST_MODEL:-qwen3-8b-8k:latest}"
export LISTENER_MODEL="${LISTENER_MODEL:-gemma4-e4b-8k:latest}"
export BILLING_FAKE_CHECKOUT="${BILLING_FAKE_CHECKOUT:-true}"      # P9.5f: test payments start plans at once (no money moves)
export BILLING_TEST_TOOLS="${BILLING_TEST_TOOLS:-true}"            # P9.5f: Plan page test buttons

exec ./scripts/run-app.sh --server.address=127.0.0.1 --app.whatsapp.graph-base-url="http://localhost:${DEV_CHAT_GRAPH_PORT:-8099}" "$@"
