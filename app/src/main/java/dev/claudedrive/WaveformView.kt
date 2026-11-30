package dev.claudedrive

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat

/** Bars that follow the microphone level while Claude listens. */
class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val bars = FloatArray(20) { 0.15f }
    private var head = 0
    private val density = resources.displayMetrics.density
    private val strong = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.clay)
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 4 * density
    }
    private val soft = Paint(strong).apply { color = ContextCompat.getColor(context, R.color.clay_soft) }

    fun setLevel(rmsDb: Float) {
        bars[head] = ((rmsDb + 2f) / 12f).coerceIn(0.12f, 1f)
        head = (head + 1) % bars.size
        invalidate()
    }

    fun reset() {
        bars.fill(0.15f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val step = width / bars.size.toFloat()
        val mid = height / 2f
        for (i in bars.indices) {
            val v = bars[(head + i) % bars.size]
            val half = (height / 2f - strong.strokeWidth) * v
            val x = step * i + step / 2
            canvas.drawLine(x, mid - half, x, mid + half, if (i % 3 == 0) soft else strong)
        }
    }
}
