package ice.vpn

import org.junit.Assert.*
import org.junit.Test

class NetworksTest{
 @Test fun wifiToMobile(){
  val l=Links<Int>()
  assertEquals(LinkView(),l.view())
  l.choose(1)
  l.update(1,Bearer(WIFI,2,-55))
  l.update(2,Bearer(MOBILE,1))
  assertEquals(LinkView(2,1,0,WIFI,4,1),l.view())
  l.clearFlags()
  l.update(2,Bearer(MOBILE,2))
  l.choose(2)
  l.drop(1)
  l.unchoose(1)
  assertEquals(LinkView(0,2,0,MOBILE,0,1),l.view())
  assertEquals(8+256+32,l.flags)
  l.drop(2)
  assertEquals(LinkView(observed=1),l.view())
 }
 @Test fun noRawSignal(){
  val l=Links<Int>()
  for((r,level) in listOf(-55 to 4,-62 to 3,-77 to 2,-82 to 1,0 to 0,Int.MIN_VALUE to 0)){
   l.update(1,Bearer(WIFI,2,r))
   assertEquals(level,l.view().level)
  }
  l.update(2,Bearer(MOBILE,2,-65))
  l.clearFlags()
  l.update(2,Bearer(MOBILE,2,-90))
  assertEquals(16,l.flags)
  assertEquals(0,l.view().level)
 }
 @Test fun distinguishValidationAndSuspension(){
  assertEquals(1,linkState(false,false,false,false))
  assertEquals(2,linkState(true,false,false,false))
  assertEquals(3,linkState(false,false,true,false))
  assertEquals(4,linkState(true,true,false,false))
  assertEquals(5,linkState(true,true,true,true))
 }
 @Test fun multipleCarriersAndRestrictions(){
  val l=Links<Int>()
  l.update(1,Bearer(MOBILE,2))
  l.update(2,Bearer(MOBILE,4))
  assertEquals(2,l.view().cell)
  l.choose(2)
  assertEquals(4,l.view().cell)
  l.restrict(2,true)
  assertEquals(5,l.view().cell)
  l.drop(2)
  l.update(2,Bearer(WIFI,2))
  assertEquals(2,l.view().wifi)
  assertEquals(2,l.view().cell)
  l.clearFlags()
  l.update(2,Bearer(WIFI,2))
  assertEquals(0,l.flags)
 }
 @Test fun distinguishSleepFromNetworkWait(){
  val t=ProbeTimes(Tick(0,0),Tick(5000,1500),Tick(9000,3200))
  assertEquals(listOf(4000,2300,5000,3500),t.values())
  assertEquals(listOf(0,0,86400000,86400000),
   ProbeTimes(Tick(0,0),Tick(100000000,0),Tick(9999,5)).values())
 }
 @Test fun wireContract(){
  val m=NetRow(LinkView(2,3,1,2,4,1),1023,15,null,2,999,4)
  assertEquals(listOf(2,3,1,2,4,1,1023,15,0,0,0,0,2,255,4),m.fields())
 }
}

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk=[35])
class NetworkJournalTest{
 @Test fun queuedUpdatesCannotCrowdOutFailure(){
  val rows=org.json.JSONArray()
  fun add(t:Int,name:String){rows.put(org.json.JSONArray().put(t).put(name))}
  add(1,"NET_FAIL")
  for(t in 2..400)add(t,"NET_EDGE")
  val out=pending(rows,401)
  assertEquals(129,out.length())
  assertEquals("NET_FAIL",out.getJSONArray(0).getString(1))
  assertEquals(273,out.getJSONArray(1).getInt(0))
  assertEquals(400,out.getJSONArray(128).getInt(0))
 }
 @Test fun callbacksBelongToSession(){
  val app=org.robolectric.RuntimeEnvironment.getApplication()
  val cm=app.getSystemService(android.net.ConnectivityManager::class.java)
  val shadow=org.robolectric.Shadows.shadowOf(cm)
  val looper=org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
  val before=shadow.networkCallbacks.toSet()
  repeat(4){
   val journal=NetworkJournal(app,cm)
   journal.start()
   if(it%2==0){
    looper.idle()
    assertEquals(2,(shadow.networkCallbacks-before).size)
   }
   journal.close()
   looper.idle()
   assertEquals(before,shadow.networkCallbacks.toSet())
  }
 }
}
