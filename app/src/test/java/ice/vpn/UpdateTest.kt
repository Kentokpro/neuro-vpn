package ice.vpn

import org.junit.Assert.*
import org.junit.Test
import java.io.*
import kotlinx.coroutines.*

class UpdateTest {
 @Test fun noDisconnectWhenOff()=runBlocking{
  awaitDirect({false},{fail("Already off")},{true},{fail("Already online")})
 }
 @Test fun waitForServiceAndNetwork()=runBlocking{
  var ticks=0
  var stops=0
  awaitDirect({ticks<2},{stops++},{ticks>=4},{ticks++;check(ticks<=4)})
  assertEquals(1,stops)
  assertEquals(4,ticks)
 }
 @Test fun stuckVpnDoesNotStartDownload()=runBlocking{
  val completed=withTimeoutOrNull(100){
   awaitDirect({true},{},{true},{delay(5)})
   true
  }
  assertNull(completed)
 }
 @Test fun boundedTransfer(){
  val bytes=ByteArray(2_000_017){it.toByte()}
  val progress=mutableListOf<Int>()
  val target=ByteArrayOutputStream()
  copyPackage(bytes.inputStream(),target,bytes.size.toLong()){progress.add(it)}
  assertArrayEquals(bytes,target.toByteArray())
  assertEquals(100,progress.last())
  assertTrue(progress.zipWithNext().all{it.first<it.second})
 }
 @Test fun invalidLengthIsRejected(){
  for(n in listOf(-1L,0L,8L,10L,Long.MAX_VALUE)){
   assertThrows(UpdateProblem::class.java){
    copyPackage(ByteArray(9).inputStream(),ByteArrayOutputStream(),n){}
   }
  }
 }
}

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk=[35])
class InstallerTest {
 private val app get()=org.robolectric.RuntimeEnvironment.getApplication()
 @Test fun installerCanReadOnlyTheSharedApk(){
  val file=File(app.cacheDir,"updates/release-4.apk")
  file.parentFile!!.mkdirs()
  file.writeText("test apk")
  try{
   val intent=app.installIntent(file)
   val uri=requireNotNull(intent.data)
   assertEquals(android.content.Intent.ACTION_VIEW,intent.action)
   assertEquals("application/vnd.android.package-archive",intent.type)
   assertEquals("content",uri.scheme)
   assertEquals(app.packageName+".apk",uri.authority)
   assertEquals(uri,intent.clipData!!.getItemAt(0).uri)
   assertEquals(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,intent.flags)
   val provider=androidx.core.content.FileProvider()
   provider.attachInfo(app,app.packageManager.resolveContentProvider(uri.authority!!,android.content.pm.PackageManager.GET_META_DATA)!!)
   val fd=provider.openFile(uri,"r")
   assertEquals("test apk",android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use{it.readText()})
   assertThrows(IllegalArgumentException::class.java){
    app.installIntent(File(app.filesDir,"unrelated"))
   }
  }finally{file.delete()}
 }
 @Test fun rejectsBrokenArchive(){
  val file=File(app.cacheDir,"bad.apk")
  file.writeText("invalid")
  try{
   assertThrows(UpdateProblem::class.java){app.verifyPackage(file,4L)}
  }finally{file.delete()}
 }
}
