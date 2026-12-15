package cloud.voicekit

import cloud.voicekit.sip.Digest
import cloud.voicekit.sip.DigestChallenge
import cloud.voicekit.sip.NameAddr
import cloud.voicekit.sip.SipMessage
import cloud.voicekit.sip.SipRandom
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Gets a fresh sdk-token from your backend. Called on a background thread; may block. */
fun interface TokenProvider {
    @Throws(Exception::class)
    fun fetchToken(): SdkToken
}

/**
 * A VoiceKit softphone: registers one extension over secure WebSocket and makes and takes calls.
 * Thread-safe. On Android create it with `VoiceKit.createPhone(context, config)`.
 */
class Phone(
    val config: Config,
    internal val media: MediaEngine,
    private val makeTransport: () -> SipTransport = { WebSocketTransport() },
) {
    class Config(
        /** Called on `start()`, before each expiry and after the edge refuses the credentials. */
        val tokenProvider: TokenProvider,
        /** Display name sent with outgoing calls. */
        val displayName: String? = null,
        /** Extra User-Agent text. */
        val userAgent: String? = null,
        val registerExpires: Int = 300,
        val callWaiting: CallWaiting = CallWaiting.ALLOW,
        val reconnectMinDelay: Double = 2.0,
        val reconnectMaxDelay: Double = 30.0,
        /** Seconds between quality samples; 0 turns them off. */
        val qualityInterval: Double = 5.0,
        /** Seconds before expiry to refresh the token; default 20% of its lifetime, at least 30 s. */
        val refreshBeforeExpiry: Double? = null,
        /** Stable id of this app install (the Android SDK keeps one in SharedPreferences). */
        val instanceId: String = UUID.randomUUID().toString(),
        /** Where listener callbacks run. The Android SDK uses the main thread. */
        val callbackExecutor: Executor = Executor { it.run() },
        /** Every SIP message sent and received, and diagnostics. */
        val logger: ((String) -> Unit)? = null,
        /** Platform name in the User-Agent. */
        val platform: String = "Android",
        /** The VoiceKit API, where the phone registers its push token. */
        val apiUrl: String = "https://api.voicekit.cloud",
    )

    companion object {
        const val SDK_VERSION = "0.1.7"
        internal const val ALLOW = "INVITE,ACK,CANCEL,BYE,UPDATE,MESSAGE,OPTIONS,REFER,INFO,NOTIFY"
    }

    @Volatile var listener: PhoneListener? = null
    private val extraListeners = java.util.concurrent.CopyOnWriteArrayList<PhoneListener>()

    /** More listeners besides [listener] (the Android SDK's push handling uses one). */
    fun addListener(l: PhoneListener) { extraListeners.addIfAbsent(l) }
    fun removeListener(l: PhoneListener) { extraListeners.remove(l) }

    /** HTTP for the push device API (tests replace it). */
    internal var pushHttp: PushHttp = OkHttpPushHttp()
    private var push: PushRegistration? = null
    /** What was last registered with VoiceKit: token, extension and domain. */
    private var pushSent: String? = null

    private var queueThread: Thread? = null
    internal val queue: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "voicekit-phone").also { it.isDaemon = true; queueThread = it }
    }
    private val tokenThread = Executors.newSingleThreadExecutor { r -> Thread(r, "voicekit-token").also { it.isDaemon = true } }

    // Confined to `queue`.
    private var transport: SipTransport? = null
    internal var token: SdkToken? = null
    private var stopped = true
    private var generation = 0
    private var connected = false
    private var registration = RegistrationState.IDLE
    private var lastError: PhoneError? = null
    internal val calls = mutableListOf<Call>()
    private val transactions = HashMap<String, ClientTransaction>()

    internal val viaHost = SipRandom.token(12) + ".invalid"
    internal val contactUser = SipRandom.token(8)
    private val regCallId = SipRandom.callId()
    private var regCSeq = 0
    private var regTimer: ScheduledFuture<*>? = null
    private var retryTimer: ScheduledFuture<*>? = null
    private var refreshTimer: ScheduledFuture<*>? = null
    private var reconnectAttempt = 0
    private var refreshAttempt = 0
    private var authRetried = false
    private var registeredOnce = false
    private var registerInFlight = false
    private var lastNetwork: String? = null

    @Volatile private var snapshot = PhoneState(RegistrationState.IDLE, false, null, emptyList(), null)

    // MARK: Public API

    /** The current state. Safe from any thread. */
    val state: PhoneState get() = snapshot

    val activeCalls: List<Call> get() = sync { calls.toList() }

    fun findCall(id: String): Call? = sync { calls.firstOrNull { it.id == id } }

    /**
     * A cancel push: VoiceKit stopped ringing this phone for [message]'s call (answered elsewhere
     * or the caller left). Ends a call for it that is still ringing here, in case its SIP CANCEL
     * was lost on a dead connection; a ringing call left behind would make the phone answer
     * Busy to later calls. A call whose INVITE came after the cancel was sent (the next queue
     * round) or after this push arrived keeps ringing. [VoiceKit.handlePush] in the Android
     * library calls this; call it yourself only if you handle VoiceKit pushes without it.
     */
    fun handleCancelPush(message: PushMessage) {
        if (!message.isCancel) return
        val arrived = System.currentTimeMillis()
        async {
            for (c in calls.toList()) if (cancelPushEnds(c, message, arrived)) c.remoteCancel()
        }
    }

    /**
     * Whether a cancel push is for [call] and not for an earlier round of the same VoiceKit call:
     * the call's INVITE came before the push was sent and before it arrived ([arrivedAt], epoch ms).
     * Every round of a queue call has the same call id, so a late cancel from round 1 must leave
     * round 2 ringing.
     */
    fun cancelPushEnds(call: Call, message: PushMessage, arrivedAt: Long = System.currentTimeMillis()): Boolean {
        if (!message.isCancel || call.direction != CallDirection.INBOUND || call.info.callId != message.callId) return false
        val sentAt = message.sentAt
        return call.receivedAt < arrivedAt && (sentAt == null || call.receivedAt < sentAt)
    }

    /** Fetches a token, connects and registers. Call again to reconnect at once. */
    fun start() = async { startLocked() }

    /**
     * Connects now unless the phone is registered or connecting: starts an idle or failed phone,
     * and a phone waiting to reconnect after losing its connection tries at once with its backoff
     * reset. Never tears down a working connection, so a call in progress is safe. For a call
     * push, and for an app that wants the phone running without restarting it.
     */
    fun reconnectNow() = async {
        when (registration) {
            RegistrationState.IDLE, RegistrationState.FAILED -> startLocked()
            RegistrationState.RECONNECTING -> if (!stopped && !connected) {
                reconnectAttempt = 0
                scheduleReconnect(0.0)
            }
            else -> {}
        }
    }

    /** Ends every call, unregisters and disconnects. */
    fun stop() = async { stopLocked() }

    /** Calls a number, extension or SIP URI. Throws [PhoneError] (not started, bad number). */
    @JvmOverloads
    fun call(target: String, headers: Map<String, String> = emptyMap()): Call = sync { callLocked(target, headers) }

    /** Answers the newest ringing call, holding any other connected call first. */
    fun answer() = async {
        val ringing = calls.lastOrNull { it.direction == CallDirection.INBOUND && it.status == CallStatus.RINGING } ?: return@async
        for (other in calls) if (other !== ringing && other.status == CallStatus.TALKING) other.holdLocked(true)
        ringing.answerLocked()
    }

    /**
     * The phone's push token, so calls can wake the app when it is closed (Firebase on Android,
     * PushKit on iOS). Sent to VoiceKit after each registration while it is new; call again when
     * the token changes. Your VoiceKit account needs a push key for [PushRegistration.appId].
     */
    fun setPushToken(registration: PushRegistration) = async {
        if (push == registration) return@async
        push = registration
        pushSent = null
        if (this.registration == RegistrationState.REGISTERED) uploadPush()
    }

    /** Stop pushes to this phone (when the user signs out). Needs a valid token, so call it before [stop]. */
    fun removePushToken() = async {
        push = null
        pushSent = null
        val t = token ?: return@async
        val body = PushJson.device(t, config.instanceId, null)
        tokenThread.execute {
            val r = runCatching { pushHttp.send("DELETE", "${config.apiUrl.trimEnd('/')}/v1/sdk/push-device", PushJson.basic(t), body) }
            log("push: phone removed (${r.getOrNull()?.first ?: r.exceptionOrNull()})")
        }
    }

    private fun uploadPush() {
        val p = push ?: return
        val t = token ?: return
        val key = "${p.token}|${t.extension}|${t.sipDomain}"
        if (pushSent == key) return
        pushSent = key
        val body = PushJson.device(t, config.instanceId, p)
        tokenThread.execute {
            val r = runCatching { pushHttp.send("PUT", "${config.apiUrl.trimEnd('/')}/v1/sdk/push-device", PushJson.basic(t), body) }
            val (status, text) = r.getOrElse { (0 to it.toString()) }
            val ready = status == 200 && text.contains("\"push_ready\":true")
            when {
                status != 200 -> {
                    log("push: registering the phone failed ($status $text)")
                    async { if (pushSent == key) pushSent = null }
                }
                !ready -> log("push: registered, but the VoiceKit account has no ${p.platform.wire} push key for ${p.appId}: calls will not wake the app")
                else -> log("push: phone registered")
            }
            if (status == 200) notify { it.onPushRegistered(this, ready) }
        }
    }

    /**
     * Tell the phone the network changed (the Android SDK does this for you). `key` names the
     * network, e.g. "wifi" or "cellular"; null means offline.
     */
    fun onNetworkChanged(key: String?) = async {
        val previous = lastNetwork
        lastNetwork = key ?: "offline"
        if (previous == null || previous == lastNetwork || stopped || key == null) return@async
        log("network changed ($previous -> $key): reconnecting")
        reconnectAttempt = 0
        if (connected) {
            teardownTransport()
            connectionLost()
        } else {
            scheduleReconnect(0.0)
        }
    }

    internal fun async(body: () -> Unit) {
        queue.execute {
            try { body() } catch (t: Throwable) { log("internal error: $t") }
        }
    }

    internal fun <T> sync(body: () -> T): T {
        if (Thread.currentThread() === queueThread) return body()
        try {
            return queue.submit(Callable { body() }).get()
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
    }

    internal fun after(seconds: Double, body: () -> Unit): ScheduledFuture<*> =
        queue.schedule({ try { body() } catch (t: Throwable) { log("internal error: $t") } }, (seconds * 1000).toLong(), TimeUnit.MILLISECONDS)

    // MARK: Lifecycle

    private fun startLocked() {
        teardownTransport()
        clearTimers()
        stopped = false
        authRetried = false
        generation++
        val gen = generation
        setRegistration(RegistrationState.CONNECTING)
        fetchToken { t ->
            if (gen != generation || stopped) return@fetchToken
            if (t == null) {
                setRegistration(RegistrationState.FAILED)
                return@fetchToken
            }
            applyToken(t)
            connect()
        }
    }

    private fun stopLocked() {
        if (stopped) return
        stopped = true
        generation++
        clearTimers()
        for (c in calls.toList()) c.hangupLocked()
        transactions.clear()
        val t = transport
        if (connected && registeredOnce && t != null) {
            t.onOpen = null
            t.onClose = null
            t.onMessage = { receive(it) }
            sendRegister(0)
            after(2.0) { if (transport === t && stopped) teardownTransport() }
        } else {
            teardownTransport()
        }
        connected = false
        registeredOnce = false
        setRegistration(RegistrationState.IDLE)
    }

    private fun teardownTransport() {
        transport?.let {
            it.onOpen = null; it.onClose = null; it.onMessage = null
            it.close()
        }
        transport = null
        connected = false
    }

    private fun clearTimers() {
        regTimer?.cancel(false); retryTimer?.cancel(false); refreshTimer?.cancel(false)
        regTimer = null; retryTimer = null; refreshTimer = null
    }

    private fun connect() {
        val t = token
        if (t == null || !(t.wsUrl.startsWith("wss://") || t.wsUrl.startsWith("ws://"))) {
            report(PhoneError(PhoneError.Code.TOKEN_INVALID, "The softphone token has no valid ws_url."))
            setRegistration(RegistrationState.FAILED)
            return
        }
        teardownTransport()
        val tr = makeTransport()
        val gen = generation
        tr.onOpen = {
            if (gen == generation && !stopped) {
                connected = true
                log("connected to ${t.wsUrl}")
                publish()
                if (tokenExpiresSoon()) refreshToken() else register()
            }
        }
        tr.onClose = { e ->
            if (gen == generation && !stopped) {
                log("disconnected: ${e ?: "closed"}")
                connectionLost()
            }
        }
        tr.onMessage = { text -> if (gen == generation) receive(text) }
        transport = tr
        tr.connect(t.wsUrl) { r -> async { r.run() } }
    }

    private fun connectionLost() {
        connected = false
        registerInFlight = false
        regTimer?.cancel(false)
        teardownTransport()
        val pending = transactions.values.toList()
        transactions.clear()
        for (tx in pending) {
            tx.timer?.cancel(false)
            tx.handler(SipMessage.synthetic(408, "Connection Lost", tx.request))
        }
        if (registration != RegistrationState.FAILED) setRegistration(RegistrationState.RECONNECTING)
        scheduleReconnect()
    }

    private fun backoff(attempt: Int) =
        min(config.reconnectMaxDelay, config.reconnectMinDelay * 2.0.pow((attempt - 1).toDouble()))

    private fun scheduleReconnect(delay: Double? = null) {
        retryTimer?.cancel(false)
        reconnectAttempt++
        val wait = delay ?: backoff(reconnectAttempt)
        val gen = generation
        retryTimer = after(wait) {
            if (gen != generation || stopped) return@after
            if (tokenExpiresSoon()) {
                fetchToken { t ->
                    if (gen != generation || stopped) return@fetchToken
                    if (t != null) applyToken(t)
                    if (token != null) connect() else scheduleReconnect()
                }
            } else connect()
        }
    }

    // MARK: Token

    private fun fetchToken(done: (SdkToken?) -> Unit) {
        val provider = config.tokenProvider
        tokenThread.execute {
            val result = runCatching { provider.fetchToken() }
            async {
                result.fold(
                    onSuccess = { t ->
                        val missing = listOf("sip_username" to t.sipUsername, "sip_password" to t.sipPassword,
                            "sip_domain" to t.sipDomain, "extension" to t.extension, "ws_url" to t.wsUrl)
                            .firstOrNull { it.second.isEmpty() }
                        if (missing != null) {
                            report(PhoneError(PhoneError.Code.TOKEN_INVALID, "The softphone token is missing \"${missing.first}\". Return the sdk-token response as is."))
                            done(null)
                        } else {
                            refreshAttempt = 0
                            done(t)
                        }
                    },
                    onFailure = { e ->
                        report(PhoneError(PhoneError.Code.TOKEN_FAILED, "Could not get a softphone token from your backend. ${e.message ?: e}"))
                        done(null)
                    },
                )
            }
        }
    }

    private fun applyToken(t: SdkToken) {
        token = t
        scheduleTokenRefresh(t)
        publish()
    }

    private fun secondsLeft(): Double = token?.let { (it.expiresAt.toEpochMilli() - System.currentTimeMillis()) / 1000.0 } ?: 0.0

    private fun tokenExpiresSoon(within: Double = 30.0) = token == null || secondsLeft() < within

    private fun scheduleTokenRefresh(t: SdkToken) {
        refreshTimer?.cancel(false)
        val lifetime = (t.expiresAt.toEpochMilli() - System.currentTimeMillis()) / 1000.0
        val lead = config.refreshBeforeExpiry ?: max(30.0, lifetime * 0.2)
        refreshTimer = after(max(10.0, lifetime - lead)) { refreshToken() }
    }

    private fun refreshToken() {
        if (stopped) return
        val gen = generation
        fetchToken { t ->
            if (gen != generation || stopped) return@fetchToken
            if (t == null) {
                refreshAttempt++
                val wait = min(120.0, 5 * 2.0.pow((refreshAttempt - 1).toDouble()))
                refreshTimer = after(wait) { refreshToken() }
                return@fetchToken
            }
            applyToken(t)
            if (connected) register()
        }
    }

    // MARK: Registration

    internal val localUri: String get() = "sip:${token?.extension ?: ""}@${token?.sipDomain ?: ""}"

    internal fun contactHeader(ob: Boolean = true) = "<sip:$contactUser@$viaHost;transport=ws${if (ob) ";ob" else ""}>"

    private fun register() {
        if (!connected || registerInFlight) return
        sendRegister(config.registerExpires)
    }

    private fun sendRegister(expires: Int) {
        val t = token ?: return
        regCSeq++
        val req = SipMessage.request("REGISTER", "sip:${t.sipDomain}")
        req.add("Via", via())
        req.add("Max-Forwards", "70")
        req.add("To", "<$localUri>")
        req.add("From", "<$localUri>;tag=${SipRandom.tag()}")
        req.add("Call-ID", regCallId)
        req.add("CSeq", "$regCSeq REGISTER")
        req.add("Contact", "<sip:$contactUser@$viaHost;transport=ws>;+sip.ice;reg-id=1;+sip.instance=\"<urn:uuid:${config.instanceId}>\";expires=$expires")
        req.add("Expires", "$expires")
        req.add("Allow", ALLOW)
        req.add("Supported", "path,gruu,outbound")
        req.add("User-Agent", userAgent)
        registerInFlight = expires > 0
        sendRegisterRequest(req, expires, false)
    }

    private fun sendRegisterRequest(req: SipMessage, expires: Int, authTried: Boolean) {
        val gen = generation
        sendRequest(req) { res ->
            if (gen != generation && expires != 0) return@sendRequest
            val code = res.statusCode
            if (code < 200) return@sendRequest
            if ((code == 401 || code == 407) && !authTried) {
                val authed = authorize(req, res, regCSeq)
                if (authed != null) {
                    regCSeq = authed.second
                    sendRegisterRequest(authed.first, expires, true)
                    return@sendRequest
                }
            }
            if (expires == 0) return@sendRequest
            registerInFlight = false
            when {
                code in 200..299 -> registered(res, expires)
                code == 423 && res.header("min-expires")?.toIntOrNull() != null -> sendRegister(res.header("min-expires")!!.toInt())
                code == 401 || code == 403 || code == 407 -> {
                    if (!authRetried) {
                        authRetried = true
                        setRegistration(RegistrationState.RECONNECTING)
                        refreshToken()
                    } else {
                        report(PhoneError(PhoneError.Code.REGISTRATION_REFUSED, "The softphone sign-in was refused. Get a new token and connect again."))
                        setRegistration(RegistrationState.FAILED)
                    }
                }
                else -> {
                    log("registration failed: $code ${res.reason}")
                    if (registration == RegistrationState.REGISTERED) setRegistration(RegistrationState.RECONNECTING)
                    scheduleReRegister()
                }
            }
        }
    }

    private fun registered(res: SipMessage, requested: Int) {
        var granted = requested
        for (c in res.values("contact")) if (c.contains(contactUser)) SipMessage.param(c, "expires")?.toIntOrNull()?.let { granted = it }
        if (granted == requested) res.header("expires")?.toIntOrNull()?.let { granted = it }
        val wasReconnect = registeredOnce
        registeredOnce = true
        reconnectAttempt = 0
        authRetried = false
        if (lastError?.code != PhoneError.Code.MICROPHONE_DENIED) lastError = null
        setRegistration(RegistrationState.REGISTERED)
        uploadPush()
        regTimer?.cancel(false)
        regTimer = after(max(10.0, granted * 0.9)) { register() }
        if (wasReconnect) {
            for (c in calls) if (c.status == CallStatus.TALKING || c.status == CallStatus.HOLD) c.refreshAfterReconnect()
        }
    }

    private fun scheduleReRegister() {
        regTimer?.cancel(false)
        reconnectAttempt++
        regTimer = after(backoff(reconnectAttempt)) {
            if (!stopped) { if (tokenExpiresSoon()) refreshToken() else register() }
        }
    }

    // MARK: Calls

    internal fun callLocked(target: String, headers: Map<String, String>): Call {
        if (stopped || token == null || !connected) {
            val err = PhoneError(PhoneError.Code.NOT_STARTED, "The phone is not connected: call start() and wait for it to register.")
            report(err)
            throw err
        }
        val uri = targetUri(target)
        val call = Call.outbound(this, uri, headers)
        calls.add(call)
        call.startOutbound()
        publish()
        return call
    }

    internal fun targetUri(target: String): String {
        val t = target.trim()
        if (t.contains("@")) return if (t.startsWith("sip:") || t.startsWith("sips:")) t else "sip:$t"
        val clean = t.filter { it.isLetterOrDigit() && it.code < 128 || it in "+*#." }
        if (clean.isEmpty()) throw PhoneError(PhoneError.Code.INVALID_TARGET, "Enter a number or extension to call.")
        return "sip:$clean@${token?.sipDomain ?: ""}"
    }

    internal fun callEnded(call: Call) {
        calls.remove(call)
        publish()
    }

    // MARK: Transactions

    internal val userAgent: String get() = "VoiceKit-${config.platform}/$SDK_VERSION" + (config.userAgent?.let { " $it" } ?: "")

    internal fun via(branch: String = SipRandom.branch()) = "SIP/2.0/WSS $viaHost;branch=$branch"

    internal class ClientTransaction(val request: SipMessage, val handler: (SipMessage) -> Unit) {
        var timer: ScheduledFuture<*>? = null
    }

    /** Sends a request; `handler` gets every response until the final one (synthetic 408 after 32 s). */
    internal fun sendRequest(req: SipMessage, handler: (SipMessage) -> Unit) {
        val branch = req.topBranch ?: return
        val key = branch + "|" + req.method
        val tx = ClientTransaction(req, handler)
        transactions[key] = tx
        tx.timer = after(32.0) {
            if (transactions[key] === tx) {
                transactions.remove(key)
                tx.handler(SipMessage.synthetic(408, "Request Timeout", tx.request))
            }
        }
        send(req)
        if (transport == null) {
            transactions.remove(key)
            tx.timer?.cancel(false)
            async { handler(SipMessage.synthetic(408, "Connection Lost", req)) }
        }
    }

    internal fun send(msg: SipMessage) {
        val text = msg.serialized()
        log("send >>>\n$text")
        transport?.send(text)
    }

    /** A copy of `req` answering a 401/407, with a new branch and CSeq `cseq + 1`. Returns it and the new CSeq. */
    internal fun authorize(req: SipMessage, res: SipMessage, cseq: Int): Pair<SipMessage, Int>? {
        val t = token ?: return null
        val proxy = res.statusCode == 407
        val raw = res.header(if (proxy) "proxy-authenticate" else "www-authenticate") ?: return null
        val ch = DigestChallenge.parse(raw) ?: return null
        val r = req.copy()
        r.remove("authorization")
        r.remove("proxy-authorization")
        r.set("Via", via())
        val next = cseq + 1
        r.set("CSeq", "$next ${req.method}")
        r.add(if (proxy) "Proxy-Authorization" else "Authorization",
            Digest.authorization(ch, req.method, req.requestUri, t.sipUsername, t.sipPassword))
        return r to next
    }

    private fun ackNon2xx(invite: SipMessage, res: SipMessage) {
        val ack = SipMessage.request("ACK", invite.requestUri)
        ack.add("Via", invite.values("via").firstOrNull() ?: via())
        ack.add("Max-Forwards", "70")
        for (r in invite.values("route")) ack.add("Route", r)
        ack.add("To", res.header("to") ?: invite.header("to") ?: "")
        ack.add("From", invite.header("from") ?: "")
        ack.add("Call-ID", invite.callId)
        ack.add("CSeq", "${invite.cseq?.first ?: 1} ACK")
        ack.add("User-Agent", userAgent)
        send(ack)
    }

    // MARK: Receive

    private fun receive(text: String) {
        if (text.isBlank()) return
        val msg = SipMessage.parse(text)
        if (msg == null) {
            log("unparsable message dropped:\n$text")
            return
        }
        log("recv <<<\n$text")
        if (msg.isRequest) receiveRequest(msg) else receiveResponse(msg)
    }

    private fun receiveResponse(res: SipMessage) {
        val branch = res.topBranch ?: return
        val cseq = res.cseq ?: return
        val key = branch + "|" + cseq.second
        val tx = transactions[key]
        if (tx != null) {
            if (res.statusCode >= 200) {
                transactions.remove(key)
                tx.timer?.cancel(false)
                if (cseq.second == "INVITE" && res.statusCode >= 300) ackNon2xx(tx.request, res)
            } else if (cseq.second == "INVITE") {
                tx.timer?.cancel(false)
            }
            tx.handler(res)
            return
        }
        if (cseq.second == "INVITE" && res.statusCode in 200..299) {
            calls.firstOrNull { it.dialog?.callId == res.callId }?.resendAck(res)
        }
    }

    private fun receiveRequest(req: SipMessage) {
        val method = req.method
        val toTag = req.to?.tag
        if (method == "ACK") {
            calls.firstOrNull { it.matches(req) }?.receiveAck(req)
            return
        }
        if (method == "CANCEL") {
            val call = calls.firstOrNull { it.matchesCancel(req) }
            if (call != null) {
                send(response(req, 200, "OK"))
                call.remoteCancel()
            } else send(response(req, 481, "Call/Transaction Does Not Exist"))
            return
        }
        if (!toTag.isNullOrEmpty()) {
            val call = calls.firstOrNull { it.matches(req) }
            when {
                call != null -> call.receiveInDialog(req)
                method == "NOTIFY" || method == "OPTIONS" -> send(response(req, 200, "OK"))
                else -> send(response(req, 481, "Call/Transaction Does Not Exist"))
            }
            return
        }
        when (method) {
            "INVITE" -> {
                if (calls.any { it.matchesCancel(req) }) return // retransmission
                receiveInvite(req)
            }
            "OPTIONS", "NOTIFY", "MESSAGE" -> send(response(req, 200, "OK"))
            else -> {
                val res = response(req, 405, "Method Not Allowed")
                res.add("Allow", ALLOW)
                send(res)
            }
        }
    }

    private fun receiveInvite(req: SipMessage) {
        if (stopped) {
            send(response(req, 480, "Temporarily Unavailable"))
            return
        }
        if (config.callWaiting == CallWaiting.REJECT && calls.any { it.status != CallStatus.ENDED }) {
            send(response(req, 486, "Busy Here"))
            return
        }
        if (req.from?.tag == null || req.header("contact") == null) {
            send(response(req, 400, "Bad Request"))
            return
        }
        val call = Call.inbound(this, req)
        calls.add(call)
        call.startInbound()
        publish()
        notify { it.onIncomingCall(this, call) }
    }

    internal fun response(req: SipMessage, code: Int, reason: String, toTag: String? = null, recordRoute: Boolean = false): SipMessage {
        val res = SipMessage.response(code, reason)
        for ((k, v) in req.headers) if (SipMessage.canonical(k) == "via") res.add("Via", v)
        if (recordRoute) for ((k, v) in req.headers) if (SipMessage.canonical(k) == "record-route") res.add("Record-Route", v)
        res.add("From", req.header("from") ?: "")
        var to = req.header("to") ?: ""
        if (toTag != null) {
            val parsed = NameAddr.parse(to)
            if (parsed != null && parsed.tag == null) to = parsed.withTag(toTag).serialized()
        }
        res.add("To", to)
        res.add("Call-ID", req.callId)
        res.add("CSeq", req.header("cseq") ?: "")
        res.add("User-Agent", userAgent)
        return res
    }

    // MARK: State and events

    private fun setRegistration(next: RegistrationState) {
        if (next == registration) return
        registration = next
        publish()
        notify { it.onRegistrationChanged(this, next) }
    }

    internal fun report(error: PhoneError) {
        lastError = error
        log("error: $error")
        publish()
        notify { it.onError(this, error) }
    }

    internal fun publish() {
        val next = PhoneState(registration, connected, token?.extension, calls.map { it.info }, lastError)
        val changed = next != snapshot
        snapshot = next
        if (changed) notify { it.onStateChanged(this, next) }
    }

    internal fun notify(body: (PhoneListener) -> Unit) {
        config.callbackExecutor.execute {
            listener?.let(body)
            for (l in extraListeners) body(l)
        }
    }

    internal fun log(text: String) {
        config.logger?.invoke(text)
    }

    internal fun now(): Instant = Instant.now()
}
