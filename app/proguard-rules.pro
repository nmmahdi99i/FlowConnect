# Keep Xray / Go / libv2ray native bindings
-keep class libv2ray.** { *; }
-keep class go.** { *; }
-dontwarn libv2ray.**
-dontwarn go.**

# Keep Gson models and Room entities
-keep class com.flowconnect.vpn.data.model.** { *; }
-keep class com.flowconnect.vpn.data.local.entity.** { *; }

# Keep OkHttp / Coroutines / Gson TypeToken clean
-dontwarn okhttp3.**
-dontwarn okio.**
-keepattributes Signature
-keepattributes *Annotation*
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken
