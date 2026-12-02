package com.neststudio.pocketshell.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.rememberDialogState
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.core.PreviewKind
import com.neststudio.pocketshell.data.Pairing
import com.neststudio.pocketshell.net.ApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** A row of the browser: a PC place (drive, 바탕 화면…) at the top level, else a folder entry. */
internal data class FileRow(val name: String, val path: String, val dir: Boolean, val size: Long)

/**
 * PC files (read-only): folders open in place; text shows here; PDFs and pictures open in the Mac's own viewer
 * (Preview) from a temp copy; anything else is saved to Downloads. [start] "" = the PC's places.
 */
@Composable
fun FilesDialog(pc: Pairing, start: String, onClose: () -> Unit) {
    val api = remember(pc) { Apis.of(pc) }
    var path by remember { mutableStateOf(start) }
    var rows by remember { mutableStateOf<List<FileRow>?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var text by remember { mutableStateOf<Pair<String, String>?>(null) } // name, content
    var tick by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(path, tick) {
        rows = null
        status = null
        try {
            rows = if (path.isEmpty()) api.places().map { FileRow(it.name, it.path, true, -1) }
            else api.listFiles(path).entries.sortedWith(compareBy({ !it.dir }, { it.name.lowercase() }))
                .map { FileRow(it.name, PcPath.child(path, it.name), it.dir, it.size) }
        } catch (e: IOException) {
            status = "불러올 수 없음: ${e.message}"
        } catch (e: JSONException) {
            status = "PC 응답을 읽을 수 없음: ${e.message}"
        }
    }

    fun open(r: FileRow) {
        if (r.dir) {
            path = r.path
            return
        }
        scope.launch {
            status = "받는 중… ${r.name}"
            status = try {
                when (FilePreview.kind(r.name, r.size)) {
                    PreviewKind.TEXT -> {
                        val bytes = ByteArrayOutputStream().use { api.download(r.path, it); it.toByteArray() }
                        if (FilePreview.looksBinary(bytes)) FileOpener.save(api, r).let { "다운로드 폴더에 저장: ${it.name}" }
                        else {
                            text = r.name to withContext(Dispatchers.Default) { FilePreview.decodeText(bytes) }
                            null
                        }
                    }
                    PreviewKind.PDF, PreviewKind.IMAGE -> {
                        FileOpener.view(api, r)
                        null
                    }
                    PreviewKind.NONE -> FileOpener.save(api, r).let { "다운로드 폴더에 저장: ${it.name}" }
                }
            } catch (e: IOException) {
                "열 수 없음: ${e.message}"
            }
        }
    }

    DialogWindow(onCloseRequest = onClose, state = rememberDialogState(width = 760.dp, height = 580.dp), title = "파일 · ${pc.displayName}") {
        MaterialTheme(colorScheme = MaterialTheme.colorScheme) {
            Surface(Modifier.fillMaxSize(), color = Bg) {
                Column(Modifier.padding(12.dp)) {
                    val shown = text
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { if (shown != null) text = null else path = PcPath.parentOrTop(path) },
                            enabled = shown != null || path.isNotEmpty(),
                        ) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "위로", tint = Muted) }
                        Text(shown?.first ?: path.ifEmpty { "내 PC" }, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        if (shown == null) IconButton(onClick = { tick++ }) { Icon(Icons.Default.Refresh, "새로 고침", tint = Muted) }
                    }
                    status?.let { Text(it, color = if (it.startsWith("받는 중")) Muted else Danger, fontSize = 13.sp, modifier = Modifier.padding(8.dp, 2.dp)) }
                    if (shown != null) {
                        SelectionContainer(Modifier.fillMaxSize().background(Panel).padding(10.dp).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
                            Text(shown.second, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                        }
                        return@Column
                    }
                    val list = rows
                    if (list == null) {
                        if (status == null) Text("불러오는 중…", color = Muted, modifier = Modifier.padding(12.dp))
                        return@Column
                    }
                    if (list.isEmpty()) Text("빈 폴더", color = Muted, modifier = Modifier.padding(12.dp))
                    LazyColumn(Modifier.fillMaxSize()) {
                        items(list, key = { it.path }) { r ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).clickable { open(r) }.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(if (r.dir) Icons.Default.Folder else Icons.Default.Description, null, tint = if (r.dir) Gold else Muted)
                                Text(r.name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 10.dp))
                                if (!r.dir && r.size >= 0) Box { Text(FilePreview.humanSize(r.size), color = Muted, fontSize = 12.sp) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Copies of PC files on this computer, opened with its default apps. */
object FileOpener {
    private val viewDir: File by lazy { java.nio.file.Files.createTempDirectory("pocketshell-view").toFile().also { it.deleteOnExit() } }

    /** Temp copy opened in the default viewer (Preview on a Mac for PDFs and pictures). */
    internal suspend fun view(api: ApiClient, r: FileRow) {
        val f = File(viewDir, r.name)
        fetch(api, r.path, f)
        f.deleteOnExit()
        openFile(f)
    }

    /** Saved to ~/Downloads under a free name. */
    internal suspend fun save(api: ApiClient, r: FileRow): File {
        val dir = File(System.getProperty("user.home"), "Downloads").apply { mkdirs() }
        val f = freeName(dir, r.name)
        fetch(api, r.path, f)
        return f
    }

    internal fun freeName(dir: File, name: String): File {
        var f = File(dir, name)
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
        var n = 2
        while (f.exists()) f = File(dir, "$base ($n)$ext").also { n++ }
        return f
    }

    internal suspend fun fetch(api: ApiClient, path: String, f: File) {
        val part = File(f.parentFile, f.name + ".part")
        try {
            withContext(Dispatchers.IO) { part.outputStream().use { api.download(path, it) } }
            if (f.exists()) f.delete()
            if (!part.renameTo(f)) throw IOException("저장 실패: ${f.name}")
        } finally {
            part.delete()
        }
    }

    private suspend fun openFile(f: File) = withContext(Dispatchers.IO) {
        try {
            java.awt.Desktop.getDesktop().open(f)
        } catch (e: UnsupportedOperationException) {
            throw IOException("이 컴퓨터에서 열 수 없음", e)
        }
    }
}
