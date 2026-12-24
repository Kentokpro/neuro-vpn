package ice.vpn

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.net.SocketTimeoutException

class SessionTest {
 private class Done:Exception()
 private fun simulate(fault:String,partial:Boolean=true):List<String>{
  val steps=mutableListOf<String>()
  var fired=false
  var up=false
  var split=false
  var settled=false
  try{runBlocking{
   superviseLink(partial,block={steps+="guard";split=false},open={
    split=it
    steps+=if(it)"split" else "full"
    settled=false
    if(!fired && fault==steps.last()){fired=true;error("test")}
   },probe={
    if(split)assertTrue(settled)
    if(!fired && ((fault=="first" && split) || (fault=="loss" && up))){
     fired=true
     if(fault=="loss")throw java.net.SocketTimeoutException()
     false
    }else true
   },lost={_,_->steps+="lost"},online={
    steps+="online"
    up=true
    if(fired)throw Done()
   },pause={if(it in 350L..1350L)settled=true;check(steps.size<24)})
  }}catch(_:Done){}
  return steps
 }
 @Test fun splitEstablishFailureRetries() {
  assertEquals(listOf("guard","full","split","guard","lost","full","split","online"),simulate("split"))
 }
 @Test fun firstSplitProbeFailureRetakesAllRoutes(){
  assertEquals(simulate("split"),simulate("first"))
 }
 @Test fun lostSplitBlocksBeforeNotification(){
  assertEquals(listOf("guard","full","split","online","guard","lost","full","split","online"),simulate("loss"))
 }
 @Test fun fullLossBlocksAndRecovers(){
  assertEquals(listOf("guard","full","online","guard","lost","full","online"),simulate("loss",false))
 }
 @Test fun slowNetworkPublicationRecoversWithoutLoop(){
  var ready=false
  var lost=0
  var split=false
  try{runBlocking{
   superviseLink(true,{split=false},{split=it},{!split || ready},{_,_->lost++},{
    assertTrue(split);throw Done()
   },{if(split && it<1500)ready=it>=800;check(lost<4)})
  }}catch(_:Done){}
  assertEquals(2,lost)
 }
 @Test fun failedFullOpenRetries(){
  assertEquals(listOf("guard","full","guard","lost","full","online"),simulate("full",false))
 }
 @Test fun invalidAllowListAndRemovedPackages(){
  val apps=mutableSetOf("self","other")
  val routes=Routes(1,apps,"self")
  apps.clear()
  assertEquals(setOf("other"),routes.apps)
  assertThrows(EmptySelection::class.java){routes.validate(0)}
  assertThrows(EmptySelection::class.java){Routes(1,setOf("self"),"self").validate()}
  assertFalse(Routes(2,emptySet(),"self").split)
  assertFalse(Routes(0,routes.apps,"self").split)
 }
 @Test fun rapidRestartsSerializeEvenDuringClose()=runBlocking{
  val ends=mutableListOf<Int>()
  val gate=SessionGate(this,Mutex(),{},{id,error->assertNull(error);ends+=id})
  var active=0
  var starts=0
  suspend fun session(){
   assertEquals(0,active++)
   starts++
   try{awaitCancellation()}finally{withContext(NonCancellable){yield();active--}}
  }
  gate.request(true,1){session()}
  yield()
  repeat(100){
   gate.request(false,it*3+2){}
   gate.request(true,it*3+3){session()}
   gate.request(true,it*3+4){fail("duplicate start")}
   repeat(6){yield()}
  }
  gate.request(false,302){}
  gate.request(false,303){}
  repeat(6){yield()}
  assertEquals(0,active)
  assertEquals(101,starts)
  assertEquals(listOf(303),ends)
 }
 @Test fun offDoesNotWaitForStuckNetworkRead()=runBlocking{
  val release=CountDownLatch(1)
  val started=CompletableDeferred<Unit>()
  val stopped=CompletableDeferred<Int>()
  val gate=SessionGate(this,Mutex(),{},{id,_->stopped.complete(id)})
  try{
   gate.request(true,1){
    this@runBlocking.readAsync{started.complete(Unit);release.await()}
    fail("late read applied")
   }
   withTimeout(3000){started.await()}
   gate.request(false,2){}
   assertEquals(2,withTimeout(1000){stopped.await()})
  }finally{release.countDown()}
 }
 @Test fun guardFailureCannotClaimProtection()=runBlocking{
  val done=CompletableDeferred<Exception?>()
  val gate=SessionGate(this,Mutex(),{},{_,error->done.complete(error)})
  gate.request(true,1){
   superviseLink(true,{throw SecurityException()},{},{true},{_,_->fail()},{fail()})
  }
  assertTrue(done.await() is SecurityException)
 }
 @Test fun editingOnlyWhenStopped() {
  for(phase in Phase.entries)assertEquals(phase==Phase.OFF || phase==Phase.ERROR,phase.canEdit)
 }
}

