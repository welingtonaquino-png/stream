package com.streamx.lite

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.epg.EpgReminderManager
import com.streamx.lite.ui.StartupGateActivity
import com.streamx.lite.work.EpgSyncWorker

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON"
        ) {
            EpgReminderManager.restoreAll(context)
            EpgSyncWorker.syncSchedule(context)
            if (PrefsManager(context).isLaunchOnBoot()) {
                val launch = Intent(context, StartupGateActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                try {
                    context.startActivity(launch)
                } catch (_: Exception) {
                }
            }
        }
    }
}
