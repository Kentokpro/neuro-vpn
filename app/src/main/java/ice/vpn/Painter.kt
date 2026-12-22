package ice.vpn

import android.content.Context
import android.graphics.*
import androidx.core.graphics.ColorUtils
import kotlin.math.*
import kotlin.random.Random

// Centres in a 390 x 760 safe area. The switch and the routing link share
// one row only in Ice and Ocean. Positions also drive accessibility hit areas.
data class Layout(val x:Int,val align:Int,val status:Int,val time:Int,
 val speed:Int,val test:Int,val sx:Int,val sy:Int,val sw:Int,val sh:Int,val apps:Int=710)
val layouts=listOf(
 Layout(25,-1,96,238,325,627,160,169,266,64),
 Layout(195,0,124,261,356,522,195,193,142,54,625),
 Layout(26,-1,90,166,260,500,304,688,112,54,688),
 Layout(195,0,91,155,248,555,195,433,206,66,672),
 Layout(195,0,216,345,427,581,195,276,258,64,682),
 Layout(29,-1,255,305,121,582,195,464,268,75),
 Layout(28,-1,261,310,122,577,195,441,280,86),
 Layout(26,-1,273,319,126,574,195,450,303,79),
 Layout(24,-1,287,333,161,582,259,59,160,66),
 Layout(25,-1,253,305,120,586,193,465,270,77),
 Layout(30,-1,227,280,389,588,318,227,90,45),
 Layout(38,-1,95,160,260,587,195,424,242,80),
 Layout(222,0,413,462,137,573,220,311,233,74),
 Layout(195,0,94,152,428,584,195,292,210,61),
 Layout(195,0,93,154,437,581,195,303,157,58),
 Layout(240,0,151,216,455,592,250,302,157,55),
 Layout(195,0,464,513,103,238,195,595,176,64,683),
 Layout(195,0,83,139,407,550,317,687,98,51,687),
 Layout(195,0,340,385,567,85,195,454,174,60),
 Layout(195,0,223,272,362,496,195,601,234,65,694)
)
private fun hex(s:String)=Color.parseColor("#"+s)
private val hues="81C9FF 123DFF 008D87 00ACFF 32D79D FFAC22 0074FF FF2430 833EFF FA7100 D71119 FDBDD2 000000 ADADAE FFE900 FFA53C 00346A 00E6DC FF925A 229BFF".split(' ').map(::hex)
fun light(n:Int)=n in setOf(2,6,9,10,12,16)
private fun tint(c:Int,alpha:Int)=ColorUtils.setAlphaComponent(c,alpha)
private fun mix(a:Int,b:Int,t:Float)=ColorUtils.blendARGB(a,b,t)
private val linear=FloatArray(256){i->
 val s=i/255.0
 (if(s<=.04045)s/12.92 else ((s+.055)/1.055).pow(2.4)).toFloat()
}
private val white=Color.WHITE
private val black=Color.BLACK
private val pale=hex("F0FCFF")
private val navy=hex("031633")
private fun round(l:Float,t:Float,r:Float,b:Float)=RectF(l,t,r,b)
class Art(ctx:Context){
 val font=ctx.resources.getFont(R.font.russo)
 private val ice by lazy { BitmapFactory.decodeResource(ctx.resources,R.drawable.ice_strip)!! }
 private val nature by lazy { BitmapFactory.decodeResource(ctx.resources,R.drawable.nature_strip)!! }
 fun photo(n:Int):Bitmap?=when(n){in 0..4->ice;in 15..19->nature;else->null}
}

