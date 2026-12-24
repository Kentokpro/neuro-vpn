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
