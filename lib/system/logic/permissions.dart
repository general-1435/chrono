import 'dart:io';

import 'package:android_alarm_manager_plus/android_alarm_manager_plus.dart';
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
/// Asks the alarm plugin, which returns exactly what `AlarmManager.canScheduleExactAlarms()`
/// returns — the check the alarm APIs themselves perform. `permission_handler` reports this as
/// denied on ColorOS/OxygenOS (they hide the matching settings screen), which produced a false
/// "missing Alarms & reminders permission" warning even though exact alarms were working fine.
Future<bool> isExactAlarmPermissionGranted() async {
  if (!Platform.isAndroid) return true;
  try {
    return await AndroidAlarmManager.canScheduleExactAlarms();
  } catch (_) {
    // Platform channel unavailable (e.g. tests): fall back to permission_handler.
    return Permission.scheduleExactAlarm.isGranted;
  }
}

/// Opens the system "Alarms & reminders" screen when the permission is missing.
Future<void> requestExactAlarmPermission({Function? onAlreadyGranted}) async {
  if (!Platform.isAndroid) {
    onAlreadyGranted?.call();
    return;
  }
  if (await isExactAlarmPermissionGranted()) {
    onAlreadyGranted?.call();
    return;
  }
  await Permission.scheduleExactAlarm.request();
}
