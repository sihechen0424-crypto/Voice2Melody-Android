package tw.edu.pu.voice2melody.audio

import kotlin.math.*

/**
 * 清唱分析與和弦規劃。輸入單聲道 PCM，時間單位為秒，原始樣本不會被改寫。
 * 先在背景執行 analyze，再用 plan 試不同的調性、固定速度與起拍設定。
 */
object Harmony {
    private fun pc(n: Int) = ((n % 12) + 12) % 12

    fun analyze(samples: FloatArray, sampleRate: Int): Analysis {
        val notes = toNotes(samples, sampleRate)
        val (bpm, confidence) = tempo(notes)
        return Analysis(
            notes, keyFor(notes), bpm, confidence,
            notes.firstOrNull()?.start ?: 0.0, notes.lastOrNull()?.end ?: 0.0
        )
    }

    // YIN 累積平均正規化差值。跨音框重用暫存區，找到可信的第一個谷底即停止。
    private fun pitchAt(
        x: FloatArray, start: Int, rate: Double, diff: FloatArray, window: Int
    ): Float {
        val lo = max(2, (rate / 950.0).toInt())
        var sum = 0.0
        var best = lo
        var minimum = 1f
        diff[0] = 1f
        val end = start + window
        for (tau in 1 until diff.size) {
            var d = 0.0
            var p = start
            while (p < end) {
                val v = x[p].toDouble() - x[p + tau]
                d += v * v
                p++
            }
            sum += d
            diff[tau] = if (sum > 1e-14) (d * tau / sum).toFloat() else 1f
            val m = tau - 1
            if (m < lo || diff[m] >= diff[m - 1] || diff[m] > diff[tau]) continue
            if (diff[m] < minimum) {
                best = m
                minimum = diff[m]
            }
            if (minimum < 0.17) break
        }
        if (minimum > 0.26) return 0f
        val a = diff[best - 1].toDouble()
        val b = diff[best].toDouble()
        val c = diff[best + 1].toDouble()
        val fine = (a - c) / max(1e-10, 2 * (a + c - 2 * b))
        val hz = rate / (best + fine.coerceIn(-0.5, 0.5))
        return if (hz in 72.0..950.0) (69 + 12 * log2(hz / 440)).toFloat() else 0f
    }

    private fun toNotes(samples: FloatArray, sampleRate: Int): List<Note> {
        if (sampleRate < 2000 || samples.isEmpty()) return emptyList()
        val stride = max(1, sampleRate / 10500)
        val rate = sampleRate.toDouble() / stride
        val step = (rate * 0.016).roundToInt()
        val hop = step / rate
        val count = samples.size / stride / step
        if (count < 6) return emptyList()

        // 取平均降採樣，再濾除低頻震動及直流偏移。只供音高分析用。
        val x = FloatArray(samples.size / stride)
        var prev = 0.0
        var high = 0.0
        var pos = 0
        for (i in x.indices) {
            var y = 0.0
            for (j in 0 until stride) y += samples[pos++]
            y /= stride
            high = 0.973 * high + y - prev
            prev = y
            x[i] = high.toFloat()
        }
        val size = (rate * 0.045).roundToInt()
        val diff = FloatArray(ceil(rate / 72).toInt() + 2)
        val half = (size + diff.size + 1) / 2
        val env = FloatArray(count)
        for (j in env.indices) {
            var sum = 0.0
            for (p in j * step until (j + 1) * step) {
                val v = x[p].toDouble()
                sum += v * v
            }
            env[j] = sqrt(sum / step).toFloat()
        }
        val sorted = env.copyOf()
        sorted.sort()
        val upper = sorted[(count * 0.93).toInt()].toDouble()
        val lower = sorted[(count * 0.12).toInt()].toDouble()
        val gate = maxOf(0.00024, upper * 0.038, min(lower * 1.7, upper * 0.16))
        val raw = FloatArray(count)
        for (i in raw.indices) {
            if (env[i] < gate) continue
            val left = (i * step + step / 2 - half).coerceIn(0, x.size - 2 * half)
            raw[i] = pitchAt(x, left, rate, diff, size)
        }

        // 轉音處取中位數，穩定長音放寬至約 0.14 秒，避免把顫音拆成多個音符。
        val smooth = FloatArray(count)
        val around = FloatArray(5)
        var sx = 0.0
        var sy = 0.0
        var sw = 0.0
        for (i in raw.indices) {
            if (raw[i] == 0f && (i == 0 || i == count - 1 || raw[i - 1] == 0f ||
                        raw[i + 1] == 0f || env[i] < gate)) continue
            var filled = 0
            for (j in max(i - 2, 0)..min(i + 2, count - 1)) {
                if (raw[j] != 0f) around[filled++] = raw[j]
            }
            if (filled < 3) continue
            around.sort(0, filled)
            val centre = around[filled / 2].toDouble()
            var local = 0.0
            var n = 0
            for (j in max(i - 4, 0)..min(i + 4, count - 1)) {
                if (raw[j] != 0f && abs(raw[j] - centre) < 1.34) {
                    local += raw[j]
                    n++
                }
            }
            smooth[i] = (if (n >= 5) centre * 0.33 + local / n * 0.67 else centre).toFloat()
            val w = min(if (upper > 0) upper else 1.0, env[i].toDouble())
            val phase = smooth[i] * 2.0 * PI
            sx += w * cos(phase)
            sy += w * sin(phase)
            sw += w
        }
        // 偏移一致時只微調音名判定，不對人聲移調。
        val tuning = if (hypot(sx, sy) > 0.32 * sw) {
            (atan2(sy, sx) / (2 * PI)).coerceIn(-0.36, 0.36)
        } else 0.0
        for (i in smooth.indices) {
            if (smooth[i] != 0f) smooth[i] = (smooth[i] - tuning).toFloat()
        }
        return segment(smooth, env, hop, gate, upper)
    }

