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
 private val start=java.util.concurrent.atomic.AtomicLong(-1)
 private val accepted=java.util.concurrent.atomic.AtomicBoolean(false)
 fun begin(now:Long){start.compareAndSet(-1,now)}
 fun reply(ok:Boolean):Boolean{
  if(!ok)return false
  val t=clock()
  val since=start.get()
  if(since<0 || t-since !in 0L until 1500L)return false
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

internal suspend fun superviseLink(
 split:Boolean, block:suspend ()->Unit, open:suspend (Boolean)->Unit,
 probe:suspend ()->Boolean, lost:(Boolean,Exception?)->Unit, online:suspend ()->Unit,
 pause:suspend (Long)->Unit={delay(it)},
 prepare:(suspend ()->Boolean)?=null
){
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
 while(true){
  currentCoroutineContext().ensureActive()
  var failure:Exception?=null
  val success=try{
   if(!ready){
    partial=initialSplit
    initialSplit=false
    open(partial)
    ready=true
    pause(if(partial)350 else 200)
   }
   if(!probe())false
   else if(split && !partial){
    partial=true
    open(true)
    // Let Android publish the new per-app network before its first check.
    pause(350L + 250L*minOf(misses,4))
    probe()
   }else true
  }catch(e:CancellationException){throw e}
  catch(e:EmptySelection){throw e}
  catch(e:Exception){failure=e;false}
  currentCoroutineContext().ensureActive()
  if(success){
   misses=0
   connected=true
   online()
  }else{
   misses++
   val wasPartial=partial
   // On the very first split failure take over ALL routes before reporting loss.
   if(connected || partial || !ready || misses%4==0){
    block()
    partial=false
    ready=false
   }
   connected=false
   lost(wasPartial,failure)
  }
  pause(1500)
 }
}
