package com.sofia.stemstudio

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object StudioPrefs {
    private const val PREFS = "stemstudio_prefs"
    private const val KEY_EXPORT_TREE_URI = "export_tree_uri"

    fun getExportTreeUri(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_EXPORT_TREE_URI, null)

    fun setExportTreeUri(context: Context, uri: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_EXPORT_TREE_URI, uri)
            .apply()
    }
}

class LiveRecorder(private val sampleRate: Int = 44100) {
    private var recorder: AudioRecord? = null
    @Volatile var recording = false
        private set

    fun start(outFile: File) {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return
        }
        recorder = rec
        recording = true
        rec.startRecording()

        Thread {
            val pcm = ArrayList<Short>()
            val buf = ShortArray(1024)
            try {
                while (recording) {
                    val read = rec.read(buf, 0, buf.size)
                    if (read > 0) {
                        for (i in 0 until read) pcm.add(buf[i])
                    }
                }
            } finally {
                try {
                    rec.stop()
                } catch (_: Exception) {
                }
                rec.release()
                recorder = null
            }
            writeWavMono16File(outFile, pcm.toShortArray(), sampleRate)
        }.start()
    }

    fun stop() {
        recording = false
    }
}

fun writeWavMono16File(file: File, pcm: ShortArray, sampleRate: Int) {
    val dataSize = pcm.size * 2
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray())
        putInt(36 + dataSize)
        put("WAVE".toByteArray())
        put("fmt ".toByteArray())
        putInt(16)
        putShort(1)
        putShort(1)
        putInt(sampleRate)
        putInt(sampleRate * 2)
        putShort(2)
        putShort(16)
        put("data".toByteArray())
        putInt(dataSize)
    }.array()
    FileOutputStream(file).use { fos ->
        fos.write(header)
        val bb = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
        bb.asShortBuffer().put(pcm)
        fos.write(bb.array())
    }
}

fun publishExportFile(context: Context, fallbackDir: File, fileName: String, pcm: ShortArray, sampleRate: Int): String {
    val tempFile = File(fallbackDir, fileName)
    writeWavMono16File(tempFile, pcm, sampleRate)

    val treeUriStr = StudioPrefs.getExportTreeUri(context) ?: return tempFile.absolutePath
    return try {
        val tree = DocumentFile.fromTreeUri(context, Uri.parse(treeUriStr))
        if (tree != null && tree.canWrite()) {
            val existing = tree.findFile(fileName)
            existing?.delete()
            val target = tree.createFile("audio/wav", fileName)
            if (target != null) {
                context.contentResolver.openOutputStream(target.uri)?.use { out ->
                    tempFile.inputStream().use { it.copyTo(out) }
                }
                return target.uri.toString()
            }
        }
        tempFile.absolutePath
    } catch (_: Exception) {
        tempFile.absolutePath
    }
}
