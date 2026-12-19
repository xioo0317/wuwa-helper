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

# LSPosed 模块入口与 AIDL 接口：保留以便框架反射加载
-dontwarn io.github.libxposed.**
-keep class com.wuwa.helper.core.WuwaCryptoModule { *; }
-keep class com.wuwa.helper.core.IPinCryptoService { *; }
-keep class com.wuwa.helper.core.IPinCryptoService$* { *; }
-keep class io.github.libxposed.** { *; }