class ProbeTest {
 @Test fun fastAnswerNeedsOneRequest()=runBlocking{
  var calls=0
  assertTrue(probeLink{calls++;true})
  assertEquals(1,calls)
 }
 @Test fun noVpnNeverFallsBack()=runBlocking{
  var calls=0
  assertFalse(probeLink{calls++;false})
  assertEquals(1,calls)
 }
 @Test fun secondResponseSavesStalledPrimary()=runBlocking{
  var calls=0
  var rescued=0
  var cancelled=false
  val result=withTimeout(3000){
   probeLink(10,{rescued++}){
    if(++calls==1)try{awaitCancellation()}finally{cancelled=true}
    true
   }
  }
  assertTrue(result && cancelled)
  assertEquals(2,calls)
  assertEquals(1,rescued)
 }
 @Test fun timeoutDoesNotWaitForBackup()=runBlocking{
  val pending=CompletableDeferred<Unit>()
  var calls=0
  try{
   withTimeout(3000){
    probeLink(10,{fail()}){
     if(++calls==1){
      pending.await()
      throw SocketTimeoutException()
     }
     pending.complete(Unit)
     awaitCancellation()
    }
   }
   fail()
  }catch(_:SocketTimeoutException){}
  assertEquals(2,calls)
 }
 @Test fun secondaryFailureLeavesPrimaryDeadlineIntact()=runBlocking{
  val pending=CompletableDeferred<Unit>()
  var calls=0
  assertTrue(withTimeout(3000){
   probeLink(10,{fail()}){
    if(++calls==1){pending.await();delay(30);true}
    else{pending.complete(Unit);throw SocketTimeoutException()}
   }
  })
  assertEquals(2,calls)
 }
 @Test fun manualStopCancelsBoth()=runBlocking{
  var calls=0
  var cancelled=0
  val pending=CompletableDeferred<Unit>()
  val job=launch{
   probeLink(10,{fail()}){
    if(++calls==2)pending.complete(Unit)
    try{awaitCancellation()}finally{cancelled++}
   }
   fail()
  }
  withTimeout(3000){pending.await();job.cancelAndJoin()}
  assertEquals(2,cancelled)
 }
 @Test fun snapshotReportsOnlyConnectivity() {
  assertEquals(Event.PATH_NONE,pathHint(false,false))
  assertEquals(Event.PATH_UNVERIFIED,pathHint(true,false))
  assertEquals(Event.PATH_VALIDATED,pathHint(true,true))
 }
 private class Done:Exception()
 @Test fun delayedPacketDoesNotRebuildTunnelButOutageBlocksFirst(){
  for(split in listOf(false,true)){
   val steps=mutableListOf<String>()
   var cycle=0
   var calls=0
   var online=0
   try{runBlocking{
    withTimeout(5000){
     superviseLink(split,{steps+="guard"},{steps+=if(it)"split" else "full"},{
      when(cycle){
       1->probeLink(10){if(++calls==1)awaitCancellation();true}
       2->probeLink{throw SocketTimeoutException()}
       else->true
      }
     },{partial,e->
      assertEquals(split,partial)
      assertTrue(e is SocketTimeoutException)
      assertEquals("guard",steps.last())
      steps+="lost"
      cycle++
     },{
      steps+="online"
      if(++online==3)throw Done()
      cycle++
     },{})
    }
   }}catch(_:Done){}
   val start=if(split)listOf("guard","full","split") else listOf("guard","full")
   assertEquals(start+listOf("online","online","guard","lost")+start.drop(1)+"online",steps)
  }
 }
}

