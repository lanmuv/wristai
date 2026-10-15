# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses, Signature, Exceptions
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.wristai.**$$serializer { *; }
-keepclassmembers class com.wristai.** {
    *** Companion;
}
-keepclasseswithmembers class com.wristai.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# QuickJS JNI 入口
-keepclasseswithmembernames class * { native <methods>; }
-keep class com.wristai.agent.js.QuickJs { *; }

# OkHttp / jsoup 可选依赖
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn com.google.re2j.**
