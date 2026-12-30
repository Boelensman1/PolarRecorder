package com.wboelens.polarrecorder.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.wboelens.polarrecorder.recording.PreferencesSnapshotStore

/** Continues an interrupted recording after a reboot or app update. */
class RecoveryReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (
        intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
    )
        return
    if (PreferencesSnapshotStore(context).load(System.currentTimeMillis()) == null) return
    ContextCompat.startForegroundService(context, RecordingService.recoverIntent(context))
  }
}
