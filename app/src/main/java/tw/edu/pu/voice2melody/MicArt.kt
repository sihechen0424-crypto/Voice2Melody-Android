package tw.edu.pu.voice2melody

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.View
import kotlin.math.min

/** 首頁的靜態插圖。錄音時的實際音量由 Wave 顯示。 */
class MicArt(context: Context) : View(context) {
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val path = Path()
    private val outline = 0x0C1C30
    private val cream = 0xFFF4DA
    private val mint = 0x68DACB
    private val gold = 0xFFD377
    private val salmon = 0xFF9073
    private val lacquer = LinearGradient(
        -37f, 0f, 37f, 0f,
        intArrayOf(0xFFFF7756.toInt(), 0xFFFFAD82.toInt(), 0xFFFF8263.toInt(), 0xFFD84935.toInt()),
        floatArrayOf(0f, .18f, .75f, 1f), Shader.TileMode.CLAMP
    )
    private val enamel = LinearGradient(
        -38f, 0f, 38f, 0f,
        intArrayOf(0xFFFFC96E.toInt(), 0xFFFFF4D5.toInt(), 0xFFFFDB8D.toInt(), 0xFFE99342.toInt()),
        floatArrayOf(0f, .21f, .74f, 1f), Shader.TileMode.CLAMP
    )
    private val levels = intArrayOf(5, 11, 19, 9, 15, 7, 3)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable = false
        isClickable = false
    }

    private fun paint(rgb: Int, stroke: Float = 0f, shade: Shader? = null): Paint {
        pen.color = rgb or Color.BLACK
        pen.shader = shade
        pen.style = if (stroke > 0f) Paint.Style.STROKE else Paint.Style.FILL
        pen.strokeWidth = stroke
        return pen
    }

    private fun Canvas.line(x: Float, y: Float, x2: Float, y2: Float, width: Float, rgb: Int) =
        drawLine(x, y, x2, y2, paint(rgb, width))

    private fun Canvas.spark(x: Float, y: Float, r: Float, rgb: Int) {
        path.rewind()
        path.moveTo(x, y - r)
        path.quadTo(x + 1, y - 1, x + r * .75f, y)
        path.quadTo(x + 1, y + 1, x, y + r)
        path.quadTo(x - 1, y + 1, x - r * .75f, y)
        path.quadTo(x - 1, y - 1, x, y - r)
        drawPath(path, paint(rgb))
    }

    private fun Canvas.note(x: Float, y: Float, angle: Float, rgb: Int) {
        save()
        translate(x, y)
        rotate(angle)
        line(0f, 0f, 0f, -17f, 3.5f, rgb)
        path.rewind()
        path.moveTo(0f, -17f)
        path.cubicTo(1f, -13f, 10f, -15f, 8f, -8f)
        drawPath(path, paint(rgb, 3.5f))
        rotate(-23f)
        drawOval(-9f, -4f, 1.5f, 4f, paint(rgb))
        restore()
    }

    private fun Canvas.decor() {
        for (side in intArrayOf(-1, 1)) {
            for (i in levels.indices) {
                val x = side * (73f + i * 7f)
                val a = levels[i].toFloat()
                line(x, 78f - a, x, 78f + a, 4f, when (i) {
                    0, 4 -> mint
                    1, 3 -> 0xFFF0C6
                    2 -> salmon
                    else -> 0x408D99
                })
            }
        }
        note(-78f, 44f, -15f, gold)
        note(95f, 137f, 13f, mint)
        spark(78f, 30f, 12f, cream)
        spark(-84f, 125f, 10f, mint)
        spark(108f, 53f, 5f, gold)
        spark(-55f, 148f, 5f, cream)
        drawCircle(-104f, 49f, 2.3f, paint(salmon))
        drawCircle(-60f, 19f, 2f, paint(mint))
        drawCircle(64f, 132f, 2.7f, paint(gold))
        drawCircle(99f, 21f, 2f, paint(mint))
    }

    override fun onDraw(canvas: Canvas) = with(canvas) {
        super.onDraw(canvas)
        val factor = min(height / 178f, width / 208f)
        if (factor <= 0f) return@with
        save()
        translate(width / 2f, (height - 178f * factor) * .5f)
        scale(factor, factor)
        save()
        scale((width / factor / 270f).coerceIn(.83f, 1.22f), 1f)
        decor()
        restore()

        // 底座、支柱與環形麥克風架。
        drawOval(-53f, 159f, 53f, 174f, paint(0x0B1F31))
        drawRoundRect(-9f, 128f, 9f, 158f, 4f, 4f, paint(cream))
        drawRoundRect(-9f, 128f, 9f, 158f, 4f, 4f, paint(outline, 3f))
        line(4f, 134f, 4f, 150f, 5f, 0xE49448)
        drawRoundRect(-13f, 142f, 13f, 159f, 5f, 5f, paint(gold))
        drawRoundRect(-13f, 142f, 13f, 159f, 5f, 5f, paint(outline, 3f))
        drawRoundRect(-36f, 152f, 36f, 168f, 8f, 8f, paint(gold, shade = enamel))
        line(-30f, 163f, 30f, 163f, 5f, 0xE79345)
        line(-27f, 156f, 4f, 156f, 2.5f, cream)
        drawRoundRect(-36f, 152f, 36f, 168f, 8f, 8f, paint(outline, 3.4f))
        path.rewind()
        path.moveTo(-47f, 73f)
        path.lineTo(-47f, 86f)
        path.cubicTo(-47f, 148f, 47f, 148f, 47f, 86f)
        path.lineTo(47f, 73f)
        drawPath(path, paint(outline, 14f))
        drawPath(path, paint(gold, 8f, enamel))
        drawArc(-47f, 40f, 47f, 132f, 126f, 45f, false, paint(cream, 2.7f))

        // 兩片壓鑄外殼共用剪裁輪廓。
        path.rewind()
        path.addRoundRect(-37f, 9f, 37f, 117f, 33f, 33f, Path.Direction.CW)
        save()
        clipPath(path)
        drawRect(-37f, 9f, 37f, 117f, paint(salmon, shade = lacquer))
        drawRect(-37f, 9f, 37f, 72f, paint(gold, shade = enamel))
        drawArc(-30f, 15f, 19f, 60f, 197f, 69f, false, paint(0xFFFFEE, 3.5f))
        line(-30f, 80f, -30f, 88f, 3.5f, 0xFFCEA4)
        drawArc(-36f, 44f, 34f, 114f, 23f, 77f, false, paint(0xBC4936, 3.4f))
        restore()
        drawPath(path, paint(outline, 3.5f))
        for (row in 0..4) {
            val y = 28f + row * 8.5f
            val end = when (row) { 0 -> 18f; 1 -> 24f; else -> 26f }
            line(-end, y, -6f, y, 4.5f, 0x263B50)
            line(6f, y, end, y, 4.5f, 0x263B50)
        }
        drawRoundRect(-39f, 69f, 39f, 77f, 3f, 3f, paint(cream))
        drawRoundRect(-39f, 69f, 39f, 77f, 3f, 3f, paint(outline, 2.8f))
        for (side in intArrayOf(-1, 1)) {
            val x = side * 46f
            drawCircle(x, 73f, 10.5f, paint(outline))
            drawCircle(x, 73f, 7.5f, paint(mint))
            line(x - 2.5f, 75.5f, x + 2.5f, 70.5f, 2.6f, 0x12656D)
        }

        // 把品牌的聲波圖案縮成前方的搪瓷徽章。
        drawCircle(0f, 94f, 12f, paint(outline))
        drawCircle(0f, 94f, 10f, paint(cream))
        drawCircle(0f, 94f, 8f, paint(0x167780))
        line(-4f, 93f, -4f, 95f, 2f, cream)
        line(0f, 90f, 0f, 98f, 2f, cream)
        line(4f, 92f, 4f, 96f, 2f, cream)
        restore()
    }
}
