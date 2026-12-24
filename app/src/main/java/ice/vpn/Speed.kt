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

// Both directions belong to the same measurement. Never publish a partial pair.
internal suspend fun SharedPreferences.measureSpeed(connected:()->Boolean,
 read:suspend (Boolean,Double)->Double):Boolean{
 val result=try{
  val down=read(false,0.0)
  currentCoroutineContext().ensureActive()
  if(!connected())return false
  SpeedResult(down,read(true,down),System.currentTimeMillis())
 }catch(e:CancellationException){throw e}
 catch(e:Exception){return false}
 currentCoroutineContext().ensureActive()
 if(!connected())return false
 edit().putString(SPEED_KEY,"${result.down}|${result.up}|${result.measuredAt}").apply()
 return true
}

internal const val AUTO_SAMPLE="autoSample"
internal fun SharedPreferences.autoSample()=getBoolean(AUTO_SAMPLE,false)

// Owned by the session on Main. Never schedule a second load after a loss.
internal class SamplePolicy(private val automatic:Boolean){
 private var checks=0
 private var spent=false
 var available=false
  private set
 fun tick(latency:Long,restored:Boolean):Boolean{
  available=!restored && latency<450
  if(!available)spent=true
  if(spent || !automatic)return false
  if(++checks<4)return false
  spent=true
  return true
 }
 fun request():Boolean{
  if(!available)return false
  spent=true
  return true
 }
 fun suspendSampling(){available=false;spent=true}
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
internal suspend fun sample(network:Network,upload:Boolean):Double{
 val size=if(upload)128*1024 else 2*1024*1024
 val path=if(upload)"empty.php" else "garbage.php?ckSize=2"
 val c=network.openConnection(URL("https://fra.speedtest.clouvider.net/backend/$path")) as HttpURLConnection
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
   c.inputStream.use{check(it.read()==-1)}
   size
  }else{
   check(c.responseCode==200 && c.contentType?.substringBefore(';')=="application/octet-stream")
   var total=0
   c.inputStream.use{input->
    while(total<size && elapsedRealtime()-start<3000){
     job.ensureActive()
     val n=input.read(buf,0,minOf(buf.size,size-total))
     check(n>0)
     total+=n
    }
   }
   check(total>=65536)
   total
  }
 }
 return bytes*0.008/(elapsedRealtime()-start).coerceAtLeast(1)
}
