package com.sofia.stemstudio

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val START=1;private const val CANCEL=2;private const val STAGE=3;private const val PROGRESS=4;private const val DONE=5;private const val ERROR=6

/** Separate process: if the native model dies, the UI can report the last stage. */
class MegaWorkerService:Service() {
    private val canceled=AtomicBoolean(false);private val active=AtomicBoolean(false)
    private fun send(to:Messenger,type:Int,fill:(Bundle)->Unit) {
        runCatching { to.send(Message.obtain(null,type).apply{data=Bundle().also(fill)}) }
    }
    private val incoming=Messenger(Handler(Looper.getMainLooper()){msg->
        when(msg.what){
            CANCEL->canceled.set(true)
            START->{
                val reply=msg.replyTo ?: return@Handler true
                if(!active.compareAndSet(false,true)){send(reply,ERROR){it.putString("error","Вече има активна обработка.")};return@Handler true}
                canceled.set(false)
                val data=msg.data;val source=data.getString("source").orEmpty();val folder=data.getString("folder").orEmpty()
                val manual=data.getStringArrayList("manual")?.toSet().orEmpty()
                val mode=runCatching{MegaBatchPlan.Mode.valueOf(data.getString("mode").orEmpty())}.getOrDefault(MegaBatchPlan.Mode.FAST)
                Thread {
                    try {
                        val root=File(getExternalFilesDir(null) ?: filesDir,"sessions").canonicalFile
                        val out=File(folder).canonicalFile;val src=File(source).canonicalFile
                        require(out.parentFile==root && src.parentFile==out && src.isFile){"Невалидна работна папка."}
                        val r=StemSeparator.separateToFolder(this,src,out,
                            {n->send(reply,PROGRESS){it.putInt("n",n)}},{canceled.get()},
                            {s->send(reply,STAGE){it.putString("stage",s)}},manual,mode)
                        send(reply,DONE){it.putStringArrayList("files",ArrayList(r.stems.map{f->f.name}));it.putInt("frames",r.frames)}
                    }catch(t:Throwable){send(reply,ERROR){it.putString("error",t.message ?: t.javaClass.simpleName)}}
                    finally{active.set(false)}
                }.start()
            }
        };true
    })
    override fun onBind(intent:Intent?):IBinder=incoming.binder
    override fun onDestroy(){canceled.set(true);super.onDestroy()}
}

internal suspend fun runMegaWorker(context:Context,source:File,folder:File,manual:Set<String>,mode:MegaBatchPlan.Mode,cancel:AtomicBoolean,
                                   progress:(Int)->Unit,stage:(String)->Unit):SeparationResult=suspendCancellableCoroutine { continuation ->
    val main=Handler(Looper.getMainLooper());var bound=false;var remote:Messenger?=null;var last="Подготовка";val finished=AtomicBoolean(false)
    lateinit var connection:ServiceConnection
    fun cleanup(){main.post{if(bound){runCatching{context.unbindService(connection)};bound=false}}}
    fun fail(reason:String){if(finished.compareAndSet(false,true)){cleanup();if(continuation.isActive)continuation.resumeWithException(IllegalStateException(reason))}}
    val receiver=Messenger(Handler(Looper.getMainLooper()){msg->
        when(msg.what){
            STAGE->{last=msg.data.getString("stage").orEmpty();stage(last)}
            PROGRESS->progress(msg.data.getInt("n"))
            ERROR->fail(msg.data.getString("error") ?: "Обработката се прекрати.")
            DONE->{
                try{
                    val files=msg.data.getStringArrayList("files").orEmpty().map{File(folder,it).canonicalFile}
                    require(files.isNotEmpty()&&files.all{it.parentFile==folder.canonicalFile&&it.isFile})
                    val frames=msg.data.getInt("frames");require(frames>0)
                    if(finished.compareAndSet(false,true)){cleanup();if(continuation.isActive)continuation.resume(SeparationResult(files,"Mega 53 Modular",frames))}
                }catch(t:Throwable){fail(t.message ?: "Невалидни писти.")}
            }
        };true
    })
    connection=object:ServiceConnection {
        override fun onServiceConnected(name:ComponentName,binder:IBinder){
            remote=Messenger(binder)
            try{remote!!.send(Message.obtain(null,START).apply{replyTo=receiver;data=Bundle().apply{putString("source",source.absolutePath);putString("folder",folder.absolutePath);putStringArrayList("manual",ArrayList(manual));putString("mode",mode.name)}})}catch(t:Throwable){fail("Не може да се стартира AI двигателят.")}
        }
        override fun onServiceDisconnected(name:ComponentName){runCatching{File(context.cacheDir,"mega-force-small").writeText("1")};fail("AI двигателят се затвори на етап: $last. Възможна причина е недостиг на RAM. При следваща проба използвам малките 1-секундни блокове.")}
        override fun onBindingDied(name:ComponentName){onServiceDisconnected(name)}
        override fun onNullBinding(name:ComponentName){fail("AI двигателят не се свърза.")}
    }
    val poll=object:Runnable{override fun run(){if(finished.get())return;if(cancel.get()){runCatching{remote?.send(Message.obtain(null,CANCEL))}};main.postDelayed(this,500)}}
    continuation.invokeOnCancellation {finished.set(true);runCatching{remote?.send(Message.obtain(null,CANCEL))};cleanup()}
    main.post {
        if(finished.get())return@post
        try{bound=context.bindService(Intent(context,MegaWorkerService::class.java),connection,Context.BIND_AUTO_CREATE);if(!bound)fail("AI двигателят не се стартира.") else main.post(poll)}catch(t:Throwable){fail(t.message ?: "AI двигателят не се стартира.")}
    }
}