class RecoveryTest {
 private class End:Exception()
 private fun plan(mode:Int)=Routes(mode,setOf("selected","self"),"self")
 @Test fun exactAndroidApplicationLists(){
  for(mode in 0..2){
   val allowed=mutableListOf<String>()
   val excluded=mutableListOf<String>()
   plan(mode).configure("self",{allowed.add(it)},{excluded.add(it)})
   assertEquals(if(mode==1)listOf("self","selected") else emptyList<String>(),allowed)
   assertEquals(if(mode==2)listOf("selected") else emptyList<String>(),excluded)
  }
 }
 @Test fun briefTimeoutKeepsOnlyAnEstablishedFullTunnel()=runBlocking{
  for(mode in 0..2){
   val split=plan(mode).split
   val steps=mutableListOf<String>()
   var connected=false
   var checked=false
   try{
    superviseLink(split,{steps+="block"},{steps+=if(it)"split" else "full"},{
     if(!connected || checked)true else{
      checked=true
      verifyPath(!split,{true},{steps+="rescued"},
       {throw SocketTimeoutException()},{fail();false},{steps+="confirm";true})
     }
    },{partial,error->
     assertTrue(partial && error is SocketTimeoutException)
     assertEquals("block",steps.last())
     steps+="lost"
    },{
     steps+="up"
     if(connected)throw End()
     connected=true
    },{check(steps.size<12)})
   }catch(_:End){}
   val expected=if(split)listOf("block","full","split","up","block","lost","full","split","up")
    else listOf("block","full","up","confirm","rescued","up")
   assertEquals(expected,steps)
  }
 }
 @Test fun missingVpnOrChangedNetworkCannotPass()=runBlocking{
  for(full in listOf(false,true)){
   var same=false
   suspend fun verify()=verifyPath(full,{same},{fail()},{same=false;true},{fail();false},{fail();false})
   assertFalse(verify())
   same=true
   assertFalse(verify())
   same=true
   try{
    verifyPath(full,{same},{fail()},{same=false;throw SocketTimeoutException()},{false},{fail();true})
    fail()
   }catch(_:SocketTimeoutException){}
  }
 }
 @Test fun healthyUdpNeverOpensHttps()=runBlocking{
  repeat(100){
   assertTrue(verifyPath(true,{true},{fail()},{true},{fail();false},{fail();false}))
  }
 }
 @Test fun httpsCanRescueUdpInEveryMode()=runBlocking{
  for(mode in 0..2){
   var cancelled=false
   var rescued=0
   assertTrue(withTimeout(2000){
    verifyPath(!plan(mode).split,{true},{rescued++},
     {try{awaitCancellation()}finally{cancelled=true}},{true},{fail();false},5)
   })
   assertTrue(cancelled)
   assertEquals(1,rescued)
  }
 }
 @Test fun stalledHttpsCannotPostponeBlocking()=runBlocking{
  val started=CompletableDeferred<Unit>()
  var cancelled=false
  try{
   withTimeout(2000){
    verifyPath(false,{true},{fail()},{started.await();throw SocketTimeoutException()},
     {started.complete(Unit);try{awaitCancellation()}finally{cancelled=true}},{fail();true},5)
   }
   fail()
  }catch(_:SocketTimeoutException){}
  assertTrue(cancelled)
 }
 @Test fun httpsErrorDoesNotOverrideUdp()=runBlocking{
  val attempted=CompletableDeferred<Unit>()
  assertTrue(withTimeout(2000){
   verifyPath(false,{true},{fail()},{attempted.await();yield();true},
    {attempted.complete(Unit);throw javax.net.ssl.SSLException("test")},{fail();false},5)
  })
 }
 @Test fun confirmationIsBounded()=runBlocking{
  try{
   withTimeout(2000){
    verifyPath(true,{true},{fail()},{throw SocketTimeoutException()},{false},{awaitCancellation()})
   }
   fail()
  }catch(_:SocketTimeoutException){}
  Unit
 }
 @Test fun stopDuringConfirmationDoesNotReconnect()=runBlocking{
  val active=CompletableDeferred<Unit>()
  val job=launch{
   verifyPath(true,{true},{fail()},{throw SocketTimeoutException()},{false},{active.complete(Unit);awaitCancellation()})
   fail()
  }
  withTimeout(2000){active.await();job.cancelAndJoin()}
  assertTrue(job.isCancelled)
 }
 @Test fun androidPublicationWaitIsBounded()=runBlocking{
  for(time in listOf(0L,300L,800L,3000L)){
   var elapsed=0L
   awaitFullNetwork({elapsed>=time},{elapsed+=it})
   assertEquals(minOf(time,800L),elapsed)
  }
 }
 @Test fun outageRecoveryStressAllPolicies()=runBlocking{
  for(mode in 0..2){
   val split=plan(mode).split
   var state="none"
   var online=false
   var losses=0
   var restores=0
   var guards=0
   var confirmations=0
   try{
    withTimeout(6000){
     superviseLink(split,{
      state="guard"
      guards++
     },{partial->
      if(partial)assertEquals("verified",state) else assertEquals("guard",state)
      state=if(partial)"split" else "full"
     },{
      if(online)verifyPath(!split,{true},{fail()},{throw SocketTimeoutException()},
       {false},{confirmations++;false})
      else{
       if(state=="full")state="verified"
       true
      }
     },{partial,error->
      assertEquals("guard",state)
      assertEquals(split,partial)
      assertTrue(error is SocketTimeoutException)
      online=false
      losses++
     },{
      assertEquals(if(split)"split" else "verified",state)
      online=true
      if(++restores==101)throw End()
     },{yield()})
    }
   }catch(_:End){}
   assertEquals(100,losses)
   assertEquals(101,guards)
   assertEquals(if(split)0 else 100,confirmations)
  }
 }
 @Test fun manualStopDuringSustainedLossReleasesAllModes()=runBlocking{
  for(mode in 0..2){
   val blocked=CompletableDeferred<Unit>()
   var route="direct"
   var up=false
   var losses=0
   val job=launch{
    try{
     superviseLink(plan(mode).split,{route="guard"},{route=if(it)"split" else "full"},
      {!up},{_,_->
       assertNotEquals("split",route)
       assertNotEquals("direct",route)
       if(++losses==8){assertEquals("guard",route);blocked.complete(Unit)}
      },{assertFalse(up);up=true},{yield()})
    }finally{route="direct"}
   }
   withTimeout(2000){blocked.await();job.cancelAndJoin()}
   assertEquals("direct",route)
   assertEquals(8,losses)
  }
 }
}

