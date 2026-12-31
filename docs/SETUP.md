# Development setup

Machine: macOS (Darwin 27.3), Apple M4, 24 GB RAM. Checked 2026-12-31.

## Required by the Embabel Kotlin template

From `github.com/embabel/kotlin-agent-template` `pom.xml`:

| Item | Version |
|---|---|
| Java | 21 |
| Kotlin | 2.1.10 |
| Spring Boot | 4.1.1 |
| Embabel Agent | 1.5.6 (`com.embabel.agent:embabel-agent-starter`) |
| Build | Maven |

## Installed tools

| Tool | Version | Notes |
|---|---|---|
| JDK | Temurin 26.0.2 | Used for this project, compiling to Java 21 bytecode. Verified in P0.5: template builds and tests pass with Kotlin 2.1.10 |
| Maven | 3.10.2 | Project also has `./mvnw` (Maven 3.9.6) from the template |
| Gradle | not installed | Not needed (template uses Maven) |
| Docker | 29.8.2 | |
| Docker Compose | v5.5.0 | |
| ffmpeg | 9.1 | Ogg/Opus → 16 kHz mono WAV |
| gh | 2.106.1 | |
| cloudflared | 2026.12.2 (Homebrew) | Tunnel for Meta webhooks |
| ngrok | not installed | cloudflared chosen instead |
| Ollama | 0.40.26 | |
| psql | not installed | Use `docker compose exec postgres psql` |
| whisper.cpp | not installed | Not needed: Ollama audio works (P0.4) |

## Ollama models

| Model | Status |
|---|---|
| `qwen3:8b` | pulled (8.2B, Q4_K_M, 5.1 GB loaded, llama.cpp runner; tools + thinking) |
| `embeddinggemma` | pulled |
| `gemma4:e4b` | pulled (8.1B, nvfp4, 9.4 GB loaded, mlx runner; capabilities: audio, vision, tools, thinking) |

`OLLAMA_KEEP_ALIVE` and `OLLAMA_MAX_LOADED_MODELS` are not set yet (P0.4). With defaults, qwen3:8b and gemma4:e4b evict each other (~5 s cold load).

## Local ports

| Service | Port |
|---|---|
| App | 8081 |
| Postgres (Docker) | 5434 |

8080 and 5433 are taken by BetCrawler on this machine.
