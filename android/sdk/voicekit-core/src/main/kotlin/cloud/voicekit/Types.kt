package cloud.voicekit

import java.time.Instant
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The response of `POST /v1/tenants/{tenant_id}/agents/{external_user_id}/sdk-token`.
 * Your backend calls it with its VoiceKit API key (never the app) and passes the JSON on.
 * Parse it with [SdkToken.parse], which also accepts `{ "token": { ... } }`.
 */
data class SdkToken(
    /** "<expires>:<extension>", the SIP authorization user. */
    val sipUsername: String,
    /** Short-lived password (HMAC), valid until [expiresAt]. */
    val sipPassword: String,
    /** The tenant's SIP domain. */
    val sipDomain: String,
    /** The agent's extension number, e.g. "1000". */
    val extension: String,
    /** WebSocket URL, e.g. "wss://edge.voicekit.cloud/ws". */
    val wsUrl: String,
    val expiresAt: Instant,
    /** ISO 3166 alpha-2 country the tenant's local numbers are read in, when known. */
    val dialCountry: String? = null,
) {
    override fun toString() = "SdkToken(extension=$extension, sipDomain=$sipDomain, expiresAt=$expiresAt)"

    companion object {
        /** Parses the sdk-token JSON as your backend returned it. */
        fun parse(json: String): SdkToken {
            val root = MiniJson.parseObject(json)
            @Suppress("UNCHECKED_CAST")
            val obj = (root["token"] as? Map<String, Any?>) ?: root
            fun str(k: String) = obj[k] as? String ?: throw IllegalArgumentException("The sdk-token is missing \"$k\".")
            return SdkToken(
                sipUsername = str("sip_username"), sipPassword = str("sip_password"), sipDomain = str("sip_domain"),
                extension = str("extension"), wsUrl = str("ws_url"), expiresAt = Instant.parse(str("expires_at")),
                dialCountry = obj["dial_country"] as? String,
            )
        }
    }
}

enum class RegistrationState { IDLE, CONNECTING, REGISTERED, RECONNECTING, FAILED }

enum class CallDirection { INBOUND, OUTBOUND }

enum class CallStatus { RINGING, CALLING, CONNECTING, TALKING, HOLD, ENDED }

enum class EndOriginator { LOCAL, REMOTE, SYSTEM }

enum class CallWaiting { ALLOW, REJECT }

data class CallQuality(
    /** Seconds. */
    val jitter: Double? = null,
    /** 0-100 percent of inbound packets lost. */
    val packetLoss: Double? = null,
    /** Round-trip time in seconds. */
    val rtt: Double? = null,
    /** Estimated MOS, 1-4.5. */
    val mos: Double? = null,
    val codec: String? = null,
) {
    companion object {
        /** E-model approximation, the same as the web and iOS SDKs. */
        fun mos(rtt: Double?, jitter: Double?, packetLoss: Double?): Double? {
            if (rtt == null && jitter == null && packetLoss == null) return null
            val latency = (rtt ?: 0.0) * 1000 / 2 + (jitter ?: 0.0) * 1000 * 2 + 10
            var r = if (latency < 160) 93.2 - latency / 40 else 93.2 - (latency - 120) / 10
            r -= (packetLoss ?: 0.0) * 2.5
            r = max(0.0, min(100.0, r))
            val m = 1 + 0.035 * r + 0.000007 * r * (r - 60) * (100 - r)
            return (max(1.0, min(4.5, m)) * 100).roundToInt() / 100.0
        }
    }
}

data class CallEndInfo(
    val originator: EndOriginator,
    /** "Terminated", "Rejected", "Busy", "Unavailable", "Not Found", "Canceled", "Transferred", ... */
    val cause: String,
    val statusCode: Int?,
    /** Seconds the call was connected. */
    val duration: Int,
)

/** A call as plain data. */
data class CallInfo(
    val id: String,
    /** VoiceKit call id (`X-VK-Call-Id`), for the Calls API. */
    val callId: String?,
    val direction: CallDirection,
    val status: CallStatus,
    val number: String,
    val name: String,
    val queue: String?,
    /** `X-*` headers of an incoming call, lower-case names. */
    val headers: Map<String, String>,
    val muted: Boolean,
    val held: Boolean,
    val answeredAt: Instant?,
    val quality: CallQuality?,
    val end: CallEndInfo?,
) {
    val duration: Int get() = answeredAt?.let { max(0, ((System.currentTimeMillis() - it.toEpochMilli()) / 1000.0).roundToInt()) } ?: 0
}

class PhoneError(val code: Code, override val message: String) : Exception(message) {
    enum class Code(val wire: String) {
        TOKEN_FAILED("token_failed"), TOKEN_INVALID("token_invalid"), REGISTRATION_REFUSED("registration_refused"),
        MICROPHONE_DENIED("microphone_denied"), NOT_STARTED("not_started"), CALL_FAILED("call_failed"),
        INVALID_TARGET("invalid_target"),
    }

