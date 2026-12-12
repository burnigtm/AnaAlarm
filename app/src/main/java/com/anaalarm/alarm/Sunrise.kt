package com.anaalarm.alarm

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import com.anaalarm.AnaAlarmApp
import com.anaalarm.R
import com.anaalarm.data.AlarmEntity
import com.anaalarm.ui.morning.SunriseActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId

/** The preview never calls the alarm receiver, owns a snooze, or registers as an alarm clock. */
internal object Sunrise {
    const val ID = "sunrise.id"
    const val END = "sunrise.end"
    const val LEAD = "sunrise.minutes"
    private const val CHANNEL = "silent_sunrise"
    private const val NOTICE = 527
    val options = listOf(0, 5, 10, 15, 30)
    // Identity belongs to a particular activity instance, even for the same alarm.
    class Preview(val alarmId: Long)
    val visible = MutableStateFlow<Preview?>(null)

    fun release(context: Context, preview: Preview) {
        if (visible.compareAndSet(preview, null)) dismissNotice(context, preview.alarmId)
    }

    fun start(end: Long, minutes: Int): Long? =
        if (minutes in options && minutes > 0) end - minutes * 60_000L else null

    private fun intent(context: Context, id: Long) =
        Intent(context, SunriseReceiver::class.java).setData("anaalarm://sunrise/$id".toUri())

    fun cancel(context: Context, manager: AlarmManager, id: Long) {
        runCatching {
            PendingIntent.getBroadcast(context, 0, intent(context, id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)?.let {
                manager.cancel(it)
                it.cancel()
                close(context, id)
            }
        }
    }

    fun close(context: Context, id: Long) {
        visible.value?.takeIf { it.alarmId == id }?.let { visible.compareAndSet(it, null) }
        dismissNotice(context, id)
    }

    private fun dismissNotice(context: Context, id: Long) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel("dawn$id", NOTICE) }
    }

    fun schedule(context: Context, manager: AlarmManager, alarm: AlarmEntity, end: Long) {
        // A denied optional preview cannot change the result of registering the real alarm.
        runCatching {
            val at = start(end, alarm.sunriseMinutes)
            if (at == null) {
                cancel(context, manager, alarm.id)
                return
            }
            if (at <= System.currentTimeMillis()) return
            val request = intent(context, alarm.id).putExtra(ID, alarm.id).putExtra(END, end)
                .putExtra(LEAD, alarm.sunriseMinutes)
            val operation = PendingIntent.getBroadcast(context, 0, request,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
        }
    }

    suspend fun valid(app: AnaAlarmApp, id: Long, end: Long, minutes: Int): Boolean {
        val now = System.currentTimeMillis()
        val at = start(end, minutes) ?: return false
        if (now !in at until end || !app.isUserUnlocked() || !app.ensureCredentialStorage()) return false
        val alarm = app.memoryStore.getAlarm(id) ?: return false
        if (!alarm.enabled || alarm.sunriseMinutes != minutes) return false
        val zone = ZoneId.systemDefault()
        val next = app.alarmScheduler.nextFireTime(alarm.hour, alarm.minute, alarm.days,
            Instant.ofEpochMilli(now).atZone(zone).toLocalDateTime())
        return next.atZone(zone).toInstant().toEpochMilli() == end
    }

    fun show(context: Context, id: Long, end: Long, minutes: Int) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled() || !Notifications.canUseFullScreenIntent(context)) return
        if (AlarmService.isRinging || visible.value != null) return
        val title = context.getString(R.string.sunrise)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)
            enableVibration(false)
        })
        val channel = manager.getNotificationChannel(CHANNEL) ?: return
        if (channel.sound != null || channel.shouldVibrate()) return
        val open = Intent(context, SunriseActivity::class.java)
            .putExtra(ID, id).putExtra(END, end).putExtra(LEAD, minutes)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending = PendingIntent.getActivity(context, id.toInt(), open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val remaining = end - System.currentTimeMillis()
        if (remaining <= 0) return
        manager.notify("dawn$id", NOTICE, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_alarm).setContentTitle(title)
            .setContentText(context.getString(R.string.sunrise_due, android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(end))))
            .setCategory(Notification.CATEGORY_ALARM).setContentIntent(pending)
            .setFullScreenIntent(pending, true).setAutoCancel(true).setTimeoutAfter(remaining).build())
    }
}

class SunriseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? AnaAlarmApp ?: return
        val id = intent.getLongExtra(Sunrise.ID, -1)
        val end = intent.getLongExtra(Sunrise.END, 0)
        val lead = intent.getIntExtra(Sunrise.LEAD, 0)
        val result = goAsync()
        app.applicationScope.launch {
            try {
                if (Sunrise.valid(app, id, end, lead)) Sunrise.show(app, id, end, lead)
            } catch (_: Exception) {
                // Preview unavailable. The independent alarm is already armed.
            } finally {
                result.finish()
            }
        }
    }
}
