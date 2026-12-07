/*
 * Copyright (c) 2026 Material Files contributors.
 */

package me.zhanghai.android.files.viewer.image

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.core.view.isVisible
import com.github.chrisbanes.photoview.PhotoView
import me.zhanghai.android.files.R
import me.zhanghai.android.files.ui.SaveStateSubsamplingScaleImageView

/** Keeps a zoomed image's gesture with the image until the fingers are lifted. */
class ImagePanLayout(context: Context, attrs: AttributeSet?) : FrameLayout(context, attrs) {
    private lateinit var image: PhotoView
    private lateinit var largeImage: SaveStateSubsamplingScaleImageView
    private var keepImageGesture = false

    override fun onFinishInflate() {
        super.onFinishInflate()
        image = findViewById(R.id.image)
        largeImage = findViewById(R.id.largeImage)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        when (action) {
            MotionEvent.ACTION_DOWN -> keepImageGesture = when {
                photoReady -> image.scale > image.minimumScale + ZOOM_EPSILON
                largeImageReady -> largeImage.scale > largeImage.minScale + ZOOM_EPSILON
                else -> false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (photoReady || largeImageReady) keepImageGesture = true
            }
        }

        val handled = super.dispatchTouchEvent(event)
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ||
            (action == MotionEvent.ACTION_DOWN && !handled)
        ) {
            if (keepImageGesture) {
                keepImageGesture = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        } else if (keepImageGesture) {
            super.requestDisallowInterceptTouchEvent(true)
        }
        return handled
    }

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        // Both image views otherwise yield to the pager when they reach a panning edge.
        super.requestDisallowInterceptTouchEvent(disallowIntercept || keepImageGesture)
    }

    private val photoReady: Boolean
        get() = image.isVisible && image.drawable != null

    private val largeImageReady: Boolean
        get() = largeImage.isVisible && largeImage.isReady

    private companion object {
        const val ZOOM_EPSILON = 0.001f
    }
}
