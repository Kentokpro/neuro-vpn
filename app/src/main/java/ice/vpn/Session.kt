package ice.vpn

import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class EmptySelection:Exception()
internal class Routes(val mode:Int, selected:Set<String>, own:String){
 val apps=if(mode==0)emptySet() else selected-own
 val split get()=apps.isNotEmpty()
 fun validate(count:Int=apps.size){
  if(mode==1 && count==0)throw EmptySelection()
 }
 // Keep the control socket inside the VPN for both per-app policies.
 fun configure(own:String,allow:(String)->Unit,exclude:(String)->Unit){
  if(mode==0)return
  if(mode==1)allow(own)
  var applied=0
  for(pkg in apps){
   try{
    if(mode==1)allow(pkg) else exclude(pkg)
    applied++
   }catch(_:android.content.pm.PackageManager.NameNotFoundException){continue}
  }
  validate(applied)
 }
}

// All commands and callbacks run on Main. The lock outlives a destroyed service.
internal class SessionGate(private val scope:CoroutineScope,private val lock:Mutex,
 private val changed:(Boolean)->Unit,private val finish:(Int,Exception?)->Unit){
 private var job:Job?=null
 private var latest=0
 private var wanted=false
 fun request(on:Boolean,id:Int,work:suspend ()->Unit){
  latest=id
  if(job?.isActive==true && wanted==on)return
  wanted=on
  job?.cancel()
  changed(on)
  val next=scope.launch(start=CoroutineStart.LAZY){
   val failure=try{
    lock.withLock{ensureActive();if(on)work()}
    null
   }catch(e:CancellationException){throw e}
   catch(e:Exception){e}
   ensureActive()
   finish(latest,failure)
  }
  job=next
  next.start()
 }
}

// Closing a tunnel must not wait for an uninterruptible network read.
// Only the caller may use the result. The detached read owns no tunnel state.
internal suspend fun <T> CoroutineScope.readAsync(read:()->T):T{
 val pending=async(Dispatchers.IO){read()}
 return try{pending.await()}finally{pending.cancel()}
}

// One round per network and probe attempt. A verified reply can reach the
// socket before the deadline but its coroutine may resume after a timeout.
// Publish from the reader itself, never from a delayed UI continuation.
internal class ProbeRound(private val clock:()->Long){
 private var limit=1500L
 constructor(budget:Int,clock:()->Long):this(clock){limit=budget.toLong()}
 private val start=java.util.concurrent.atomic.AtomicLong(-1)
 private val accepted=java.util.concurrent.atomic.AtomicBoolean(false)
 fun begin(now:Long){start.compareAndSet(-1,now)}
 fun reply(ok:Boolean):Boolean{
  if(!ok)return false
  val t=clock()
  val since=start.get()
  if(since<0 || t-since !in 0L until limit)return false
  accepted.set(true)
  return true
 }
 fun confirmed()=accepted.get()
}

// Race a second tunnel-bound request only while the original is still pending.
// A failed primary is final. No retry window during which excluded apps can
// keep bypassing the tunnel after a detected failure.
internal suspend fun probeLink(
 waitMs:Long=450, rescued:()->Unit={}, slow:()->Unit={}, checkLink:suspend ()->Boolean
):Boolean=supervisorScope{
 val first=async{checkLink()}
 try{
  val fast=withTimeoutOrNull(waitMs){first.await()}
  if(fast!=null)return@supervisorScope fast
  if(first.isCompleted)return@supervisorScope first.await()
  slow()
  val backup=async{
   try{checkLink()}
   catch(e:CancellationException){throw e}
   catch(_:java.io.IOException){false}
  }
  try{
   select<Boolean>{
    first.onAwait{it}
    backup.onAwait{ok->
     if(!ok || first.isCompleted)first.await()
     else{rescued();true}
    }
   }
  }finally{backup.cancel()}
 }finally{first.cancel()}
}

// A slow UDP exchange can also be confirmed via pinned HTTPS on the SAME
// VPN network. A failed or late fallback cannot extend the primary deadline.
internal suspend fun verifyPath(
 fullOnline:Boolean, current:()->Boolean, rescued:()->Unit,
 primary:suspend ()->Boolean, fallback:suspend ()->Boolean,
 confirm:suspend ()->Boolean, fallbackDelay:Long=180, round:ProbeRound?=null
):Boolean=supervisorScope{
 if(!current())return@supervisorScope false
 val main=async{primary()}
 val other=async{
  delay(fallbackDelay)
  try{current() && fallback()}
  catch(e:CancellationException){throw e}
  catch(_:Exception){false}
 }
 val ok=try{
  try{
   select<Boolean>{
    main.onAwait{it}
    other.onAwait{answer->
     if(!answer || main.isCompleted)main.await()
     else{rescued();true}
    }
   }
  }finally{other.cancel();main.cancel()}
 }catch(e:java.net.SocketTimeoutException){
  // All routes are still captured by the same full tunnel. No retry
  // on a route change, during startup, or with any per-app exclusions.
  currentCoroutineContext().ensureActive()
  if(!current())throw e
  if(round?.confirmed()!=true){
   if(!fullOnline || withTimeoutOrNull(500L){confirm()}!=true)throw e
  }
  rescued()
  true
 }
 ok && current()
}

