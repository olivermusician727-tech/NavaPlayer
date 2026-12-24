# JNI: the C++ function names contain this class and method names.
-keep class com.example.player.RubberBandNative { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# Media3 / ExoPlayer
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# Strip verbose and debug logs
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}

# Keep line numbers for crash reports, but hide source file names.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
