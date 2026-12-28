package tw.edu.pu.voice2melody.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/** JVM 測試直接使用 PCM 訊號，讓音量、聲道和切換曲線可以逐點檢查。 */
class StudioTest {
    // 刻意讓音軌長度不是 4096 的整數倍，人聲也比伴奏早結束。
    private val frames = 12517
    private val voiceFrames = 9413

    private fun song(
        voice: FloatArray = FloatArray(voiceFrames) { ((it * 7 % 127) - 63) / 320f },
        sample: (style: Int, index: Int) -> Int = { style, i ->
            ((i * (style + 3) + style * 13) % 201 - 100) * 80
        }
    ): Song {
        val a = Analysis(emptyList(), Key(0, "major"), 96, 0.0, 0.0, voice.size.toDouble() / RATE)
        val take = Take(voice, File("test.pcm"), "audio/pcm", "pcm", a, "測試")
        val settings = Settings.from(a)
        val tracks = linkedMapOf<String, ShortArray>()
        for ((id, name) in listOf("piano", "guitar", "band").withIndex()) {
            tracks[name] = ShortArray(2 * frames) { sample(id, it).toShort() }
        }
        return Song(take, settings, Harmony.plan(a, settings), tracks)
    }

    private fun payload(wav: ByteArray, count: Int, rate: Int, channels: Int): ShortArray {
        val bytes = count * channels * 2
        assertEquals(44 + bytes, wav.size)
        val b = ByteBuffer.wrap(wav).order(LITTLE_ENDIAN)
        fun text(start: Int, size: Int) = String(wav, start, size, Charsets.US_ASCII)
        assertEquals("RIFF", text(0, 4))
        assertEquals(bytes + 36, b.getInt(4))
        assertEquals("WAVEfmt ", text(8, 8))
        assertEquals(16, b.getInt(16))
        assertEquals(1, b.getShort(20).toInt())
        assertEquals(channels, b.getShort(22).toInt())
        assertEquals(rate, b.getInt(24))
        assertEquals(rate * channels * 2, b.getInt(28))
        assertEquals(channels * 2, b.getShort(32).toInt())
        assertEquals(16, b.getShort(34).toInt())
        assertEquals("data", text(36, 4))
        assertEquals(bytes, b.getInt(40))
        b.position(44)
        return ShortArray(count * channels).also { b.asShortBuffer().get(it) }
    }

    private fun playback(song: Song, levels: Levels, block: Int): ShortArray {
        val output = ShortArray(song.frames * 2)
        val temp = ShortArray(block * 2)
        val mixer = Mixer(song)
        for (start in 0 until song.frames step block) {
            val n = min(block, song.frames - start)
            mixer.read(start, n, temp, levels)
            temp.copyInto(output, start * 2, 0, n * 2)
        }
        return output
    }

    @Test fun monoRetainsEverySigned16BitValueAndStopsAtRecordedFrameCount() {
        // 包含所有 65536 個 Int16 值，尾端另有未滿一個緩衝區的資料。
        val source = ShortArray(65536 + 181) { (it - 32768).toShort() }
        val before = source.copyOf()
        val count = source.size - 73
        val out = ByteArrayOutputStream()
        Wav.mono(out, source, count, 44100)
        val bytes = out.toByteArray()
        assertArrayEquals(before.copyOf(count), payload(bytes, count, 44100, 1))
        assertArrayEquals(before, source)
        val decoded = Wav.decodeRaw(bytes.copyOfRange(44, bytes.size))
        assertArrayEquals(FloatArray(count) { source[it] / 32768f }, decoded, 0f)
    }

    @Test fun exportMatchesLivePlaybackSampleForSampleAcrossBufferBoundaries() {
        val song = song()
        for (style in listOf("piano", "guitar", "band")) {
            for (part in Part.values()) {
                val levels = Levels(style, voice = 89, band = 67, part = part)
                val out = ByteArrayOutputStream()
                Wav.write(out, song, levels)
                val expected = payload(out.toByteArray(), song.frames, RATE, 2)
                for (block in listOf(1, 127, 512, 4096, 5003)) {
                    assertArrayEquals("$style $part block=$block", expected, playback(song, levels, block))
                }
            }
        }
    }

    @Test fun vocalIsCenteredAndSilentAfterTheLastVocalFrame() {
        val song = song()
        val vocal = playback(song, Levels(voice = 73, band = 100, part = Part.VOCAL), 223)
        for (i in 0 until frames) {
            val input = song.take.samples.getOrElse(i) { 0f }
            val expected = (32767 * (input * (song.take.gain * 73 / 100))).roundToInt()
            assertEquals(expected, vocal[2 * i].toInt())
            assertEquals(expected, vocal[2 * i + 1].toInt())
        }
    }

    @Test fun mutingBothTracksOrMixingSilentSourcesProducesDigitalSilence() {
        val silent = ShortArray(2 * frames)
        assertArrayEquals(silent, playback(song(), Levels(voice = 0, band = 0), 501))
        assertArrayEquals(silent, playback(song(FloatArray(voiceFrames)) { _, _ -> 0 }, Levels(), 128))
    }

    @Test fun switchingStyleInterpolatesAcrossBlocksAndSettlesOnNewTrack() {
        val source = song { style, i ->
            val left = when (style) { 0 -> -8000; 1 -> 8000; else -> 0 }
            if (i % 2 == 0) left else -left
        }
        val mixer = Mixer(source)
        val piano = Levels("piano", band = 100, part = Part.BACKING)
        val guitar = piano.copy(style = "guitar")
        val block = ShortArray(2 * 173)
        mixer.read(0, 1, block, piano)
        var previous = block[0].toInt()
        assertEquals(-8000, previous)
        for (start in 1 until frames step 173) {
            val n = min(173, frames - start)
            mixer.read(start, n, block, guitar)
            for (i in 0 until n) {
                val left = block[2 * i].toInt()
                assertTrue(left - previous in 0..25)
                assertEquals(-left, block[2 * i + 1].toInt())
                previous = left
            }
        }
        assertEquals(8000, previous)
    }

    @Test fun limiterKeepsPolarityAndHeadroomAtBothExtremes() {
        val voice = FloatArray(voiceFrames) { 0.02f }
        voice[0] = 1f
        voice[1] = -1f
        val hot = song(voice) { _, i -> if (i / 2 % 2 == 0) 32767 else -32768 }
        val pcm = playback(hot, Levels(voice = 100, band = 100), 64)
        assertTrue(pcm[0].toInt() in 31000..31948)
        assertTrue(pcm[2].toInt() in -31948..-31000)
        assertTrue(pcm.all { abs(it.toInt()) <= 31948 })
    }
}
