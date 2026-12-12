package cloud.voicekit.flutter

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import cloud.voicekit.AttendedTransfer
import cloud.voicekit.Call
import cloud.voicekit.CallEndInfo
import cloud.voicekit.CallInfo
import cloud.voicekit.CallQuality
import cloud.voicekit.CallWaiting
import cloud.voicekit.Phone
import cloud.voicekit.PhoneError
import cloud.voicekit.PhoneListener
import cloud.voicekit.PhoneState
import cloud.voicekit.RegistrationState
import cloud.voicekit.SdkToken
import cloud.voicekit.android.VoiceKit
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Flutter plugin over the VoiceKit Android SDK. One phone per process, shared by every Flutter
 * engine (the app's, and the one firebase_messaging starts for background pushes).
 */
class VoiceKitPlugin :
    FlutterPlugin,
    MethodChannel.MethodCallHandler,
    EventChannel.StreamHandler,
    ActivityAware,
    PluginRegistry.NewIntentListener,
    PluginRegistry.RequestPermissionsResultListener {

    private lateinit var context: Context
    private lateinit var methods: MethodChannel
    private lateinit var events: EventChannel
    private var sink: EventChannel.EventSink? = null
    private var activity: ActivityPluginBinding? = null
    private var permissionResult: MethodChannel.Result? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        methods = MethodChannel(binding.binaryMessenger, "cloud.voicekit/phone")
        methods.setMethodCallHandler(this)
        events = EventChannel(binding.binaryMessenger, "cloud.voicekit/events")
        events.setStreamHandler(this)
        plugins.add(this)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        methods.setMethodCallHandler(null)
        events.setStreamHandler(null)
        sink = null
        plugins.remove(this)
        if (tokenSource == this) tokenSource = plugins.lastOrNull { it.started }
    }

    /** This engine called `start` (it has a Dart token provider). */
    private var started = false

    // Events

    override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
        sink = events
        phone?.let { events.success(mapOf("type" to "state", "state" to it.state.toMap())) }
    }

    override fun onCancel(arguments: Any?) {
        sink = null
    }

    // Activity: notification taps, permission prompts

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding
        binding.addOnNewIntentListener(this)
        binding.addRequestPermissionsResultListener(this)
        VoiceKit.handleIntent(binding.activity.intent)
    }

    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = onAttachedToActivity(binding)

    override fun onDetachedFromActivity() {
        activity?.removeOnNewIntentListener(this)
        activity?.removeRequestPermissionsResultListener(this)
        activity = null
    }

    override fun onNewIntent(intent: Intent): Boolean = VoiceKit.handleIntent(intent)

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray): Boolean {
        if (requestCode != PERMISSION_REQUEST) return false
        permissionResult?.success(VoiceKit.hasMicrophonePermission(context))
        permissionResult = null
        return true
    }

    // Commands

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        try {
            when (call.method) {
                "start" -> {
                    started = true
                    tokenSource = this
                    val p = ensurePhone(context, call.argument<String>("displayName"), call.argument<Boolean>("callWaiting") != false)
                    // Never restart a working phone: a push may have started it in another engine
                    // and a call may be up. Idle or failed: start; reconnecting: try now.
                    p.reconnectNow()
                    result.success(null)
                }
                "stop" -> {
                    phone?.stop()
                    result.success(null)
                }
                "call" -> {
                    val headers = call.argument<Map<String, String>>("headers") ?: emptyMap()
                    val c = requirePhone().call(call.argument<String>("target") ?: "", headers)
                    result.success(c.info.toMap())
                }
                "answer" -> {
                    val id = call.argument<String>("id")
                    if (id == null) requirePhone().answer() else requireCall(id).answer()
                    result.success(null)
                }
                "reject" -> { requireCall(call).reject(); result.success(null) }
                "hangup" -> { requireCall(call).hangup(); result.success(null) }
                "setMuted" -> { requireCall(call).setMuted(call.argument<Boolean>("on") == true); result.success(null) }
                "setOnHold" -> { requireCall(call).setOnHold(call.argument<Boolean>("on") == true); result.success(null) }
                "sendDtmf" -> { requireCall(call).sendDtmf(call.argument<String>("digits") ?: ""); result.success(null) }
                "blindTransfer" -> { requireCall(call).blindTransfer(call.argument<String>("target") ?: ""); result.success(null) }
                "attendedTransfer" -> {
                    val t = requireCall(call).attendedTransfer(call.argument<String>("target") ?: "")
                    val id = UUID.randomUUID().toString()
                    transfers[id] = t
                    result.success(mapOf("transferId" to id, "consult" to t.consult.info.toMap()))
                }
                "completeTransfer" -> { transfers.remove(call.argument<String>("transferId"))?.complete(); result.success(null) }
                "cancelTransfer" -> { transfers.remove(call.argument<String>("transferId"))?.cancel(); result.success(null) }
                "setSpeaker" -> { VoiceKit.setSpeaker(context, call.argument<Boolean>("on") == true); result.success(null) }
                "isSpeakerOn" -> result.success(VoiceKit.isSpeakerOn(context))
                "requestPermissions" -> requestPermissions(result)
                "setPushToken" -> {
                    val token = call.argument<String>("token") ?: ""
                    pushToken = token
                    phone?.let { VoiceKit.setPushToken(it, context, token) }
                    result.success(null)
                }
                "removePushToken" -> {
                    pushToken = null
                    phone?.removePushToken()
                    result.success(null)
                }
                "getState" -> result.success(phone?.let { it.state.toMap() })
                "handlePush" -> {
                    val data = call.argument<Map<String, String>>("data") ?: emptyMap()
                    result.success(VoiceKit.handlePush(context, data, phone))
                }
                else -> result.notImplemented()
            }
        } catch (e: PhoneError) {
            result.error(e.code.wire, e.message, null)
        } catch (e: Exception) {
            result.error("call_failed", e.message ?: e.toString(), null)
        }
    }

    private fun requestPermissions(result: MethodChannel.Result) {
        val wanted = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
        }.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        val a: Activity? = activity?.activity
        if (wanted.isEmpty() || a == null) {
            result.success(VoiceKit.hasMicrophonePermission(context))
            return
        }
        permissionResult?.success(VoiceKit.hasMicrophonePermission(context))
        permissionResult = result
        a.requestPermissions(wanted.toTypedArray(), PERMISSION_REQUEST)
    }

    private fun requirePhone(): Phone =
        phone ?: throw PhoneError(PhoneError.Code.NOT_STARTED, "Call VoiceKit.start first.")

    private fun requireCall(call: MethodCall): Call = requireCall(call.argument<String>("id") ?: "")

    private fun requireCall(id: String): Call =
        requirePhone().findCall(id) ?: throw PhoneError(PhoneError.Code.CALL_FAILED, "No call $id on this phone.")

    /** Fetches the token from Dart: runs on the SDK's background thread, so it may wait. */
    private fun fetchToken(): SdkToken {
        val source = tokenSource ?: throw PhoneError(PhoneError.Code.TOKEN_FAILED, "VoiceKit.start was not called.")
        val done = CountDownLatch(1)
        val out = AtomicReference<Result<String>>()
        main.post {
            source.methods.invokeMethod("fetchToken", null, object : MethodChannel.Result {
                override fun success(result: Any?) {
                    out.set(if (result is String) Result.success(result) else Result.failure(PhoneError(PhoneError.Code.TOKEN_INVALID, "The token provider returned no JSON text.")))
                    done.countDown()
                }

                override fun error(code: String, message: String?, details: Any?) {
                    out.set(Result.failure(PhoneError(PhoneError.Code.TOKEN_FAILED, message ?: code)))
                    done.countDown()
                }

                override fun notImplemented() {
                    out.set(Result.failure(PhoneError(PhoneError.Code.TOKEN_FAILED, "No Dart token provider.")))
                    done.countDown()
                }
            })
        }
        if (!done.await(TOKEN_TIMEOUT_SEC, TimeUnit.SECONDS)) {
            throw PhoneError(PhoneError.Code.TOKEN_FAILED, "The token provider did not answer within $TOKEN_TIMEOUT_SEC s.")
        }
        val json = out.get().getOrThrow()
        return try {
            SdkToken.parse(json)
        } catch (e: IllegalArgumentException) {
            throw PhoneError(PhoneError.Code.TOKEN_INVALID, e.message ?: "Not an sdk-token.")
        }
    }

    companion object {
        private const val PERMISSION_REQUEST = 0x564b
        private const val TOKEN_TIMEOUT_SEC = 30L
        private val main = Handler(Looper.getMainLooper())
        private val plugins = CopyOnWriteArrayList<VoiceKitPlugin>()
        private val transfers = java.util.concurrent.ConcurrentHashMap<String, AttendedTransfer>()

        /** The engine whose Dart code supplies tokens: the last one that called `start`. */
        @Volatile private var tokenSource: VoiceKitPlugin? = null
        @Volatile private var phone: Phone? = null
        @Volatile private var pushToken: String? = null

        private fun ensurePhone(context: Context, displayName: String?, callWaiting: Boolean): Phone {
            phone?.let { return it }
            val p = VoiceKit.createPhone(
                context,
                tokenProvider = { tokenSource?.fetchToken() ?: throw PhoneError(PhoneError.Code.TOKEN_FAILED, "VoiceKit.start was not called.") },
                displayName = displayName,
                callWaiting = if (callWaiting) CallWaiting.ALLOW else CallWaiting.REJECT,
            )
            p.addListener(Forwarder)
            phone = p
            pushToken?.let { VoiceKit.setPushToken(p, context, it) }
            return p
        }

        private fun emit(event: Map<String, Any?>) {
            for (pl in plugins) pl.sink?.success(event)
        }

        /** Phone events to every engine listening (callbacks run on the main thread). */
        private object Forwarder : PhoneListener {
            override fun onRegistrationChanged(phone: Phone, state: RegistrationState) =
                emit(mapOf("type" to "registration", "state" to state.name.lowercase()))

            override fun onIncomingCall(phone: Phone, call: Call) = emit(mapOf("type" to "incoming", "call" to call.info.toMap()))

            override fun onCallChanged(phone: Phone, call: Call) = emit(mapOf("type" to "callChanged", "call" to call.info.toMap()))

            override fun onCallEnded(phone: Phone, call: Call, info: CallEndInfo) {
                transfers.entries.removeIf { (_, t) -> t.original == call || t.consult == call }
                emit(mapOf("type" to "callEnded", "call" to call.info.toMap(), "end" to info.toMap()))
            }

            override fun onCallQuality(phone: Phone, call: Call, quality: CallQuality) =
                emit(mapOf("type" to "quality", "call" to call.info.toMap(), "quality" to quality.toMap()))

            override fun onTransferResult(phone: Phone, call: Call, succeeded: Boolean, statusCode: Int?) =
                emit(mapOf("type" to "transfer", "call" to call.info.toMap(), "succeeded" to succeeded, "statusCode" to statusCode))

            override fun onError(phone: Phone, error: PhoneError) = emit(mapOf("type" to "error", "error" to error.toMap()))

            override fun onStateChanged(phone: Phone, state: PhoneState) = emit(mapOf("type" to "state", "state" to state.toMap()))

            override fun onPushRegistered(phone: Phone, ready: Boolean) = emit(mapOf("type" to "pushRegistered", "ready" to ready))
        }
    }
}

internal fun CallQuality.toMap() = mapOf("jitter" to jitter, "packetLoss" to packetLoss, "rtt" to rtt, "mos" to mos, "codec" to codec)

internal fun CallEndInfo.toMap() =
    mapOf("originator" to originator.name.lowercase(), "cause" to cause, "statusCode" to statusCode, "duration" to duration)

internal fun PhoneError.toMap() = mapOf("code" to code.wire, "message" to message)

internal fun CallInfo.toMap(): Map<String, Any?> = mapOf(
    "id" to id,
    "callId" to callId,
    "direction" to direction.name.lowercase(),
    "status" to status.name.lowercase(),
    "number" to number,
    "name" to name,
    "queue" to queue,
    "headers" to headers,
    "muted" to muted,
    "held" to held,
    "answeredAt" to answeredAt?.toEpochMilli(),
    "quality" to quality?.toMap(),
    "end" to end?.toMap(),
)

internal fun PhoneState.toMap() = mapOf(
    "registration" to registration.name.lowercase(),
    "connected" to connected,
    "extension" to extension,
    "calls" to calls.map { it.toMap() },
    "error" to error?.toMap(),
)
