package ice.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal val Phase.canEdit get()=this==Phase.OFF || this==Phase.ERROR
internal fun Context.routes()=Routes(p.getInt("mode",0),p.getStringSet("apps",emptySet()).orEmpty(),packageName)

// Fixed fields only. Never serialize exception messages, stack traces or package names.
internal enum class Event {
 APP, THEME, MODE, SELECTION, EMPTY, START, STOP, GUARD, FULL, SPLIT,
 PROBE, SPLIT_PROBE, ON, RESTORED, REVOKED, ERROR, OFF, SPEED,
 PATH_NONE, PATH_UNVERIFIED, PATH_VALIDATED, PATH_UNKNOWN, SPEED_BUSY, PROBE_RESCUED, SAMPLE_OK, SAMPLE_SKIP,
 BOOT_RETRY, SAMPLE_LINK, SAMPLE_DOWN, SAMPLE_UP, SAMPLE_CHECK, SAMPLE_BUDGET, PROBE_STALL,
 NET_EDGE, NET_ON, NET_FAIL, NET_RETRY, NET_TICK, NET_RESCUE, NET_SAMPLE, NET_END
}

// Snapshot only. Never bind a probe to a non-VPN network or save its identity.
internal fun pathHint(internet:Boolean,validated:Boolean)=when{
 validated->Event.PATH_VALIDATED
 internet->Event.PATH_UNVERIFIED
 else->Event.PATH_NONE
}

@Suppress("DEPRECATION")
internal fun Context.pathSnapshot():Event=try{
 val cm=getSystemService(ConnectivityManager::class.java)
 val paths=cm.allNetworks.mapNotNull{cm.getNetworkCapabilities(it)}.filter{
  it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
   it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
 }
 pathHint(paths.isNotEmpty(),paths.any{it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)})
}catch(_:Exception){Event.PATH_UNKNOWN}
internal fun problem(e:Exception?)=when(e){
 null->"NONE"
 is EmptySelection->"EMPTY"
 is TimeoutCancellationException,is java.net.SocketTimeoutException->"TIMEOUT"
 is javax.net.ssl.SSLException->"TLS"
 is java.net.ConnectException->"CONNECT"
 is java.io.IOException->"IO"
 is SecurityException->"PERMISSION"
 is IllegalStateException->"STATE"
 is IllegalArgumentException->"INPUT"
 is ReflectiveOperationException->"NATIVE"
 else->"OTHER"
}

internal const val RETENTION=30L*86400000
private val ambient=setOf("NET_EDGE","NET_TICK","NET_RETRY")
internal fun pending(rows:JSONArray,now:Long):JSONArray{
 val result=JSONArray()
 // Keep space for connection failures if the phone is offline and flapping.
 val cutoff=(rows.length()-512).coerceAtLeast(0)
 var limit=128
 var keepFrom=cutoff
 for(i in rows.length()-1 downTo cutoff){
  if(rows.optJSONArray(i)?.optString(1) in ambient && --limit<0){keepFrom=i+1;break}
 }
 for(i in cutoff until rows.length()){
  val row=rows.optJSONArray(i)?:continue
  if(i<keepFrom && row.optString(1) in ambient)continue
  if(row.optLong(0)>now-RETENTION && row.optLong(0)<=now+60000)result.put(row)
 }
 return result
}

private object Journal{
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO.limitedParallelism(1))
 private val upload=Mutex()
 private var cleanup:Job?=null
 private var retry:Job?=null
 private const val KEY="pending"
 private fun Context.queue()=getSharedPreferences("technical_events",Context.MODE_PRIVATE)
 private fun read(c:Context)=pending(runCatching{JSONArray(c.queue().getString(KEY,"[]"))}.getOrElse{JSONArray()},System.currentTimeMillis())
 private fun save(c:Context,rows:JSONArray):Unit{
  c.queue().edit().putString(KEY,rows.toString()).apply()
  cleanup?.cancel()
  if(rows.length()>0){
   val oldest=(0 until rows.length()).minOf{rows.getJSONArray(it).getLong(0)}
   cleanup=scope.launch{
    delay((oldest+RETENTION-System.currentTimeMillis()).coerceAtLeast(1000L))
    runCatching{save(c,read(c))}
   }
  }
 }
 fun append(c:Context,row:JSONArray){
  scope.launch{
   runCatching{
    save(c,pending(read(c).put(row),System.currentTimeMillis()))
    schedule(c,500)
   }
  }
 }
 private fun schedule(c:Context,wait:Long){
  if(retry?.isActive==true)return
  retry=scope.launch{
   delay(wait)
   retry=null
   upload.withLock{
    try{
     while(true){
      val rows=read(c)
      save(c,rows)
      if(rows.length()==0)return@launch
      if(!Live.up && !Live.state.canEdit)return@launch
      val batch=JSONArray()
      for(i in 0 until minOf(rows.length(),16))batch.put(rows.getJSONArray(i))
      val sent=withContext(Dispatchers.IO){
       val token=c.device().getString("token")
       String(api("events",JSONObject().put("events",batch),token))=="ok"
      }
      check(sent)
      val current=read(c)
      val remaining=JSONArray()
      val ids=(0 until batch.length()).map{batch.getJSONArray(it).toString()}.toSet()
      for(i in 0 until current.length()){
       val item=current.getJSONArray(i)
       if(item.toString() !in ids)remaining.put(item)
      }
      save(c,remaining)
     }
    }catch(e:CancellationException){throw e}
    catch(_:Exception){schedule(c,60000)}
   }
  }
 }
}

internal fun Context.record(event:Event,error:Exception?=null,network:NetRow?=null,stamp:Long=System.currentTimeMillis()){
 runCatching{
  val row=JSONArray().put(stamp).put(event.name).put(problem(error))
   .put(BuildConfig.VERSION_CODE).put(android.os.Build.VERSION.SDK_INT)
   .put(p.getInt("mode",0)).put(p.getInt("theme",2))
  if(network!=null)row.put(JSONArray(network.fields()))
  Journal.append(applicationContext,row)
 }
}