class SamplePolicyTest {
 @Test fun defaultDoesNotGenerateTraffic(){
  val policy=SamplePolicy(false)
  assertFalse(policy.request())
  repeat(100){assertFalse(policy.tick(30,false))}
  assertTrue(policy.request())
 }
 @Test fun autoWaitsForHealthyChecksAndRunsOnlyOnce(){
  val policy=SamplePolicy(true)
  repeat(3){assertFalse(policy.tick(29,false))}
  assertTrue(policy.tick(29,false))
  assertTrue(policy.request())
  repeat(100){assertFalse(policy.tick(29,false))}
 }
 @Test fun manualConsumesAutomaticAttempt(){
  val policy=SamplePolicy(true)
  assertFalse(policy.tick(50,false))
  assertTrue(policy.request())
  repeat(12){assertFalse(policy.tick(25,false))}
 }
 @Test fun noRetryAfterLossOrSluggishResponse(){
  for(restored in listOf(false,true)){
   val policy=SamplePolicy(true)
   repeat(3){assertFalse(policy.tick(30,false))}
   assertFalse(policy.tick(if(restored)30 else 450,restored))
   assertFalse(policy.request())
   repeat(15){assertFalse(policy.tick(30,false))}
   assertTrue(policy.request())
  }
 }
 @Test fun slowProbeCancelsLoadBeforeBackupAndBlocksManualRace()=runBlocking{
  val policy=SamplePolicy(true)
  policy.tick(25,false)
  var calls=0
  val cancelled=CompletableDeferred<Unit>()
  val load=launch(start=CoroutineStart.UNDISPATCHED){
   try{awaitCancellation()}finally{cancelled.complete(Unit)}
  }
  assertTrue(withTimeout(2000){
   probeLink(10,slow={
    policy.suspendSampling()
    load.cancel()
    assertFalse(policy.request())
   }){
    if(++calls==1)awaitCancellation()
    assertFalse(policy.request())
    cancelled.await()
    true
   }
  })
  assertFalse(policy.tick(500,false))
  assertFalse(policy.request())
  assertFalse(policy.tick(15,false))
  assertTrue(policy.request())
 }
 @Test fun noConcurrentTransfersAcrossSessions()=runBlocking{
  val entered=CompletableDeferred<Unit>()
  val job=launch{
   singleTransfer<Unit>{entered.complete(Unit);awaitCancellation()}
  }
  withTimeout(2000){entered.await()}
  assertNull(singleTransfer<Boolean>{fail();true})
  job.cancelAndJoin()
  assertEquals(true,singleTransfer{true})
 }
 @Test fun cancellationDisconnectsAStalledTransfer()=runBlocking{
  val entered=CompletableDeferred<Unit>()
  val closed=CountDownLatch(1)
  val connection=object:java.net.HttpURLConnection(java.net.URL("https://example.invalid/")){
   override fun disconnect(){closed.countDown()}
   override fun connect(){}
   override fun usingProxy()=false
  }
  val job=launch(Dispatchers.IO){
   useConnection(connection){
    entered.complete(Unit)
    check(closed.await(5,java.util.concurrent.TimeUnit.SECONDS))
   }
  }
  withTimeout(3000){entered.await();job.cancelAndJoin()}
  assertEquals(0L,closed.count)
 }
 @Test fun congestionCannotPostponeBlockingInAnyMode()=runBlocking{
  for(mode in 0..2){
   val routes=Routes(mode,setOf("selected"),"self")
   val policy=SamplePolicy(true)
   val events=mutableListOf<String>()
   var active=false
   var recovered=false
   val job=launch{
    superviseLink(routes.split,{events+="guard"},{events+=if(it)"split" else "full"},{
     if(!active)true else probeLink(5,slow={policy.suspendSampling();events+="cancel"}){
      if(events.last()=="cancel")awaitCancellation()
      delay(40)
      throw SocketTimeoutException()
     }
    },{_,e->
     assertTrue(e is SocketTimeoutException)
     assertEquals(listOf("cancel","guard"),events.takeLast(2))
     active=false
     recovered=true
     events+="lost"
    },{
     if(recovered){
      assertFalse(policy.tick(20,true))
      events+="restored"
      currentCoroutineContext().cancel()
     }else{
      policy.tick(20,false)
      active=true
     }
    },{yield()})
   }
   withTimeout(3000){job.join()}
   assertEquals("restored",events.last())
   assertEquals(1,events.count{it=="lost"})
  }
 }
}
