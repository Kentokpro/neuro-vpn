package ice.vpn

import android.content.SharedPreferences
import android.net.Network
import android.os.SystemClock.elapsedRealtime
import kotlinx.coroutines.*
import java.net.HttpURLConnection
import java.net.URL

internal const val SPEED_KEY="lastSpeed"
data class SpeedResult(val down:Double,val up:Double,val measuredAt:Long){
 init{
  require(down.isFinite() && up.isFinite() && down>0 && up>0 && measuredAt>0)
 }
 fun summary()="↓ "+down.f()+"    ↑ "+up.f()+" Мбит/с"
}

internal fun SharedPreferences.lastSpeed():SpeedResult?=runCatching{
 val parts=getString(SPEED_KEY,null)?.split('|') ?: return null
 require(parts.size==3)
 SpeedResult(parts[0].toDouble(),parts[1].toDouble(),parts[2].toLong())
}.getOrNull()

// The worker never writes preferences. Late results cannot change the UI.
internal suspend fun speedPair(connected:()->Boolean,read:suspend (Boolean,Double)->Double):SpeedResult?{
 if(!connected())return null
 val down=read(false,0.0)
 currentCoroutineContext().ensureActive()
 if(!connected())return null
 val up=read(true,down)
 currentCoroutineContext().ensureActive()
 return if(connected())SpeedResult(down,up,System.currentTimeMillis()) else null
}

internal fun SharedPreferences.saveSpeed(result:SpeedResult){
 edit().putString(SPEED_KEY,"${result.down}|${result.up}|${result.measuredAt}").apply()
}

internal data class Preflight(val healthy:Boolean,val pair:SpeedResult?=null)

// The service owns the worker, so a stuck system HTTP call cannot extend the
// deadline. Cancellation closes the connection and the old VPN is replaced.
internal suspend fun CoroutineScope.measureWindow(
 health:suspend ()->Boolean, transfer:suspend ()->SpeedResult?,
 budget:Long=9500, interval:Long=750, failure:(Exception)->Unit={},
 busy:()->Unit={}, during:(suspend ()->Boolean)?=null
):Preflight{
 val owner=this
 return try{
  withTimeout(budget){
   if(!health())throw java.net.ConnectException()
   val worker=owner.async(Dispatchers.IO){
    try{singleTransfer(busy){transfer()}}
    catch(e:CancellationException){throw e}
    catch(e:Exception){currentCoroutineContext().ensureActive();failure(e);null}
   }
   try{
    while(!worker.isCompleted){
     val done=withTimeoutOrNull(interval){worker.join();true}
     if(done==null && !(during?:health)())throw java.net.ConnectException()
    }
    val result=worker.await()
    if(health())Preflight(true,result) else throw java.net.ConnectException()
   }finally{worker.cancel()}
  }
 }catch(e:CancellationException){
  currentCoroutineContext().ensureActive()
  failure(e)
  Preflight(false)
 }catch(e:Exception){failure(e);Preflight(false)}
}

// A blocking HTTP call must never delay the VPN monitor or manual stop.
// Only one transfer is allowed across service restarts, including clean-up.
private val transfers=kotlinx.coroutines.sync.Mutex()
internal suspend fun <T> singleTransfer(busy:()->Unit={},work:suspend ()->T):T?{
 if(!transfers.tryLock()){busy();return null}
 return try{work()}finally{transfers.unlock()}
}

internal suspend fun <T> useConnection(c:HttpURLConnection,work:()->T):T=coroutineScope{
 val abort=launch(start=CoroutineStart.UNDISPATCHED){
  try{awaitCancellation()}
  finally{withContext(NonCancellable+Dispatchers.IO){runCatching{c.disconnect()}}}
 }
 try{ensureActive();work()}finally{abort.cancel()}
}

// Two simultaneous transfers share one time axis. Never sum separate
// speed readings: the intervals may only partially overlap.
internal data class StreamSpan(val begin:Long,val end:Long,val bytes:Long)
internal fun combinedSpeed(spans:List<StreamSpan>):Double{
 require(spans.size==2 && spans.all{it.end>it.begin && it.bytes>0})
 val elapsed=spans.maxOf{it.end}-spans.minOf{it.begin}
 return spans.sumOf{it.bytes}*0.008/elapsed
}

// Use a confirmed upload to size both streams independently of the
// download speed. A fast downlink need not imply a fast uplink.
internal fun uploadBytes(warm:StreamSpan):Int{
 require(warm.end>warm.begin && warm.bytes>0)
 val blocks=(warm.bytes*600/(warm.end-warm.begin)/65536).coerceIn(2,64)
 return blocks.toInt()*65536
}

internal suspend fun sample(network:Network,upload:Boolean,credential:String):Double=coroutineScope{
 val count=if(upload){
  val warm=stream(network,true,credential,128*1024)
  currentCoroutineContext().ensureActive()
  uploadBytes(warm)
 }else 8*1024*1024
 val streams=List(2){async(Dispatchers.IO){stream(network,upload,credential,count)}}
 combinedSpeed(streams.awaitAll())
}

private suspend fun stream(network:Network,upload:Boolean,credential:String,size:Int):StreamSpan{
 val path=if(upload)"up" else "down"
 val c=network.openConnection(URL("https://10.77.0.1:${BuildConfig.API_PORT}/measure/$path")) as javax.net.ssl.HttpsURLConnection
 c.sslSocketFactory=pinned
 c.setRequestProperty("Authorization",credential)
 c.setRequestProperty("Connection","close")
 val job=currentCoroutineContext()
 c.connectTimeout=2400
 c.readTimeout=2800
 c.instanceFollowRedirects=false
 c.useCaches=false
 c.setRequestProperty("Accept-Encoding","identity")
 val buf=ByteArray(16384)
 return useConnection(c){
  if(upload){
   c.doOutput=true
   c.requestMethod="POST"
   c.setRequestProperty("Content-Type","application/octet-stream")
   c.setFixedLengthStreamingMode(size)
   val out=c.outputStream
   val start=elapsedRealtime()
   out.use{
    repeat(size/buf.size){
     job.ensureActive()
     out.write(buf)
    }
   }
   check(c.responseCode==200)
   c.inputStream.use{check(it.read()=='o'.code && it.read()=='k'.code && it.read()==-1)}
   StreamSpan(start,elapsedRealtime(),size.toLong())
  }else{
   check(c.responseCode==200 && c.contentType?.substringBefore(';')=="application/octet-stream" && c.contentLength==size)
   c.inputStream.use{input->
    // Wait for the first block before starting the timer. Stop after a
    // short window on slower links; unexpected EOF invalidates the run.
    val warm=input.read(buf)
    check(warm>0)
    val start=elapsedRealtime()
    var total=0L
    while(total+warm<size){
     job.ensureActive()
     val n=input.read(buf,0,minOf(buf.size,size-warm-total.toInt()))
     check(n>0)
     total+=n
     if(elapsedRealtime()-start>=2200 && total>=65536)break
    }
    StreamSpan(start,elapsedRealtime(),total)
   }
  }
 }
}
