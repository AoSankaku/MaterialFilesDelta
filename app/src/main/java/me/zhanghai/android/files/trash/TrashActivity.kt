/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.trash

import android.os.Bundle
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.appcompat.widget.Toolbar
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.ui.showUserErrorDialog
import java.util.Date

class TrashActivity : AppActivity() {
    private lateinit var model: TrashViewModel
    private lateinit var adapter: TrashAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isRecoveryRedirected) return
        setContentView(R.layout.trash_activity)
        model = ViewModelProvider(this)[TrashViewModel::class.java]
        setSupportActionBar(findViewById<Toolbar>(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.trash_title)
            setDisplayHomeAsUpEnabled(true)
        }
        adapter = TrashAdapter(model::toggle)
        findViewById<RecyclerView>(R.id.list).apply {
            layoutManager = LinearLayoutManager(this@TrashActivity)
            adapter = this@TrashActivity.adapter
        }
        findViewById<MaterialButton>(R.id.restore).setOnClickListener { model.restoreSelected() }
        findViewById<MaterialButton>(R.id.delete).setOnClickListener {
            confirmDelete(model.state.value?.selectedIds.orEmpty().toList())
        }
        model.state.observe(this, ::render)
        TrashManager.changes.observe(this) { model.refresh() }
    }

    override fun onResume() {
        super.onResume()
        if (isRecoveryRedirected) return
        model.refresh()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        if (isRecoveryRedirected) return false
        menu.add(Menu.NONE, R.id.action_refresh, Menu.NONE, R.string.trash_refresh)
        menu.add(Menu.NONE, R.id.action_select_all, Menu.NONE, R.string.trash_select_all)
        menu.add(Menu.NONE, R.id.action_delete, Menu.NONE, R.string.trash_empty_action)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        if (isRecoveryRedirected) return true
        val state = model.state.value ?: return true
        val idle = !state.working && !state.loading
        menu.findItem(R.id.action_refresh).isEnabled = !state.working
        menu.findItem(R.id.action_select_all).isEnabled = idle && state.entries.isNotEmpty()
        menu.findItem(R.id.action_delete).isEnabled = idle && state.entries.isNotEmpty()
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (isRecoveryRedirected) return super.onOptionsItemSelected(item)
        return when (item.itemId) {
            R.id.action_refresh -> { model.refresh(); true }
            R.id.action_select_all -> { model.selectAll(); true }
            R.id.action_delete -> {
                confirmDelete(model.state.value?.entries.orEmpty().map { it.id }); true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun confirmDelete(ids: List<String>) {
        if (ids.isEmpty()) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.trash_delete_permanently)
            .setMessage(getString(R.string.trash_permanent_message_format, ids.size))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.trash_delete_permanently) { _, _ -> model.delete(ids) }
            .show()
    }

    private fun render(state: TrashUiState) {
        val busy = state.loading || state.working
        findViewById<View>(R.id.progress).visibility = if (busy) View.VISIBLE else View.GONE
        val status = findViewById<TextView>(R.id.status)
        val statusText = when {
            state.error != null -> state.error
            state.working -> getString(R.string.trash_working)
            state.loading -> getString(R.string.trash_loading)
            state.entries.isEmpty() -> getString(R.string.trash_empty)
            else -> getString(R.string.trash_selected_format, state.selectedIds.size)
        }
        status.text = statusText
        val detailsButton = findViewById<MaterialButton>(R.id.errorDetails)
        detailsButton.visibility = if (state.errorDetails != null) View.VISIBLE else View.GONE
        detailsButton.setOnClickListener(state.errorDetails?.let { error ->
            View.OnClickListener { showUserErrorDialog(error) }
        })
        findViewById<MaterialButton>(R.id.restore).isEnabled = !busy && state.selectedIds.isNotEmpty()
        findViewById<MaterialButton>(R.id.delete).isEnabled = !busy && state.selectedIds.isNotEmpty()
        adapter.update(state.entries, state.selectedIds, !busy)
        invalidateOptionsMenu()
    }
}

private class TrashAdapter(private val toggle: (String) -> Unit) : RecyclerView.Adapter<TrashHolder>() {
    private var entries: List<TrashEntry> = emptyList()
    private var selectedIds: Set<String> = emptySet()
    private var enabled = true

    fun update(entries: List<TrashEntry>, selectedIds: Set<String>, enabled: Boolean) {
        this.entries = entries
        this.selectedIds = selectedIds
        this.enabled = enabled
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = entries.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TrashHolder =
        TrashHolder(LayoutInflater.from(parent.context).inflate(R.layout.trash_item, parent, false))

    override fun onBindViewHolder(holder: TrashHolder, position: Int) {
        val entry = entries[position]
        val context = holder.itemView.context
        val name = entry.originalPath.fileName.toString()
        holder.name.text = name
        val date = Date(entry.deletedAt)
        val dateTime = "${DateFormat.getDateFormat(context).format(date)} " +
            DateFormat.getTimeFormat(context).format(date)
        holder.details.text = context.getString(R.string.trash_item_details_format,
            entry.originalPath.toString(), dateTime)
        holder.check.setOnCheckedChangeListener(null)
        holder.check.isChecked = entry.id in selectedIds
        holder.check.contentDescription = name
        holder.check.isEnabled = enabled
        holder.check.setOnCheckedChangeListener { _, _ -> toggle(entry.id) }
        holder.itemView.isEnabled = enabled
        holder.itemView.setOnClickListener { if (enabled) toggle(entry.id) }
    }
}

private class TrashHolder(view: View) : RecyclerView.ViewHolder(view) {
    val check: CheckBox = view.findViewById(R.id.check)
    val name: TextView = view.findViewById(R.id.name)
    val details: TextView = view.findViewById(R.id.details)
}
