package tw.edu.pu.voice2melody.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 心聲成曲的本機樂器庫。沿用網頁試唱版的聲學模型及音高，回傳單聲道乾音。
 * 所有樣本均為共用的唯讀資料，編曲端負責止音、力度、聲像及殘響。
 */
object Tones {
    const val SR = 32000
    private const val TAU = PI * 2
    private const val W = TAU / SR
    private const val CACHE_LIMIT = 12 * 1024 * 1024
    private val cache = LinkedHashMap<String, FloatArray>(32, 0.75f, true)
    private var bytes = 0

    private fun frames(sec: Double) = (sec * SR).roundToInt()
    private fun create(sec: Double) = FloatArray(frames(sec))
    private fun hz(m: Int) = 440 * 2.0.pow((m - 69) / 12.0)
    private fun detune(cents: Double) = 2.0.pow(cents / 1200)

    // Xorshift32，保持每次重新混音及兩平台的雜訊序列一致。
    private class Noise(seed: Int) {
        private var x = if (seed == 0) 1 else seed
        operator fun invoke(): Double {
            x = x xor (x shl 13)
            x = x xor (x ushr 17)
            x = x xor (x shl 5)
            return x / 2147483648.0
        }
    }

    // 二階遞迴合成衰減泛音。用 Double 迭代以避免低頻誤差累積。
    private fun partial(y: FloatArray, f: Double, vol: Double, decay: Double, phase: Double = 0.0) {
        if (f > SR * .448 || abs(vol) < .0004) return
        val angle = W * f
        val r = exp(-1 / (decay * SR))
        val c1 = 2 * r * cos(angle)
        val c2 = -r * r
        var a = vol * sin(phase - angle) / r
        var b = vol * sin(phase)
        val end = min(y.size, frames(7.5 * decay))
        for (i in 0 until end) {
            y[i] = (y[i] + b).toFloat()
            val t = c1 * b + c2 * a
            a = b
            b = t
        }
    }

    // 二階帶通噪聲，模擬槌擊、撥弦、響弦或沙鈴。
    private fun brush(
        y: FloatArray, rand: Noise, f: Double, q: Double, gain: Double, decay: Double,
        rise: Double = .0005, offset: Int = 0, grains: Double = 0.0
    ) {
        val w = W * f
        val alpha = sin(w) / (2 * q)
        val k = 1 / (1 + alpha)
        val b = alpha * k
        val c1 = 2 * cos(w) * k
        val c2 = (alpha - 1) * k
        val d = exp(-1 / (decay * SR))
        val attack = exp(-1 / (rise * SR))
        val end = min(y.size, offset + frames(7 * decay))
        var v1 = 0.0
        var v2 = 0.0
        var x1 = 0.0
        var x2 = 0.0
        var level = gain
        var start = 1.0
        var scale = 1.0
        for (i in offset until end) {
            val x = rand()
            val v = b * (x - x2) + c1 * v1 + c2 * v2
            x2 = x1
            x1 = x
            v2 = v1
            v1 = v
            if (grains != 0.0 && (i and 63) == 0) scale = 1 + grains * rand()
            y[i] = (y[i] + v * level * (1 - start) * scale).toFloat()
            level *= d
            start *= attack
        }
    }

    private fun soften(y: FloatArray, seconds: Double) {
        val n = min(y.size, frames(seconds))
        for (i in 0 until n) y[i] = (y[i] * (.5 - .5 * cos(PI * i / n))).toFloat()
    }

