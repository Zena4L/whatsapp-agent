# Audio transcription via embabel-agent-capabilities

Source: `https://github.com/embabel/embabel-agent-capabilities/blob/main/README.md` (README version 0.3.1;
latest tag v0.3.0; `pom.xml` on main builds against embabel-agent **1.5.4**, not 1.5.6).

Status: **incubating**. "APIs may change between 0.x releases."

## What it offers

| Capability | Interface | Agent tool | Fornax4j model |
|---|---|---|---|
| Transcription | `Transcription` | `TranscriptionTools` | `whisper-base.en` |
| Speech synthesis | `SpeechSynthesis` | `SpeechTools` | `kokoro` |
| Image generation | `ImageGeneration` | `ImageTools` | `flux2-klein`, `z-image-turbo` |
| Object detection | `ObjectDetection` | `ObjectDetectionTools` | `qwen3-vl-4b` |
| Reranking | `Reranking` | none | Qwen3-Reranker |
| Embeddings | `FornaxEmbeddingService` (an Embabel `EmbeddingService`) | none | `bge-m3` |

Transcription facts from the README:
- Input is **WAV** (any sample size and channel count). WhatsApp voice notes are Ogg/Opus, so ffmpeg conversion is
  still needed (as PLAN P1.3 already does).
- `TranscriptionRequest.prompt` is ignored (Fornax4j's transcriber takes no prompt). The language is passed only to
  models that accept one (Whisper).
- Segments are words with timings, for models that provide them.
- Media made or read by the tools is kept in a `MediaStore` (`embabel.capabilities.media-directory`) and referenced by id.

## Setup

```xml
<repository>
    <id>embabel-releases</id>
    <url>https://repo.embabel.com/artifactory/libs-release</url>
</repository>

<dependency>
    <groupId>com.embabel.agent</groupId>
    <artifactId>embabel-agent-starter-capabilities</artifactId>
    <version>0.3.1</version>
</dependency>
```

- In-process (default): needs **Java 22+** (FFM API) and `--enable-native-access=ALL-UNNAMED` in `java`, the Spring
  Boot plugin's `jvmArguments`, and Surefire's `argLine`. It is GPU-first (Metal on Apple silicon); the CPU backend is
  refused unless `-Dfornax.allowCpu=true`. Models download into the Hugging Face cache on first use.
- Server mode: `embabel.capabilities.fornax.url` (+ `api-key`). Server-only apps can depend on
  `embabel-agent-capabilities-autoconfigure` + `embabel-agent-capabilities-fornax` (0.3.1) without the engines.
- `embabel.capabilities.tools: false` turns off auto-registered tools.
- `CapabilityUnavailableException` (model too big or not loaded); otherwise `FornaxException`.

Code-level calls shown in the README (no transcription example is given):

```kotlin
val pictures = imageGeneration.generateImages(ImageRequest("a bowl of green curry", width = 768))
val best = reranking.rerank(RerankRequest("how do I keep basil fresh?", passages, topN = 3))
val model = capabilityRegistry.preferred(Capability.SPEECH)
```

## Fit with this repo

- **The project's Java baseline matters.** Embabel 1.5.6 builds with Java 21. Capabilities in-process needs Java 22+
  ("Java 21 for server mode is planned").
- `whisper-base.en` is English-only. PLAN targets mixed English/Twi, so evaluate a multilingual model before choosing
  this path.
- PLAN's primary path (Ollama `/v1/audio/transcriptions`, with whisper.cpp as fallback) sits behind the project's own
  `Listener` interface and needs no Embabel API. A `FornaxListener` wrapping `Transcription` is a possible third
  implementation once the method signature is confirmed from the source (`https://github.com/embabel/embabel-agent-capabilities`).
- `gemma4:e4b` audio understanding through Embabel's `PromptRunner` (sending audio to a chat model) is not covered by
  the docs read here: `AgentImage` and `AgentDocument` exist, but no audio input type is documented.
