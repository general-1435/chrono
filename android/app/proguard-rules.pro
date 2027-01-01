# Keep rules for the minified release build (minifyEnabled true in app/build.gradle).
#
# History: with AGP 8's R8 full mode and no rules, every alarm/timer failed to ring in release
# builds — awesome_notifications persisted its data through Gson and R8 stripped the generic
# signatures, so initializeNotifications() threw
#   PlatformException(SHARED_PREFERENCES_NOT_AVAILABLE, class l2.b isn't parameterized,
#   sharedPreferences.get, null)
# and the ringing isolate died. These rules keep the signatures and the classes that plugins
# reach through reflection.

# --- Generic signatures & annotations (Gson, event buses, flutter plugin registrants) ---
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,Exceptions

# --- awesome_notifications (Gson-backed SharedPreferences + notification receivers) ---
-keep class me.carda.awesome_notifications.** { *; }
-keepclassmembers class me.carda.awesome_notifications.** { *; }
-keep class me.carda.awesome_notifications.**$* { *; }
-dontwarn me.carda.awesome_notifications.**

# --- Guava TypeToken (the one that actually broke) ---
# awesome_notifications 0.9.x builds its SharedPreferences types with Guava's
# com.google.common.reflect.TypeToken, not Gson's. Under R8 full mode that class gets renamed and
# its generic signature stripped, so TypeToken.getSupertype() throws
#   IllegalArgumentException: class <obfuscated> isn't parameterized
# which the plugin surfaces as
#   PlatformException(SHARED_PREFERENCES_NOT_AVAILABLE, class x2.f isn't parameterized,
#   sharedPreferences.get, null)
# -> the ringing isolate dies in initializeNotifications() and nothing ever rings (release only).
# Keeping Gson's TypeToken alone does NOT help; see stackoverflow.com/q/78656128 / q/78812316.
-keep class com.google.common.reflect.TypeToken { *; }
-keep class * extends com.google.common.reflect.TypeToken { *; }
-keepclassmembers class * extends com.google.common.reflect.TypeToken { <init>(...); }
-keep class com.google.common.reflect.** { *; }
-keep class com.google.common.collect.** { *; }
-keep class com.google.common.base.** { *; }
-dontwarn com.google.common.**

# --- Gson reflection ---
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken
-keepclassmembers class * extends com.google.gson.reflect.TypeToken { <init>(...); }
-keepclassmembers class * { @com.google.gson.annotations.SerializedName <fields>; }
-keep class com.google.gson.** { *; }
-dontwarn com.google.gson.**

# --- Audio playback (just_audio / audio_session) ---
-keep class com.ryanheise.** { *; }
-dontwarn com.ryanheise.**

# --- Plugins looked up by class name from the manifest or by reflection ---
-keep class com.flux.flutter_boot_receiver.** { *; }
-keep class com.transistorsoft.** { *; }
-dontwarn com.transistorsoft.**
-keep class dev.fluttercommunity.plus.androidalarmmanager.** { *; }
-keep class com.dexterous.flutterlocalnotifications.** { *; }

# --- AndroidX WorkManager / lifecycle used reflectively by background_fetch ---
-keep class androidx.work.** { *; }
-keep class androidx.lifecycle.** { *; }
-dontwarn androidx.work.**
-dontwarn androidx.lifecycle.**

# --- Kotlin coroutines / metadata used by plugin code ---
-keep class kotlin.Metadata { *; }
-keepclassmembers class kotlin.Metadata { *; }
-dontwarn kotlin.**
