package com.neststudio.pocketshell.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.OutboxItem
import com.neststudio.pocketshell.core.OutboxState
import com.neststudio.pocketshell.data.OutboxStore

/**
 * The messages queued for one PC while it could not be reached: each with its state (대기 중 / 보내는 중 / 보냄 / 실패).
 * A tap offers what fits: cancel a waiting one, copy any, discard a sent or failed one.
 */
object OutboxDialog {
    private const val PREVIEW = 60

    fun show(activity: AppCompatActivity, pcId: String) {
        val items = OutboxStore.items(activity, pcId).asReversed() // newest first
        if (items.isEmpty()) {
            Toast.makeText(activity, R.string.outbox_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val rows = items.map(::row).toTypedArray()
        val b = AlertDialog.Builder(activity)
            .setTitle(R.string.outbox_title)
            .setItems(rows) { _, which -> actions(activity, pcId, items[which]) }
            .setPositiveButton(R.string.confirm, null)
        if (items.any { it.state == OutboxState.SENT }) {
            b.setNeutralButton(R.string.outbox_clear_sent) { _, _ -> OutboxStore.clearSent(activity, pcId) }
        }
        b.show()
    }

    private fun row(it: OutboxItem): String {
        val text = it.text.replace('\n', ' ').let { t -> if (t.length > PREVIEW) t.take(PREVIEW - 1) + "…" else t }
        return buildString {
            append('[').append(it.state.label).append("] ").append(it.sessionTitle.ifBlank { it.sessionId }).append('\n').append(text)
            it.error?.let { e -> append('\n').append(e) }
        }
    }

    private fun actions(activity: AppCompatActivity, pcId: String, item: OutboxItem) {
        val labels = mutableListOf<Int>()
        if (item.state == OutboxState.PENDING) labels += R.string.outbox_cancel
        labels += R.string.outbox_copy
        if (item.state == OutboxState.SENT || item.state == OutboxState.FAILED) labels += R.string.outbox_discard
        AlertDialog.Builder(activity)
            .setTitle("[${item.state.label}] " + item.text.replace('\n', ' ').take(PREVIEW * 2))
            .setItems(labels.map(activity::getString).toTypedArray()) { _, which ->
                when (labels[which]) {
                    R.string.outbox_copy -> {
                        activity.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("message", item.text))
                        Toast.makeText(activity, R.string.outbox_copied, Toast.LENGTH_SHORT).show()
                    }
                    // A message being sent right now cannot be taken back: the store refuses, say so.
                    else -> if (!OutboxStore.remove(activity, item.id)) Toast.makeText(activity, R.string.outbox_busy, Toast.LENGTH_SHORT).show()
                }
                show(activity, pcId)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> show(activity, pcId) }
            .show()
    }
}
