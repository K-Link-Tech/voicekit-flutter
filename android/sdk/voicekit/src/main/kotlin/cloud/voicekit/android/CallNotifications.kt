package cloud.voicekit.android

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.ServiceCompat
import cloud.voicekit.Call
import cloud.voicekit.CallEndInfo
import cloud.voicekit.CallStatus
import cloud.voicekit.Phone
import cloud.voicekit.PhoneListener
import cloud.voicekit.PushMessage

/**
 * The incoming call notification shown while the app is in the background, for calls that woke
 * the app by push and for calls that reach a phone already connected. Everything runs on the
 * main thread.
 */
internal object CallNotifications : PhoneListener {
    const val ACTION_ANSWER = "cloud.voicekit.ANSWER"
    const val ACTION_SHOW = "cloud.voicekit.SHOW"
    const val ACTION_DECLINE = "cloud.voicekit.DECLINE"
    const val ACTION_HANGUP = "cloud.voicekit.HANGUP"
    const val EXTRA_CALL = "cloud.voicekit.call_id"

    private const val CHANNEL_RING = "voicekit_incoming"
    private const val CHANNEL_ONGOING = "voicekit_ongoing"
    internal const val NOTIFICATION_ID = 0x564B

    /** How long a pushed call may take to arrive before the notification is taken down. */
    private const val ARRIVAL_TIMEOUT_MS = 20_000L

    private enum class Wish { NONE, ANSWER, DECLINE }

    private class Pending(val message: PushMessage, var wish: Wish, val timeout: Runnable)

    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context

    /** Pushed calls that have not arrived yet, by VoiceKit call id. */
    private val pending = HashMap<String, Pending>()
    /** The call the notification is about: a VoiceKit call id or, without one, the SDK call id. */
    private var shown: String? = null
    private var shownCall: Call? = null

    fun init(context: Context) {
        if (!::app.isInitialized) app = context.applicationContext
    }

    private fun key(call: Call) = call.info.callId ?: call.info.id

    // MARK: Push

    fun onPush(phone: Phone, message: PushMessage) {
        if (message.isCancel) {
            val arrived = System.currentTimeMillis()
            phone.handleCancelPush(message)
            // Every queue round has the same call id: a late cancel from an earlier round must not
            // drop the next round's push or hide its notification.
            val p = pending[message.callId]
            val cancelSent = message.sentAt
            val newerPush = p != null && cancelSent != null && (p.message.sentAt ?: 0) > cancelSent
            if (p != null && !newerPush) {
                pending.remove(message.callId)
                main.removeCallbacks(p.timeout)
            }
            if (shown != message.callId || newerPush) return
            val call = shownCall
            if (call == null || (call.info.status == CallStatus.RINGING && phone.cancelPushEnds(call, message, arrived))) dismiss()
            return
        }
        if (pending.containsKey(message.callId)) return
        // Idle, failed or waiting out a reconnect backoff (Android cuts a background app's network
        // within seconds): connect now, or the caller gives up first.
        phone.reconnectNow()
        // Already here: the phone was connected and the call came straight in.
        if (phone.state.calls.any { it.callId == message.callId }) return
        val timeout = Runnable {
            if (pending.remove(message.callId) != null && shown == message.callId && shownCall == null) dismiss()
        }
        pending[message.callId] = Pending(message, Wish.NONE, timeout)
        main.postDelayed(timeout, ARRIVAL_TIMEOUT_MS)
        if (!inForeground()) showRinging(message.callId, message.name ?: message.from, message.from, startService = true)
    }

    // MARK: Actions from the notification

    fun answer(callId: String) {
        val call = shownCall?.takeIf { key(it) == callId }
        if (call != null) {
            if (call.info.status == CallStatus.RINGING) call.answer()
        } else {
            pending[callId]?.wish = Wish.ANSWER
        }
    }

    fun decline(callId: String) {
        val call = shownCall?.takeIf { key(it) == callId }
        if (call != null) {
            call.reject()
        } else {
            pending[callId]?.wish = Wish.DECLINE
        }
        dismiss()
    }

    fun hangup(callId: String) {
        shownCall?.takeIf { key(it) == callId }?.hangup()
        dismiss()
    }

    // MARK: PhoneListener

    override fun onIncomingCall(phone: Phone, call: Call) {
        val id = key(call)
        val p = call.info.callId?.let { pending.remove(it) }
        if (p != null) main.removeCallbacks(p.timeout)
        when (p?.wish) {
            Wish.ANSWER -> { shownCall = call; shown = id; call.answer(); return }
            Wish.DECLINE -> { call.reject(); return }
            else -> {}
        }
        if (shown == id) {
            // The push already shows this call, with the same call id behind Answer and Decline.
            // Posting it again stops the ringtone on some phones (OPPO, Android 12), so only link it.
            shownCall = call
        } else if (shown == null && !inForeground()) {
            shownCall = call
            showRinging(id, call.info.name.ifEmpty { call.info.number }, call.info.number, startService = true)
        }
    }

