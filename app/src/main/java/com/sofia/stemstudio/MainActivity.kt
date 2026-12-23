package com.sofia.stemstudio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.media.MediaMetadataRetriever
import java.util.Locale
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

class MainActivity: ComponentActivity() {
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { MaterialTheme { StemStudioScreen() } }
    }
}

private val titles=mapOf("drums" to "Барабани","bass" to "Бас","other" to "Други (неразделени)",
    "vocals" to "Вокал","guitar" to "Китара","piano" to "Пиано","take" to "Запис")
private fun titleFor(f:File):String { if(f.name.startsWith("import_"))return f.nameWithoutExtension.substringAfter("_").substringAfter("_"); val key=f.nameWithoutExtension.removePrefix("mega_");return MegaCatalog.titles[key] ?: if(key=="residual")"Остатък (неразделено)" else titles[f.nameWithoutExtension.substringAfterLast('_')] ?: f.nameWithoutExtension }

private fun getName(context:Context,uri:Uri):String {
    val n=context.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
        if(it.moveToFirst())it.getString(0) else null
    }
    return (n ?: "Песен").replace(Regex("[\\\\/:*?\\\"<>|]"),"_").take(120)
}

private fun durationText(ms:Long):String {
    if(ms<0) return "неизвестно"
    return String.format(Locale.ROOT,"%d:%02d.%01d",ms/60000,(ms/1000)%60,(ms/100)%10)
}
private fun sourceDuration(context:Context,uri:Uri):Long = runCatching {
    val r=MediaMetadataRetriever()
    try { r.setDataSource(context,uri);r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L } finally { r.release() }
}.getOrDefault(-1L)
private data class Project(val folder:File,val name:String,val tracks:List<MixerTrack>, val sourceMs:Long=-1, val decodedMs:Long=-1)
private fun saveSession(context:Context,p:Project) {
    val json=JSONObject().put("name",p.name).put("sourceMs",p.sourceMs).put("decodedMs",p.decodedMs)
    val a=JSONArray()
    p.tracks.forEach { t -> a.put(JSONObject().put("file",t.file.name).put("label",t.label)
        .put("volume",t.volume.toDouble()).put("pan",t.pan.toDouble()).put("muted",t.muted).put("solo",t.solo).put("recorded",t.recorded)) }
    json.put("tracks",a)
    File(p.folder,"session.json").writeText(json.toString())
    context.getSharedPreferences("stem_sessions",0).edit().putString("last",p.folder.absolutePath).apply()
}
private fun restoreSession(context:Context,root:File):Project? = runCatching {
    val p=File(context.getSharedPreferences("stem_sessions",0).getString("last","")!!).canonicalFile
    require(p.parentFile==root.canonicalFile)
    val j=JSONObject(File(p,"session.json").readText());val a=j.getJSONArray("tracks")
    val tracks=(0 until a.length()).map { i ->
        val s=a.getJSONObject(i);val f=File(p,s.getString("file")).canonicalFile
        require(f.parentFile==p && f.isFile)
        MixerTrack(f,s.getString("label"),s.getDouble("volume").toFloat(),s.getBoolean("muted"),
            s.getBoolean("solo"),s.getDouble("pan").toFloat(),s.optBoolean("recorded"))
    }
    Project(p,j.getString("name"),tracks,j.optLong("sourceMs",-1),j.optLong("decodedMs",-1))
}.getOrNull()

