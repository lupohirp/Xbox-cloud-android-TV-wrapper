# ProGuard / R8 rules for Xbox Cloud TV WebView wrapper
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
