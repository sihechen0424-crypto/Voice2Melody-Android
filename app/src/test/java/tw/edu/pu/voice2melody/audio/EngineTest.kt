package tw.edu.pu.voice2melody.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ceil

/** 本機 JVM 回歸測試。使用 App 內建的單聲道 32 kHz PCM16，同一份原聲供三種風格比較。 */
class EngineTest {
    private val sampleRate = 32000
    private val demo by lazy {
        val bytes = File("src/main/res/raw/demo.pcm").readBytes()
        val pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        FloatArray(pcm.remaining()) { pcm.get() / 32768f }
    }
    private val analysis by lazy { Harmony.analyze(demo, sampleRate) }

    @Test fun demoMatchesWebAnalysisAndKeepsOriginalSamples() {
        val before = demo.copyOf()
        val a = analysis
        assertEquals(14, a.notes.size)
        assertEquals(Key(0, "major"), a.key)
        assertEquals(96, a.bpm)
        assertTrue(a.confidence in 0.80..1.0)
        assertEquals(0.40, a.first, 0.025)
        assertEquals(10.33, a.last, 0.025)
        // 同音再起要保留兩個起音，長音不可被顫音拆碎。
        assertEquals(a.notes[0].midi, a.notes[1].midi)
        assertEquals(0.625, a.notes[1].start - a.notes[0].start, 0.025)
        assertTrue(a.notes.last().dur > 1.1)
        assertArrayEquals(before, demo, 0f)
    }

    @Test fun silenceAndShortBuffersHaveNoVoicedNotes() {
        for (size in listOf(0, 1, sampleRate / 20, sampleRate * 2)) {
            val a = Harmony.analyze(FloatArray(size), sampleRate)
            assertTrue(a.notes.isEmpty())
            assertEquals(0.0, a.confidence, 0.0)
            assertEquals(0.0, a.first, 0.0)
            assertEquals(0.0, a.last, 0.0)
            assertEquals(90, a.bpm)
        }
    }

    @Test fun meterRecomputesBarBoundariesAndHarmony() {
        val settings = Settings.from(analysis)
        val expected = mapOf(
            3 to listOf("C", "F", "G", "C", "G", "C"),
            4 to listOf("C", "Am", "F", "C")
        )
        for ((meter, names) in expected) {
            val plan = Harmony.plan(analysis, settings.copy(meter = meter))
            assertEquals(names, plan.bars.map { it.chord.name })
            assertEquals(0.625, plan.beat, 1e-9)
            plan.bars.forEachIndexed { i, bar ->
                assertEquals(meter * plan.beat, bar.dur, 1e-9)
                assertEquals(analysis.first + i * meter * plan.beat, bar.start, 1e-9)
            }
        }
    }

    @Test fun pickupUsesBeatsWhileFineOffsetUsesSeconds() {
        val a = analysis
        val settings = Settings.from(a).copy(bpm = 120, pickup = 1.5, offset = -0.075)
        val plan = Harmony.plan(a, settings)
        assertEquals(a.first + 0.75 - 0.075, plan.start, 1e-9)
        assertEquals(plan.start, plan.bars.first().start, 1e-9)
        val early = Harmony.plan(a, settings.copy(pickup = 0.0, offset = -0.60))
        assertTrue(early.start < 0)
        assertEquals(a.first - 0.60, early.start, 1e-9)
        assertEquals(0.40, a.notes.first().start, 0.025)
    }

    @Test fun manualChordsChangeOnlySelectedBarsAcrossKeysAndTempos() {
        val a = analysis
        var cases = 0
        for (bpm in listOf(45, 75, 96, 117, 140, 190))
        for (tonic in 0..11)
        for (mode in listOf("major", "minor"))
        for (meter in listOf(3, 4))
        for (offset in listOf(-1.0, -0.15, 0.23))
        for (pickup in listOf(0.0, 0.5, 1.0, 3.5)) {
            val settings = Settings(bpm, tonic, mode, meter, pickup, offset)
            val original = Harmony.plan(a, settings)
            val target = cases * 7 % original.bars.size
            val id = cases % 24
            val changed = Harmony.plan(a, settings.copy(overrides = mapOf(target to id)))
            assertEquals(original.bars.size, changed.bars.size)
            val chord = Chord(id % 12, if (id < 12) "maj" else "min")
            for ((i, bar) in original.bars.withIndex()) {
                val expected = if (i == target) bar.copy(chord = chord) else bar
                assertEquals(expected, changed.bars[i])
            }
            cases++
        }
        assertEquals(3456, cases)
    }

    @Test fun threeStylesRenderDistinctStereoTracksWithHeadroomAndFadeOut() {
        val a = analysis
        val plan = Harmony.plan(a, Settings.from(a))
        val duration = demo.size.toDouble() / sampleRate
        val expectedFrames = ceil(maxOf(a.last + 1.4, duration) * sampleRate).toInt()
        val tracks = mutableListOf<ShortArray>()
        for (style in listOf("piano", "guitar", "band")) {
            val pcm = Render.render(plan, a, style, 4, duration)
            assertEquals(style, expectedFrames * 2, pcm.size)
            var left = 0
            var right = 0
            var stereo = false
            for (i in pcm.indices step 2) {
                left = maxOf(left, abs(pcm[i].toInt()))
                right = maxOf(right, abs(pcm[i + 1].toInt()))
                if (pcm[i] != pcm[i + 1]) stereo = true
            }
            assertTrue(style, left in 1000..29500 && right in 1000..29500)
            assertTrue(style, stereo)
            assertEquals(0, pcm[pcm.lastIndex - 1].toInt())
            assertEquals(0, pcm.last().toInt())
            assertTrue(style, tracks.none { it.contentEquals(pcm) })
            tracks.add(pcm)
        }
    }
}
