package ice.vpn

import android.net.Network
import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom
import kotlinx.coroutines.*

private val random=SecureRandom()

// The socket is bound to the selected VPN before connect. There is no direct
// fallback. WireGuard authenticates the peer; the nonce correlates one response.
internal fun traceId():Long=(random.nextLong() and Long.MAX_VALUE).coerceAtLeast(1)

// Trace kinds: 1 send, 2 UDP result, 3 HTTPS result, 4 round, 5 network,
// 6 guard/open/reuse, 7 counters, 8 handshake, 9 cycle, 10 route change.
// IDs are ephemeral and independent of the private, never-logged nonce.
// A timed-out socket may observe late echoes for diagnostics only. It
// cannot transmit or confirm a round. Bound both the lifetime and count.
internal class ReplyTail{
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private val sockets=mutableSetOf<DatagramSocket>()
 private var closed=false
 @Synchronized fun watch(socket:DatagramSocket,nonce:ByteArray,sent:Map<Long,Long>,
  clock:()->Long,onLate:(Long,Long)->Unit):Boolean{
  if(closed || sockets.size>=4 || sent.isEmpty())return false
  val pending=sent.toMutableMap()
  val end=clock()+2500
  sockets.add(socket)
  scope.launch{
   try{
    val data=ByteArray(29)
    while(isActive && pending.isNotEmpty()){
     val remaining=end-clock()
     if(remaining<=0)break
     socket.soTimeout=remaining.coerceIn(1,2500).toInt()
     val reply=DatagramPacket(data,data.size)
     socket.receive(reply)
     val now=clock()
     if(now>end || reply.length!=28 || !data.copyOfRange(0,4).contentEquals("NVA2".toByteArray()) ||
        !nonce.indices.all{data[12+it]==nonce[it]})continue
     val id=java.nio.ByteBuffer.wrap(data,4,8).long
     val at=pending.remove(id)?:continue
     onLate(id,now-at)
    }
   }catch(_:java.io.IOException){}
   finally{
    socket.close()
    synchronized(this@ReplyTail){sockets.remove(socket)}
   }
  }
  return true
 }
 @Synchronized fun close(){
  closed=true
  sockets.toList().forEach{it.close()}
  sockets.clear()
  scope.cancel()
 }
}

internal class PacketAudit(val trace:Trace,val stage:Int,val checkId:Long){
 fun sent(id:Long,budget:Int,stamp:Long)=trace.log(1,id,stage,detail1=checkId,detail2=budget.toLong(),stamp=stamp)
 fun end(id:Long,result:Int,took:Long)=trace.log(2,id,stage,result,took,checkId)
}
internal fun tunnelCheck(network:Network,budget:Int,round:ProbeRound?,audit:PacketAudit,ensureActive:()->Unit):Boolean =
 checkDatagram(InetSocketAddress("10.77.0.1",BuildConfig.API_PORT),
  {network.bindSocket(it)}, {SystemClock.elapsedRealtime()},budget,round,audit,ensureActive)

internal fun checkDatagram(target:InetSocketAddress,bind:(DatagramSocket)->Unit,
 clock:()->Long,budget:Int=1500,round:ProbeRound?=null,audit:PacketAudit?=null,ensureActive:()->Unit={}):Boolean {
 val nonce=ByteArray(16).also{random.nextBytes(it)}
 val header=if(audit==null)"NVQ1" else "NVQ2"
 val size=if(audit==null)20 else 28
 val buffer=ByteArray(size+1)
 val start=clock()
 round?.begin(start)
 // Each transmission has its own ID. Accept replies to earlier sends
 // on this socket only inside the same fresh, network-bound round.
 val pending=mutableMapOf<Long,Long>()
 var terminal=3 // cancelled / other transport won
 val socket=DatagramSocket()
 try{
   bind(socket)
   socket.connect(target)
   for(limit in intArrayOf(budget/4,budget*3/5,budget*21/25,budget)){
    if(clock()-start>=limit)continue
    val id=if(audit==null)0L else traceId()
    val request=java.nio.ByteBuffer.allocate(size).put(header.toByteArray()).apply{
     if(audit!=null)putLong(id)
    }.put(nonce).array()
    val packet=DatagramPacket(request,request.size,target)
    ensureActive()
    val at=clock()
    if(at-start>=budget)break
    val stamp=System.currentTimeMillis()
    try{socket.send(packet)}catch(e:java.io.IOException){
     audit?.end(id,5,clock()-at)
     throw e
    }
    pending[id]=at
    audit?.sent(id,budget,stamp)
    while(true){
     val remaining=limit-(clock()-start)
     if(remaining<=0)break
     socket.soTimeout=remaining.toInt()
     val reply=DatagramPacket(buffer,buffer.size)
     try{socket.receive(reply)}catch(_:SocketTimeoutException){break}
     val now=clock()
     if(reply.length!=size || buffer[0]!=78.toByte() || buffer[1]!=86.toByte() ||
        buffer[2]!=65.toByte() || buffer[3]!=request[3] ||
        !nonce.indices.all{buffer[it+size-16]==nonce[it]})continue
     val response=if(audit==null)0L else java.nio.ByteBuffer.wrap(buffer,4,8).long
     val issued=pending.remove(response)?:continue
     val late=now-start>=budget
     val ok=!late && (round?.reply(true)?:true)
     audit?.end(response,if(ok)1 else 2,now-issued)
     if(!ok)throw SocketTimeoutException()
     return true
    }
   }
   throw SocketTimeoutException()
 }catch(e:SocketTimeoutException){terminal=4;throw e}
 catch(e:java.io.IOException){terminal=5;throw e}
 finally{
  var retained=false
  try{
   if(audit!=null){
    for((id,at) in pending)audit.end(id,terminal,clock()-at)
    if(terminal==4)retained=audit.trace.tail.watch(socket,nonce,pending,clock){id,ms->audit.end(id,2,ms)}
   }
  }finally{if(!retained)socket.close()}
 }
}

// Never consult the public endpoint or the system default route here.
internal fun tunnelHttps(network:Network):Boolean{
 val url=java.net.URL("https://10.77.0.1:${BuildConfig.API_PORT}/ping")
 val c=network.openConnection(url) as javax.net.ssl.HttpsURLConnection
 return try{
  c.sslSocketFactory=pinned
  c.instanceFollowRedirects=false
  c.useCaches=false
  c.connectTimeout=850
  c.readTimeout=850
  c.setRequestProperty("Connection","close")
  c.responseCode==200 && c.inputStream.use{it.read()=='o'.code && it.read()=='k'.code && it.read()==-1}
 }finally{c.disconnect()}
}
