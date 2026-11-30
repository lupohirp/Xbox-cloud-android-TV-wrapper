# ProGuard / R8 rules for Xbox Cloud TV
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# libwebrtc: JNI looks up Java classes/methods by name.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# OkHttp optional platform integrations
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