    // 琴槌敲擊同音弦，低音區的第二泛音較強，各條弦的調律及衰減時間稍有不同。
    private fun piano(m: Int, v: Int, rand: Noise): FloatArray {
        val y = create(4.6)
        val f = hz(m)
        val body = min(1.81, 1.42 * (220 / f).pow(.32))
        val stiffness = .000085 + .000032 * (f / 235).pow(1.7) + .00008 * (73 / f).pow(2)
        val position = .122 + rand() * .009
        val spread = 1.74 + .94 * rand()
        val cutoff = 3200 - 110 * v
        val bass = ((54 - m) / 20.0).coerceIn(0.0, 1.0)
        for (h in 1..23) {
            if (h * f >= 11800) break
            val frequency = f * h * sqrt(1 + stiffness * (h * h - 1))
            val hit = sin(PI * h * position) / sin(PI * position)
            val amp = hit * h.toDouble().pow(-1.70) / (1 + (frequency / cutoff).pow(2)) *
                (1 + .09 * rand()) * (if (h == 1) 1 - .47 * bass else 1.0)
            val life = body / (1 + .19 * (h - 1) + .010 * h * h) * (1 + .08 * rand())
            val phase = 1.07 * rand() * sqrt(h.toDouble()) + .46 * h
            val near = h < 8 && m > 35
            partial(y, frequency, amp * (if (near) .56 else .81), life, phase)
            if (near) {
                partial(y, frequency * detune(spread), amp * .255, life * 1.18, phase + .51)
                partial(y, frequency * detune(-spread * 1.24), amp * .19, life * 1.11, phase - .77)
            }
            if (h <= 12) partial(y, frequency * 1.0011, amp * (.19 + h * .024), .036, phase + .42)
        }
        soften(y, .005)
        brush(y, rand, 1450.0, .7, .18, .010)
        brush(y, rand, 320.0, 1.2, .33, .016)
        brush(y, rand, 3600.0, .82, .062, .012)
        return y
    }

    private fun resonance(x: Double, at: Int, span: Int) = 1 / (1 + ((x - at) / span).pow(2))

    // 木吉他：以撥弦點控制泛音強弱，分別加入空氣、面板及背板的共鳴。
    private fun guitar(m: Int, v: Int, rand: Noise): FloatArray {
        val y = create(3.35)
        val f = hz(m)
        val position = .203 - .021 * v + rand() * .012
        val life = min(.96, .785 * (170 / f).pow(.22))
        val stiffness = .000042 + .000029 * (f / 360).pow(2)
        for (h in 1..34) {
            if (h * f >= 12300) break
            val frequency = h * f * sqrt(1 + stiffness * (h * h - 1))
            val body = .75 + .38 * resonance(frequency, 104, 19) +
                .65 * resonance(frequency, 199, 32) + .41 * resonance(frequency, 382, 47) +
                .22 * resonance(frequency, 715, 93)
            val pluck = sin(h * PI * position) / sin(PI * position)
            val amp = body * pluck * h.toDouble().pow(-1.11) * (1 + rand() * .11) /
                (1 + (frequency / 5600).pow(2))
            val phase = .27 * h + rand() * .82
            val decay = life / (1 + .195 * (h - 1) + .007 * h * h)
            partial(y, frequency, amp * .81, decay, phase)
            if (h < 7) partial(y, frequency * .99865, amp * .21, decay * 1.3, phase + 1.2)
            partial(y, frequency * 1.004, (amp * .57 + .022 * rand()) * min(1.0, h / 3.0), .042, phase)
        }
        soften(y, .0026)
        brush(y, rand, 2940.0 + 185 * v, 1.28, .52, .01)
        brush(y, rand, 5630.0, .93, .18, .011)
        brush(y, rand, 676.0, 1.08, .32, .018)
        partial(y, 104.0, .095, .063, .05)
        partial(y, 198.0, .145, .053, .05)
        partial(y, 384.0, .088, .026, .05)
        partial(y, 714.0, .045, .019, .05)
        return y
    }

