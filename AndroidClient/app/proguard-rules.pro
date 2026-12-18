# --- WebRTC (JNI looks classes/methods up by name) ---
-keep class org.webrtc.** { *; }
-keep class io.getstream.webrtc.** { *; }
-dontwarn org.webrtc.**

# --- kotlinx.serialization ---
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.clouddesk.android.**$$serializer { *; }
-keepclassmembers class com.clouddesk.android.** {
    *** Companion;
}
-keepclasseswithmembers class com.clouddesk.android.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# --- OkHttp / Okio ---
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Strip verbose/debug logging from release builds (we never log secrets, but keep logs quiet anyway).
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
