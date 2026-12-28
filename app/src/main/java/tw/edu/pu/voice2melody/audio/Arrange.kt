package tw.edu.pu.voice2melody.audio

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** 時間與延音以秒為單位。只排伴奏，清唱包含弱起都留在原來的位置。 */
object Arrange {
    class Event(
        val inst: String, val n: Int, val time: Double, val gate: Double,
        val v: Double, val pan: Double, val room: Double
    )

    private fun pc(n: Int) = ((n % 12) + 12) % 12
    private fun inRange(p: Int, low: Int) = low + pc(p - low)
    private val home = intArrayOf(56, 60, 64)

    // 在相鄰和弦之間挑移動距離短的轉位，避免右手突然跨八度。
    private fun keys(c: Chord, prior: IntArray): IntArray {
        val tones = c.tones
        var best = Double.POSITIVE_INFINITY
        val voice = IntArray(3)
        val trial = IntArray(3)
        for (m in 52..64) {
            if (pc(m) !in tones) continue
            for (k in 0..2) trial[k] = inRange(tones[k], m)
            trial.sort()
            var distance = 0
            for (k in 0..2) distance += abs(trial[k] - prior[k])
            val penalty = distance + abs(trial[2] - 66) * .42 + max(0, trial[2] - 69)
            if (penalty < best) {
                best = penalty
                trial.copyInto(voice)
            }
        }
        return voice
    }

    // 每組首位是空弦和弦的根音級，其餘由低至高列出有發聲的弦。
    private val major = arrayOf(
        intArrayOf(0, 48, 52, 55, 60, 64), intArrayOf(2, 50, 57, 62, 66),
        intArrayOf(4, 40, 47, 52, 56, 59, 64), intArrayOf(7, 43, 47, 50, 55, 59, 67),
        intArrayOf(9, 45, 52, 57, 61, 64)
    )
    private val minor = arrayOf(
        intArrayOf(2, 50, 57, 62, 65), intArrayOf(4, 40, 47, 52, 55, 59, 64),
        intArrayOf(9, 45, 52, 57, 60, 64)
    )

    private fun frets(c: Chord): IntArray {
        val shapes = if (c.quality == "min") minor else major
        val shape = shapes.minBy { pc(c.root - it[0]) - .55 * it.size }
        val capo = pc(c.root - shape[0])
        return IntArray(shape.size - 1) { shape[it + 1] + capo }
    }

    fun score(plan: Plan, a: Analysis, style: String, meter: Int): List<Event> {
        require(meter == 3 || meter == 4)
        require(plan.beat > 0.0 && plan.beat.isFinite())
        return Composer(plan, a, meter).score(style)
    }

    private class Composer(val plan: Plan, a: Analysis, val meter: Int) {
        private val beat = plan.beat
        private val last = a.last
        private val triple = meter == 3
        private val events = ArrayList<Event>(plan.bars.size * 24)
        private var seed = 117

        // 同一段重新編曲時，保留試聽版的力度和時間微差。
        private fun random(): Double {
            seed = 1664525 * seed + 1013904223
            return (seed.toLong() and 0xffffffffL) / 4294967296.0
        }

        // 長換氣區間依時間排列。音符並非照時間建立，故用二分搜尋。
        private val gaps = DoubleArray(a.notes.size * 2)
        private var gapCount = 0
        init {
            var until = a.first
            val threshold = max(1.3, beat * 2.35)
            for (n in a.notes) {
                if (n.start - until > threshold) {
                    gaps[2 * gapCount] = until + .3
                    gaps[2 * gapCount + 1] = n.start - .1
                    gapCount++
                }
                until = max(until, n.end)
            }
        }

        private fun quiet(tick: Double): Boolean {
            var lo = 0
            var hi = gapCount
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (gaps[2 * mid + 1] < tick) lo = mid + 1 else hi = mid
            }
            return lo < gapCount && gaps[2 * lo] <= tick
        }

        fun score(style: String): List<Event> {
            var previous = home
            for ((i, bar) in plan.bars.withIndex()) {
                val voice = keys(bar.chord, previous)
                previous = voice
                val measure = Measure(i, bar, voice)
                when (style) {
                    "piano" -> measure.piano()
                    "guitar" -> measure.guitar()
                    "band" -> measure.band()
                    else -> throw IllegalArgumentException("未知的伴奏風格 $style")
                }
            }
            events.sortWith(Comparator { x, y -> x.time.compareTo(y.time) })
            return events
        }