    private fun bass(m: Int, rand: Noise): FloatArray {
        val y = create(3.12)
        val f = hz(m)
        val shape = doubleArrayOf(1.0, .51, .19, -.054, -.13, -.078, -.033, .006, .03, .031, .008)
        shape.forEachIndexed { i, a ->
            val h = i + 1
            val pitch = f * h * sqrt(1 + .000055 * (h * h - 1))
            val phase = .06 * h + .14 * rand()
            partial(y, pitch, a, .96 / (1 + .42 * i), phase)
            partial(y, pitch * 1.012, a * .31, .04, phase + .26)
        }
        soften(y, .006)
        brush(y, rand, 790.0, .84, .22, .012)
        brush(y, rand, 1680.0, 1.3, .102, .008)
        return y
    }

    private fun ep(m: Int, rand: Noise): FloatArray {
        val y = create(4.25)
        val f = hz(m)
        partial(y, f, .87, 1.18)
        partial(y, f * 1.00165, .18, 1.42, .27)
        partial(y, f * 2, .31, .43, .46)
        partial(y, f * 3, .109, .24, -.7)
        partial(y, f * 4, .078, .09, .46)
        partial(y, f * 6.23, .088, .094, .6)
        partial(y, f * 10.64, .024, .053, .05)
        soften(y, .004)
        brush(y, rand, 1140.0, .95, .12, .015)
        return y
    }

    // 弦樂使用週期波表，獨立顫音與音差模擬多件弦樂器合奏。
    private fun pad(m: Int, rand: Noise): FloatArray {
        val y = create(6.0)
        val f = hz(m)
        val period = 1024
        val wave = FloatArray(period + 1)
        for (cents in doubleArrayOf(-7.8, -3.1, 0.0, 3.7, 7.2)) {
            val base = f * detune(cents + .36 * rand())
            wave.fill(0f)
            for (h in 1..11) {
                if (h * f >= 6200) break
                val vol = h.toDouble().pow(-1.18) / (1 + (base * h / 2410).pow(2))
                val gain = vol * (.9 + .1 * rand())
                val phase = PI * rand()
                val step = TAU * h / period
                for (i in 0 until period) wave[i] = (wave[i] + gain * sin(step * i + phase)).toFloat()
            }
            wave[period] = wave[0]
            val speed = base * period / SR
            val vibrato = 2 * cos(W * (4.5 + .47 * rand()))
            val drift = if (cents != 0.0) .0018 else .00084
            val fade = exp(-1.0 / (18 * SR))
            var p = 0.0
            var v1 = 0.0
            var v2 = .00088
            var volume = when {
                cents == 0.0 -> 1.89
                abs(cents) < 5 -> .8
                else -> .52
            }
            for (i in y.indices) {
                val k = p.toInt()
                val a = wave[k].toDouble()
                y[i] = (y[i] + volume * (a + (wave[k + 1] - a) * (p - k))).toFloat()
                p += speed * (1 + drift * v2)
                if (p >= period) p -= period
                val t = vibrato * v2 - v1
                v1 = v2
                v2 = t
                volume *= fade
            }
        }
        var power = 4.0
        for (i in y.indices) {
            val x = y[i].toDouble()
            power += (x * x - power) * .00032
            y[i] = (x / sqrt(.21 + power + .014 * x * x)).toFloat()
        }
        soften(y, .18)
        return y
    }

    private fun sweep(y: FloatArray, f: Double, drop: Double, dropTime: Double, decay: Double, gain: Double) {
        var phase = 0.0
        var pitch = drop * W
        var volume = gain
        val s = exp(-1 / (dropTime * SR))
        val r = exp(-1 / (decay * SR))
        for (i in y.indices) {
            y[i] = (y[i] + volume * sin(phase)).toFloat()
            phase += f * W + pitch
            pitch *= s
            volume *= r
        }
    }

