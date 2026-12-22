package ice.vpn

import android.os.*
import android.content.*
import android.net.VpnService
import androidx.activity.*
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.core.view.WindowCompat
import kotlinx.coroutines.*
import java.io.File

val racing=FontFamily(Font(R.font.russo))
val modes=listOf("Все приложения","Только выбранные","Кроме выбранных")
@Composable fun Race(s:String,sz:Int,c:Color,mod:Modifier=Modifier){
 Text(s,mod,style=TextStyle(color=c,fontFamily=racing,fontWeight=FontWeight.Bold,
 fontSize=sz.sp,textGeometricTransform=TextGeometricTransform(1.03f,-.2f)),maxLines=1,overflow=TextOverflow.Ellipsis)
}
class Main:ComponentActivity(){
 private val consent=registerForActivityResult(ActivityResultContracts.StartActivityForResult()){if(it.resultCode==RESULT_OK)startForegroundService(command(true))}
 private fun flip(){
  if(Live.busy)return
  if(Live.enabled){startService(command(false));return}
  val req=VpnService.prepare(this)
  if(req!=null)consent.launch(req) else startForegroundService(command(true))
 }
 override fun onCreate(b:Bundle?){
  super.onCreate(b)
  enableEdgeToEdge()
  if(Build.VERSION.SDK_INT>=33&&checkSelfPermission("android.permission.POST_NOTIFICATIONS")!=0)
   requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"),1)
  setContent{App()}
 }
 @Composable fun App(){
  var theme by remember{mutableIntStateOf(p.getInt("theme",2))}
  var page by remember{mutableIntStateOf(if(p.getBoolean("active",false))0 else -1)}
  var mode by remember{mutableIntStateOf(p.getInt("mode",0))}
  var auto by remember{mutableStateOf(p.getBoolean("auto",false))}
  var msg by remember{mutableStateOf("")}
  var loading by remember{mutableStateOf(false)}
  var newer by remember{mutableStateOf(false)}
  var apk by remember{mutableStateOf<File?>(null)}
  val scope=rememberCoroutineScope()
  val data by Live.info.collectAsState()
  val c=ink(theme)
  fun checkUpdate(){
   if(loading)return
   loading=true;msg="Проверяем…"
   scope.launch{
    try{
     newer=withContext(Dispatchers.IO){version()>BuildConfig.VERSION_CODE}
     msg=if(newer)"Доступно обновление" else "Установлена последняя версия"
    }catch(e:Exception){msg="Не удалось проверить обновления"}
    loading=false
   }
  }
  LaunchedEffect(page>=0){if(page>=0)checkUpdate()}
  BackHandler(page>0){page=if(page==1)0 else 1}
  SideEffect{
   WindowCompat.getInsetsController(window,window.decorView).apply{
    isAppearanceLightStatusBars=light(theme);isAppearanceLightNavigationBars=light(theme)
   }
  }
  MaterialTheme(colorScheme=if(light(theme))lightColorScheme(primary=Color(0xff006d71)) else darkColorScheme(primary=Color(0xff81e6e1))){
   Box(Modifier.fillMaxSize()){
    Backdrop(theme,Modifier.matchParentSize())
    if(page<=0){
     Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal=24.dp)){
      if(page<0){
       var code by remember{mutableStateOf("")}
       Spacer(Modifier.weight(1f))
       Race("neuro-vpn",39,c)
       Spacer(Modifier.height(20.dp))
       Surface(shape=RoundedCornerShape(24.dp),color=Color.White.copy(.91f)){
        Column(Modifier.fillMaxWidth().padding(20.dp),verticalArrangement=Arrangement.spacedBy(14.dp)){
         Text("Активация устройства",fontSize=22.sp,fontWeight=FontWeight.Bold)
         OutlinedTextField(code,{code=it.trim()},label={Text("Одноразовый код")},singleLine=true)
         Button(enabled=code.length==43&&!loading,onClick={
          loading=true;msg="Подключаемся…"
          scope.launch{
           try{withContext(Dispatchers.IO){activate(code)};code="";page=0;Widget.refresh(this@Main)}
           catch(e:Exception){msg="Проверь код и доступность сервера"};loading=false
          }
         }){Text("Активировать")}
         Text(msg)
        }
       }
       Spacer(Modifier.weight(1f))
      }else{
       var timer by remember{mutableLongStateOf(0)}
       LaunchedEffect(data.start){while(true){timer=if(data.start==0L)0 else (SystemClock.elapsedRealtime()-data.start)/1000;delay(1000)}}
       Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End,verticalAlignment=Alignment.CenterVertically){
        if(newer)TextButton({page=1}){Text("Обновить",color=c)}
        Text("⚙",Modifier.clickable{page=1}.padding(9.dp),color=c,fontSize=30.sp)
       }
       Spacer(Modifier.weight(.45f))
       Race(data.state.label,27,c)
       Spacer(Modifier.height(19.dp))
       Race("%02d:%02d:%02d".format(timer/3600,timer/60%60,timer%60),22,c)
       if(data.state==Phase.LOST)Text("Интернет заблокирован · повторяем попытку",color=c,fontWeight=FontWeight.Bold)
       Spacer(Modifier.weight(.75f))
       var expanded by remember{mutableStateOf(false)}
       Column(Modifier.clickable{expanded=!expanded}){
        Race(if(Live.up)data.down.f() else "—",if(data.down>=1000)65 else 81,c)
        Race("Мбит/с",27,c)
        if(Live.up)Race("↑ "+data.out.f()+"  ·  "+data.ms+" мс",16,c.copy(.83f))
        if(expanded)Text("↓ "+(data.rx/1e6).f()+" МБ   ↑ "+(data.tx/1e6).f()+" МБ\n"+data.ip,color=c)
       }
       Spacer(Modifier.weight(1.2f))
       Race("Тест при запуске",16,c)
       Race(data.test,if(data.test.length>16)16 else 24,c)
       Spacer(Modifier.weight(1.5f))
       val shape=RoundedCornerShape(24.dp)
       Row(Modifier.fillMaxWidth().clip(shape).background((if(light(theme))Color.White else Color.Black).copy(.48f))
         .border(1.dp,Color.White.copy(.66f),shape).padding(horizontal=14.dp,vertical=18.dp),verticalAlignment=Alignment.CenterVertically){
        Race(modes[mode],16,c,Modifier.weight(1f).clickable{page=3}.padding(vertical=10.dp))
        val color=if(data.state==Phase.LOST)Color(0xffdb6300) else accent(theme)
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp){
         Switch(Live.enabled,{flip()},Modifier.width(90.dp).scale(1.5f,1.3f).alpha(if(Live.busy).58f else 1f),
          enabled=!Live.busy,colors=SwitchDefaults.colors(checkedTrackColor=color,checkedThumbColor=Color.White,uncheckedTrackColor=Color(0xff77919c),uncheckedThumbColor=Color.White))
        }
       }
       Spacer(Modifier.height(22.dp))
      }
     }
    }else Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.surface.copy(.96f)){
     Column(Modifier.safeDrawingPadding().padding(horizontal=20.dp)){
      TextButton({page=if(page==1)0 else 1}){Text("‹   Назад")}
      Text(listOf("","Настройки","Тема","Приложения")[page],fontSize=30.sp,fontWeight=FontWeight.Bold)
      Spacer(Modifier.height(16.dp))
      when(page){
       1->Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)){
        OutlinedButton({page=2},Modifier.fillMaxWidth()){Text("Тема  ·  "+themes[theme])}
        OutlinedButton({page=3},Modifier.fillMaxWidth()){Text("Трафик  ·  "+modes[mode])}
        Row(verticalAlignment=Alignment.CenterVertically){
         Text("Подключать после перезагрузки",Modifier.weight(1f))
         Switch(auto,{auto=it;p.edit().putBoolean("auto",it).apply()})
        }
        HorizontalDivider()
        Text("neuro-vpn  "+BuildConfig.VERSION_NAME)
        Text(msg)
        Button({checkUpdate()},enabled=!loading){Text("Проверить обновление")}
        if(newer)Button({
         loading=true;msg="Подготовка установки…"
         scope.launch{
          try{
           val f=apk?:withContext(Dispatchers.IO){download()}
           apk=f;msg="Если Android запросит разрешение, выдай его и нажми «Обновить» ещё раз."
           install(f)
          }catch(e:Exception){msg="Ошибка загрузки или проверки подписи";apk=null}
          loading=false
         }
        },enabled=!loading){Text("Обновить")}
        Text("Скорость измеряется через Cloudflare после подключения. Нажми на скорость на главном экране, чтобы увидеть объём трафика и внешний IP.")
       }
       2->LazyColumn{items(20){i->
        Box(Modifier.fillMaxWidth().padding(vertical=5.dp).height(90.dp).clip(RoundedCornerShape(16.dp)).clickable{
         theme=i;p.edit().putInt("theme",i).apply()
        },contentAlignment=Alignment.CenterStart){
         Backdrop(i,Modifier.matchParentSize())
         Race("%02d  ".format(i+1)+themes[i]+if(i==theme)"  ✓" else "",20,ink(i),Modifier.padding(16.dp))
        }
       }}
       3->{
        var selected by remember{mutableStateOf(p.getStringSet("apps",emptySet()).orEmpty().toSet())}
        val apps by produceState<List<Pair<String,String>>>(emptyList()){
         value=withContext(Dispatchers.IO){packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),0)
          .filter{it.activityInfo.packageName!=packageName}.map{it.activityInfo.packageName to it.loadLabel(packageManager).toString()}.distinctBy{it.first}.sortedBy{it.second}}
        }
        if(Live.enabled)Text("Для изменения списка выключи VPN.")
        modes.forEachIndexed{i,title->Row(verticalAlignment=Alignment.CenterVertically){
         RadioButton(mode==i,{mode=i;p.edit().putInt("mode",i).apply()},enabled=!Live.enabled);Text(title)
        }}
        if(mode!=0)LazyColumn{items(apps){(pkg,title)->
         Row(verticalAlignment=Alignment.CenterVertically){
          Checkbox(pkg in selected,{yes->
           selected=if(yes)selected+pkg else selected-pkg
           p.edit().putStringSet("apps",selected).apply()
          },enabled=!Live.enabled)
          Column{Text(title);Text(pkg,fontSize=11.sp)}
         }
        }}
       }
      }
     }
    }
   }
  }
 }
}
