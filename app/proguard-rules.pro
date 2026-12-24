# Keep youtubedl-android, youtubedl-common, FFmpeg, Aria2c and Jackson deserialization models
-keep class com.yausername.youtubedl_android.** { *; }
-keep class com.yausername.youtubedl_common.** { *; }
-keep class com.yausername.ffmpeg.** { *; }
-keep class com.yausername.aria2c.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class org.apache.commons.io.** { *; }
-keep class org.apache.commons.compress.** { *; }
-keep interface org.apache.commons.** { *; }
-dontwarn com.fasterxml.jackson.**
-dontwarn org.apache.commons.**

# Keep Kotlin metadata & kotlinx.serialization models/serializers completely intact
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-keep,includedescriptorclasses class com.videoloader.app.model.** { *; }
-keep,includedescriptorclasses class com.videoloader.app.updater.** { *; }
-keep,includedescriptorclasses class com.videoloader.app.engine.** { *; }
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
}
-keepclassmembers class kotlinx.serialization.json.** { *; }

# Keep Android components referenced from manifest
-keep class com.videoloader.app.service.DownloadForegroundService { *; }
-keep class com.videoloader.app.VideoLoaderApp { *; }
-keep class com.videoloader.app.MainActivity { *; }

# Strip verbose debug logs in release builds
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