class Painter(private val art:Art,val n:Int){
 val l=layouts[n]
 val fg=when(n){2,16->navy;11->hex("FFD4E5");13->hex("F4F6FA");else->if(light(n))black else white}
 private val a=hues[n]
 private val pen=Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
 private lateinit var c:Canvas
 private fun solid(col:Int):Paint=pen.apply{shader=null;color=col;style=Paint.Style.FILL}
 private fun grad(t:Float,b:Float,vararg cols:Int)=solid(white).apply{
  shader=LinearGradient(0f,t,0f,b,cols,null,Shader.TileMode.CLAMP)
 }
 private fun rect(box:RectF,r:Float,p:Paint){c.drawRoundRect(box,r,r,p)}
 private fun border(box:RectF,r:Float,color:Int,w:Float=1f){
  rect(box,r,solid(color).apply{style=Paint.Style.STROKE;strokeWidth=w})
 }
 private fun line(x:Float,y:Float,u:Float,v:Float,color:Int,w:Float=1f){
  c.drawLine(x,y,u,v,solid(color).apply{strokeWidth=w})
 }
 private fun poly(color:Int,vararg xy:Float){
  val p=Path();p.moveTo(xy[0],xy[1]);for(i in 2 until xy.size step 2)p.lineTo(xy[i],xy[i+1])
  p.close();c.drawPath(p,solid(color))
 }
 fun background(canvas:Canvas){
  c=canvas
  val photo=art.photo(n)
  if(photo!=null){
   val i=n%5
   val src=Rect(photo.width*i/5+5,1,photo.width*(i+1)/5-5,photo.height-1)
   c.drawBitmap(photo,src,round(0f,0f,390f,760f),solid(white))
  }else c.drawColor(when(n){6->hex("C8C9CC");9->hex("F6F6F6");10->hex("FFFCF5")
   11->hex("32102C");12->white;13->hex("16191D");14->hex("5904DC");else->hex("08090A")})
  val random=Random(n)
  when(n){
   2,17->{
    val box=round(11f,641f,379f,737f)
    val wash=if(n==2)pale else hex("091B23")
    rect(box,24f,grad(641f,737f,tint(wash,205),tint(wash,147),tint(wash,212)))
    border(box,24f,tint(white,160),1.6f)
    if(n==17)line(249f,662f,249f,712f,tint(white,96))
   }
   5->{
    for(i in 1..40){
     line(0f,20f*i,390f,20f*i,0x1affffff)
     line(20f*i,0f,20f*i,760f,0x1affffff)
    }
    val wave=Path().apply{moveTo(0f,375f)
     for((i,y) in listOf(0,0,-6,8,-12,1,2,7,-24,24,1,0,4,-43,12,0,0,-6,0,2,0,-11,11,-4,0).withIndex())lineTo(16.4f*i,375f+y)}
    for(w in 12 downTo 2 step 2)c.drawPath(wave,solid(tint(a,if(w==2)255 else 19)).apply{style=Paint.Style.STROKE;strokeWidth=w.toFloat()})
   }
   6->{
    c.drawRect(0f,0f,390f,760f,grad(0f,760f,hex("F1F1F3"),hex("ADAFB1"),hex("E7E7E8")))
    for(i in 0..1250)line(0f,i*.61f,390f,i*.61f,tint(if(i%2==0)black else white,random.nextInt(34)),.7f)
    val box=round(16f,52f,374f,229f)
    rect(box,16f,grad(52f,229f,hex("CCCCCD"),white,hex("C9C9CB")));border(box,16f,0x77000000,2f)
    for(x in listOf(30f,360f))for(y in listOf(67f,213f)){
     c.drawCircle(x,y,5f,solid(0xff737478.toInt()));line(x-3,y+1,x+3,y-1,black)
    }
   }
   7->{
    poly(hex("910411"),0f,320f,390f,85f,390f,225f,0f,460f)
    line(0f,320f,390f,85f,hex("E31019"),2f)
    line(0f,464f,390f,229f,black,7f)
   }
   8->for(i in 0..32){
    val count=2+random.nextInt(6)
    for(j in 0..count)c.drawCircle(3f+12*i,475f-j*12,4.6f,solid(mix(hex("5921A1"),hex("C8A1FF"),j/8f)))
   }
   9->{
    poly(a,0f,0f,94f,0f,39f,51f,0f,51f)
    poly(a,390f,760f,306f,760f,390f,680f)
    for(i in 0..19)line(25f+18*i,394f,25f+18*i,383f-i*1.6f,a,5f)
   }
   10->{
    c.drawCircle(93f,83f,30f,solid(a))
    for(i in 0..4)c.drawPath(Path().apply{moveTo(0f,194f);cubicTo(137f,176f,175f,165f,232f+i*6,117f)
     lineTo(285f,119f);cubicTo(318f,154f+i*3,348f,156f,397f,180f)},solid(a).apply{style=Paint.Style.STROKE;strokeWidth=.74f})
    line(22f,516f,368f,516f,a,2f)
   }
   11->{
    c.drawRect(0f,0f,390f,760f,grad(0f,760f,hex("4B163D"),hex("1D061F")))
    poly(a,0f,551f,390f,458f,390f,760f,0f,760f)
   }
   12->{
    for(i in 0..2)line(-15f,135f+i*140,84f,i*140-120f,if(i==1)black else hex("004DFF"),37f)
    c.save();c.skew(-.19f,0f);border(round(151f,523f,470f,624f),0f,black,3f);c.restore()
   }
   13->{
    c.drawRect(0f,0f,390f,760f,grad(0f,760f,hex("25292E"),hex("040507")))
    repeat(23){i->val d=12f*i
     c.drawPath(Path().apply{moveTo(-20f,240f+d);cubicTo(153f,242f+d,36f,152f+d,210f,170f+d)
      cubicTo(313f,192f+d,255f,59f+d,405f,107f+d)},solid(0x24FFFFFF).apply{style=Paint.Style.STROKE;strokeWidth=1f})}
   }
   14->{
    val v=hex("43049B")
    poly(v,-60f,396f,260f,213f,166f,218f,235f,171f,420f,149f,330f,331f,305f,257f,-35f,461f)
   }
   16->{
    val box=round(10f,420f,380f,727f)
    rect(box,30f,grad(420f,727f,tint(pale,215),tint(hex("D9EFFF"),234),tint(pale,241)))
    border(box,30f,white,1.4f);line(42f,646f,348f,646f,0x55031a37)
   }
  }
  if(n in 5..9)line(27f,651f,363f,651f,tint(fg,150))
 }

