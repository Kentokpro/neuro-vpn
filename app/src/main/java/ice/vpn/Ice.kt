package ice.vpn

import android.app.*
import android.content.*
import android.net.VpnService
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock.elapsedRealtime
import android.appwidget.*
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.URL
import kotlinx.coroutines.flow.update
import java.util.Locale

enum class Phase(val label:String){
 OFF("Отключено"), START("Подключение…"), ON("Подключено"), LOST("Нет связи"), STOP("Отключение…"), ERROR("VPN остановлен")
}
data class Info(val state:Phase=Phase.OFF,val start:Long=0,val rx:Long=0,val tx:Long=0,
 val down:Double=0.0,val out:Double=0.0,val ms:Long=0,val ip:String="",val sampleReady:Boolean=false)
object Live {
 internal val sampling=MutableStateFlow<Job?>(null)
 internal val sampleRequests=kotlinx.coroutines.flow.MutableSharedFlow<Long>(extraBufferCapacity=1)
 val info=MutableStateFlow(Info())
 val state get()=info.value.state
 val up get()=state==Phase.ON
 val enabled get()=state in listOf(Phase.START,Phase.ON,Phase.LOST)
 val busy get()=state==Phase.START||state==Phase.STOP
}
fun Double.f()=String.format(Locale.FRANCE,"%.1f",this)
fun Context.command(on:Boolean)=Intent(this,Ice::class.java).setAction(if(on)"ON" else "OFF")
fun Context.openApp()=PendingIntent.getActivity(this,0,Intent(this,Main::class.java),PendingIntent.FLAG_IMMUTABLE)
fun Context.toggle():PendingIntent=if(!p.getBoolean("active",false)||VpnService.prepare(this)!=null||Live.busy)
 openApp() else PendingIntent.getForegroundService(this,0,command(!Live.enabled),PendingIntent.FLAG_IMMUTABLE)
class Widget:AppWidgetProvider(){
 override fun onUpdate(c:Context,m:AppWidgetManager,ids:IntArray){refresh(c)}
 companion object{
 fun refresh(c:Context){
  AppWidgetManager.getInstance(c).updateAppWidget(ComponentName(c,Widget::class.java),
   RemoteViews(c.packageName,R.layout.widget).apply{
    setTextViewText(R.id.status,"neuro-vpn  ·  "+Live.state.label)
    setOnClickPendingIntent(R.id.status,c.toggle())
   })
  TileService.requestListeningState(c,ComponentName(c,Tile::class.java))
 }
 }
}
class Tile:TileService(){
 override fun onStartListening(){
  qsTile?.apply{state=if(Live.busy)0 else if(Live.enabled)2 else 1;subtitle=Live.state.label;updateTile()}
 }
 override fun onClick(){if(!Live.busy) toggle().send()}
}
class Startup:BroadcastReceiver(){
 override fun onReceive(c:Context,i:Intent){
  if(c.p.getBoolean("active",false)&&c.p.getBoolean(if(i.action==Intent.ACTION_BOOT_COMPLETED)"auto" else "wanted",false)
    &&VpnService.prepare(c)==null)c.startForegroundService(c.command(true))
  Widget.refresh(c)
 }
}

