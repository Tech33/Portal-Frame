package com.portalhacks.frame

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Renders a square album cover with an authentic iPod Cover Flow projected floor reflection
 * directly beneath it. Shares the caller's existing Bitmap reference with zero extra Bitmap allocations
 * and uses pre-allocated Paint/Path/Shader instances for 300-day memory stability.
 */
class CoverFlowArtView(
    context: Context,
    private val cornerRadiusDp: Float = 8f,
    private val reflectionRatio: Float = 0.25f,
    private val sideShadeAlpha: Int = 0,
) : View(context) {

    private val density = context.resources.displayMetrics.density
    private val cornerPx = cornerRadiusDp * density
    private val reflGapPx = 3f * density

    private var bitmap: Bitmap? = null
    private var placeholderDrawable: Drawable? = null

    private val srcRect = Rect()
    private val artBounds = RectF()
    private val clipPath = Path()
    private val placeholderBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x2EFFFFFF
    }
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = (sideShadeAlpha.coerceIn(0, 220) shl 24)
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0x38FFFFFF
    }
    private val reflMaskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }

    private var cachedMaskH = -1f
    private var cachedMaskTop = -1f

    fun setArtBitmap(bmp: Bitmap?, fallback: Drawable? = null) {
        val valid = if (bmp != null && !bmp.isRecycled) bmp else null
        if (bitmap === valid && placeholderDrawable === fallback) return
        bitmap = valid
        placeholderDrawable = fallback
        invalidate()
    }

    fun clearArt() {
        if (bitmap == null && placeholderDrawable == null) return
        bitmap = null
        placeholderDrawable = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val artSize = w.coerceAtMost(h / (1f + reflectionRatio))
        val reflTop = artSize + reflGapPx
        val reflH = (h - reflTop).coerceAtLeast(0f)

        // 1. Main crisp cover square (top)
        artBounds.set(0f, 0f, artSize, artSize)
        clipPath.reset()
        clipPath.addRoundRect(artBounds, cornerPx, cornerPx, Path.Direction.CW)

        val bmp = bitmap?.takeIf { !it.isRecycled }
        val saveArt = canvas.save()
        canvas.clipPath(clipPath)
        if (bmp != null) {
            computeCenterCropRect(bmp.width, bmp.height, artSize.roundToInt(), artSize.roundToInt(), srcRect)
            canvas.drawBitmap(bmp, srcRect, artBounds, artPaint)
        } else {
            canvas.drawRect(artBounds, placeholderBgPaint)
            placeholderDrawable?.let { d ->
                val pad = (artSize * 0.28f).roundToInt()
                d.setBounds(pad, pad, artSize.roundToInt() - pad, artSize.roundToInt() - pad)
                d.draw(canvas)
            }
        }
        if (sideShadeAlpha > 0) {
            canvas.drawRect(artBounds, shadePaint)
        }
        canvas.restoreToCount(saveArt)
        canvas.drawRoundRect(artBounds, cornerPx, cornerPx, rimPaint)

        // 2. Projected glossy floor reflection directly beneath the cover
        if (reflH <= 4f || bmp == null) return

        if (cachedMaskH != reflH || cachedMaskTop != reflTop) {
            cachedMaskH = reflH
            cachedMaskTop = reflTop
            reflMaskPaint.shader = LinearGradient(
                0f, reflTop,
                0f, reflTop + reflH,
                0x6EFFFFFF,
                0x00FFFFFF,
                Shader.TileMode.CLAMP
            )
        }

        val saveLayer = canvas.saveLayer(0f, reflTop, artSize, reflTop + reflH, null)
        val saveMirror = canvas.save()
        canvas.clipRect(0f, reflTop, artSize, reflTop + reflH)
        canvas.translate(0f, reflTop + artSize)
        canvas.scale(1f, -1f)
        canvas.clipPath(clipPath)
        canvas.drawBitmap(bmp, srcRect, artBounds, artPaint)
        if (sideShadeAlpha > 0) {
            canvas.drawRect(artBounds, shadePaint)
        }
        canvas.restoreToCount(saveMirror)

        canvas.drawRect(0f, reflTop, artSize, reflTop + reflH, reflMaskPaint)
        canvas.restoreToCount(saveLayer)
    }

    private fun computeCenterCropRect(srcW: Int, srcH: Int, dstW: Int, dstH: Int, out: Rect) {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) {
            out.set(0, 0, max(1, srcW), max(1, srcH))
            return
        }
        val scale = max(dstW.toFloat() / srcW, dstH.toFloat() / srcH)
        val cropW = (dstW / scale).roundToInt().coerceIn(1, srcW)
        val cropH = (dstH / scale).roundToInt().coerceIn(1, srcH)
        val left = ((srcW - cropW) / 2).coerceAtLeast(0)
        val top = ((srcH - cropH) / 2).coerceAtLeast(0)
        out.set(left, top, left + cropW, top + cropH)
    }
}
