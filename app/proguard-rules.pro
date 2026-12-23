# ProGuard & R8 Hardening Rules for MeTube
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Keep Gson serialized model classes and local storage entities
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-keep class com.metube.player.data.model.** { *; }
-keep class com.metube.player.data.local.** { <fields>; }
-keep class com.metube.player.data.network.** { <fields>; }
-keep class com.metube.player.data.local.SubscriptionCheckJobService { *; }
-keep class com.metube.player.studio.StudioExportItem { *; }
-keep class com.metube.player.studio.StudioModels* { *; }

# Strip Android Log calls in release builds
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
}

# OkHttp & Okio rules
-dontwarn okhttp3.**
-dontwarn okio.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase

# Coroutines internal factories
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}

# Android Entrypoints & Playback Service
-keep public class com.metube.player.player.VideoPlaybackService { *; }
-keep public class com.metube.player.MainActivity { *; }
-keep public class com.metube.player.MeTubeApplication { *; }

# BouncyCastle Ed25519 rules
-dontwarn org.bouncycastle.**
-keep class org.bouncycastle.crypto.signers.Ed25519Signer {
    public <init>();
    public void init(boolean, org.bouncycastle.crypto.CipherParameters);
    public void update(byte[], int, int);
    public boolean verifySignature(byte[]);
}
-keep class org.bouncycastle.crypto.params.Ed25519PublicKeyParameters {
    public <init>(byte[], int);
}

# Gson TypeToken in R8 full mode
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken

# Media3 PlayerView & ExoPlayer XML inflation
-keep class androidx.media3.ui.PlayerView { *; }
-keep class androidx.media3.exoplayer.** { *; }

# Repackage & obfuscate internal classes
-repackageclasses 'o'
-allowaccessmodification