    private fun drum(name: String, m: Int, rand: Noise): FloatArray = when (name) {
        "kick" -> create(.65).also { y ->
            sweep(y, 53.0, 108.0, .023, .144, 1.0)
            sweep(y, 106.0, 214.0, .018, .051, .31)
            brush(y, rand, 2480.0, .84, .67, .006, .00017)
            brush(y, rand, 716.0, 1.14, .42, .013)
        }
        "snare" -> create(.49).also { y ->
            sweep(y, 181 + 3 * rand(), 96.0, .009, .077, .81)
            partial(y, 332.0, .36, .043)
            partial(y, 498.0, .23, .029)
            brush(y, rand, 1650.0, .79, 1.64, .058, .0003)
            brush(y, rand, 4370.0, 1.16, 1.02, .076, .002, 25, .22)
            brush(y, rand, 6880.0, 1.32, .51, .042)
        }
        "tom" -> create(.7).also { y ->
            val f = hz(m)
            sweep(y, f, f * .5, .021, .158, 1.0)
            partial(y, f * 1.53, .43, .096)
            partial(y, f * 2.12, .21, .08)
            brush(y, rand, 1106.0, .84, .73, .012)
        }
        "shaker" -> create(.19).also { y ->
            brush(y, rand, 5950.0, 1.45, .63, .025, .013, 0, .88)
            brush(y, rand, 9220.0, 1.14, .47, .013, .01, 113, .72)
        }
        "crash", "openhat", "hat" -> {
            val crash = name == "crash"
            val open = name == "openhat"
            val y = create(if (crash) 2.3 else if (open) .74 else .16)
            val t = if (crash) .51 else if (open) .145 else .022
            brush(y, rand, 8100.0, 1.22, .91, t * .83, if (crash) .008 else .0007, 0, .08)
            brush(y, rand, 11000.0, 1.89, .56, t * .64)
            brush(y, rand, 4650.0, 1.76, .60, t)
            if (crash) brush(y, rand, 2590.0, 1.45, .63, t * 1.17, .023)
            repeat(if (crash) 26 else 12) {
                partial(y, (if (crash) 5500 else 7400) + rand() * 3570, .044, t * (.77 + .17 * rand()), PI * rand())
            }
            y
        }
        else -> throw IllegalArgumentException("未定義的音色 $name")
    }

    /** 32 kHz 單聲道樣本，峰值 0.94。第一次合成請在背景執行緒進行。 */
    @Synchronized
    fun sample(name: String, midi: Int = 60, variant: Int = 0): FloatArray {
        val v = variant and 1
        val m = when (name) {
            "kick", "snare", "hat", "openhat", "shaker", "crash" -> 60
            else -> midi.coerceIn(16, 105)
        }
        val id = "$name/$m/$v"
        cache[id]?.let { return it }
        require(name.isNotEmpty()) { "請指定樂器音色" }
        val rand = Noise(((m + 19) * 0x4f717de7) xor ((v + 1) * 0x63d83595) xor name[0].code)
        val y = when (name) {
            "piano" -> piano(m, v, rand)
            "guitar" -> guitar(m, v, rand)
            "bass" -> bass(m, rand)
            "ep" -> ep(m, rand)
            "pad" -> pad(m, rand)
            else -> drum(name, m, rand)
        }
        val fade = frames(if (name == "pad") .19 else .025)
        for (i in 0 until fade) {
            val j = y.lastIndex - i
            y[j] = (y[j] * (.5 - .5 * cos(PI * i / fade))).toFloat()
        }
        var peak = .0001
        for (x in y) peak = max(peak, abs(x.toDouble()))
        val gain = .94 / peak
        for (i in y.indices) y[i] = (y[i] * gain).toFloat()

        // 按實際記憶體用量淘汰最久未使用的音色。
        val cost = y.size * Float.SIZE_BYTES
        while (bytes + cost > CACHE_LIMIT && cache.isNotEmpty()) {
            val entries = cache.values.iterator()
            bytes -= entries.next().size * Float.SIZE_BYTES
            entries.remove()
        }
        cache[id] = y
        bytes += cost
        return y
    }

    @Synchronized
    fun clear() {
        cache.clear()
        bytes = 0
    }
}
