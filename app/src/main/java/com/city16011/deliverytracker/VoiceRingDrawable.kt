package com.city16011.deliverytracker

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable

internal class VoiceRingDrawable(
    private val density: Float
) : Drawable() {
    var voiceMode: Boolean = false
        set(value) {
            field = value
            invalidateSelf()
        }

    var breathPhase: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidateSelf()
        }

    private val innerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val goldBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        color = Color.rgb(229, 184, 75)
    }
    private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.8f * density
        strokeCap = Paint.Cap.ROUND
        color = Color.rgb(42, 139, 255)
    }

    override fun draw(canvas: Canvas) {
        if (!voiceMode) return
        val b = bounds
        val size = minOf(b.width(), b.height()).toFloat()
        if (size <= 0f) return

        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val borderRadius = size * 0.275f
        val glowRadius = size * 0.39f
        val glowAlpha = (42 + 48 * breathPhase).toInt().coerceIn(0, 255)

        innerGlowPaint.shader = RadialGradient(
            cx, cy, glowRadius,
            intArrayOf(
                Color.argb(glowAlpha, 20, 112, 255),
                Color.argb((glowAlpha * 0.42f).toInt(), 15, 91, 235),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, glowRadius, innerGlowPaint)
        innerGlowPaint.shader = null

        val ringBase = size * 0.315f
        val ringGap = size * 0.052f
        for (i in 0..2) {
            val phase = (breathPhase + i * 0.22f) % 1f
            val radius = ringBase + i * ringGap + phase * size * 0.012f
            val alpha = (105 + 125 * (1f - phase)).toInt().coerceIn(0, 230)
            outerRingPaint.alpha = alpha
            canvas.drawCircle(cx, cy, radius, outerRingPaint)
        }
        outerRingPaint.alpha = 255

        goldBorderPaint.alpha = 255
        canvas.drawCircle(cx, cy, borderRadius, goldBorderPaint)
    }

    override fun setAlpha(alpha: Int) {
        innerGlowPaint.alpha = alpha
        goldBorderPaint.alpha = alpha
        outerRingPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        innerGlowPaint.colorFilter = colorFilter
        goldBorderPaint.colorFilter = colorFilter
        outerRingPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
