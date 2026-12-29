package com.neststudio.pocketshell.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AiChatFile
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Files in the conversation (DESIGN §16): pictures as thumbnails in one sideways row, everything else as a card with
 * name, type and size. A tap goes to [open], a long press to [actions].
 */
class ChatMedia(
    private val activity: AppCompatActivity,
    private val chatId: String,
    private val api: () -> ApiClient?,
    /** The chat's folder on the PC. */
    private val folder: () -> String?,
    private val open: (AiChatFile) -> Unit,
    private val actions: (AiChatFile) -> Unit,
) {
    private val density = activity.resources.displayMetrics.density
    private val thumbs = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }
    private val loading = HashSet<String>()
    private val failed = HashSet<String>()

    private fun dp(v: Int) = (v * density).toInt()
    private fun color(id: Int) = ContextCompat.getColor(activity, id)

    /** Fills [box] (vertical); left alone when it shows these files already (an answer streaming in rebinds often). */
    fun bind(box: LinearLayout, files: List<AiChatFile>, end: Boolean) {
        box.visibility = if (files.isEmpty()) View.GONE else View.VISIBLE
        if (box.tag == files) return
        box.tag = files
        box.removeAllViews()
        val (images, others) = files.partition { it.isImage }
        if (images.isNotEmpty()) {
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            images.forEachIndexed { i, f ->
                row.addView(thumb(f), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(THUMB_DP)).apply { if (i > 0) marginStart = dp(6) })
            }
            val scroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(row)
            }
            box.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = if (end) Gravity.END else Gravity.START
                bottomMargin = dp(6)
            })
        }
        for (f in others) {
            box.addView(card(f), LinearLayout.LayoutParams(if (end) dp(260) else ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = if (end) Gravity.END else Gravity.START
                bottomMargin = dp(6)
            })
        }
    }

    private fun thumb(f: AiChatFile) = ImageView(activity).apply {
        minimumWidth = dp(72)
        maxWidth = dp(260)
        adjustViewBounds = true
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundResource(R.drawable.shape_card)
        clipToOutline = true
        contentDescription = f.name
        setOnClickListener { open(f) }
        setOnLongClickListener { actions(f); true }
        show(this, f)
    }

    private fun key(f: AiChatFile) = f.path + "|" + f.size

    /** The picture into [v], [size] dp high; an icon until it is there. */
    fun show(v: ImageView, f: AiChatFile, size: Int = THUMB_DP) {
        val bitmap = thumbs.get(key(f))
        if (bitmap != null) {
            v.setPadding(0, 0, 0, 0)
            v.imageTintList = null
            v.setImageBitmap(bitmap)
            return
        }
        val pad = dp(size / 2 - 14)
        v.setPadding(pad, pad, pad, pad)
        v.imageTintList = android.content.res.ColorStateList.valueOf(color(R.color.text_muted))
        v.setImageResource(R.drawable.ic_image)
        if (key(f) in failed) return
        val a = api() ?: return
        activity.lifecycleScope.launch {
            val k = key(f)
            if (!loading.add(k)) { // another view of the same file is fetching it
                while (k in loading) kotlinx.coroutines.delay(100)
            } else try {
                val b = load(a, f)
                if (b != null) thumbs.put(k, b) else failed += k
            } catch (e: IOException) {
                android.util.Log.w("ChatMedia", "thumbnail ${f.path}", e) // asked again the next time it is drawn
            } finally {
                loading -= k
            }
            if (thumbs.get(k) != null) show(v, f, size)
        }
    }

    /** The PC's small JPEG; formats it cannot read (webp, heic) are fetched whole and shrunk here. Null: not a picture. */
    private suspend fun load(a: ApiClient, f: AiChatFile): Bitmap? {
        val small = if (f.isAbsolute) null else try { // the PC makes thumbnails for the chat folder only
            a.aiChatThumb(chatId, f.path)
        } catch (e: ApiException) {
            if (e.code == 404) return null
            if (e.code != 415) throw e
            null
        }
        if (small != null) return withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(small, 0, small.size) }
        val base = folder() ?: return null
        if (f.size > MAX_WHOLE_BYTES) return null
        return withContext(Dispatchers.IO) {
            val out = ByteArrayOutputStream()
            a.download(if (f.isAbsolute) f.path else PcPath.child(base, f.path.replace('/', '\\')), out) { bytes, _ -> if (bytes > MAX_WHOLE_BYTES) throw IOException("too large") }
            val bytes = out.toByteArray()
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
            var sample = 1
            while (maxOf(size.outWidth, size.outHeight) / (sample * 2) >= THUMB_PX) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    }

    private fun card(f: AiChatFile): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundResource(R.drawable.bg_card)
        clipToOutline = true
        minimumHeight = dp(56)
        setPadding(dp(12), dp(8), dp(8), dp(8))
        addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_file)
            setBackgroundResource(R.drawable.bg_icon_tile)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            imageTintList = android.content.res.ColorStateList.valueOf(color(R.color.accent))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(36), dp(36)))
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(4), 0)
            addView(TextView(activity).apply {
                text = f.name
                textSize = 14f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                setTextColor(color(R.color.text_primary))
            })
            if (f.detail.isNotEmpty()) addView(TextView(activity).apply {
                text = f.detail
                textSize = 12f
                setTextColor(color(R.color.text_muted))
            })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_chevron_right)
            imageTintList = android.content.res.ColorStateList.valueOf(color(R.color.text_muted))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(20), dp(20)))
        contentDescription = listOf(f.name, f.detail).filter { it.isNotEmpty() }.joinToString(", ")
        setOnClickListener { open(f) }
        setOnLongClickListener { actions(f); true }
    }

    private companion object {
        const val THUMB_DP = 140
        const val THUMB_PX = 480
        const val MAX_WHOLE_BYTES = 20L * 1024 * 1024
    }
}
