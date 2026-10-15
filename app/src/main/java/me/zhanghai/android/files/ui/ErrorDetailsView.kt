/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import me.zhanghai.android.files.R
import me.zhanghai.android.files.settings.Settings

/** An accessible disclosure for selectable, copyable technical error details. */
class ErrorDetailsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {
    private val toggleButton: MaterialButton
    private val detailsContainer: View
    private val detailsScroll: View
    private val detailsText: TextView
    private val copyButton: MaterialButton
    private var isExpanded = false

    init {
        orientation = VERTICAL
        LayoutInflater.from(context).inflate(R.layout.error_details_view, this, true)
        toggleButton = findViewById(R.id.error_details_toggle)
        detailsContainer = findViewById(R.id.error_details_view)
        detailsScroll = findViewById(R.id.error_details_scroll)
        detailsText = findViewById(R.id.error_details_text)
        copyButton = findViewById(R.id.error_details_copy)
        toggleButton.setOnClickListener { setExpanded(!isExpanded) }
        copyButton.setOnClickListener { copyDetails() }
        clear()
    }

    /** Sets diagnostics for the current error and applies the user's default expansion choice. */
    fun showDetails(details: String) {
        detailsText.text = details.ifBlank { context.getString(R.string.error_details_unavailable) }
        detailsScroll.scrollTo(0, 0)
        visibility = View.VISIBLE
        setExpanded(Settings.EXPAND_ERROR_DETAILS.value == true)
    }

    /** Erases diagnostics as well as hiding the disclosure. */
    fun clear() {
        detailsText.text = ""
        detailsScroll.scrollTo(0, 0)
        detailsContainer.visibility = View.GONE
        detailsText.visibility = View.GONE
        copyButton.visibility = View.GONE
        toggleButton.visibility = View.GONE
        isExpanded = false
        visibility = View.GONE
    }

    private fun setExpanded(expanded: Boolean) {
        isExpanded = expanded
        val visibility = if (expanded) View.VISIBLE else View.GONE
        detailsContainer.visibility = visibility
        detailsText.visibility = visibility
        copyButton.visibility = visibility
        toggleButton.visibility = View.VISIBLE
        toggleButton.setText(
            if (expanded) R.string.error_details_hide else R.string.error_details_show
        )
        ViewCompat.setStateDescription(
            toggleButton,
            context.getString(
                if (expanded) R.string.error_details_state_expanded
                else R.string.error_details_state_collapsed
            )
        )
    }

    private fun copyDetails() {
        val text = detailsText.text.toString()
        if (text.isEmpty()) {
            return
        }
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val clip = ClipData.newPlainText(context.getString(R.string.error_details_copy), text)
        clipboard.setPrimaryClip(clip)
        Toast.makeText(context, R.string.error_details_copied, Toast.LENGTH_SHORT).show()
    }
}
