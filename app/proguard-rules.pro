# The WebView finds the JavaScript bridge by reflection.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.iqbalhub.serverkit.bridge.ServerkitBridge { *; }

# NanoHTTPD uses reflection-free code, but keep its public API and silence optional-class warnings.
-keep class fi.iki.elonen.** { *; }
-dontwarn fi.iki.elonen.**
-dontwarn javax.**

# Chaquopy (embedded Python) calls into these by reflection.
-keep class com.chaquo.python.** { *; }
-dontwarn com.chaquo.python.**

# FFmpegKit is only called from Python, which R8 cannot see. Without this it is removed from release builds.
-keep class com.arthenica.ffmpegkit.** { *; }
-dontwarn com.arthenica.ffmpegkit.**
