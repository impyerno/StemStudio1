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
    const val RATE=44100
    val names=MegaCatalog.titles.keys.toList()
    private fun sessionOptions()=OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(2);setInterOpNumThreads(1);setCPUArenaAllocator(false);setMemoryPatternOptimization(false)
    }
    private fun buf(n:Int)=ByteBuffer.allocateDirect(n*4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private fun checkMemory(context:Context,initial:Boolean=false) {
        val am=requireNotNull(context.getSystemService(android.app.ActivityManager::class.java))
        val info=android.app.ActivityManager.MemoryInfo();am.getMemoryInfo(info)
        if((initial && info.availMem<1000L*1024*1024) || (info.lowMemory && info.availMem<300L*1024*1024))
            error("Недостатъчна свободна RAM (${info.availMem/1048576} MB). Затвори ненужните приложения и опитай отново.")
    }
    private fun checkedAsset(context:Context, name:String, manifest:org.json.JSONObject):File {
        require(name=="encoder" || name=="encoder_mid" || name=="encoder_large" || MegaCatalog.titles.containsKey(name))
        val meta=manifest.getJSONObject("models").getJSONObject(name)
        val dir=File(context.cacheDir,"mega53-v03").apply{mkdirs()}
        val file=File(dir,"$name.onnx")
        val expected=meta.getLong("size");val sha=meta.getString("sha256")
        fun checksum(f:File):String {
            val md=java.security.MessageDigest.getInstance("SHA-256")
            f.inputStream().buffered().use { input -> val bytes=ByteArray(65536);while(true){val n=input.read(bytes);if(n<0)break;md.update(bytes,0,n)} }
            return md.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
        }
        if(file.length()==expected && checksum(file)==sha)return file
        val tmp=File(dir,"$name.part")
        try {
            context.assets.open("mega/$name.onnx").use{input->tmp.outputStream().use{output->input.copyTo(output)}}
            check(tmp.length()==expected && checksum(tmp)==sha){"Повреден модел $name"}
            if(file.exists())file.delete()
            check(tmp.renameTo(file))
            return file
        } finally {tmp.delete()}
    }
    private fun detect(context:Context,raw:File,format:PcmFormat,sourceFrames:Long,cancelled:()->Boolean,mode:MegaBatchPlan.Mode):Map<String,Float> {
        val labels=context.assets.open("mega/yamnet_label_list.txt").bufferedReader().use{it.readLines()}
        require(labels.size==521)
        val file=File(context.cacheDir,"yamnet-v1.tflite")
        if(file.length()!=4126810L)context.assets.open("mega/yamnet.tflite").use{input->file.outputStream().use{input.copyTo(it)}}
        val options=org.tensorflow.lite.Interpreter.Options().setNumThreads(2)
        val max=FloatArray(labels.size); val frame=FloatArray(15600);val output=Array(1){FloatArray(521)}
        val stereo=FloatArray(31200)
        org.tensorflow.lite.Interpreter(file,options).use { interpreter->
            val total=(sourceFrames*16000/format.rate).toInt()
            RandomAccessFile(raw,"r").use{r->
                for(start in MegaBatchPlan.detectionStarts(total,mode=mode)){
                    if(cancelled())throw InterruptedException("Отказано.")
                    readWindow(r,format,sourceFrames,start,min(15600,total-start),stereo,16000,15600)
                    for(i in frame.indices)frame[i]=(stereo[i]+stereo[15600+i])*0.5f
                    interpreter.run(frame,output)
                    for(i in max.indices)if(output[0][i].isFinite())max[i]=maxOf(max[i],output[0][i])
                }
            }
        }
        return labels.zip(max.toList()).toMap()
    }
    @Synchronized
    internal fun separateToFolder(context: Context, sourceAudio: File, outputDir: File,
        progress:(Int)->Unit={},cancelled:()->Boolean={false},stage:(String)->Unit={},manual:Set<String> = emptySet(),mode:MegaBatchPlan.Mode = MegaBatchPlan.Mode.FAST):SeparationResult {
        require(outputDir.isDirectory || outputDir.mkdirs());checkMemory(context,true)
        val manifest=context.assets.open("mega/manifest.json").bufferedReader().use{org.json.JSONObject(it.readText())}
        check(manifest.getInt("samples")==44032 && manifest.getInt("frames")==87)
        val am=requireNotNull(context.getSystemService(android.app.ActivityManager::class.java));val mem=android.app.ActivityManager.MemoryInfo();am.getMemoryInfo(mem)
        val canUseLarger=!File(context.cacheDir,"mega-force-small").exists()
        val large=canUseLarger && mem.availMem>=2350L*1024*1024 && manifest.getJSONObject("models").has("encoder_large")
        val mid=canUseLarger && !large && mem.availMem>=1900L*1024*1024 && manifest.getJSONObject("models").has("encoder_mid")
        val WINDOW=if(large)88064 else if(mid)66048 else 44032;val OVERLAP=WINDOW/4;val STEP=WINDOW-OVERLAP;val spectrum=MegaSpectrum(WINDOW)
        check(manifest.getJSONObject("models").length()>=54){"Непълен пакет с 53 инструмента."}
        val raw=File(outputDir,"input.pcm.tmp");val original=File(outputDir,"reference.wav")
        val created=mutableListOf<StereoWavSink>()
        try {
            stage("Декодиране на аудиото")
            val format=decodePcm(sourceAudio,raw,cancelled);val sourceFrames=raw.length()/(2*format.channels)
            require(sourceFrames>0){"Празен запис."};val total=(sourceFrames*RATE/format.rate).toInt()
            require(total>0 && total<=RATE*60*20){"Максимална дължина: 20 минути."}
            check(outputDir.usableSpace > total.toLong()*4*2){"Няма достатъчно място за WAV пистите."}
            stage("Разпознаване на инструменти (локално)")
            val scores=if(mode==MegaBatchPlan.Mode.MANUAL) emptyMap() else detect(context,raw,format,sourceFrames,cancelled,mode)
            val selected=MegaCatalog.choose(scores,manual)
            if(selected.isEmpty())error("Не открих уверено инструмент. Избери един или повече ръчно от 53-те вида.")
            check(outputDir.usableSpace>total.toLong()*4*(selected.size+3)){"Няма място за ${selected.size} WAV писти."}
            stage("Избрани: "+selected.joinToString(", "){MegaCatalog.titles.getValue(it)})
            val encoder=checkedAsset(context,if(large)"encoder_large" else if(mid)"encoder_mid" else "encoder",manifest)
            val heads=selected.map{if(cancelled())throw InterruptedException("Отказано.");checkedAsset(context,it,manifest)}
            val files=selected.map{File(outputDir,"mega_$it.wav")};files.forEach{created.add(StereoWavSink(it))}
            val tails=Array(selected.size){FloatArray(2*OVERLAP)};val energies=DoubleArray(selected.size);var sourceEnergy=0.0
            val env=OrtEnvironment.getEnvironment();val input=FloatArray(2*WINDOW);val inBuf=buf(spectrum.frames*MegaSpectrum.WIDTH);val latent=buf(spectrum.latent);val mask=buf(spectrum.frames*MegaSpectrum.WIDTH)
            StereoWavSink(original).use { originalSink ->
              sessionOptions().use{ options->
                stage("Подготовка на AI двигател (${if(large)"2 s" else if(mid)"1,5 s" else "1 s"} блокове)")
                env.createSession(encoder.absolutePath,options).use { enc->
                  OnnxTensor.createTensor(env,inBuf,longArrayOf(1,spectrum.frames.toLong(),MegaSpectrum.WIDTH.toLong())).use{inputTensor->
                    OnnxTensor.createTensor(env,latent,longArrayOf(1,spectrum.frames.toLong(),62,256)).use{latentTensor->
                      OnnxTensor.createTensor(env,mask,longArrayOf(1,spectrum.frames.toLong(),MegaSpectrum.WIDTH.toLong())).use{maskTensor->
                        RandomAccessFile(raw,"r").use { raf->
                          val blocks=MegaBatchPlan.blocks(total,WINDOW,OVERLAP)
                          // Bounded in-memory feature batch. One independent head session at
                          // a time, reused for up to eight blocks; no repeated disk scans.
                          val packed=FloatArray(spectrum.frames*MegaSpectrum.WIDTH)
                          val maskArray=FloatArray(packed.size)
                          val rowFloats=packed.size+spectrum.latent
                          val rowBytes=rowFloats.toLong()*4
                          val available=android.app.ActivityManager.MemoryInfo().also{am.getMemoryInfo(it)}.availMem
                          val batchSize=minOf(MegaBatchPlan.DEFAULT_BATCH,blocks.size,
                              (minOf(112L*1024*1024,available/24)/rowBytes).toInt().coerceAtLeast(1))
                          val cache=buf(rowFloats*batchSize)
                          fun putRow(i:Int){
                              val target=cache.duplicate();target.position(i*rowFloats)
                              target.put(inBuf.duplicate().apply{clear()})
                              target.put(latent.duplicate().apply{clear()})
                          }
                          fun getRow(i:Int){
                              val source=cache.duplicate();source.position(i*rowFloats)
                              source.get(packed)
                              source.limit((i+1)*rowFloats)
                              latent.clear();latent.put(source);latent.rewind()
                          }
                          var done=0L
                          val work=blocks.size.toLong()*(selected.size+1)
                          var lastPercent=-1
                          fun completed(){done++;val pc=(done*95/work).toInt();if(pc!=lastPercent){lastPercent=pc;progress(pc)}}
                            for((batchIndex,batch) in blocks.chunked(batchSize).withIndex()){
                              stage("AI блокове ${batchIndex*batchSize+1}–${batchIndex*batchSize+batch.size} от ${blocks.size}: общ двигател")
                              for((i,b) in batch.withIndex()){
                                if(cancelled())throw InterruptedException("Отказано.");checkMemory(context)
                                readWindow(raf,format,sourceFrames,b.start,b.count,input,RATE,WINDOW)
                                val originalPcm=ShortArray(b.emit*2)
                                for(i in 0 until b.emit)for(c in 0..1){val a=input[c*WINDOW+i];sourceEnergy+=a.toDouble()*a;originalPcm[2*i+c]=toPcm(a)}
                                originalSink.append(originalPcm)
                                val packedNow=spectrum.encode(input);inBuf.clear();inBuf.put(packedNow);inBuf.rewind()
                                enc.run(mapOf("spectrogram" to inputTensor),mapOf("latent" to latentTensor)).use{}
                                putRow(i)
                                completed()
                              }
                              for(s in selected.indices){
                                if(cancelled())throw InterruptedException("Отказано.");checkMemory(context)
                                stage("Пакет ${batchIndex+1}: писта ${s+1}/${selected.size} — ${MegaCatalog.titles.getValue(selected[s])}")
                                sessionOptions().use{ho->env.createSession(heads[s].absolutePath,ho).use{head->
                                  for((i,b) in batch.withIndex()){
                                    if(cancelled())throw InterruptedException("Отказано.")
                                    getRow(i)
                                    head.run(mapOf("latent" to latentTensor),mapOf("mask" to maskTensor)).use{}
                                    for(i in maskArray.indices){val v=mask.get(i);check(v.isFinite()){"Невалиден AI резултат."};maskArray[i]=v}
                                    val audio=spectrum.decode(packed,maskArray);val pcm=ShortArray(b.emit*2)
                                    for(i in 0 until b.emit)for(c in 0..1){
                                      val fresh=audio[c*WINDOW+i];val alpha=if(!b.first&&i<OVERLAP)i.toFloat()/OVERLAP else 1f
                                      val value=if(!b.first&&i<OVERLAP)tails[s][c*OVERLAP+i]*(1-alpha)+fresh*alpha else fresh
                                      check(value.isFinite());energies[s]+=value.toDouble()*value;pcm[2*i+c]=toPcm(value)
                                    }
                                    created[s].append(pcm)
                                    if(!b.last)for(c in 0..1)for(i in 0 until OVERLAP)tails[s][c*OVERLAP+i]=audio[c*WINDOW+STEP+i]
                                    completed()
                                  }
                                }}
                              }
                            }
                        }
                      }
                    }
                  }
                }
              }
            }
            created.forEach{it.close()}
            val refRms=sqrt(sourceEnergy/(2.0*total));check(refRms>1e-7){"Няма звуков сигнал."}
            val accepted=files.filterIndexed{i,_-> sqrt(energies[i]/(2.0*total))>=max(1e-6,refRms*(if(selected[i] in manual)0.001 else 0.015))}
            stage("Изчисляване на остатъчната писта")
            val residual=File(outputDir,"mega_residual.wav");makeResidual(original,accepted,residual,total,cancelled)
            progress(100)
            return SeparationResult(accepted+residual,"Mega 53 Modular",total)
        } finally {created.forEach{runCatching{it.close()}};raw.delete();original.delete()}
    }
    /** Import already-separated audio, without re-running the model. Normalize each
     * independent stream to stereo PCM, keeping the shared beginning and timeline. */
    internal fun importZip(zip:File, folder:File, progress:(Int)->Unit, cancelled:()->Boolean,stage:(String)->Unit):SeparationResult {
        val temp=File(folder,"zip-input.tmp");val raw=File(folder,"zip-pcm.tmp")
        val results=mutableListOf<File>();val lengths=mutableListOf<Int>()
        val maxBytes=1_500_000_000L
        try {
            java.util.zip.ZipFile(zip).use { archive ->
                val entries=archive.entries().asSequence().filter{!it.isDirectory && it.name.substringAfterLast('.').lowercase() in setOf("mp3","wav","flac","m4a","aac","ogg") && !it.name.startsWith("__MACOSX/")}.toList()
                require(entries.isNotEmpty() && entries.size<=128){"ZIP трябва да съдържа между 1 и 128 аудиописти."}
                require(entries.all{it.size in 1..maxBytes} && entries.sumOf{it.size}<=maxBytes){"Прекалено голям ZIP архив."}
                for((n,entry) in entries.withIndex()){
                    if(cancelled())throw InterruptedException("Отказано.")
                    val label=entry.name.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
                        .replace(Regex("[^\\p{L}\\p{N} _.-]"),"_").take(100)
                    stage("Импорт ${n+1}/${entries.size}: $label")
                    // Never extract the archive's paths. Use a single private scratch file.
                    archive.getInputStream(entry).use{input->temp.outputStream().use{out->
                        val b=ByteArray(65536);var bytes=0L
                        while(true){if(cancelled())throw InterruptedException("Отказано.");val read=input.read(b);if(read<0)break;bytes+=read;check(bytes<=entry.size);out.write(b,0,read)}
                        check(bytes==entry.size)
                    }}
                    val fmt=decodePcm(temp,raw,cancelled);val frames=raw.length()/(2L*fmt.channels)
                    require(frames>0 && frames.toDouble()/fmt.rate<=1200.0){"Невалидна продължителност на писта."}
                    val total=(frames*RATE/fmt.rate).toInt()
                    check(folder.usableSpace>total.toLong()*4+10_000_000){"Недостатъчно място."}
                    val out=File(folder,"import_${n}_$label.wav")
                    StereoWavSink(out).use { sink ->
                        RandomAccessFile(raw,"r").use { r ->
                            val window=8192;val pcm=FloatArray(window*2)
                            var start=0
                            while(start<total){
                                if(cancelled())throw InterruptedException("Отказано.")
                                val count=min(window,total-start);readWindow(r,fmt,frames,start,count,pcm,RATE,window)
                                sink.append(ShortArray(count*2){i->toPcm(pcm[(i%2)*window+i/2])});start+=count
                            }
                        }
                    }
                    results.add(out);lengths.add(total);raw.delete();temp.delete()
                    progress((n+1)*95/entries.size)
                }
            }
            val total=lengths.maxOrNull() ?: error("Няма писти.")
            require(total-(lengths.minOrNull() ?: total)<=RATE){"Пистите са с различна дължина (над 1 секунда). Не ги синхронизирам автоматично."}
            // Common decoder padding differences: preserve start, pad only the end.
            for((i,f) in results.withIndex()) if(lengths[i]<total){
                RandomAccessFile(f,"rw").use{r->
                    r.setLength(44+total*4L)
                    r.seek(4);r.writeInt(Integer.reverseBytes(36+total*4))
                    r.seek(40);r.writeInt(Integer.reverseBytes(total*4))
                }
            }
            progress(100)
            return SeparationResult(results,"Imported stems",total)
        }finally{temp.delete();raw.delete()}
    }
    private fun toPcm(x:Float):Short=(x.coerceIn(-1f,.999969f)*32768f).roundToInt().toShort()
    /** Mixture-consistent residual. If overlapping heads would overflow PCM16, all
     * generated tracks get the same attenuation, preserving the original balance. */
    private fun makeResidual(ref:File,stems:List<File>,out:File,total:Int,cancelled:()->Boolean){
        fun scan(consume:(ShortArray,Array<ShortArray>)->Unit){
            val readers=stems.map{RandomAccessFile(it,"r").apply{seek(44)}}
            fun read(r:RandomAccessFile,n:Int):ShortArray{val b=ByteArray(n*4);r.readFully(b);val v=ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();return ShortArray(n*2){v.get(it)}}
            try{RandomAccessFile(ref,"r").use{orig->orig.seek(44);var pos=0;while(pos<total){
                if(cancelled())throw InterruptedException("Отказано.")
                val n=min(4096,total-pos);consume(read(orig,n),Array(readers.size){read(readers[it],n)});pos+=n
            }}}finally{readers.forEach{it.close()}}
        }
        var peak=0
        scan{orig,parts->for(i in orig.indices){var residual=orig[i].toInt();for(p in parts)residual-=p[i].toInt();peak=max(peak,abs(residual))}}
        val gain=min(1.0,(32760-stems.size).toDouble()/max(1,peak))
        val scaled=if(gain<1.0)stems.map{File(it.parentFile,it.name+".scaled.tmp")} else emptyList()
        val sinks=scaled.map{StereoWavSink(it)}
        try{StereoWavSink(out).use{sink->scan{orig,parts->
            val sum=IntArray(orig.size)
            for(j in parts.indices){val pcm=if(gain<1.0)ShortArray(orig.size){(parts[j][it]*gain).roundToInt().toShort()}else parts[j]
                for(i in sum.indices)sum[i]+=pcm[i].toInt();if(gain<1.0)sinks[j].append(pcm)}
            val residual=ShortArray(orig.size){((orig[it]*gain).roundToInt()-sum[it]).coerceIn(-32768,32767).toShort()}
            sink.append(residual)
        }};sinks.forEach{it.close()}
            for(i in scaled.indices)check(scaled[i].renameTo(stems[i])){"Не може да се завърши пистата."}
        }finally{sinks.forEach{runCatching{it.close()}};scaled.forEach{it.delete()}}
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
            var decodedBytes=0L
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
                                    decodedBytes+=bytes.size
                                    check(decodedBytes <= 192000L*4*1201) { "Аудиото надхвърля допустимия размер." }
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

    private fun readWindow(raf:RandomAccessFile, fmt:PcmFormat, frames:Long, start:Int, count:Int, out:FloatArray, targetRate:Int, window:Int) {
        out.fill(0f)
        val first=(start.toLong()*fmt.rate/targetRate).coerceIn(0,frames-1)
        val last=((start.toLong()+count-1)*fmt.rate/targetRate+1).coerceIn(first,frames-1)
        val bytes=ByteArray(((last-first+1)*fmt.channels*2).toInt())
        raf.seek(first*fmt.channels*2)
        raf.readFully(bytes)
        val pcm=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for(i in 0 until count) {
            val absolute=(start.toLong()+i).toDouble()*fmt.rate/targetRate
            val base=(floor(absolute).toLong()-first).toInt().coerceIn(0,(last-first).toInt())
            val next=min(base+1,(last-first).toInt())
            val fract=(absolute-floor(absolute)).toFloat()
            for(c in 0..1) {
                val chan=min(c,fmt.channels-1)
                val a=pcm.get(base*fmt.channels+chan).toFloat()
                val b=pcm.get(next*fmt.channels+chan).toFloat()
                out[c*window+i]=(a+(b-a)*fract)/32768f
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
