package com.paras.tailbridge

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.OpenableColumns
import java.io.DataOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

internal fun driveLeaf(name: String) = name.isNotEmpty() && name.toByteArray().size <= 160 &&
    name.trim(' ','.') == name && name.none { it.isISOControl() || it in "/\\%:?#" }

internal fun createOutcome(state: String, upload: Boolean, bytes: Long, expected: Long, digest: String, result: JSONObject): String =
    when {
        state=="denied" -> "Write denied. Ask the share owner for access."
        state=="conflict" -> "Folder conflict. Refresh and choose a different name."
        state=="unavailable" -> "Cannot reach this folder. Check account, device and share access."
        !upload && state=="created" -> "Folder created"
        upload && state=="verified" && digest.length==64 && (expected<0 || expected==bytes) &&
            result.optLong("Bytes",-1)==bytes && result.optString("Digest")==digest -> "Verified copy"
        else -> "Uncertain. Inspect the remote folder before restarting."
    }

internal data class CreateProgress(val access: DriveGrant, val id:String, val message:String,
    val active:Boolean=true, val bytes:Long=0, val size:Long=-1, val rate:Long=0, val eta:Long?=null, val sampled:Long=SystemClock.elapsedRealtime())

internal object DriveCreates {
    private class Run(val access:DriveGrant, val id:String, val signal:CancellationSignal=CancellationSignal())
    private val running=AtomicReference<Run?>()
    val state=MutableStateFlow<CreateProgress?>(null)
    fun cancel(access: DriveGrant, id:String?=null) {
        running.get()?.takeIf { it.access==access && (id==null || it.id==id) }?.signal?.cancel()
    }
    // Check synchronous commit results. The KTX edit extension discards them.
    private fun store(c:Context,a:DriveGrant)=c.getSharedPreferences("drive_creates_"+a.nonce,Context.MODE_PRIVATE)
    fun history(c:Context,a:DriveGrant):List<String> {
        if(c.grant()!=a)return emptyList()
        return store(c,a).all.values.mapNotNull { raw ->
            runCatching { JSONObject(raw as String) }.getOrNull()?.takeIf { it.optString("Scope")==a.scope }
        }.sortedByDescending { it.optLong("time") }.map {
            it.getString("status")+" · "+it.optString("Name")+" "+it.getString("destination")
        }
    }
    @Synchronized fun clear(c:Context,a:DriveGrant):Boolean =
        running.get()==null && c.grant()==a && store(c,a).edit().clear().commit()

