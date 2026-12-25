package ice.vpn

import java.net.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class LinkTest {
 private class Done:Exception()
 @Test fun startupCanWaitForAHandshakeWithoutChangingTheInterface()=runBlocking{
  for(mode in 0..2){
   val events=mutableListOf<String>()
   val partial=mode!=0
   var split=false
   var tries=0
   try{
    superviseLink(partial,{events+="block"},{split=it;events+=if(it)"split" else "full"},{
     verifyStartup(!split,{true},{events+="retry"}){
      if(++tries<4)throw SocketTimeoutException()
      true
     }
    },{_,_->fail()},{throw Done()},{})
   }catch(_:Done){}
   val expected=listOf("block","full","retry")
   assertEquals(if(partial)expected+"split" else expected,events)
  }
 }
 @Test fun neverExtendAWorkingOrSplitDeadline()=runBlocking{
  for(fresh in listOf(false,true)){
   var calls=0
   try{
    verifyStartup(fresh,{true},{assertTrue(fresh)}){calls++;throw SocketTimeoutException()}
    fail()
   }catch(_:SocketTimeoutException){}
   assertEquals(if(fresh)4 else 1,calls)
  }
 }
 @Test fun changedNetworkCannotPassRetries()=runBlocking{
  var current=true
  assertFalse(verifyStartup(true,{current},{fail()}){current=false;true})
  current=true
  try{
   verifyStartup(true,{current},{fail()}){current=false;throw SocketTimeoutException()}
   fail()
  }catch(_:SocketTimeoutException){}
  Unit
 }
 @Test fun failedFirstSplitReturnsToGuardBeforeRetry()=runBlocking{
  for(mode in 1..2){
   val trace=mutableListOf<String>()
   var partial=false
   var tries=0
   try{
    superviseLink(Routes(mode,setOf("pkg"),"self").split,{trace+="guard"},{
     partial=it;trace+=if(it)"split" else "full"
    },{
     verifyStartup(!partial,{true},{fail()}){
      if(partial && ++tries==1)throw SocketTimeoutException()
      true
     }
    },{s,e->assertTrue(s && e is SocketTimeoutException);trace+="lost"},{throw Done()},{},{true})
   }catch(_:Done){}
   assertEquals(listOf("guard","split","guard","lost","full","split"),trace)
  }
 }
 @Test fun cancelHandshakeDoesNotCreateAnotherAttempt()=runBlocking{
  val entered=CompletableDeferred<Unit>()
  val pending=launch{
   verifyStartup(true,{true},{fail()}){entered.complete(Unit);awaitCancellation()}
  }
  withTimeout(2000){entered.await();pending.cancelAndJoin()}
  assertTrue(pending.isCancelled)
 }
 @Test fun confirmedUploadChoosesBoundedSizes(){
  assertEquals(128*1024,uploadBytes(StreamSpan(0,525,131072)))
  assertEquals(768*1024,uploadBytes(StreamSpan(0,100,131072)))
  assertEquals(4*1024*1024,uploadBytes(StreamSpan(0,1,131072)))
  assertThrows(IllegalArgumentException::class.java){uploadBytes(StreamSpan(1,1,1))}
 }
 @Test fun aggregateUsesSharedClockAndRequiresBothStreams(){
  val a=StreamSpan(100,1100,1000000)
  assertEquals(16.0,combinedSpeed(listOf(a,a)),.001)
  assertEquals(8.0,combinedSpeed(listOf(a,StreamSpan(1100,2100,1000000))),.001)
  assertThrows(IllegalArgumentException::class.java){combinedSpeed(listOf(a))}
  assertThrows(IllegalArgumentException::class.java){combinedSpeed(listOf(a,StreamSpan(0,0,1)))}
 }
 @Test fun failuresAreClassifiedAndDoNotPreventStartup()=runBlocking{
  var reason=""
  val skip=measureWindow({true},{throw java.io.EOFException()},failure={reason=problem(it)})
  assertEquals("IO",reason)
  assertEquals(Preflight(true),skip)
  val slow=measureWindow({true},{awaitCancellation()},budget=120,failure={reason=problem(it)})
  assertEquals("TIMEOUT",reason)
  assertEquals(Preflight(false),slow)
 }
 @Test fun isolationCheckedEvenWhenHttpIsBusy()=runBlocking{
  val result=measureWindow({true},{awaitCancellation()},budget=2000,interval=20,during={false})
  assertEquals(Preflight(false),result)
 }
 @Test fun busyTransferDoesNotQueueAnother()=runBlocking{
  val owner=this
  var busy=false
  singleTransfer{
   val r=owner.measureWindow({true},{fail();null},busy={busy=true})
   assertEquals(Preflight(true),r)
  }
  assertTrue(busy)
 }
 @Test fun timelyEvidenceSurvivesDelayedContinuation()=runBlocking{
  for(mode in 0..2){
   var now=100L
   val round=ProbeRound{now}
   round.begin(now)
   val read=CompletableDeferred<Unit>()
   var rescued=0
   val ok=verifyPath(mode==0,{true},{rescued++},{
    read.await()
    now+=300
    throw SocketTimeoutException()
   },{
    now+=1240
    check(round.reply(true))
    read.complete(Unit)
    awaitCancellation()
   },{fail();false},5,round)
   assertTrue(ok)
   assertEquals(1,rescued)
  }
 }
 @Test fun lateOrWrongNetworkEvidenceCannotRescue()=runBlocking{
  var now=0L
  val old=ProbeRound{now}
  old.begin(now)
  assertFalse(old.reply(false))
  now=1500
  old.begin(now)
  assertFalse(old.reply(true))
  assertFalse(old.confirmed())
  val fresh=ProbeRound{now}
  fresh.begin(now)
  assertFalse(fresh.confirmed())
  var current=true
  try{
   verifyPath(false,{current},{fail()},{
    check(fresh.reply(true))
    current=false
    throw SocketTimeoutException()
   },{false},{fail();false},round=fresh)
   fail()
  }catch(_:SocketTimeoutException){}
  Unit
 }
 @Test fun lateUdpReplyWhenHttpsUnavailable()=runBlocking{
  // Match Ice's SupervisorJob. An exception in a losing detached read
  // must not cancel the caller before verifyPath can arbitrate the result.
  supervisorScope{
   val loop=InetAddress.getLoopbackAddress()
   fun now()=TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
   DatagramSocket(0,loop).use{s->
    val ready=CompletableDeferred<Long>()
    val server=async(Dispatchers.IO){
     s.soTimeout=2500
     var first=0L
     while(true){
      val p=DatagramPacket(ByteArray(20),20)
      s.receive(p)
      if(first==0L){first=now();ready.complete(first)}
      if(now()-first>=1200){
       val reply="NVA1".toByteArray()+p.data.copyOfRange(4,20)
       s.send(DatagramPacket(reply,20,p.socketAddress))
       break
      }
     }
    }
    val owner=this@supervisorScope
    val round=ProbeRound(::now)
    val result=verifyPath(false,{true},{},{
     probeLink{
      val context=currentCoroutineContext()
      owner.readAsync{
       checkDatagram(s.localSocketAddress as InetSocketAddress,{},::now,1500,round){context.ensureActive()}
      }
     }
    },{false},{fail();false},round=round)
    assertTrue(result)
    assertTrue(now()-ready.await()>=1200)
    server.await()
   }
  }
 }
}
