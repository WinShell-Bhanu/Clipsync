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

# Preserve generic signatures and annotations for Gson TypeToken & reflection
-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*

# Keep Gson TypeToken / adapter subclasses
-keep class * extends com.google.gson.reflect.TypeToken
-keep class * extends com.google.gson.TypeAdapter
-keep class * extends com.google.gson.TypeAdapterFactory
-keep class * extends com.google.gson.JsonSerializer
-keep class * extends com.google.gson.JsonDeserializer
-dontwarn sun.misc.Unsafe
-keep class com.google.gson.internal.LinkedTreeMap { *; }

# Keep all ClipSync JSON/Gson wire & storage models (field names + constructors)
-keep class com.bunty.clipsync.SharedSettingsSnapshot { *; }
-keep class com.bunty.clipsync.SharedSettingsMessage { *; }
-keep class com.bunty.clipsync.SharedSettingsOuterFrame { *; }
-keep class com.bunty.clipsync.SettingsPeerRole { *; }
-keep class com.bunty.clipsync.BlePairing* { *; }
-keep class com.bunty.clipsync.TransferReconciliation* { *; }
-keep class com.bunty.clipsync.cloud.** { *; }
-keep class com.bunty.clipsync.db.** { *; }