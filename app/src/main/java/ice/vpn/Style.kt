package ice.vpn

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import kotlin.math.*
import kotlin.random.Random

val themes=listOf("Синяя волна","Плазма","Лёд","Горизонт","Сияние","Импульс","Титан","Гонка","Спектр","Реактор",
 "Фудзи","Ежевика","Автоспорт","Графит","Напряжение","Затмение","Ледник","Океан","Дюны","Орбита")
private val colors=listOf(
 "041435 0753BD 3FAAFF","030416 14032E 2847FF","EBFCFF A5EDFA 008D88","0037D6 000929 009FDE","011720 00413F 00A683",
 "070707 161616 F8AE14","FFFFFF A0A8B5 1468FF","060606 57050B F52833","000000 100723 7C31EF","EEEEEE FFF8ED FD6C0C",
 "FFFCF5 FFFFFF D41216","361132 1D031D D5609A","FFFFFF E4EDFF 123CB9","1F242A 090B0E 677787","6800E6 34007C E7E600",
 "0B0604 000000 EF8422","DEF4FF A5CCE2 104773","02131C 031D26 00B8CF","501309 150307 FF9259","010310 020414 1588E9"
).map{row->row.split(" ").map{Color(0xff000000 or it.toLong(16))}}
fun accent(n:Int)=colors[n][2]
fun light(n:Int)=n in setOf(2,6,9,10,12,16)
fun ink(n:Int)=if(light(n))Color(0xff061d39) else Color.White
@Composable fun Backdrop(n:Int,modifier:Modifier){
 Canvas(modifier){
  val w=size.width;val h=size.height;val a=accent(n)
  val rand=Random(n)
  fun p(x:Float,y:Float)=Offset(x*w,y*h)
  fun line(c:Color,x:Float,y:Float,u:Float,v:Float,b:Float)=drawLine(c,p(x,y),p(u,v),b*w)
  fun ribbon(x:Float,y:Float,k:Float,j:Float,u:Float,v:Float,e:Float,f:Float,c:Color,b:Float){
   val path=Path().apply{moveTo(x*w,y*h);cubicTo(k*w,j*h,u*w,v*h,e*w,f*h)}
   drawPath(path,Brush.linearGradient(listOf(c.copy(alpha=.04f),c,c.copy(alpha=.1f),c)),style=Stroke(b*w))
  }
  drawRect(Brush.verticalGradient(colors[n].take(2)))
  when(n){
   2->{
    drawRect(Brush.radialGradient(listOf(Color.White.copy(.91f),Color.Transparent),p(.07f,.31f),w*1.05f))
    for(i in 0..5){
     val d=i*.042f
     val glass=Path().apply{
      moveTo((.65f+d)*w,0f)
      cubicTo(1.47f*w,h*.41f,(.53f+d)*w,h*.45f,(.47f+d)*w,h*1.1f)
      lineTo(w*1.4f,h*1.1f);lineTo(w*1.4f,0f);close()
     }
     drawPath(glass,Brush.linearGradient(listOf(Color(0x7797dcea),Color(0xafffffff),Color(0x7443bdcf),Color(0x95ffffff),Color(0x4981e9ff)),p(.6f,.2f),p(1.1f,.42f)))
     drawPath(glass,Color.White.copy(.84f),style=Stroke(w*.003f))
    }
    ribbon(.53f,1f,.65f,.4f,1.52f,.52f,.69f,-.2f,Color.White,.011f)
    ribbon(.61f,1f,.63f,.51f,1.36f,.56f,.76f,-.2f,Color(0xffefd88a),.002f)
   }
   0,1,3,4,17->{
    for(i in 1..36){
     val b=.003f+i*.006f
     val c=(if(i==1)Color.White else a).copy(if(i==1).85f else .052f)
     when(n){
      0->ribbon(-.1f,.7f,.45f,.77f,.52f,.46f,1.15f,.46f,c,b)
      1->{ribbon(.5f,-.1f,-.45f,.26f,.45f,.29f,-.1f,.74f,c,b);ribbon(1f,0f,.65f,.45f,1.52f,.78f,.15f,1.07f,Color(0x139348ff),b)}
      3->ribbon(-.2f,.64f,.15f,.45f,.85f,.45f,1.2f,.64f,c,b)
      4->ribbon(-.1f,.33f,.2f,.06f,.49f,.31f,1.2f,.01f,c,b)
      else->ribbon(-.15f,.63f,.65f,.61f,.41f,.13f+i*.004f,1.13f,.46f,c,b)
     }
    }
   }
   5,8,9->for(i in 0..40){
    val x=i/40f
    if(n==5){line(Color(0x22ffffff),x,0f,x,1f,.001f);line(Color(0x22ffffff),0f,x,1f,x,.001f)}
    val y=rand.nextFloat()*.09f
    if(n==8)repeat((y*110).toInt()){drawCircle(a,w*.007f,p(x,.64f-.01f*it))}
    else line(a,x,.62f,x,.62f-y,if(n==5).003f else .009f)
   }
   6->for(i in 0..800)line(Color.White.copy(rand.nextFloat()*.28f),0f,i/800f,1f,i/800f,.002f)
   7,12->{line(a,-.2f,.9f,1.2f,.28f,.22f);line(ink(n),-.2f,.96f,1.2f,.34f,.018f)}
   10->{drawCircle(a,w*.071f,p(.73f,.13f));ribbon(0f,.55f,.75f,.49f,.6f,.31f,1f,.5f,a,.004f)}
   11->line(Color(0xffa24570),-.3f,1f,1.4f,.63f,.51f)
   13->repeat(26){val d=it*.014f;ribbon(-.1f,.52f+d,.38f,.22f+d,.4f,.63f+d,1.2f,.17f+d,Color(0x2dffffff),.002f)}
   14->{line(Color(0x55350875),0f,.72f,1f,.25f,.2f);line(Color(0x55350875),.36f,.25f,1f,.25f,.12f)}
   15,19->{
    if(n==19)repeat(160){drawCircle(Color.White.copy(rand.nextFloat()),w*.002f,p(rand.nextFloat(),rand.nextFloat()))}
    val o=if(n==15)p(-1.22f,.47f) else p(.58f,1.63f)
    drawCircle(Brush.radialGradient(0f to Color.Black,.867f to Color(0xff071020),.888f to a,.89f to Color.White,.895f to a,1f to Color.Transparent,center=o,radius=w*1.67f),w*1.67f,o)
   }
   16,18->{
    if(n==18)drawCircle(Color(0xffffad55),w*.14f,p(.65f,.39f))
    repeat(5){i->
     val path=Path().apply{moveTo(0f,h)
      for(j in 0..60){val x=j/60f;lineTo(x*w,h*(.42f+i*.068f+sin(x*7+i)*.073f+if(n==16)rand.nextFloat()*.04f else 0f))}
      lineTo(w,h);close()}
     drawPath(path,(if(n==16)Color(0xff79b8df) else Color(0xff270807)).copy(.28f+.14f*i))
    }
   }
  }
 }
}
