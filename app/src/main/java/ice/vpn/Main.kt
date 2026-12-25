package ice.vpn

import android.os.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.core.graphics.drawable.toBitmap
import android.view.HapticFeedbackConstants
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

val racing=FontFamily(Font(R.font.russo))
val modes=listOf("Все приложения","Только выбранные","Кроме выбранных")
@Composable fun Race(s:String,sz:Int,c:Color,mod:Modifier=Modifier){
 Text(s,mod,style=TextStyle(color=c,fontFamily=racing,fontWeight=FontWeight.Bold,
 fontSize=sz.sp,textGeometricTransform=TextGeometricTransform(1.03f,-.2f)),maxLines=1,overflow=TextOverflow.Ellipsis)
}
// Routes always lead back to the dashboard. Theme selection stays in settings.
internal fun backPage(page:Int)=when(page){
 2->1
 1,3->0
 else->page
}

@Composable private fun BackButton(page:Int,back:()->Unit){
 val color=MaterialTheme.colorScheme.primary
 TextButton(onClick=back,modifier=Modifier.heightIn(min=52.dp)){
  Canvas(Modifier.size(24.dp)){
   val w=size.width
   val h=size.height
   val stroke=2.3.dp.toPx()
   val tip=androidx.compose.ui.geometry.Offset(.15f*w,.5f*h)
   drawLine(color,tip,androidx.compose.ui.geometry.Offset(.87f*w,.5f*h),stroke,StrokeCap.Round)
   for(y in listOf(.2f,.8f)){
    drawLine(color,tip,androidx.compose.ui.geometry.Offset(.46f*w,y*h),stroke,StrokeCap.Round)
   }
  }
  Spacer(Modifier.width(10.dp))
  Text(if(page==3)"На главный экран" else "Назад",fontSize=17.sp,fontWeight=FontWeight.SemiBold)
 }
}

internal data class AppEntry(val pkg:String,val title:String)
internal fun selectedCount(all:List<AppEntry>,selected:Set<String>)=all.count{it.pkg in selected}
internal fun visibleApps(apps:List<AppEntry>,query:String):List<AppEntry>{
 val q=query.trim()
 return if(q.isEmpty())apps else apps.filter{it.title.contains(q,true) || it.pkg.contains(q,true)}
}

class Main:ComponentActivity(){
 @Composable private fun AppIcon(entry:AppEntry){
  val size=with(LocalDensity.current){36.dp.roundToPx()}
  val icon by produceState<ImageBitmap?>(null,entry.pkg,size){
   value=withContext(Dispatchers.IO){
    try{packageManager.getApplicationIcon(entry.pkg).toBitmap(size,size).asImageBitmap()}
    catch(_:android.content.pm.PackageManager.NameNotFoundException){null}
    catch(_:RuntimeException){null}
   }
  }
  Box(Modifier.size(36.dp),contentAlignment=Alignment.Center){
   icon?.let{Image(it,null,Modifier.fillMaxSize())} ?: Text(entry.title.take(1))
  }
 }

