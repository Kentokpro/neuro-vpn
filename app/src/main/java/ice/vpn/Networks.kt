package ice.vpn

import android.content.Context
import android.net.*
import android.os.*
import kotlin.math.max
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel

// Only categorical data leaves the process. Network handles exist only as
// in-memory keys for matching Android callbacks, never as journal fields.
internal const val WIFI=1
internal const val MOBILE=2
internal const val OTHER_LINK=3
internal data class Bearer(val kind:Int,val state:Int,val strength:Int=Int.MIN_VALUE){
 fun wifiLevel()=when{
  kind!=WIFI || strength !in -127..-1->0
  strength < -80 ->1
  strength < -70 ->2
  strength < -60 ->3
  else->4
 }
}
internal fun linkState(valid:Boolean,suspended:Boolean,portal:Boolean,blocked:Boolean)=when{
 blocked->5
 suspended->4
 portal->3
 valid->2
 else->1
}

// State: absent, unvalidated, validated, portal, suspended, blocked.
// "best" is Android's best matching non-VPN network, not proof of routing.
internal data class LinkView(val wifi:Int=0,val cell:Int=0,val other:Int=0,
 val best:Int=0,val level:Int=0,val observed:Int=0)
internal class Links<K:Any>{
 private val active=mutableMapOf<K,Bearer>()
 private val blocked=mutableSetOf<K>()
 private var best:K?=null
 private var observed=0
 var flags=0
  private set
 fun update(key:K,b:Bearer){
  val old=active.put(key,b)
  observed=1
  if(old?.kind!=b.kind)flags=flags or when(b.kind){WIFI->1;MOBILE->2;else->4}
  if(old!=null && old.state!=b.state)flags=flags or 8
  if(old!=null && old.kind==MOBILE && b.kind==MOBILE &&
     old.strength!=Int.MIN_VALUE && b.strength!=Int.MIN_VALUE && b.strength<old.strength)flags=flags or 16
 }
 fun drop(key:K){
  blocked.remove(key)
  val b=active.remove(key)?:return
  flags=flags or when(b.kind){WIFI->32;MOBILE->64;else->128}
  if(key==best)choose(null)
 }
 fun choose(key:K?){
  if(key!=best){flags=flags or 256;best=key}
 }
 fun unchoose(key:K){if(key==best)choose(null)}
 fun restrict(key:K,denied:Boolean){
  if(if(denied)blocked.add(key) else blocked.remove(key))flags=flags or 512
 }
 fun clearFlags(){flags=0}
 fun view():LinkView{
  fun pick(kind:Int):Bearer?=active.entries.filter{it.value.kind==kind}
   .maxByOrNull{(if(it.key==best)4 else 0)+(if(it.key in blocked)0 else if(it.value.state==2)2 else 1)}
   ?.let{if(it.key in blocked)it.value.copy(state=5) else it.value}
  val wifi=pick(WIFI)
  return LinkView(wifi?.state?:0,pick(MOBILE)?.state?:0,pick(OTHER_LINK)?.state?:0,
   best?.let{active[it]?.kind}?:0,wifi?.wifiLevel()?:0,observed)
 }
}

internal data class Tick(val elapsed:Long,val awake:Long){
 fun span(end:Tick)=max(0L,end.elapsed-elapsed)
 fun sleep(end:Tick)=(span(end)-(end.awake-awake)).coerceIn(0L,span(end))
}
private fun tick()=Tick(SystemClock.elapsedRealtime(),SystemClock.uptimeMillis())
internal data class ProbeTimes(val previous:Tick,val begin:Tick,val end:Tick){
 fun values()=listOf(begin.span(end),begin.sleep(end),previous.span(begin),previous.sleep(begin))
  .map{it.coerceAtMost(86400000).toInt()}
}

internal data class NetRow(val view:LinkView,val flags:Int,val power:Int,val times:ProbeTimes?,
 val status:Int,val attempts:Int,val vpn:Int){
 fun fields()=listOf(view.wifi,view.cell,view.other,view.best,view.level,view.observed,flags,power)+
  (times?.values()?:listOf(0,0,0,0))+listOf(status,attempts.coerceIn(0,255),vpn)
}

