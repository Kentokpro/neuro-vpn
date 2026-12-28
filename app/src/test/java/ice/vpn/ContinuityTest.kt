package ice.vpn

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.net.*
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

class ContinuityTest{
 private class End:Exception()
 private val timeout=SocketTimeoutException()
 @Test fun splitAlwaysGuardsBeforeAnyWait(){
  for(sleep in listOf(false,true))for(missing in listOf(false,true)){
   val r=Recovery()
   assertEquals(Recovery.Action.GUARD,r.decide(true,true,true,timeout,PathFacts(true,missing,sleep)))
  }
 }
 @Test fun lostInterfaceOrInvalidRouteNeverReuses(){
  for(failure in listOf(timeout,null,SecurityException())){
   assertEquals(Recovery.Action.GUARD,Recovery().decide(false,true,true,failure,PathFacts(false)))
   assertEquals(Recovery.Action.GUARD,Recovery().decide(false,false,true,failure,PathFacts()))
  }
 }
 @Test fun darkIntervalsDoNotSpendRebuildBudget(){
  val r=Recovery()
  repeat(19){
   assertEquals(Recovery.Action.HOLD,r.decide(false,true,false,timeout,PathFacts(absent=true)))
  }
  assertEquals(Recovery.Action.GUARD,r.decide(false,true,false,SocketException(),PathFacts(absent=true)))
  for(count in listOf(4,8,16,32,32)){
   repeat(count-1){assertEquals(Recovery.Action.HOLD,r.decide(false,true,false,timeout,PathFacts()))}
   assertEquals(Recovery.Action.GUARD,r.decide(false,true,false,timeout,PathFacts()))
  }
  r.clear()
  repeat(3){assertEquals(Recovery.Action.HOLD,r.decide(false,true,false,timeout,PathFacts()))}
  assertEquals(Recovery.Action.GUARD,r.decide(false,true,false,timeout,PathFacts()))
 }
 @Test fun chronicSleepCannotStarveRebuild(){
  for(fullBudget in listOf(true,false)){
   val r=Recovery()
   val actions=List(12){r.decide(false,true,false,timeout,PathFacts(slept=true,hadWindow=fullBudget))}
   assertEquals(if(fullBudget)3 else 11,actions.indexOf(Recovery.Action.GUARD))
  }
  assertEquals(Recovery.Action.HOLD,Recovery().decide(false,true,true,SocketException(),PathFacts(absent=true)))
  assertEquals(Recovery.Action.GUARD,Recovery().decide(true,true,true,SocketException(),PathFacts(absent=true)))
 }
 @Test fun delayedWakeRequestsOneFreshCheckWithoutRestart()=runBlocking{
  val sequence=mutableListOf<String>()
  var tries=0
  try{
   superviseLink(false,{sequence+="guard"},{sequence+="open"},{
    if(++tries==2)throw timeout
    true
   },{_,_->fail()},{sequence+="up";if(tries==3)throw End()},{},
    facts={PathFacts(slept=true,hadWindow=false)},action={sequence+=it.name})
  }catch(_:End){}
  assertEquals(listOf("guard","open","up","WAKE","up"),sequence)
  val r=Recovery()
  assertEquals(Recovery.Action.WAKE,r.decide(false,true,true,timeout,PathFacts(slept=true,hadWindow=false)))
  assertEquals(Recovery.Action.HOLD,r.decide(false,true,true,timeout,PathFacts(slept=true,hadWindow=false)))
 }
 @Test fun networkReturnRetriesExistingTunnelBeforeReplacement()=runBlocking{
  for(mode in 0..2){
   val split=Routes(mode,setOf("pkg"),"client").split
   var opens=0
   var guards=0
   var partial=false
   var outage=false
   var attempts=0
   var online=0
   try{
    superviseLink(split,{partial=false;guards++},{partial=it;opens++},{
     if(outage){
      if(++attempts<10)throw timeout
      outage=false
     }
     true
    },{_,_->assertFalse(partial)},{
     if(++online==2)throw End()
     outage=true
    },{},facts={PathFacts(absent=attempts<9)},retryPause={ms->
     assertFalse(partial)
     if(attempts<9)assertEquals(15000L,ms)
    })
   }catch(_:End){}
   assertEquals(10,attempts)
   assertEquals(if(split)4 else 1,opens)
   assertEquals(if(split)2 else 1,guards)
  }
 }
 @Test fun failedOldPathIsReplacedOnce()=runBlocking{
  var opens=0
  var hits=0
  var ready=false
  try{
   superviseLink(false,{}, {opens++},{
    if(ready && opens==1){
     check(++hits<=4)
     throw timeout
    }
    true
   },{_,_->},{if(ready)throw End();ready=true},{})
  }catch(_:End){}
  assertEquals(2,opens)
  assertEquals(4,hits)
 }
 @Test fun stopWhileWaitingForRadioCancelsAllRetries()=runBlocking{
  for(mode in 0..2){
   var opened=0
   val waiting=CompletableDeferred<Unit>()
   val job=launch{
    superviseLink(mode!=0,{},{opened++},{throw timeout},{_,_->},{fail()},{},
     facts={PathFacts(absent=true)},retryPause={waiting.complete(Unit);awaitCancellation()})
   }
   withTimeout(2000){waiting.await()}
   job.cancelAndJoin()
   assertEquals(1,opened)
  }
 }
 @Test fun postDeadlineReaderOnlyReportsBoundedLateEvidence()=runBlocking{
  val observer=ReplyTail()
  val loop=InetAddress.getLoopbackAddress()
  val nonce=ByteArray(16){it.toByte()}
  val evidence=CompletableDeferred<Long>()
  fun now()=TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
  DatagramSocket(0,loop).use{server->
   DatagramSocket(0,loop).use{client->
    client.connect(server.localSocketAddress)
    assertTrue(observer.watch(client,nonce,mapOf(123L to now()),::now){id,_->evidence.complete(id)})
    for(id in listOf(321L,123L)){
     val reply=ByteBuffer.allocate(28).put("NVA2".toByteArray()).putLong(id).put(nonce).array()
     server.send(DatagramPacket(reply,28,client.localSocketAddress))
    }
    assertEquals(123L,withTimeout(3000){evidence.await()})
   }
   observer.close()
   val tail=ReplyTail()
   val sockets=List(5){DatagramSocket(0,loop)}
   try{
    sockets.forEachIndexed{i,s->
     s.connect(server.localSocketAddress)
     assertEquals(i<4,tail.watch(s,nonce,mapOf(1L to now()),::now){_,_->fail()})
    }
    tail.close()
    assertTrue(sockets.take(4).all{it.isClosed})
    assertFalse(tail.watch(sockets.last(),nonce,mapOf(1L to now()),::now){_,_->fail()})
   }finally{sockets.forEach{it.close()}}
  }
 }
 @Test fun windowIsBoundedAndCannotAcceptEarlierReplies(){
  val w=LatencyWindow()
  assertEquals(2100,w.budget(false))
  assertEquals(2800,w.budget(true))
  w.note(75)
  w.note(3900)
  assertEquals(4000,w.budget(true))
  var now=0L
  val old=ProbeRound{now}
  old.begin(now)
  now=1900
  assertFalse(old.reply(true))
  val fresh=ProbeRound(w.budget(true)){now}
  fresh.begin(now)
  assertFalse(fresh.confirmed())
  now+=1900
  assertTrue(fresh.reply(true))
  now+=2100
  assertFalse(fresh.reply(true))
 }
}

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk=[35])
class PacketTest{
 @Test fun onlyMatchingFreshPacketCanConfirm()=runBlocking{
  val loop=InetAddress.getLoopbackAddress()
  val audit=PacketAudit(Trace(org.robolectric.RuntimeEnvironment.getApplication(),2),3,traceId())
  fun now()=TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
  try{DatagramSocket(0,loop).use{s->
   s.soTimeout=5000
   fun read():DatagramPacket{
    val d=DatagramPacket(ByteArray(29),29)
    s.receive(d)
    assertEquals(28,d.length)
    assertEquals("NVQ2",String(d.data,0,4))
    assertTrue(ByteBuffer.wrap(d.data,4,8).long>0)
    return d
   }
   val result=async(Dispatchers.IO){
    checkDatagram(s.localSocketAddress as InetSocketAddress,{},::now,4000,null,audit)
   }
   val first=read()
   val reply=first.data.copyOf(28).apply{this[2]=65}
   val stale=reply.copyOf().apply{this[8]=(this[8]+1).toByte()}
   val wrong=reply.copyOf().apply{this[23]=(this[23]+1).toByte()}
   for(bad in listOf(stale,wrong,reply.copyOf(27),reply.copyOf(29))){
    s.send(DatagramPacket(bad,bad.size,first.socketAddress))
   }
   val next=read()
   assertFalse(result.isCompleted)
   assertNotEquals(ByteBuffer.wrap(first.data,4,8).long,ByteBuffer.wrap(next.data,4,8).long)
   s.send(DatagramPacket(reply,reply.size,first.socketAddress))
   assertTrue(result.await())
  }}finally{audit.trace.close()}
 }
}
