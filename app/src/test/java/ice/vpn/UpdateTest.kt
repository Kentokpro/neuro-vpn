package ice.vpn

import org.junit.Assert.*
import org.junit.Test
import java.io.*
import kotlinx.coroutines.*

class UpdateTest {
 @Test fun oneClickStopsChecksThenInstalls()=runBlocking{
  val steps=mutableListOf<String>()
  val found=runPipeline({steps.add("stop")},{steps.add("version");6L},5L,
   {true},{fail("Permission already granted")},{steps.add("install $it")})
  assertTrue(found)
  assertEquals(listOf("stop","version","install 6"),steps)
 }
 @Test fun noNewVersionSkipsPermissionAndInstall()=runBlocking{
  val found=runPipeline({},{5L},5L,{fail();false},{fail()},{fail()})
  assertFalse(found)
 }
 @Test fun permissionThenResume()=runBlocking{
  var allowed=false
  var requested=0
  var installed=0
  suspend fun click()=runPipeline({},{6L},5L,{allowed},{requested++},{installed++})
  click()
  assertEquals(1,requested)
  assertEquals(0,installed)
  allowed=true
  click()
  assertEquals(1,requested)
  assertEquals(1,installed)
 }
 @Test fun networkFailurePreventsInstallation()=runBlocking{
  try{
   runPipeline({throw UpdateProblem("offline")},{fail();6L},5L,{true},{fail()},{fail()})
   fail()
  }catch(e:UpdateProblem){assertEquals("offline",e.message)}
 }
 @Test fun rangeRequiresSameFileAndExactOffset(){
  assertTrue(validRange(10,30,20,"A","A","bytes 10-29/30"))
  assertFalse(validRange(10,30,20,"A","B","bytes 10-29/30"))
  assertFalse(validRange(10,30,20,"A","A","bytes 11-29/30"))
  assertFalse(validRange(10,30,19,"A","A","bytes 10-29/30"))
  assertFalse(validRange(10,30,20,null,null,"bytes 10-29/30"))
 }
 @Test fun changedFileIsRejected(){
  val file=File.createTempFile("update","apk")
  try{
   val tag="\"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad\""
   file.writeText("abc")
   assertTrue(matchesDigest(file,tag))
   file.writeText("abd")
   assertFalse(matchesDigest(file,tag))
  }finally{file.delete()}
 }
 @Test fun blockedAndCancelledAreDifferent(){
  val blocked=installMessage(android.content.pm.PackageInstaller.STATUS_FAILURE_BLOCKED)
  val cancelled=installMessage(android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED)
  assertTrue(blocked.contains("заблокировал"))
  assertTrue(cancelled.contains("отменена"))
 }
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

class UpgradeTest {
 @Test fun directUpgradePaths()=runBlocking{
  for((before,after) in listOf(11L to 13L,11L to 14L,13L to 14L,14L to 15L,13L to 15L,14L to 16L,15L to 16L,16L to 17L,15L to 17L,17L to 18L,16L to 18L))for(on in listOf(false,true)){
   var vpn=on
   val steps=mutableListOf<String>()
   assertTrue(runPipeline({
    awaitDirect({vpn},{steps+="stop";vpn=false},{!vpn},{fail()})
   },{assertFalse(vpn);steps+="version";after},before,{true},{fail()},{
    assertEquals(after,it);steps+="install"
   }))
   assertEquals((if(on)listOf("stop") else emptyList<String>())+listOf("version","install"),steps)
  }
 }
}
