# ------------------------------------------------------------------------------
# R8 Full-Mode Aggressive Optimization Rules
# ------------------------------------------------------------------------------
-optimizationpasses 5
-allowaccessmodification
-repackageclasses 'z'
-mergeinterfacesaggressively

# Strip debug/verbose/info logs in release builds
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int i(...);
    public static int d(...);
}

# Preserve stack frame and generic metadata required by Flogger caller-finder & Gson in R8 Full Mode
-keepattributes SourceFile,LineNumberTable,InnerClasses,EnclosingMethod,Signature,*Annotation*
-renamesourcefileattribute SourceFile

# Glide rules
-keep public class com.github.bumptech.glide.GeneratedAppGlideModuleImpl { *; }
-keep public class com.github.bumptech.glide.GeneratedRequestManagerFactory { *; }

# MediaPipe & Protobuf rules (scoped to JNI/native & ImageSegmenter instead of keeping all unused MediaPipe tasks)
-keepclasseswithmembers class com.google.mediapipe.** {
    native <methods>;
}
-keep class com.google.mediapipe.framework.** { *; }
-keep class com.google.mediapipe.tasks.core.** { *; }
-keep class com.google.mediapipe.tasks.vision.imagesegmenter.** { *; }
-keep class com.google.mediapipe.tasks.vision.core.** { *; }
-keep class com.google.mediapipe.proto.** { *; }
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
    <init>(...);
}

# Flogger does its own caller-class stack walking internally; if R8 strips
# or renames it, MediaPipe's Graph.<clinit> crashes with
# "IllegalStateException: no caller found on the stack for: ..."
# See https://github.com/google-ai-edge/mediapipe/issues/6138
-keep class com.google.common.flogger.** { *; }
-keepclassmembers class com.google.common.flogger.** { *; }

# Gson models under R8 Full Mode
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-keepclassmembers class com.gowtham.library.utils.TrimVideoOptions { *; }
-keepclassmembers class com.gowtham.library.utils.CompressOption { *; }
-keep class com.gowtham.library.utils.TrimType { *; }

# Fix R8 missing class errors
-dontwarn com.google.mediapipe.proto.**
-dontwarn javax.annotation.processing.**
-dontwarn javax.lang.model.**
-dontwarn autovalue.shaded.**
-dontwarn com.google.auto.value.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn com.yalantis.ucrop.**
-dontwarn com.gowtham.library.**

# Keep custom Fragments instantiated by FragmentManager
-keep public class dhp.thl.tpl.ndv.ui.** extends androidx.fragment.app.Fragment {
    public <init>();
}
