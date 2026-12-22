package com.sofia.stemstudio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.RandomAccessFile

object AacExport {
    // The input is our canonical stereo PCM16 44.1 kHz WAV, not an arbitrary container.
    fun encode(wav:File,dest:File,cancelled:()->Boolean={false}) {
        val fmt=MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,44100,2)
        fmt.setInteger(MediaFormat.KEY_AAC_PROFILE,MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        fmt.setInteger(MediaFormat.KEY_BIT_RATE,256000)
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,16384)
        val codec=MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var mux:MediaMuxer?=null
        var muxStarted=false
        try {
            codec.configure(fmt,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val target=MediaMuxer(dest.absolutePath,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mux=target
            val info=MediaCodec.BufferInfo()
            var track=-1;var eosIn=false;var eosOut=false;var frames=0L
            var idle=0
            RandomAccessFile(wav,"r").use { input ->
                input.seek(44)
                while(!eosOut) {
                    if(cancelled())throw InterruptedException("Отказано.")
                    if(!eosIn) {
                        val i=codec.dequeueInputBuffer(10000)
                        if(i>=0) {
                            val b=codec.getInputBuffer(i) ?: error("AAC кодерът не отговаря.")
                            b.clear();val n=minOf(b.remaining(),16384).and(-4)
                            val len=minOf(n.toLong(),input.length()-input.filePointer).toInt()
                            val pts=frames*1_000_000L/44100
                            if(len<=0){
                                codec.queueInputBuffer(i,0,0,pts,MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                eosIn=true
                            }else{
                                val bytes=ByteArray(len);input.readFully(bytes);b.put(bytes)
                                codec.queueInputBuffer(i,0,len,pts,0);frames+=len/4
                            }
                        }
                    }
                    val o=codec.dequeueOutputBuffer(info,10000)
                    when {
                        o==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(!muxStarted);track=target.addTrack(codec.outputFormat);target.start();muxStarted=true;idle=0
                        }
                        o>=0 -> {
                            idle=0
                            try {
                                if(info.size>0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG)==0) {
                                    check(muxStarted)
                                    val b=codec.getOutputBuffer(o) ?: error("Липсва AAC.")
                                    b.position(info.offset);b.limit(info.offset+info.size)
                                    target.writeSampleData(track,b,info)
                                }
                                eosOut=(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0
                            } finally {codec.releaseOutputBuffer(o,false)}
                        }
                        else -> {if(++idle>1500)error("AAC кодерът не отговаря.")}
                    }
                }
            }
        }finally{
            runCatching {codec.stop()};codec.release()
            if(muxStarted)runCatching {mux?.stop()}
            mux?.release()
        }
        check(dest.isFile && dest.length()>0) { "Неуспешен M4A износ." }
    }
}
