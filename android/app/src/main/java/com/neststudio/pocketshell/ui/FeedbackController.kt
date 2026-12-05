package com.neststudio.pocketshell.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.neststudio.pocketshell.BuildConfig
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.ImageSizing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * ⋮ 의견 보내기: kind (버그 수정 · 개선 · 의견 · 문의) + text, sent to a paired PC (`POST /api/feedback`), which saves
 * it as JSON in the shared OneDrive apppatch folder. Tries the current PC first, then the other paired PCs.
 * Up to [MAX_IMAGES] pictures go along (photo picker registered by the activity, see [deliver]), shrunk to JPEG.
 */
object FeedbackController {
    /** Category ids the host accepts (Feedback.Categories) with their labels. */
    private val KINDS = listOf(
        "bug" to R.string.feedback_bug,
        "improve" to R.string.feedback_improve,
        "opinion" to R.string.feedback_opinion,
        "question" to R.string.feedback_question,
    )
    const val MAX_LENGTH = 5000
    /** Host limit (Feedback.MaxImages). */
    const val MAX_IMAGES = 10
    private const val IMAGE_SIDE = 1920
    private const val THUMB_DP = 72

    /** One picked picture: JPEG bytes to send and a small preview. */
    private class Picked(val jpeg: ByteArray, val thumb: Bitmap)

    /** Where [deliver] hands picker results while a feedback dialog is open. */
    private var onPicked: ((List<Uri>) -> Unit)? = null

    /** The activity's PickMultipleVisualMedia result. */
    fun deliver(uris: List<Uri>) { onPicked?.invoke(uris) }

