package com.orderassistant.listening

import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** Converts any ffmpeg-readable audio (WhatsApp Ogg/Opus) to 16 kHz mono 16-bit WAV. */
class AudioConverter(private val ffmpeg: String = "ffmpeg") {

    fun toWav16kMono(input: ByteArray): ByteArray {
        val inFile = Files.createTempFile("voice-in", ".audio")
        val outFile = Files.createTempFile("voice-out", ".wav")
        try {
            Files.write(inFile, input)
            val process = ProcessBuilder(
                ffmpeg, "-loglevel", "error", "-y", "-i", inFile.toString(),
                "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", outFile.toString(),
            ).redirectErrorStream(true).start()
            val finished = process.waitFor(30, TimeUnit.SECONDS)
            val output = process.inputStream.bufferedReader().readText()
            if (!finished) {
                process.destroyForcibly()
                throw AudioConversionException("ffmpeg timed out")
            }
            if (process.exitValue() != 0) throw AudioConversionException("ffmpeg failed: $output")
            return Files.readAllBytes(outFile)
        } finally {
            Files.deleteIfExists(inFile)
            Files.deleteIfExists(outFile)
        }
    }
}

class AudioConversionException(message: String) : RuntimeException(message)
