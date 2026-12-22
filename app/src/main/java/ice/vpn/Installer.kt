package ice.vpn

import android.app.PendingIntent
import android.content.*
import android.content.pm.PackageInstaller
import android.content.pm.PackageInstaller.*
import android.os.Build
import java.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal data class UpdateState(
 val text:String="", val progress:Int=-1, val busy:Boolean=false,
 val available:Boolean=false, val permission:Boolean=false, val confirmation:Intent?=null
)

internal fun installMessage(status:Int)=when(status){
 STATUS_SUCCESS->"Обновление установлено."
 STATUS_FAILURE_ABORTED->"Установка отменена. Для повтора нажми «Обновить»."
 STATUS_FAILURE_BLOCKED->"Android заблокировал установку. Проверь разрешение для neuro-vpn и настройки безопасности телефона."
 STATUS_FAILURE_CONFLICT->"Установщик обнаружил конфликт с установленной версией."
 STATUS_FAILURE_INCOMPATIBLE->"Версия несовместима с устройством."
 STATUS_FAILURE_INVALID->"Android отклонил APK как повреждённый или неподписанный."
 STATUS_FAILURE_STORAGE->"Недостаточно места для установки."
 else->"Android не установил обновление. Код $status."
}

internal suspend fun runPipeline(stop:suspend ()->Unit,version:suspend ()->Long,
 current:Long,allowed:()->Boolean,request:()->Unit,install:suspend (Long)->Unit):Boolean{
 stop()
 val expected=version()
 if(expected<=current)return false
 if(allowed())install(expected) else request()
 return true
}

// Only the application context is retained. The Activity handles system prompts
// when resumed, including after a rotation or a trip to system settings.
internal object Updates {
 val state=MutableStateFlow(UpdateState())
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
 private var check:Job?=null
 private var watchdog:Job?=null
 private var session=-1
 fun preview(context:Context){
  if(state.value.text.isNotEmpty() || updateRunning.get())return
  val app=context.applicationContext
  check=scope.launch{
   try{
    val newer=withContext(Dispatchers.IO){app.version()>BuildConfig.VERSION_CODE}
    state.value=UpdateState(if(newer)"Доступно обновление" else "Установлена последняя версия",available=newer)
   }catch(e:CancellationException){throw e}
   catch(e:Exception){state.value=UpdateState("Для повторной проверки нажми «Обновить».")}
  }
 }
 private fun display(text:String,pct:Int=-1){
  state.value=UpdateState(text,pct,busy=true,available=state.value.available)
 }
 fun finish(text:String,available:Boolean=true){
  watchdog?.cancel()
  session=-1
  updateRunning.set(false)
  state.value=UpdateState(text,available=available)
 }
 fun start(context:Context){
  if(!updateRunning.compareAndSet(false,true))return
  check?.cancel()
  val app=context.applicationContext
  scope.launch{
   var stage="Отключение VPN"
   try{
    val found=runPipeline(
     stop={
      display(if(Live.enabled)"Отключаем VPN…" else "Проверяем сеть…")
      app.stopForUpdate()
     },
     version={
      stage="Проверка версии"
      display("Проверяем версию…")
      try{withContext(Dispatchers.IO){app.version()}}
      catch(e:IOException){
       delay(1200)
       withContext(Dispatchers.IO){app.version()}
      }
     },
     current=BuildConfig.VERSION_CODE.toLong(),
     allowed={app.packageManager.canRequestPackageInstalls()},
     request={
      state.value=UpdateState("Разреши установку из neuro-vpn и вернись в приложение.",busy=true,available=true,permission=true)
     },
     install={expected->
      stage="Загрузка APK"
      val file=app.downloadUpdate(expected,::display)
      stage="Запуск установщика"
      display("Передаём файл установщику Android…")
      try{submit(app,file)}
      catch(e:UnsupportedOperationException){
       prompt(app.installIntent(file))
      }
     })
    if(!found)finish("Установлена последняя версия",false)
   }catch(e:UpdateProblem){finish(e.message.orEmpty())}
   catch(e:SecurityException){finish("$stage. Android отказал в доступе. Проверь разрешения neuro-vpn.")}
   catch(e:IOException){finish("$stage. Ошибка передачи данных или записи файла. Повтори попытку.")}
   catch(e:Exception){finish("$stage. Не удалось завершить операцию (${e.javaClass.simpleName}).")}
  }
 }
 fun permissionOpened(){
  display("Разреши установку из neuro-vpn и вернись в приложение.")
 }
 fun permissionReturned(context:Context){
  updateRunning.set(false)
  if(context.packageManager.canRequestPackageInstalls())start(context)
  else finish("Установка не разрешена. Разреши установку приложений из neuro-vpn в настройках Android.")
 }
 private fun prompt(intent:Intent){
  watchdog?.cancel()
  state.value=UpdateState("Подтверди обновление в окне Android.",busy=true,available=true,confirmation=intent)
 }
 fun confirmationOpened(){
  display("Ожидаем решения установщика…")
 }
 fun confirmationReturned(){
  if(!updateRunning.get())return
  watch(45000,"Android не подтвердил установку. Проверь версию и повтори попытку.")
 }
 private fun watch(ms:Long,error:String){
  watchdog?.cancel()
  watchdog=scope.launch{delay(ms);finish(error)}
 }
 fun result(id:Int,status:Int,action:Intent?){
  if(id<0 || id!=session)return
  if(status==STATUS_PENDING_USER_ACTION){
   if(action!=null)prompt(action) else finish("Android не передал запрос подтверждения.")
  }else finish(installMessage(status),status!=STATUS_SUCCESS)
 }
 private suspend fun submit(app:Context,file:File){
  val installer=app.packageManager.packageInstaller
  val params=SessionParams(SessionParams.MODE_FULL_INSTALL).apply{
   setAppPackageName(app.packageName)
   setSize(file.length())
   if(Build.VERSION.SDK_INT>=31)setRequireUserAction(SessionParams.USER_ACTION_REQUIRED)
  }
  val id=withContext(Dispatchers.IO){installer.createSession(params)}
  session=id
  val intent=Intent(app,InstallResult::class.java).setAction(app.packageName+".INSTALL_RESULT")
  val flags=PendingIntent.FLAG_UPDATE_CURRENT or (if(Build.VERSION.SDK_INT>=31)PendingIntent.FLAG_MUTABLE else 0)
  try{
   val status=PendingIntent.getBroadcast(app,id,intent,flags)
   withContext(Dispatchers.IO){
    installer.openSession(id).use{target->
     target.openWrite("base.apk",0,file.length()).use{out->
      file.inputStream().use{it.copyTo(out,65536)}
      target.fsync(out)
     }
     target.commit(status.intentSender)
    }
   }
   if(session==id && state.value.confirmation==null)watch(60000,"Нет ответа от установщика Android. Нажми «Обновить» ещё раз.")
  }catch(e:Exception){
   runCatching{installer.abandonSession(id)}
   session=-1
   throw e
  }
 }
}

class InstallResult:BroadcastReceiver(){
 override fun onReceive(context:Context,intent:Intent){
  if(intent.action!=context.packageName+".INSTALL_RESULT")return
  @Suppress("DEPRECATION")
  val confirmation=intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
  Updates.result(intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID,-1),
   intent.getIntExtra(PackageInstaller.EXTRA_STATUS,STATUS_FAILURE),confirmation)
 }
}
