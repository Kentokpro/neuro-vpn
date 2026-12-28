package ice.vpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import com.wireguard.android.backend.GoBackend
import com.wireguard.config.Config

// Keep the previous interface alive until Android accepts its replacement.
// Use the pinned WireGuard Android AAR's native bridge (release shrinking is off).
internal fun allowedDestinations(measuring:Boolean)=
 if(measuring)"10.77.0.1/32" else "0.0.0.0/0, ::/0"

internal data class Traffic(val first:Long,val second:Long,val handshake:Long)
internal class Tunnel(private val service:VpnService,private val routes:Routes) {
 private var handle=-1
 private var guard:ParcelFileDescriptor?=null
 private val keys=service.device()
 private val ip=keys.getString("ip")
 // Do not request a startup keepalive before protect(). The in-tunnel
 // heartbeat supplies regular traffic even when applications are idle.
 private fun config(measuring:Boolean)=Config.parse("""
 [Interface]
 Address = $ip/32
 PrivateKey = ${keys.getString("key")}
 [Peer]
 PublicKey = ${keys.getString("server")}
 Endpoint = ${BuildConfig.HOST}:${BuildConfig.WG_PORT}
 AllowedIPs = ${allowedDestinations(measuring)}
 """.trimIndent().byteInputStream()).toWgUserspaceString()
 private fun native(name:String,vararg args:Any):Any? {
  val method=GoBackend::class.java.declaredMethods.single {it.name==name}
  method.isAccessible=true
  return method.invoke(null,*args)
 }
 private fun builder(split:Boolean):VpnService.Builder {
  val b=service.Builder().setSession("neuro-vpn").setMtu(1280).addAddress(ip,32)
    .addRoute("0.0.0.0",0).addRoute("::",0).addDnsServer("1.1.1.1").addDnsServer("1.0.0.1").setBlocking(true)
  if(split)routes.configure(service.packageName,{b.addAllowedApplication(it)},{b.addDisallowedApplication(it)})
  return b
 }
 fun block(){
  val fd=checkNotNull(builder(false).establish())
  try{close()}finally{guard=fd}
 }
 fun open(split:Boolean,measuring:Boolean=false) {
  // Android captures both default routes, including apps normally excluded.
  // During measurement WireGuard only has a peer for the internal gateway.
  require(!measuring || !split)
  val config=config(measuring)
  GoBackend(service)
  val fd=checkNotNull(builder(split).establish())
  fd.use{
   val backup=ParcelFileDescriptor.dup(fd.fileDescriptor)
   try{close()}finally{guard=backup}
   handle=native("wgTurnOn","neuro",fd.detachFd(),config) as Int
  }
  check(handle>=0)
  check(service.protect(native("wgGetSocketV4",handle) as Int))
  val v6=native("wgGetSocketV6",handle) as Int
  if(v6>=0)check(service.protect(v6))
 }
 fun counters():Traffic{
  val data=native("wgGetConfig",handle) as? String ?: return Traffic(0,0,0)
  fun value(k:String)=data.lineSequence().firstOrNull{it.startsWith("$k=")}?.substringAfter("=")?.toLongOrNull()?:0L
  return Traffic(value("rx_bytes"),value("tx_bytes"),value("last_handshake_time_sec"))
 }
 fun close(){
  val old=handle
  handle=-1
  val fd=guard
  guard=null
  try{if(old>=0)native("wgTurnOff",old)}finally{fd?.close()}
 }
}
