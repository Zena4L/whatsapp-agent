package com.orderassistant.listening

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/** Uses stand-in "ffmpeg" scripts to check the failure paths without real audio. */
class AudioConverterTest {
    @TempDir lateinit var dir: Path

    private fun fakeFfmpeg(body: String): String {
        val script = dir.resolve("ffmpeg")
        Files.writeString(script, "#!/bin/sh\n$body\n")
        script.toFile().setExecutable(true)
        return script.toString()
    }

    @Test
    fun `a hung ffmpeg is stopped at the timeout`() {
        val converter = AudioConverter(fakeFfmpeg("sleep 30"), Duration.ofMillis(300))
        val started = System.nanoTime()
        val e = assertThrows<AudioConversionException> { converter.toWav16kMono(byteArrayOf(1, 2, 3)) }
        assertTrue(e.message!!.contains("timed out"))
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(5))
    }

    @Test
    fun `ffmpeg errors are reported, even when they are long`() {
        // ~200 KB of error output: more than a pipe buffer, which used to stall ffmpeg
        val converter = AudioConverter(fakeFfmpeg("i=0; while [ \$i -lt 4000 ]; do echo 'bad input data bad input data bad input data'; i=\$((i+1)); done; exit 1"))
        val e = assertThrows<AudioConversionException> { converter.toWav16kMono(byteArrayOf(1, 2, 3)) }
        assertTrue(e.message!!.startsWith("ffmpeg could not read the audio"))
        assertTrue("bad input" !in e.message!!, "ffmpeg's own output is logged, not put in the exception (SEC.8)")
    }

    @Test
    fun `ffmpeg only reads the local file, in an audio format (SEC_8)`() {
        val args = dir.resolve("args")
        val converter = AudioConverter(fakeFfmpeg("echo \"$@\" > $args; exit 1"))
        assertThrows<AudioConversionException> { converter.toWav16kMono(byteArrayOf(1)) }
        val seen = Files.readString(args)
        assertTrue(seen.contains("-protocol_whitelist file"), seen)
        assertTrue(seen.contains("-format_whitelist ${AudioConverter.AUDIO_FORMATS}"), seen)
        assertTrue(seen.indexOf("-format_whitelist") < seen.indexOf("-i "), "the limits apply to the input")
    }

    @Test
    fun `with the real ffmpeg, a concat list pointing at a local file is refused`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(runCatching { ProcessBuilder("ffmpeg", "-version").start().waitFor() == 0 }.getOrDefault(false))
        val evil = "ffconcat version 1.0\nfile '/etc/hosts'\n".toByteArray()
        assertThrows<AudioConversionException> { AudioConverter().toWav16kMono(evil) }
    }

    @Test
    fun `only known audio types are accepted`() {
        assertTrue(AudioConverter.acceptedType("audio/ogg; codecs=opus"))
        assertTrue(AudioConverter.acceptedType("audio/webm;codecs=opus"))
        assertTrue(AudioConverter.acceptedType("audio/mp4"))
        assertTrue(!AudioConverter.acceptedType("application/x-mpegurl"))
        assertTrue(!AudioConverter.acceptedType("text/plain"))
        assertTrue(!AudioConverter.acceptedType(null))
    }
}
