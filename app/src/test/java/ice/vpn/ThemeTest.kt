package ice.vpn

import android.graphics.*
import androidx.core.graphics.ColorUtils
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import java.io.File
import kotlinx.coroutines.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThemeTest {
 private val prefs get()=RuntimeEnvironment.getApplication().p
 @Before fun clearSpeed(){prefs.edit().remove(SPEED_KEY).commit()}
 private suspend fun android.content.SharedPreferences.measureSpeed(connected:()->Boolean,read:suspend (Boolean,Double)->Double):Boolean{
  val pair=try{speedPair(connected,read)}catch(e:CancellationException){throw e}catch(_:Exception){null} ?: return false
  saveSpeed(pair)
  return true
 }
 @Test fun obsoleteOptOutDoesNotSuppressPreflight()=runBlocking{
  prefs.edit().putBoolean("autoSample",false).commit()
  try{
   val r=measureWindow({true},{speedPair({true}){up,_->if(up)1.0 else 2.0}})
   prefs.saveSpeed(requireNotNull(r.pair))
   Assert.assertEquals(2.0,prefs.lastSpeed()!!.down,0.0)
  }finally{prefs.edit().remove("autoSample").commit()}
 }
 @Test fun removeExpiredAndLimitDiagnostics(){
  val now=RETENTION*2
  val rows=org.json.JSONArray()
  fun add(t:Long){rows.put(org.json.JSONArray().put(t))}
  add(now-RETENTION);add(now-RETENTION+1);add(now+120000)
  Assert.assertEquals(1,pending(rows,now).length())
  repeat(800){add(now)}
  Assert.assertEquals(512,pending(rows,now).length())
  Assert.assertEquals("IO",problem(java.io.IOException("sensitive information")))
 }
 @Test fun themesDoNotMutateRoutes(){
  val app=RuntimeEnvironment.getApplication()
  val original=prefs.all
  try{
   for(mode in 0..2){
    prefs.edit().putInt("mode",mode).putStringSet("apps",setOf("app",app.packageName)).apply()
    for(theme in 0..19){
     prefs.edit().putInt("theme",theme).apply()
     val routes=app.routes()
     Assert.assertEquals(mode,routes.mode)
     Assert.assertEquals(mode!=0,routes.split)
     Assert.assertFalse(app.packageName in routes.apps)
    }
   }
  }finally{
   prefs.edit().putInt("theme",original["theme"] as? Int?:2).putInt("mode",original["mode"] as? Int?:0)
    .remove("apps").apply()
  }
 }
 @Test fun savesOnlyCompleteSamples()=runBlocking{
  Assert.assertNull(prefs.lastSpeed())
  Assert.assertFalse(prefs.measureSpeed({true}){upload,_->if(upload)error("upload failed") else 35.0})
  Assert.assertNull(prefs.lastSpeed())
  Assert.assertTrue(prefs.measureSpeed({true}){upload,_->if(upload)10.0 else 35.0})
  val old=prefs.lastSpeed()!!
  Assert.assertEquals("↓ 35,0    ↑ 10,0 Мбит/с",old.summary())
  Assert.assertFalse(prefs.measureSpeed({true}){_,_->error("offline")})
  Assert.assertEquals(old,prefs.lastSpeed())
  Assert.assertTrue(prefs.measureSpeed({true}){upload,_->if(upload)45.0 else 223.0})
  Assert.assertEquals(223.0,prefs.lastSpeed()!!.down,0.0)
 }
 @Test fun invalidOrInterruptedCannotReplaceSaved()=runBlocking{
  Assert.assertTrue(prefs.measureSpeed({true}){_,_->55.0})
  val old=prefs.lastSpeed()
  for(v in listOf(0.0,-1.0,Double.NaN,Double.POSITIVE_INFINITY)){
   Assert.assertFalse(prefs.measureSpeed({true}){upload,_->if(upload)v else 52.3})
  }
  var up=true
  Assert.assertFalse(prefs.measureSpeed({up}){upload,_->if(upload)up=false;60.0})
  try{prefs.measureSpeed({true}){_,_->throw CancellationException()};Assert.fail()}catch(_:CancellationException){}
  Assert.assertEquals(old,prefs.lastSpeed())
 }
 @Test fun corruptStoredValueIsInvisible(){
  prefs.edit().putString(SPEED_KEY,"no value").commit()
  Assert.assertNull(prefs.lastSpeed())
 }
 @Test fun allSwitchesAreReachable(){
  Assert.assertEquals(themes.size,layouts.size)
  for((n,l) in layouts.withIndex()){
   val key=themes[n]
   val box=RectF(l.sx-l.sw/2f,l.sy-l.sh/2f,l.sx+l.sw/2f,l.sy+l.sh/2f)
   Assert.assertTrue(key,box.top>=380f && box.bottom<=740f && box.left>=0 && box.right<=390)
   val half=if(n==16||n==18)24f else 29f
   val apps=RectF(0f,l.apps-half,if(n==2||n==17)390f*.59f else 390f,l.apps+half)
   val speed=RectF(0f,l.speed-44f,390f,l.speed+101f)
   Assert.assertFalse(key,RectF.intersects(box,apps) || RectF.intersects(box,speed))
   if(n in listOf(0,1,4,8,10,12,13,14,15)){
    Assert.assertTrue(key,box.contains(195f,l.sy.toFloat()))
    Assert.assertTrue(key,l.sh>=54 && l.sy in 450..590)
   }
  }
 }
 @Test fun screens(){
  val art=Art(RuntimeEnvironment.getApplication())
  val errors=mutableSetOf<String>()
  val sheet=Bitmap.createBitmap(1100,1716,Bitmap.Config.ARGB_8888)
  val gallery=Canvas(sheet)
  val changed=listOf(0,1,4,8,10,12,13,14,15)
  val reach=Bitmap.createBitmap(1170,2280,Bitmap.Config.ARGB_8888)
  val examples=Canvas(reach)
  val dir=File("build/preview").apply{mkdirs()}
  val sample=Info(state=Phase.ON,down=24.8,out=3.2,ms=38)
  val saved=SpeedResult(186.0,47.0,1L)
  for(n in themes.indices){
   val renderer=Painter(art,n)
   val bg=renderer.base()
   val image=Bitmap.createBitmap(780,1520,Bitmap.Config.ARGB_8888)
   val canvas=Canvas(image).apply{scale(2f,2f)}
   var minimum=21.0
   val l=layouts[n]
   val box=RectF(l.sx-l.sw/2f,l.sy-l.sh/2f,l.sx+l.sw/2f,l.sy+l.sh/2f)
   var summaries=0
   val other=mutableListOf<RectF>()
   var summary:RectF?=null
   renderer.onText={text,rect,color->
    if(text==saved.summary()){
     summaries++
     summary=rect
     Assert.assertTrue(rect.height()<=14f && rect.top>550f)
    }else other.add(rect)
    Assert.assertFalse(text.contains("Тест") || text.contains("Измеряем"))
    if(rect.left<0||rect.right>390||rect.top<0||rect.bottom>760||RectF.intersects(rect,box))errors+="Theme ${n+1}: $text placement $rect"
    for(y in (2*rect.top).toInt() until (2*rect.bottom).toInt() step 5)
     for(x in (2*rect.left).toInt() until (2*rect.right).toInt() step 5){
      val ratio=ColorUtils.calculateContrast(color,ColorUtils.compositeColors(bg.getPixel(x,y),if(light(n))0xffe6f9ff.toInt() else 0xff060b13.toInt()))
      minimum=minOf(minimum,ratio)
      if(ratio<4.5)errors+="Theme ${n+1}: low contrast $text"
     }
   }
   renderer.draw(canvas,sample,"00:12:34",0,1f)
   Assert.assertEquals(0,summaries)
   for(phase in Phase.entries){
    other.clear()
    renderer.draw(canvas,sample.copy(state=phase,down=1045.1),"100:15:03",phase.ordinal%3,if(phase==Phase.ON)1f else 0f,saved)
    Assert.assertTrue("Overlapping result in theme $n",other.none{RectF.intersects(summary!!,it)})
   }
   Assert.assertEquals(Phase.entries.size,summaries)
   renderer.draw(canvas,sample,"00:12:34",0,1f,saved)
   // Export the same dashboard used in the app, with deterministic sample data.
   val preview=File(dir,"themes").apply{mkdirs()}
   File(preview,(n+1).toString().padStart(2,'0')+".webp").outputStream().use{
    Assert.assertTrue(image.compress(Bitmap.CompressFormat.WEBP_LOSSY,88,it))
   }
   val x=n%5*220;val y=n/5*429
   gallery.drawBitmap(image,null,Rect(x,y,x+220,y+429),Paint(Paint.FILTER_BITMAP_FLAG))
   val k=changed.indexOf(n)
   if(k>=0){
    val left=k%3*390;val top=k/3*760
    examples.drawBitmap(image,null,Rect(left,top,left+390,top+760),Paint(Paint.FILTER_BITMAP_FLAG))
   }
   println("THEME ${n+1} minimum $minimum")
   image.recycle()
   bg.recycle()
  }
  File(dir,"reach.jpg").outputStream().use{reach.compress(Bitmap.CompressFormat.JPEG,93,it)}
  File(dir,"review.jpg").outputStream().use{sheet.compress(Bitmap.CompressFormat.JPEG,86,it)}
  Assert.assertTrue(errors.joinToString("\n"),errors.isEmpty())
 }
}
