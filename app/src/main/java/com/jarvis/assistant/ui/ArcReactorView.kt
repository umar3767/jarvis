package com.jarvis.assistant.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.PowerManager
import android.util.AttributeSet
import android.view.View
import android.view.animation.PathInterpolator
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/** GALLERY, design/reference.html art(2), in its original 200 × 200 coordinate system. */
class ArcReactorView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    enum class Mode { OFF, IDLE, LISTENING, WORKING, SPEAKING }
    var mode = Mode.OFF
        set(value) { if (field != value) { field = value; updateMotion() } }
    var animate = true
        set(value) { if (field != value) { field = value; updateMotion() } }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val pulse = ValueAnimator.ofFloat(1f, 1.055f).apply {
        duration = 1100
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        interpolator = PathInterpolator(.42f, 0f, .58f, 1f)
        addUpdateListener { invalidate() }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updateMotion(isVisible)
    }

    override fun onDetachedFromWindow() {
        pulse.cancel()
        super.onDetachedFromWindow()
    }

    private fun updateMotion(visible: Boolean = isShown && windowVisibility == VISIBLE) {
        val active = mode == Mode.LISTENING || mode == Mode.WORKING || mode == Mode.SPEAKING
        val play = visible && active && animate && ValueAnimator.areAnimatorsEnabled() &&
            context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == false
        if (play && !pulse.isStarted) pulse.start()
        if (!play) pulse.cancel()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val zoom = if (pulse.isStarted) pulse.animatedValue as? Float ?: 1f else 1f
        val scale = min(width, height) * zoom / 200f
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        canvas.scale(scale, scale)
        canvas.translate(-100f, -100f)
        stroke.strokeWidth = 1.3f
        stroke.color = 0xff292e28.toInt()
        canvas.drawLines(ink, stroke)
        stroke.color = 0xff79886d.toInt()
        canvas.drawLines(sage, stroke)
        stroke.strokeWidth = 1f
        stroke.color = 0xff999999.toInt()
        canvas.drawLines(marks, stroke)
        canvas.restore()
    }

    private companion object {
        private fun lines(accent: Boolean): FloatArray {
            val result = FloatArray(4 * if (accent) 8 else 31)
            var i = 0
            for (j in 0 until 39) {
                if ((j % 5 == 0) != accent) continue
                val d = (j - 19) / 10.0
                val height = (3 + 58 * exp(-d * d) * abs(sin(j * .62))).toFloat()
                val x = 13f + j * 4.6f
                result[i++] = x
                result[i++] = 100 - height
                result[i++] = x
                result[i++] = 100 + height
            }
            return result
        }
        val ink = lines(false)
        val sage = lines(true)
        val marks = floatArrayOf(10f,25f,18f,25f,14f,21f,14f,29f,182f,175f,190f,175f,186f,171f,186f,179f)
    }
}
