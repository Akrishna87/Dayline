package io.github.akrishna87.dayline

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.akrishna87.dayline.model.Data
import io.github.akrishna87.dayline.model.Dates
import io.github.akrishna87.dayline.model.Event
import io.github.akrishna87.dayline.model.Recurrence
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Notifications before events. Each event has one alarm at a time, for its next reminder; when it
 * goes off, the alarm moves on to the following occurrence. Alarms are kept in step with the
 * events every time they change.
 */
object Reminders {
    private const val CHANNEL = "events"
    private const val PREFS = "reminders"
    private const val KEY_SCHEDULED = "scheduled"

    /** The alarms that are set, as "time day id". */
    private const val KEY_PENDING = "pending"

    /** Android refuses an app more than 500 alarms; the rest are set as these go off. */
    private const val MAX_ALARMS = 400

    /** How late a reminder still shows once its event is over. */
    private const val LATE_MS = 60 * 60_000L
    const val ACTION_REMIND = "io.github.akrishna87.dayline.REMIND"

    /** Shows the reminders that have come due, then sets an alarm for the next one of each event. */
    fun sync(context: Context, data: Data) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val before = prefs.getStringSet(KEY_SCHEDULED, emptySet()).orEmpty()
        val now = LocalDateTime.now()
        val nowMs = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val events = if (data.settings.reminders) data.visibleEvents else emptyList()
        // Android delays alarms while the phone sleeps, and drops them while it's off. Setting an event's
        // next alarm replaces one that is late, so what's due is shown here, whatever woke the app.
        val byId = events.associateBy { it.id }
        for (entry in prefs.getStringSet(KEY_PENDING, emptySet()).orEmpty()) {
            val (at, day, id) = entry.split(' ', limit = 3).takeIf { it.size == 3 } ?: continue
            val due = at.toLongOrNull()?.takeIf { it <= nowMs } ?: continue
            val event = byId[id] ?: continue
            val o = Recurrence.occurrence(event, LocalDate.parse(day), zone)
            if (o.day !in event.skipped && (o.end.isAfter(now) || nowMs - due < LATE_MS)) show(context, event, o.day, data)
        }
        fun millis(at: LocalDateTime) = at.atZone(zone).toInstant().toEpochMilli()
        val wanted = events.mapNotNull { e ->
            fun next(after: LocalDateTime) = Recurrence.nextReminder(e, after, data.settings.allDayReminderAt, zone)
            // When the clocks go back an hour repeats, so a time that is still to come can already have been.
            val (at, o) = next(now)?.let { if (millis(it.first) <= nowMs) next(it.first) else it } ?: return@mapNotNull null
            Triple(millis(at), o.day, e.id)
        }.sortedBy { it.first }.take(MAX_ALARMS)
        val ids = wanted.map { it.third }.toSet()
        for (id in before - ids) alarms.cancel(alarm(context, id))
        for ((at, _, id) in wanted) {
            runCatching {
                if (canScheduleExact(context)) {
                    alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm(context, id))
                } else {
                    alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm(context, id))
                }
            }
        }
        prefs.edit()
            .putStringSet(KEY_SCHEDULED, ids)
            .putStringSet(KEY_PENDING, wanted.map { (at, day, id) -> "$at $day $id" }.toSet())
            .apply()
    }

    fun canScheduleExact(context: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true

    fun canNotify(context: Context): Boolean =
        (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            NotificationManagerCompat.from(context).areNotificationsEnabled()

    /** The alarm for an event. The data URI makes each event's alarm its own. */
    private fun alarm(context: Context, id: String): PendingIntent = PendingIntent.getBroadcast(
        context, id.hashCode(),
        Intent(context, ReminderReceiver::class.java)
            .setAction(ACTION_REMIND)
            .setData(Uri.parse("dayline://event/$id")),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun show(context: Context, event: Event, day: LocalDate, data: Data) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Event reminders", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "A notification before an event starts"
                },
            )
        }
        val today = LocalDate.now()
        val is24 = android.text.format.DateFormat.is24HourFormat(context)
        val o = Recurrence.occurrence(event, day)
        val whenText = "${Dates.dayLabel(o.startDay, today)} · ${Dates.timeLabel(o, o.startDay, is24)}"
        val text = listOf(whenText, event.location, data.calendar(event.calendarId).name).filter { it.isNotBlank() }.joinToString(" · ")
        val open = PendingIntent.getActivity(
            context, event.id.hashCode(),
            Intent(context, MainActivity::class.java)
                .setData(Uri.parse("dayline://event/${event.id}"))
                .putExtra(MainActivity.EXTRA_OPEN_EVENT, event.id)
                .putExtra(MainActivity.EXTRA_OPEN_DAY, day.toString())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_dayline)
            .setColor(ContextCompat.getColor(context, R.color.brand))
            .setContentTitle(event.title.ifBlank { "Event" })
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(if (event.notes.isBlank()) text else "$text\n${event.notes}"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(event.id.hashCode(), notification) }
    }
}

/** Shows due reminders and puts alarms back after a restart or a change of time. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Store.init(context)
        Reminders.sync(context, Store.data.value)
        Widgets.refresh(context)
    }
}
