package com.sofia.stemstudio
import org.junit.Test
import org.junit.Assert.*
import java.io.File
import java.nio.file.Files
class StemMixTest {
    @Test fun muteSoloAndPanShareTimeline() {
        val folder=Files.createTempDirectory("stemmix").toFile()
        val a=File(folder,"a.wav");val b=File(folder,"b.wav")
        StereoWavSink(a).use{it.append(shortArrayOf(1000,2000,3000,4000))}
        StereoWavSink(b).use{it.append(shortArrayOf(100,200,300,400))}
        val one=MixerTrack(a,"a");val two=MixerTrack(b,"b")
        StemMix.Session(listOf(one,two)).use { m ->
            assertEquals(2,m.totalFrames)
            assertArrayEquals(shortArrayOf(1100,2200,3300,4400),m.mix(listOf(one,two),0,2))
            assertArrayEquals(shortArrayOf(100,200,300,400),m.mix(listOf(one.copy(muted=true),two),0,2))
            assertArrayEquals(shortArrayOf(1000,2000,3000,4000),m.mix(listOf(one.copy(solo=true),two),0,2))
            assertArrayEquals(shortArrayOf(0,2000,0,4000),m.mix(listOf(one.copy(pan=1f,solo=true),two),0,2))
        }
        folder.deleteRecursively()
    }
    @Test fun offsetOnlyMovesRecordedTrack(){
        val folder=Files.createTempDirectory("stemmix").toFile()
        val a=File(folder,"a.wav");val b=File(folder,"b.wav")
        StereoWavSink(a).use{it.append(shortArrayOf(1000,1000,2000,2000))}
        StereoWavSink(b).use{it.append(shortArrayOf(0,0,500,500))}
        val ts=listOf(MixerTrack(a,"a"),MixerTrack(b,"b",recorded=true))
        StemMix.Session(ts).use{assertArrayEquals(shortArrayOf(1500,1500,2000,2000),it.mix(ts,0,2,1))}
        folder.deleteRecursively()
    }
}
