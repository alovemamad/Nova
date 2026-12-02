# ProGuard rules for Nova VPN
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class app.novavpn.domain.model.**$$serializer { *; }
-keepclassmembers class app.novavpn.domain.model.** {
    *** Companion;
}
-keepclasseswithmembers class app.novavpn.domain.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# libbox (sing-box), gomobile runtime & hev-socks5-tunnel JNI classes
-keep class io.nekohasekai.libbox.** { *; }
-dontwarn io.nekohasekai.libbox.**
-keep class go.** { *; }
-dontwarn go.**
-keep interface app.novavpn.core.tun.LibboxBridge { *; }
-keep class * implements app.novavpn.core.tun.LibboxBridge { *; }
-keep class app.novavpn.core.tun.TypedLibboxBridge { *; }
-dontwarn app.novavpn.core.tun.TypedLibboxBridge
-keep class hev.htproxy.** { *; }
-dontwarn hev.htproxy.**

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