    // 檢查音量谷底兩側的能量，以辨認連續唱出的同音。
    private fun reattack(env: FloatArray, i: Int): Boolean {
        if (i < 6 || i + 5 >= env.size || env[i] > env[i - 1] || env[i] >= env[i + 1]) return false
        var before = 0.0
        var after = 0.0
        for (k in 2..5) {
            before += env[i - k]
            after += env[i + k]
        }
        return env[i] < 0.105 * min(before, after)
    }

    private fun segment(
        smooth: FloatArray, env: FloatArray, hop: Double, gate: Double, upper: Double
    ): List<Note> {
        val notes = ArrayList<Note>()
        val values = FloatArray(smooth.size)
        var start = -1
        var centre = 0.0
        fun finish(end: Int) {
            val from = start
            start = -1
            if (from < 0 || end - from < 5) return
            var power = 0.0
            var n = 0
            for (j in from until end) {
                if (smooth[j] == 0f) continue
                values[n++] = smooth[j]
                power += env[j]
            }
            if (n < 5) return
            values.sort(0, n)
            val midi = values[n / 2].roundToInt()
            val level = power / n
            val back = notes.lastOrNull()
            // 無明顯換氣的短暫漏判，銜接到上一個同音。
            if (back != null && midi == back.midi) {
                val gap = from * hop - back.end
                if (gap < 0.075 && gap > hop * 0.5) {
                    var floor = Float.POSITIVE_INFINITY
                    for (j in (back.end / hop).roundToInt() until from) floor = min(floor, env[j])
                    if (floor > 0.38 * min(level, back.level)) {
                        notes[notes.lastIndex] = back.copy(end = end * hop, dur = end * hop - back.start)
                        return
                    }
                }
            }
            notes.add(Note(midi, from * hop, end * hop, (end - from) * hop, level))
        }
        for (i in smooth.indices) {
            val m = smooth[i].toDouble()
            if (m == 0.0) {
                finish(i)
                continue
            }
            if (start >= 0) {
                val sustained = i < smooth.lastIndex && smooth[i + 1] != 0f && abs(smooth[i + 1] - centre) > 0.52
                if (abs(m - centre) > 0.66 && sustained) {
                    finish(i)
                } else if (i - start > 7 && reattack(env, i)) {
                    finish(i)
                    continue
                }
            }
            if (start < 0) {
                start = i
                centre = m
            } else centre += (m - centre) / min(28, i - start + 1)
        }
        finish(smooth.size)
        val minLevel = max(gate, upper * 0.065)
        return notes.filter { it.level >= minLevel && (it.dur >= 0.11 || it.level >= 0.18 * upper) }
    }

    private fun match(distance: Double, width: Double): Double {
        val x = distance / width
        return exp(-0.5 * x * x)
    }

