/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import android.app.Activity
import android.content.pm.ActivityInfo
import androidx.annotation.MainThread
import androidx.lifecycle.ViewModel
import org.videolan.libvlc.interfaces.IMedia

/** Retain the orientation policy through activity recreation without retaining a view or activity. */
@MainThread
internal class VideoOrientationSession : ViewModel() {
    private var activeOwner: Any? = null
    private var originalOrientation: Int? = null

    fun activate(owner: Any, activity: Activity, enabled: Boolean) {
        activeOwner = owner
        if (!enabled) restore(activity)
        else if (originalOrientation != null) requestLandscape(activity)
    }

    fun update(owner: Any, activity: Activity, landscape: Boolean) {
        if (activeOwner !== owner) return
        if (landscape) {
            if (originalOrientation == null) originalOrientation = activity.requestedOrientation
            requestLandscape(activity)
        } else restore(activity)
    }

    fun deactivate(owner: Any) {
        if (activeOwner === owner) activeOwner = null
        // Keep the policy while the decoder is recreated or the next video is loading.
        // Its dimensions, the preference, or selecting an image will resolve the override.
    }

    fun clear(owner: Any, activity: Activity) {
        if (activeOwner !== owner) return
        activeOwner = null
        if (!activity.isChangingConfigurations) restore(activity)
    }

    fun clearForNonVideo(activity: Activity) {
        activeOwner = null
        restore(activity)
    }

    private fun requestLandscape(activity: Activity) {
        if (activity.requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE) {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    private fun restore(activity: Activity) {
        val original = originalOrientation ?: return
        originalOrientation = null
        if (activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE) {
            activity.requestedOrientation = original
        }
    }
}

internal fun isLandscapeVideo(
    width: Int, height: Int, sarNum: Int = 1, sarDen: Int = 1,
    orientation: Int = IMedia.VideoTrack.Orientation.TopLeft
): Boolean {
    if (width <= 0 || height <= 0) return false
    val validAspect = sarNum > 0 && sarDen > 0
    val displayedWidth = width.toLong() * if (validAspect) sarNum else 1
    val displayedHeight = height.toLong() * if (validAspect) sarDen else 1
    return when (orientation) {
        IMedia.VideoTrack.Orientation.LeftTop, IMedia.VideoTrack.Orientation.LeftBottom,
        IMedia.VideoTrack.Orientation.RightTop, IMedia.VideoTrack.Orientation.RightBottom ->
            displayedHeight > displayedWidth
        else -> displayedWidth > displayedHeight
    }
}
