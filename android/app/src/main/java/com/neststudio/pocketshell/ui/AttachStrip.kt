package com.neststudio.pocketshell.ui

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.text.TextUtils
import android.util.Log
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AiChatFile
import com.neststudio.pocketshell.core.DraftFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * The attachments that go with the next question, above the message field: pictures from the phone at once, other files as
 * a chip with the name; upload progress on each, × removes one, a tap opens it or tries a failed one again. The line above
 * them says what happens to them; while 보내기 waits, a tap on it takes that back.
 */
class AttachStrip(
    private val activity: AppCompatActivity,
    private val box: View,
    private val media: ChatMedia,
    private val openOnPc: (AiChatFile) -> Unit,
) {
    private val caption: TextView = box.findViewById(R.id.attachCaption)
    private val scroll: HorizontalScrollView = box.findViewById(R.id.attachScroll)
    private val row: LinearLayout = box.findViewById(R.id.attachRow)
    private val density = activity.resources.displayMetrics.density
    private val previews = LruCache<String, Bitmap>(12)
    private val views = LinkedHashMap<String, View>()

    private fun dp(v: Int) = (v * density).toInt()
    private fun color(id: Int) = ContextCompat.getColor(activity, id)

    fun show(draft: ChatDraft) {
        val files = draft.files
        val cancel = draft.cancellable
        box.visibility = if (files.isEmpty()) View.GONE else View.VISIBLE
        val uploading = files.count { !it.ready && !it.failed }
        val out = draft.outgoing
        val takeBack = if (cancel) activity.getString(R.string.aichat_attach_cancel) else ""
        caption.text = when {
            out != null -> activity.getString(when (draft.delivery) {
                ChatDraft.Delivery.SENDING -> R.string.aichat_attach_sending
                ChatDraft.Delivery.BUSY -> R.string.aichat_attach_after_answer
                ChatDraft.Delivery.OFFLINE -> R.string.aichat_attach_offline
            }) + takeBack + out.text.lineSequence().first().let { if (it.isEmpty()) "" else " · $it" }
            files.any { it.failed } -> activity.getString(R.string.aichat_attach_failed)
            draft.waiting -> activity.getString(R.string.aichat_attach_then_send, files.size - uploading, files.size) + takeBack
            uploading > 0 -> activity.getString(R.string.aichat_attach_uploading, files.size - uploading, files.size)
            else -> activity.getString(R.string.aichat_attach_unsent, files.size)
        }
        caption.minimumHeight = if (cancel) dp(44) else 0
        caption.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, if (cancel) R.drawable.ic_close else 0, 0)
        caption.setOnClickListener(if (cancel) View.OnClickListener { draft.cancel() } else null)
        caption.isClickable = cancel
        caption.setTextColor(color(if (files.any { it.failed }) R.color.recording else R.color.text_secondary))
        val gone = views.keys - files.map { it.id }.toSet()
        for (id in gone) row.removeView(views.remove(id))
        var added = false
        for (f in files) {
            val v = views.getOrPut(f.id) { item(f, draft).also { row.addView(it); added = true } }
            state(v, f, draft)
        }
        if (added) scroll.post { scroll.fullScroll(View.FOCUS_RIGHT) }
    }

    /** The question being edited has other attachments. */
    fun reset() {
        views.clear()
        row.removeAllViews()
    }

    private fun item(f: DraftFile, draft: ChatDraft): View = FrameLayout(activity).apply {
        layoutParams = LinearLayout.LayoutParams(dp(if (f.image) SIZE else CHIP), dp(SIZE)).apply { marginEnd = dp(8) }
        setBackgroundResource(R.drawable.bg_card)
        clipToOutline = true
        if (f.image) addView(ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            picture(this, f)
        }, FrameLayout.LayoutParams(dp(SIZE), dp(SIZE)))
        else addView(TextView(activity).apply {
            text = f.name
            textSize = 13f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.MIDDLE
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(color(R.color.text_primary))
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_file, 0, 0, 0)
            compoundDrawablePadding = dp(8)
            compoundDrawableTintList = android.content.res.ColorStateList.valueOf(color(R.color.accent))
            setPadding(dp(12), 0, dp(36), 0)
        }, FrameLayout.LayoutParams(dp(CHIP), dp(SIZE)))
        addView(TextView(activity).apply {
            tag = "state"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0x99000000.toInt())
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(ImageView(activity).apply {
            tag = "remove"
            setImageResource(R.drawable.ic_close)
            imageTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
            // A 24dp disc in a 36dp touch area in the corner.
            background = android.graphics.drawable.InsetDrawable(
                android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(0xCC000000.toInt()) },
                dp(8), dp(4), dp(4), dp(8),
            )
            setPadding(dp(12), dp(8), dp(8), dp(12))
            contentDescription = activity.getString(R.string.aichat_attach_remove, f.name)
            setOnClickListener { draft.remove(f.id) }
        }, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.TOP or Gravity.END))
        setOnClickListener { tap(draft, f.id) }
    }

    private fun state(v: View, f: DraftFile, draft: ChatDraft) {
        val percent = draft.progress[f.id]
        val text = when {
            f.failed -> activity.getString(R.string.aichat_attach_retry)
            f.ready -> ""
            percent != null -> "$percent%"
            else -> "…"
        }
        v.findViewWithTag<TextView>("state").apply {
            this.text = text
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
        v.findViewWithTag<View>("remove").visibility = if (draft.removable(f.id)) View.VISIBLE else View.GONE
        v.contentDescription = listOf(f.name, text).filter { it.isNotEmpty() }.joinToString(", ")
    }

    private fun tap(draft: ChatDraft, id: String) {
        val f = draft.files.firstOrNull { it.id == id } ?: return
        when {
            f.failed -> draft.retry(id)
            f.image && f.local != null -> view(f)
            f.path != null -> openOnPc(AiChatFile(f.path))
        }
    }

    private fun picture(v: ImageView, f: DraftFile) {
        val local = f.local
        if (local == null) {
            // On the PC: its thumbnail, once the file is in the chat folder.
            if (f.path != null) media.show(v, AiChatFile(f.path), SIZE)
            else v.setImageResource(R.drawable.ic_image)
            return
        }
        previews.get(f.id)?.let { return v.setImageBitmap(it) }
        activity.lifecycleScope.launch {
            val b = decode(local, dp(SIZE) * 2) ?: return@launch v.setImageResource(R.drawable.ic_image)
            previews.put(f.id, b)
            v.setImageBitmap(b)
        }
    }

    /** The whole picture as it is on the phone. */
    private fun view(f: DraftFile) {
        val local = f.local ?: return
        activity.lifecycleScope.launch {
            val m = activity.resources.displayMetrics
            val b = decode(local, maxOf(m.widthPixels, m.heightPixels)) ?: return@launch
            val d = Dialog(activity, android.R.style.Theme_Black_NoTitleBar)
            d.setContentView(ImageView(activity).apply {
                setImageBitmap(b)
                contentDescription = f.name
                setOnClickListener { d.dismiss() }
            })
            d.show()
        }
    }

    /** Shrunk to about [side], turned as the camera meant it. Null: not a picture this phone can read. */
    private suspend fun decode(uri: String, side: Int): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val u = Uri.parse(uri)
            if (Build.VERSION.SDK_INT >= 28) {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(activity.contentResolver, u)) { d, info, _ ->
                    d.setTargetSampleSize(maxOf(1, maxOf(info.size.width, info.size.height) / side))
                }
            } else {
                val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                activity.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, size) }
                val o = BitmapFactory.Options().apply { inSampleSize = maxOf(1, maxOf(size.outWidth, size.outHeight) / side) }
                activity.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, o) }
            }
        } catch (e: IOException) {
            Log.w("AttachStrip", "no preview", e)
            null
        } catch (e: SecurityException) {
            Log.w("AttachStrip", "no preview", e)
            null
        }
    }

    private companion object {
        const val SIZE = 76
        const val CHIP = 190
    }
}