    // 同時比較相鄰起音距離與整段拍點的吻合程度，允許半拍、長音與休止。
    private fun tempo(notes: List<Note>): Pair<Int, Double> {
        if (notes.size < 4) return 90 to 0.0
        val first = notes.first().start
        val weights = DoubleArray(notes.size) { (notes[it].dur / 0.27).coerceIn(0.32, 1.0) }
        val scores = DoubleArray(191)
        var best = 45
        var bestGrid = 0.0
        for (bpm in 45..190) {
            val perSec = bpm / 60.0
            val width = (0.045 * perSec).coerceIn(0.063, 0.138)
            var intervals = 0.0
            var aligned = 0.0
            var total = 0.0
            for (i in 1 until notes.size) {
                val x = (notes[i].start - first) * perSec
                val y = (notes[i].start - notes[i - 1].start) * perSec
                val w = weights[i]
                val off = abs(x - x.roundToInt())
                val half = max(1, (y * 2).roundToInt())
                val emphasis = when {
                    half == 2 -> 1.0
                    half == 1 -> 0.76
                    half % 2 != 0 -> 0.63
                    else -> 0.82
                }
                val dist = abs(y - half / 2.0)
                val quarter = abs(y - max(1, (y * 4).roundToInt()) / 4.0)
                intervals += w * max(emphasis * match(dist, width), 0.35 * match(quarter, width))
                aligned += w * max(match(off, width), 0.73 * match(0.5 - off, width))
                total += w
            }
            val grid = (0.54 * aligned + 0.46 * intervals) / total
            val prior = abs(log2(bpm / 94.0))
            scores[bpm] = grid - 0.15 * prior * prior - 0.16 * max(0.0, prior - 0.48) -
                    0.26 * max(0.0, log2(bpm / 128.0))
            if (bpm == 45 || scores[bpm] > scores[best]) {
                best = bpm
                bestGrid = grid
            }
        }
        var next = Double.NEGATIVE_INFINITY
        for (bpm in 45..190) {
            if (abs(bpm - best) > best * 0.08) next = max(next, scores[bpm])
        }
        val separation = ((scores[best] - next) / 0.22).coerceIn(0.0, 1.0)
        val confidence = ((bestGrid - 0.3) / 0.62).coerceIn(0.0, 1.0) *
                (0.58 + 0.42 * separation) * min(1.0, (notes.size - 2) / 6.0)
        return best to confidence
    }

    private val major = doubleArrayOf(1.0, -1.3, 0.36, -1.2, 0.65, 0.46, -1.2, 0.76, -1.2, 0.37, -1.0, 0.23)
    private val minor = doubleArrayOf(1.0, -1.3, 0.30, 0.65, -1.15, 0.43, -1.3, 0.75, 0.34, -0.95, 0.37, -0.45)

    private fun keyFor(notes: List<Note>): Key {
        var key = Key(0, "major")
        if (notes.isEmpty()) return key
        val profile = DoubleArray(12)
        var weight = 0.0
        for (note in notes) {
            val w = min(2.4, note.dur).pow(0.80)
            profile[pc(note.midi)] += w
            weight += w
        }
        var best = Double.NEGATIVE_INFINITY
        val ending = notes.last()
        for (tonic in 0..11) {
            for (isMajor in booleanArrayOf(true, false)) {
                val factors = if (isMajor) major else minor
                var score = 0.0
                for (i in factors.indices) score += profile[pc(i + tonic)] * factors[i]
                score /= weight
                if (pc(notes.first().midi) == tonic) score += 0.035
                if (pc(ending.midi) == tonic) score += 0.075 * (ending.dur / 0.55).coerceIn(0.3, 1.0)
                if (isMajor) score += 0.016
                if (score > best) {
                    best = score
                    key = Key(tonic, if (isMajor) "major" else "minor")
                }
            }
        }
        return key
    }

    // 大小調候選與其和聲功能。小調同時考慮自然小調與和聲小調的屬和弦。
    private fun palette(tonic: Int, minorKey: Boolean): List<Pair<Chord, Char>> {
        fun option(offset: Int, quality: String, role: Char) = Chord(pc(tonic + offset), quality) to role
        return if (minorKey) listOf(
            option(0, "min", 'T'), option(3, "maj", 'R'), option(5, "min", 'S'),
            option(7, "min", 'M'), option(7, "maj", 'D'), option(8, "maj", 'P'), option(10, "maj", 'V')
        ) else listOf(
            option(0, "maj", 'T'), option(2, "min", 'P'), option(4, "min", 'M'),
            option(5, "maj", 'S'), option(7, "maj", 'D'), option(9, "min", 'R')
        )
    }

