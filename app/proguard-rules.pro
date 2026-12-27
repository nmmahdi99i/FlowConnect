# Keep Xray / Go / libv2ray / tun2socks / hev native bindings and JNI callbacks
-keep class libv2ray.** { *; }
-keep interface libv2ray.** { *; }
-keep class go.** { *; }
-keep interface go.** { *; }
-keep class tun2socks.** { *; }
-keep class hev.** { *; }
-keep class * implements libv2ray.CoreCallbackHandler { *; }
-keep class * implements libv2ray.ProcessFinder { *; }
-keepclassmembers class * {
    native <methods>;
}
-dontwarn libv2ray.**
-dontwarn go.**
-dontwarn tun2socks.**
-dontwarn hev.**

# Keep Room entities, DAOs, Converters, Preferences, URI/Xray config models
-keep class com.flowconnect.vpn.data.model.** { *; }
-keep class com.flowconnect.vpn.data.local.entity.** { *; }
-keep class com.flowconnect.vpn.data.local.dao.** { *; }
-keep class com.flowconnect.vpn.data.local.Converters { *; }
-keep class com.flowconnect.vpn.data.preferences.UserSettings { *; }
-keep class com.flowconnect.vpn.updater.ParsedProxyUri { *; }
-keep class com.flowconnect.vpn.vpn.XrayConfigGenerator { *; }
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class org.json.** { *; }

# Keep Gson reflection / TypeToken, OkHttp, and Coroutines
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes Exceptions
-keep class com.google.gson.** { *; }
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-keep class okio.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
