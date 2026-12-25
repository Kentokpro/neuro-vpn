plugins {
 id("com.android.application") version "8.9.2"
 id("org.jetbrains.kotlin.android") version "2.1.21"
 id("org.jetbrains.kotlin.plugin.compose") version "2.1.21"
}
fun requiredPort(name: String): Int {
 val value = providers.environmentVariable(name).orNull
 require(value != null && value.matches(Regex("[1-9][0-9]{0,4}")) && value.toInt() in 1024..65535) {
  "Missing or invalid port configuration for $name"
 }
 return value.toInt()
}

val wgPort = requiredPort("ICE_WG_PORT")
val apiPort = requiredPort("ICE_API_PORT")
require(wgPort != apiPort) { "Select distinct VPN and API ports" }

android {
 namespace="ice.vpn"
 compileSdk=35
 defaultConfig {
  applicationId="app.neurovpn.client"
  minSdk=29
  targetSdk=35
  versionCode=16
  versionName="1.1.14"
  buildConfigField("int","WG_PORT",wgPort.toString())
  buildConfigField("int","API_PORT",apiPort.toString())
  buildConfigField("String","HOST","\""+requireNotNull(System.getenv("ICE_HOST"))+"\"")
  buildConfigField("String","CERT","\""+requireNotNull(System.getenv("ICE_CERT"))+"\"")
 }
 buildFeatures { compose=true; buildConfig=true }
 testOptions { unitTests.isIncludeAndroidResources = true }
 compileOptions { sourceCompatibility=JavaVersion.VERSION_17; targetCompatibility=JavaVersion.VERSION_17 }
}
dependencies {
 testImplementation("junit:junit:4.13.2")
 testImplementation("org.robolectric:robolectric:4.15.1")
 implementation("com.wireguard.android:tunnel:1.0.20260102")
 implementation("androidx.activity:activity-compose:1.10.1")
 implementation(platform("androidx.compose:compose-bom:2025.05.01"))
 implementation("androidx.compose.material3:material3")
 implementation("androidx.core:core-ktx:1.16.0")
 implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
