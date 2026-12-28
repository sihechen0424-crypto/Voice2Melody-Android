package tw.edu.pu.voice2melody.audio

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

/** 離線伴奏算圖。輸出為 32 kHz、左右交錯的 signed PCM16，不含人聲。 */
object Render {
    private const val SR = Tones.SR

    /** 以 50 ms 的均方根音量排除低於背景門檻的片段，取其餘片段的第 70 百分位。 */
    fun energy(v: FloatArray, rate: Int): Double {
        require(rate > 0)
        if (v.isEmpty()) return .00001
        val n = max(1, (rate * .05).roundToInt())
        val rms = DoubleArray((v.size - 1) / n + 1)
        var pos = 0
        for (window in rms.indices) {
            val end = min(v.size, pos + n)
            var sum = 0.0
            while (pos < end) {
                val x = v[pos++].toDouble()
                sum += x * x
            }
            rms[window] = sqrt(sum / n)
        }
        rms.sort()
        val upper = rms[(rms.size * .95).toInt()]
        val ref = if (upper > 0) upper else rms.last()
        var start = 0
        while (start < rms.size && rms[start] <= ref * .09) start++
        if (start == rms.size) return max(.00001, ref)
        return max(.00001, rms[start + ((rms.size - start) * .7).toInt()])
    }

    fun vocalGain(v: FloatArray, rate: Int): Double = (.152 / energy(v, rate)).coerceIn(.32, 36.0)

    fun render(plan: Plan, a: Analysis, style: String, meter: Int, duration: Double): ShortArray {
        val score = Arrange.score(plan, a, style, meter)
        val size = ceil(max(a.last + 1.4, duration) * SR).toInt()
        val left = FloatArray(size)
        val right = FloatArray(size)
        play(score, style, left, right)
        val target = if (style == "band") .131 else .124
        val gain = min(2.3, target * 2 / (energy(left, SR) + energy(right, SR)))
        val out = ShortArray(size * 2)
        val fadeLength = SR * .29
        for (i in 0 until size) {
            val fade = min(1.0, (size - 1 - i) / fadeLength)
            out[i * 2] = pcm(left[i] * gain / .90, fade)
            out[i * 2 + 1] = pcm(right[i] * gain / .90, fade)
        }
        return out
    }

    private fun level(inst: String) = when (inst) {
        "pad" -> 1.20
        "ep" -> .54
        "bass" -> .86
        "kick" -> 1.05
        "snare" -> .82
        "hat" -> 1.12
        "openhat" -> .66
        "shaker" -> 1.75
        "crash" -> .61
        "tom" -> .85
        else -> 1.0
    }

    private fun release(inst: String) = when (inst) {
        "piano" -> .56
        "guitar" -> .16
        "ep" -> .15
        "bass" -> .063
        "pad" -> .54
        else -> .12
    }

    // 混響輸入只在這一階段有效，完成後即可回收，再配置最終的 PCM16。
    private fun play(events: List<Arrange.Event>, style: String, left: FloatArray, right: FloatArray) {
        val send = FloatArray(left.size)
        var num = 0
        for (event in events) {
            val inst = event.inst
            val variant = when (inst) {
                "guitar", "hat", "shaker", "snare" -> num++ and 1
                else -> 0
            }
            val sample = Tones.sample(inst, event.n, variant)
            val start = (event.time * SR).roundToInt()
            val end = (event.gate * SR).roundToInt()
            val fade = (release(inst) * SR).roundToInt()
            val len = minOf(left.size - start, end + fade, sample.size)
            val gain = event.v * level(inst)
            val pl = sqrt(1 - event.pan)
            val pr = sqrt(1 + event.pan)
            val wet = event.room
            // 拍點校正可將起音移至零之前。從對應的取樣位置進入，勿將整顆音往後推。
            for (j in max(0, -start) until len) {
                val p = start + j
                var z = sample[j] * gain
                if (j > end) {
                    val t = 1 - (j - end).toDouble() / fade
                    z *= t * t
                }
                if (p < 90) z *= p / 90.0
                left[p] = (left[p] + z * pl).toFloat()
                right[p] = (right[p] + z * pr).toFloat()
                send[p] = (send[p] + z * wet).toFloat()
            }
        }
        room(left, right, send, style)
    }

    // 四路延遲以正交回授混響，左右各保留一組不同的早期反射。
    private fun room(left: FloatArray, right: FloatArray, send: FloatArray, style: String) {
        val a = FloatArray(1259)
        val b = FloatArray(1531)
        val c = FloatArray(1907)
        val d = FloatArray(2197)
        var ia = 0
        var ib = 0
        var ic = 0
        var id = 0
        var aa = 0.0
        var bb = 0.0
        var cc = 0.0
        var dd = 0.0
        val f = when (style) {
            "piano" -> .377
            "guitar" -> .305
            else -> .268
        }
        for (i in left.indices) {
            val x = if (i >= 546) send[i - 546].toDouble() else 0.0
            aa += .49 * (a[ia] - aa)
            bb += .51 * (b[ib] - bb)
            cc += .47 * (c[ic] - cc)
            dd += .55 * (d[id] - dd)
            a[ia] = (x + f * (aa + bb + cc + dd)).toFloat()
            b[ib] = (x + f * (aa - bb + cc - dd)).toFloat()
            c[ic] = (x + f * (aa + bb - cc - dd)).toFloat()
            d[id] = (-x + f * (aa - bb - cc + dd)).toFloat()
            if (++ia == a.size) ia = 0
            if (++ib == b.size) ib = 0
            if (++ic == c.size) ic = 0
            if (++id == d.size) id = 0
            val earlyL = if (i >= 797) send[i - 797] * .28 else 0.0
            val earlyR = if (i >= 922) send[i - 922] * .28 else 0.0
            left[i] = (left[i] + ((aa - cc + bb) * .33 + earlyL)).toFloat()
            right[i] = (right[i] + ((cc + bb + dd) * .33 + earlyR)).toFloat()
        }
    }

    // 與網頁版相同的 0.90 * tanh 軟限幅，線性內插節省每秒 64,000 次函數計算。
    private const val RESOLUTION = 2048
    private val curve = DoubleArray(9 * RESOLUTION + 1) { tanh(it.toDouble() / RESOLUTION) }
    private fun pcm(x: Double, fade: Double): Short {
        val t = abs(x) * RESOLUTION
        val i = t.toInt()
        val y = if (i >= curve.lastIndex) 1.0 else curve[i] + (curve[i + 1] - curve[i]) * (t - i)
        val sample = (if (x < 0) -.90 else .90) * y * fade
        return (sample * 32767).roundToInt().toShort()
    }
}
