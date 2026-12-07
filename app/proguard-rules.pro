# Media3 / ExoPlayer
-dontwarn com.google.android.exoplayer2.**
-keep class androidx.media3.** { *; }
-keep interface androidx.media3.** { *; }
-dontwarn androidx.media3.**

# 反射实例化的 Renderer / Extractor
-keep class * implements androidx.media3.exoplayer.Renderer { *; }

# Kotlin
-dontwarn kotlin.**
-keepclassmembers class **$WhenMappings { <fields>; }
-keepclassmembers class kotlin.Metadata { public <methods>; }

# 保持 EntryPoint 与组件
-keep public class com.minitv.live.ui.PlayerActivity { *; }

# XML 里声明的自定义 View：布局反射实例化，名字不能被混淆
-keep public class com.minitv.live.ui.AspectSurfaceView { *; }

# JLayer（MP2 软件音频解码）：依赖 javax.sound 等 JDK 才有的类
-dontwarn javazoom.jl.**
-dontwarn javax.sound.**
-keep class javazoom.jl.decoder.** { *; }

# org.json 是系统实现，无需 keep；但避免 R8 误删回调名
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
