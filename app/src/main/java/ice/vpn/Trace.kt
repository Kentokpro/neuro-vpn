package ice.vpn

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject

// One format for the entire session. No strings, addresses, keys or packet bodies.
internal class Trace(private val app:Context,private val mode:Int){
 val tail=ReplyTail()
 init{TracePump.offer(app.applicationContext,null,false)}
 fun log(kind:Int,id:Long=0,stage:Int=0,result:Int=0,duration:Long=0,
         detail1:Long=0,detail2:Long=0,stamp:Long=System.currentTimeMillis()){
  val row=traceFields(stamp,mode,kind,id,stage,result,duration,detail1,detail2)?:return
  TracePump.offer(app.applicationContext,row,false)
 }
 // Never join an upload from the VPN service, including manual shutdown.
 fun close(){tail.close();TracePump.offer(app.applicationContext,null,true)}
}

internal fun traceFields(stamp:Long,mode:Int,kind:Int,id:Long,stage:Int,result:Int,
                         duration:Long,detail1:Long,detail2:Long):LongArray?{
 if(stamp<=0 || mode !in 0..2 || kind !in 1..16 || id<0 ||
    stage !in 0..32 || result !in 0..32 || detail1<0 || detail2<0)return null
 return longArrayOf(stamp,BuildConfig.VERSION_CODE.toLong(),mode.toLong(),kind.toLong(),id,
  stage.toLong(),result.toLong(),duration.coerceIn(0L,86400000L),detail1,detail2)
}

internal class TraceBatch(val last:Long,val rows:JSONArray){
 fun body()=JSONObject().put("rows",rows)
}

// The sequence is local, monotonic even across an empty queue, and never sent.
internal class TraceSpool(app:Context,name:String="probe_queue.sqlite",private val limit:Int=250000):
 SQLiteOpenHelper(app,File(app.noBackupFilesDir,name).absolutePath,null,1){
 override fun onConfigure(db:SQLiteDatabase){
  db.rawQuery("PRAGMA secure_delete=ON",null).use{it.moveToFirst()}
 }
 override fun onCreate(db:SQLiteDatabase){
  db.execSQL("""CREATE TABLE pending(seq INTEGER PRIMARY KEY AUTOINCREMENT,
   stamp INTEGER,version INTEGER,mode INTEGER,kind INTEGER,request_id INTEGER,
   stage INTEGER,result INTEGER,duration INTEGER,detail1 INTEGER,detail2 INTEGER)""")
  db.execSQL("CREATE INDEX expiry ON pending(stamp)")
 }
 override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int)=error("Unknown trace schema")

 fun prune(now:Long){
  writableDatabase.delete("pending","stamp<=? OR stamp>?",
   arrayOf((now-RETENTION).toString(),(now+60000).toString()))
 }

 fun append(rows:List<LongArray>,now:Long){
  val db=writableDatabase
  db.beginTransaction()
  try{
   prune(now)
   if(rows.isNotEmpty()){
    db.compileStatement("INSERT INTO pending VALUES(NULL,?,?,?,?,?,?,?,?,?,?)").use{statement->
     for(row in rows){
      if(row.size!=10 || row[0]<=now-RETENTION || row[0]>now+60000)continue
      for(i in row.indices)statement.bindLong(i+1,row[i])
      statement.executeInsert()
     }
    }
    // A long offline period may fill the spool. Discard oldest records first.
    db.execSQL("DELETE FROM pending WHERE seq <= (SELECT max(seq) FROM pending) - ?",
     arrayOf<Any>(limit))
   }
   db.setTransactionSuccessful()
  }finally{db.endTransaction()}
 }

 fun oldest():Long?=readableDatabase.rawQuery("SELECT min(stamp) FROM pending",null).use{
  if(it.moveToFirst() && !it.isNull(0))it.getLong(0) else null
 }

 fun batch(now:Long):TraceBatch?{
  prune(now)
  val rows=JSONArray()
  var last=0L
  readableDatabase.rawQuery("SELECT * FROM pending ORDER BY seq LIMIT 64",null).use{c->
   while(c.moveToNext()){
    last=c.getLong(0)
    val row=JSONArray()
    for(i in 1..10)row.put(c.getLong(i))
    rows.put(row)
   }
  }
  return if(rows.length()==0)null else TraceBatch(last,rows)
 }

 fun acknowledge(batch:TraceBatch,response:ByteArray){
  check(response.contentEquals("ok".toByteArray()))
  writableDatabase.delete("pending","seq<=?",arrayOf(batch.last.toString()))
 }
}

internal fun Phase.canUploadTrace()=this==Phase.ON || canEdit

// Serial database access, independent of the regular event queue. A blocking
// HTTPS operation always runs outside this dispatcher so logging can continue.
private object TracePump{
 private data class Message(val app:Context,val row:LongArray?,val flush:Boolean)
 private val inbox=Channel<Message>(2048,BufferOverflow.DROP_OLDEST)
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO.limitedParallelism(1))
 private lateinit var spool:TraceSpool
 private var cleanup:Job?=null
 private var timer:Job?=null
 private var uploading=false

 init{
  scope.launch{
   for(first in inbox){
    val rows=ArrayList<LongArray>()
    var flush=first.flush
    first.row?.let{rows.add(it)}
    if(!flush)delay(1000)
    while(rows.size<256){
     val item=inbox.tryReceive().getOrNull()?:break
     flush=flush || item.flush
     item.row?.let{rows.add(it)}
    }
    try{
     if(!::spool.isInitialized)spool=TraceSpool(first.app)
     spool.append(rows,System.currentTimeMillis())
     cleanupWhenIdle()
     if(flush)timer?.cancel()
     schedule(first.app,if(flush)500L else 30000L)
    }catch(e:CancellationException){throw e}
    catch(_:Exception){/* Diagnostic failures must not stop the VPN. */}
   }
  }
 }

 fun offer(app:Context,row:LongArray?,flush:Boolean){
  inbox.trySend(Message(app,row,flush))
 }

 private fun cleanupWhenIdle(){
  if(cleanup?.isActive==true)return
  cleanup=scope.launch{
   while(isActive){
    try{
     val stamp=spool.oldest()?:return@launch
     delay((stamp+RETENTION-System.currentTimeMillis()).coerceIn(1000L,86400000L))
     spool.prune(System.currentTimeMillis())
    }catch(e:CancellationException){throw e}
    catch(_:Exception){delay(60000)}
   }
  }
 }

 private fun schedule(app:Context,wait:Long){
  if(uploading || timer?.isActive==true)return
  timer=scope.launch{
   delay(wait)
   timer=null
   uploading=true
   var next=5000L
   try{
    // Bound a single upload burst after an extended offline period.
    repeat(8){
     if(!Live.state.canUploadTrace()){next=30000L;return@launch}
     val batch=spool.batch(System.currentTimeMillis())?:return@launch
     val response=withContext(Dispatchers.IO){
      val token=app.device().getString("token")
      check(Live.state.canUploadTrace())
      api("traces",batch.body(),token)
     }
     spool.acknowledge(batch,response)
     if(batch.rows.length()<64){next=30000L;return@launch}
    }
   }catch(e:CancellationException){throw e}
   catch(_:Exception){next=60000L}
   finally{
    uploading=false
    if(runCatching{spool.oldest()!=null}.getOrDefault(true))schedule(app,next)
   }
  }
 }
}
