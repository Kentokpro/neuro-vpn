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
 val down:Double=0.0,val out:Double=0.0,val ms:Long=0,val ip:String="")
object Live {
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
   .apply{if(Live.enabled&&Live.state!=Phase.STOP)addAction(Notification.Action.Builder(null,"Отключить",PendingIntent.getForegroundService(this@Ice,0,command(false),PendingIntent.FLAG_IMMUTABLE)).build())}
   .build()
 }
 private fun state(next:Phase,alert:String?=null){
  Live.info.value=Live.info.value.copy(state=next)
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
  var address:Job?=null
  var last=0L to 0L
  var stamp=elapsedRealtime()
  var latency=0L
  var stage=Event.GUARD
  var lastRescue:Long?=null
  var stalled=false
  val cm=getSystemService(ConnectivityManager::class.java)
  val stats=NetworkJournal(applicationContext,cm)
  try{
   stats.start()
   superviseLink(routes.split,prepare={
    val checked=try{
     withContext(Dispatchers.IO){t.open(false,measuring=true)}
     preflight()
    }catch(e:CancellationException){throw e}
    catch(e:Exception){record(Event.SAMPLE_LINK,e);Preflight(false)}
    currentCoroutineContext().ensureActive()
    val saved=checked.pair?.let{result->runCatching{p.saveSpeed(result)}.isSuccess}==true
    record(if(saved)Event.SAMPLE_OK else Event.SAMPLE_SKIP)
    if(!saved)stats.emit(Event.NET_SAMPLE)
    checked.healthy
   },block={
    withContext(Dispatchers.IO){t.block()}
   },open={split->
    stalled=false
    stats.reset()
    stage=if(split)Event.SPLIT else Event.FULL
    withContext(Dispatchers.IO){t.open(split)}
    last=0L to 0L
    stamp=elapsedRealtime()
   },probe={
    val firstFull=stage==Event.FULL
    if(firstFull)awaitFullNetwork({
     cm.activeNetwork?.let{cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)}==true
    },{delay(it)})
    stage=if(stage==Event.SPLIT || stage==Event.SPLIT_PROBE)Event.SPLIT_PROBE else Event.PROBE
    val sends=stats.beginProbe()
    val begin=elapsedRealtime()
    val net=cm.activeNetwork
    val observed=java.util.concurrent.atomic.AtomicReference(net)
    fun currentVpn():Boolean{
     val current=cm.activeNetwork
     observed.set(current)
     return net!=null && net==current &&
      cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)==true
    }
    stalled=false
    var rescued=false
    val ok=try{net!=null && run{
     suspend fun udp(budget:Int,round:ProbeRound?=null):Boolean{
      val attempt=currentCoroutineContext()
      return scope.readAsync{
       currentVpn() && tunnelCheck(net,budget,round){attempt.ensureActive();sends.incrementAndGet()}
      }
     }
     val fullOnline=Live.up && !routes.split
     // A busy UI must not delay the backup probes.
     withContext(Dispatchers.Default){
      verifyStartup(firstFull,::currentVpn,{record(Event.BOOT_RETRY)}){
       val round=ProbeRound(::elapsedRealtime)
       verifyPath(fullOnline=fullOnline,current=::currentVpn,rescued={rescued=true},
        primary={probeLink(rescued={rescued=true}){udp(1500,round)}},
        fallback={scope.readAsync{currentVpn() && round.reply(tunnelHttps(net))}},
        confirm={udp(450)},round=round)
      }
     }
    }
    }catch(e:java.net.SocketTimeoutException){
     stalled=!firstFull && elapsedRealtime()-begin>2400
     throw e
    }finally{stats.finishProbe(net,observed.get())}
    if(ok && rescued && (lastRescue?.let{begin-it>=60000}?:true)){
     lastRescue=begin
     record(Event.PROBE_RESCUED)
     stats.online(false,true)
    }
    latency=elapsedRealtime()-begin
    ok
   },lost={_,error->
    address?.cancel()
    if(Live.state!=Phase.LOST){
     state(Phase.LOST,"Интернет заблокирован. Восстанавливаем VPN")
     record(stage,error)
     if(stalled)record(Event.PROBE_STALL)
     record(pathSnapshot())
     stats.emit(Event.NET_FAIL)
    }else stats.retry()
   },online={
    val now=elapsedRealtime()
    val restored=Live.state==Phase.LOST
    if(!Live.up){
     Live.info.value=Live.info.value.copy(start=now,ip="")
     state(Phase.ON,if(restored)"Защищённое соединение восстановлено" else null)
     record(if(restored)Event.RESTORED else Event.ON)
     stats.online(true,false)
     address=scope.launch(Dispatchers.IO){lookupAddress(now)}
    }else stats.online(false,false)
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
   address?.cancel()
   try{withContext(NonCancellable+Dispatchers.IO){t.close()}}
   finally{stats.emit(Event.NET_END);stats.close()}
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
 private suspend fun preflight():Preflight{
  var bound:android.net.Network?=null
  var initial=true
  val phase=java.util.concurrent.atomic.AtomicReference(Event.SAMPLE_LINK)
  return scope.measureWindow(health={
   if(initial){
    delay(150)
    awaitFullNetwork({activeVpn()!=null},{delay(it)})
    bound=activeVpn()
   }
   val net=bound ?: return@measureWindow false
   fun current()=net==activeVpn()
   val fresh=initial
   initial=false
   if(!fresh)phase.set(Event.SAMPLE_CHECK)
   verifyStartup(fresh,::current,{record(Event.BOOT_RETRY)}){
    val attempt=currentCoroutineContext()
    val round=ProbeRound(::elapsedRealtime)
    verifyPath(false,::current,{},
     primary={scope.readAsync{tunnelCheck(net,1500,round){attempt.ensureActive()}}},
     fallback={scope.readAsync{current() && round.reply(tunnelHttps(net))}},confirm={false},round=round)
   }
  },transfer={
   val net=checkNotNull(bound)
   val credential=device().getString("token")
   speedPair({net==activeVpn()}){upload,_->
    phase.set(if(upload)Event.SAMPLE_UP else Event.SAMPLE_DOWN)
    sample(net,upload,credential)
   }
  },failure={error->
   record(phase.get(),error)
   if(error is TimeoutCancellationException)record(Event.SAMPLE_BUDGET,error)
  },busy={record(Event.SPEED_BUSY)},during={bound!=null && bound==activeVpn()})
 }
 override fun onRevoke(){scope.launch{record(Event.REVOKED);p.edit().putBoolean("wanted",false).apply();gate.request(false,lastId){}}}
 override fun onDestroy(){
  scope.cancel()
  if(Live.state!=Phase.ERROR){Live.info.value=Info();nm.cancel(2)}
  runCatching{Widget.refresh(this)}
  super.onDestroy()
 }
}
