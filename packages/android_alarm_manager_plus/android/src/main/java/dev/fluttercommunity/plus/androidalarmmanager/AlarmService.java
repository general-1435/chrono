// Copyright 2017 The Chromium Authors. All rights reserved.
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package dev.fluttercommunity.plus.androidalarmmanager;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.core.app.AlarmManagerCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Delivers due alarms/timers to the background Dart isolate.
 *
 * <p>Historically this was a {@code JobIntentService}, which meant the actual delivery ran through
 * the {@code JobScheduler}. On OEMs with aggressive background management (OxygenOS/ColorOS,
 * MIUI, ...) that job can be deferred by minutes after the alarm fires, or only run once the user
 * unlocks the phone, so alarms ring late or not at all (vicolo-dev/chrono#183, #383).
 *
 * <p>Since the broadcast that starts this service comes from an exact alarm, Android allows
 * starting a foreground service from the background ("Your app invokes an exact alarm to complete
 * an action that the user requests"). We therefore start the work immediately in a foreground
 * service and keep it in the foreground while the alarm/timer is ringing.
 */
public class AlarmService extends Service {
  private static final String TAG = "AlarmService";
  private static final String PERSISTENT_ALARMS_SET_KEY = "persistent_alarm_ids";
  protected static final String SHARED_PREFERENCES_KEY =
      "dev.fluttercommunity.plus.android_alarm_manager_plugin";
  private static final Object persistentAlarmsLock = new Object();

  private static final String ACTION_ALARM_FIRED =
      "dev.fluttercommunity.plus.androidalarmmanager.ACTION_ALARM_FIRED";
  /** Tells the service to hold a countdown and deliver an alarm at an exact time. */
  private static final String ACTION_COUNTDOWN =
      "dev.fluttercommunity.plus.androidalarmmanager.ACTION_COUNTDOWN";
  private static final String ACTION_CANCEL_COUNTDOWN =
      "dev.fluttercommunity.plus.androidalarmmanager.ACTION_CANCEL_COUNTDOWN";
  /** Broadcast sent shortly before an alarm that is too far away to hold a wake lock for. */
  public static final String ACTION_PRE_ALARM =
      "dev.fluttercommunity.plus.androidalarmmanager.ACTION_PRE_ALARM";
  /** Absolute time (RTC millis) the alarm/timer is supposed to fire at. */
  private static final String EXTRA_TRIGGER_AT = "chrono_trigger_at";
  /** When the OS (or the countdown) actually handed the alarm to the service. */
  public static final String EXTRA_RECEIVED_AT = "chrono_received_at";
  private static final String DELIVERY_CHANNEL_ID = "alarm_delivery";
  private static final int DELIVERY_NOTIFICATION_ID = 1984;
  // Keep the process in the foreground for a while after an alarm fired so the ringing isolate
  // is not frozen by the system. Re-armed on every delivery.
  private static final long FOREGROUND_HOLD_MILLIS = 5 * 60 * 1000L;
  // ColorOS/OxygenOS delay even exact AlarmManager alarms of apps they do not consider "alarms"
  // (measured: 39 s late on OnePlus 15 / Android 16 with a plain setExactAndAllowWhileIdle).
  // Anything within this horizon is therefore delivered by an in-process countdown that runs in
  // the foreground service while a partial wake lock keeps the CPU awake.
  private static final long COUNTDOWN_HORIZON_MILLIS = 30 * 60 * 1000L;
  // Far alarms get a pre-alarm broadcast this long before the real trigger; it only arms the
  // countdown, so a slight delay of the pre-alarm itself is harmless. Must stay below the
  // countdown horizon so the countdown is always armed when it fires.
  private static final long PRE_ALARM_LEAD_MILLIS = 20 * 60 * 1000L;

  // Countdowns armed in the (foreground) service, keyed by alarm request code.
  private static final Map<Integer, Runnable> pendingCountdowns =
      Collections.synchronizedMap(new HashMap<Integer, Runnable>());
  private static final Map<Integer, PowerManager.WakeLock> countdownWakeLocks =
      Collections.synchronizedMap(new HashMap<Integer, PowerManager.WakeLock>());
  private static final Handler countdownHandler = new Handler(Looper.getMainLooper());
  // Last time each alarm/timer was handed to Dart, to swallow a double delivery.
  private static final Map<Integer, Long> lastDeliveryAt =
      Collections.synchronizedMap(new HashMap<Integer, Long>());
  private static final long DUPLICATE_DELIVERY_WINDOW_MILLIS = 3000L;

  // TODO(mattcarroll): make alarmQueue per-instance, not static.
  private static final List<Intent> alarmQueue = Collections.synchronizedList(new LinkedList<>());

  /** Background Dart execution context. */
  private static FlutterBackgroundExecutor flutterBackgroundExecutor;

  private final Handler foregroundHandler = new Handler(Looper.getMainLooper());
  private final Runnable releaseForegroundRunnable =
      new Runnable() {
        @Override
        public void run() {
          stopForegroundCompat();
          stopSelf();
        }
      };

  /**
   * Delivers the alarm to the Dart callback as soon as possible.
   *
   * <p>The broadcast arrives from an exact alarm, so starting a foreground service from here is
   * allowed even while the app is in the background.
   */
  public static void enqueueAlarmProcessing(Context context, Intent alarmContext) {
    // Hold a CPU wake lock long enough for the foreground service and the background isolate to
    // come up; the device may otherwise fall back asleep right after the broadcast returns.
    try {
      PowerManager powerManager =
          (PowerManager) context.getSystemService(Context.POWER_SERVICE);
      if (powerManager != null) {
        PowerManager.WakeLock wakeLock =
            powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "chrono:alarmDelivery");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire(60 * 1000L);
      }
    } catch (Exception e) {
      Log.e(TAG, "Failed to acquire wake lock", e);
    }

    Intent serviceIntent = new Intent(context, AlarmService.class);
    serviceIntent.setAction(ACTION_ALARM_FIRED);
    serviceIntent.putExtras(alarmContext);
    ContextCompat.startForegroundService(context, serviceIntent);
  }

  /**
   * Starts the background isolate for the {@link AlarmService}.
   *
   * <p>Preconditions:
   *
   * <ul>
   *   <li>The given {@code callbackHandle} must correspond to a registered Dart callback. If the
   *       handle does not resolve to a Dart callback then this method does nothing.
   *   <li>A static {@link #pluginRegistrantCallback} must exist, otherwise a {@link
   *       PluginRegistrantException} will be thrown.
   * </ul>
   */
  public static void startBackgroundIsolate(Context context, long callbackHandle) {
    if (flutterBackgroundExecutor != null) {
      Log.w(TAG, "Attempted to start a duplicate background isolate. Returning...");
      return;
    }
    flutterBackgroundExecutor = new FlutterBackgroundExecutor();
    flutterBackgroundExecutor.startBackgroundIsolate(context, callbackHandle);
  }

  /**
   * Called once the Dart isolate ({@code flutterBackgroundExecutor}) has finished initializing.
   *
   * <p>Invoked by {@link AndroidAlarmManagerPlugin} when it receives the {@code
   * AlarmService.initialized} message. Processes all alarm events that came in while the isolate
   * was starting.
   */
  /* package */
  static void onInitialized() {
    Log.i(TAG, "AlarmService started!");
    synchronized (alarmQueue) {
      // Handle all the alarm events received before the Dart isolate was
      // initialized, then clear the queue.
      for (Intent intent : alarmQueue) {
        flutterBackgroundExecutor.executeDartCallbackInBackgroundIsolate(intent, null);
      }
      alarmQueue.clear();
    }
  }

  /**
   * Sets the Dart callback handle for the Dart method that is responsible for initializing the
   * background Dart isolate, preparing it to receive Dart callback tasks requests.
   */
  public static void setCallbackDispatcher(Context context, long callbackHandle) {
    FlutterBackgroundExecutor.setCallbackDispatcher(context, callbackHandle);
  }

  private static void scheduleAlarm(
      Context context,
      int requestCode,
      boolean alarmClock,
      boolean allowWhileIdle,
      boolean repeating,
      boolean exact,
      boolean wakeup,
      long startMillis,
      long intervalMillis,
      boolean rescheduleOnReboot,
      long callbackHandle,
      JSONObject params) {
    if (rescheduleOnReboot) {
      addPersistentAlarm(
          context,
          requestCode,
          alarmClock,
          allowWhileIdle,
          repeating,
          exact,
          wakeup,
          startMillis,
          intervalMillis,
          callbackHandle,
          params);
    }

    // Create an Intent for the alarm and set the desired Dart callback handle.
    Intent alarm = new Intent(context, AlarmBroadcastReceiver.class);
    alarm.putExtra("id", requestCode);
    alarm.putExtra("callbackHandle", callbackHandle);
    alarm.putExtra("params", params == null ? null : params.toString());
    alarm.putExtra(EXTRA_TRIGGER_AT, startMillis);
    PendingIntent pendingIntent =
        PendingIntent.getBroadcast(
            context,
            requestCode,
            alarm,
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0)
                | PendingIntent.FLAG_UPDATE_CURRENT);

    // Use the appropriate clock.
    int clock = AlarmManager.RTC;
    if (wakeup) {
      clock = AlarmManager.RTC_WAKEUP;
    }

    // Schedule the alarm.
    AlarmManager manager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);

    if (!repeating) {
      // Regardless of how the system alarm behaves, arm a delivery that does not depend on the
      // OEM honoring exact alarms: an in-process countdown when the trigger is near, or a
      // pre-alarm broadcast that arms the countdown a little earlier otherwise.
      armExactDelivery(context, requestCode, startMillis, callbackHandle, params);
    }

    if (alarmClock) {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !manager.canScheduleExactAlarms()) {
        Log.e(TAG, "Can`t schedule exact alarm due to revoked SCHEDULE_EXACT_ALARM permission");
        AlarmManagerCompat.setAndAllowWhileIdle(manager, clock, startMillis, pendingIntent);
      } else {
        PendingIntent showPendingIntent = createShowPendingIntent(context, requestCode, params);
        AlarmManagerCompat.setAlarmClock(
            manager, startMillis,
            showPendingIntent, pendingIntent);
      }
      return;
    }

    if (exact) {
      if (repeating) {
        manager.setRepeating(clock, startMillis, intervalMillis, pendingIntent);
      } else {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !manager.canScheduleExactAlarms()) {
          Log.e(TAG, "Can`t schedule exact alarm due to revoked SCHEDULE_EXACT_ALARM permission");
          // Do not drop the alarm: schedule an inexact one as a backstop. The in-process
          // countdown armed above delivers on time; this only matters if the process dies.
          AlarmManagerCompat.setAndAllowWhileIdle(manager, clock, startMillis, pendingIntent);
        } else {
          if (allowWhileIdle) {
            AlarmManagerCompat.setExactAndAllowWhileIdle(
                manager, clock, startMillis, pendingIntent);
          } else {
            AlarmManagerCompat.setExact(manager, clock, startMillis, pendingIntent);
          }
        }
      }
    } else {
      if (repeating) {
        manager.setInexactRepeating(clock, startMillis, intervalMillis, pendingIntent);
      } else {
        if (allowWhileIdle) {
          AlarmManagerCompat.setAndAllowWhileIdle(manager, clock, startMillis, pendingIntent);
        } else {
          manager.set(clock, startMillis, pendingIntent);
        }
      }
    }
  }

  /** Schedules a one-shot alarm to be executed once in the future. */
  public static void setOneShot(Context context, AndroidAlarmManagerPlugin.OneShotRequest request) {
    final boolean repeating = false;
    scheduleAlarm(
        context,
        request.requestCode,
        request.alarmClock,
        request.allowWhileIdle,
        repeating,
        request.exact,
        request.wakeup,
        request.startMillis,
        0,
        request.rescheduleOnReboot,
        request.callbackHandle,
        request.params);
  }

  /** Schedules a periodic alarm to be executed repeatedly in the future. */
  public static void setPeriodic(
      Context context, AndroidAlarmManagerPlugin.PeriodicRequest request) {
    final boolean repeating = true;
    final boolean alarmClock = false;
    scheduleAlarm(
        context,
        request.requestCode,
        alarmClock,
        request.allowWhileIdle,
        repeating,
        request.exact,
        request.wakeup,
        request.startMillis,
        request.intervalMillis,
        request.rescheduleOnReboot,
        request.callbackHandle,
        request.params);
  }

  /** Cancels an alarm with ID {@code requestCode}. */
  public static void cancel(Context context, int requestCode) {
    // Clear the alarm if it was set to be rescheduled after reboots.
    clearPersistentAlarm(context, requestCode);

    // Cancel the alarm with the system alarm service (both the alarm / the pre-alarm).
    int flags =
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0)
            | PendingIntent.FLAG_NO_CREATE;
    AlarmManager manager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
    if (manager != null) {
      PendingIntent existingIntent =
          PendingIntent.getBroadcast(
              context, requestCode, new Intent(context, AlarmBroadcastReceiver.class), flags);
      if (existingIntent != null) {
        manager.cancel(existingIntent);
      } else {
        Log.i(TAG, "cancel: broadcast receiver not found");
      }

      Intent preAlarm = new Intent(context, AlarmBroadcastReceiver.class);
      preAlarm.setAction(ACTION_PRE_ALARM);
      PendingIntent existingPreAlarm =
          PendingIntent.getBroadcast(context, requestCode, preAlarm, flags);
      if (existingPreAlarm != null) {
        manager.cancel(existingPreAlarm);
      }
    }

    cancelCountdown(context, requestCode);
  }

  /**
   * Whether the OS lets this app schedule exact alarms.
   *
   * <p>This is the same check {@link AlarmManager#canScheduleExactAlarms()} uses, which is what
   * actually decides whether the alarm APIs throw. The Dart side used to ask permission_handler
   * instead, which reports "denied" on ColorOS even when this returns true.
   */
  public static boolean canScheduleExactAlarms(Context context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
      return true;
    }
    AlarmManager manager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
    return manager != null && manager.canScheduleExactAlarms();
  }

  /**
   * Arms a delivery path that is independent of the OEM honoring exact alarms.
   *
   * <p>Close triggers are handled by an in-process countdown inside the foreground service.
   * Triggers further away get a pre-alarm broadcast that arms that countdown later, so no wake
   * lock has to be held for hours.
   */
  private static void armExactDelivery(
      Context context,
      int requestCode,
      long triggerAtMillis,
      long callbackHandle,
      JSONObject params) {
    long delay = triggerAtMillis - System.currentTimeMillis();
    if (delay <= COUNTDOWN_HORIZON_MILLIS) {
      scheduleCountdownDelivery(context, requestCode, triggerAtMillis, callbackHandle, params);
    } else {
      schedulePreAlarm(context, requestCode, triggerAtMillis, callbackHandle, params);
    }
  }

  /** Starts (or re-arms) the foreground service countdown for {@code requestCode}. */
  private static void scheduleCountdownDelivery(
      Context context,
      int requestCode,
      long triggerAtMillis,
      long callbackHandle,
      JSONObject params) {
    Intent intent = new Intent(context, AlarmService.class);
    intent.setAction(ACTION_COUNTDOWN);
    intent.putExtra("id", requestCode);
    intent.putExtra("callbackHandle", callbackHandle);
    intent.putExtra("params", params == null ? null : params.toString());
    intent.putExtra(EXTRA_TRIGGER_AT, triggerAtMillis);
    try {
      ContextCompat.startForegroundService(context, intent);
    } catch (Exception e) {
      // e.g. ForegroundServiceStartNotAllowedException when the process is in the background:
      // the regular AlarmManager alarm stays as the fallback in that case.
      Log.e(TAG, "Could not arm countdown delivery for " + requestCode, e);
    }
  }

  /** Schedules a broadcast a little before a far-away alarm, which then arms the countdown. */
  private static void schedulePreAlarm(
      Context context,
      int requestCode,
      long triggerAtMillis,
      long callbackHandle,
      JSONObject params) {
    AlarmManager manager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
    if (manager == null) {
      return;
    }
    Intent intent = new Intent(context, AlarmBroadcastReceiver.class);
    intent.setAction(ACTION_PRE_ALARM);
    intent.putExtra("id", requestCode);
    intent.putExtra("callbackHandle", callbackHandle);
    intent.putExtra("params", params == null ? null : params.toString());
    intent.putExtra(EXTRA_TRIGGER_AT, triggerAtMillis);
    PendingIntent pendingIntent =
        PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0)
                | PendingIntent.FLAG_UPDATE_CURRENT);
    long preAlarmAt =
        Math.max(
            triggerAtMillis - PRE_ALARM_LEAD_MILLIS, System.currentTimeMillis() + 1000L);
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !manager.canScheduleExactAlarms()) {
        AlarmManagerCompat.setAndAllowWhileIdle(
            manager, AlarmManager.RTC_WAKEUP, preAlarmAt, pendingIntent);
      } else {
        AlarmManagerCompat.setExactAndAllowWhileIdle(
            manager, AlarmManager.RTC_WAKEUP, preAlarmAt, pendingIntent);
      }
    } catch (SecurityException e) {
      Log.e(TAG, "Could not schedule pre-alarm for " + requestCode, e);
    }
  }

  /** Invoked by {@link AlarmBroadcastReceiver} for {@link #ACTION_PRE_ALARM}. */
  public static void handlePreAlarm(Context context, Intent intent) {
    if (intent == null) {
      return;
    }
    long triggerAt = intent.getLongExtra(EXTRA_TRIGGER_AT, 0L);
    int requestCode = intent.getIntExtra("id", -1);
    if (triggerAt <= 0 || requestCode < 0) {
      return;
    }
    long remaining = triggerAt - System.currentTimeMillis();
    Log.i(TAG, "Pre-alarm for " + requestCode + " fired, remaining=" + remaining + "ms");
    if (remaining <= COUNTDOWN_HORIZON_MILLIS) {
      scheduleCountdownDelivery(
          context,
          requestCode,
          triggerAt,
          intent.getLongExtra("callbackHandle", 0L),
          parseParams(intent));
    }
  }

  /** Cancels only the system alarm for {@code requestCode} (not the countdown / persistence). */
  private static void cancelSystemAlarm(Context context, int requestCode) {
    AlarmManager manager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
    if (manager == null) {
      return;
    }
    PendingIntent existingIntent =
        PendingIntent.getBroadcast(
            context,
            requestCode,
            new Intent(context, AlarmBroadcastReceiver.class),
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0)
                | PendingIntent.FLAG_NO_CREATE);
    if (existingIntent != null) {
      manager.cancel(existingIntent);
    }
  }

  private static JSONObject parseParams(Intent intent) {
    String paramsJson = intent.getStringExtra("params");
    if (paramsJson == null) {
      return null;
    }
    try {
      return new JSONObject(paramsJson);
    } catch (JSONException e) {
      Log.e(TAG, "Could not parse params: " + paramsJson, e);
      return null;
    }
  }

  /** Stops a pending countdown (alarm dismissed/cancelled, or already delivered by the alarm). */
  private static void cancelCountdown(Context context, int requestCode) {
    Runnable pending = pendingCountdowns.remove(requestCode);
    if (pending == null) {
      return;
    }
    countdownHandler.removeCallbacks(pending);
    releaseCountdownWakeLock(requestCode);
    if (pendingCountdowns.isEmpty()) {
      Intent stop = new Intent(context, AlarmService.class);
      stop.setAction(ACTION_CANCEL_COUNTDOWN);
      stop.putExtra("id", requestCode);
      try {
        context.startService(stop);
      } catch (Exception e) {
        Log.e(TAG, "Could not notify AlarmService about the cancelled countdown", e);
      }
    }
  }

  private static void acquireCountdownWakeLock(
      Context context, int requestCode, long timeoutMillis) {
    try {
      PowerManager powerManager =
          (PowerManager) context.getSystemService(Context.POWER_SERVICE);
      if (powerManager == null) {
        return;
      }
      PowerManager.WakeLock wakeLock =
          powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "chrono:alarmCountdown");
      wakeLock.setReferenceCounted(false);
      wakeLock.acquire(timeoutMillis);
      PowerManager.WakeLock previous = countdownWakeLocks.put(requestCode, wakeLock);
      if (previous != null && previous.isHeld()) {
        previous.release();
      }
    } catch (Exception e) {
      Log.e(TAG, "Failed to acquire countdown wake lock", e);
    }
  }

  private static void releaseCountdownWakeLock(int requestCode) {
    PowerManager.WakeLock wakeLock = countdownWakeLocks.remove(requestCode);
    if (wakeLock != null && wakeLock.isHeld()) {
      try {
        wakeLock.release();
      } catch (Exception e) {
        Log.e(TAG, "Failed to release countdown wake lock", e);
      }
    }
  }

  private static String getPersistentAlarmKey(int requestCode) {
    return "android_alarm_manager/persistent_alarm_" + requestCode;
  }

  private static void addPersistentAlarm(
      Context context,
      int requestCode,
      boolean alarmClock,
      boolean allowWhileIdle,
      boolean repeating,
      boolean exact,
      boolean wakeup,
      long startMillis,
      long intervalMillis,
      long callbackHandle,
      JSONObject params) {
    HashMap<String, Object> alarmSettings = new HashMap<>();
    alarmSettings.put("alarmClock", alarmClock);
    alarmSettings.put("allowWhileIdle", allowWhileIdle);
    alarmSettings.put("repeating", repeating);
    alarmSettings.put("exact", exact);
    alarmSettings.put("wakeup", wakeup);
    alarmSettings.put("startMillis", startMillis);
    alarmSettings.put("intervalMillis", intervalMillis);
    alarmSettings.put("callbackHandle", callbackHandle);
    alarmSettings.put("params", params);
    JSONObject obj = new JSONObject(alarmSettings);
    String key = getPersistentAlarmKey(requestCode);
    SharedPreferences prefs = context.getSharedPreferences(SHARED_PREFERENCES_KEY, 0);

    synchronized (persistentAlarmsLock) {
      Set<String> persistentAlarms =
          new HashSet<>(prefs.getStringSet(PERSISTENT_ALARMS_SET_KEY, new HashSet<>()));
      if (persistentAlarms.isEmpty()) {
        RebootBroadcastReceiver.enableRescheduleOnReboot(context);
      }
      persistentAlarms.add(Integer.toString(requestCode));
      prefs
          .edit()
          .putString(key, obj.toString())
          .putStringSet(PERSISTENT_ALARMS_SET_KEY, persistentAlarms)
          .apply();
    }
  }

  private static void clearPersistentAlarm(Context context, int requestCode) {
    SharedPreferences prefs = context.getSharedPreferences(SHARED_PREFERENCES_KEY, 0);
    synchronized (persistentAlarmsLock) {
      Set<String> persistentAlarms =
          new HashSet<>(prefs.getStringSet(PERSISTENT_ALARMS_SET_KEY, new HashSet<>()));
      if (!persistentAlarms.contains(Integer.toString(requestCode))) {
        return;
      }
      persistentAlarms.remove(Integer.toString(requestCode));
      String key = getPersistentAlarmKey(requestCode);
      prefs.edit().remove(key).putStringSet(PERSISTENT_ALARMS_SET_KEY, persistentAlarms).apply();

      if (persistentAlarms.isEmpty()) {
        RebootBroadcastReceiver.disableRescheduleOnReboot(context);
      }
    }
  }

  public static void reschedulePersistentAlarms(Context context) {
    synchronized (persistentAlarmsLock) {
      SharedPreferences prefs = context.getSharedPreferences(SHARED_PREFERENCES_KEY, 0);
      Set<String> persistentAlarms = prefs.getStringSet(PERSISTENT_ALARMS_SET_KEY, null);
      // No alarms to reschedule.
      if (persistentAlarms == null) {
        return;
      }

      for (String persistentAlarm : persistentAlarms) {
        int requestCode = Integer.parseInt(persistentAlarm);
        String key = getPersistentAlarmKey(requestCode);
        String json = prefs.getString(key, null);
        if (json == null) {
          Log.e(TAG, "Data for alarm request code " + requestCode + " is invalid.");
          continue;
        }
        try {
          JSONObject alarm = new JSONObject(json);
          boolean alarmClock = alarm.getBoolean("alarmClock");
          boolean allowWhileIdle = alarm.getBoolean("allowWhileIdle");
          boolean repeating = alarm.getBoolean("repeating");
          boolean exact = alarm.getBoolean("exact");
          boolean wakeup = alarm.getBoolean("wakeup");
          long startMillis = alarm.getLong("startMillis");
          long intervalMillis = alarm.getLong("intervalMillis");
          long callbackHandle = alarm.getLong("callbackHandle");
          JSONObject params = alarm.getJSONObject("params");
          scheduleAlarm(
              context,
              requestCode,
              alarmClock,
              allowWhileIdle,
              repeating,
              exact,
              wakeup,
              startMillis,
              intervalMillis,
              false,
              callbackHandle,
              params);
        } catch (JSONException e) {
          Log.e(TAG, "Data for alarm request code " + requestCode + " is invalid: " + json);
        }
      }
    }
  }

  private static PendingIntent createShowPendingIntent(
      Context context, int requestCode, JSONObject params) {
    PackageManager packageManager = context.getPackageManager();
    String appId = context.getPackageName();
    Intent launchIntent = packageManager.getLaunchIntentForPackage(appId);
    launchIntent.putExtra("id", requestCode);
    launchIntent.putExtra("params", params == null ? null : params.toString());
    return PendingIntent.getActivity(
        context,
        requestCode,
        launchIntent,
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0)
            | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  @Override
  public void onCreate() {
    super.onCreate();
    if (flutterBackgroundExecutor == null) {
      flutterBackgroundExecutor = new FlutterBackgroundExecutor();
    }
    Context context = getApplicationContext();
    flutterBackgroundExecutor.startBackgroundIsolate(context);
    createDeliveryNotificationChannel();
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    String action = intent == null ? null : intent.getAction();

    if (ACTION_CANCEL_COUNTDOWN.equals(action)) {
      int code = intent.getIntExtra("id", -1);
      Runnable pending = pendingCountdowns.remove(code);
      if (pending != null) {
        countdownHandler.removeCallbacks(pending);
        releaseCountdownWakeLock(code);
      }
      if (pendingCountdowns.isEmpty()) {
        foregroundHandler.removeCallbacks(releaseForegroundRunnable);
        stopForegroundCompat();
        stopSelf();
      }
      return START_NOT_STICKY;
    }

    // Must call startForeground() promptly after startForegroundService(), otherwise the system
    // throws RemoteServiceException.
    try {
      startForeground(
          DELIVERY_NOTIFICATION_ID, buildDeliveryNotification(ACTION_COUNTDOWN.equals(action)));
    } catch (Exception e) {
      Log.e(TAG, "startForeground failed", e);
      stopSelf();
      return START_NOT_STICKY;
    }

    // Keep the process in the foreground while a countdown is pending and while the alarm/timer
    // is ringing.
    long holdMillis = FOREGROUND_HOLD_MILLIS;
    if (ACTION_COUNTDOWN.equals(action)) {
      long triggerAt = intent.getLongExtra(EXTRA_TRIGGER_AT, 0L);
      holdMillis = Math.max(triggerAt - System.currentTimeMillis(), 0L) + FOREGROUND_HOLD_MILLIS;
    }
    foregroundHandler.removeCallbacks(releaseForegroundRunnable);
    foregroundHandler.postDelayed(releaseForegroundRunnable, holdMillis);

    if (ACTION_COUNTDOWN.equals(action)) {
      armCountdown(intent);
    } else if (ACTION_ALARM_FIRED.equals(action)) {
      int code = intent.getIntExtra("id", -1);
      if (pendingCountdowns.containsKey(code)) {
        // A countdown is armed for this alarm, and it is the authoritative delivery: ColorOS can
        // fire the system alarm early (seen: 71 s early) or late. Keep the countdown and drop
        // this broadcast instead of ringing at the wrong time.
        Log.i(TAG, "System alarm for " + code + " arrived while a countdown is armed; ignoring it");
        return START_NOT_STICKY;
      }
      deliverAlarm(intent);
    }
    return START_NOT_STICKY;
  }

  /** Holds a countdown and delivers the alarm when it expires (replaces a previous countdown). */
  private void armCountdown(final Intent intent) {
    final int requestCode = intent.getIntExtra("id", -1);
    final long triggerAt = intent.getLongExtra(EXTRA_TRIGGER_AT, 0L);
    Runnable previous = pendingCountdowns.remove(requestCode);
    if (previous != null) {
      countdownHandler.removeCallbacks(previous);
    }

    long delay = Math.max(triggerAt - System.currentTimeMillis(), 0L);
    Runnable countdown =
        new Runnable() {
          @Override
          public void run() {
            if (pendingCountdowns.remove(requestCode) == null) {
              return;
            }
            long lateBy = System.currentTimeMillis() - triggerAt;
            Log.i(TAG, "Countdown fired for " + requestCode + " lateBy=" + lateBy + "ms");
            // Drop the system alarm: it is the backup, and would otherwise ring a second time.
            cancelSystemAlarm(getApplicationContext(), requestCode);
            Intent delivery = new Intent(intent);
            delivery.setAction(ACTION_ALARM_FIRED);
            delivery.putExtra(EXTRA_RECEIVED_AT, System.currentTimeMillis());
            delivery.putExtra("deliverySource", "countdown");
            deliverAlarm(delivery);
            releaseCountdownWakeLock(requestCode);
          }
        };
    pendingCountdowns.put(requestCode, countdown);
    countdownHandler.postDelayed(countdown, delay);
    acquireCountdownWakeLock(getApplicationContext(), requestCode, delay + 60 * 1000L);
    Log.i(TAG, "Countdown armed for " + requestCode + " in " + delay + "ms");
  }

  @Override
  public void onDestroy() {
    foregroundHandler.removeCallbacks(releaseForegroundRunnable);
    super.onDestroy();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  /**
   * Executes the Dart callback for the given alarm intent.
   *
   * <p>Runs on a worker thread: waiting for the Dart reply blocks, and that reply is dispatched on
   * the main thread, so blocking the main thread here would deadlock.
   */
  private void deliverAlarm(@NonNull final Intent intent) {
    // Guard against a double ring: the system alarm and the countdown can land within the same
    // few milliseconds (seen twice at 19:12:00 and 19:13:00 in the device log).
    int requestCode = intent.getIntExtra("id", -1);
    long now = System.currentTimeMillis();
    Long previous = lastDeliveryAt.put(requestCode, now);
    if (previous != null && now - previous < DUPLICATE_DELIVERY_WINDOW_MILLIS) {
      Log.i(TAG, "Ignoring duplicate delivery for " + requestCode);
      return;
    }
    final Intent delivery = withDeliveryTiming(intent);
    new Thread(
            new Runnable() {
              @Override
              public void run() {
                executeDartCallback(delivery);
              }
            },
            "AlarmServiceDelivery")
        .start();
  }

  /**
   * Adds when the alarm actually reached the service to the Dart params, so the app log can show
   * how late the OS alarm was versus how long the isolate took to start.
   */
  private static Intent withDeliveryTiming(Intent intent) {
    JSONObject params = parseParams(intent);
    if (params == null) {
      return intent;
    }
    long receivedAt = intent.getLongExtra(EXTRA_RECEIVED_AT, System.currentTimeMillis());
    String source = intent.getStringExtra("deliverySource");
    try {
      params.put("receivedAtMillis", receivedAt);
      params.put("deliverySource", source == null ? "alarm" : source);
    } catch (JSONException e) {
      Log.e(TAG, "Could not add delivery timing to params", e);
      return intent;
    }
    Intent out = new Intent(intent);
    out.putExtra("params", params.toString());
    return out;
  }

  private void executeDartCallback(@NonNull final Intent intent) {
    // If the background isolate is still starting up, queue the intent; AlarmService.onInitialized
    // drains the queue as soon as the isolate is ready.
    synchronized (alarmQueue) {
      if (!flutterBackgroundExecutor.isRunning()) {
        Log.i(TAG, "AlarmService has not yet started.");
        alarmQueue.add(intent);
        return;
      }
    }

    final CountDownLatch latch = new CountDownLatch(1);
    new Handler(Looper.getMainLooper())
        .post(
            new Runnable() {
              @Override
              public void run() {
                flutterBackgroundExecutor.executeDartCallbackInBackgroundIsolate(intent, latch);
              }
            });

    try {
      latch.await();
    } catch (InterruptedException ex) {
      Log.i(TAG, "Exception waiting to execute Dart callback", ex);
    }
  }

  private void stopForegroundCompat() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
      stopForeground(STOP_FOREGROUND_REMOVE);
    } else {
      stopForeground(true);
    }
  }

  private void createDeliveryNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      NotificationManager manager =
          (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
      if (manager == null) return;
      if (manager.getNotificationChannel(DELIVERY_CHANNEL_ID) != null) return;
      NotificationChannel channel =
          new NotificationChannel(
              DELIVERY_CHANNEL_ID, "Alarm delivery", NotificationManager.IMPORTANCE_LOW);
      channel.setDescription(
          "Keeps the app running for a few minutes after an alarm or timer fires");
      channel.setSound(null, null);
      channel.enableVibration(false);
      channel.setShowBadge(false);
      manager.createNotificationChannel(channel);
    }
  }

  private Notification buildDeliveryNotification(boolean countdown) {
    NotificationCompat.Builder builder =
        new NotificationCompat.Builder(this, DELIVERY_CHANNEL_ID)
            .setContentTitle("Chrono")
            .setContentText(
                countdown
                    ? "Keeping the alarm/timer on schedule"
                    : "Alarm delivery in progress")
            .setSmallIcon(getApplicationInfo().icon)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false);
    return builder.build();
  }
}
