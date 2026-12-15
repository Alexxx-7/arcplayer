# Keep LibVLC JNI classes and native callbacks in R8 release builds
-keep class org.videolan.** { *; }
-dontwarn org.videolan.**

# Keep Media3 FFmpeg audio decoder (loaded via reflection by DefaultRenderersFactory) and its JNI hooks
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-dontwarn androidx.media3.decoder.ffmpeg.**

# Keep Media3 AV1 (libdav1d) decoder and JNI-accessed buffer members in R8 release builds
-keepclasseswithmembernames class * {
    native <methods>;
}
-keep class androidx.media3.decoder.VideoDecoderOutputBuffer { *; }
-keep class androidx.media3.decoder.DecoderInputBuffer { *; }
-keep class androidx.media3.decoder.av1.** { *; }

# TDLib's native half resolves org.drinkless.tdlib.TdApi and its generated members by name through
# JNI. R8 renaming or stripping them is fatal before any Java reaches the catch: the release build
# dies on the splash with "Can't find class [org/drinkless/tdlib/TdApi]".
-keep class org.drinkless.tdlib.** { *; }

# The ArcCloud and ArcFrameRate traces exist for `adb logcat` on a debug build. R8 drops those calls
# from a release binary entirely; warnings and errors stay, because they report real failures.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
