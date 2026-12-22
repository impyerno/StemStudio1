package com.sofia.stemstudio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import io.github.jpaauwe.demucsengine.NativeEngine
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

data class SeparationResult(val stems: List<File>, val usedModel: String?, val frames: Int)

object StemSeparator {
    const val RATE = 44100
    private const val MODEL = "htdemucs_6s.safetensors"
    val names = listOf("drums", "bass", "other", "vocals", "guitar", "piano")

    // Independent mobile engine; one concurrent segment to constrain peak memory.
    @Synchronized
    fun separateToFolder(context: Context, sourceAudio: File, outputDir: File,
        progress: (Int) -> Unit = {}, cancelled: () -> Boolean = { false }, stage: (String) -> Unit = {}): SeparationResult {
        require(outputDir.isDirectory || outputDir.mkdirs())
        val weights=File(context.filesDir, MODEL)
        stage("Подготовка на мобилния модел")
        if(!weights.isFile) {
            val partial=File(context.filesDir,"$MODEL.part")
            try {
                context.assets.open("models/$MODEL").use { input -> partial.outputStream().use { input.copyTo(it) } }
                check(partial.renameTo(weights)) { "Не може да се запише моделът." }
            } finally { partial.delete() }
        }
        check(weights.length()>50_000_000L) { "Липсва мобилен AI модел." }
        val raw=File(outputDir,"input.f32.tmp")
        val prepared=File(outputDir,"prepared.f32.tmp")
        try {
            stage("Декодиране на аудиото")
            val format=decodePcm(sourceAudio,raw,cancelled)
            val sourceFrames=raw.length()/(4*format.channels)
            require(sourceFrames>=1024) { "Записът е прекалено кратък." }
            require(sourceFrames.toDouble()/format.rate<=20*60) { "Максимална дължина: 20 минути." }
            if(cancelled()) throw InterruptedException("Отказано.")
            stage("Подготовка на звука")
            NativeEngine.prepareInput(raw.absolutePath,format.rate,format.channels,prepared.absolutePath) { _,_ -> !cancelled() }
            raw.delete()
            val total=(prepared.length()/8).toInt()
            check(total>0 && prepared.length()%8==0L)
            if(cancelled()) throw InterruptedException("Отказано.")
            stage("Зареждане на мобилния AI модел")
            NativeEngine.loadModel(weights.absolutePath)
            if(cancelled()) throw InterruptedException("Отказано.")
            stage("AI разделяне (Lite / CPU)")
            val rms=NativeEngine.separate(prepared.absolutePath,outputDir.absolutePath,threads=1,computeThreads=2,gpu=false) { fraction,_ ->
                progress((fraction*100).toInt().coerceIn(0,100)); !cancelled()
            }
            check(rms.size==names.size && rms.all { it.isFinite() })
            val peak=rms.maxOrNull() ?: 0.0
            check(peak>1e-7) { "Няма открит звуков сигнал." }
            val out=names.map { File(outputDir,"$it.wav") }
            check(out.all { it.length()==44L+4L*total }) { "Пистите са с различна дължина." }
            val accepted=out.filterIndexed { i,_ -> rms[i] >= max(1e-6,peak*.001) }
            check(accepted.isNotEmpty())
            return SeparationResult(accepted,"HT-Demucs 6s Lite",total)
        } finally { raw.delete(); prepared.delete() }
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
                                    check(info.size%2==0) { "Невалиден PCM буфер." }
                                    val pcm=b.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                    val bytes=ByteBuffer.allocate(info.size*2).order(ByteOrder.LITTLE_ENDIAN)
                                    while(pcm.hasRemaining()) bytes.putFloat(pcm.get()/32768f)
                                    stream.write(bytes.array())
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