    override fun toString() = "${code.wire}: $message"
    override fun equals(other: Any?) = other is PhoneError && other.code == code && other.message == message
    override fun hashCode() = code.hashCode() * 31 + message.hashCode()
}

data class PhoneState(
    val registration: RegistrationState,
    val connected: Boolean,
    val extension: String?,
    /** Calls not yet ended, oldest first. */
    val calls: List<CallInfo>,
    val error: PhoneError?,
) {
    val incoming: CallInfo? get() = calls.lastOrNull { it.direction == CallDirection.INBOUND && it.status == CallStatus.RINGING }
    val active: CallInfo? get() = calls.lastOrNull { !(it.direction == CallDirection.INBOUND && it.status == CallStatus.RINGING) }
}

/** The audio side of one call. Callbacks may run on any thread. */
interface MediaSession {
    /** Creates and sets a local offer, waits for ICE gathering, returns the complete SDP. */
    fun createOffer(iceRestart: Boolean, done: (Result<String>) -> Unit)
    /** Sets the remote offer, creates and sets the answer, waits for ICE gathering. */
    fun createAnswer(offer: String, done: (Result<String>) -> Unit)
    /** Sets the answer to our last offer (may come twice: early media, then the 200). */
    fun setAnswer(sdp: String, done: (Throwable?) -> Unit)
    fun rollback()
    fun setHold(held: Boolean)
    fun setMuted(muted: Boolean)
    /** RFC 4733 tones; false when the media path cannot send them. */
    fun sendDtmf(tones: String): Boolean
    fun quality(done: (CallQuality?) -> Unit)
    fun close()
}

interface MediaEngine {
    fun makeSession(): MediaSession
}

/** Phone and call events, delivered on the configured executor (the main thread on Android). */
interface PhoneListener {
    fun onRegistrationChanged(phone: Phone, state: RegistrationState) {}
    fun onIncomingCall(phone: Phone, call: Call) {}
    fun onCallChanged(phone: Phone, call: Call) {}
    fun onCallEnded(phone: Phone, call: Call, info: CallEndInfo) {}
    fun onCallQuality(phone: Phone, call: Call, quality: CallQuality) {}
    fun onTransferResult(phone: Phone, call: Call, succeeded: Boolean, statusCode: Int?) {}
    fun onError(phone: Phone, error: PhoneError) {}
    fun onStateChanged(phone: Phone, state: PhoneState) {}
    /** The push token reached VoiceKit. `ready` false: the account has no push key for this app yet. */
    fun onPushRegistered(phone: Phone, ready: Boolean) {}
}

/** Just enough JSON for the sdk-token: objects, strings, numbers, booleans, null. */
internal object MiniJson {
    fun parseObject(text: String): Map<String, Any?> {
        val p = Parser(text)
        val v = p.value()
        @Suppress("UNCHECKED_CAST")
        return v as? Map<String, Any?> ?: throw IllegalArgumentException("Expected a JSON object.")
    }

    private class Parser(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(): Any? {
            ws()
            require(i < s.length) { "Unexpected end of JSON." }
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> { expect("true"); true }
                'f' -> { expect("false"); false }
                'n' -> { expect("null"); null }
                else -> num()
            }
        }
        fun expect(word: String) { require(s.startsWith(word, i)) { "Bad JSON at $i." }; i += word.length }
        fun obj(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++; ws()
            if (s[i] == '}') { i++; return m }
            while (true) {
                ws(); val k = str(); ws()
                require(s[i] == ':') { "Bad JSON at $i." }; i++
                m[k] = value(); ws()
                if (s[i] == ',') { i++; continue }
                require(s[i] == '}') { "Bad JSON at $i." }; i++
                return m
            }
        }
        fun arr(): List<Any?> {
            val l = mutableListOf<Any?>()
            i++; ws()
            if (s[i] == ']') { i++; return l }
            while (true) {
                l.add(value()); ws()
                if (s[i] == ',') { i++; continue }
                require(s[i] == ']') { "Bad JSON at $i." }; i++
                return l
            }
        }
        fun str(): String {
            require(s[i] == '"') { "Bad JSON at $i." }
            i++
            val sb = StringBuilder()
            while (s[i] != '"') {
                if (s[i] == '\\') {
                    i++
                    when (val c = s[i]) {
                        'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                        'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                        'u' -> { sb.append(s.substring(i + 1, i + 5).toInt(16).toChar()); i += 4 }
                        else -> sb.append(c)
                    }
                } else sb.append(s[i])
                i++
            }
            i++
            return sb.toString()
        }
        fun num(): Double {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            return s.substring(start, i).toDouble()
        }
    }
}
