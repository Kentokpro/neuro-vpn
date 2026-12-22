package ice.vpn

import android.app.*
import android.content.*
import android.net.VpnService
import android.os.SystemClock.elapsedRealtime
import android.appwidget.*
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.URL
import java.net.HttpURLConnection
import java.util.Locale

enum class Phase(val label:String){
 OFF("Отключено"), START("Подключение…"), ON("Подключено"), LOST("Нет связи"), STOP("Отключение…"), ERROR("VPN остановлен")
}
data class Info(val state:Phase=Phase.OFF,val start:Long=0,val rx:Long=0,val tx:Long=0,
 val down:Double=0.0,val out:Double=0.0,val ms:Long=0,val test:String="—",val ip:String="")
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
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private val nm by lazy {getSystemService(NotificationManager::class.java)}
 private var session:Job?=null
 private var tunnel:Tunnel?=null
 private var test:Job?=null
 private fun notification(alert:String?=null):Notification{
  val v=Live.info.value
  return Notification.Builder(this,if(alert==null)"vpn" else "alert")
   .setSmallIcon(R.drawable.flake).setContentIntent(openApp()).setOngoing(alert==null)
   .setContentTitle("neuro-vpn · "+v.state.label)
   .setContentText(alert?:if(Live.up)"↓ ${v.down.f()}  ↑ ${v.out.f()} Мбит/с · ${v.ms} мс" else "Проверка соединения")
   .apply{if(Live.enabled&&!Live.busy)addAction(Notification.Action.Builder(null,"Отключить",toggle()).build())}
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
  if(updateRunning.get()||i?.action=="OFF"||!p.getBoolean("active",false)||(i==null&&!p.getBoolean("wanted",false))){
   p.edit().putBoolean("wanted",false).apply()
   state(Phase.STOP)
   scope.launch{session?.cancelAndJoin();stopSelf(id)}
   return START_NOT_STICKY
  }
  if(session?.isActive==true)return START_STICKY
  p.edit().putBoolean("wanted",true).apply()
  Live.info.value=Info()
  state(Phase.START)
  session=scope.launch {
   try{ monitor() }catch(e:CancellationException){throw e}
   catch(e:Exception){state(Phase.ERROR,"Ошибка VPN. Трафик может идти напрямую");stopSelf(id)}
   finally{test?.cancel();tunnel?.close();tunnel=null}
  }
  return START_STICKY
 }
 private suspend fun monitor()=coroutineScope {
  val t=Tunnel(this@Ice)
  tunnel=t
  t.block()
  var split=false
  var ready=false
  var fails=0
  var first=true
  var last=0L to 0L
  var stamp=elapsedRealtime()
  while(isActive){
   if(!ready){
    ready=runCatching{t.open(false);true}.getOrElse{t.block();false}
    last=0L to 0L
   }
   val begin=elapsedRealtime()
   val ok=ready && runCatching{String(api("ping"))=="ok"}.getOrDefault(false)
   ensureActive()
   val now=elapsedRealtime()
   if(!ok){
    fails++
    if(split || fails%4==0){ t.block();ready=false;split=false }
    test?.cancel()
    if(Live.state!=Phase.LOST)state(Phase.LOST,"Интернет заблокирован. Восстанавливаем VPN")
    delay(1500)
    continue
   }
   fails=0
   if(!split&&p.getInt("mode",0)!=0){
    t.open(true);split=true;last=0L to 0L;stamp=now
    continue
   }
   if(!Live.up){
    val restored=Live.state==Phase.LOST
    Live.info.value=Live.info.value.copy(start=now)
    state(Phase.ON,if(restored)"Защищённое соединение восстановлено" else null)
    if(first){
     first=false
     test=launch {measure()}
    }
   }
   val b=t.counters()
   val sec=(now-stamp).coerceAtLeast(1)/1000.0
   val r=(b.first-last.first).coerceAtLeast(0)
   val w=(b.second-last.second).coerceAtLeast(0)
   val old=Live.info.value
   Live.info.value=old.copy(rx=old.rx+r,tx=old.tx+w,down=r*8/sec/1e6,out=w*8/sec/1e6,ms=now-begin)
   last=b;stamp=now
   nm.notify(1,notification())
   delay(1500)
  }
 }
 private suspend fun measure(){
  Live.info.value=Live.info.value.copy(test="Измеряем…")
  try{
   val ip=URL("https://speed.cloudflare.com/cdn-cgi/trace").openConnection().apply{connectTimeout=5000;readTimeout=5000}
   val addr=runCatching{ip.getInputStream().bufferedReader().useLines{lines->lines.firstOrNull{it.startsWith("ip=")}?.drop(3)}}.getOrNull()
   Live.info.value=Live.info.value.copy(ip=addr?:"")
   val down=sample(false)
   Live.info.value=Live.info.value.copy(test="↓ "+down.f()+"   ↑ …")
   val out=sample(true)
   Live.info.value=Live.info.value.copy(test="↓ "+down.f()+"   ↑ "+out.f()+" Мбит/с")
  }catch(e:Exception){Live.info.value=Live.info.value.copy(test="Тест прерван")}
 }
 override fun onRevoke(){p.edit().putBoolean("wanted",false).apply();stopSelf()}
 override fun onDestroy(){
  scope.cancel()
  if(Live.state!=Phase.ERROR){Live.info.value=Info();nm.cancel(2)}
  Widget.refresh(this)
  super.onDestroy()
 }
}
private suspend fun sample(upload:Boolean)=coroutineScope{
 val start=elapsedRealtime()
 val bytes=(1..3).map{async(Dispatchers.IO){
  val size=if(upload)8_000_000 else 32_000_000
  val c=URL("https://speed.cloudflare.com/"+if(upload)"__up" else "__down?bytes=$size").openConnection() as HttpURLConnection
  c.connectTimeout=6000;c.readTimeout=9000;c.useCaches=false
  val buf=ByteArray(65536)
  var total=0L
  try{
   if(upload){
    c.doOutput=true;c.setChunkedStreamingMode(65536)
    c.outputStream.use{while(isActive&&total<size&&elapsedRealtime()-start<5500){it.write(buf);total+=buf.size}}
    check(c.responseCode in 200..299)
   }else c.inputStream.use{while(isActive&&elapsedRealtime()-start<6500){val n=it.read(buf);if(n<0)break;total+=n}}
   total
  }finally{c.disconnect()}
 }}.awaitAll().sum()
 check(bytes>0)
 bytes*0.008/(elapsedRealtime()-start).coerceAtLeast(1)
}
