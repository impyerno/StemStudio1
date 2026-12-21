package com.sofia.stemstudio

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

data class StemTrack(
    val id: String,
    val name: String,
    val file: File,
    val volume: Float = 1f,
    val muted: Boolean = false,
    val solo: Boolean = false
)

enum class ExportMode(val label: String, val fileName: String) {
    MIX("Микс", "export_mix.wav"),
    INSTRUMENTAL("Инструментал", "export_instrumental.wav"),
    SOLO("Соло", "export_solo.wav")
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                StemStudioScreen()
            }
        }
    }
}

@Composable
fun StemStudioScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val stemsDir = remember {
        File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir, "stems").apply {
            mkdirs()
        }
    }

    var tracks by remember { mutableStateOf<List<StemTrack>>(emptyList()) }
    var bpm by remember { mutableFloatStateOf(120f) }
    var countInBars by remember { mutableIntStateOf(1) }
    var metronomeEnabled by remember { mutableStateOf(true) }
    var latencyMs by remember { mutableFloatStateOf(46f) }
    var exportFolderLabel by remember {
        mutableStateOf(if (StudioPrefs.getExportTreeUri(context) != null) "Избрана папка" else "По подразбиране (stems)")
    }
    var statusText by remember { mutableStateOf("Готово. Избери песен (MP3/WAV) за разделяне.") }
    var isPlaying by remember { mutableStateOf(false) }
    var playJob by remember { mutableStateOf<Job?>(null) }
    val recorder = remember { LiveRecorder(44100) }

    fun refreshTracks() {
        val files = stemsDir.listFiles()
            ?.filter { it.isFile && (it.extension.equals("wav", true) || it.extension.equals("mp3", true)) }
            ?.sortedBy { it.name.lowercase() }
            .orEmpty()
        tracks = files.mapIndexed { idx, f ->
            val existing = tracks.find { it.file.absolutePath == f.absolutePath }
            existing ?: StemTrack(id = "${idx}_${f.name}", name = f.nameWithoutExtension, file = f)
        }
    }

    LaunchedEffect(Unit) { refreshTracks() }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        statusText = if (granted) "Разрешението за микрофон е дадено." else "Няма разрешение за микрофон."
    }

    val pickFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: SecurityException) {
        }
        StudioPrefs.setExportTreeUri(context, uri.toString())
        exportFolderLabel = "Избрана папка"
        statusText = "Запазена папка за готовите експорти."
    }

    val pickSongLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) { statusText = "Зареждане и разделяне на песента..." }
            val imported = mutableListOf<File>()
            for (uri in uris) {
                val name = (queryDisplayName(context, uri) ?: "song_${System.currentTimeMillis()}.mp3")
                    .replace(Regex("[^A-Za-z0-9._-]"), "_")
                val dest = File(stemsDir, name)
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(dest).use { out -> input.copyTo(out) }
                }
                val sep = StemSeparator.separateToFolder(context, dest, stemsDir)
                imported.addAll(sep.stems)
            }
            withContext(Dispatchers.Main) {
                refreshTracks()
                statusText = "Готово: ${imported.size} писти в ${stemsDir.name}."
            }
        }
    }

    val anySolo = tracks.any { it.solo }

    fun stopPlayback() {
        playJob?.cancel()
        playJob = null
        recorder.stop()
        isPlaying = false
    }

    fun startPlayback(recordMic: Boolean) {
        if (tracks.isEmpty()) {
            statusText = "Няма заредени писти."
            return
        }
        if (recordMic && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        stopPlayback()
        isPlaying = true
        val liveFile = File(stemsDir, "live_take.wav")
        if (recordMic) recorder.start(liveFile)

        playJob = scope.launch(Dispatchers.IO) {
            val sampleRate = 44100
            val trackPcm = tracks.map { decodeToMonoPcm16(context, it.file, sampleRate) }
            val maxLen = trackPcm.maxOfOrNull { it.size } ?: 0
            if (maxLen == 0) {
                withContext(Dispatchers.Main) { stopPlayback(); statusText = "Грешка при декодиране." }
                return@launch
            }
            val audioTrack = AudioTrack.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT) * 2)
                .build()
            audioTrack.play()
            val clickSamples = generateClick(sampleRate)
            val beatSamples = ((60.0 / bpm.coerceIn(40f, 240f)) * sampleRate).toInt().coerceAtLeast(1)
            val shiftSamples = ((latencyMs / 1000.0) * sampleRate).toInt()
            try {
                if (metronomeEnabled && countInBars > 0) {
                    val total = countInBars * 4 * beatSamples
                    var pos = 0
                    while (pos < total && isPlaying) {
                        val out = ShortArray(2048) { i ->
                            val idx = pos + i
                            val cIdx = idx % beatSamples
                            if (idx < total && cIdx < clickSamples.size) clickSamples[cIdx] else 0
                        }
                        audioTrack.write(out, 0, out.size)
                        pos += out.size
                    }
                }
                var pos = 0
                val chunk = 2048
                while (pos < maxLen && isPlaying) {
                    val out = ShortArray(chunk)
                    for (i in 0 until chunk) {
                        val idx = pos + i
                        if (idx >= maxLen) break
                        var acc = 0.0
                        tracks.forEachIndexed { tIdx, t ->
                            val active = if (anySolo) t.solo else !t.muted
                            if (active) {
                                val src = if (tIdx == tracks.lastIndex) idx + shiftSamples else idx
                                if (src in trackPcm[tIdx].indices) acc += trackPcm[tIdx][src] * t.volume
                            }
                        }
                        if (metronomeEnabled) {
                            val cIdx = idx % beatSamples
                            if (cIdx < clickSamples.size) acc += clickSamples[cIdx] * 0.5
                        }
                        out[i] = acc.coerceIn(Short.MIN_VALUE.toDouble(), Short.MAX_VALUE.toDouble()).toInt().toShort()
                    }
                    audioTrack.write(out, 0, out.size)
                    pos += chunk
                }
            } finally {
                recorder.stop()
                try { audioTrack.stop(); audioTrack.release() } catch (_: Exception) {}
                withContext(Dispatchers.Main) { isPlaying = false }
            }
        }
    }

    fun exportMode(mode: ExportMode) {
        if (tracks.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val sampleRate = 44100
            val decoded = tracks.map { decodeToMonoPcm16(context, it.file, sampleRate) }
            val maxLen = decoded.maxOfOrNull { it.size } ?: 0
            if (maxLen == 0) return@launch
            val shiftSamples = ((latencyMs / 1000.0) * sampleRate).toInt()
            val out = ShortArray(maxLen)
            for (i in 0 until maxLen) {
                var acc = 0.0
                when (mode) {
                    ExportMode.MIX -> tracks.forEachIndexed { idx, t ->
                        val active = if (anySolo) t.solo else !t.muted
                        if (active) {
                            val src = if (idx == tracks.lastIndex) i + shiftSamples else i
                            if (src in decoded[idx].indices) acc += decoded[idx][src] * t.volume
                        }
                    }
                    ExportMode.INSTRUMENTAL -> tracks.forEachIndexed { idx, t ->
                        if (!t.muted && !t.name.contains("vocal", true) && i in decoded[idx].indices) {
                            acc += decoded[idx][i] * t.volume
                        }
                    }
                    ExportMode.SOLO -> {
                        val live = File(stemsDir, "live_take.wav")
                        val livePcm = if (live.exists()) decodeToMonoPcm16(context, live, sampleRate) else decoded.last()
                        val src = i + shiftSamples
                        if (src in livePcm.indices) acc += livePcm[src]
                    }
                }
                out[i] = acc.coerceIn(Short.MIN_VALUE.toDouble(), Short.MAX_VALUE.toDouble()).toInt().toShort()
            }
            val target = publishExportFile(context, stemsDir, mode.fileName, out, sampleRate)
            withContext(Dispatchers.Main) { statusText = "Експортирано: $target" }
        }
    }

    Scaffold(modifier = Modifier.fillMaxSize().safeDrawingPadding()) { inner ->
        Column(
            modifier = Modifier.fillMaxSize().padding(inner).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("StemStudio", style = MaterialTheme.typography.headlineSmall)
            Text(statusText, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { pickSongLauncher.launch(arrayOf("audio/*")) }) { Text("Зареди песен") }
                OutlinedButton(onClick = { pickFolderLauncher.launch(null) }) { Text("Папка запис") }
                OutlinedButton(onClick = {
                    StudioPrefs.setExportTreeUri(context, null)
                    exportFolderLabel = "По подразбиране (stems)"
                }) { Text("Нулирай") }
            }
            Text("Запис: $exportFolderLabel", style = MaterialTheme.typography.labelSmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = metronomeEnabled, onCheckedChange = { metronomeEnabled = it })
                Text("${bpm.toInt()} BPM")
                Slider(value = bpm, onValueChange = { bpm = it }, valueRange = 60f..200f, modifier = Modifier.weight(1f))
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Отброяване: ${countInBars}t")
                Button(onClick = { countInBars = (countInBars + 1).coerceAtMost(4) }) { Text("+") }
                OutlinedButton(onClick = { countInBars = (countInBars - 1).coerceAtLeast(0) }) { Text("-") }
            }
            Text("Латентност: ${latencyMs.toInt()} ms")
            Slider(value = latencyMs, onValueChange = { latencyMs = it }, valueRange = -200f..200f)
            LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(tracks, key = { it.id }) { t ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(8.dp)) {
                            Text(t.name)
                            Slider(
                                value = t.volume,
                                onValueChange = { v -> tracks = tracks.map { if (it.id == t.id) it.copy(volume = v) else it } },
                                valueRange = 0f..1.5f
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(selected = t.muted, onClick = { tracks = tracks.map { if (it.id == t.id) it.copy(muted = !it.muted) else it } }, label = { Text("Mute") })
                                FilterChip(selected = t.solo, onClick = { tracks = tracks.map { if (it.id == t.id) it.copy(solo = !it.solo) else it } }, label = { Text("Solo") })
                            }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { if (isPlaying) stopPlayback() else startPlayback(false) }, modifier = Modifier.weight(1f)) {
                    Text(if (isPlaying) "Stop" else "Play")
                }
                Button(onClick = { if (isPlaying) stopPlayback() else startPlayback(true) }, modifier = Modifier.weight(1f)) {
                    Text(if (isPlaying) "Stop Rec" else "Свири + Запис")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ExportMode.entries.forEach { mode ->
                    OutlinedButton(onClick = { exportMode(mode) }, modifier = Modifier.weight(1f)) { Text(mode.label) }
                }
            }
        }
    }
}

