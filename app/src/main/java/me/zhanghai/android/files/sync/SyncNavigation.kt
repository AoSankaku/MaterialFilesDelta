/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.content.Intent

// Reuse a screen even when another sync screen is above it, preserving its current draft.
internal fun Intent.reuseSyncActivity(): Intent =
    addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
