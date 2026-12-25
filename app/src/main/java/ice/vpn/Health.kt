package ice.vpn

import android.net.Network
import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom

private val random=SecureRandom()

// The socket is bound to the selected VPN before connect. There is no direct
// fallback. WireGuard authenticates the peer; the nonce correlates one response.
internal fun tunnelCheck(network:Network,budget:Int=1500,round:ProbeRound?=null,ensureActive:()->Unit):Boolean =
 checkDatagram(InetSocketAddress("10.77.0.1",BuildConfig.API_PORT),
  {network.bindSocket(it)}, {SystemClock.elapsedRealtime()},budget,round,ensureActive)

internal fun checkDatagram(target:InetSocketAddress,bind:(DatagramSocket)->Unit,
 clock:()->Long,budget:Int=1500,round:ProbeRound?=null,ensureActive:()->Unit={}):Boolean {
 val nonce=ByteArray(16).also{random.nextBytes(it)}
 val request="NVQ1".toByteArray()+nonce
 val expected="NVA1".toByteArray()+nonce
 val buffer=ByteArray(expected.size+1)
 val start=clock()
 round?.begin(start)
 DatagramSocket().use{socket->
  bind(socket)
  socket.connect(target)
  val packet=DatagramPacket(request,request.size,target)
  // A second socket follows at 450 ms. Stagger sends inside the original
  // deadline, so losing a short burst does not mean losing the tunnel.
  // A final resend on the primary socket does not depend on the spare
  // socket getting scheduled on time. Never move the absolute deadline.
  for(limit in intArrayOf(budget/4,budget*3/5,budget*21/25,budget)){
   if(clock()-start>=limit)continue
   ensureActive()
   socket.send(packet)
   while(true){
    val remaining=limit-(clock()-start)
    if(remaining<=0)break
    socket.soTimeout=remaining.toInt()
    val reply=DatagramPacket(buffer,buffer.size)
    try{socket.receive(reply)}catch(_:SocketTimeoutException){break}
    if(clock()-start>=budget)throw SocketTimeoutException()
    if(reply.length==expected.size && expected.indices.all{buffer[it]==expected[it]})return round?.reply(true)?:true
   }
  }
  throw SocketTimeoutException()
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
