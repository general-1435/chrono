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
