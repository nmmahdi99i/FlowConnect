# Keep Xray / Go / libv2ray native bindings and JNI callbacks
-keep class libv2ray.** { *; }
-keep interface libv2ray.** { *; }
-keep class go.** { *; }
-keep interface go.** { *; }
-keep class * implements libv2ray.CoreCallbackHandler { *; }
-keep class * implements libv2ray.ProcessFinder { *; }
-dontwarn libv2ray.**
-dontwarn go.**

# Keep Room entities, DAOs, Converters, and data models
-keep class com.flowconnect.vpn.data.model.** { *; }
-keep class com.flowconnect.vpn.data.local.entity.** { *; }
-keep class com.flowconnect.vpn.data.local.Converters { *; }
-keep class * extends androidx.room.RoomDatabase { *; }

# Keep Gson reflection / TypeToken & OkHttp / Coroutines clean
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes Exceptions
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
