package ice.vpn

import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*

val themes=listOf("Синяя волна","Плазма","Лёд","Горизонт","Сияние","Импульс","Титан","Гонка","Спектр","Реактор",
 "Фудзи","Ежевика","Автоспорт","Графит","Напряжение","Затмение","Ледник","Океан","Дюны","Орбита")

fun ink(n:Int)=if(light(n))Color(0xff061d39) else Color.White
val LocalArt=staticCompositionLocalOf<Art>{error("Artwork unavailable")}

@Composable fun Backdrop(n:Int,modifier:Modifier){
 val art=LocalArt.current
 val painter=remember(n,art){Painter(art,n)}
 Canvas(modifier){
  val c=drawContext.canvas.nativeCanvas
  c.save()
  c.scale(size.width/390f,size.height/760f)
  painter.background(c)
  c.restore()
 }
}

@Composable fun Dashboard(n:Int,data:Info,clock:String,mode:Int,update:Boolean,
 onSwitch:()->Unit,onApps:()->Unit,onSettings:()->Unit){
 val art=LocalArt.current
 val painter=remember(n,art){Painter(art,n)}
 val prefs=LocalContext.current.p
 val saved by produceState(remember(prefs){prefs.lastSpeed()},prefs){
  val listener=SharedPreferences.OnSharedPreferenceChangeListener{store,key->
   if(key==SPEED_KEY || key==null)value=store.lastSpeed()
  }
  prefs.registerOnSharedPreferenceChangeListener(listener)
  value=prefs.lastSpeed()
  awaitDispose{prefs.unregisterOnSharedPreferenceChangeListener(listener)}
 }
 val l=painter.l
 val active=data.state in listOf(Phase.ON,Phase.START,Phase.LOST)
 val busy=data.state==Phase.START||data.state==Phase.STOP
 val position by animateFloatAsState(if(active)1f else 0f,label="VPN")
 var details by remember{mutableStateOf(false)}
 BoxWithConstraints(Modifier.fillMaxSize()){
  val w=maxWidth
  val h=maxHeight
  val unitX=w/390f
  val unitY=h/760f
  Canvas(Modifier.matchParentSize()){
   val c=drawContext.canvas.nativeCanvas
   c.save()
   c.scale(size.width/390f,size.height/760f)
   painter.draw(c,data,clock,mode,position,saved)
   c.restore()
  }
  Box(Modifier.offset(unitX*(l.sx-l.sw/2),unitY*(l.sy-l.sh/2))
    .size(unitX*l.sw,unitY*l.sh).semantics{
     contentDescription="VPN";stateDescription=data.state.label
    }.toggleable(active,enabled=!busy,role=Role.Switch){onSwitch()})
  val half=if(n==16||n==18)24 else 29
  Box(Modifier.offset(0.dp,unitY*(l.apps-half)).size(if(n==2||n==17)w*.59f else w,unitY*(half*2))
    .semantics{contentDescription=modes[mode]}.clickable(role=Role.Button,onClick=onApps))
  Box(Modifier.offset(0.dp,unitY*(l.speed-44)).size(w,unitY*145)
   .semantics{contentDescription="Скорость "+data.down.f()+" Мбит/с. Время "+clock+
    (saved?.let{". Последний замер. Приём "+it.down.f()+", отдача "+it.up.f()+" Мбит/с."}?:"")}
   .clickable(role=Role.Button){details=true})
  Box(Modifier.align(Alignment.TopEnd).padding(4.dp).size(44.dp)
    .background(if(light(n)) Color(0xE6F3FBFF) else Color(0xCC0A1525),CircleShape)
    .semantics{contentDescription=if(update)"Настройки, доступно обновление" else "Настройки"}
    .clickable(role=Role.Button,onClick=onSettings),contentAlignment=Alignment.Center){
   Text("⚙",fontSize=26.sp,color=ink(n))
   if(update)Box(Modifier.size(11.dp).background(Color(0xfff06225),CircleShape).align(Alignment.TopEnd))
  }
 }
 val measuring by Live.sampling.collectAsState()
 if(details)AlertDialog(onDismissRequest={details=false},
  containerColor=MaterialTheme.colorScheme.surface,
  titleContentColor=MaterialTheme.colorScheme.onSurface,
  textContentColor=MaterialTheme.colorScheme.onSurface,
  title={Text("Данные сеанса")},text={Text("Получено  "+(data.rx/1e6).f()+" МБ\nОтправлено  "+(data.tx/1e6).f()+" МБ\nВнешний IP  "+data.ip.ifEmpty{"—"}+
    (saved?.let{
     val whenMeasured=SimpleDateFormat("dd.MM.yyyy, HH:mm",Locale("ru")).format(Date(it.measuredAt))
     "\n\nПоследний замер · $whenMeasured\n"+it.summary()
    }?:""))},
  dismissButton={
   if(data.state==Phase.ON)TextButton(
    onClick={Live.sampleRequests.tryEmit(data.start)},enabled=measuring==null && data.sampleReady
   ){Text(if(measuring==null)"Измерить скорость" else "Идёт замер…")}
  },
  confirmButton={TextButton({details=false}){Text("Закрыть")}})
}
