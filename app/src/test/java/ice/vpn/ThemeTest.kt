package ice.vpn

import android.graphics.*
import androidx.core.graphics.ColorUtils
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThemeTest {
 @Test fun screens(){
  val art=Art(RuntimeEnvironment.getApplication())
  val errors=mutableSetOf<String>()
  val sheet=Bitmap.createBitmap(1100,1716,Bitmap.Config.ARGB_8888)
  val gallery=Canvas(sheet)
  val dir=File("build/preview").apply{mkdirs()}
  val sample=Info(state=Phase.ON,down=24.8,out=3.2,ms=38,test="↓ 186,0   ↑ 47,0 Мбит/с")
  for(n in themes.indices){
   val renderer=Painter(art,n)
   val bg=renderer.base()
   val image=Bitmap.createBitmap(780,1520,Bitmap.Config.ARGB_8888)
   val canvas=Canvas(image).apply{scale(2f,2f)}
   var minimum=21.0
   val l=layouts[n]
   val box=RectF(l.sx-l.sw/2f,l.sy-l.sh/2f,l.sx+l.sw/2f,l.sy+l.sh/2f)
   renderer.onText={text,rect,color->
    if(rect.left<0||rect.right>390||rect.top<0||rect.bottom>760||RectF.intersects(rect,box))errors+="Theme ${n+1}: $text placement $rect"
    for(y in (2*rect.top).toInt() until (2*rect.bottom).toInt() step 5)
     for(x in (2*rect.left).toInt() until (2*rect.right).toInt() step 5){
      val ratio=ColorUtils.calculateContrast(color,ColorUtils.compositeColors(bg.getPixel(x,y),if(light(n))0xffe6f9ff.toInt() else 0xff060b13.toInt()))
      minimum=minOf(minimum,ratio)
      if(ratio<4.5)errors+="Theme ${n+1}: low contrast $text"
     }
   }
   for(phase in Phase.entries){
    renderer.draw(canvas,sample.copy(state=phase,down=1045.1),"100:15:03",phase.ordinal%3,if(phase==Phase.ON)1f else 0f)
   }
   renderer.draw(canvas,sample,"00:12:34",0,1f)
   val x=n%5*220;val y=n/5*429
   gallery.drawBitmap(image,null,Rect(x,y,x+220,y+429),Paint(Paint.FILTER_BITMAP_FLAG))
   println("THEME ${n+1} minimum $minimum")
   image.recycle()
   bg.recycle()
  }
  File(dir,"review.jpg").outputStream().use{sheet.compress(Bitmap.CompressFormat.JPEG,86,it)}
  Assert.assertTrue(errors.joinToString("\n"),errors.isEmpty())
 }
}