// Owned by a single VPN session. All network callbacks and emission run on
// Main. This observer neither requests a network nor opens/binds any socket.
internal class NetworkJournal(private val app:Context,private val cm:ConnectivityManager,private val trace:Trace?=null){
 private val signal=Channel<Unit>(Channel.CONFLATED)
 private val handler=Handler(Looper.getMainLooper())
 private val links=Links<Network>()
 private var registered=false
 private var ranked=false
 private var closed=false
 private var broken=false
 private var queued=false
 private var generation=0L
 private var lastSignal:Long?=null
 private data class Snapshot(val stamp:Long,val view:LinkView,val flags:Int,val generation:Long)
 private var sample:Snapshot?=null
 private var lastRetry:Long?=null
 private var lastSample=0L
 private var lastEnd:Tick?=null
 private var begin:Tick?=null
 private var times:ProbeTimes?=null
 private var vpn=0
 private var sent=java.util.concurrent.atomic.AtomicInteger()
 private val changed=Runnable{
  queued=false
  if(!closed)emit(Event.NET_EDGE)
 }
 private fun update(action:()->Unit){
  if(closed)return
  runCatching{
   val before=links.view()
   val previous=links.flags
   action()
   val after=links.view()
   if(before!=after || previous!=links.flags){
    generation++
    if(before.copy(level=after.level)!=after || ((previous xor links.flags) and 16.inv())!=0){
     signal.trySend(Unit)
    }
    trace?.log(10,stage=after.best,result=after.level,detail1=packLinks(after),detail2=links.flags.toLong())
    val signalOnly=before.copy(level=after.level)==after && ((previous xor links.flags) and 16.inv())==0
    val now=SystemClock.elapsedRealtime()
    if(!queued && (!signalOnly || lastSignal?.let{now-it>=60000}!=false)){
     if(signalOnly)lastSignal=now
     queued=handler.postDelayed(changed,2000)
    }
   }
  }.onFailure{broken=true}
 }
 private val observer=object:ConnectivityManager.NetworkCallback(){
  override fun onCapabilitiesChanged(n:Network,c:NetworkCapabilities)=update{
   if(c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
      !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)){
    links.drop(n)
   }else{
    val kind=when{
     c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)->WIFI
     c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)->MOBILE
     else->OTHER_LINK
    }
    links.update(n,Bearer(kind,linkState(c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
     !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED),
     c.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),false),c.signalStrength))
   }
  }
  override fun onBlockedStatusChanged(n:Network,b:Boolean)=update{links.restrict(n,b)}
  override fun onLost(n:Network)=update{links.drop(n)}
 }
 private val preferred=object:ConnectivityManager.NetworkCallback(){
  override fun onAvailable(n:Network)=update{links.choose(n)}
  override fun onLost(n:Network)=update{links.unchoose(n)}
 }
 private val register=Runnable{
  if(!closed)runCatching{
   val request=NetworkRequest.Builder()
    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
   cm.registerNetworkCallback(request,observer,handler)
   registered=true
   if(Build.VERSION.SDK_INT>=31){
    cm.registerBestMatchingNetworkCallback(request,preferred,handler)
    ranked=true
   }
  }.onFailure{broken=true}
 }
 fun start(){handler.post(register)}
 fun close(){
  closed=true
  signal.close()
  handler.removeCallbacks(register)
  handler.removeCallbacks(changed)
  if(registered)runCatching{cm.unregisterNetworkCallback(observer)}
  if(ranked)runCatching{cm.unregisterNetworkCallback(preferred)}
 }
 fun reset(){
  sample=null
  begin=null
  sent=java.util.concurrent.atomic.AtomicInteger()
  times=null
  vpn=0
 }
 fun mobile()=links.view().let{it.best==MOBILE || it.best==0 && it.cell!=0 && it.wifi==0}
 fun missing()=links.view().let{registered && !broken && it.observed==1 && it.wifi==0 && it.cell==0 && it.other==0}
 suspend fun nextCheck(ms:Long){
  // Signal loss/wake-up immediately, without requesting a network or
  // depending on Android validation to ever return.
  withTimeoutOrNull(ms){signal.receiveCatching()}
 }
 fun facts():PathFacts{
  val slept=times?.let{it.begin.sleep(it.end)>=100L}?:false
  val awake=times?.let{it.begin.span(it.end)-it.begin.sleep(it.end)}?:0
  return PathFacts(vpn==4,missing(),slept,awake>=1500L && sent.get()>0)
 }
 private fun packLinks(v:LinkView):Long=
  (v.wifi+v.cell*8+v.other*64+v.level*512+v.observed*4096).toLong()
 fun beginProbe():java.util.concurrent.atomic.AtomicInteger{
  reset()
  begin=tick()
  return sent
 }
 fun finishProbe(initial:Network?,current:Network?,id:Long){
  val end=tick()
  val start=begin?:return
  // Freeze callback state before the guard replaces the VPN interface.
  sample=Snapshot(System.currentTimeMillis(),links.view(),links.flags,generation)
  times=ProbeTimes(lastEnd?:start,start,end)
  lastEnd=end
  vpn=when{initial==null->1;current==null->2;current!=initial->3;else->4}
  val v=links.view()
  val spans=times!!.values()
  trace?.log(5,id,v.best,vpn,spans[0].toLong(),spans[1].toLong(),packLinks(v)+links.flags.toLong()*8192)
  trace?.log(11,id,v.best,vpn,spans[2].toLong(),spans[3].toLong(),sent.get().toLong())
 }
 fun retry(){
  val now=SystemClock.elapsedRealtime()
  if(lastRetry?.let{now-it<30000}!=true){lastRetry=now;emit(Event.NET_RETRY)}
 }
 fun online(first:Boolean,rescued:Boolean){
  lastRetry=null
  val now=SystemClock.elapsedRealtime()
  if(first || rescued || now-lastSample>=300000){
   lastSample=now
   emit(if(first)Event.NET_ON else if(rescued)Event.NET_RESCUE else Event.NET_TICK)
  }
 }
 fun emit(event:Event){
  if(closed)return
  runCatching{
   val pm=app.getSystemService(PowerManager::class.java)
   val power=if(pm==null)0 else 8+(if(pm.isInteractive)1 else 0)+
    (if(pm.isDeviceIdleMode)2 else 0)+(if(pm.isPowerSaveMode)4 else 0)
   val probe=event!=Event.NET_EDGE && event!=Event.NET_SAMPLE && event!=Event.NET_END
   val at=if(probe)sample else null
   val data=NetRow(at?.view?:links.view(),at?.flags?:links.flags,power,if(probe)times else null,
    if(broken)3 else if(ranked)2 else if(registered)1 else 0,
    if(probe)sent.get() else 0,if(probe)vpn else 0)
   app.record(event,network=data,stamp=at?.stamp?:System.currentTimeMillis())
   if(at!=null && generation!=at.generation)return@runCatching
   links.clearFlags()
   handler.removeCallbacks(changed)
   queued=false
  }
 }
}
