package com.streamx.lite.epg

import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationCompat
import com.streamx.lite.R
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.model.Credentials
import com.streamx.lite.model.EpgProgram
import com.streamx.lite.model.EpgReminder
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import com.streamx.lite.tv.TvLauncherChannelHelper
import com.streamx.lite.ui.AppToast
import com.streamx.lite.ui.PlayerActivity
import com.streamx.lite.ui.StartupGateActivity
import kotlinx.coroutines.launch

object EpgReminderManager {
    private const val CHANNEL_ID = "streamx_epg_reminders"
    private const val ACTION_FIRE_REMINDER = "com.streamx.lite.ACTION_FIRE_EPG_REMINDER"

    fun reminderId(streamId: String, startMs: Long): String = "$streamId:$startMs"

    fun schedule(
        context: Context,
        channel: StreamItem,
        program: EpgProgram,
        autoSwitch: Boolean
    ): Boolean {
        val now = System.currentTimeMillis()
        if (program.startMs <= now) return false
        val app = context.applicationContext as? StreamXApp ?: return false
        val prefs = PrefsManager(app)
        val reminder = EpgReminder(
            id = reminderId(channel.streamId, program.startMs),
            profileId = prefs.getActiveProfileId(),
            streamId = channel.streamId,
            channelName = channel.name,
            categoryId = channel.categoryId,
            programTitle = program.title,
            startMs = program.startMs,
            startLabel = program.startLabel,
            autoSwitch = autoSwitch
        )

        app.ioScope.launch {
            try {
                app.database.pruneExpiredEpgReminders()
                app.database.upsertEpgReminder(reminder)
            } catch (_: Throwable) {
            }
        }
        armSystemAlarm(app, reminder)
        app.armInProcessReminder(reminder)
        return true
    }

    fun cancel(context: Context, reminderId: String) {
        val app = context.applicationContext as? StreamXApp ?: return
        app.ioScope.launch {
            try {
                app.database.deleteEpgReminder(reminderId)
            } catch (_: Throwable) {
            }
        }
        app.cancelInProcessReminder(reminderId)
        val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        am.cancel(buildAlarmPendingIntent(app, reminderId, null))
    }

