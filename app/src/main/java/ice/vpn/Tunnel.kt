package ice.vpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import com.wireguard.android.backend.GoBackend
import com.wireguard.config.Config

// Keep the previous interface alive until Android accepts its replacement.
// Use the pinned WireGuard Android AAR's native bridge (release shrinking is off).
class Tunnel(private val service:VpnService) {
 private var handle=-1
 private var guard:ParcelFileDescriptor?=null
 private val keys=service.device()
 private val ip=keys.getString("ip")
 private val config=Config.parse("""
 [Interface]
 Address = $ip/32
 PrivateKey = ${keys.getString("key")}
 [Peer]
 PublicKey = ${keys.getString("server")}
 Endpoint = ${BuildConfig.HOST}:51820
 AllowedIPs = 0.0.0.0/0, ::/0
 PersistentKeepalive = 20
 """.trimIndent().byteInputStream()).toWgUserspaceString()
 private fun native(name:String,vararg args:Any):Any? {
  val method=GoBackend::class.java.declaredMethods.single {it.name==name}
  method.isAccessible=true
  return method.invoke(null,*args)
 }
 private fun builder(split:Boolean):VpnService.Builder {
  val b=service.Builder().setSession("neuro-vpn").setMtu(1280).addAddress(ip,32)
    .addRoute("0.0.0.0",0).addRoute("::",0).addDnsServer("1.1.1.1").addDnsServer("1.0.0.1").setBlocking(true)
  val selected=service.p.getStringSet("apps",emptySet()).orEmpty()-service.packageName
  if(split)when(service.p.getInt("mode",0)){
   1->{b.addAllowedApplication(service.packageName); selected.forEach{runCatching{b.addAllowedApplication(it)}}}
   2->selected.forEach{runCatching{b.addDisallowedApplication(it)}}
  }
  return b
 }
 fun block(){
  val fd=checkNotNull(builder(false).establish())
  close()
  guard=fd
 }
 fun open(split:Boolean) {
  GoBackend(service)
  val fd=checkNotNull(builder(split).establish())
  val backup=ParcelFileDescriptor.dup(fd.fileDescriptor)
  close()
  guard=backup
  handle=native("wgTurnOn","neuro",fd.detachFd(),config) as Int
  check(handle>=0)
  check(service.protect(native("wgGetSocketV4",handle) as Int))
  val v6=native("wgGetSocketV6",handle) as Int
  if(v6>=0)check(service.protect(v6))
 }
 fun counters():Pair<Long,Long>{
  val data=native("wgGetConfig",handle) as? String ?: return 0L to 0L
  fun value(k:String)=data.lineSequence().firstOrNull{it.startsWith("$k=")}?.substringAfter("=")?.toLongOrNull()?:0L
  return value("rx_bytes") to value("tx_bytes")
 }
 fun close(){
  if(handle>=0)native("wgTurnOff",handle)
  handle=-1
  guard?.close()
  guard=null
 }
}
