package com.walker.medicationmanager

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

object Reminders {
    const val CHANNEL_ID = "medication_reminders"
    const val EXTRA_SLOT = "slot"
    const val EXTRA_ACTION = "action" // "snooze" | "taken"
    const val EXTRA_FOLLOWUP = "followup"
    private const val REQ_BASE = 1000

    fun ensureChannel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "Medication reminders", NotificationManager.IMPORTANCE_HIGH)
            ch.description = "Reminders to take your scheduled medications"
            nm.createNotificationChannel(ch)
        }
    }

    fun canScheduleExact(ctx: Context): Boolean {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return false
        return am.canScheduleExactAlarms()
    }

    /** (Re)schedule the next occurrence of every enabled slot reminder. */
    fun scheduleAll(ctx: Context, state: AppState) {
        ensureChannel(ctx)
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        for (slot in Slot.entries) {
            val pi = pendingIntent(ctx, slot, REQ_BASE + slot.ordinal)
            am.cancel(pi)
            val followupPi = followupPendingIntent(ctx, slot, REQ_BASE + 100 + slot.ordinal)
            am.cancel(followupPi)
            if (!state.remindersOn || state.reminderSlots[slot.id] != true) continue
            // Next day this slot actually has a medication (handles weekly meds).
            val trigger = nextSlotOccurrence(state, slot) ?: continue
            setAlarm(ctx, am, trigger, pi)
            // Missed-dose follow-up 2 hours later (receiver skips it if all taken by then).
            setAlarm(ctx, am, trigger + 2 * 60 * 60 * 1000L, followupPi)
        }
    }

    fun scheduleOne(ctx: Context, slot: Slot, triggerMillis: Long, requestCode: Int) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = snoozePendingIntent(ctx, slot, requestCode)
        setAlarm(ctx, am, triggerMillis, pi)
    }

    private fun setAlarm(ctx: Context, am: AlarmManager, triggerMillis: Long, pi: PendingIntent) {
        try {
            if (canScheduleExact(ctx)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMillis, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMillis, pi)
        } catch (e: SecurityException) {
            try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMillis, pi) } catch (_: Exception) { }
        }
    }

    /** First future date+time this slot has any medication scheduled (checks
     *  the next 8 days so a once-a-week medication still gets its alarm). */
    fun nextSlotOccurrence(state: AppState, slot: Slot): Long? {
        val now = LocalDateTime.now()
        for (offset in 0..7) {
            val date = now.toLocalDate().plusDays(offset.toLong())
            if (state.medsForSlot(slot, date).isEmpty()) continue
            val target = LocalDateTime.of(date, slot.time(state))
            if (target.isAfter(now.plusMinutes(1))) return target.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }
        return null
    }

    fun nextOccurrence(time: LocalTime): Long {
        val now = LocalDateTime.now()
        var target = LocalDateTime.of(now.toLocalDate(), time)
        if (!target.isAfter(now.plusMinutes(1))) target = target.plusDays(1)
        return target.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }

    fun pendingIntent(ctx: Context, slot: Slot, requestCode: Int): PendingIntent {
        val intent = Intent(ctx, ReminderReceiver::class.java).putExtra(EXTRA_SLOT, slot.id)
        return PendingIntent.getBroadcast(ctx, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    fun snoozePendingIntent(ctx: Context, slot: Slot, requestCode: Int): PendingIntent {
        val intent = Intent(ctx, ReminderReceiver::class.java).putExtra(EXTRA_SLOT, slot.id)
        return PendingIntent.getBroadcast(ctx, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    fun followupPendingIntent(ctx: Context, slot: Slot, requestCode: Int): PendingIntent {
        val intent = Intent(ctx, ReminderReceiver::class.java).putExtra(EXTRA_SLOT, slot.id).putExtra(EXTRA_FOLLOWUP, true)
        return PendingIntent.getBroadcast(ctx, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    fun showNotification(ctx: Context, slot: Slot, meds: List<Med>, isTest: Boolean = false, missed: Boolean = false) {
        ensureChannel(ctx)
        val names = meds.joinToString(", ") { val d = it.displayDosageOn(); if (d.isNotBlank()) "${it.name} $d" else it.name }
        val title = when {
            isTest -> "💊 Medication reminders (test)"
            missed -> "⏰ Missed your ${slot.label} medications?"
            else -> "💊 ${slot.label} medications"
        }
        val body = if (isTest) "Test reminder — your medication reminders are working."
                   else if (missed) "Your ${slot.label} medication${if (meds.size == 1) "" else "s"} weren't marked taken yet: $names"
                   else "Time for your ${slot.label} medication${if (meds.size == 1) "" else "s"}: $names"

        val openIntent = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val openPi = PendingIntent.getActivity(ctx, 2000 + slot.ordinal, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        fun actionPi(action: String, req: Int): PendingIntent {
            val i = Intent(ctx, ReminderActionReceiver::class.java)
                .putExtra(EXTRA_SLOT, slot.id).putExtra(EXTRA_ACTION, action)
            return PendingIntent.getBroadcast(ctx, req, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openPi)
            .setAutoCancel(true)
        if (!isTest) {
            builder.addAction(android.R.drawable.ic_menu_agenda, "Mark all taken", actionPi("taken", 3000 + slot.ordinal))
            builder.addAction(android.R.drawable.ic_lock_idle_alarm, "Snooze 10 min", actionPi("snooze", 4000 + slot.ordinal))
            builder.addAction(android.R.drawable.ic_lock_idle_alarm, "Snooze 1h", actionPi("snooze1h", 4500 + slot.ordinal))
        }
        try {
            NotificationManagerCompat.from(ctx).notify(5000 + slot.ordinal, builder.build())
        } catch (e: SecurityException) { /* notification permission not granted yet */ }
    }

    /** True when Do Not Disturb (or any interruption filter) is currently on.
     *  Interruption filter only: vibrate/silent ringer mode is a normal ring
     *  setting, not DND — treating it as quiet time suppressed all speech. */
    fun isDndOn(ctx: Context): Boolean {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return false
        return runCatching { nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL }.getOrDefault(false)
    }

    /** True when the device is lying face down (gravity along -Z, sampled
     *  briefly via the accelerometer). Fails open (false) on timeout. */
    fun isFaceDown(ctx: Context, onResult: (Boolean) -> Unit) {
        val sm = ctx.getSystemService(android.hardware.SensorManager::class.java)
        val accel = sm?.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER)
        if (sm == null || accel == null) {
            onResult(false)
            return
        }
        var done = false
        val listener = object : android.hardware.SensorEventListener {
            override fun onSensorChanged(event: android.hardware.SensorEvent) {
                if (done) return
                done = true
                sm.unregisterListener(this)
                onResult(event.values[2] < -6.5f)
            }
            override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) {}
        }
        sm.registerListener(listener, accel, android.hardware.SensorManager.SENSOR_DELAY_NORMAL)
        Handler(Looper.getMainLooper()).postDelayed({
            if (!done) {
                done = true
                sm.unregisterListener(listener)
                onResult(false)
            }
        }, 900)
    }

    /** Spoken version of the reminder body (no emoji), for text-to-speech. */
    fun spokenReminderText(slot: Slot, meds: List<Med>, missed: Boolean = false): String {
        val names = meds.joinToString(", ") { val d = it.displayDosageOn(); if (d.isNotBlank()) "${it.name} $d" else it.name }
        return if (missed) {
            "Missed your ${slot.label} medications. They weren't marked taken yet: $names"
        } else {
            "Time for your ${slot.label} medications: $names"
        }
    }

    /** Speak [text] with the system TTS voice; [onDone] fires exactly once (also on failure/timeout). */
    fun speak(ctx: Context, text: String, onDone: () -> Unit = {}) {
        var tts: TextToSpeech? = null
        var finished = false
        fun finish() {
            if (finished) return
            finished = true
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            onDone()
        }
        val handler = Handler(Looper.getMainLooper())
        handler.postDelayed({ finish() }, 20_000)
        tts = TextToSpeech(ctx.applicationContext) { status ->
            if (finished) return@TextToSpeech
            if (status != TextToSpeech.SUCCESS) {
                finish()
                return@TextToSpeech
            }
            val langResult = tts?.setLanguage(java.util.Locale.getDefault())
            if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                finish()
                return@TextToSpeech
            }
            val params = Bundle().apply { putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "med-reminder") }
            val res = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "med-reminder")
            if (res != TextToSpeech.SUCCESS) finish()
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = finish()
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finish()
            override fun onError(utteranceId: String?, errorCode: Int) = finish()
        })
    }

    fun cancelNotification(ctx: Context, slot: Slot) {
        NotificationManagerCompat.from(ctx).cancel(5000 + slot.ordinal)
    }

    private fun isSlotNotificationActive(ctx: Context, slot: Slot): Boolean {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return false
        return runCatching { nm.activeNotifications.any { it.id == 5000 + slot.ordinal } }.getOrDefault(false)
    }

    /**
     * Reconcile today's slot notifications after doses are recorded in the app:
     * cancel a slot's notification once all its meds are taken today; if only
     * some are taken, refresh the visible notification to list just the rest.
     */
    fun dismissCompletedSlots(ctx: Context, state: AppState) {
        val today = LocalDate.now()
        for (slot in Slot.entries) {
            val meds = state.medsForSlot(slot, today)
            if (meds.isEmpty()) continue
            val remaining = meds.filterNot { state.isTaken(today, it.id, slot) || state.isSkipped(today, it.id, slot) }
            when {
                remaining.isEmpty() -> cancelNotification(ctx, slot)
                remaining.size < meds.size && isSlotNotificationActive(ctx, slot) ->
                    showNotification(ctx, slot, remaining)
            }
        }
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val slotId = intent.getStringExtra(Reminders.EXTRA_SLOT) ?: return
        val slot = Slot.fromId(slotId) ?: return
        val state = Store.load(context)
        val meds = state.dueMedsForSlot(slot)
        val isFollowup = intent.getBooleanExtra(Reminders.EXTRA_FOLLOWUP, false)
        // Skip (but still reschedule for tomorrow) if nothing due or all taken.
        if (meds.isNotEmpty() && !meds.all { state.isTaken(LocalDate.now(), it.id, slot) }) {
            Reminders.showNotification(context, slot, meds, missed = isFollowup)
            if (state.speakReminders) {
                // Keep the receiver (and process) alive until the utterance finishes.
                val pending = goAsync()
                Reminders.isFaceDown(context) { faceDown ->
                    val suppress = state.speakHonorDnd && (faceDown || Reminders.isDndOn(context))
                    if (!suppress) {
                        Reminders.speak(context, Reminders.spokenReminderText(slot, meds, missed = isFollowup)) { pending.finish() }
                    } else {
                        pending.finish()
                    }
                }
            }
        }
        Reminders.scheduleAll(context, state)
    }
}

class ReminderActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val slotId = intent.getStringExtra(Reminders.EXTRA_SLOT) ?: return
        val slot = Slot.fromId(slotId) ?: return
        val state = Store.load(context)
        when (intent.getStringExtra(Reminders.EXTRA_ACTION)) {
            "taken" -> {
                for (m in state.dueMedsForSlot(slot)) state.setTaken(m.id, slot, true)
                Store.save(context, state)
                MedWidgetProvider.updateAll(context)
                Reminders.cancelNotification(context, slot)
            }
            "snooze" -> {
                Reminders.cancelNotification(context, slot)
                Reminders.scheduleOne(context, slot, System.currentTimeMillis() + 10 * 60 * 1000, 6000 + slot.ordinal)
            }
            "snooze1h" -> {
                Reminders.cancelNotification(context, slot)
                Reminders.scheduleOne(context, slot, System.currentTimeMillis() + 60 * 60 * 1000, 6100 + slot.ordinal)
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Reminders.scheduleAll(context, Store.load(context))
    }
}
