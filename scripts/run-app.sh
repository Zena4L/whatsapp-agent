#!/usr/bin/env bash
# Runs the web app with the variables from .env. Spring Boot does not read .env by itself.
# The file is sourced by the shell, so "KEY=value   # comment" lines work as they do for docker compose.
set -euo pipefail
cd "$(dirname "$0")/.."

JAR=target/whatsapp-order-assistant-0.1.0-SNAPSHOT.jar
if [[ ! -f "$JAR" || -n "$(find src pom.xml -newer "$JAR" -print -quit)" ]]; then
  echo "Building $JAR ..."
  ./mvnw -q package -DskipTests
fi

if [[ -f .env ]]; then
  # Variables already set in the environment win over .env (e.g. SERVER_PORT=8091 ./scripts/run-app.sh).
  saved=$(export -p)
  set +u; set -a; source .env; set +a; set -u
  eval "$saved"
else
  echo "No .env found; using defaults and the current environment (see .env.example)." >&2
fi

exec java --enable-native-access=ALL-UNNAMED -jar "$JAR" "$@"
