package com.sofia.stemstudio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

data class SeparationResult(val stems: List<File>, val usedModel: String?, val frames: Int)

object StemSeparator {
    const val RATE = 44100
    const val WINDOW = 343980
    private const val OVERLAP = WINDOW / 4
    private const val STEP = WINDOW - OVERLAP
    private const val MODEL = "htdemucs_6s_fp16weights.onnx"
    val names = listOf("drums", "bass", "other", "vocals", "guitar", "piano")

    // One independent engine: no Activity or UI state. Outputs sample-aligned stereo WAVs.
    fun separateToFolder(
        context: Context, sourceAudio: File, outputDir: File,
        progress: (Int) -> Unit = {}, cancelled: () -> Boolean = { false }, stage: (String) -> Unit = {}
    ): SeparationResult {
        require(outputDir.isDirectory || outputDir.mkdirs())
        stage("Подготовка на модела")
        val modelFile = File(context.filesDir, MODEL)
        if (!modelFile.isFile) {
            val part = File(context.filesDir, "$MODEL.part")
            try {
                context.assets.open("models/$MODEL").use { input ->
                    part.outputStream().use { input.copyTo(it) }
                }
                check(part.renameTo(modelFile)) { "Не може да се запише моделът." }
            } finally { part.delete() }
        }
        check(modelFile.length() > 100_000_000L) { "Липсва работещ AI модел." }
        val raw = File(outputDir, "input.pcm.tmp")
        val created = mutableListOf<StereoWavSink>()
        try {
            stage("Декодиране на аудиото")
            val format = decodePcm(sourceAudio, raw, cancelled)
            val sourceFrames = raw.length() / (2 * format.channels)
            check(sourceFrames > 0) { "Грешка при декодиране." }
            val total = (sourceFrames * RATE / format.rate).toInt()
            require(total > 0) { "Празен запис." }
            require(total <= RATE * 60 * 20) { "Максимална дължина: 20 минути." }
            val files = names.mapIndexed { i,name -> File(outputDir, "stem_%02d_%s.wav".format(i+1, name)) }
            files.forEach { created.add(StereoWavSink(it)) }
            val env = OrtEnvironment.getEnvironment()
            OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(2)
                opts.setInterOpNumThreads(1)
                opts.setCPUArenaAllocator(false)
                opts.setMemoryPatternOptimization(false)
                stage("Зареждане на AI модела")
                env.createSession(modelFile.absolutePath, opts).use { session ->
                    check(session.inputNames.contains("mix") && session.outputNames.contains("stems"))
                    val input = FloatArray(2 * WINDOW)
                    val inBuffer = ByteBuffer.allocateDirect(2 * WINDOW * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                    val data = ByteBuffer.allocateDirect(names.size * 2 * WINDOW * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                    OnnxTensor.createTensor(env, inBuffer, longArrayOf(1,2,WINDOW.toLong())).use { tensor ->
                    OnnxTensor.createTensor(env, data, longArrayOf(1,names.size.toLong(),2,WINDOW.toLong())).use { output ->
                    val tails = Array(names.size) { FloatArray(2 * OVERLAP) }
                    val energy = DoubleArray(names.size)
                    RandomAccessFile(raw, "r").use { raf ->
                        var start = 0
                        var first = true
                        while (start < total) {
                            if (cancelled()) throw InterruptedException("Отказано.")
                            val count = min(WINDOW, total-start)
                            readResampledWindow(raf, format, sourceFrames, start, count, input)
                            val last = start + WINDOW >= total
                            val emit = if (last) count else STEP
                            inBuffer.clear(); inBuffer.put(input); inBuffer.rewind()
                            stage("AI блок ${start / STEP + 1} от ${1 + (max(0,total-WINDOW) + STEP - 1) / STEP}")
                            session.run(mapOf("mix" to tensor), mapOf("stems" to output)).use { _ ->
                                    stage("Запис на пистите")
                                    for (s in names.indices) {
                                        val offset=s*2*WINDOW
                                        val pcm=ShortArray(emit*2)
                                        for(i in 0 until emit) {
                                            val alpha=if(!first && i<OVERLAP) i.toFloat()/OVERLAP else 1f
                                            for(c in 0..1) {
                                                val fresh=data.get(offset+c*WINDOW+i)
                                                check(fresh.isFinite()) { "Невалиден AI резултат." }
                                                val sample=if(!first && i<OVERLAP) tails[s][c*OVERLAP+i]*(1f-alpha)+fresh*alpha else fresh
                                                energy[s]+=sample.toDouble()*sample
                                                pcm[2*i+c]=(sample.coerceIn(-1f, 0.999969f)*32768f).roundToInt().toShort()
                                            }
                                        }
                                        created[s].append(pcm)
                                        if(!last) for(c in 0..1) for(i in 0 until OVERLAP)
                                            tails[s][c*OVERLAP+i]=data.get(offset+c*WINDOW+STEP+i)
                                    }
                            }
                            progress(((start+emit).toLong()*100/total).toInt())
                            first=false
                            if(last) break
                            start+=STEP
                        }
                    }
                    created.forEach { it.close() }
                    // Drop only effectively silent estimated stems. "Other" remains a residual,
                    // not a claim that arbitrary instruments have been separately identified.
                    val rms=energy.map { sqrt(it/(2.0*total)) }
                    val peak=rms.maxOrNull() ?: 0.0
                    check(peak>1e-7) { "Няма открит звуков сигнал." }
                    val accepted=files.filterIndexed { i,_ -> rms[i] >= max(1e-6, peak*0.001) }
                    check(accepted.isNotEmpty())
                    return SeparationResult(accepted, "HT-Demucs 6s", total)
                    }
                    }
                }
            }
        } catch(t: Throwable) {
            created.forEach { runCatching { it.close() } }
            throw t
        } finally { raw.delete() }
    }

    private data class PcmFormat(val rate:Int, val channels:Int)

    private fun decodePcm(file:File, raw:File, cancelled:()->Boolean):PcmFormat {
        val extractor=MediaExtractor()
        var decoder:MediaCodec?=null
        try {
            extractor.setDataSource(file.absolutePath)
            val index=(0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true
            } ?: error("Няма аудиописта.")
            extractor.selectTrack(index)
            val initial=extractor.getTrackFormat(index)
            var format=PcmFormat(initial.getInteger(MediaFormat.KEY_SAMPLE_RATE),initial.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            val mime=initial.getString(MediaFormat.KEY_MIME) ?: error("Неподдържан формат.")
            val codec=MediaCodec.createDecoderByType(mime)
            decoder=codec
            codec.configure(initial,null,null,0)
            codec.start()
            val info=MediaCodec.BufferInfo()
            var inputEnded=false
            var ended=false
            var empty=0
            raw.outputStream().buffered().use { stream ->
                while(!ended) {
                    if(cancelled()) throw InterruptedException("Отказано.")
                    if(!inputEnded) {
                        val i=codec.dequeueInputBuffer(10000)
                        if(i>=0) {
                            val buffer=codec.getInputBuffer(i) ?: error("Декодерът не отговаря.")
                            buffer.clear()
                            val size=extractor.readSampleData(buffer,0)
                            if(size<0) {
                                codec.queueInputBuffer(i,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEnded=true
                            } else {
                                codec.queueInputBuffer(i,0,size,extractor.sampleTime,0)
                                extractor.advance()
                            }
                        }
                    }
                    when(val o=codec.dequeueOutputBuffer(info,10000)) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val f=codec.outputFormat
                            format=PcmFormat(f.getInteger(MediaFormat.KEY_SAMPLE_RATE),f.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                            check(!f.containsKey(MediaFormat.KEY_PCM_ENCODING) || f.getInteger(MediaFormat.KEY_PCM_ENCODING)==AudioFormat.ENCODING_PCM_16BIT)
                            check(format.channels in 1..2 && format.rate in 8000..192000) { "Нужен е моно или стерео запис." }
                            empty=0
                        }
                        MediaCodec.INFO_TRY_AGAIN_LATER -> { if(++empty>1500) error("Декодирането не отговаря.") }
                        else -> if(o>=0) {
                            empty=0
                            try {
                                if(info.size>0) {
                                    val b=codec.getOutputBuffer(o) ?: error("Липсва PCM.")
                                    b.position(info.offset); b.limit(info.offset+info.size)
                                    val bytes=ByteArray(info.size); b.get(bytes); stream.write(bytes)
                                }
                                ended=(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0
                            } finally { codec.releaseOutputBuffer(o,false) }
                        }
                    }
                }
            }
            check(format.channels in 1..2 && format.rate>0)
            return format
        } finally {
            decoder?.let { runCatching { it.stop() }; it.release() }
            extractor.release()
        }
    }

    private fun readResampledWindow(raf:RandomAccessFile, fmt:PcmFormat, frames:Long, start:Int, count:Int, out:FloatArray) {
        out.fill(0f)
        val first=(start.toLong()*fmt.rate/RATE).coerceIn(0,frames-1)
        val last=((start.toLong()+count-1)*fmt.rate/RATE+1).coerceIn(first,frames-1)
        val bytes=ByteArray(((last-first+1)*fmt.channels*2).toInt())
        raf.seek(first*fmt.channels*2)
        raf.readFully(bytes)
        val pcm=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for(i in 0 until count) {
            val absolute=(start.toLong()+i).toDouble()*fmt.rate/RATE
            val base=(floor(absolute).toLong()-first).toInt().coerceIn(0,(last-first).toInt())
            val next=min(base+1,(last-first).toInt())
            val fract=(absolute-floor(absolute)).toFloat()
            for(c in 0..1) {
                val chan=min(c,fmt.channels-1)
                val a=pcm.get(base*fmt.channels+chan).toFloat()
                val b=pcm.get(next*fmt.channels+chan).toFloat()
                out[c*WINDOW+i]=(a+(b-a)*fract)/32768f
            }
        }
    }
}

internal class StereoWavSink(private val file:File):AutoCloseable {
    private val raf=RandomAccessFile(file,"rw").apply { setLength(0);write(ByteArray(44)) }
    private var bytes=0
    private var closed=false
    fun append(samples:ShortArray) {
        check(!closed && samples.size%2==0)
        val b=ByteBuffer.allocate(samples.size*2).order(ByteOrder.LITTLE_ENDIAN)
        b.asShortBuffer().put(samples)
        raf.write(b.array());bytes+=b.capacity()
    }
    override fun close() {
        if(closed)return
        closed=true
        val h=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36+bytes).put("WAVEfmt ".toByteArray())
        h.putInt(16).putShort(1.toShort()).putShort(2.toShort()).putInt(44100).putInt(176400)
        h.putShort(4.toShort()).putShort(16.toShort()).put("data".toByteArray()).putInt(bytes)
        raf.seek(0);raf.write(h.array());raf.close()
    }
}
