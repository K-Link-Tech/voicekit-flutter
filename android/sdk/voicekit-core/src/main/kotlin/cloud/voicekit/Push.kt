package cloud.voicekit

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Which push service a phone's token belongs to. */
enum class PushPlatform(val wire: String) {
    /** iOS VoIP push (PushKit). */
    APNS("apns"),
    /** Android, Firebase Cloud Messaging. */
    FCM("fcm"),
}

/** The phone's push token, as the app got it from Firebase (or PushKit on iOS). */
data class PushRegistration(
    val token: String,
    /** The app's package name (Android) or bundle id (iOS): the app the push key is for. */
    val appId: String,
    val platform: PushPlatform,
    /** iOS debug build (APNs development environment). */
    val sandbox: Boolean = false,
)

/**
 * A push from VoiceKit. Firebase delivers its data as `vk_`-prefixed strings; pass the message's
 * data map to [parse]. Not a VoiceKit push: null.
 */
data class PushMessage(
    /** "call" (ringing) or "cancel" (stopped ringing: answered elsewhere or the caller left). */
    val type: String,
    /** The VoiceKit call id, the same as [CallInfo.callId] once the call arrives. */
    val callId: String,
    /** Caller number. */
    val from: String,
    /** Caller name, when known. */
    val name: String?,
    /** The extension called. */
    val extension: String?,
    /** The queue, for queue calls. */
    val queue: String?,
    /** For cancels: "answered" or "ended". */
    val reason: String?,
    /** When VoiceKit sent it (epoch milliseconds). */
    val sentAt: Long?,
) {
    val isCall: Boolean get() = type == "call"
    val isCancel: Boolean get() = type == "cancel"

    companion object {
        /** True for data from a VoiceKit push (`vk_type` present). */
        @JvmStatic
        fun isVoiceKit(data: Map<String, String>): Boolean = data.containsKey("vk_type")

        @JvmStatic
        fun parse(data: Map<String, String>): PushMessage? {
            val type = data["vk_type"] ?: return null
            val callId = data["vk_call_id"] ?: return null
            return PushMessage(
                type = type,
                callId = callId,
                from = data["vk_from"] ?: "",
                name = data["vk_name"]?.takeIf { it.isNotEmpty() },
                extension = data["vk_extension"],
                queue = data["vk_queue"]?.takeIf { it.isNotEmpty() },
                reason = data["vk_reason"],
                sentAt = data["vk_sent_at"]?.toLongOrNull(),
            )
        }
    }
}

/** HTTP for the push device API (replaced in tests). Returns the status and body. */
fun interface PushHttp {
    fun send(method: String, url: String, authorization: String, json: String): Pair<Int, String>
}

internal class OkHttpPushHttp : PushHttp {
    private val client = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()

    override fun send(method: String, url: String, authorization: String, json: String): Pair<Int, String> {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", authorization)
            .method(method, json.toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(req).execute().use { return it.code to (it.body?.string() ?: "") }
    }
}

internal object PushJson {
    fun esc(s: String): String {
        val b = StringBuilder("\"")
        for (c in s) when {
            c == '"' -> b.append("\\\"")
            c == '\\' -> b.append("\\\\")
            c < ' ' -> b.append(String.format("\\u%04x", c.code))
            else -> b.append(c)
        }
        return b.append('"').toString()
    }

    fun device(t: SdkToken, deviceId: String, p: PushRegistration?): String = buildString {
        append("{\"sip_domain\":").append(esc(t.sipDomain)).append(",\"device_id\":").append(esc(deviceId))
        if (p != null) {
            append(",\"platform\":").append(esc(p.platform.wire))
            append(",\"app_id\":").append(esc(p.appId))
            append(",\"token\":").append(esc(p.token))
            append(",\"sandbox\":").append(p.sandbox)
        }
        append('}')
    }

    /** HTTP Basic with the SIP credentials: the API checks them like the edge does. */
    fun basic(t: SdkToken): String =
        "Basic " + Base64.getEncoder().encodeToString("${t.sipUsername}:${t.sipPassword}".toByteArray())
}
