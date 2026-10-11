/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import androidx.core.graphics.ColorUtils
import me.zhanghai.android.files.util.getColorByAttr
import kotlin.math.roundToInt

/** An opaque hint with a soft, progressively brighter outline, drawn without a software blur. */
internal class FilePaneSwipeHintDrawable(context: Context) : GradientDrawable() {
    private val density = context.resources.displayMetrics.density
    private val radius = 12f * density
    private val outlineBounds = RectF()
    private val outlineClip = Path()
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    val glowColor: Int = if (context.resources.configuration.uiMode and
        Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES) {
        Color.WHITE
    } else {
        Color.BLACK
    }

    var glowProgress: Float = 0f
        set(value) {
            val progress = value.coerceIn(0f, 1f)
            if (field == progress) return
            field = progress
            invalidateSelf()
        }

    init {
        val surfaceColor = context.getColorByAttr(com.google.android.material.R.attr.colorSurface)
        val primaryColor = context.getColorByAttr(androidx.appcompat.R.attr.colorPrimary)
        val onSurfaceColor = context.getColorByAttr(com.google.android.material.R.attr.colorOnSurface)
        cornerRadius = radius
        setColor(ColorUtils.blendARGB(surfaceColor, primaryColor, 0.16f))
        setStroke(
            density.toInt().coerceAtLeast(1),
            ColorUtils.blendARGB(surfaceColor, onSurfaceColor, 0.32f)
        )
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        outlineBounds.set(bounds)
        outlineClip.reset()
        outlineClip.addRoundRect(outlineBounds, radius, radius, Path.Direction.CW)
        outlineBounds.inset(density, density)
    }

    override fun draw(canvas: Canvas) {
        super.draw(canvas)
        if (glowProgress == 0f) return
        val saveCount = canvas.save()
        // Keep the halo inside the rounded card so it does not get cut off by child clipping.
        canvas.clipPath(outlineClip)
        outlinePaint.color = glowColor
        outlinePaint.colorFilter = colorFilter
        val outlineRadius = (radius - density).coerceAtLeast(0f)
        for (layer in 5 downTo 1) {
            outlinePaint.strokeWidth = (2f + layer * 2f) * density
            outlinePaint.alpha = (24f * glowProgress * alpha / 255f).roundToInt()
            canvas.drawRoundRect(outlineBounds, outlineRadius, outlineRadius, outlinePaint)
        }
        outlinePaint.strokeWidth = 2f * density
        outlinePaint.alpha = (glowProgress * alpha).roundToInt()
        canvas.drawRoundRect(outlineBounds, outlineRadius, outlineRadius, outlinePaint)
        canvas.restoreToCount(saveCount)
    }
}
