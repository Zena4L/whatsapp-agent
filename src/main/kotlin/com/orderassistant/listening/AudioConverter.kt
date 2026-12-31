package com.orderassistant.listening

import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.TimeUnit

/** Converts any ffmpeg-readable audio (WhatsApp Ogg/Opus) to 16 kHz mono 16-bit WAV. */
class AudioConverter(
    private val ffmpeg: String = "ffmpeg",
    private val timeout: Duration = Duration.ofSeconds(30),
) {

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
                ffmpeg, "-nostdin", "-loglevel", "error", "-y", "-i", inFile.toString(),
                "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", outFile.toString(),
            ).redirectErrorStream(true)
                .redirectOutput(logFile.toFile())
                .start()
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw AudioConversionException("ffmpeg timed out after ${timeout.toSeconds()} s")
            }
            if (process.exitValue() != 0) {
                throw AudioConversionException("ffmpeg failed: ${Files.readString(logFile).take(2000)}")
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
