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
| JDK 21 | openjdk@21 (Homebrew) | Use for this project. The system default is JDK 26, which is newer than the template's Kotlin 2.1.10 supports. Set `JAVA_HOME=$(brew --prefix openjdk@21)` |
| JDK (default) | OpenJDK 26.0.2 | Not used for this project |
| Maven | 3.10.2 | |
| Gradle | not installed | Not needed (template uses Maven) |
| Docker | 29.8.2 | |
| Docker Compose | v5.5.0 | |
| ffmpeg | 9.1 | Ogg/Opus → 16 kHz mono WAV |
| gh | 2.106.1 | |
| cloudflared | (Homebrew) | Tunnel for Meta webhooks |
| ngrok | not installed | cloudflared chosen instead |
| Ollama | 0.40.26 | |
| psql | not installed | Use `docker compose exec postgres psql` |
| whisper.cpp | not installed | Only needed if Ollama audio fails (P0.4) |

## Ollama models

| Model | Status |
|---|---|
| `qwen3:8b` | pulled (8.2B, Q4_K_M, tools + thinking) |
| `embeddinggemma` | pulled |
| `gemma4:e4b` | **not pulled yet** (P0.4) |

`OLLAMA_KEEP_ALIVE` and `OLLAMA_MAX_LOADED_MODELS` are not set yet (P0.4).

## JDK 21 for this project

```bash
export JAVA_HOME="$(brew --prefix openjdk@21)/libexec/openjdk.jdk/Contents/Home"
```