 private fun toggle(position:Float,state:Phase){
  c.save()
  c.translate(l.sx.toFloat(),l.sy.toFloat())
  val w=l.sw/2f;val h=l.sh/2f
  val box=round(-w,-h,w,h)
  val mech=n in 5..7||n==9
  val r=if(mech)14f else h
  val active=if(state==Phase.LOST)hex("FF9000") else a
  val track=mix(hex("657283"),active,position)
  val recessed=n in listOf(5,6,7,9,13)
  val glow=n in listOf(3,8,15,19)
  if(recessed||glow){
   for(i in 16 downTo 1){
    val b=RectF(box).apply{inset(-i.toFloat(),-i.toFloat())}
    rect(b,r+i,solid(tint(if(glow)track else black,if(glow)6 else 12)))
   }
  }
  when(n){
   7->{
    poly(track,-w,0f,-w+23,-h,w-25,-h,w,0f,w-24,h,-w+22,h)
    poly(hex("39070C"),-w+6,0f,-w+28,-h+6,w-29,-h+6,w-6,0f,w-27,h-6,-w+26,h-6)
   }
   11,12,15,19->{
    rect(box,r,solid(tint(track,if(n==12)0 else 30)))
    border(box,r,if(n==11)fg else track,if(n==12)7f else 2f)
   }
   0,4,5,6,9,13->{
    val center=when(n){5,6->hex("303136");13->hex("686D72");else->track}
    rect(box,r,grad(-h,h,mix(center,black,.47f),center,mix(center,white,.28f)))
    border(box,r,tint(if(n==5||n==6)black else white,163),2f)
   }
   else->rect(box,r,if(glow)grad(-h,h,mix(track,white,.33f),track,mix(track,white,.25f)) else solid(track))
  }
  val tw=when(n){11,14,15,16,18->h-6;12->w*.35f;else->w*.38f}
  val gap=if(n==12)11f else 6f
  val dx=(w-tw-gap)*(2*position-1)
  c.translate(dx,0f)
  val knob=round(-tw,-h+gap,tw,h-gap)
  val knobColor=when(n){4->hex("A9FFE3");5,13->hex("DBDDE0");6,7,19->track;8,12->hex("121213");9->hex("FFF8F3");15->hex("FFF0BE");else->white}
  if(n==7){
   poly(track,-tw,-h+7,tw-17,-h+7,tw,0f,tw-18,h-7,-tw,h-7,-tw-13,0f)
  }else{
   rect(knob,if(mech)9f else h,grad(-h,h,mix(knobColor,white,.28f),knobColor,mix(knobColor,black,if(mech).24f else .06f)))
   border(knob,if(mech)9f else h,if(n==5)track else tint(white,77),if(n==5)3f else 1f)
  }
  if(n==4||n==19)for(i in -1..1)line(i*9f-3,11f,i*9f+3,-11f,tint(black,100),4f)
  if(n==9)for(i in -6..6)line(i*6f,19f,i*6f,-19f,tint(black,65),2f)
  c.restore()
 }
 private var base:Bitmap?=null
 // Cache the artwork, preserving its texture while keeping text regions readable.
 fun base():Bitmap {
  base?.let{return it}
  val bg=Bitmap.createBitmap(780,1520,Bitmap.Config.ARGB_8888)
  background(Canvas(bg).apply{scale(2f,2f)})
  val pixels=IntArray(780*1520)
  bg.getPixels(pixels,0,780,0,0,780,1520)
  val regions=listOf(
   intArrayOf(l.status,23,if(n==10)241 else 390),
   intArrayOf(l.time,17,390),intArrayOf(l.speed,47,390),intArrayOf(l.speed+58,18,390),
   intArrayOf(l.speed+91,15,390),intArrayOf(l.test,38,390),
   intArrayOf(l.apps,16,if(n==2||n==17)233 else 390))
  for((cy,r,right) in regions){
   val darkText=light(n)||n==11&&cy>=l.test
   for(y in max(0,(cy-r-17)*2)..min(1519,(cy+r+17)*2)){
    val fade=1f-((abs(y*.5f-cy)-r)/17f).coerceIn(0f,1f)
    for(x in 0 until right*2){
     val i=y*780+x
     val p=pixels[i]
     val lum=.2126f*linear[Color.red(p)]+.7152f*linear[Color.green(p)]+.0722f*linear[Color.blue(p)]
     if(darkText && lum<.27f){
      val factor=(.297f-lum)/(.50f-lum)
      pixels[i]=mix(p,white,factor*fade) or Color.BLACK
     }
     if(!darkText && lum>.139f){
      val factor=1f-sqrt(.13f/lum)
      pixels[i]=mix(p,black,factor*fade) or Color.BLACK
     }
    }
   }
  }
  bg.setPixels(pixels,0,780,0,0,780,1520)
  base=bg
  return bg
 }
 var onText:((String,RectF,Int)->Unit)?=null
 private val letters=Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply{
  typeface=art.font;textSkewX=-.23f;isFakeBoldText=true
 }
 private fun label(s:String,y:Int,size:Int,width:Int=338,x:Int=l.x,align:Int=l.align,color:Int=fg){
  val p=letters
  p.textSize=size.toFloat()
  p.textScaleX=if(size>50)1.25f else 1.10f
  p.color=color
  val available=min(width,when(align){-1->372-x;1->x-18;else->2*min(x-14,376-x)})
  val measured=p.measureText(s)
  if(measured>available)p.textSize*=available/measured
  val w=p.measureText(s)
  val start=when(align){-1->x.toFloat();1->x-w;else->x-w/2f}
  val baseline=y-(p.ascent()+p.descent())*.5f
  onText?.invoke(s,round(start,y-p.textSize*.48f,start+w,y+p.textSize*.48f),color)
  c.drawText(s,start,baseline,p)
 }
 fun draw(canvas:Canvas,info:Info,clock:String,mode:Int,position:Float){
  val bg=base()
  c=canvas
  c.drawBitmap(bg,null,round(0f,0f,390f,760f),solid(white))
  val online=info.state==Phase.ON
  val wide=n==2||n==17
  val lower=if(n==11)hex("330920") else fg
  val warning=info.state==Phase.LOST
  val busy=info.state==Phase.START||info.state==Phase.STOP
  if(busy)c.saveLayerAlpha(0f,0f,390f,760f,145)
  toggle(position,info.state)
  if(busy)c.restore()
  label(info.state.label,l.status,if(n==10)23 else 29,if(n==10)199 else 330)
  label(if(warning)"Интернет заблокирован" else clock,l.time,if(warning)18 else 24)
  label(if(online)info.down.f() else "—",l.speed,if(n==12)72 else 85,if(n==12)251 else 328)
  label("Мбит/с",l.speed+58,25)
  if(online)label("↑ "+info.out.f()+"   ·   "+info.ms+" мс",l.speed+91,16)
  label("Тест при запуске",l.test-16,17,color=lower)
  label(if(online)info.test else "—",l.test+15,24,if(n==12)262 else 330,color=lower)
  if(wide)label(modes[mode],l.apps,17,202,25,-1)
  else label(modes[mode],l.apps,19,color=lower)
 }
}
