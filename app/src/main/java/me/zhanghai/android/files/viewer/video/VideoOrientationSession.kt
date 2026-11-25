/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.annotation.MainThread
import androidx.lifecycle.ViewModel
import org.videolan.libvlc.interfaces.IMedia

/** Retain the orientation policy through activity recreation without retaining a view or activity. */
@MainThread
internal class VideoOrientationSession : ViewModel() {
    private var activeOwner: Any? = null
    private var originalOrientation: Int? = null
    private var manualOrientation: Int? = null

    fun activate(owner: Any, activity: Activity, enabled: Boolean) {
        activeOwner = owner
        val manual = manualOrientation
        if (manual != null) request(activity, manual)
        else if (!enabled) restore(activity)
        else if (originalOrientation != null) request(activity, ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE)
    }

    fun update(owner: Any, activity: Activity, landscape: Boolean) {
        if (activeOwner !== owner || manualOrientation != null) return
        if (landscape) {
            request(activity, ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE)
        } else restore(activity)
    }

    fun rotate(owner: Any, activity: Activity) {
        if (activeOwner !== owner) return
        val landscape = manualOrientation?.let { it == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }
            ?: (originalOrientation != null ||
                activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
        val rotation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        manualOrientation = rotation
        request(activity, rotation)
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

    private fun request(activity: Activity, orientation: Int) {
        if (originalOrientation == null) originalOrientation = activity.requestedOrientation
        if (activity.requestedOrientation != orientation) {
            activity.requestedOrientation = orientation
        }
    }

    private fun restore(activity: Activity) {
        val original = originalOrientation ?: return
        originalOrientation = null
        val lastRequest = manualOrientation ?: ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        manualOrientation = null
        if (activity.requestedOrientation == lastRequest) {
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
