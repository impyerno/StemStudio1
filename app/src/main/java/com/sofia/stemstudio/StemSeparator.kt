package com.sofia.stemstudio

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import java.io.File
import java.nio.FloatBuffer

data class SeparationResult(
    val stems: List<File>,
    val usedModel: String?
)

object StemSeparator {
    fun separateToFolder(context: Context, sourceAudio: File, outputDir: File): SeparationResult {
        outputDir.mkdirs()
        val cached = outputDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith(sourceAudio.nameWithoutExtension + "_stem_") && it.extension.equals("wav", true) }
            ?.sortedBy { it.name }
            .orEmpty()
        if (cached.isNotEmpty()) {
            return SeparationResult(cached, "cache")
        }

        val modelName = context.assets.list("models")
            ?.firstOrNull { it.endsWith(".onnx", true) }

        val sampleRate = 44100
        val pcm = decodeToMonoPcm16(context, sourceAudio, sampleRate)
        if (pcm.isEmpty()) return SeparationResult(emptyList(), null)

        if (modelName != null) {
            try {
                val modelFile = File(context.cacheDir, modelName)
                if (!modelFile.exists()) {
                    context.assets.open("models/$modelName").use { input ->
                        modelFile.outputStream().use { out -> input.copyTo(out) }
                    }
                }
                val env = OrtEnvironment.getEnvironment()
                env.createSession(modelFile.absolutePath).use { session ->
                    val inputName = session.inputNames.firstOrNull()
                    if (inputName != null && pcm.size <= sampleRate * 15) {
                        val floats = FloatArray(pcm.size) { i -> pcm[i] / 32768f }
                        val shape = longArrayOf(1L, 1L, floats.size.toLong())
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(floats), shape).use { tensor ->
                            session.run(mapOf(inputName to tensor)).use { results ->
                                val outFiles = mutableListOf<File>()
                                results.forEachIndexed { idx, entry ->
                                    val value = entry.value
                                    if (value is OnnxTensor) {
                                        val buf = value.floatBuffer
                                        val arr = ShortArray(buf.remaining().coerceAtMost(pcm.size)) { i ->
                                            (buf.get() * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
                                        }
                                        val f = File(outputDir, "${sourceAudio.nameWithoutExtension}_stem_${idx + 1}.wav")
                                        writeWavMono16File(f, arr, sampleRate)
                                        outFiles.add(f)
                                    }
                                }
                                if (outFiles.isNotEmpty()) {
                                    return SeparationResult(outFiles, modelName)
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        val fallbackVocals = File(outputDir, "${sourceAudio.nameWithoutExtension}_stem_1_vocals.wav")
        val fallbackInst = File(outputDir, "${sourceAudio.nameWithoutExtension}_stem_2_instrumental.wav")
        writeWavMono16File(fallbackVocals, pcm, sampleRate)
        writeWavMono16File(fallbackInst, pcm, sampleRate)
        return SeparationResult(listOf(fallbackVocals, fallbackInst), null)
    }
}
