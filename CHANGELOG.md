# Changelog

All notable changes to this fork (based on [vicolo-dev/chrono](https://github.com/vicolo-dev/chrono)).
Version numbers follow `pubspec.yaml` (`version: <name>+<build>`).

## 0.6.2+30

Fixed the regression in 0.6.1 where alarms and timers stopped ringing after R8 minification was
enabled again: `initializeNotifications()` threw
`PlatformException(SHARED_PREFERENCES_NOT_AVAILABLE, class x2.f isn't parameterized, sharedPreferences.get, null)`.
awesome_notifications 0.9.x builds its SharedPreferences types with **Guava's**
`com.google.common.reflect.TypeToken`, not Gson's; R8 full mode renamed that class and stripped
its generic signature, so `TypeToken.getSupertype()` threw
`IllegalArgumentException: class <x> isn't parameterized` and the ringing isolate died. The Gson
keep rules from 0.6.1 did not cover it — `proguard-rules.pro` now keeps Guava's TypeToken (and its
subclasses, `com.google.common.reflect/collect/base`), and the CI build fails if R8 renames it
(mapping.txt check), so this class of break cannot ship unnoticed again. The R8 mapping is uploaded
as an artifact for deobfuscating stack traces.

Two APKs are published per version: `chrono-v<version>-<abi>.apk` (R8 on, ~17 MB) and
`chrono-v<version>-<abi>-no-r8.apk` (R8 off, ~22 MB, same Dart code; build with the
`CHRONO_MINIFY=false` env var). If a future minifier change breaks the ringing path again, the
unminified APK works without waiting for a new release.

## 0.6.1+29

Fixes alarms and timers firing late, early or not at all on OnePlus 15 / ColorOS 16 (Android 16).
Root causes were a mix of app-side bugs and OEM behaviour:

- **Delivery no longer waits for the system alarm broadcast.** ColorOS delays even exact
  `AlarmManager` alarms of non-whitelisted apps (measured: +39 s late, and −71 s early in another
  run). One-shot alarms and timers now arm an in-process countdown in a foreground service
  (`AlarmService`, partial wake lock + `Handler`), which fires the delivery at the scheduled
  millisecond. Triggers more than 30 minutes away get a "pre-alarm" broadcast 20 minutes early
  that arms that countdown, so no wake lock is held for hours. The system alarm stays as the
  fallback for when the process is dead; whichever path fires first suppresses the other.
- **Ringing isolate survives the OEM.** The alarm callback used to be dispatched through
  `JobIntentService`/JobScheduler, which frozen background apps are not given; it is now started
  from the exact-alarm broadcast as a `specialUse` foreground service. `android_alarm_manager_plus`
  is vendored under `packages/` for this.
- **Permission reporting fixed.** `permission_handler` reports `scheduleExactAlarm` as denied on
  ColorOS even when `AlarmManager.canScheduleExactAlarms()` is true (and ColorOS hides the
  matching settings screen). The check now asks the plugin (`Alarm.canScheduleExactAlarms`), the
  false "missing Alarms & reminders permission" warning is gone, and a truly denied permission
  schedules an inexact alarm instead of silently dropping it.
- **Timers keep millisecond precision.** Remaining time is stored and scheduled in milliseconds
  (the old whole-second rounding could fire early or reset instead of ringing), and changing a
  running timer's duration no longer subtracts the already elapsed time, which used to ring early.
- **Notification storm removed.** `awesome_notifications`' `onNotificationCreatedMethod` ran a full
  isolate initialization on every notification, and the running-timer progress notification is
  recreated once per second — that was a complete init (storage, settings, channels, audio
  session, ringtone player) every second. The callback needs no initialized state, so the call
  was dropped.
- **Build fixes.** The repo did not build with its pinned toolchain (AGP 7.4.2's D8 crashes on
  dependencies compiled with JDK 21: `NullPointerException: Cannot invoke "String.length()"
  because "<parameter1>" is null` in `lifecycle-livedata-core 2.8.5` / `tsbackgroundfetch 4.1.2`).
  Toolchain upgraded to AGP 8.3.0 / Gradle 8.6 / Kotlin 1.9.22, app module declares a namespace,
  plugins without one get it derived from their manifest.
- **Release signing is stable.** Builds are signed with a keystore stored in the
  `KEYSTORE_BASE64` repository secret, so new versions install over older ones.
- **Diagnostics.** Developer Options → Logs shows `[delivery] <type> #<id> delay=…ms osDelay=…ms
  startup=…ms source=countdown|alarm`, plus `[init] isolate ready in Nms` and, on failure,
  `[init] <step> failed: …` with a stack trace.
- **Release APK size.** R8 minification stays enabled with explicit keep rules in
  `android/app/proguard-rules.pro` (they protect Gson generic signatures and the reflection-based
  plugin classes).

## 0.6.0+28

Upstream release this fork is based on.