    private fun transition(previous: Pair<Chord, Char>, next: Pair<Chord, Char>, atEnd: Boolean, empty: Boolean): Double {
        if (empty) return if (previous === next) 0.3 else -0.4
        if (previous === next) return -0.12
        val step = pc(next.first.root - previous.first.root)
        var score = when (step) {
            5 -> 0.105
            7 -> 0.06
            2, 10 -> 0.043
            else -> 0.01
        }
        val pair = "${previous.second}${next.second}"
        when (pair) {
            "DT", "ST", "SD", "PD", "TR", "RP", "RS", "MR", "VT", "VR" -> score += 0.065
        }
        if (pair == "DT" && atEnd) score += 0.13
        if (step == 0) score -= 0.21
        return score
    }

    private fun fitTable(chord: Chord): DoubleArray {
        val tones = chord.tones
        return DoubleArray(12) { p ->
            val degree = pc(p - chord.root)
            when {
                degree == 0 -> 1.12
                p in tones -> 1.0
                degree == 2 || degree == 9 || degree == 10 ||
                        (degree == 11 && chord.quality == "maj") -> 0.12
                tones.any { pc(p - it) == 1 || pc(it - p) == 1 } -> -0.39
                else -> -0.08
            }
        }
    }

    // 依據旋律重音、持續時間與相鄰和弦銜接，用動態規劃求整段和弦路徑。
    fun plan(a: Analysis, o: Settings): Plan {
        val beat = 60.0 / o.bpm.coerceIn(45, 190)
        val dur = beat * (if (o.meter == 3) 3 else 4)
        val start = a.first + o.pickup * beat + o.offset
        val count = max(1, ceil((a.last - start - min(0.12, beat * 0.19)) / dur).toInt())
        val choices = palette(pc(o.tonic), o.mode == "minor")
        val fits = choices.map { fitTable(it.first) }
        val parents = Array(count) { IntArray(choices.size) }
        var previous = DoubleArray(choices.size)
        var current = DoubleArray(choices.size)
        val weights = DoubleArray(12)
        for (b in 0 until count) {
            val t0 = start + b * dur
            val t1 = t0 + dur
            weights.fill(0.0)
            var sum = 0.0
            for (n in a.notes) {
                val seconds = min(n.end, t1) - max(n.start, t0)
                if (seconds <= 0) continue
                val position = max(0.0, (n.start - t0) / beat)
                val emphasis = when {
                    position < 0.28 -> 1.27
                    abs(position - position.roundToInt()) < 0.14 -> 1.09
                    else -> 1.0
                }
                val w = seconds / beat * emphasis * (if (n.dur < 0.15) 0.54 else 1.0)
                weights[pc(n.midi)] += w
                sum += w
            }
            val atEnd = b == count - 1
            val empty = sum < 0.16
            for (j in choices.indices) {
                var fit = 0.0
                for (p in weights.indices) fit += weights[p] * fits[j][p]
                fit /= max(1.08, sum)
                if (!empty || b == 0) {
                    when (choices[j].second) {
                        'T' -> fit += 0.07 + (if (b == 0) 0.17 else 0.0) + (if (atEnd) 0.20 else 0.0)
                        'S', 'D' -> fit += 0.045
                        'M' -> fit -= 0.046
                    }
                }
                var value = 0.0
                if (b > 0) {
                    value = Double.NEGATIVE_INFINITY
                    for (i in choices.indices) {
                        val v = previous[i] + transition(choices[i], choices[j], atEnd, empty)
                        if (v > value) {
                            parents[b][j] = i
                            value = v
                        }
                    }
                }
                current[j] = fit + value
            }
            val tmp = previous
            previous = current
            current = tmp
        }
        var index = 0
        for (i in choices.indices) if (previous[i] > previous[index]) index = i
        val bars = ArrayList<Bar>(count)
        for (b in count - 1 downTo 0) {
            // 手動和弦只覆蓋指定小節，不影響其他小節的預測結果。
            val override = o.overrides[b]
            val chord = if (override != null && override in 0..23) {
                Chord(override % 12, if (override < 12) "maj" else "min")
            } else choices[index].first
            bars.add(Bar(start + b * dur, dur, chord))
            index = parents[b][index]
        }
        bars.reverse()
        return Plan(bars, beat, start)
    }
}