@Composable
fun StemStudioScreen() {
    val context=LocalContext.current
    val root=remember { File(context.getExternalFilesDir(null) ?: context.filesDir,"sessions").apply { mkdirs() } }
    val scope=rememberCoroutineScope()
    val handler=remember { Handler(Looper.getMainLooper()) }
    val player=remember { StemPlayer() }
    val cancel=remember { AtomicBoolean(false) }
    var project by remember { mutableStateOf(restoreSession(context,root)) }
    val tracks=project?.tracks.orEmpty()
    var showOptions by remember { mutableStateOf(tracks.isEmpty()) }
    var incomingName by remember { mutableStateOf<String?>(null) }
    var incomingMs by remember { mutableLongStateOf(-1L) }
    val journal=remember { context.getSharedPreferences("stem_diagnostic",0) }
    var mode by remember { mutableStateOf(MegaBatchPlan.Mode.FAST) }
    var showModes by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showManual by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf(journal.getString("pending",null)?.let { "Предишната обработка е прекъснала: $it" } ?: "Зареди песен MP3/WAV. Автоматичен избор от 53 модула, без облак.") }
    var speed by remember { mutableFloatStateOf(1f) }
    var latency by remember { mutableFloatStateOf(0f) }
    var loopA by remember { mutableIntStateOf(-1) }
    var loopB by remember { mutableIntStateOf(-1) }
    var exportTracks by remember { mutableStateOf<List<MixerTrack>>(emptyList()) }
    var compressed by remember { mutableStateOf(false) }
    var playPos by remember { mutableIntStateOf(0) }
    var playDuration by remember { mutableIntStateOf(0) }
    fun stage(s:String){ journal.edit().putString("pending",s).commit(); handler.post { status=s } }

    fun edit(f:File,transform:(MixerTrack)->MixerTrack) { project=project?.let { it.copy(tracks=it.tracks.map { t->if(t.file==f)transform(t) else t }) }; player.controls.set(project?.tracks.orEmpty()) }
    fun stop(){ player.stop() }
    DisposableEffect(Unit){ onDispose { cancel.set(true);player.stop() } }
    LaunchedEffect(playing) { while(playing){ playPos=player.position;playDuration=player.duration;kotlinx.coroutines.delay(200) } }
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed -> status=if(allowed)"Микрофонът е разрешен. Натисни отново Свири + Запис." else "Микрофонът не е разрешен." }

    fun start(record:Boolean) {
        val p=project ?: return
        if(playing || busy)return
        if(record && ContextCompat.checkSelfPermission(context,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.RECORD_AUDIO);return
        }
        if(record && speed!=1f){ status="За синхрон при запис първо върни темпото на 100%.";return }
        if(StemMix.active(p.tracks).isEmpty()){status="Няма активна писта.";return}
        val file=if(record)File(p.folder,"take_"+System.currentTimeMillis()+".wav") else null
        playing=true
        player.speed=speed;player.latencyFrames=(latency*44.1f).toInt()
        player.loopStart=loopA;player.loopEnd=loopB
        try {
            player.start(p.tracks,file) { error ->
                handler.post {
                    playing=false
                    if(file!=null && file.isFile && file.length()>44 && project?.folder==p.folder) {
                        project=project?.let { it.copy(tracks=it.tracks+MixerTrack(file,"Изпълнение "+(it.tracks.count{t->t.recorded}+1),recorded=true)) }
                        project?.let { runCatching { saveSession(context,it) } }
                    }
                    status=error?.message ?: if(record)"Записът е добавен като отделна писта." else "Възпроизвеждането приключи."
                }
            }
        } catch(e:Exception){ playing=false;status=e.message ?: "Грешка при стартиране." }
    }

    val importSong=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri==null || playing || busy) return@rememberLauncherForActivityResult
        val forced=manual; val selectedMode=mode
        if(selectedMode==MegaBatchPlan.Mode.MANUAL && forced.isEmpty()){status="Избери поне един инструмент.";return@rememberLauncherForActivityResult}
        busy=true;progress=0;cancel.set(false);incomingMs=-1;incomingName=null;status="Подготвям песента..."
        scope.launch {
            try {
                val built=withContext(Dispatchers.IO) {
                    val name=getName(context,uri)
                    val originalMs=sourceDuration(context,uri)
                    handler.post { incomingName=name; incomingMs=originalMs }
                    stage("Копиране на аудиофайла")
                    val folder=File(root,UUID.randomUUID().toString()).apply { mkdirs() }
                    val ext=name.substringAfterLast('.', "audio").takeIf { it.matches(Regex("[A-Za-z0-9]{1,6}")) } ?: "audio"
                    val src=File(folder,"original."+ext)
                    context.contentResolver.openInputStream(uri)?.use { input -> src.outputStream().use { input.copyTo(it) } }
                        ?: error("Файлът не може да се отвори.")
                    val sep=runMegaWorker(context,src,folder,forced,selectedMode,cancel,
                        { n -> handler.post { progress=n;status="AI разделяне: "+n+"%" } },{ stage(it) })
                    val pp=Project(folder,name.substringBeforeLast('.', name),sep.stems.map { MixerTrack(it,titleFor(it)) },originalMs,sep.frames.toLong()*1000/44100)
                    saveSession(context,pp)
                    pp
                }
                project=built;showOptions=false;loopA=-1;loopB=-1;playPos=0;playDuration=(built.decodedMs*44100/1000).toInt()
                status="Готово: "+built.tracks.size+" писти — Mega 53. Остатъкът съдържа неразделеното; автоматичният подбор може да пропусне инструмент."
            } catch(t:Throwable) {status=if(cancel.get())"Разделянето е прекратено." else "Разделянето не е завършено: "+(t.message ?: t.javaClass.simpleName)}
            finally {journal.edit().remove("pending").apply();incomingName=null;incomingMs=-1;busy=false}
        }
    }

    val importStems=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri==null||busy||playing)return@rememberLauncherForActivityResult
        busy=true;progress=0;cancel.set(false);status="Импорт на готови писти (без AI)..."
        scope.launch {
            try {
                val built=withContext(Dispatchers.IO){
                    val name=getName(context,uri)
                    val folder=File(root,UUID.randomUUID().toString()).apply{mkdirs()}
                    val zip=File(folder,"stems.zip")
                    try {
                        context.contentResolver.openInputStream(uri)?.use{input->zip.outputStream().use{out->
                            val b=ByteArray(65536);var bytes=0L
                            while(true){if(cancel.get())throw InterruptedException("Отказано.");val n=input.read(b);if(n<0)break;bytes+=n;check(bytes<=1_500_000_000L){"ZIP е твърде голям."};out.write(b,0,n)}
                        }} ?: error("ZIP не може да се отвори.")
                        val sep=StemSeparator.importZip(zip,folder,{n->handler.post{progress=n}},{cancel.get()},{stage(it)})
                        val ms=sep.frames.toLong()*1000/44100
                        Project(folder,name.substringBeforeLast('.',name),sep.stems.map{MixerTrack(it,titleFor(it))},ms,ms).also{saveSession(context,it)}
                    }finally{zip.delete()}
                }
                project=built;showOptions=false;loopA=-1;loopB=-1;playPos=0;playDuration=(built.decodedMs*44100/1000).toInt()
                status="Готови ${built.tracks.size} писти, без повторно разделяне."
            }catch(t:Throwable){status="Импортът не завърши: "+(t.message ?: t.javaClass.simpleName)}
            finally{journal.edit().remove("pending").apply();busy=false}
        }
    }

    fun exportTo(uri:Uri?, compressedFile:Boolean) {
        if(uri==null)return
        val snapshot=exportTracks;busy=true;cancel.set(false);status="Подготвям WAV..."
        val frames=(latency*44.1f).toInt()
        scope.launch {
            val tmp=File(context.cacheDir,"export_"+UUID.randomUUID()+".wav")
            val m4a=File(context.cacheDir,"export_"+UUID.randomUUID()+".m4a")
            try {
                withContext(Dispatchers.IO) {
                    StemMix.export(snapshot,tmp,frames){cancel.get()}
                    val result=if(compressedFile){ AacExport.encode(tmp,m4a){cancel.get()};m4a }else tmp
                    context.contentResolver.openOutputStream(uri)?.use { out->result.inputStream().use { it.copyTo(out) } }
                        ?: error("Избраната папка не е достъпна.")
                }
                status="Готов "+(if(compressedFile)"M4A" else "WAV")+" в избраната папка."
            } catch(t:Throwable){status="Износът не завърши: "+(t.message ?: "")}
            finally{tmp.delete();m4a.delete();busy=false}
        }
    }
    val exportWav=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri -> exportTo(uri,false) }
    val exportM4a=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/mp4")) { uri -> exportTo(uri,true) }
    fun exportSelection(which:String){
        val p=project ?: return
        val selected=when(which) {
            "solo"->p.tracks.filter{it.solo && !it.muted}.map{it.copy(solo=false,muted=false)}
            "instrumental"->p.tracks.filter{!it.muted && !it.recorded && !it.file.name.contains("vocal",ignoreCase=true)}.map{it.copy(solo=false)}
            else->p.tracks
        }
        if(StemMix.active(selected).isEmpty()){status=if(which=="solo")"Избери писта със Solo." else "Няма активни писти.";return}
        exportTracks=selected
        if(compressed)exportM4a.launch(p.name+"_"+which+".m4a") else exportWav.launch(p.name+"_"+which+".wav")
    }
    if(showModes){
        AlertDialog(onDismissRequest={showModes=false},title={Text("Начин на разделяне")},text={
            Column{
                for((value,label) in listOf(MegaBatchPlan.Mode.FAST to "Бърз авто: проби от цялата песен",MegaBatchPlan.Mode.THOROUGH to "Подробен авто: анализ на цялата песен",MegaBatchPlan.Mode.MANUAL to "Само избраните от мен")){
                    Row(verticalAlignment=Alignment.CenterVertically){RadioButton(selected=mode==value,onClick={mode=value});Text(label)}
                }
                Text("Бързият анализ може да пропусне кратък или тих инструмент. И в двата авто режима можеш да добавиш ръчно от всички 53.")
            }
        },confirmButton={TextButton(onClick={showModes=false}){Text("Готово")}})
    }
    if(showManual){
        AlertDialog(onDismissRequest={showManual=false},title={Text("Допълнителни инструменти")},text={
            Column {
                Text("Отбележи инструменти, които знаеш, че присъстват. В ръчен режим се обработват само те. Избягвай група и нейни подвидове едновременно.")
                LazyColumn(Modifier.heightIn(max=340.dp)){
                    items(MegaCatalog.titles.entries.toList(), key={it.key}){entry->
                        Row(verticalAlignment=Alignment.CenterVertically){Checkbox(checked=entry.key in manual,onCheckedChange={v->manual=if(v)manual+entry.key else manual-entry.key});Text(entry.value)}
                    }
                }
            }
        },confirmButton={TextButton(onClick={showManual=false}){Text("Готово")}},dismissButton={TextButton(onClick={manual=emptySet();showManual=false}){Text("Само автоматично")}})
    }
    Scaffold(modifier=Modifier.fillMaxSize().safeDrawingPadding()){ insets ->
        // One scroll container owns the complete screen. A weighted child list can
        // collapse to zero height on phones with large text or a tall control panel.
        LazyColumn(
            modifier=Modifier.fillMaxSize().padding(insets),
            contentPadding=PaddingValues(10.dp),
            verticalArrangement=Arrangement.spacedBy(8.dp)
        ) {
            item(key="header") {
                Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text("StemStudio Mega 53 Fast • Миксер",style=MaterialTheme.typography.titleLarge)
            Text(incomingName ?: project?.name ?: "Няма песен", style=MaterialTheme.typography.titleMedium,maxLines=2,overflow=TextOverflow.Ellipsis)
            if(incomingName!=null) Text("Оригинал: "+durationText(incomingMs))
            else if(project!=null) Text("Оригинал: "+durationText(project!!.sourceMs)+" | Писти: "+durationText(project!!.decodedMs))
            Text(status,style=MaterialTheme.typography.bodySmall)
            if(busy){LinearProgressIndicator(progress={progress/100f},modifier=Modifier.fillMaxWidth())}
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Button(onClick={importSong.launch(arrayOf("audio/*"))},enabled=!playing&&!busy,modifier=Modifier.weight(1f)){Text("Зареди песен")}
                OutlinedButton(onClick={cancel.set(true)},enabled=busy,modifier=Modifier.weight(1f)){Text("Отказ")}
                OutlinedButton(onClick={project?.let{saveSession(context,it);status="Сесията е запазена."}},enabled=project!=null&&!busy){Text("Сесия")}
            }
            Row(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                OutlinedButton(onClick={importStems.launch(arrayOf("application/zip","application/x-zip-compressed","application/octet-stream"))},enabled=!busy&&!playing,modifier=Modifier.weight(1f)){Text("Импорт ZIP")}
                OutlinedButton(onClick={runCatching{context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,Uri.parse("https://www.mvsep.com/"))) }.onFailure{status="Отвори mvsep.com в браузъра."}},enabled=!busy&&!playing,modifier=Modifier.weight(1f)){Text("MVSep облак")}
            }
                    OutlinedButton(onClick={showOptions=!showOptions},modifier=Modifier.fillMaxWidth()) {
                        Text(if(showOptions) "Скрий настройки" else "Настройки • разделяне, темпо, синхрон")
                    }
                }
            }
            if(showOptions) {
                item(key="settings") {
                    Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
            OutlinedButton(onClick={showModes=true},enabled=!busy&&!playing,modifier=Modifier.fillMaxWidth()){Text(when(mode){MegaBatchPlan.Mode.FAST->"Бърз авто";MegaBatchPlan.Mode.THOROUGH->"Подробен авто";MegaBatchPlan.Mode.MANUAL->"Само ръчно избрани"})}
            OutlinedButton(onClick={showManual=true},enabled=!busy&&!playing,modifier=Modifier.fillMaxWidth()){Text(if(manual.isEmpty())"Избери допълнителен инструмент (53)" else "${manual.size} ръчно избрани инструмента")}
            Text("Темпо: "+(speed*100).toInt()+"% (без смяна на тоналността)")
            Slider(value=speed,onValueChange={speed=it;player.speed=it},valueRange=0.65f..1.25f,enabled=!busy)
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("Синхрон на записа: "+latency.toInt()+" ms")
                Slider(value=latency,onValueChange={latency=it;player.latencyFrames=(it*44.1f).toInt()},valueRange=-250f..250f,modifier=Modifier.weight(1f))
            }
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                Text(durationText(playPos.toLong()*1000/44100)+" / "+durationText(if(playing)playDuration.toLong()*1000/44100 else project?.decodedMs ?: -1L),modifier=Modifier.weight(1f))
                OutlinedButton(onClick={loopA=player.position;player.loopStart=loopA},enabled=playing){Text("A")}
                OutlinedButton(onClick={if(player.position>loopA&&loopA>=0){loopB=player.position;player.loopEnd=loopB}},enabled=playing){Text("B")}
                OutlinedButton(onClick={loopA=-1;loopB=-1;player.loopStart=-1;player.loopEnd=-1}){Text("Без loop")}
            }
                    }
                }
            }
            item(key="transport") {
                Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text(durationText(playPos.toLong()*1000/44100)+" / "+durationText(if(playing)playDuration.toLong()*1000/44100 else project?.decodedMs ?: -1L))
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Button(onClick={if(playing)stop() else start(false)},enabled=!busy&&tracks.isNotEmpty(),modifier=Modifier.weight(1f)){Text(if(playing)"Стоп" else "Пусни")}
                Button(onClick={if(playing)stop() else start(true)},enabled=!busy&&tracks.isNotEmpty(),modifier=Modifier.weight(1f)){Text(if(playing)"Стоп" else "Свири + запис")}
            }
                    Text("Инструменти ("+tracks.size+")",style=MaterialTheme.typography.titleLarge)
                    if(tracks.isEmpty()) Text("Зареди песен или ZIP с готови писти.")
                }
            }
                items(tracks,key={it.file.absolutePath}) { t ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(8.dp)){
                            Text(t.label,style=MaterialTheme.typography.titleMedium)
                            Row(verticalAlignment=Alignment.CenterVertically){
                                Text("Сила");Slider(value=t.volume,onValueChange={v->edit(t.file){it.copy(volume=v)}},valueRange=0f..1.5f,modifier=Modifier.weight(1f))
                            }
                            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                FilterChip(selected=t.muted,onClick={edit(t.file){it.copy(muted=!it.muted)}},label={Text("Mute")})
                                FilterChip(selected=t.solo,onClick={edit(t.file){it.copy(solo=!it.solo)}},label={Text("Solo")})
                                OutlinedButton(enabled=!busy&&!playing,onClick={
                                    project=project?.let { p -> p.copy(tracks=p.tracks.map { x -> x.copy(solo=x.file==t.file,muted=if(x.file==t.file)false else x.muted) }) }
                                    start(false)
                                }){ Text("▶ Само") }
                                }
                            Row(verticalAlignment=Alignment.CenterVertically){
                                Text("L");Slider(value=t.pan,onValueChange={v->edit(t.file){it.copy(pan=v)}},valueRange=-1f..1f,modifier=Modifier.weight(1f));Text("R")
                            }
                        }
                    }
                }
            item(key="export") {
                Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text("Експорт",style=MaterialTheme.typography.titleMedium)
            Row(verticalAlignment=Alignment.CenterVertically){ Text("Формат: "); FilterChip(selected=!compressed,onClick={compressed=false},label={Text("WAV")}); FilterChip(selected=compressed,onClick={compressed=true},label={Text("M4A")}) }
            Row(horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                OutlinedButton(onClick={exportSelection("mix")},enabled=!busy&&!playing&&tracks.isNotEmpty(),modifier=Modifier.weight(1f)){Text("Микс")}
                OutlinedButton(onClick={exportSelection("solo")},enabled=!busy&&!playing&&tracks.isNotEmpty(),modifier=Modifier.weight(1f)){Text("Соло")}
                OutlinedButton(onClick={exportSelection("instrumental")},enabled=!busy&&!playing&&tracks.isNotEmpty(),modifier=Modifier.weight(1f)){Text("Плейбек")}
            }
                }
            }
        }
    }
}
