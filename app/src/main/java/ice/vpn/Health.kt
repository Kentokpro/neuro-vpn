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
internal fun tunnelCheck(network:Network,ensureActive:()->Unit):Boolean =
 checkDatagram(InetSocketAddress("10.77.0.1",BuildConfig.API_PORT),
  {network.bindSocket(it)}, {SystemClock.elapsedRealtime()},ensureActive=ensureActive)

internal fun checkDatagram(target:InetSocketAddress,bind:(DatagramSocket)->Unit,
 clock:()->Long,budget:Int=1500,ensureActive:()->Unit={}):Boolean {
 val nonce=ByteArray(16).also{random.nextBytes(it)}
 val request="NVQ1".toByteArray()+nonce
 val expected="NVA1".toByteArray()+nonce
 val buffer=ByteArray(expected.size+1)
 val start=clock()
 DatagramSocket().use{socket->
  bind(socket)
  socket.connect(target)
  val packet=DatagramPacket(request,request.size,target)
  // Retransmit once within the same deadline. A separate racing request starts
  // at 450 ms, so the four sends are spaced out even if one direction stalls.
  for(limit in intArrayOf(budget*3/5,budget)){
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
    if(reply.length==expected.size && expected.indices.all{buffer[it]==expected[it]})return true
   }
  }
  throw SocketTimeoutException()
 }
}
