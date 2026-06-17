# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

-keep class com.itsaky.androidide.treesitter.** { *; }
-keep class io.nekohasekai.sfa.xposed.XposedInit* { *; }
-keep class io.nekohasekai.sfa.vendor.ShizukuPrivilegedService { public <init>(); }

# These compile-time stubs must retain their framework names so the boot
# classloader resolves Android's real hidden Binder interfaces at runtime.
-keep class android.content.IIntentReceiver { *; }
-keep class android.content.IIntentSender { *; }
-keep class android.content.IIntentSender$Stub { *; }

-dontwarn io.github.libxposed.annotation.**
-keep class io.nekohasekai.sfa.xposed.XposedInit { public *; }
-keep class io.nekohasekai.sfa.xposed.XposedLegacyInit { public *; }