private fun queryDisplayName(context: android.content.Context, uri: Uri): String? {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (i >= 0) return c.getString(i)
        }
    }
    return null
}

private fun generateClick(sampleRate: Int): ShortArray {
    val len = (sampleRate * 0.03).toInt()
    return ShortArray(len) { i ->
        val env = 1.0 - (i.toDouble() / len)
        (sin(2.0 * PI * 1200.0 * i / sampleRate) * env * Short.MAX_VALUE * 0.5).toInt().toShort()
    }
}

fun decodeToMonoPcm16(context: android.content.Context, file: File, targetRate: Int): ShortArray {
    val extractor = MediaExtractor()
    val out = ByteArrayOutputStream()
    return try {
        extractor.setDataSource(file.absolutePath)
        val trackIdx = (0 until extractor.trackCount).firstOrNull { i ->
            (extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")
        } ?: return ShortArray(0)
        extractor.selectTrack(trackIdx)
        val fmt = extractor.getTrackFormat(trackIdx)
        val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return ShortArray(0)
        val channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(fmt, null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        var inEos = false
        var outEos = false
        while (!outEos) {
            if (!inEos) {
                val idx = codec.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    val buf = codec.getInputBuffer(idx)
                    val size = if (buf != null) extractor.readSampleData(buf, 0) else -1
                    if (size < 0) {
                        codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inEos = true
                    } else {
                        codec.queueInputBuffer(idx, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val oIdx = codec.dequeueOutputBuffer(info, 10_000)
            if (oIdx >= 0) {
                val buf = codec.getOutputBuffer(oIdx)
                if (buf != null && info.size > 0) {
                    val b = ByteArray(info.size)
                    buf.get(b)
                    out.write(b)
                }
                codec.releaseOutputBuffer(oIdx, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outEos = true
            }
        }
        codec.stop(); codec.release()
        val bytes = out.toByteArray()
        val samples = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        if (channels <= 1) samples else ShortArray(samples.size / channels) { i ->
            var sum = 0
            for (c in 0 until channels) sum += samples[i * channels + c]
            (sum / channels).toShort()
        }
    } catch (_: Exception) {
        ShortArray(0)
    } finally {
        extractor.release()
    }
}
