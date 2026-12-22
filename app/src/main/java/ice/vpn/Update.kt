package ice.vpn

import android.content.*
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import java.io.*
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

internal class UpdateProblem(message:String):IOException(message)
internal val updateRunning=AtomicBoolean(false)

internal suspend fun awaitDirect(
 active:()->Boolean, stop:()->Unit, direct:()->Boolean, wait:suspend ()->Unit={delay(150)}
){
 if(active())stop()
 while(active() || !direct())wait()
}

internal suspend fun Context.stopForUpdate(){
 val cm=getSystemService(ConnectivityManager::class.java)
 p.edit().putBoolean("wanted",false).apply()
 val ready=withTimeoutOrNull(30000L){
  awaitDirect(
   active={Live.state!=Phase.OFF && Live.state!=Phase.ERROR},
   stop={startService(command(false))},
   direct={
    val caps=cm.getNetworkCapabilities(cm.activeNetwork)
    caps!=null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
     caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
   })
  true
 }
 if(ready!=true) throw UpdateProblem("Нет прямого подключения. Проверь интернет и состояние VPN.")
}

internal fun copyPackage(input:InputStream,out:OutputStream,size:Long,progress:(Int)->Unit){
 if(size !in 1L..256L*1024*1024)throw UpdateProblem("Сервер не сообщил корректный размер APK.")
 val buffer=ByteArray(65536)
 var count=0L
 var percent=-1
 while(true){
  val read=input.read(buffer)
  if(read<0)break
  count+=read
  if(count>size)throw UpdateProblem("Размер APK не совпадает с заявленным.")
  out.write(buffer,0,read)
  val next=(count*100/size).toInt()
  if(next!=percent){percent=next;progress(next)}
 }
 if(count!=size)throw UpdateProblem("Загрузка прервалась на $percent%. Повтори обновление.")
}

internal fun Context.verifyPackage(file:File,expected:Long){
 val flags=PackageManager.GET_SIGNING_CERTIFICATES
 val apk=packageManager.getPackageArchiveInfo(file.absolutePath,flags)
  ?:throw UpdateProblem("Android не распознал файл APK.")
 val mine=packageManager.getPackageInfo(packageName,flags)
 if(apk.packageName!=packageName || apk.longVersionCode!=expected || apk.longVersionCode<=mine.longVersionCode)
  throw UpdateProblem("Версия или имя приложения не совпадает. Проверь обновления ещё раз.")
 val signed=apk.signingInfo?.apkContentsSigners
 val installed=mine.signingInfo?.apkContentsSigners
 if(signed.isNullOrEmpty() || installed.isNullOrEmpty() || !signed.contentEquals(installed))
  throw UpdateProblem("Подпись APK не совпадает. Установка отменена.")
}

internal suspend fun Context.downloadUpdate(expected:Long,report:(String,Int)->Unit):File=withContext(Dispatchers.IO){
 val dir=File(cacheDir,"updates")
 if(!dir.isDirectory && !dir.mkdirs())throw UpdateProblem("Не удалось создать каталог обновления.")
 val target=File(dir,"release-$expected.apk")
 if(target.isFile){
  report("Проверяем сохранённый APK…",-1)
  if(runCatching{verifyPackage(target,expected)}.isSuccess)return@withContext target
  target.delete()
 }
 dir.listFiles()?.filter{it!=target && it.isFile}?.forEach{it.delete()}
 val tmp=File(dir,"release-$expected.part")
 val conn=URL("https://${BuildConfig.HOST}:51821/release").openConnection() as HttpsURLConnection
 try{
  conn.sslSocketFactory=pinned
  conn.connectTimeout=12000
  conn.readTimeout=45000
  conn.useCaches=false
  conn.instanceFollowRedirects=false
  conn.setRequestProperty("Authorization",device().getString("token"))
  conn.setRequestProperty("Accept-Encoding","identity")
  conn.setRequestProperty("Connection","close")
  report("Связываемся с сервером…",0)
  val status=conn.responseCode
  if(status!=200)throw UpdateProblem("Сервер не выдал APK. Код HTTP $status.")
  val size=conn.contentLengthLong
  if(dir.usableSpace<size+8L*1024*1024)throw UpdateProblem("Недостаточно места для загрузки обновления.")
  conn.inputStream.use{src->FileOutputStream(tmp).use{out->
   copyPackage(src,out,size){pct->ensureActive();report("Загрузка APK · $pct%",pct)}
   out.fd.sync()
  }}
  ensureActive()
  if(!tmp.renameTo(target))throw UpdateProblem("Не удалось сохранить обновление.")
  report("Проверяем версию и подпись…",-1)
  try{verifyPackage(target,expected)}catch(e:Exception){target.delete();throw e}
  target
 }finally{conn.disconnect();tmp.delete()}
}

internal fun Context.installIntent(file:File):Intent{
 val uri=FileProvider.getUriForFile(this,"$packageName.apk",file)
 return Intent(Intent.ACTION_VIEW).apply{
  setDataAndType(uri,"application/vnd.android.package-archive")
  clipData=ClipData.newRawUri("neuro-vpn",uri)
  addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
 }
}
