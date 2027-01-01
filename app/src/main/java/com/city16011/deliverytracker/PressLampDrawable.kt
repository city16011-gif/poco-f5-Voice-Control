package com.city16011.deliverytracker

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * 原色漸層常駐；只有按鈕進入 pressed 狀態時才疊加由上往下擴散的檯燈光束。
 */
internal class PressLampDrawable(
    private val startColor: Int,
    private val endColor: Int,
    private val beamColor: Int,
    private val verticalBaseGradient: Boolean = false
) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var pressed = false
    private var drawableAlpha = 255
    private var drawableColorFilter: android.graphics.ColorFilter? = null

    override fun draw(canvas: Canvas) {
        val rect = RectF(bounds)
        if (rect.width() <= 0f || rect.height() <= 0f) return
        val radius = rect.height() / 2f

        paint.alpha = drawableAlpha
        paint.colorFilter = drawableColorFilter
        paint.shader = if (verticalBaseGradient) {
            LinearGradient(
                rect.centerX(), rect.top, rect.centerX(), rect.bottom,
                startColor, endColor, Shader.TileMode.CLAMP
            )
        } else {
            LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
                startColor, endColor, Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(rect, radius, radius, paint)
        paint.shader = null

        val save = canvas.save()
        val clip = Path().apply {
            addRoundRect(rect, radius, radius, Path.Direction.CW)
        }
        canvas.clipPath(clip)

        drawBeamLayer(canvas, rect, 0.17f, 0.49f, 42)
        drawBeamLayer(canvas, rect, 0.11f, 0.38f, 58)
        drawBeamLayer(canvas, rect, 0.045f, 0.23f, 78)

        canvas.restoreToCount(save)
        paint.shader = null
    }

    private fun drawBeamLayer(
        canvas: Canvas,
        rect: RectF,
        topHalfWidth: Float,
        bottomHalfWidth: Float,
        peakAlpha: Int
    ) {
        val centerX = rect.centerX()
        val beam = Path().apply {
            moveTo(centerX - rect.width() * topHalfWidth, rect.top)
            lineTo(centerX + rect.width() * topHalfWidth, rect.top)
            lineTo(centerX + rect.width() * bottomHalfWidth, rect.bottom)
            lineTo(centerX - rect.width() * bottomHalfWidth, rect.bottom)
            close()
        }
        paint.alpha = drawableAlpha
        paint.colorFilter = drawableColorFilter
        paint.shader = LinearGradient(
            centerX, rect.top, centerX, rect.bottom,
            intArrayOf(
                withBeamAlpha(0),
                withBeamAlpha(peakAlpha),
                withBeamAlpha(peakAlpha / 3),
                withBeamAlpha(0)
            ),
            floatArrayOf(0f, 0.48f, 0.82f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(beam, paint)
        paint.shader = null
    }

    private fun withBeamAlpha(alpha: Int): Int = Color.argb(
        alpha * drawableAlpha / 255,
        Color.red(beamColor),
        Color.green(beamColor),
        Color.blue(beamColor)
    )

    override fun onStateChange(state: IntArray): Boolean {
        val nextPressed = state.contains(android.R.attr.state_pressed)
        if (pressed == nextPressed) return false
        pressed = nextPressed
        invalidateSelf()
        return true
    }

    override fun isStateful(): Boolean = true

    override fun setAlpha(alpha: Int) {
        drawableAlpha = alpha.coerceIn(0, 255)
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        drawableColorFilter = colorFilter
        invalidateSelf()
    }

    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}


/**
 * 常駐檯燈效果：保留按鈕原本的上下底色，只加上緣燈線與框內向下淡出的光束。
 */
internal class MetricActionLampDrawable(
    private val startColor: Int,
    private val endColor: Int,
    private val lampColor: Int,
    private val density: Float
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var drawableAlpha = 255
    private var drawableColorFilter: android.graphics.ColorFilter? = null

    override fun draw(canvas: Canvas) {
        val rect = RectF(bounds)
        if (rect.width() <= 0f || rect.height() <= 0f) return
        val radius = rect.height() / 2f

        // 原本紅／橘／綠配色仍作為底色，只改成由上往下的受光呈現。
        paint.alpha = drawableAlpha
        paint.colorFilter = drawableColorFilter
        paint.shader = LinearGradient(
            rect.centerX(), rect.top, rect.centerX(), rect.bottom,
            startColor, endColor, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, paint)

        val save = canvas.save()
        canvas.clipPath(Path().apply {
            addRoundRect(rect, radius, radius, Path.Direction.CW)
        })

        // 光束橫向覆蓋整顆膠囊，不做窄束，底部保留可見的同色受光。
        paint.shader = LinearGradient(
            rect.left, rect.top, rect.left, rect.bottom,
            intArrayOf(
                withLampAlpha(150),
                withLampAlpha(112),
                withLampAlpha(72),
                withLampAlpha(34)
            ),
            floatArrayOf(0f, 0.38f, 0.76f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, paint)

        // 上緣完整燈線，清楚可見；文字由按鈕本身繪製在背景上方。
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = maxOf(2.5f * density, rect.height() * 0.075f)
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = lampColor
        paint.alpha = drawableAlpha
        canvas.drawLine(
            rect.left + radius * 0.55f,
            rect.top + paint.strokeWidth / 2f,
            rect.right - radius * 0.55f,
            rect.top + paint.strokeWidth / 2f,
            paint
        )
        paint.style = Paint.Style.FILL
        canvas.restoreToCount(save)
        paint.shader = null
        paint.colorFilter = null
    }

    private fun withLampAlpha(alpha: Int): Int = Color.argb(
        alpha * drawableAlpha / 255,
        Color.red(lampColor),
        Color.green(lampColor),
        Color.blue(lampColor)
    )

    override fun setAlpha(alpha: Int) {
        drawableAlpha = alpha.coerceIn(0, 255)
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        drawableColorFilter = colorFilter
        invalidateSelf()
    }

    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
