# Glide
-keep public class * implements com.bumptech.glide.module.GlideModule
-keep class com.bumptech.glide.** { *; }
-keep class com.bumptech.glide.load.resource.bitmap.** { *; }
-keep class * extends com.bumptech.glide.module.AppGlideModule { *; }

# Room
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class *
-keep @androidx.room.Dao class *

# Hilt / Dagger
-keep class dagger.hilt.** { *; }
-keep class javax.inject.** { *; }
-keep class * extends dagger.hilt.android.internal.managers.ViewComponentManager$FragmentContextWrapper { *; }

# Parcelable
-keep class * implements android.os.Parcelable { public static final android.os.Parcelable$Creator *; }
-keepclassmembers class * implements android.os.Parcelable { public static final android.os.Parcelable$Creator *; }

# metadata-extractor
-keep class com.drew.** { *; }

# ZoomImage
-keep class com.github.panpf.zoomimage.** { *; }

# Kotlin Coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}

# androidx.fragment 退出动画包装类（ExitAnimationFlashGuard 依赖类名字符串匹配）
# R8 会把 FragmentAnim$EndViewTransitionAnimation 混淆改名（如 g90），导致
# ui/common/ExitAnimationFlashGuard 的 contains("EndViewTransitionAnimation") 失效，
# release 构建下详情页/列表转场退出动画最后一帧闪回旧页面。必须保留该类名。
-keepnames class androidx.fragment.app.FragmentAnim$EndViewTransitionAnimation

# Keep line numbers for crash tracing
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# uCrop
-dontwarn com.yalantis.ucrop**
-keep class com.yalantis.ucrop** { *; }
-keep interface com.yalantis.ucrop** { *; }

# jxl-coder
-keep class io.github.awxkee.jxl.** { *; }
-keep class awxkee.jxl.** { *; }
