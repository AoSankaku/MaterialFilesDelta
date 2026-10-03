/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.storageanalysis

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import androidx.core.graphics.withSave
import me.zhanghai.android.files.R

/** Proportional folder-size view with pinch zoom, drag pan and tap-to-descend. */
class StorageTreemapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private data class Target(val label: String, val size: Long, val directory: StorageDirectory?)
    private data class HitTarget(val target: Target, val bounds: RectF)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1f.dp()
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 12f.dp()
        setShadowLayer(2f.dp(), 0f, 1f.dp(), 0xCC000000.toInt())
    }
    private val colors = intArrayOf(
        0xFF1565C0.toInt(), 0xFF00838F.toInt(), 0xFF558B2F.toInt(), 0xFF6A1B9A.toInt(),
        0xFFAD1457.toInt(), 0xFFEF6C00.toInt(), 0xFF4527A0.toInt(), 0xFF2E7D32.toInt(),
        0xFF0277BD.toInt(), 0xFF9E9D24.toInt(), 0xFF5D4037.toInt(), 0xFFC62828.toInt()
    )
    private val directFilesLabel = context.getString(R.string.storage_analysis_tree_direct)
    private val otherFoldersLabel = context.getString(R.string.storage_analysis_tree_other)
    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                moved = true
                val oldScale = scale
                val next = (scale * detector.scaleFactor).coerceIn(MIN_SCALE, MAX_SCALE)
                val contentX = (detector.focusX - panX) / oldScale
                val contentY = (detector.focusY - panY) / oldScale
                scale = next
                panX = detector.focusX - contentX * next
                panY = detector.focusY - contentY * next
                constrainPan()
                invalidate()
                return true
            }
        })

    private var root: StorageDirectory? = null
    private val ancestors = ArrayList<StorageDirectory>()
    private var hitTargets: List<HitTarget> = emptyList()
    private var layoutDirectory: StorageDirectory? = null
    private var layoutWidth = 0
    private var layoutHeight = 0
    private var scale = 1f
    private var panX = 0f
    private var panY = 0f
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false
    var onDirectoryOpened: (() -> Unit)? = null
    val currentDirectory: StorageDirectory? get() = ancestors.lastOrNull() ?: root

    fun setRoot(directory: StorageDirectory) {
        root = directory
        ancestors.clear()
        layoutDirectory = null
        scale = 1f
        panX = 0f
        panY = 0f
        contentDescription = directory.path
        invalidate()
    }

    fun goUp(): Boolean {
        if (ancestors.isEmpty()) return false
        ancestors.removeAt(ancestors.lastIndex)
        resetViewport()
        onDirectoryOpened?.invoke()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val current = currentDirectory ?: return
        ensureLayout(current)
        val visibleLeft = -panX / scale
        val visibleTop = -panY / scale
        val visibleRight = (width - panX) / scale
        val visibleBottom = (height - panY) / scale
        canvas.withSave {
            clipRect(0f, 0f, width.toFloat(), height.toFloat())
            translate(panX, panY)
            scale(scale, scale)
            for (hit in hitTargets) {
                val bounds = hit.bounds
                if (bounds.right <= visibleLeft || bounds.left >= visibleRight ||
                    bounds.bottom <= visibleTop || bounds.top >= visibleBottom) continue
                fillPaint.color = if (hit.target.directory == null) FILE_COLOR
                    else colors[hit.target.directory.path.hashCode().ushr(1) % colors.size]
                drawRect(bounds, fillPaint)
                drawRect(bounds, edgePaint)
                drawTileLabel(this, hit.target, bounds)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                moved = false
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                moved = true
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (scale > 1f && event.pointerCount == 1 && !scaleDetector.isInProgress) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    if (kotlin.math.abs(event.x - downX) + kotlin.math.abs(event.y - downY) > 5f.dp()) {
                        moved = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    panX += dx
                    panY += dy
                    constrainPan()
                    invalidate()
                } else if (event.pointerCount > 1) {
                    moved = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                lastX = event.x
                lastY = event.y
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!moved && kotlin.math.abs(event.x - downX) < 8f.dp() &&
                    kotlin.math.abs(event.y - downY) < 8f.dp()) {
                    hitTargets.firstOrNull { it.bounds.contains((event.x - panX) / scale,
                        (event.y - panY) / scale) }?.target?.directory?.let(::openDirectory)
                    performClick()
                }
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                lastX = event.x
                lastY = event.y
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun createTargets(directory: StorageDirectory): List<Target> {
        val targets = ArrayList<Target>(directory.children.size + 2)
        if (directory.directFileBytes > 0) targets += Target(directFilesLabel, directory.directFileBytes, null)
        val sortedChildren = directory.children.sortedByDescending { it.size }
        sortedChildren.forEach { child ->
            if (child.size > 0) targets += Target(child.name, child.size, child)
        }
        val otherSize = directory.omittedDirectoryBytes
        if (otherSize > 0) targets += Target(otherFoldersLabel, otherSize, null)
        return targets
    }

    private fun ensureLayout(directory: StorageDirectory) {
        if (layoutDirectory === directory && layoutWidth == width && layoutHeight == height) return
        val tiles = TreemapLayout.layout(createTargets(directory).map { TreemapItem(it, it.size) },
            width.toDouble(), height.toDouble())
        hitTargets = tiles.map { tile ->
            HitTarget(tile.value, RectF(tile.rect.left.toFloat(), tile.rect.top.toFloat(),
                tile.rect.right.toFloat(), tile.rect.bottom.toFloat()))
        }
        layoutDirectory = directory
        layoutWidth = width
        layoutHeight = height
    }

    private fun drawTileLabel(canvas: Canvas, target: Target, bounds: RectF) {
        val padding = 6f.dp()
        if (bounds.width() < 62f.dp() || bounds.height() < 32f.dp()) return
        val clip = canvas.save()
        canvas.clipRect(bounds.left + padding, bounds.top + padding,
            bounds.right - padding, bounds.bottom - padding)
        val firstLine = ellipsize(target.label, textPaint, bounds.width() - padding * 2)
        canvas.drawText(firstLine, bounds.left + padding, bounds.top + padding + textPaint.textSize, textPaint)
        if (bounds.height() > 52f.dp()) {
            val size = FormatterCompat.formatFileSize(context, target.size)
            canvas.drawText(ellipsize(size, textPaint, bounds.width() - padding * 2),
                bounds.left + padding, bounds.top + padding + textPaint.textSize * 2.3f, textPaint)
        }
        canvas.restoreToCount(clip)
    }

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (maxWidth <= 0f || paint.measureText(text) <= maxWidth) return text
        val ellipsis = "…"
        var end = text.length
        while (end > 0 && paint.measureText(text, 0, end) + paint.measureText(ellipsis) > maxWidth) end--
        return text.substring(0, end) + ellipsis
    }

    private fun openDirectory(directory: StorageDirectory) {
        val parent = currentDirectory ?: return
        if (parent.children.none { it.path == directory.path }) return
        ancestors += directory
        resetViewport()
        contentDescription = directory.path
        onDirectoryOpened?.invoke()
    }

    private fun resetViewport() {
        scale = 1f
        panX = 0f
        panY = 0f
        invalidate()
    }

    private fun constrainPan() {
        val scaledWidth = width * scale
        val scaledHeight = height * scale
        panX = if (scaledWidth <= width) 0f else panX.coerceIn(width - scaledWidth, 0f)
        panY = if (scaledHeight <= height) 0f else panY.coerceIn(height - scaledHeight, 0f)
    }

    private fun Float.dp(): Float = this * resources.displayMetrics.density

    private object FormatterCompat {
        fun formatFileSize(context: Context, bytes: Long): String = android.text.format.Formatter.formatFileSize(context, bytes)
    }

    companion object {
        private const val MIN_SCALE = 1f
        private const val MAX_SCALE = 8f
        private const val FILE_COLOR = 0xFF424242.toInt()
    }
}
