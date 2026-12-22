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
import android.provider.Settings
import android.net.Uri
import androidx.compose.runtime.saveable.rememberSaveable
import java.io.IOException

val racing=FontFamily(Font(R.font.russo))
val modes=listOf("Все приложения","Только выбранные","Кроме выбранных")
@Composable fun Race(s:String,sz:Int,c:Color,mod:Modifier=Modifier){
 Text(s,mod,style=TextStyle(color=c,fontFamily=racing,fontWeight=FontWeight.Bold,
 fontSize=sz.sp,textGeometricTransform=TextGeometricTransform(1.03f,-.2f)),maxLines=1,overflow=TextOverflow.Ellipsis)
}
class Main:ComponentActivity(){
 private val consent=registerForActivityResult(ActivityResultContracts.StartActivityForResult()){if(it.resultCode==RESULT_OK)startForegroundService(command(true))}
 private fun flip(){
  if(Live.busy||updateRunning.get())return
  if(Live.enabled){startService(command(false));return}
  val req=VpnService.prepare(this)
  if(req!=null)consent.launch(req) else startForegroundService(command(true))
 }
 override fun onCreate(savedInstanceState:Bundle?){
  super.onCreate(savedInstanceState)
  enableEdgeToEdge()
  if(Build.VERSION.SDK_INT>=33&&checkSelfPermission("android.permission.POST_NOTIFICATIONS")!=0)
   requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"),1)
  setContent{CompositionLocalProvider(LocalArt provides remember{Art(this@Main)}){App()}}
 }
 @Composable fun App(){
  var theme by remember{mutableIntStateOf(p.getInt("theme",2))}
  var page by rememberSaveable{mutableIntStateOf(if(p.getBoolean("active",false))0 else -1)}
  var mode by remember{mutableIntStateOf(p.getInt("mode",0))}
  var auto by remember{mutableStateOf(p.getBoolean("auto",false))}
  var msg by remember{mutableStateOf("")}
  var loading by remember{mutableStateOf(false)}
  var newer by remember{mutableStateOf(false)}
  var progress by remember{mutableIntStateOf(-1)}
  var waiting by rememberSaveable{mutableStateOf(false)}
  var failedCheck by remember{mutableStateOf(false)}
  val scope=rememberCoroutineScope()
  val data by Live.info.collectAsState()
  val c=ink(if(page<0)2 else theme)
  val bright=light(theme)||page<0
  fun checkUpdate(){
   if(loading)return
   loading=true;msg="Проверяем…"
   scope.launch{
    try{
     newer=withContext(Dispatchers.IO){version()>BuildConfig.VERSION_CODE}
     failedCheck=false
     msg=if(newer)"Доступно обновление" else "Установлена последняя версия"
    }catch(e:Exception){failedCheck=true;msg="Не удалось проверить обновления"}
    loading=false
   }
  }
  val install=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){
   msg="Если установка не завершилась, нажми «Обновить» ещё раз."
  }
  suspend fun runUpdate(){
   if(loading || !updateRunning.compareAndSet(false,true))return
   loading=true
   try{
    msg=if(Live.enabled)"Отключаем VPN…" else "Проверяем сеть…"
    stopForUpdate()
    msg="Проверяем доступную версию…"
    val expected=withContext(Dispatchers.IO){version()}
    newer=expected>BuildConfig.VERSION_CODE
    failedCheck=false
    if(!newer){msg="Установлена последняя версия";return}
    val file=downloadUpdate(expected){status,pct->msg=status;progress=pct}
    currentCoroutineContext().ensureActive()
    if(!packageManager.canRequestPackageInstalls()){
     msg="Установка из neuro-vpn не разрешена. Нажми «Обновить» и разреши установку."
     return
    }
    msg="Подтверди установку в окне Android."
    install.launch(installIntent(file))
   }catch(e:CancellationException){throw e}
   catch(e:UpdateProblem){msg=e.message.orEmpty()}
   catch(e:ActivityNotFoundException){msg="Не найден системный установщик Android."}
   catch(e:SecurityException){msg="Android запретил установку. Проверь разрешение для neuro-vpn."}
   catch(e:IOException){msg="Не удалось получить обновление. Проверь подключение и повтори попытку."}
   catch(e:Exception){msg="Не удалось открыть обновление. Повтори попытку."}
   finally{loading=false;progress=-1;updateRunning.set(false)}
  }
  val permission=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){
   waiting=false
   if(packageManager.canRequestPackageInstalls())scope.launch{runUpdate()}
   else msg="Android не разрешил установку из neuro-vpn. Можно повторить попытку."
  }
  fun update(){
   if(loading||waiting)return
   if(packageManager.canRequestPackageInstalls()){scope.launch{runUpdate()};return}
   scope.launch{
    if(!updateRunning.compareAndSet(false,true))return@launch
    loading=true
    try{
     if(Live.enabled)msg="Отключаем VPN…"
     stopForUpdate()
     waiting=true
     msg="Разреши установку из neuro-vpn и вернись в приложение."
     permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:$packageName")))
    }catch(e:CancellationException){throw e}
    catch(e:UpdateProblem){msg=e.message.orEmpty()}
    catch(e:Exception){waiting=false;msg="Проверь доступ к интернету и разрешение на установку из neuro-vpn."}
    finally{loading=false;updateRunning.set(false)}
   }
  }
  LaunchedEffect(page>=0){if(page>=0&&!waiting&&!loading)checkUpdate()}
  BackHandler(page>0){page=if(page==1)0 else 1}
  SideEffect{
   WindowCompat.getInsetsController(window,window.decorView).apply{
    isAppearanceLightStatusBars=bright;isAppearanceLightNavigationBars=bright
   }
  }
  MaterialTheme(colorScheme=if(bright)
   lightColorScheme(primary=Color(0xff005c60),onPrimary=Color.White,surface=Color(0xfff3fbff),onSurface=Color(0xff06192a),onSurfaceVariant=Color(0xff243c47))
  else darkColorScheme(primary=Color(0xff91f6ee),onPrimary=Color(0xff002327),surface=Color(0xff101723),onSurface=Color(0xfff4faff),onSurfaceVariant=Color(0xffd0deea))){
   Box(Modifier.fillMaxSize()){
    Box(Modifier.matchParentSize().background(if(bright)Color(0xffe6f9ff) else Color(0xff060b13)))
    if(page<0)Backdrop(2,Modifier.matchParentSize())
    if(page<=0){
     Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal=if(page<0)24.dp else 0.dp)){
      if(page<0){
       var code by remember{mutableStateOf("")}
       Spacer(Modifier.weight(1f))
       Race("neuro-vpn",39,c)
       Spacer(Modifier.height(20.dp))
       Surface(shape=RoundedCornerShape(24.dp),color=Color.White,contentColor=Color(0xff06192a)){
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
       Dashboard(theme,data,"%02d:%02d:%02d".format(timer/3600,timer/60%60,timer%60),mode,newer,
        onSwitch={flip()},onApps={page=3},onSettings={page=1})
      }
     }
    }else Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.surface,contentColor=MaterialTheme.colorScheme.onSurface){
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
        Button({checkUpdate()},enabled=!loading,colors=ButtonDefaults.buttonColors(disabledContainerColor=MaterialTheme.colorScheme.surfaceVariant,disabledContentColor=MaterialTheme.colorScheme.onSurfaceVariant)){Text("Проверить обновление")}
        if(progress>=0)LinearProgressIndicator(progress={progress/100f},modifier=Modifier.fillMaxWidth())
        if(newer||failedCheck){
         if(Live.enabled)Text("При обновлении VPN отключится. До повторного включения приложения будут выходить в интернет напрямую.")
         Button({update()},enabled=!loading&&!waiting){
          Text(if(Live.enabled)"Отключить VPN и обновить" else "Обновить")
         }
        }
        Text("Скорость измеряется через Cloudflare после подключения. Нажми на скорость на главном экране, чтобы увидеть объём трафика и внешний IP.")
       }
       2->LazyColumn{items(20){i->
        Box(Modifier.fillMaxWidth().padding(vertical=5.dp).height(90.dp).clip(RoundedCornerShape(16.dp)).clickable{
         theme=i;p.edit().putInt("theme",i).apply()
        },contentAlignment=Alignment.CenterStart){
         Backdrop(i,Modifier.matchParentSize())
         Surface(modifier=Modifier.padding(12.dp),shape=RoundedCornerShape(14.dp),
          color=if(light(i))Color(0xfff2fbff) else Color(0xff0a1322),contentColor=ink(i)){
          Text("%02d  ".format(i+1)+themes[i]+if(i==theme)"   ✓" else "",fontSize=18.sp,
           fontWeight=FontWeight.Bold,modifier=Modifier.padding(horizontal=12.dp,vertical=7.dp))
         }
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
