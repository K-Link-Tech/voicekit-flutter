package cloud.voicekit.android

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import cloud.voicekit.CallWaiting
import cloud.voicekit.Phone
import cloud.voicekit.PushMessage
import cloud.voicekit.PushPlatform
import cloud.voicekit.PushRegistration
import cloud.voicekit.TokenProvider
import java.util.UUID
import java.util.concurrent.Executor

/** Entry point of the Android SDK. */
object VoiceKit {
    private val mainExecutor = Executor { r -> Handler(Looper.getMainLooper()).post(r) }
    private val main = Handler(Looper.getMainLooper())

    /** The phone [createPhone] made last: the one pushes and notification buttons act on. */
    @Volatile private var current: Phone? = null

    /** Small icon of the incoming call notification. 0: the app's icon. */
    @JvmStatic var notificationIconRes: Int = 0

    internal fun notificationIcon(context: Context): Int =
        notificationIconRes.takeIf { it != 0 } ?: context.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.sym_call_incoming

    /**
     * A phone with WebRTC audio. Listener callbacks run on the main thread, and the phone
     * reconnects by itself when the network changes.
     *
     * @param tokenProvider fetches the sdk-token from YOUR backend (called on a background thread).
     */
    @JvmStatic
    @JvmOverloads
    fun createPhone(
        context: Context,
        tokenProvider: TokenProvider,
        displayName: String? = null,
        callWaiting: CallWaiting = CallWaiting.ALLOW,
        iceServers: List<IceServer> = emptyList(),
        logger: ((String) -> Unit)? = null,
    ): Phone {
        val app = context.applicationContext
        val config = Phone.Config(
            tokenProvider = tokenProvider,
            displayName = displayName,
            callWaiting = callWaiting,
            instanceId = instanceId(app),
            callbackExecutor = mainExecutor,
            logger = logger,
            platform = "Android",
        )
        val phone = Phone(config, WebRTCMediaEngine(app, iceServers))
        watchNetwork(app, phone)
        CallNotifications.init(app)
        current?.removeListener(CallNotifications)
        phone.addListener(CallNotifications)
        current = phone
        return phone
    }

    /**
     * Gives VoiceKit the phone's Firebase token, so calls wake the app when it is closed. Call it
     * with the token from `FirebaseMessaging.getToken()` and again from `onNewToken`. Your VoiceKit
     * account needs a Firebase key for this app (Dashboard, Push notifications).
     */
    @JvmStatic
    fun setPushToken(phone: Phone, context: Context, fcmToken: String) =
        phone.setPushToken(PushRegistration(fcmToken, context.packageName, PushPlatform.FCM))

    /** True for a VoiceKit push (pass `RemoteMessage.data`). */
    @JvmStatic
    fun isVoiceKitPush(data: Map<String, String>): Boolean = PushMessage.isVoiceKit(data)

    /**
     * Handles a VoiceKit push from `FirebaseMessagingService.onMessageReceived`: connects the
     * phone and, when the app is in the background, shows the incoming call notification. The
     * call arrives on the phone a moment later as usual ([cloud.voicekit.PhoneListener.onIncomingCall]).
     * Create the phone first (in `Application.onCreate`, so it exists when a push starts the app).
     * Returns false for a push that is not VoiceKit's.
     */
    @JvmStatic
    @JvmOverloads
    fun handlePush(context: Context, data: Map<String, String>, phone: Phone? = current): Boolean {
        val message = PushMessage.parse(data) ?: return false
        val p = phone ?: return false
        CallNotifications.init(context)
        main.post { CallNotifications.onPush(p, message) }
        return true
    }

    /**
     * Call from your launcher activity's `onCreate` and `onNewIntent`. When the user tapped
     * Answer on the notification, it answers the call (now or as soon as it arrives) and returns
     * true; show your call screen then. Also true when they tapped the notification itself.
     */
    @JvmStatic
    fun handleIntent(intent: Intent?): Boolean {
        val id = intent?.getStringExtra(CallNotifications.EXTRA_CALL) ?: return false
        when (intent.action) {
            CallNotifications.ACTION_ANSWER -> CallNotifications.answer(id)
            CallNotifications.ACTION_SHOW -> {}
            else -> return false
        }
        intent.removeExtra(CallNotifications.EXTRA_CALL)
        return true
    }

    /** True when the app may record audio (ask for RECORD_AUDIO before the first call). */
    @JvmStatic
    fun hasMicrophonePermission(context: Context) =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Plays call audio on the loudspeaker (true) or the earpiece / headset (false). */
    @JvmStatic
    fun setSpeaker(context: Context, on: Boolean) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= 31) {
            if (on) {
                am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { am.setCommunicationDevice(it) }
            } else {
                am.clearCommunicationDevice()
            }
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = on
        }
    }

    @JvmStatic
    fun isSpeakerOn(context: Context): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return if (Build.VERSION.SDK_INT >= 31) am.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        else @Suppress("DEPRECATION") am.isSpeakerphoneOn
    }

    private fun instanceId(context: Context): String {
        val prefs = context.getSharedPreferences("cloud.voicekit", Context.MODE_PRIVATE)
        return prefs.getString("instance-id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("instance-id", it).apply()
        }
    }

    private fun watchNetwork(context: Context, phone: Phone) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        if (context.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE) != PackageManager.PERMISSION_GRANTED) return
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val kind = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                    else -> "other"
                }
                phone.onNetworkChanged("$kind:$network")
            }

            override fun onLost(network: Network) = phone.onNetworkChanged(null)
        })
    }
}
