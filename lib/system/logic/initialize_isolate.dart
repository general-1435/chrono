import 'dart:ui';

import 'package:android_alarm_manager_plus/android_alarm_manager_plus.dart';
import 'package:clock_app/audio/logic/audio_session.dart';
import 'package:clock_app/audio/types/ringtone_player.dart';
import 'package:clock_app/common/data/paths.dart';
import 'package:clock_app/developer/logic/logger.dart';
import 'package:clock_app/notifications/logic/notifications.dart';
import 'package:clock_app/settings/logic/initialize_settings.dart';
import 'package:clock_app/system/data/device_info.dart';
import 'package:flutter/widgets.dart';

/// Initializes everything the background alarm isolate needs.
///
/// Each step is wrapped: this runs inside a background isolate where an uncaught error would
/// otherwise kill the isolate silently — the alarm would never ring and nothing would show up in
/// the app log (seen on a minified release build: the log stopped right after the delivery line).
/// Failures are logged with the step name and stack trace; success only logs one summary line,
/// because this runs on every alarm delivery.
Future<void> initializeIsolate() async {
  final Stopwatch stopwatch = Stopwatch()..start();
  DartPluginRegistrant.ensureInitialized();
  WidgetsFlutterBinding.ensureInitialized();

  await _step('android_info', initializeAndroidInfo);
  await _step('app_data_directory', initializeAppDataDirectory);
  await _step('storage', () => initializeStorage(false));
  await _step('settings', initializeSettings);
  await _step('notifications', initializeNotifications);
  await _step('audio_session', initializeAudioSession);
  await _step('alarm_manager', AndroidAlarmManager.initialize);
  await _step('ringtone_player', RingtonePlayer.initialize);

  logger.t('[init] isolate ready in ${stopwatch.elapsedMilliseconds}ms');
}

Future<void> _step(String name, Future<void> Function() action) async {
  try {
    await action();
  } catch (error, stackTrace) {
    logger.f('[init] $name failed: $error\n$stackTrace');
    rethrow;
  }
}
