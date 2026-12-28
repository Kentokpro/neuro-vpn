package ice.vpn

import org.junit.Assert.*
import org.junit.Test
import java.net.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*

class NavigationTest {
 @Test fun applicationListReturnsHome(){
  assertEquals(0,backPage(3))
  assertEquals(0,backPage(1))
  assertEquals(1,backPage(2))
  assertEquals(0,backPage(0))
  assertEquals(-1,backPage(-1))
 }
}

class HealthTest {
 private val loop=InetAddress.getLoopbackAddress()
 private fun now()=TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
 private fun DatagramSocket.readRequest():DatagramPacket{
  soTimeout=2500
  val p=DatagramPacket(ByteArray(64),64)
  receive(p)
  assertEquals(20,p.length)
  assertEquals("NVQ1",String(p.data,0,4))
  return p
 }
 private fun DatagramSocket.answer(p:DatagramPacket,data:ByteArray){
  send(DatagramPacket(data,data.size,p.socketAddress))
 }
 private fun response(p:DatagramPacket)="NVA1".toByteArray()+p.data.copyOfRange(4,20)
 @Test fun exactNonceAndNetworkBinding()=runBlocking{
  DatagramSocket(0,loop).use{s->
   var bound=false
   val result=async(Dispatchers.IO){
    checkDatagram(s.localSocketAddress as InetSocketAddress,{assertFalse(it.isConnected);bound=true},::now)
   }
   val p=s.readRequest()
   s.answer(p,response(p))
   assertTrue(result.await())
   assertTrue(bound)
  }
 }
 @Test fun noSendAfterBindError(){
  DatagramSocket(0,loop).use{s->
   assertThrows(SocketException::class.java){
    checkDatagram(s.localSocketAddress as InetSocketAddress,{throw SocketException()},::now)
   }
   s.soTimeout=80
   assertThrows(SocketTimeoutException::class.java){s.receive(DatagramPacket(ByteArray(64),64))}
  }
 }
 @Test fun malformedReplayAndWrongSourceNeverConfirm()=runBlocking{
  DatagramSocket(0,loop).use{s->
   val result=async(Dispatchers.IO){
    try{checkDatagram(s.localSocketAddress as InetSocketAddress,{},::now,700)}
    catch(_:SocketTimeoutException){false}
   }
   val p=s.readRequest()
   val good=response(p)
   s.answer(p,p.data.copyOf(20))
   s.answer(p,good.copyOf(19))
   s.answer(p,good+byteArrayOf(1))
   s.answer(p,good.clone().also{it[9]=(it[9]+1).toByte()})
   DatagramSocket(0,loop).use{it.answer(p,good)}
   assertFalse(result.await())
  }
 }
 @Test fun onePacketLostCanRecover()=runBlocking{
  DatagramSocket(0,loop).use{s->
   val result=async(Dispatchers.IO){
    checkDatagram(s.localSocketAddress as InetSocketAddress,{},::now,850)
   }
   val first=s.readRequest()
   val next=s.readRequest()
   assertArrayEquals(response(first),response(next))
   s.answer(next,response(next))
   assertTrue(result.await())
  }
 }
 @Test fun cancelledAttemptCannotRetransmit(){
  DatagramSocket(0,loop).use{s->
   var calls=0
   assertThrows(CancellationException::class.java){
    checkDatagram(s.localSocketAddress as InetSocketAddress,{},::now,300){
     if(++calls==2)throw CancellationException()
    }
   }
   s.readRequest()
   s.soTimeout=80
   assertThrows(SocketTimeoutException::class.java){s.receive(DatagramPacket(ByteArray(64),64))}
  }
 }
 private class End:Exception()
 @Test fun compareThreeRoutingPoliciesDuringBlackhole() {
  for(mode in 0..2){
   val routes=Routes(mode,setOf("selected","vpn"),"vpn")
   routes.validate()
   val events=mutableListOf<String>()
   var outage=false
   var recovered=false
   try{runBlocking{
    withTimeout(5000){
     superviseLink(routes.split,{events+="block"},{events+=if(it)"split" else "full"},{
      if(outage){
       DatagramSocket(0,loop).use{s->
        probeLink(40){withContext(Dispatchers.IO){
         checkDatagram(s.localSocketAddress as InetSocketAddress,{},::now,200)
        }}
       }
      }else true
     },{partial,e->
      assertEquals(mode!=0,partial)
      assertTrue(e is SocketTimeoutException)
      assertEquals(if(mode==0)"online" else "block",events.last())
      events+="lost"
      outage=false
      recovered=true
     },{
      events+="online"
      if(recovered)throw End()
      outage=true
     },{})
    }
   }}catch(_:End){}
   val open=if(mode==0)listOf("full") else listOf("full","split")
   val restore=if(mode==0)listOf("lost") else listOf("block","lost")+open
   assertEquals(listOf("block")+open+"online"+restore+"online",events)
  }
 }
}
