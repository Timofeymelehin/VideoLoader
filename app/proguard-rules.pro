# Keep youtubedl-android, FFmpeg, Aria2c and Jackson deserialization models
-keep class com.yausername.youtubedl_android.** { *; }
-keep class com.yausername.ffmpeg.** { *; }
-keep class com.yausername.aria2c.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-dontwarn com.fasterxml.jackson.**
-dontwarn org.apache.commons.**

# Keep kotlinx.serialization models & companion serializers
-keepattributes *Annotation*, InnerClasses, Signature
-keep,includedescriptorclasses class com.videoloader.app.model.** { *; }
-keep,includedescriptorclasses class com.videoloader.app.updater.**$$serializer { *; }
-keep,includedescriptorclasses class com.videoloader.app.engine.**$$serializer { *; }
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
}

# Strip verbose debug logs in release builds
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
