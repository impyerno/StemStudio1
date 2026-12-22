package com.sofia.stemstudio

import android.media.*
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.*

data class MixerTrack(val file: File, val label: String, val volume:Float=1f, val muted:Boolean=false,
                      val solo:Boolean=false, val pan:Float=0f, val recorded:Boolean=false)

object StemMix {
    fun active(tracks:List<MixerTrack>):List<MixerTrack> =
        if(tracks.any { it.solo }) tracks.filter { it.solo && !it.muted } else tracks.filterNot { it.muted }
    class Session(tracks:List<MixerTrack>):AutoCloseable {
        private val streams=tracks.associate { it.file to RandomAccessFile(it.file,"r") }
        val totalFrames=streams.values.maxOfOrNull { (it.length()-44).coerceAtLeast(0L)/4 }?.toInt() ?: 0
        fun mix(tracks:List<MixerTrack>, start:Int, count:Int, latencyFrames:Int=0):ShortArray {
            val sums=FloatArray(count*2)
            val chosen=active(tracks)
            for(t in chosen) {
                val reader=streams[t.file] ?: continue
                val offset=if(t.recorded) latencyFrames else 0
                val src=start+offset
                val pad=(-src).coerceIn(0,count)
                val from=max(0,src)
                val available=min(count-pad, ((reader.length()-44)/4-from).toInt().coerceAtLeast(0))
                if(available<=0)continue
                val bytes=ByteArray(available*4)
                reader.seek(44L+4L*from);reader.readFully(bytes)
                val pcm=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val left=t.volume*(1f-max(0f,t.pan))
                val right=t.volume*(1f-max(0f,-t.pan))
                for(i in 0 until available) {
                    sums[2*(i+pad)]+=pcm.get(2*i)*left
                    sums[2*(i+pad)+1]+=pcm.get(2*i+1)*right
                }
            }
            return ShortArray(sums.size) { sums[it].roundToInt().coerceIn(-32768,32767).toShort() }
        }
        override fun close(){ streams.values.forEach { it.close() } }
    }
    fun export(tracks:List<MixerTrack>,file:File,latency:Int,cancelled:()->Boolean={false}) {
        require(active(tracks).isNotEmpty()) { "Няма избрана писта." }
        Session(tracks).use { session ->
            StereoWavSink(file).use { sink ->
                var pos=0
                while(pos<session.totalFrames) {
                    if(cancelled())throw InterruptedException("Отказано.")
                    val n=min(4096,session.totalFrames-pos)
                    sink.append(session.mix(tracks,pos,n,latency))
                    pos+=n
                }
            }
        }
    }
}

class StemPlayer {
    val controls=AtomicReference<List<MixerTrack>>(emptyList())
    val playing=AtomicBoolean(false)
    @Volatile var speed=1f
    @Volatile var latencyFrames=0
    @Volatile var loopStart=-1
    @Volatile var loopEnd=-1
    @Volatile var position=0
    @Volatile var duration=0
    private var thread:Thread?=null
    fun start(tracks:List<MixerTrack>, record:File?=null, onFinished:(Throwable?)->Unit) {
        check(thread?.isAlive!=true) { "Изчакай спирането." }
        controls.set(tracks);playing.set(true);position=0
        thread=Thread {
            var audio:AudioTrack?=null
            val mic=if(record!=null) MicTake(record) else null
            var failure:Throwable?=null
            try {
                StemMix.Session(tracks).use { session ->
                    duration=session.totalFrames
                    val buffer=AudioTrack.getMinBufferSize(44100,AudioFormat.CHANNEL_OUT_STEREO,AudioFormat.ENCODING_PCM_16BIT)
                    check(buffer>0)
                    val output=AudioTrack.Builder()
                        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setAudioFormat(AudioFormat.Builder().setSampleRate(44100).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(max(buffer*2,16384)).build()
                    audio=output
                    check(output.state==AudioTrack.STATE_INITIALIZED)
                    mic?.start()
                    output.play()
                    var applied=1f
                    var pos=0
                    while(playing.get()) {
                        val target=speed
                        if(target!=applied) {
                            output.playbackParams=PlaybackParams().setSpeed(target).setPitch(1f)
                            applied=target
                        }
                        val a=loopStart;val b=loopEnd
                        val loop=record==null && a>=0 && b>a && b<=session.totalFrames
                        if(loop && pos>=b)pos=a
                        if(pos>=session.totalFrames)break
                        val count=min(2048,(if(loop)b else session.totalFrames)-pos)
                        if(count<=0)break
                        val pcm=session.mix(controls.get(),pos,count,latencyFrames)
                        var off=0
                        while(off<pcm.size && playing.get()) {
                            val written=output.write(pcm,off,pcm.size-off)
                            check(written>0) { "Грешка при възпроизвеждане." }
                            off+=written
                        }
                        pos+=count;position=pos
                    }
                }
            } catch(t:Throwable) { failure=t } finally {
                playing.set(false)
                mic?.stop()
                audio?.let { runCatching { it.stop() }; it.release() }
                onFinished(failure)
            }
        }.also { it.start() }
    }
    fun stop(){ playing.set(false) }
}

private class MicTake(private val file:File) {
    private val recording=AtomicBoolean(false)
    private var thread:Thread?=null
    private var mic:AudioRecord?=null
    @android.annotation.SuppressLint("MissingPermission")
    fun start(){
        val size=AudioRecord.getMinBufferSize(44100,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
        check(size>0)
        val r=AudioRecord(MediaRecorder.AudioSource.MIC,44100,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,size*2)
        check(r.state==AudioRecord.STATE_INITIALIZED)
        mic=r
        r.startRecording(); recording.set(true)
        thread=Thread {
            StereoWavSink(file).use { sink ->
                val data=ShortArray(2048)
                while(recording.get()) {
                    val n=r.read(data,0,data.size)
                    if(n<=0) break
                    val stereo=ShortArray(n*2){data[it/2]}
                    sink.append(stereo)
                }
            }
        }.also {it.start()}
    }
    fun stop(){
        recording.set(false);mic?.let { runCatching{it.stop()} }
        thread?.join(2000)
        mic?.release();mic=null
    }
}
