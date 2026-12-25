-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# Native entry points across app and third-party JNI libraries.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Native-to-Java JNI callbacks looked up by name in C/C++/Rust.
-keepclassmembers class com.droiddeck.launcher.wayland.WaylandCompositor {
    public static void on*(...);
    static void on*(...);
    void on*(...);
}
-keepclassmembers class com.droiddeck.launcher.QuestXrActivity {
    *** onXr*(...);
}
-keepclassmembers class com.droiddeck.launcher.AndroidXrActivity {
    *** onXr*(...);
}
-keepclassmembers class com.droiddeck.launcher.stores.** {
    *** onComplete(...);
    *** onLog(...);
    *** onStatus(...);
    *** onCheck(...);
    *** onSizes(...);
    *** onProgress(...);
    *** onInstall(...);
    *** onBytes(...);
    *** onMaintenance(...);
    *** beforeReplace(...);
}
-keep interface com.droiddeck.launcher.stores.**.*Listener { *; }
-keepclassmembers class * implements com.droiddeck.launcher.stores.**.*Listener { *; }

# Reflection in SteamGridDb reads BuildConfig.SGDB_API_KEY by name.
-keep class com.droiddeck.launcher.BuildConfig {
    public static final java.lang.String SGDB_API_KEY;
}

# WebView JavaScript bridges.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Third-party JNI libraries whose native code looks up Java classes/methods by name.
-keep class org.webrtc.** { *; }
-keep class org.opencv.** { *; }
-keep class com.google.mediapipe.** { *; }
-keep class org.khronos.openxr.** { *; }
-keep class com.github.luben.zstd.** { *; }
-keep class com.termux.** { *; }

# BouncyCastle JCE provider classes looked up dynamically by KADB for RSA/X.509/SHA.
-keep class org.bouncycastle.jce.provider.BouncyCastleProvider { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.RSA$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.rsa.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.X509$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.x509.** { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA1$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA1$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA512$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA512$* { *; }

# Optional runtime dependencies referenced by third-party libraries (e.g. Commons Compress, Guava, BouncyCastle).
-dontwarn org.bouncycastle.**
-dontwarn org.apache.commons.compress.**
-dontwarn org.tukaani.xz.**
-dontwarn com.google.mediapipe.**
-dontwarn org.opencv.**
-dontwarn org.webrtc.**
-dontwarn com.google.errorprone.**
-dontwarn javax.annotation.**
-dontwarn javax.lang.model.**
-dontwarn sun.misc.Unsafe
-dontwarn java.lang.invoke.StringConcatFactory