class Ice:VpnService(){
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
 private val nm by lazy {getSystemService(NotificationManager::class.java)}
 private companion object{val tunnelLock=kotlinx.coroutines.sync.Mutex()}
 private val gate=SessionGate(scope,tunnelLock,{on->
  if(on)Live.info.value=Info(state=Phase.START)
  state(if(on)Phase.START else Phase.STOP)
  record(if(on)Event.START else Event.STOP)
 },{id,error->
  p.edit().putBoolean("wanted",false).apply()
  if(error!=null){
   val text=if(error is EmptySelection)"Выбери хотя бы одно установленное приложение в настройках трафика."
    else "Ошибка VPN. Трафик может идти напрямую"
   state(Phase.ERROR,text)
   record(Event.ERROR,error)
  }else{
   Live.info.value=Info()
   state(Phase.OFF)
   runCatching{nm.cancel(2)}
   record(Event.OFF)
  }
  stopSelfResult(id)
 })
 private fun notification(alert:String?=null):Notification{
  val v=Live.info.value
  return Notification.Builder(this,if(alert==null)"vpn" else "alert")
   .setSmallIcon(R.drawable.flake).setContentIntent(openApp()).setOngoing(alert==null)
   .setContentTitle("neuro-vpn · "+v.state.label)
   .setContentText(alert?:if(Live.up)"↓ ${v.down.f()}  ↑ ${v.out.f()} Мбит/с · ${v.ms} мс" else "Проверка соединения")
   .apply{if(Live.enabled&&!Live.busy)addAction(Notification.Action.Builder(null,"Отключить",PendingIntent.getForegroundService(this@Ice,0,command(false),PendingIntent.FLAG_IMMUTABLE)).build())}
   .build()
 }
 private fun state(next:Phase,alert:String?=null){
  Live.info.value=Live.info.value.copy(state=next,sampleReady=false)
  runCatching{nm.notify(1,notification()); if(alert!=null)nm.notify(2,notification(alert));Widget.refresh(this)}
 }
 override fun onStartCommand(i:Intent?,flags:Int,id:Int):Int{
  nm.createNotificationChannel(NotificationChannel("vpn","Скорость",2))
  nm.createNotificationChannel(NotificationChannel("alert","Обрыв и восстановление",4))
  startForeground(1,notification())
  val on=!updateRunning.get() && i?.action!="OFF" && p.getBoolean("active",false) &&
   (i!=null || p.getBoolean("wanted",false))
  p.edit().putBoolean("wanted",on).apply()
  lastId=id
  gate.request(on,id){monitor(routes())}
  return if(on)START_STICKY else START_NOT_STICKY
 }
 private var lastId=0
 private suspend fun monitor(routes:Routes){
  routes.validate()
  val t=withContext(Dispatchers.IO){Tunnel(this@Ice,routes)}
  var test:Job?=null
  var address:Job?=null
  val policy=SamplePolicy(p.autoSample())
  var wasSampling=false
  var last=0L to 0L
  var stamp=elapsedRealtime()
  var latency=0L
  var stage=Event.GUARD
  var lastRescue:Long?=null
  val cm=getSystemService(ConnectivityManager::class.java)
  fun startSample(start:Long){
   if(!Live.up || start!=Live.info.value.start || test?.isCompleted==false || updateRunning.get())return
   if(!policy.request())return
   test=scope.launch{
    val owner=currentCoroutineContext().job
    Live.sampling.value=owner
    try{
     withTimeoutOrNull(8000){
      withContext(Dispatchers.IO){singleTransfer{measure(start)}}
     }
    }catch(e:CancellationException){throw e}
    catch(e:Exception){record(Event.SPEED,e)}
    finally{Live.sampling.compareAndSet(owner,null)}
   }
  }
  fun suspendSampling(){
   policy.suspendSampling()
   Live.info.update{it.copy(sampleReady=false)}
   wasSampling=wasSampling || test?.isActive==true
   test?.cancel()
  }
  val requests=scope.launch{Live.sampleRequests.collect{startSample(it)}}
  try{
   superviseLink(routes.split,block={
    withContext(Dispatchers.IO){t.block()}
   },open={split->
    stage=if(split)Event.SPLIT else Event.FULL
    withContext(Dispatchers.IO){t.open(split)}
    last=0L to 0L
    stamp=elapsedRealtime()
   },probe={
    if(stage==Event.FULL)awaitFullNetwork({
     cm.activeNetwork?.let{cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)}==true
    },{delay(it)})
    stage=if(stage==Event.SPLIT || stage==Event.SPLIT_PROBE)Event.SPLIT_PROBE else Event.PROBE
    wasSampling=test?.isActive==true
    val begin=elapsedRealtime()
    val net=cm.activeNetwork
    fun currentVpn()=net!=null && net==cm.activeNetwork &&
     cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)==true
    var rescued=false
    val ok=net!=null && run{
     suspend fun udp(budget:Int):Boolean{
      val attempt=currentCoroutineContext()
      return scope.readAsync{
       currentVpn() && tunnelCheck(net,budget){attempt.ensureActive()}
      }
     }
     verifyPath(fullOnline=Live.up && !routes.split,current=::currentVpn,rescued={rescued=true},
      primary={probeLink(rescued={rescued=true},slow=::suspendSampling){udp(1500)}},
      fallback={scope.readAsync{currentVpn() && tunnelHttps(net)}},
      confirm={udp(450)})
    }
    if(ok && rescued && (lastRescue?.let{begin-it>=60000}?:true)){
     lastRescue=begin
     record(Event.PROBE_RESCUED)
    }
    latency=elapsedRealtime()-begin
    ok
   },lost={_,error->
    val measuring=wasSampling || test?.isActive==true
    suspendSampling()
    address?.cancel()
    if(Live.state!=Phase.LOST){
     state(Phase.LOST,"Интернет заблокирован. Восстанавливаем VPN")
     record(stage,error)
     record(pathSnapshot())
     if(measuring)record(Event.SPEED_BUSY)
    }
   },online={
    val now=elapsedRealtime()
    val restored=Live.state==Phase.LOST
    if(!Live.up){
     Live.info.value=Live.info.value.copy(start=now,ip="")
     state(Phase.ON,if(restored)"Защищённое соединение восстановлено" else null)
     record(if(restored)Event.RESTORED else Event.ON)
     address=scope.launch(Dispatchers.IO){lookupAddress(now)}
    }
    val automatic=policy.tick(latency,restored)
    Live.info.update{it.copy(sampleReady=policy.available)}
    if(automatic)startSample(Live.info.value.start)
    val b=withContext(Dispatchers.IO){runCatching{t.counters()}.getOrNull()}
    if(b!=null){
     val sec=(now-stamp).coerceAtLeast(1)/1000.0
     val r=(b.first-last.first).coerceAtLeast(0)
     val w=(b.second-last.second).coerceAtLeast(0)
     Live.info.update{old->old.copy(rx=old.rx+r,tx=old.tx+w,down=r*8/sec/1e6,out=w*8/sec/1e6,ms=latency)}
     last=b;stamp=now
    }
    runCatching{nm.notify(1,notification())}
   })
  }finally{
   requests.cancel()
   suspendSampling()
   address?.cancel()
   withContext(NonCancellable+Dispatchers.IO){t.close()}
  }
 }
 private fun activeVpn():android.net.Network?{
  val cm=getSystemService(ConnectivityManager::class.java)
  return cm.activeNetwork?.takeIf{cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)==true}
 }
 private suspend fun lookupAddress(start:Long){
  try{
   val network=activeVpn() ?: return
   val ip=network.openConnection(URL("https://speed.cloudflare.com/cdn-cgi/trace")) as java.net.HttpURLConnection
   ip.connectTimeout=2500
   ip.readTimeout=2500
   ip.instanceFollowRedirects=false
   val addr=useConnection(ip){
    ip.inputStream.bufferedReader().useLines{lines->lines.firstOrNull{it.startsWith("ip=")}?.drop(3)}
   } ?: return
   currentCoroutineContext().ensureActive()
   if(network==activeVpn())Live.info.update{if(it.state==Phase.ON && it.start==start)it.copy(ip=addr) else it}
  }catch(e:CancellationException){throw e}
  catch(_:Exception){}
 }
 private suspend fun measure(start:Long){
  val network=activeVpn() ?: return
  fun connected()=Live.info.value.let{it.state==Phase.ON && it.start==start} && network==activeVpn()
  if(connected() && !p.measureSpeed(::connected){upload,_->sample(network,upload)} && connected())record(Event.SPEED)
 }
 override fun onRevoke(){scope.launch{record(Event.REVOKED);p.edit().putBoolean("wanted",false).apply();gate.request(false,lastId){}}}
 override fun onDestroy(){
  scope.cancel()
  if(Live.state!=Phase.ERROR){Live.info.value=Info();nm.cancel(2)}
  runCatching{Widget.refresh(this)}
  super.onDestroy()
 }
}
