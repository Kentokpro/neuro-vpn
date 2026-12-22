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

// Measure actual external transfers on the VPN Network, never a direct fallback.
// Use short, fixed-length POSTs. Some speed servers reject a single large upload.
internal suspend fun sample(network:Network,upload:Boolean,down:Double,small:Boolean):Double=coroutineScope{
 val count=if(small)1 else 3
 val size=when{
  upload && small->256*1024
  upload->(down*16000).toInt().coerceIn(128*1024,512*1024)
  small->2*1024*1024
  else->32*1024*1024
 }
 val start=elapsedRealtime()
 val bytes=List(count){async(Dispatchers.IO){
  val path=if(upload)"empty.php" else "garbage.php?ckSize="+size/(1024*1024)
  val url=URL("https://fra.speedtest.clouvider.net/backend/$path")
  val buf=ByteArray(65536)
  var total=0L
  var requests=0
  do{
   ensureActive()
   val c=network.openConnection(url) as HttpURLConnection
   c.connectTimeout=6000
   c.readTimeout=9000
   c.instanceFollowRedirects=false
   c.useCaches=false
   c.setRequestProperty("Accept-Encoding","identity")
   try{
    if(upload){
     c.doOutput=true
     c.requestMethod="POST"
     c.setRequestProperty("Content-Type","application/octet-stream")
     c.setFixedLengthStreamingMode(size)
     c.outputStream.use{out->
      var remaining=size
      while(remaining>0){
       ensureActive()
       val n=minOf(buf.size,remaining)
       out.write(buf,0,n)
       remaining-=n
      }
     }
     check(c.responseCode in 200..299)
     c.inputStream.use{check(it.read()==-1)}
     total+=size
    }else{
     check(c.responseCode==200 && c.contentType?.substringBefore(';')=="application/octet-stream")
     c.inputStream.use{input->
      while(total<size && elapsedRealtime()-start<5500){
       ensureActive()
       val n=input.read(buf)
       check(n>0)
       total+=n
      }
     }
     check(total>=buf.size)
    }
   }finally{c.disconnect()}
   requests++
  }while(upload && !small && requests<8 && elapsedRealtime()-start<2000)
  total
 }}.awaitAll().sum()
 bytes*0.008/(elapsedRealtime()-start).coerceAtLeast(1)
}
