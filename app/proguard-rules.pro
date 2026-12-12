-keepattributes *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class com.snagly.app.data.BackgroundWebSniffer$* {
    <methods>;
}
-keep class com.snagly.app.data.db.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
