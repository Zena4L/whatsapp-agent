package com.orderassistant.listening

/** Turns a voice note into text. Swappable (P1.3): local Ollama in dev, hosted later. */
interface Listener {
    val name: String

    /**
     * @param audio the voice note as received (WhatsApp sends Ogg/Opus)
     * @param hint optional vocabulary hint (product words, place names)
     */
    fun listen(audio: ByteArray, hint: String? = null): ListenResult
}

data class ListenResult(
    val text: String,
    /** Time spent converting audio (ffmpeg). */
    val convertMs: Long,
    /** Time spent in the speech model. */
    val listenMs: Long,
)