 private val consent=registerForActivityResult(ActivityResultContracts.StartActivityForResult()){if(it.resultCode==RESULT_OK)startForegroundService(command(true))}
 private fun flip(){
  if(Live.busy||updateRunning.get())return
  if(Live.enabled){startService(command(false));return}
  try{routes().validate()}catch(e:EmptySelection){
   record(Event.EMPTY)
   android.widget.Toast.makeText(this,"Выбери хотя бы одно приложение в настройках трафика",android.widget.Toast.LENGTH_LONG).show()
   return
  }
  val req=VpnService.prepare(this)
  if(req!=null)consent.launch(req) else startForegroundService(command(true))
 }
 override fun onCreate(savedInstanceState:Bundle?){
  super.onCreate(savedInstanceState)
  enableEdgeToEdge()
  if(p.getBoolean("active",false))record(Event.APP)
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
  val scope=rememberCoroutineScope()
  val data by Live.info.collectAsState()
  val c=ink(if(page<0)2 else theme)
  val bright=light(theme)||page<0
  val update by Updates.state.collectAsState()
  val lifecycleState by lifecycle.currentStateFlow.collectAsState()
  var inSettings by rememberSaveable{mutableStateOf(false)}
  fun returned(){
   if(inSettings){
    inSettings=false
    Updates.permissionReturned(this@Main)
   }
  }
  val permission=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){returned()}
  val installer=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){
   Updates.confirmationReturned()
  }
  DisposableEffect(lifecycle){
   val observer=LifecycleEventObserver{_,event->if(event==Lifecycle.Event.ON_RESUME)returned()}
   lifecycle.addObserver(observer)
   onDispose{lifecycle.removeObserver(observer)}
  }
  LaunchedEffect(page>=0){if(page>=0&&!inSettings)Updates.preview(this@Main)}
  LaunchedEffect(lifecycleState,update.permission,update.confirmation){
   if(lifecycleState!=Lifecycle.State.RESUMED)return@LaunchedEffect
   try{
    if(update.permission && !inSettings){
     Updates.permissionOpened()
     inSettings=true
     permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:$packageName")))
    }else update.confirmation?.let{intent->
     Updates.confirmationOpened()
     installer.launch(intent)
    }
   }catch(e:Exception){
    inSettings=false
    Updates.finish("Android не открыл системное окно. Проверь разрешение на установку для neuro-vpn.")
   }
  }
  val goBack:()->Unit={page=backPage(page)}
  BackHandler(enabled=page>0,onBack=goBack)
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
       Dashboard(theme,data,"%02d:%02d:%02d".format(timer/3600,timer/60%60,timer%60),mode,update.available,
        onSwitch={flip()},onApps={page=3},onSettings={page=1})
      }
     }
    }else Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.surface,contentColor=MaterialTheme.colorScheme.onSurface){
     Column(Modifier.safeDrawingPadding().padding(horizontal=20.dp)){
      BackButton(page,goBack)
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
        if(update.text.isNotBlank())Text(update.text)
        if(update.progress>=0)LinearProgressIndicator(progress={update.progress/100f},modifier=Modifier.fillMaxWidth())
        else if(update.busy)LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
        if(Live.enabled)Text("При нажатии VPN отключится. До повторного включения трафик пойдёт напрямую.")
        Button({Updates.start(this@Main)},enabled=!update.busy&&!inSettings,modifier=Modifier.fillMaxWidth()){
         Text("Обновить")
        }
        Text("Технические события VPN отправляются на твой сервер и удаляются через 30 дней. Адреса, запросы и названия приложений не записываются.")
        Text("При подключении VPN до пяти секунд измеряет скорость через LibreSpeed (Clouvider). Если замер не удался, подключение продолжается. Внешний IP определяется через Cloudflare. Внизу экрана виден последний успешный замер. Нажми на текущую скорость, чтобы увидеть время замера, объём трафика и внешний IP.")
       }
       2->LazyColumn{items(20){i->
        Box(Modifier.fillMaxWidth().padding(vertical=5.dp).height(90.dp).clip(RoundedCornerShape(16.dp)).clickable{
         theme=i;p.edit().putInt("theme",i).apply();record(Event.THEME)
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
        var selected by remember{mutableStateOf(p.getStringSet("apps",emptySet()).orEmpty().toSet()-packageName)}
        var query by rememberSaveable{mutableStateOf("")}
        val apps by produceState<List<AppEntry>?>(null){
         value=withContext(Dispatchers.IO){
          packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),0)
           .filter{it.activityInfo.packageName!=packageName}.distinctBy{it.activityInfo.packageName}
           .map{AppEntry(it.activityInfo.packageName,it.loadLabel(packageManager).toString())}
           .sortedBy{it.title.lowercase()}
         }
        }
        val count=remember(apps,selected){apps?.let{selectedCount(it,selected)}}
        val visible=remember(apps,query){visibleApps(apps.orEmpty(),query)}
        val editable=data.state.canEdit && !update.busy
        val colors=MaterialTheme.colorScheme
        val view=LocalView.current
        fun feedback(){view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)}
        LazyColumn(Modifier.fillMaxSize().imePadding()){
         if(!editable)item{Text("Изменить маршрутизацию можно после отключения VPN и завершения обновления.")}
         items(modes.size,key={"route-$it"}){i->
          Row(Modifier.fillMaxWidth().heightIn(min=56.dp).selectable(
           selected=mode==i,enabled=editable,role=Role.RadioButton,onClick={
            if(mode!=i && Live.state.canEdit && !updateRunning.get()){
             mode=i;p.edit().putInt("mode",i).apply();record(Event.MODE);feedback()
            }
           }).padding(end=12.dp),verticalAlignment=Alignment.CenterVertically){
           Text(modes[i],Modifier.weight(1f),fontWeight=if(i==mode)FontWeight.SemiBold else FontWeight.Normal)
           RadioButton(selected=mode==i,onClick=null,enabled=editable)
          }
         }
         if(mode!=0){
          item(key="search"){
           HorizontalDivider(color=colors.onSurface.copy(alpha=.14f))
           Row(Modifier.padding(vertical=10.dp),verticalAlignment=Alignment.CenterVertically){
            Text("Выбрано: "+(count?.toString()?:"…"),Modifier.weight(1f),fontWeight=FontWeight.SemiBold)
            if(query.isNotEmpty())TextButton({query=""}){Text("Сбросить поиск")}
           }
           if(count!=null && selected.size>count)Text("Вне списка: "+(selected.size-count),fontSize=12.sp,color=colors.onSurfaceVariant)
           if(mode==1 && count==0)Text("Выбери хотя бы одно приложение.",color=colors.primary)
           OutlinedTextField(query,{query=it},Modifier.fillMaxWidth().padding(bottom=12.dp),
            singleLine=true,label={Text("Поиск приложений")},shape=RoundedCornerShape(16.dp))
          }
          if(apps==null)item{LinearProgressIndicator(Modifier.fillMaxWidth())}
          else if(visible.isEmpty())item{Text("Приложения не найдены")}
          items(visible,key={it.pkg}){entry->
           val marked=entry.pkg in selected
           Row(Modifier.fillMaxWidth().heightIn(min=60.dp)
            .background(if(marked)colors.primary.copy(alpha=.085f) else Color.Transparent,RoundedCornerShape(12.dp))
            .toggleable(value=marked,enabled=editable,role=Role.Checkbox){yes->
             if(Live.state.canEdit && !updateRunning.get()){
              selected=if(yes)selected+entry.pkg else selected-entry.pkg
              p.edit().putStringSet("apps",selected).apply();record(Event.SELECTION);feedback()
             }
            }.padding(start=6.dp,end=12.dp,top=8.dp,bottom=8.dp),verticalAlignment=Alignment.CenterVertically){
            AppIcon(entry)
            Column(Modifier.weight(1f).padding(horizontal=12.dp)){
             Text(entry.title,maxLines=2,overflow=TextOverflow.Ellipsis)
             Text(entry.pkg,fontSize=11.sp,color=colors.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
            }
            Checkbox(checked=marked,onCheckedChange=null,enabled=editable)
           }
           HorizontalDivider(Modifier.padding(start=54.dp),thickness=.5.dp,color=colors.onSurface.copy(alpha=.12f))
          }
         }
        }
       }
      }
     }
    }
   }
  }
 }
}
