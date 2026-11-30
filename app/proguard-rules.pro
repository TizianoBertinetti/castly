# Reglas de ProGuard/R8 del build release.

# Room: entidades y DAOs
-keep class com.personal.castly.data.db.** { *; }
-keep class androidx.room.** { *; }

# Interfaz JS del WebView (AndroidBridge): R8 no ve que la llama JavaScript
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**

# S-6: los Log de depuración (URLs con tokens, headers del TV) no van en el release; los de error y aviso sí
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
