package dev.claudedrive

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import kotlin.math.PI
import kotlin.math.sin

/** The floating button: a clay orb whose rings show what Claude is doing. */
class OrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    enum class State { IDLE, LISTENING, THINKING, SPEAKING }

    var state: State = State.IDLE
        set(value) {
            field = value
            dimmed = false
            level = 0f
            invalidate()
        }

    /** Dims the idle orb so it stays out of the way. */
    var dimmed = false
        set(value) {
            field = value
            invalidate()
        }

    private var level = 0f
    private var phase = 0f
    private val density = resources.displayMetrics.density
    private val clay = ContextCompat.getColor(context, R.color.clay)
    private val onClay = ContextCompat.getColor(context, R.color.on_clay)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = clay }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = clay }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * density
        color = clay
    }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4 * density
        color = Color.argb(46, 240, 165, 133)
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4 * density
        strokeCap = Paint.Cap.ROUND
        color = clay
    }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(90, 0, 0, 0) }
    private val arcBounds = RectF()

    private val mic: Drawable = icon(R.drawable.ic_mic)
    private val stop: Drawable = icon(R.drawable.ic_stop)
    private val speaker: Drawable = icon(R.drawable.ic_speaker)

    private val ticker = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1000
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { invalidate() }
    }

    fun setLevel(rmsDb: Float) {
        level = ((rmsDb + 2f) / 12f).coerceIn(0f, 1f)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ticker.start()
    }

    override fun onDetachedFromWindow() {
        ticker.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        phase = (SystemClock.uptimeMillis() % 3_600_000L) / 1000f
        val cx = width / 2f
        val cy = height / 2f
        val maxR = minOf(width, height) / 2f
        val orbR = maxR * 0.77f

        when (state) {
            State.IDLE -> {
                val t = wave(3.2f)
                halo.alpha = ((0.30f + 0.25f * t) * 255 * if (dimmed) 0.6f else 1f).toInt()
                canvas.drawCircle(cx, cy, orbR * (1f + 0.1f * t), halo)
            }
            State.LISTENING -> for (offset in listOf(0f, 0.5f)) {
                val p = ((phase / 1.3f) + offset) % 1f
                ring.alpha = ((1f - p) * 190).toInt()
                canvas.drawCircle(cx, cy, orbR + (maxR - orbR) * p * 1.05f, ring)
            }
            State.THINKING -> {
                val r = orbR + (maxR - orbR) * 0.55f
                canvas.drawCircle(cx, cy, r, track)
                arcBounds.set(cx - r, cy - r, cx + r, cy + r)
                canvas.drawArc(arcBounds, (phase * 330f) % 360f, 90f, false, arc)
            }
            State.SPEAKING -> {
                val t = wave(0.8f)
                halo.alpha = ((0.35f + 0.3f * t) * 255).toInt()
                canvas.drawCircle(cx, cy, orbR * (1.04f + 0.14f * t), halo)
            }
        }

        val scale = if (state == State.LISTENING) 1f + 0.06f * level else 1f
        canvas.drawCircle(cx, cy + 4 * density, orbR * scale, shadow)
        fill.alpha = if (state == State.IDLE && dimmed) 180 else 255
        canvas.drawCircle(cx, cy, orbR * scale, fill)

        val glyph = when (state) {
            State.IDLE -> mic
            State.LISTENING, State.THINKING -> stop
            State.SPEAKING -> speaker
        }
        val g = (orbR * if (glyph === stop) 0.62f else 0.8f).toInt()
        glyph.setBounds((cx - g / 2).toInt(), (cy - g / 2).toInt(), (cx + g / 2).toInt(), (cy + g / 2).toInt())
        glyph.draw(canvas)
    }

    private fun wave(periodSec: Float) = ((sin(2 * PI * phase / periodSec) + 1) / 2).toFloat()

    private fun icon(res: Int): Drawable =
        ContextCompat.getDrawable(context, res)!!.mutate().apply { setTint(onClay) }
}
