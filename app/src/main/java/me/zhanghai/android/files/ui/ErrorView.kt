/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.ui

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.widget.NestedScrollView
import com.google.android.material.button.MaterialButton
import me.zhanghai.android.files.R
import me.zhanghai.android.files.util.getColorByAttr

/** A concise, user-facing explanation with expandable technical diagnostics. */
class ErrorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : NestedScrollView(context, attrs, defStyleAttr) {
    private val titleView: TextView
    private val messageView: TextView
    private val detailsView: ErrorDetailsView
    private val actionView: MaterialButton
    private var onAction: (() -> Unit)? = null

    init {
        // Media surfaces can have a different background from the surrounding theme.
        setBackgroundColor(context.getColorByAttr(com.google.android.material.R.attr.colorSurface))
        LayoutInflater.from(context).inflate(R.layout.error_view, this, true)
        titleView = findViewById(R.id.error_title)
        messageView = findViewById(R.id.error_message)
        actionView = findViewById(R.id.error_action)
        detailsView = findViewById(R.id.error_details)
        actionView.setOnClickListener { onAction?.invoke() }
        clear()
    }

    fun showError(throwable: Throwable?, operation: ErrorContext = ErrorContext.FILE_OPERATION) {
        val description = ErrorMessages.describe(throwable, operation)
        showMessage(description.titleRes, description.messageRes)
        val details = throwable?.let { ErrorMessages.details(it) }
            ?: context.getString(R.string.error_details_unavailable)
        detailsView.showDetails(details)
    }

    fun showMessage(@StringRes title: Int, @StringRes message: Int) {
        clearAction()
        titleView.setText(title)
        messageView.setText(message)
        detailsView.clear()
        scrollTo(0, 0)
        visibility = View.VISIBLE
        bringToFront()
    }

    fun setAction(text: CharSequence?, onAction: (() -> Unit)?) {
        this.onAction = onAction
        actionView.text = text ?: ""
        actionView.visibility = if (text.isNullOrEmpty() || onAction == null) View.GONE else View.VISIBLE
    }

    private fun clearAction() {
        onAction = null
        actionView.text = ""
        actionView.visibility = View.GONE
    }

    fun clear() {
        titleView.text = ""
        messageView.text = ""
        clearAction()
        detailsView.clear()
        scrollTo(0, 0)
        visibility = View.GONE
    }
}
