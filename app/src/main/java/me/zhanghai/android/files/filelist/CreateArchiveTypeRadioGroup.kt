/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.RadioButton
import android.widget.RadioGroup
import me.zhanghai.android.files.R
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat

class CreateArchiveTypeRadioGroup : RadioGroup {
    private var onCheckedChangeListener: OnCheckedChangeListener? = null

    constructor(context: Context) : super(context)

    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs)

    override fun onFinishInflate() {
        super.onFinishInflate()
        val savedId = Settings.CREATE_ARCHIVE_TYPE.valueCompat
        val savedButton = when (savedId) {
            R.id.zipRadio, R.id.tarXzRadio, R.id.sevenZRadio -> findViewById<RadioButton>(savedId)
            else -> null
        }
        val checkedId = if (savedButton?.visibility == View.VISIBLE) savedId else R.id.zipRadio
        check(checkedId)
        if (checkedId != savedId) {
            Settings.CREATE_ARCHIVE_TYPE.putValue(checkedId)
        }
        super.setOnCheckedChangeListener { group, checkedId ->
            Settings.CREATE_ARCHIVE_TYPE.putValue(checkedId)
            onCheckedChangeListener?.onCheckedChanged(group, checkedId)
        }
    }

    override fun setOnCheckedChangeListener(listener: OnCheckedChangeListener?) {
        onCheckedChangeListener = listener
    }
}
