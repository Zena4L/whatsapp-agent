package com.orderassistant.listening

import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.TimeUnit

/** Converts any ffmpeg-readable audio (WhatsApp Ogg/Opus) to 16 kHz mono 16-bit WAV. */
class AudioConverter(
    private val ffmpeg: String = "ffmpeg",
    private val timeout: Duration = Duration.ofSeconds(30),
) {
    private val log = org.slf4j.LoggerFactory.getLogger(javaClass)

    companion object {
        /** ffmpeg demuxers for WhatsApp voice notes and browser recordings (Ogg/Opus, WebM, MP4/AAC, MP3, AMR, WAV). */
        const val AUDIO_FORMATS = "ogg,matroska,mov,mp3,aac,amr,wav"

        /** The audio types we pass to ffmpeg at all; anything else is refused before it gets there. */
        private val AUDIO_TYPES = setOf("audio/ogg", "audio/opus", "audio/webm", "audio/mp4", "audio/m4a", "audio/x-m4a",
            "audio/aac", "audio/mpeg", "audio/mp3", "audio/amr", "audio/wav", "audio/x-wav", "video/webm")

        /** True for an audio MIME type we accept (parameters such as `; codecs=opus` are ignored). */
        fun acceptedType(mimeType: String?): Boolean =
            mimeType?.substringBefore(';')?.trim()?.lowercase() in AUDIO_TYPES
    }

    fun toWav16kMono(input: ByteArray): ByteArray {
        val inFile = Files.createTempFile("voice-in", ".audio")
        val outFile = Files.createTempFile("voice-out", ".wav")
        // ffmpeg's messages go to a file, not a pipe: a full pipe would stall ffmpeg, and reading a pipe
        // blocks until ffmpeg exits, which would make the timeout useless.
        val logFile = Files.createTempFile("voice-ffmpeg", ".log")
        var process: Process? = null
        try {
            Files.write(inFile, input)
            process = ProcessBuilder(
                // SEC.8: only real audio containers, and only the local file: a playlist or concat list can't make
                // ffmpeg open other files or URLs.
                ffmpeg, "-nostdin", "-loglevel", "error", "-y",
                "-protocol_whitelist", "file", "-format_whitelist", AUDIO_FORMATS, "-i", inFile.toString(),
                "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", outFile.toString(),
            ).redirectErrorStream(true)
                .redirectOutput(logFile.toFile())
                .start()
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw AudioConversionException("ffmpeg timed out after ${timeout.toSeconds()} s")
            }
            if (process.exitValue() != 0) {
                log.warn("ffmpeg could not read a voice note: {}", Files.readString(logFile).take(500))
                throw AudioConversionException("ffmpeg could not read the audio (exit ${process.exitValue()})")
            }
            return Files.readAllBytes(outFile)
        } finally {
            process?.takeIf { it.isAlive }?.destroyForcibly()
            Files.deleteIfExists(inFile)
            Files.deleteIfExists(outFile)
            Files.deleteIfExists(logFile)
        }
    }
}

class AudioConversionException(message: String) : RuntimeException(message)
