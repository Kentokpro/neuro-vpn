package ice.vpn

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class TraceTest{
 private val app get()=RuntimeEnvironment.getApplication()
 private val name="trace-test.sqlite"
 private val now=System.currentTimeMillis()
 private fun row(id:Long,t:Long=now)=checkNotNull(
  traceFields(t,2,16,id,32,32,Long.MAX_VALUE,Long.MAX_VALUE,Long.MAX_VALUE))
 private fun rows(n:Int)=List(n){row(it.toLong()+1)}
 @After fun clean(){
  android.database.sqlite.SQLiteDatabase.deleteDatabase(File(app.noBackupFilesDir,name))
 }
 @Test fun exactIntegersAndServerLimit(){
  TraceSpool(app,name).use{db->
   db.append(List(65){row(Long.MAX_VALUE-it)},now)
   val batch=checkNotNull(db.batch(now))
   val wire=batch.body().toString()
   assertTrue(wire.toByteArray().size<=16384)
   val decoded=JSONObject(wire).getJSONArray("rows")
   assertEquals(64,decoded.length())
   val first=decoded.getJSONArray(0)
   assertEquals(10,first.length())
   assertEquals(Long.MAX_VALUE,first.getLong(4))
   assertEquals(86400000L,first.getLong(7))
   assertEquals(BuildConfig.VERSION_CODE,first.getInt(1))
   assertEquals(Long.MAX_VALUE-63,decoded.getJSONArray(63).getLong(4))
   db.acknowledge(batch,"ok".toByteArray())
   val tail=checkNotNull(db.batch(now))
   assertEquals(1,tail.rows.length())
   assertEquals(Long.MAX_VALUE-64,tail.rows.getJSONArray(0).getLong(4))
  }
 }
 @Test fun noDeletionUntilConfirmedEvenAcrossReopen(){
  TraceSpool(app,name).use{db->
   db.append(rows(4),now)
   val batch=checkNotNull(db.batch(now))
   assertTrue(runCatching{db.acknowledge(batch,"error".toByteArray())}.isFailure)
  }
  TraceSpool(app,name).use{db->
   val old=checkNotNull(db.batch(now))
   assertEquals(4,old.rows.length())
   db.append(listOf(row(5)),now)
   db.acknowledge(old,"ok".toByteArray())
   val next=checkNotNull(db.batch(now))
   assertEquals(1,next.rows.length())
   assertEquals(5L,next.rows.getJSONArray(0).getLong(4))
   db.acknowledge(next,"ok".toByteArray())
   assertNull(db.batch(now))
   db.append(listOf(row(6)),now)
   db.acknowledge(old,"ok".toByteArray())
   assertEquals(6L,checkNotNull(db.batch(now)).rows.getJSONArray(0).getLong(4))
  }
 }
 @Test fun retentionAndStorageCap(){
  TraceSpool(app,name,3).use{db->
   db.append(rows(5),now)
   val batch=checkNotNull(db.batch(now))
   assertEquals(3,batch.rows.length())
   assertEquals(3L,batch.rows.getJSONArray(0).getLong(4))
   db.append(listOf(row(6,now-RETENTION),row(7,now+60001)),now)
   assertEquals(now,checkNotNull(db.oldest()))
   assertEquals(3,checkNotNull(db.batch(now+RETENTION-1)).rows.length())
   db.prune(now+RETENTION)
   assertNull(db.oldest())
   assertNull(db.batch(now+RETENTION))
  }
 }
 @Test fun validationAndSessionPrivacy(){
  assertNull(traceFields(now,3,1,1,0,0,0,0,0))
  assertNull(traceFields(now,1,0,1,0,0,0,0,0))
  assertNull(traceFields(now,1,1,-1,0,0,0,0,0))
  assertNull(traceFields(now,1,1,1,0,33,0,0,0))
  for(m in 0..2)assertNotNull(traceFields(now,m,1,0,0,0,0,0,0))
  assertEquals(setOf(Phase.ON,Phase.OFF,Phase.ERROR),Phase.values().filter{it.canUploadTrace()}.toSet())
 }
}
