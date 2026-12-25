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
 budget:Long=5000, interval:Long=750
):Preflight{
 val owner=this
 return try{
  withTimeoutOrNull(budget){
   if(!health())return@withTimeoutOrNull Preflight(false)
   val worker=owner.async(Dispatchers.IO){
    try{singleTransfer{transfer()}}
    catch(e:CancellationException){throw e}
    catch(_:Exception){null}
   }
   try{
    while(!worker.isCompleted){
     val done=withTimeoutOrNull(interval){worker.join();true}
     if(done==null && !health())return@withTimeoutOrNull Preflight(false)
    }
    val result=worker.await()
    if(health())Preflight(true,result) else Preflight(false)
   }finally{worker.cancel()}
  } ?: Preflight(false)
 }catch(e:CancellationException){
  currentCoroutineContext().ensureActive()
  Preflight(false)
 }catch(_:Exception){Preflight(false)}
}

// A blocking HTTP call must never delay the VPN monitor or manual stop.
// Only one transfer is allowed across service restarts, including clean-up.
private val transfers=kotlinx.coroutines.sync.Mutex()
internal suspend fun <T> singleTransfer(work:suspend ()->T):T?{
 if(!transfers.tryLock())return null
 return try{work()}finally{transfers.unlock()}
}

internal suspend fun <T> useConnection(c:HttpURLConnection,work:()->T):T=coroutineScope{
 val abort=launch(start=CoroutineStart.UNDISPATCHED){
  try{awaitCancellation()}
  finally{withContext(NonCancellable+Dispatchers.IO){runCatching{c.disconnect()}}}
 }
 try{ensureActive();work()}finally{abort.cancel()}
}

// One bounded request per direction, on the verified VPN network only.
internal suspend fun sample(network:Network,upload:Boolean,credential:String):Double{
 val size=if(upload)128*1024 else 2*1024*1024
 val path=if(upload)"up" else "down"
 val c=network.openConnection(URL("https://10.77.0.1:${BuildConfig.API_PORT}/sample/$path")) as javax.net.ssl.HttpsURLConnection
 c.sslSocketFactory=pinned
 c.setRequestProperty("Authorization",credential)
 c.setRequestProperty("Connection","close")
 val job=currentCoroutineContext()
 c.connectTimeout=2400
 c.readTimeout=2400
 c.instanceFollowRedirects=false
 c.useCaches=false
 c.setRequestProperty("Accept-Encoding","identity")
 val buf=ByteArray(16384)
 val start=elapsedRealtime()
 val bytes=useConnection(c){
  if(upload){
   c.doOutput=true
   c.requestMethod="POST"
   c.setRequestProperty("Content-Type","application/octet-stream")
   c.setFixedLengthStreamingMode(size)
   c.outputStream.use{out->
    repeat(size/buf.size){
     job.ensureActive()
     out.write(buf)
    }
   }
   check(c.responseCode in 200..299)
   c.inputStream.use{check(it.read()=='o'.code && it.read()=='k'.code && it.read()==-1)}
   size
  }else{
   check(c.responseCode==200 && c.contentType?.substringBefore(';')=="application/octet-stream")
   var total=0
   c.inputStream.use{input->
    while(total<size){
     job.ensureActive()
     val n=input.read(buf,0,minOf(buf.size,size-total))
     check(n>0)
     total+=n
    }
   }
   check(total==size)
   total
  }
 }
 return bytes*0.008/(elapsedRealtime()-start).coerceAtLeast(1)
}
