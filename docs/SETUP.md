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

### Ollama settings

Set for the Ollama menu-bar app with `launchctl` (**lost on reboot**; re-run after restarting the Mac):

```bash
launchctl setenv OLLAMA_MAX_LOADED_MODELS 3
launchctl setenv OLLAMA_KEEP_ALIVE 30m
```

Then fully restart Ollama. Quitting from the menu bar may leave the server running; check that `ps -o lstart -p $(pgrep -f "ollama serve")` shows a new start time, or stop the processes in Activity Monitor.

### Keeping both models loaded

Use the 8k-context aliases `qwen3-8b-8k` and `gemma4-e4b-8k` (defined in `ollama/*.Modelfile`, created by `./scripts/ollama-models.sh`). Embabel 1.5.6 doesn't send `num_ctx`, so the context size has to be set on the model. Load qwen3 first, then gemma4 (the script does this): in that order neither gets evicted.

Direct Ollama calls should still send `"options": {"num_ctx": 8192}`. Without it, gemma4:e4b (MLX runner) reserves its full 131k context, and qwen3:8b gets unloaded on each switch (3–5 s reload). With it, both stay loaded (~15 GB) and warm calls take 0.2–0.3 s.

If something loads gemma4 without `num_ctx` first, unload it: `curl localhost:11434/api/generate -d '{"model":"gemma4:e4b","keep_alive":0}'`.

## Database login (SEC.8)

The app should not log in as the table owner (`POSTGRES_USER`): as the owner, `RESET ROLE` would undo row-level
security. Create its own login once per database:

1. In `.env`, set `APP_DB_USER=oa_runtime` and a password in `APP_DB_PASSWORD` (`openssl rand -base64 24`).
2. Run `./scripts/db-app-role.sh`. It creates the role (or sets its password) with no rights of its own, only
   membership of `oa_app` and `oa_platform`.
3. Restart the app. Flyway still migrates as the owner. In production also set `APP_DB_REQUIRE_LEAST_PRIVILEGE=true`,
   so the app refuses to start as the owner or a superuser.

Without it, the app logs in as the owner and logs a warning at startup (fine for local dev).

## Local ports

| Service | Port |
|---|---|
| App | 8081 |
| Postgres (Docker) | 5434 |

8080 and 5433 are taken by BetCrawler on this machine.