// A first handshake may need a retransmission. Only a new interface
// capturing ALL apps gets this window. A working or split VPN never does.
internal suspend fun verifyStartup(
 freshFull:Boolean, current:()->Boolean, retry:()->Unit,
 check:suspend ()->Boolean
):Boolean{
 repeat(if(freshFull)4 else 1){i->
  if(!current())return false
  try{return check() && current()}
  catch(e:java.net.SocketTimeoutException){
   if(!freshFull || i==3 || !current())throw e
   if(i==0)retry()
  }
 }
 return false
}

// Only wait for Android to publish a new full VPN, never an established
// or split route. The initial full interface already covers all apps.
internal suspend fun awaitFullNetwork(visible:()->Boolean, wait:suspend (Long)->Unit){
 repeat(8){
  if(visible())return
  wait(100)
 }
}

// A fresh round on the very same full VPN is safe: there are no
// excluded UIDs. An active split interface must always be replaced first.
internal data class PathFacts(val sameVpn:Boolean=true,val absent:Boolean=false,val slept:Boolean=false,val hadWindow:Boolean=true)

internal class Recovery{
 private var strikes=0
 private var rebuilds=0
 private var rechecked=false
 private var interrupted=0
 private var absentRounds=0
 fun clear(){strikes=0;rebuilds=0;rechecked=false;interrupted=0;absentRounds=0}
 fun decide(partial:Boolean,ready:Boolean,connected:Boolean,error:Exception?,facts:PathFacts):Action{
  if(partial || !ready || error !is java.io.IOException || !facts.sameVpn){
   strikes=0
   return Action.GUARD
  }
  if(facts.absent){
   strikes=0
   // The observer can go stale. Allow a fresh socket after 20 failed
   // safety checks (~5 min), never on every offline poll.
   if(++absentRounds<20)return Action.HOLD
   absentRounds=0
   return Action.GUARD
  }
  absentRounds=0
  if(facts.slept && !facts.hadWindow){
   if(connected && !rechecked){rechecked=true;return Action.WAKE}
   if(++interrupted<3)return Action.HOLD
  }
  interrupted=0
  // Old confirmed tunnel: one failure, then three fresh rounds before
  // replacement. Give a replacement progressively longer to re-establish.
  if(++strikes < (4 shl rebuilds))return Action.HOLD
  rebuilds=minOf(3,rebuilds+1)
  strikes=0
  return Action.GUARD
 }
 enum class Action{GUARD,HOLD,WAKE}
}

// Only the already captured recovery path gets a wider adaptive deadline.
// A healthy split link must not keep excluded UIDs online for longer.
internal class LatencyWindow{
 private var mean=0L
 private var jitter=0L
 fun note(ms:Long){
  val v=ms.coerceIn(1,4000)
  if(mean==0L){mean=v;return}
  jitter=(3*jitter+kotlin.math.abs(v-mean))/4
  mean=(7*mean+v)/8
 }
 fun budget(mobile:Boolean):Int=
  (mean+4*jitter+1000L).coerceIn(if(mobile)2800L else 2100L,4000L).toInt()
}

internal suspend fun superviseLink(
 split:Boolean, block:suspend ()->Unit, open:suspend (Boolean)->Unit,
 probe:suspend ()->Boolean, lost:(Boolean,Exception?)->Unit, online:suspend ()->Unit,
 pause:(suspend (Long)->Unit)?=null,
 prepare:(suspend ()->Boolean)?=null,
 facts:()->PathFacts={PathFacts()},
 retryPause:(suspend (Long)->Unit)?=null,
 action:(Recovery.Action)->Unit={}
){
 suspend fun waitFor(ms:Long){if(pause==null)delay(ms) else pause(ms)}
 block()
 // The optional isolated stage is consumed once, even on failure. Only a
 // fresh gateway response permits a handover directly to the split profile.
 var initialSplit=false
 if(prepare!=null){
  val verified=try{prepare()}catch(e:CancellationException){throw e}catch(_:Exception){false}
  currentCoroutineContext().ensureActive()
  if(!verified)block()
  initialSplit=verified && split
 }
 var ready=false
 var partial=false
 var misses=0
 var connected=false
 val recovery=Recovery()
 while(true){
  currentCoroutineContext().ensureActive()
  var failure:Exception?=null
  val success=try{
   if(!ready){
    partial=initialSplit
    initialSplit=false
    open(partial)
    ready=true
    waitFor(if(partial)350 else 200)
   }
   if(!probe())false
   else if(split && !partial){
    partial=true
    open(true)
    // Let Android publish the new per-app network before its first check.
    waitFor(350L + 250L*minOf(misses,4))
    probe()
   }else true
  }catch(e:CancellationException){throw e}
  catch(e:EmptySelection){throw e}
  catch(e:Exception){failure=e;false}
  currentCoroutineContext().ensureActive()
  if(success){
   misses=0
   recovery.clear()
   connected=true
   online()
  }else{
   val wasPartial=partial
   val evidence=facts()
   val next=recovery.decide(partial,ready,connected,failure,evidence)
   if(next==Recovery.Action.GUARD){
    block()
    partial=false
    ready=false
   }
   action(next)
   if(next==Recovery.Action.WAKE)continue
   connected=false
   misses=minOf(misses+1,1000)
   lost(wasPartial,failure)
   // Avoid an interface churn loop on unsuccessful split handovers.
   val retryDelay=when{
    evidence.absent->15000L
    evidence.slept && misses==1->50L
    wasPartial && misses>1->minOf(8000L,misses*1000L)
    misses==1->250L
    misses>=10->3000L
    else->1500L
   }
   if(retryPause==null)waitFor(retryDelay) else retryPause(retryDelay)
   continue
  }
  waitFor(1500)
 }
}
