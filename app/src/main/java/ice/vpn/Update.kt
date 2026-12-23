package ice.vpn

import android.content.*
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import java.io.*
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

internal open class UpdateProblem(message:String):IOException(message)
internal class IncompleteDownload:UpdateProblem("Загрузка прервалась.")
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
 if(count!=size)throw IncompleteDownload()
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
 var tag:String?=null
 var total=0L
 var pct=0
 val auth=device().getString("token")
 try{
  for(attempt in 1..3){
   ensureActive()
   val start=if(tag==null)0L else tmp.length()
   val conn=URL("https://${BuildConfig.HOST}:${BuildConfig.API_PORT}/release").openConnection() as HttpsURLConnection
   try{
    conn.sslSocketFactory=pinned
    conn.connectTimeout=12000
    conn.readTimeout=45000
    conn.useCaches=false
    conn.instanceFollowRedirects=false
    conn.setRequestProperty("Authorization",auth)
    conn.setRequestProperty("Accept-Encoding","identity")
    conn.setRequestProperty("Connection","close")
    if(start>0){
     conn.setRequestProperty("Range","bytes=$start-")
     conn.setRequestProperty("If-Range",tag!!)
    }
    report(if(attempt==1)"Связываемся с сервером…" else "Продолжаем загрузку · попытка $attempt из 3",pct)
    val status=conn.responseCode
    val size=conn.contentLengthLong
    val current=conn.getHeaderField("ETag")
    when(status){
     200->{
      if(size !in 1L..256L*1024*1024)throw UpdateProblem("Некорректный размер обновления.")
      total=size
      tag=current
      pct=0
      if(tmp.exists() && !tmp.delete())throw UpdateProblem("Не удалось заменить временный файл.")
     }
     206->if(!validRange(start,total,size,tag,current,conn.getHeaderField("Content-Range")))
      throw UpdateProblem("Сервер прислал неверную часть APK. Повтори обновление.")
     else->throw UpdateProblem("Сервер не выдал APK. Код HTTP $status.")
    }
    if(dir.usableSpace<size+8L*1024*1024)throw UpdateProblem("Недостаточно места для загрузки обновления.")
    val offset=total-size
    conn.inputStream.use{src->FileOutputStream(tmp,status==206).use{out->
     copyPackage(src,out,size){part->
      ensureActive()
      pct=((offset*100+size*part)/total).toInt()
      report("Загрузка APK · $pct%",pct)
     }
     out.fd.sync()
    }}
    break
   }catch(e:IOException){
    if(e is UpdateProblem && e !is IncompleteDownload)throw e
    if(e is javax.net.ssl.SSLHandshakeException)throw UpdateProblem("Сервер обновлений не прошёл проверку TLS.")
    if(attempt==3)throw UpdateProblem("Загрузка оборвалась на $pct% после трёх попыток. Проверь интернет.")
    if(total>0 && tmp.length()>=total)tag=null
   }finally{conn.disconnect()}
   delay(800L*attempt)
  }
  ensureActive()
  report("Проверяем файл и подпись…",-1)
  if(tmp.length()!=total || !matchesDigest(tmp,tag))throw UpdateProblem("APK повреждён. Повтори обновление.")
  if(!tmp.renameTo(target))throw UpdateProblem("Не удалось сохранить обновление.")
  try{verifyPackage(target,expected)}catch(e:Exception){target.delete();throw e}
  target
 }finally{tmp.delete()}
}

internal fun validRange(start:Long,total:Long,size:Long,tag:String?,current:String?,range:String?)=
 start in 1L until total && size==total-start && tag!=null && current==tag &&
 range=="bytes $start-${total-1}/$total"

internal fun matchesDigest(file:File,tag:String?):Boolean{
 if(tag==null)return true // Compatibility with servers predating resumable downloads.
 val md=MessageDigest.getInstance("SHA-256")
 file.inputStream().use{stream->
  val buffer=ByteArray(65536)
  while(true){
   val n=stream.read(buffer)
   if(n<0)break
   md.update(buffer,0,n)
  }
 }
 return tag=="\"" + md.digest().joinToString(""){"%02x".format(it)} + "\""
}

internal fun Context.installIntent(file:File):Intent{
 val uri=FileProvider.getUriForFile(this,"$packageName.apk",file)
 return Intent(Intent.ACTION_VIEW).apply{
  setDataAndType(uri,"application/vnd.android.package-archive")
  clipData=ClipData.newRawUri("neuro-vpn",uri)
  addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
 }
}