    fun restoreAll(context: Context) {
        val app = context.applicationContext as? StreamXApp ?: return
        app.ioScope.launch {
            try {
                app.database.pruneExpiredEpgReminders()
                val upcoming = app.database.getUpcomingEpgReminders()
                for (rem in upcoming) {
                    armSystemAlarm(app, rem)
                    app.armInProcessReminder(rem)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun armSystemAlarm(context: Context, reminder: EpgReminder) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = buildAlarmPendingIntent(context, reminder.id, reminder)
            val triggerAt = reminder.startMs
            val windowMs = 20_000L
            am.setWindow(AlarmManager.RTC_WAKEUP, triggerAt, windowMs, pi)
        } catch (_: Throwable) {
        }
    }

    private fun buildAlarmPendingIntent(
        context: Context,
        reminderId: String,
        reminder: EpgReminder?
    ): PendingIntent {
        val intent = Intent(context, EpgReminderReceiver::class.java).apply {
            action = ACTION_FIRE_REMINDER
            putExtra("rem_id", reminderId)
            if (reminder != null) {
                putExtra("profile_id", reminder.profileId)
                putExtra("stream_id", reminder.streamId)
                putExtra("channel_name", reminder.channelName)
                putExtra("category_id", reminder.categoryId)
                putExtra("program_title", reminder.programTitle)
                putExtra("start_ms", reminder.startMs)
                putExtra("start_label", reminder.startLabel)
                putExtra("auto_switch", reminder.autoSwitch)
            }
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getBroadcast(context, reminderId.hashCode(), intent, flags)
    }

    fun deliverTriggeredReminder(context: Context, reminder: EpgReminder) {
        val app = context.applicationContext as? StreamXApp
        app?.cancelInProcessReminder(reminder.id)
        app?.ioScope?.launch {
            try {
                app.databaseForProfile(reminder.profileId).deleteEpgReminder(reminder.id)
            } catch (_: Throwable) {
            }
        }

        postSystemNotification(context, reminder)

        val act = app?.getResumedActivity()
        if (act != null && !act.isFinishing && !act.isDestroyed) {
            act.runOnUiThread {
                val prefs = PrefsManager(act)
                val creds = prefs.getCredentialsForProfile(reminder.profileId) ?: prefs.getCredentials()
                if (creds != null && reminder.autoSwitch) {
                    AppToast.show(
                        act,
                        "📺 Mudando para ${reminder.channelName}: ${reminder.programTitle}",
                        longDuration = true
                    )
                    launchChannelPlayer(act, reminder, creds, prefs)
                } else if (creds != null) {
                    showForegroundReminderDialog(act, reminder, creds, prefs)
                }
            }
        }
    }

    private fun showForegroundReminderDialog(
        act: Activity,
        reminder: EpgReminder,
        creds: Credentials,
        prefs: PrefsManager
    ) {
        try {
            AlertDialog.Builder(act)
                .setTitle("🔔 Vai começar agora")
                .setMessage("${reminder.programTitle}\nCanal: ${reminder.channelName} (${reminder.startLabel})")
                .setPositiveButton("Ir para o canal") { _, _ ->
                    launchChannelPlayer(act, reminder, creds, prefs)
                }
                .setNegativeButton("Agora não", null)
                .show()
        } catch (_: Throwable) {
        }
    }

    private fun launchChannelPlayer(
        act: Activity,
        reminder: EpgReminder,
        creds: Credentials,
        prefs: PrefsManager
    ) {
        try {
            val ch = StreamItem(
                streamId = reminder.streamId,
                name = reminder.channelName,
                type = StreamType.LIVE,
                categoryId = reminder.categoryId,
                iconUrl = "",
                containerExtension = "ts"
            )
            val preferHls = prefs.isPreferHlsLive()
            val i = Intent(act, PlayerActivity::class.java).apply {
                putExtra("title", ch.name)
                putExtra("url", creds.buildStreamUrl(ch, preferHls = preferHls))
                putExtra("fallback_url", creds.buildStreamUrl(ch, preferHls = !preferHls))
                putExtra("stream_id", ch.streamId)
                putExtra("stream_type", StreamType.LIVE)
                putExtra("category_id", ch.categoryId)
                putExtra("category_name", "Lembrete")
                putExtra("hide_blocked", prefs.hasParentalPin())
            }
            act.startActivity(i)
        } catch (_: Throwable) {
        }
    }

    private fun postSystemNotification(context: Context, reminder: EpgReminder) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Lembretes de Programação (EPG)",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Avisos de início de programas agendados no guia de TV"
                }
                nm.createNotificationChannel(channel)
            }

            val item = StreamItem(
                streamId = reminder.streamId,
                name = reminder.channelName,
                type = StreamType.LIVE,
                categoryId = reminder.categoryId,
                iconUrl = "",
                containerExtension = "ts"
            )
            val deepLink = TvLauncherChannelHelper.buildPlayDeepLinkUri(item, reminder.profileId)
            val openIntent = Intent(context, StartupGateActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = deepLink
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            val contentPi = PendingIntent.getActivity(context, reminder.id.hashCode(), openIntent, piFlags)

            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("🔔 Vai começar: ${reminder.programTitle}")
                .setContentText("${reminder.channelName} • ${reminder.startLabel}")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(contentPi)
                .build()
            nm.notify(reminder.id.hashCode(), notif)
        } catch (_: Throwable) {
        }
    }
}

class EpgReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra("rem_id").orEmpty()
        val streamId = intent.getStringExtra("stream_id").orEmpty()
        if (id.isBlank() || streamId.isBlank()) return
        val reminder = EpgReminder(
            id = id,
            profileId = intent.getStringExtra("profile_id").orEmpty().ifBlank { PrefsManager.DEFAULT_PROFILE_ID },
            streamId = streamId,
            channelName = intent.getStringExtra("channel_name").orEmpty(),
            categoryId = intent.getStringExtra("category_id").orEmpty().ifBlank { "ALL" },
            programTitle = intent.getStringExtra("program_title").orEmpty(),
            startMs = intent.getLongExtra("start_ms", 0L),
            startLabel = intent.getStringExtra("start_label").orEmpty(),
            autoSwitch = intent.getBooleanExtra("auto_switch", false)
        )
        EpgReminderManager.deliverTriggeredReminder(context, reminder)
    }
}
