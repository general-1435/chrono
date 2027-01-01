// Copyright 2019 The Chromium Authors. All rights reserved.
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
package dev.fluttercommunity.plus.androidalarmmanager

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class AlarmBroadcastReceiver : BroadcastReceiver() {
  /**
   * Invoked by the OS when a timer goes off, or by the pre-alarm scheduled for alarms that are
   * too far away to hold a wake lock countdown for.
   *
   * In Android, timer notifications require a [BroadcastReceiver] as the artifact that is
   * notified when the timer goes off. As a result, this method is kept simple, immediately
   * offloading any work to [AlarmService].
   */
  override fun onReceive(context: Context, intent: Intent) {
    if (AlarmService.ACTION_PRE_ALARM == intent.action) {
      // Only arms the countdown; the actual alarm is delivered later by AlarmService.
      AlarmService.handlePreAlarm(context, intent)
      return
    }
    // Record when the OS handed us the alarm so the app log can separate "the system alarm was
    // late" from "the isolate took long to start".
    intent.putExtra(AlarmService.EXTRA_RECEIVED_AT, System.currentTimeMillis())
    AlarmService.enqueueAlarmProcessing(context, intent)
  }
}
