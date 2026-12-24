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

// Race a second tunnel-bound request only while the original is still pending.
// A failed primary is final. No retry window during which excluded apps can
// keep bypassing the tunnel after a detected failure.
internal suspend fun probeLink(
 waitMs:Long=450, rescued:()->Unit={}, checkLink:suspend ()->Boolean
):Boolean=supervisorScope{
 val first=async{checkLink()}
 try{
  val fast=withTimeoutOrNull(waitMs){first.await()}
  if(fast!=null)return@supervisorScope fast
  if(first.isCompleted)return@supervisorScope first.await()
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

internal suspend fun superviseLink(
 split:Boolean, block:suspend ()->Unit, open:suspend (Boolean)->Unit,
 probe:suspend ()->Boolean, lost:(Boolean,Exception?)->Unit, online:suspend ()->Unit,
 pause:suspend (Long)->Unit={delay(it)}
){
 block()
 var ready=false
 var partial=false
 var misses=0
 var connected=false
 while(true){
  currentCoroutineContext().ensureActive()
  var failure:Exception?=null
  val success=try{
   if(!ready){
    open(false)
    ready=true
    pause(200)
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
