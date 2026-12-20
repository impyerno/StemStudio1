package com.sofia.stemstudio.audio

import android.annotation.SuppressLint
import android.media.*
import com.sofia.stemstudio.model.StemTrack
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.roundToInt

class StemAudioEngine(private val sampleRate: Int = 44100) {

    @Volatile private var isPlaying = false
    @Volatile private var isRecording = false

    private var playbackThread: Thread? = null
    private var recordThread: Thread? = null

    fun playAndOptionallyRecord(
        tracks: List<StemTrack>,
        recordOutput: File? = null,
        onFinished: () -> Unit = {}
    ) {
        stop()
        isPlaying = true
        isRecording = recordOutput != null

        val activeTracks = filterActiveTracks(tracks)
        if (recordOutput != null) {
            startRecording(recordOutput)
        }

        playbackThread = thread(start = true) {
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .build()

            val streams = activeTracks.mapNotNull { track ->
                if (!track.file.exists()) return@mapNotNull null
                val dis = DataInputStream(BufferedInputStream(FileInputStream(track.file)))
                dis.skipBytes(44)
                Pair(track, dis)
            }

            val chunkSamples = 1024
            val mixBuffer = FloatArray(chunkSamples)
            val tempBytes = ByteArray(chunkSamples * 2)
            val outBytes = ByteArray(chunkSamples * 2)

            audioTrack.play()

            while (isPlaying) {
                mixBuffer.fill(0f)
                var anyDataLeft = false

                for ((track, stream) in streams) {
                    val read = stream.read(tempBytes)
                    if (read > 0) {
                        anyDataLeft = true
                        val samplesRead = read / 2
                        val bb = ByteBuffer.wrap(tempBytes, 0, read).order(ByteOrder.LITTLE_ENDIAN)
                        for (i in 0 until samplesRead) {
                            mixBuffer[i] += bb.short * track.volume
                        }
                    }
                }

                if (!anyDataLeft) break

                val outBb = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until chunkSamples) {
                    val clamped = mixBuffer[i].roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    outBb.putShort(clamped.toShort())
                }
                audioTrack.write(outBytes, 0, outBytes.size)
            }

            streams.forEach { it.second.close() }
            audioTrack.stop()
            audioTrack.release()
            isPlaying = false
            isRecording = false
            onFinished()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRecording(outputFile: File) {
        recordThread = thread(start = true) {
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val sources = listOf(
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.DEFAULT
            )
            var recorder: AudioRecord? = null
            for (source in sources) {
                val candidate = AudioRecord(
                    source,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    recorder = candidate
                    break
                }
                candidate.release()
            }
            if (recorder == null) return@thread

            val fos = FileOutputStream(outputFile)
            fos.write(ByteArray(44))
            val buffer = ByteArray(minBuf)

            recorder.startRecording()
            while (isRecording) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    fos.write(buffer, 0, read)
                }
            }

            recorder.stop()
            recorder.release()
            fos.flush()
            fos.close()

            RandomAccessFile(outputFile, "rw").use { raf ->
                WavHeader.writeWavHeader(raf, sampleRate = sampleRate, channels = 1, bitsPerSample = 16)
            }
        }
    }

    fun exportMix(
        tracks: List<StemTrack>,
        outputFile: File,
        soloOffsetMs: Int = 0
    ) {
        val activeTracks = filterActiveTracks(tracks)
        val streams = activeTracks.mapNotNull { track ->
            if (!track.file.exists()) return@mapNotNull null
            val dis = DataInputStream(BufferedInputStream(FileInputStream(track.file)))
            dis.skipBytes(44)
            if (track.isRecordedTake && soloOffsetMs > 0) {
                val skipBytes = (sampleRate * (soloOffsetMs / 1000.0) * 2).toInt()
                dis.skipBytes(skipBytes)
            }
            Pair(track, dis)
        }

        val chunkSamples = 2048
        val mixBuffer = FloatArray(chunkSamples)
        val tempBytes = ByteArray(chunkSamples * 2)
        val outBytes = ByteArray(chunkSamples * 2)

        FileOutputStream(outputFile).use { fos ->
            fos.write(ByteArray(44))
            while (true) {
                mixBuffer.fill(0f)
                var anyData = false

                for ((track, stream) in streams) {
                    val read = stream.read(tempBytes)
                    if (read > 0) {
                        anyData = true
                        val samplesRead = read / 2
                        val bb = ByteBuffer.wrap(tempBytes, 0, read).order(ByteOrder.LITTLE_ENDIAN)
                        for (i in 0 until samplesRead) {
                            mixBuffer[i] += bb.short * track.volume
                        }
                    }
                }
                if (!anyData) break

                val outBb = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until chunkSamples) {
                    val clamped = mixBuffer[i].roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    outBb.putShort(clamped.toShort())
                }
                fos.write(outBytes)
            }
        }

        streams.forEach { it.second.close() }
        RandomAccessFile(outputFile, "rw").use { raf ->
            WavHeader.writeWavHeader(raf, sampleRate = sampleRate, channels = 1, bitsPerSample = 16)
        }
    }

    fun stop() {
        isPlaying = false
        isRecording = false
    }

    private fun filterActiveTracks(tracks: List<StemTrack>): List<StemTrack> {
        val hasSolo = tracks.any { it.isSolo }
        return tracks.filter { if (hasSolo) it.isSolo else !it.isMuted }
    }
}