        private inner class Measure(val index: Int, val bar: Bar, val voice: IntArray) {
            private val bass = inRange(bar.chord.root, 29)
            private val fifth = inRange(bar.chord.root + 7, 34)
            private val strings = frets(bar.chord)
            private val finalBar = index == plan.bars.lastIndex
            private val lift = index % 4 >= 2
            private val even = index % 2 == 0
            private val shape = 1.0 + (if (lift) .06 else 0.0) - (if (index == 0) .065 else 0.0)
            private val hold = ((last - bar.start) / beat).coerceIn(.36, meter.toDouble())

            // at、d 都是拍數，掃弦間隔和人為微差則以秒固定，不跟著 BPM 改變。
            private fun note(
                inst: String, n: Int, at: Double, d: Double, v: Double,
                pan: Double = 0.0, room: Double = .22, human: Double = .009
            ) {
                val tick = bar.start + at * beat
                if (tick > last + .04 || at >= meter - .001 || tick < -.6) return
                val time = tick + (random() - .5) * human * 2
                val quiet = quiet(tick)
                if (quiet && (at != 0.0 || inst == "kick" || inst == "hat" || inst == "shaker" ||
                            inst == "openhat" || inst == "tom" || inst == "snare")) return
                val endFactor = if (tick > last - beat * .62) .73 else 1.0
                val gate = max(.075, minOf(d * beat, (meter - at) * beat + .045,
                    last - time + (if (finalBar) .52 else .1)))
                val velocity = v * shape * (.957 + random() * .086) * endFactor * (if (quiet) .25 else 1.0)
                events.add(Event(inst, n, time, gate, velocity, pan, room))
            }

            private fun strum(
                at: Double, vel: Double, up: Boolean = false, limit: Int = 6,
                pan: Double = .23, gate: Double = .95
            ) {
                val count = min(limit, strings.size)
                val step = (if (up) .009 else .012) * (.82 + random() * .34)
                for (j in 0 until count) {
                    val k = if (up) strings.lastIndex - j else strings.size - count + j
                    note("guitar", strings[k], at + step * j / beat, gate, vel * (1 - .06 * j),
                        pan + j * .024, .21, .0016)
                }
            }

            fun piano() {
                val (lo, mid, hi) = voice
                val root = inRange(bar.chord.root, 36)
                fun left(n: Int, t: Double, d: Double, v: Double) =
                    note("piano", n, t, d, v, -.29, .33)
                fun right(n: Int, t: Double, d: Double, v: Double) =
                    note("piano", n, t, d, v, min(.45, (n - 52) * .032), .38)

                left(root, 0.0, hold + .18, .74)
                left(root + 7, .51, min(2.6, hold), .35)
                val padLevel = if (lift) .10 + .022 else .10
                note("pad", if (lo > 57) lo - 12 else lo, .01, hold, padLevel, -.48, .45)
                note("pad", mid, .01, hold, padLevel, -.08, .45)
                note("pad", hi, .01, hold, padLevel, .43, .45)
                right(lo, .022, 2.55, .40)
                right(hi, .048, 1.8, .37)
                if (finalBar && hold < 2.2) {
                    right(mid, .067, hold, .38)
                    return
                }
                right(mid, 1.01, 1.65, .42)
                right(if (even) hi else lo, 1.51, 1.28, .29)
                if (triple) {
                    right(if (even) lo else hi, 2.0, 1.22, .42)
                    if (!finalBar && !even) right(mid, 2.49, .7, .28)
                } else {
                    left(if (even) root + 12 else root + 7, 2.0, 1.91, .43)
                    right(hi, 2.025, 1.97, .43)
                    if (!even || finalBar) right(lo + 12, 2.05, 1.84, .255)
                    if (!finalBar || hold > 3.45) {
                        right(if (even) mid else hi, 2.50, 1.26, .3)
                        right(lo, 3.01, 1.04, .38)
                        if (!finalBar) right(if (even) lo + 12 else mid, 3.49, .57, .27)
                    }
                }
            }

            fun guitar() {
                val len = strings.size
                fun pick(str: Int, at: Double, vel: Double) =
                    note("guitar", strings[str], at, 1.65, vel, -.25, .21, .006)

                note("bass", bass, 0.0, min(1.65, hold), .245, -.04, .065)
                pick(0, 0.0, .87)
                pick(len - 2, .03, .50)
                pick(len - 3, .495, .55)
                if (finalBar && hold < 2.15) {
                    strum(.065, .32, false, 4, .25, 2.0)
                    return
                }
                if (triple) {
                    strum(1.0, .41, false, 4, .21, 1.3)
                    pick(len - 1, 1.50, .38)
                    strum(2.0, .35, false, 4, .24, 1.04)
                    if (!finalBar) strum(2.5, .25, true, 3)
                } else {
                    if (even) {
                        pick(len - 1, 1.0, .52)
                        pick(len - 2, 1.51, .46)
                        strum(1.52, .19, true, 3)
                    } else {
                        strum(.985, .40, false, 5)
                        strum(1.52, .29, true, 3)
                    }
                    note("bass", fifth, 2.0, 1.45, .19, -.04, .065)
                    pick(1, 2.0, .65)
                    pick(len - 3, 2.49, .46)
                    if (!finalBar || hold > 3.38) {
                        strum(2.5, .24, true, 3)
                        strum(2.993, .40, false, 4, .2, 1.21)
                        if (!finalBar) strum(3.51, .25, true, 3)
                    }
                }
                for (j in 0 until meter * 2) {
                    if (finalBar && j / 2.0 > hold - 1) continue
                    val vol = (if (j % 2 != 0) .11 else .053) * (if (index == 0) .65 else 1.0)
                    note("shaker", 60, j / 2.0 + .009, .27, vol, .46, .088)
                }
            }

            fun band() {
                fun drum(name: String, at: Double, v: Double, p: Double = 0.0) =
                    note(name, 60, at, if (name == "crash") 3.4 else .81, v, p, .125, .004)
                fun low(n: Int, t: Double, d: Double, v: Double) =
                    note("bass", n, t, d, v, -.025, .06, .004)
                fun rhodes(at: Double, d: Double, v: Double) {
                    for (k in voice.indices) note("ep", voice[k], at + k * .008, d, v, -.34 + k * .08, .25)
                }
                val fill = !finalBar && (index % 4 == 3 ||
                    (index == plan.bars.size - 2 && plan.bars.size > 2))
                drum("kick", 0.0, .8)
                low(bass, 0.0, .87, .65)
                rhodes(.01, 1.22, .37)
                if (index % 4 == 0 && index != 0) drum("crash", .006, .24, -.42)
                if (finalBar && hold < 1.7) {
                    strum(.01, .25, false, 4, .39, 2.0)
                    return
                }
                for (j in 0..1) {
                    val t = if (j == 0) 1.0 else if (triple) 2.0 else 3.0
                    if (finalBar && t > hold - .55) continue
                    drum("snare", t + .012, if (triple && j == 1) .32 else .5, -.10)
                    if (!fill || j == 0) strum(t + .02, .25, false, 4, .35, .46)
                }
                if (!triple) {
                    if (!finalBar && !even) drum("kick", 1.5, .52)
                    low(fifth, 1.52, .42, .36)
                    drum("kick", 2.0, .70)
                    low(bass, 2.0, if (fill) 1.34 else .77, .56)
                    if (!finalBar && !fill) {
                        drum("kick", 2.75, .42)
                        low(fifth, 2.76, .53, .36)
                    }
                    rhodes(1.51, .43, .24)
                    rhodes(2.49, 1.38, .34)
                    if (!finalBar) strum(3.51, .137, true, 3, .36, .48)
                } else {
                    low(fifth, 1.49, .46, .44)
                    drum("kick", 1.5, .43)
                    low(bass, 2.0, .64, .43)
                    rhodes(1.49, 1.27, .30)
                }
                if (!finalBar) {
                    val next = inRange(plan.bars[index + 1].chord.root, 29)
                    low(next + (if (next < bass) 2 else -1), meter - .49, .39, .33)
                }
                for (j in 0 until meter * 2) {
                    if ((finalBar && j / 2.0 > hold - .68) || (fill && j / 2.0 >= meter - .5)) continue
                    val name = if (j == meter * 2 - 1 && lift) "openhat" else "hat"
                    drum(name, j / 2.0 + .008, if (j % 2 != 0) .13 else .204, .34)
                }
                if (fill) {
                    note("tom", 48, meter - .72, .48, .42, -.34, .145)
                    note("tom", 43, meter - .48, .48, .48, .20, .18)
                    note("tom", 41, meter - .24, .48, .40, .4, .19)
                }
            }
        }
    }
}
