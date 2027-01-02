package com.example.tradebot

import android.content.Context
import android.graphics.*
import android.view.View

// Line chart of recent prices, with the buy, sell and stop levels drawn across it.
class Chart(context: Context, private val prices: List<Float>, private val levels: List<Pair<String, Float>>) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 4f; textSize = 32f }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), 700)

    private var picked = -1

    // Tap or drag to read the price at that point.
    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (prices.size < 2) return false
        parent?.requestDisallowInterceptTouchEvent(true)
        val step = (width - 40f) / (prices.size - 1)
        picked = ((event.x - 20f) / step + 0.5f).toInt().coerceIn(0, prices.size - 1)
        invalidate()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val all = prices + levels.map { it.second }
        var low = all.minOrNull() ?: return
        var high = all.maxOrNull() ?: return
        if (high == low) { high *= 1.001f; low *= 0.999f }
        fun y(v: Float) = 50f + (high - v) / (high - low) * (height - 100f)
        for ((name, v) in levels) {
            paint.color = when (name) { "Buy" -> Color.GREEN; "Sell" -> Color.YELLOW; else -> Color.RED }
            canvas.drawLine(20f, y(v), width - 20f, y(v), paint)
            canvas.drawText("$name ${plain("$v")}", 20f, y(v) - 8f, paint)
        }
        paint.color = Color.CYAN
        val step = (width - 40f) / maxOf(prices.size - 1, 1)
        for (i in 1 until prices.size) {
            canvas.drawLine(20f + (i - 1) * step, y(prices[i - 1]), 20f + i * step, y(prices[i]), paint)
        }
        if (picked in prices.indices) {
            val x = 20f + picked * step
            paint.color = Color.WHITE
            canvas.drawLine(x, 40f, x, height - 20f, paint)
            canvas.drawCircle(x, y(prices[picked]), 10f, paint)
            val hours = 24f * (prices.size - 1 - picked) / maxOf(prices.size - 1, 1)
            val label = "${plain("${prices[picked]}")}  (${"%.1f".format(hours)} h ago)"
            canvas.drawText(label, (x - paint.measureText(label) / 2).coerceIn(0f, maxOf(0f, width - paint.measureText(label))), 32f, paint)
        }
    }
}

// 2.6E-5 -> 0.000026. Text that isn't a number is left as it is.
fun plain(s: String): String = s.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString() ?: s