    @Synchronized fun start(c:Context,a:DriveGrant,path:String,peer:String,name:String,uris:List<Uri>):Boolean {
        if(uris.size>16 || (uris.isEmpty() && !driveLeaf(name)) || peer.isBlank() || path.count{it=='/'}<3)return false
        val run=Run(a,UUID.randomUUID().toString())
        if(!running.compareAndSet(null,run))return false
        val app=c.applicationContext
        state.value=CreateProgress(a,run.id,"Preparing")
        thread(name="Taildrive create") {
            var summary="Review individual results in Activity"
            val tasks:List<Uri?> = uris.ifEmpty { listOf(null) }
            try {
                val prefs=store(app,a)
                check(app.grant()==a)
                if(prefs.all.size+tasks.size>64) {
                    summary="Review and clear the 64-entry activity log to make room."
                    return@thread
                }
                val jobs=tasks.mapIndexed { i,uri ->
                    val folder=if(uri==null)name else "Upload-"+UUID.randomUUID()
                    JSONObject().put("Action",if(uri==null)"folder" else "upload")
                        .put("Path",path).put("Scope",a.scope).put("Peer",peer).put("Folder",folder)
                        .put("destination","$path/$folder").put("time",System.currentTimeMillis()+i)
                        .put("status","Interrupted before start. Select again.")
                        .put("source",uri?.toString().orEmpty())
                }
                val initial=prefs.edit()
                jobs.forEachIndexed { i,j -> initial.putString(run.id+"-"+i,j.toString()) }
                check(initial.commit())
                val buffer=ByteArray(65536)
                for((i,j) in jobs.withIndex()) {
                    fun save(status:String) {
                        check(prefs.edit().putString(run.id+"-"+i,j.put("status",status).toString()).commit())
                    }
                    if(run.signal.isCanceled){save("Cancelled before start");continue}
                    val prefix="${i+1} of ${jobs.size}"
                    state.value=CreateProgress(a,run.id,"Preparing $prefix")
                    var sent=false
                    val uri=tasks[i]
                    try {
                        check(app.grant()==a)
                        val resolver=app.contentResolver
                        if(uri!=null) {
                            require(uri.scheme=="content" && uri.authority!=app.packageName+".drive")
                            resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE),null,null,null,run.signal).use { cursor ->
                                check(cursor!=null && cursor.moveToFirst())
                                val file=cursor.getString(0) ?: "File"
                                require(driveLeaf(file))
                                j.put("Name",file).put("Size",if(cursor.isNull(1))-1L else cursor.getLong(1))
                            }
                        }
                        val source=uri?.let {
                            val descriptor=checkNotNull(resolver.openAssetFileDescriptor(it,"r",run.signal))
                            try { descriptor.createInputStream() } catch(e:Exception) { descriptor.close();throw e }
                        }
                        source.use {
                            run.signal.throwIfCanceled()
                            check(app.grant()==a)
                            save("Uncertain after interruption. Inspect before restarting.")
                            sent=true
                            val result=execute(app,run,j,it,buffer,prefix)
                            save(result)
                            if(result.startsWith("Write denied") || result.startsWith("Cannot reach"))run.signal.cancel()
                        }
                    } catch(e:Exception) {
                        save(when {
                            sent -> "Uncertain. Check for a partial copy before restarting."
                            run.signal.isCanceled -> "Cancelled before start"
                            else -> "Source unavailable or unsupported. Check name and access, then reselect."
                        })
                    }
                }
            } catch(_:Exception) { summary="Stopped. Check storage, account and remote folder before restarting." }
            finally {
                state.value=CreateProgress(a,run.id,summary,false)
                running.compareAndSet(run,null)
            }
        }
        return true
    }

    private fun execute(app:Context,run:Run,j:JSONObject,source:InputStream?,buffer:ByteArray,prefix:String):String {
        val a=run.access
        val header=JSONObject()
        for(key in listOf("Path","Peer","Scope","Action","Folder","Name","Size")) if(j.has(key))header.put(key,j.get(key))
        val child=RootBackend.driveCreate()
        DriveProcesses.attach(a,child)
        run.signal.setOnCancelListener {
            child.destroyForcibly()
            if(source!=null)thread { runCatching { source.close() } }
        }
        val timer=thread(isDaemon=true) {
            try { if(!child.waitFor(6,TimeUnit.HOURS))run.signal.cancel() } catch(_:InterruptedException) {}
        }
        try {
            run.signal.throwIfCanceled()
            check(app.grant()==a)
            val input=child.inputStream.bufferedReader()
            val output=DataOutputStream(child.outputStream)
            output.write((header.toString()+"\n").toByteArray())
            output.flush()
            var line=checkNotNull(input.readLine())
            val size=j.optLong("Size",-1)
            var count=0L
            var digest=""
            if(line=="READY") {
                checkNotNull(source)
                var last=SystemClock.elapsedRealtime()
                var previous=0L
                var rate=0L
                var stable=0
                val hash=MessageDigest.getInstance("SHA-256")
                state.value=CreateProgress(a,run.id,"Uploading $prefix",size=size)
                while(true) {
                    run.signal.throwIfCanceled()
                    val n=source.read(buffer)
                    if(n<0)break
                    check(n>0 && (size<0 || count+n<=size))
                    run.signal.throwIfCanceled()
                    output.writeInt(n)
                    output.write(buffer,0,n)
                    hash.update(buffer,0,n)
                    count+=n
                    val now=SystemClock.elapsedRealtime()
                    if(now-last>=500) {
                        val sample=(count-previous)*1000/(now-last)
                        stable=if(rate>0 && sample in rate/2..rate*2)stable+1 else 0
                        rate=if(rate==0L)sample else (3*rate+sample)/4
                        state.value=CreateProgress(a,run.id,"Uploading $prefix",true,count,size,rate,
                            if(stable>=2 && rate>0 && size>count)(size-count+rate-1)/rate else null)
                        previous=count
                        last=now
                    }
                }
                check((size<0||count==size)&&app.grant()==a)
                run.signal.throwIfCanceled()
                output.writeInt(0)
                output.flush()
                digest=hash.digest().joinToString(""){"%02x".format(it)}
                state.value=CreateProgress(a,run.id,"Verifying $prefix · "+byteLabel(count))
                line=checkNotNull(input.readLine())
            }
            check(child.waitFor()==0 && app.grant()==a)
            val reply=JSONObject(line)
            val path=reply.optString("Path")
            if(path.isNotBlank())j.put("destination",path)
            j.put("digest",digest)
            return createOutcome(reply.getString("State"),source!=null,count,size,digest,reply)
        } finally {
            run.signal.setOnCancelListener(null)
            timer.interrupt()
            DriveProcesses.detach(child)
            child.destroyForcibly()
            runCatching { child.outputStream.close();child.inputStream.close() }
        }
    }
}
