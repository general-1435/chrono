# Keep rules for a minified release build.
#
# Currently `minifyEnabled false` in app/build.gradle: AGP 8's R8 (full mode) stripped the generic
# signature Gson needs inside awesome_notifications and release builds died in
# initializeNotifications() with
#   PlatformException(SHARED_PREFERENCES_NOT_AVAILABLE, class l2.b isn't parameterized,
#   sharedPreferences.get, null)
# which meant alarms and timers never rang (debug builds were unaffected).
# If minification is turned back on, these rules are the minimum needed.

-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,Exceptions

# awesome_notifications persists notification data through Gson.
-keep class me.carda.awesome_notifications.** { *; }
-keepclassmembers class me.carda.awesome_notifications.** { *; }
-dontwarn me.carda.awesome_notifications.**

# Gson reflection: TypeToken subclasses and generic signatures.
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken
-keepclassmembers class * extends com.google.gson.reflect.TypeToken { <init>(...); }
-keepclassmembers class * { @com.google.gson.annotations.SerializedName <fields>; }
-keep class com.google.gson.** { *; }
-dontwarn com.google.gson.**

# Plugins that are looked up by class name (receivers, services, workers).
-keep class com.flux.flutter_boot_receiver.** { *; }
-keep class com.transistorsoft.** { *; }
-dontwarn com.transistorsoft.**