    /** [pickImages] launches the activity's photo picker (registered with PickMultipleVisualMedia(MAX_IMAGES)). */
    fun show(activity: AppCompatActivity, pickImages: () -> Unit) {
        val app = activity.application as PkshellApp
        if (app.pcs().isEmpty()) {
            Toast.makeText(activity, R.string.feedback_no_pc, Toast.LENGTH_LONG).show()
            return
        }
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val group = RadioGroup(activity).apply { orientation = RadioGroup.HORIZONTAL }
        val buttons = KINDS.map { (id, label) ->
            RadioButton(activity).apply {
                this.id = android.view.View.generateViewId()
                text = activity.getString(label)
                tag = id
                group.addView(this)
            }
        }
        buttons.first().isChecked = true
        val input = EditText(activity).apply {
            hint = activity.getString(R.string.feedback_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 5
            maxLines = 10
            gravity = Gravity.TOP or Gravity.START
            filters = arrayOf(android.text.InputFilter.LengthFilter(MAX_LENGTH))
        }
        val withLog = android.widget.CheckBox(activity).apply {
            text = activity.getString(R.string.feedback_with_log)
            isChecked = true
        }
        val note = TextView(activity).apply {
            text = activity.getString(R.string.feedback_note)
            alpha = 0.7f
        }
        val density = activity.resources.displayMetrics.density
        val thumbPx = (THUMB_DP * density).toInt()
        val picked = mutableListOf<Picked>()
        val strip = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val photoLabel = TextView(activity).apply { setPadding(0, pad / 2, 0, pad / 4) }
        lateinit var redraw: () -> Unit
        redraw = {
            photoLabel.text = activity.getString(R.string.feedback_photos, picked.size, MAX_IMAGES)
            strip.removeAllViews()
            picked.forEachIndexed { i, p ->
                val cell = FrameLayout(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(thumbPx, thumbPx).apply { marginEnd = pad / 3 }
                    contentDescription = activity.getString(R.string.feedback_photo_remove, i + 1)
                    setOnClickListener { picked.removeAt(i); redraw() }
                }
                cell.addView(ImageView(activity).apply { setImageBitmap(p.thumb); scaleType = ImageView.ScaleType.CENTER_CROP })
                cell.addView(TextView(activity).apply {
                    text = "×"
                    textSize = 16f
                    setTextColor(0xFFFFFFFF.toInt())
                    setBackgroundColor(0x99000000.toInt())
                    gravity = Gravity.CENTER
                    layoutParams = FrameLayout.LayoutParams((24 * density).toInt(), (24 * density).toInt(), Gravity.TOP or Gravity.END)
                })
                strip.addView(cell)
            }
            if (picked.size < MAX_IMAGES) {
                strip.addView(TextView(activity).apply {
                    text = activity.getString(R.string.feedback_photo_add)
                    gravity = Gravity.CENTER
                    setBackgroundColor(0x22888888)
                    layoutParams = LinearLayout.LayoutParams(thumbPx, thumbPx)
                    setOnClickListener { pickImages() }
                })
            }
        }
        redraw()
        onPicked = { uris ->
            val room = MAX_IMAGES - picked.size
            activity.lifecycleScope.launch {
                var bad = 0
                for (uri in uris.take(room)) {
                    val p = withContext(Dispatchers.IO) { runCatching { encode(activity, uri, thumbPx) }.getOrNull() }
                    if (p != null) picked += p else bad++
                }
                if (uris.size > room) Toast.makeText(activity, activity.getString(R.string.feedback_photo_limit, MAX_IMAGES), Toast.LENGTH_SHORT).show()
                if (bad > 0) Toast.makeText(activity, activity.getString(R.string.feedback_photo_bad, bad), Toast.LENGTH_SHORT).show()
                redraw()
            }
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(group)
            addView(input)
            addView(photoLabel)
            addView(HorizontalScrollView(activity).apply { addView(strip) })
            addView(withLog)
            addView(note)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.feedback_menu)
            .setView(box)
            .setPositiveButton(R.string.feedback_send, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnDismissListener { onPicked = null }
        dialog.setOnShowListener {
            val send = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            send.setOnClickListener {
                val message = input.text.toString().trim()
                if (message.isEmpty()) {
                    input.error = activity.getString(R.string.feedback_empty)
                    return@setOnClickListener
                }
                val kind = buttons.first { it.isChecked }.tag as String
                send.isEnabled = false
                activity.lifecycleScope.launch {
                    val error = submit(activity, kind, message, picked.map { it.jpeg }, withLog.isChecked)
                    send.isEnabled = true
                    if (error == null) {
                        dialog.dismiss() // the toast is shown by submit
                    } else {
                        Toast.makeText(activity, activity.getString(R.string.feedback_failed) + ErrorText.cause(activity, error), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        dialog.show()
    }

    /**
     * Null when a PC took it, else the last error. Own PCs only (not shared-session ones); all are checked at once and
     * the report goes to the first one that answers, preferring the current PC, so one offline PC does not hold it up.
     */
    private suspend fun submit(activity: AppCompatActivity, kind: String, message: String, images: List<ByteArray>, withLog: Boolean): String? {
        val app = activity.application as PkshellApp
        val active = app.pairing()
        val pcs = (listOfNotNull(active) + app.pcs().filter { it.id != active?.id }).filter { it.share == null }
        if (pcs.isEmpty()) return activity.getString(R.string.feedback_no_pc)
        val online = coroutineScope {
            pcs.map { pc -> async { withTimeoutOrNull(PROBE_TIMEOUT_MS) { runCatching { app.apiFor(pc).info() }.isSuccess } == true } }
                .awaitAll()
        }
        val order = pcs.filterIndexed { i, _ -> online[i] } + pcs.filterIndexed { i, _ -> !online[i] }
        val body = JSONObject()
            .put("category", kind)
            .put("message", message)
            .put("source", "android")
            .put("appVersion", BuildConfig.VERSION_NAME)
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE}")
        if (withLog) {
            val log = withContext(Dispatchers.IO) { com.neststudio.pocketshell.DiagLog.read() }
            if (log.isNotBlank()) body.put("log", log)
        }
        if (images.isNotEmpty()) {
            val arr = JSONArray()
            withContext(Dispatchers.Default) { images.forEach { arr.put(Base64.encodeToString(it, Base64.NO_WRAP)) } }
            body.put("images", arr)
        }
        var lastError: String? = null
        for (pc in order.take(if (online.any { it }) online.count { it } else 1)) {
            try {
                val api = app.apiFor(pc)
                val slow = api.http.newBuilder().writeTimeout(120, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
                val reply = JSONObject(api.request("POST", "/api/feedback", body, client = slow))
                val shared = reply.optBoolean("shared")
                Toast.makeText(activity, if (shared) R.string.feedback_sent else R.string.feedback_saved_local, Toast.LENGTH_LONG).show()
                return null
            } catch (e: IOException) {
                lastError = e.message
            } catch (e: org.json.JSONException) {
                lastError = e.message
            }
        }
        return lastError ?: ""
    }

    private const val PROBE_TIMEOUT_MS = 6000L

    /** Decodes a picked picture (HEIC/WebP too), longest side <= [IMAGE_SIDE], as JPEG 85 plus a [thumbPx] preview. */
    private fun encode(activity: AppCompatActivity, uri: Uri, thumbPx: Int): Picked {
        val cr = activity.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        (cr.openInputStream(uri) ?: throw IOException("open")).use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("format")
        val opts = BitmapFactory.Options().apply { inSampleSize = ImageSizing.sampleSize(bounds.outWidth, bounds.outHeight, IMAGE_SIDE) }
        val decoded = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: throw IOException("decode")
        val (w, h) = ImageSizing.fit(decoded.width, decoded.height, IMAGE_SIDE)
        val bitmap = if (w != decoded.width || h != decoded.height) Bitmap.createScaledBitmap(decoded, w, h, true).also { decoded.recycle() } else decoded
        val jpeg = ByteArrayOutputStream().use { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)) throw IOException("jpeg")
            out.toByteArray()
        }
        val (tw, th) = ImageSizing.fit(bitmap.width, bitmap.height, thumbPx * 2)
        val thumb = Bitmap.createScaledBitmap(bitmap, tw, th, true)
        if (thumb !== bitmap) bitmap.recycle()
        return Picked(jpeg, thumb)
    }
}
