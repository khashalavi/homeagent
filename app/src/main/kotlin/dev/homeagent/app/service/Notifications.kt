package dev.homeagent.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.homeagent.app.MainActivity
import dev.homeagent.app.R
import dev.homeagent.core.messaging.ConfirmationGate
import dev.homeagent.core.messaging.ConfirmationRequest
import dev.homeagent.core.schedule.DueNotifier
import dev.homeagent.core.schedule.ScheduleKind
import dev.homeagent.core.schedule.ScheduledItem
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class Notifications(private val context: Context) {
    init {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannels(
            listOf(
                channel(HUB, "Background service", NotificationManager.IMPORTANCE_LOW),
                // The ringer plays the sound for these.
                channel(RINGING, "Timers and alarms", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) },
                channel(REMINDERS, "Reminders", NotificationManager.IMPORTANCE_HIGH),
                channel(CONFIRM, "Message confirmation", NotificationManager.IMPORTANCE_HIGH),
                channel(PROBLEMS, "Problems", NotificationManager.IMPORTANCE_HIGH),
            ),
        )
    }

    fun hub(text: String): Notification = builder(HUB, "Home Agent", text)
        .setOngoing(true)
        .setSilent(true)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .addAction(R.drawable.ic_mic, "Talk", openApp(talk = true))
        .build()

    fun due(item: ScheduledItem, late: Boolean) {
        val rings = item.kind != ScheduleKind.REMINDER
        val text = if (late) "Was due earlier, while the phone was off" else kindLabel(item.kind)
        val builder = builder(if (rings) RINGING else REMINDERS, item.title, text)
            .setCategory(if (rings) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_REMINDER)
        if (rings) builder.setOngoing(true).addAction(R.drawable.ic_hub, "Stop", ActionReceiver.stopRinging(context))
        show(if (rings) RINGING_ID else item.id.hashCode(), builder.build())
    }

    fun problem(title: String, text: String) = show(title.hashCode(), builder(PROBLEMS, title, text).build())

    fun confirmation(request: ConfirmationRequest) {
        val send = NotificationCompat.Action.Builder(R.drawable.ic_hub, "Send", ActionReceiver.confirm(context, true))
            // Otherwise anyone could approve a message on the lock screen.
            .setAuthenticationRequired(true)
            .build()
        val notification = builder(CONFIRM, request.title, request.body)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(send)
            .addAction(R.drawable.ic_hub, "Don't send", ActionReceiver.confirm(context, false))
        show(CONFIRM_ID, notification.build())
    }

    fun cancel(id: Int) = NotificationManagerCompat.from(context).cancel(id)

    private fun show(id: Int, notification: Notification) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            NotificationManagerCompat.from(context).notify(id, notification)
        }
    }

    private fun builder(channel: String, title: String, text: String) = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_hub)
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        .setContentIntent(openApp(talk = false))
        .setAutoCancel(true)

    private fun openApp(talk: Boolean): PendingIntent = PendingIntent.getActivity(
        context,
        if (talk) 1 else 0,
        Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_TALK, talk)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun channel(id: String, name: String, importance: Int) = NotificationChannel(id, name, importance)

    private fun kindLabel(kind: ScheduleKind) = when (kind) {
        ScheduleKind.TIMER -> "Timer finished"
        ScheduleKind.ALARM -> "Alarm"
        ScheduleKind.REMINDER -> "Reminder"
    }

    companion object {
        const val HUB_ID = 1
        const val RINGING_ID = 2
        const val CONFIRM_ID = 3
        private const val HUB = "hub"
        private const val RINGING = "ringing"
        private const val REMINDERS = "reminders"
        private const val CONFIRM = "confirm"
        private const val PROBLEMS = "problems"
    }
}

/** Rings with the phone's alarm tone until stopped, for three minutes at most. */
class Ringer(private val context: Context, private val scope: CoroutineScope, private val onStopped: () -> Unit) {
    private val mutableRinging = MutableStateFlow(false)
    val ringing: StateFlow<Boolean> = mutableRinging.asStateFlow()
    private var job: Job? = null

    @Synchronized
    fun start() {
        job?.cancel()
        job = scope.launch(Dispatchers.Main) {
            val lock = context.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "homeagent:ringer")
            val player = MediaPlayer()
            lock.acquire(MAX_RING_MILLIS + 5_000)
            mutableRinging.value = true
            try {
                player.setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
                )
                player.setDataSource(context, tone())
                player.isLooping = true
                withContext(Dispatchers.IO) { player.prepare() }
                player.start()
                delay(MAX_RING_MILLIS)
            } finally {
                player.release()
                mutableRinging.value = false
                if (lock.isHeld) lock.release()
                onStopped()
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        onStopped()
    }

    private fun tone() = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM)
        ?: RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE)
        ?: throw IOException("The phone has no alarm tone")

    private companion object {
        const val MAX_RING_MILLIS = 3 * 60_000L
    }
}

class AndroidDueNotifier(private val notifications: Notifications, private val ringer: Ringer) : DueNotifier {
    override suspend fun notifyDue(item: ScheduledItem, late: Boolean) {
        // A timer that ended while the phone was off shouldn't start ringing hours later.
        if (item.kind != ScheduleKind.REMINDER && !late) ringer.start()
        notifications.due(item, late)
    }

    override suspend fun notifyProblem(title: String, text: String) = notifications.problem(title, text)
}

/** Asks on the screen and in a notification. No answer within a minute counts as no. */
class ScreenConfirmationGate(private val notifications: Notifications) : ConfirmationGate {
    data class Pending(val request: ConfirmationRequest, internal val answer: CompletableDeferred<Boolean>)

    private val mutex = Mutex()
    private val mutablePending = MutableStateFlow<Pending?>(null)
    val pending: StateFlow<Pending?> = mutablePending.asStateFlow()

    override suspend fun confirm(request: ConfirmationRequest): Boolean = mutex.withLock {
        val question = Pending(request, CompletableDeferred())
        mutablePending.value = question
        notifications.confirmation(request)
        try {
            withTimeoutOrNull(60_000) { question.answer.await() } ?: false
        } finally {
            mutablePending.value = null
            notifications.cancel(Notifications.CONFIRM_ID)
        }
    }

    fun answer(approved: Boolean) {
        mutablePending.value?.answer?.complete(approved)
    }
}
