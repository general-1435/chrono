import 'dart:io';

import 'package:permission_handler/permission_handler.dart';

Future<void> requestBatteryOptimizationPermission(
    {Function? onAlreadyGranted}) async {
  var status = await Permission.ignoreBatteryOptimizations.status;
  if (!status.isGranted) {
    await Permission.ignoreBatteryOptimizations.request();
  } else {
    onAlreadyGranted?.call();
  }
}

/// Whether the app may schedule exact alarms.
///
/// From Android 14 on, `SCHEDULE_EXACT_ALARM` is no longer granted by default to newly
/// installed apps. Without it the alarm manager plugin silently skips scheduling, so
/// alarms and timers never fire at all. Always check this before scheduling.
Future<bool> isExactAlarmPermissionGranted() async {
  if (!Platform.isAndroid) return true;
  return Permission.scheduleExactAlarm.isGranted;
}

/// Opens the system "Alarms & reminders" screen when the permission is missing.
Future<void> requestExactAlarmPermission({Function? onAlreadyGranted}) async {
  if (!Platform.isAndroid) {
    onAlreadyGranted?.call();
    return;
  }
  var status = await Permission.scheduleExactAlarm.status;
  if (!status.isGranted) {
    await Permission.scheduleExactAlarm.request();
  } else {
    onAlreadyGranted?.call();
  }
}