    override fun onCallChanged(phone: Phone, call: Call) {
        // Any connected call (answered in the app, or outgoing) gets the ongoing notification
        // and the foreground service, so it keeps its audio when the app goes to the background.
        if (shownCall == null && shown == null && call.info.status in setOf(CallStatus.CONNECTING, CallStatus.TALKING)) shownCall = call
        if (shownCall !== call) return
        when (call.info.status) {
            CallStatus.CONNECTING, CallStatus.TALKING, CallStatus.HOLD -> showOngoing(call)
            else -> {}
        }
    }

    override fun onCallEnded(phone: Phone, call: Call, info: CallEndInfo) {
        if (shownCall === call) dismiss()
    }

    // MARK: Notifications

    private fun showRinging(id: String, title: String, number: String, startService: Boolean) {
        channels()
        shown = id
        val person = Person.Builder().setName(title.ifEmpty { "Unknown caller" }).setImportant(true).build()
        val n = NotificationCompat.Builder(app, CHANNEL_RING)
            .setSmallIcon(VoiceKit.notificationIcon(app))
            .setContentTitle(title.ifEmpty { "Unknown caller" })
            .setContentText(if (number.isNotEmpty() && number != title) "Incoming call from $number" else "Incoming call")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            // Public on the notification itself: Android ignores the channel's lockscreenVisibility
            // set by an app, so on phones that hide sensitive content the call showed as hidden
            // text on the lock screen, with no caller and no Answer or Decline.
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(false)
            .setFullScreenIntent(activityIntent(ACTION_SHOW, id, 1), true)
            .setContentIntent(activityIntent(ACTION_SHOW, id, 1))
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(person, broadcast(ACTION_DECLINE, id, 2), activityIntent(ACTION_ANSWER, id, 3)))
            .build()
        n.flags = n.flags or Notification.FLAG_INSISTENT
        post(n, startService, microphone = false)
    }

    private fun showOngoing(call: Call) {
        channels()
        val id = key(call)
        shown = id
        val title = call.info.name.ifEmpty { call.info.number }.ifEmpty { "Call" }
        val person = Person.Builder().setName(title).build()
        val n = NotificationCompat.Builder(app, CHANNEL_ONGOING)
            .setSmallIcon(VoiceKit.notificationIcon(app))
            .setContentTitle(title)
            .setContentText("On a call")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            // Public on the notification itself: Android ignores the channel's lockscreenVisibility
            // set by an app, so on phones that hide sensitive content the call showed as hidden
            // text on the lock screen, with no caller and no Answer or Decline.
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setUsesChronometer(true)
            .setContentIntent(activityIntent(ACTION_SHOW, id, 4))
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(person, broadcast(ACTION_HANGUP, id, 5)))
            .build()
        // Answered: the app is in front, so it may now keep the microphone in the background.
        post(n, startService = true, microphone = true)
    }

    private fun post(n: Notification, startService: Boolean, microphone: Boolean) {
        CallService.notification = n
        CallService.microphone = microphone
        if (startService || CallService.running) {
            try {
                val intent = Intent(app, CallService::class.java)
                if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
                return
            } catch (_: Exception) {
                // Not allowed to start a foreground service now: show the notification alone.
            }
        }
        try {
            (app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, n)
        } catch (_: SecurityException) {
            // No notification permission.
        }
    }

    private fun dismiss() {
        shown = null
        shownCall = null
        CallService.notification = null
        (app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_ID)
        if (CallService.running) app.stopService(Intent(app, CallService::class.java))
    }

    private fun channels() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_RING) == null) {
            val ring = NotificationChannel(CHANNEL_RING, "Incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(ring)
        }
        if (nm.getNotificationChannel(CHANNEL_ONGOING) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ONGOING, "Ongoing calls", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun activityIntent(action: String, id: String, code: Int): PendingIntent {
        val launch = app.packageManager.getLaunchIntentForPackage(app.packageName) ?: Intent()
        launch.action = action
        launch.putExtra(EXTRA_CALL, id)
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(app, code, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun broadcast(action: String, id: String, code: Int): PendingIntent {
        val i = Intent(app, ActionReceiver::class.java).setAction(action).putExtra(EXTRA_CALL, id)
        return PendingIntent.getBroadcast(app, code, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun inForeground(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }
}

/** Decline and hang up, from the notification. */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        CallNotifications.init(context)
        val id = intent.getStringExtra(CallNotifications.EXTRA_CALL) ?: return
        when (intent.action) {
            CallNotifications.ACTION_DECLINE -> CallNotifications.decline(id)
            CallNotifications.ACTION_HANGUP -> CallNotifications.hangup(id)
        }
    }
}

/** Keeps the app running while a call rings or is in progress in the background. */
class CallService : Service() {
    companion object {
        @Volatile internal var notification: Notification? = null
        @Volatile internal var microphone = false
        @Volatile internal var running = false
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = notification
        if (n == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        var type = 0
        if (Build.VERSION.SDK_INT >= 29) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            if (microphone && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        try {
            ServiceCompat.startForeground(this, CallNotifications.NOTIFICATION_ID, n, type)
        } catch (_: Exception) {
            // The microphone type needs the app in front; keep the call type alone.
            try {
                ServiceCompat.startForeground(this, CallNotifications.NOTIFICATION_ID, n,
                    if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL else 0)
            } catch (_: Exception) {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        running = true
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }
}
