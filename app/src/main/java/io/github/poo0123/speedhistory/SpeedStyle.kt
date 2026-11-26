package io.github.poo0123.speedhistory

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import java.util.Locale

/** 速度の色分け・表示形式・地図マーカー画像 */
object SpeedStyle {
    private const val RED = 0xFFE53935.toInt()
    private const val ORANGE = 0xFFFB8C00.toInt()
    private const val YELLOW = 0xFFFBC02D.toInt()
    private const val LIGHT_GREEN = 0xFF7CB342.toInt()
    private const val GREEN = 0xFF2E7D32.toInt()

    data class Band(val label: String, val color: Int)

    fun bands(metric: Metric): List<Band> = when (metric) {
        Metric.PING -> listOf(
            Band("〜20 ms", GREEN), Band("20〜40 ms", LIGHT_GREEN), Band("40〜80 ms", YELLOW),
            Band("80〜150 ms", ORANGE), Band("150 ms〜", RED)
        )
        else -> listOf(
            Band("300 Mbps〜", GREEN), Band("100〜300", LIGHT_GREEN), Band("30〜100", YELLOW),
            Band("10〜30", ORANGE), Band("〜10 Mbps", RED)
        )
    }

    fun color(metric: Metric, v: Double): Int = when (metric) {
        Metric.PING -> when {
            v < 20 -> GREEN; v < 40 -> LIGHT_GREEN; v < 80 -> YELLOW; v < 150 -> ORANGE; else -> RED
        }
        else -> when {
            v >= 300 -> GREEN; v >= 100 -> LIGHT_GREEN; v >= 30 -> YELLOW; v >= 10 -> ORANGE; else -> RED
        }
    }

    fun fmt(v: Double): String = when {
        v.isNaN() -> "—"
        v < 10 -> String.format(Locale.US, "%.1f", v)
        else -> String.format(Locale.US, "%.0f", v)
    }

    /** 速度の色の上に載せる文字色（黄色の上だけ黒） */
    fun textOn(color: Int): Int = if (color == YELLOW) Color.BLACK else Color.WHITE

    // ------------------------------------------------------------ キャリアのラベル

    data class CarrierTag(val label: String, val color: Int)

    /** 地図マーカー左端に付けるキャリアの短いラベルと色（速度の色と混同しにくい濃い色） */
    fun carrierTag(carrier: String): CarrierTag = when (carrier) {
        CarrierGuess.DOCOMO -> CarrierTag("d", 0xFFC2185B.toInt())       // 濃いピンク
        CarrierGuess.KDDI -> CarrierTag("au", 0xFFE65100.toInt())        // 濃いオレンジ
        CarrierGuess.RAKUTEN -> CarrierTag("楽", 0xFF7B1FA2.toInt())      // 紫
        CarrierGuess.SOFTBANK -> CarrierTag("SB", 0xFF546E7A.toInt())    // 青灰
        CarrierGuess.WIFI -> CarrierTag("Wi", 0xFF1565C0.toInt())        // 青
        "povo" -> CarrierTag("po", 0xFF9E7C00.toInt())                   // 暗い黄（ライト・ダークどちらの背景でも見える）
        "UQ mobile" -> CarrierTag("UQ", 0xFFD81B60.toInt())
        "ahamo" -> CarrierTag("ah", 0xFF00897B.toInt())
        "irumo" -> CarrierTag("ir", 0xFFAD1457.toInt())
        "eximo" -> CarrierTag("ex", 0xFF880E4F.toInt())
        "LINEMO" -> CarrierTag("LM", 0xFF00A040.toInt())
        "Y!mobile" -> CarrierTag("Y!", 0xFFB71C1C.toInt())
        else -> CarrierTag(carrier.take(2).ifBlank { "?" }, 0xFF616161.toInt())
    }

    private fun boldPaint(sizePx: Float, color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sizePx
        typeface = Typeface.DEFAULT_BOLD
        this.color = color
        textAlign = Paint.Align.CENTER
    }

    /** 凡例用：キャリアのラベル（角丸の小さな札） */
    fun carrierBadge(context: Context, label: String, color: Int): BitmapDrawable {
        val d = context.resources.displayMetrics.density
        val p = boldPaint(10 * d, Color.WHITE)
        val h = 16 * d
        val w = maxOf(p.measureText(label) + 8 * d, h)
        val bmp = Bitmap.createBitmap(w.toInt(), h.toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawRoundRect(RectF(0f, 0f, w, h), 4 * d, 4 * d, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color })
        c.drawText(label, w / 2, h / 2 - (p.descent() + p.ascent()) / 2, p)
        return BitmapDrawable(context.resources, bmp)
    }

    // ------------------------------------------------------------ 地図マーカー

    private val cache = HashMap<String, BitmapDrawable>()

    /**
     * 地図用：数値入りの角丸の吹き出し（下に小さな三角）。
     * carrier を渡すと左端にキャリアのラベルを付ける。
     */
    fun markerIcon(context: Context, metric: Metric, value: Double, carrier: String? = null): BitmapDrawable {
        val text = fmt(value)
        val bg = color(metric, value)
        val tag = carrier?.let { carrierTag(it) }
        val key = "$text|$bg|${tag?.label}|${tag?.color}"
        cache[key]?.let { return it }
        val d = context.resources.displayMetrics.density
        val textPaint = boldPaint(13 * d, textOn(bg))
        val tagPaint = boldPaint(11 * d, Color.WHITE)
        val padH = 7 * d
        val h = 22 * d
        val tail = 6 * d
        val stroke = 1.5f * d
        val tagW = tag?.let { maxOf(tagPaint.measureText(it.label) + 8 * d, h) } ?: 0f
        val valueW = maxOf(textPaint.measureText(text) + padH * 2, h)
        val w = tagW + valueW
        val bmp = Bitmap.createBitmap((w + stroke * 2).toInt(), (h + tail + stroke * 2).toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val rect = RectF(stroke, stroke, stroke + w, stroke + h)
        val path = Path().apply {
            addRoundRect(rect, h / 2, h / 2, Path.Direction.CW)
            moveTo(rect.centerX() - tail, rect.bottom - 1)
            lineTo(rect.centerX(), rect.bottom + tail)
            lineTo(rect.centerX() + tail, rect.bottom - 1)
            close()
        }
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bg })
        if (tag != null) {
            // 左端をキャリア色で塗る（吹き出しの形で切り抜く）
            c.save()
            c.clipPath(path)
            c.drawRect(RectF(rect.left, rect.top, rect.left + tagW, rect.bottom), Paint(Paint.ANTI_ALIAS_FLAG).apply { color = tag.color })
            c.restore()
            c.drawText(tag.label, rect.left + tagW / 2 + 1.5f * d, rect.centerY() - (tagPaint.descent() + tagPaint.ascent()) / 2, tagPaint)
        }
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = stroke; color = Color.WHITE
        })
        val y = rect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2
        c.drawText(text, rect.left + tagW + valueW / 2, y, textPaint)
        return BitmapDrawable(context.resources, bmp).also { cache[key] = it }
    }
}
