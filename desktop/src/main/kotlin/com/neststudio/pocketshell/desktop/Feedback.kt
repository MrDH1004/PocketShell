package com.neststudio.pocketshell.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.neststudio.pocketshell.core.ImageSizing
import com.neststudio.pocketshell.data.Pairing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.awt.FileDialog
import java.awt.Frame
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/**
 * 의견 보내기: kind (버그 수정 · 개선 · 의견 · 문의) + text + up to [MAX_IMAGES] pictures, sent to a paired PC
 * (`POST /api/feedback`, the same API the phone app uses). Tries the selected PC first, then the other online PCs.
 */
object FeedbackSender {
    /** Host limit (Feedback.MaxImages). */
    const val MAX_IMAGES = 10
    const val MAX_LENGTH = 5000
    private const val IMAGE_SIDE = 1920
    private const val THUMB_SIDE = 160
    private const val PROBE_TIMEOUT_MS = 6000L

    val KINDS = listOf("bug" to "버그 수정", "improve" to "개선", "opinion" to "의견", "question" to "문의")

    class Picked(val name: String, val jpeg: ByteArray, val thumb: ImageBitmap)

    /** Extensions the picker shows: ImageIO's JPEG/PNG/GIF/BMP, plus HEIC/HEIF/WebP on macOS (converted by `sips`). */
    val EXTENSIONS: Set<String> get() = setOf("jpg", "jpeg", "png", "gif", "bmp") + if (AppDirs.isMac) setOf("heic", "heif", "webp") else emptySet()

    /** The picture as JPEG 85 with its longest side at most 1920 px, plus a small preview. */
    fun encode(file: File): Picked {
        val src = ImageIO.read(file) ?: viaSips(file) ?: throw IOException("format")
        val (w, h) = ImageSizing.fit(src.width, src.height, IMAGE_SIDE)
        val img = draw(src, w, h)
        val out = ByteArrayOutputStream()
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        try {
            ImageIO.createImageOutputStream(out).use { ios ->
                writer.output = ios
                val param = writer.defaultWriteParam.apply { compressionMode = ImageWriteParam.MODE_EXPLICIT; compressionQuality = 0.85f }
                writer.write(null, IIOImage(img, null, null), param)
            }
        } finally {
            writer.dispose()
        }
        val (tw, th) = ImageSizing.fit(w, h, THUMB_SIDE)
        return Picked(file.name, out.toByteArray(), draw(img, tw, th).toComposeImageBitmap())
    }

    /**
     * What ImageIO cannot read (HEIC from iPhone/Mac photos, WebP): macOS's built-in `sips` converts it to a JPEG
     * (longest side 1920 px) in a temp file. Null on other systems or when sips fails.
     */
    private fun viaSips(file: File): BufferedImage? {
        if (!AppDirs.isMac) return null
        val tmp = File.createTempFile("pkshell-fb", ".jpg")
        try {
            val proc = ProcessBuilder("/usr/bin/sips", "-s", "format", "jpeg", "-Z", IMAGE_SIDE.toString(), file.absolutePath, "--out", tmp.absolutePath)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            if (!proc.waitFor(30, TimeUnit.SECONDS)) { proc.destroyForcibly(); Log.warn("sips timed out: ${file.name}"); return null }
            if (proc.exitValue() != 0) { Log.warn("sips exit ${proc.exitValue()} for ${file.name}"); return null }
            return ImageIO.read(tmp)
        } finally {
            tmp.delete()
        }
    }

    /** RGB copy at w×h (transparent areas white: JPEG has no alpha). */
    private fun draw(src: BufferedImage, w: Int, h: Int): BufferedImage {
        val dst = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = dst.createGraphics()
        try {
            g.color = java.awt.Color.WHITE
            g.fillRect(0, 0, w, h)
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(src, 0, 0, w, h, null)
        } finally {
            g.dispose()
        }
        return dst
    }

    fun body(kind: String, message: String, images: List<ByteArray>): JSONObject {
        val os = "${System.getProperty("os.name")} ${System.getProperty("os.version")} (${System.getProperty("os.arch")})"
        val body = JSONObject()
            .put("category", kind)
            .put("message", message)
            .put("source", "desktop")
            .put("appVersion", Updater.current)
            .put("device", "PocketShell desktop / $os")
        if (images.isNotEmpty()) body.put("images", JSONArray(images.map { Base64.getEncoder().encodeToString(it) }))
        return body
    }

