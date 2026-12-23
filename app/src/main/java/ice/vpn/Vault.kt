package ice.vpn

import android.content.*
import android.security.keystore.*
import android.util.Base64
import com.wireguard.crypto.KeyPair
import java.net.URL
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.*
import org.json.JSONObject

val Context.p get()=getSharedPreferences("prefs",0)
private fun secret():SecretKey {
 val ks=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
 return ks.getKey("device",null) as? SecretKey ?: KeyGenerator.getInstance("AES","AndroidKeyStore").run {
  init(KeyGenParameterSpec.Builder("device",KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
    .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
  generateKey()
 }
}
private fun Context.save(data:JSONObject) {
 val cipher=Cipher.getInstance("AES/GCM/NoPadding")
 cipher.init(Cipher.ENCRYPT_MODE,secret())
 check(p.edit().putString("device",Base64.encodeToString(cipher.iv+cipher.doFinal(data.toString().toByteArray()),2)).commit())
}
fun Context.device():JSONObject {
 val buf=Base64.decode(p.getString("device",""),2)
 val cipher=Cipher.getInstance("AES/GCM/NoPadding")
 cipher.init(Cipher.DECRYPT_MODE,secret(),GCMParameterSpec(128,buf,0,12))
 return JSONObject(String(cipher.doFinal(buf,12,buf.size-12)))
}
internal val pinned by lazy {
 val cert=CertificateFactory.getInstance("X.509").generateCertificate(Base64.decode(BuildConfig.CERT,0).inputStream())
 val ks=KeyStore.getInstance("BKS").apply { load(null); setCertificateEntry("api",cert) }
 val tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
 SSLContext.getInstance("TLS").apply { init(null,tm.trustManagers,null) }.socketFactory
}
fun api(path:String,body:JSONObject?=null,auth:String?=null,network:android.net.Network?=null):ByteArray {
 val host=if(path=="ping" || Live.up) "10.77.0.1" else BuildConfig.HOST
 val url=URL("https://$host:${BuildConfig.API_PORT}/$path")
 val c=(network?.openConnection(url)?:url.openConnection()) as HttpsURLConnection
 try {
  c.sslSocketFactory=pinned
  c.instanceFollowRedirects=false
  c.setRequestProperty("Connection","close")
  c.connectTimeout=if(path=="ping")1500 else 7000
  c.readTimeout=if(path=="ping")1800 else 20000
  auth?.let{ c.setRequestProperty("Authorization",it) }
  body?.let{c.doOutput=true;c.outputStream.use{it.write(body.toString().toByteArray())}}
  check(c.responseCode==200)
  return c.inputStream.use{it.readBytes()}
 } finally { c.disconnect() }
}
fun Context.activate(code:String) {
 val k=if(p.contains("device")) device() else KeyPair().let {
  JSONObject().put("key",it.privateKey.toBase64()).put("pub",it.publicKey.toBase64()).put("token",Base64.encodeToString(java.security.SecureRandom().generateSeed(32),11)).also{save(it)}
 }
 val a=JSONObject(String(api("activate",JSONObject().put("pub",k.getString("pub")).put("code",code).put("auth",k.getString("token")))))
 save(k.put("ip",a.getString("ip")).put("server",a.getString("server")))
 check(p.edit().putBoolean("active",true).commit())
}
fun Context.version()=String(api("version",auth=device().getString("token"))).trim().toLong()