    /** Sends to the first PC that answers; returns whether it reached the shared folder. Throws with the last error. */
    suspend fun send(pcs: List<Pairing>, body: JSONObject): Boolean {
        if (pcs.isEmpty()) throw IOException("연결된 PC 없음")
        val online = coroutineScope {
            pcs.map { pc -> async { withTimeoutOrNull(PROBE_TIMEOUT_MS) { runCatching { Apis.of(pc).info() }.isSuccess } == true } }.awaitAll()
        }
        val order = pcs.filterIndexed { i, _ -> online[i] } + pcs.filterIndexed { i, _ -> !online[i] }
        var last: Exception? = null
        for (pc in order.take(if (online.any { it }) online.count { it } else 1)) {
            try {
                val api = Apis.of(pc)
                val slow = api.http.newBuilder().writeTimeout(120, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
                return JSONObject(api.request("POST", "/api/feedback", body, client = slow)).optBoolean("shared")
            } catch (e: IOException) {
                last = e
            } catch (e: JSONException) {
                last = e
            }
        }
        throw IOException(last?.message ?: "보내지 못함")
    }
}

@Composable
fun FeedbackDialog(pcs: List<Pairing>, selectedId: String?, onClose: () -> Unit) {
    var kind by remember { mutableStateOf(FeedbackSender.KINDS.first().first) }
    var text by remember { mutableStateOf("") }
    val picked = remember { mutableStateListOf<FeedbackSender.Picked>() }
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val own = pcs.filter { it.share == null }.sortedBy { if (it.id == selectedId) 0 else 1 }

    fun pick() {
        val dlg = FileDialog(null as Frame?, "첨부할 사진", FileDialog.LOAD).apply {
            isMultipleMode = true
            setFilenameFilter { _, n -> n.lowercase().substringAfterLast('.') in FeedbackSender.EXTENSIONS }
            isVisible = true
        }
        val files = dlg.files.toList()
        if (files.isEmpty()) return
        val room = FeedbackSender.MAX_IMAGES - picked.size
        scope.launch {
            val bad = ArrayList<String>()
            for (f in files.take(room)) {
                val p = withContext(Dispatchers.IO) {
                    try { FeedbackSender.encode(f) } catch (e: IOException) { null } catch (e: IllegalArgumentException) { null }
                }
                if (p != null) picked += p else bad += f.name
            }
            status = when {
                files.size > room -> "사진은 ${FeedbackSender.MAX_IMAGES}장까지"
                bad.isNotEmpty() -> "읽지 못함 (${FeedbackSender.EXTENSIONS.joinToString("·") { it.uppercase() }}만): " + bad.joinToString(", ")
                else -> null
            }
        }
    }

    fun send() {
        val message = text.trim()
        if (message.isEmpty()) { status = "내용을 입력하세요"; return }
        busy = true
        status = "보내는 중…"
        scope.launch {
            try {
                val body = withContext(Dispatchers.Default) { FeedbackSender.body(kind, message, picked.map { it.jpeg }) }
                val shared = FeedbackSender.send(own, body)
                Log.info("feedback sent ($kind, ${picked.size} images, shared=$shared)")
                text = ""
                picked.clear()
                status = if (shared) "보냄. 고맙습니다" else "PC에 저장됨 (공유 폴더 없음)"
            } catch (e: IOException) {
                status = "보내지 못함: ${e.message}"
            } finally {
                busy = false
            }
        }
    }

    Dialog("의견 보내기", DpSize(560.dp, 600.dp), onClose) {
        FeedbackForm(kind, { kind = it }, text, { text = it.take(FeedbackSender.MAX_LENGTH) }, picked, status, busy, own.isNotEmpty(), ::pick, ::send, onClose)
    }
}

@Composable
internal fun androidx.compose.foundation.layout.ColumnScope.FeedbackForm(
    kind: String, onKind: (String) -> Unit, text: String, onText: (String) -> Unit, picked: MutableList<FeedbackSender.Picked>,
    status: String?, busy: Boolean, canSend: Boolean, pick: () -> Unit, send: () -> Unit, onClose: () -> Unit,
) {
    Text("버그·개선 의견을 PC로 보냄 (개발자 공유 폴더에 저장)", color = Muted, fontSize = 13.sp)
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        for ((id, label) in FeedbackSender.KINDS) {
            RadioButton(kind == id, onClick = { onKind(id) })
            Text(label, modifier = Modifier.clickable { onKind(id) }.padding(end = 10.dp))
        }
    }
    OutlinedTextField(
        text, onText, label = { Text("내용") },
        modifier = Modifier.fillMaxWidth().height(180.dp),
    )
    Spacer(Modifier.height(10.dp))
    Text("사진 ${picked.size}/${FeedbackSender.MAX_IMAGES}  (눌러서 빼기)", color = Muted, fontSize = 13.sp)
    Spacer(Modifier.height(4.dp))
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        picked.forEachIndexed { i, p ->
            Image(
                p.thumb, "사진 ${i + 1} 빼기", contentScale = ContentScale.Crop,
                modifier = Modifier.size(80.dp).clip(RoundedCornerShape(6.dp)).clickable { picked.removeAt(i) },
            )
        }
        if (picked.size < FeedbackSender.MAX_IMAGES) {
            Box(
                Modifier.size(80.dp).clip(RoundedCornerShape(6.dp)).background(Panel).clickable(enabled = !busy) { pick() },
                contentAlignment = Alignment.Center,
            ) { Text("+ 사진", color = Color.White) }
        }
    }
    Spacer(Modifier.height(8.dp))
    status?.let { Text(it, color = Muted, fontSize = 13.sp) }
    Spacer(Modifier.weight(1f))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = onClose) { Text("닫기") }
        Spacer(Modifier.width(8.dp))
        Button(onClick = send, enabled = !busy && canSend) { Text("보내기") }
    }
}
