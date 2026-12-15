package cloud.voicekit

import cloud.voicekit.sip.NameAddr
import cloud.voicekit.sip.SipMessage
import cloud.voicekit.sip.SipRandom
import cloud.voicekit.sip.SipUri
import java.net.URLEncoder
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ScheduledFuture
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

/** One call. Thread-safe: read [info] and call its methods from any thread. */
class Call private constructor(
    phone: Phone,
    val direction: CallDirection,
    private val targetUri: String,
    private val extraHeaders: Map<String, String>,
    private var invite: SipMessage?,
) {
    /** SDK call id. */
    val id: String = UUID.randomUUID().toString()

    /** When this call's INVITE reached the phone (epoch milliseconds, this device's clock). */
    internal val receivedAt: Long = System.currentTimeMillis()

    private val phoneRef = java.lang.ref.WeakReference(phone)
    internal val phone: Phone? get() = phoneRef.get()
    internal val media: MediaSession = phone.media.makeSession()

    // Confined to phone.queue.
    internal var status: CallStatus = if (direction == CallDirection.INBOUND) CallStatus.RINGING else CallStatus.CALLING
        private set
    private var muted = false
    private var held = false
    private var answeredAt: Instant? = null
    private var vkCallId: String? = null
    private var quality: CallQuality? = null
    private var endInfo: CallEndInfo? = null

    internal data class Dialog(
        val callId: String,
        val localTag: String,
        val remoteTag: String,
        val localAddr: NameAddr,
        val remoteAddr: NameAddr,
        var localCSeq: Int,
        var remoteCSeq: Int,
        var remoteTarget: String,
        val routeSet: List<String>,
    )

    internal var dialog: Dialog? = null
        private set

    private val callIdValue = SipRandom.callId()
    private val localTag = SipRandom.tag()
    private var inviteCSeq = 1
    private var gotProvisional = false
    private var cancelRequested = false
    private var earlySdp: String? = null
    private var lastAck: SipMessage? = null

    private var pending2xx: SipMessage? = null
    private var retransmit: ScheduledFuture<*>? = null
    private var awaitingAckAnswer = false
    private var reinviteOut = false
    private var reinviteIn = false
    private var transferPending = false
    private var qualityTimer: ScheduledFuture<*>? = null

    @Volatile private var snapshot: CallInfo

    init {
        if (direction == CallDirection.INBOUND) {
            val req = invite!!
            val from = req.from ?: NameAddr("", "", emptyList())
            val to = (req.to ?: NameAddr("", req.requestUri, emptyList())).withoutTag()
            val contact = req.values("contact").firstOrNull()?.let { NameAddr.parse(it)?.uri } ?: from.uri
            dialog = Dialog(req.callId, localTag, from.tag ?: "", to, from.withoutTag(), 0, req.cseq?.first ?: 0,
                contact, req.values("record-route"))
            val caller = parseCaller(req)
            vkCallId = caller.headers["x-vk-call-id"]
            snapshot = CallInfo(id, vkCallId, direction, status, caller.number, caller.name, caller.queue, caller.headers,
                false, false, null, null, null)
        } else {
            snapshot = CallInfo(id, null, direction, status, SipUri.user(targetUri), "", null, emptyMap(),
                false, false, null, null, null)
        }
    }

    internal companion object {
        fun outbound(phone: Phone, target: String, headers: Map<String, String>) =
            Call(phone, CallDirection.OUTBOUND, target, headers, null)

        fun inbound(phone: Phone, req: SipMessage) = Call(phone, CallDirection.INBOUND, req.requestUri, emptyMap(), req)

        data class Caller(val number: String, val name: String, val queue: String?, val headers: Map<String, String>)

        fun parseCaller(req: SipMessage): Caller {
            val from = req.from
            val number = from?.let { SipUri.user(it.uri) } ?: ""
            var name = from?.displayName ?: ""
            val headers = LinkedHashMap<String, String>()
            for ((k, v) in req.headers) if (k.lowercase().startsWith("x-")) headers.putIfAbsent(k.lowercase(), v)
            var queue: String? = null
            val colon = name.indexOf(':')
            val q = headers["x-vk-queue"]
            if (q != null) {
                queue = q
                if (colon >= 0 && name.substring(0, colon).trim() == q) name = name.substring(colon + 1).trim()
            } else if (colon > 0) {
                val head = name.substring(0, colon)
                if (!Regex("^\\+?\\d+$").matches(head)) {
                    queue = head.trim()
                    name = name.substring(colon + 1).trim()
                }
            }
            return Caller(number, name, queue, headers)
        }

        fun cause(code: Int, reason: String): String {
            if (reason == "Connection Lost") return "Connection Error"
            return when (code) {
                in 300..399 -> "Redirected"
                486, 600 -> "Busy"
                403, 603 -> "Rejected"
                404, 604 -> "Not Found"
                480, 410, 408, 430 -> "Unavailable"
                484 -> "Address Incomplete"
                487 -> "Canceled"
                488, 606 -> "Incompatible SDP"
                401, 407 -> "Authentication Error"
                else -> "SIP Failure Code"
            }
        }
    }

    // MARK: Public API

    /** The call as plain data. Safe from any thread. */
    val info: CallInfo get() = snapshot
    val number: String get() = snapshot.number
    val name: String get() = snapshot.name
    val callId: String? get() = snapshot.callId
    val isMuted: Boolean get() = snapshot.muted
    val isOnHold: Boolean get() = snapshot.held

    fun answer() = onQueue { answerLocked() }
    /** Refuses an incoming call with 486 Busy Here. */
    fun reject() = onQueue { rejectLocked() }
    /** Ends the call in any state: cancels, refuses or hangs up as fits. */
    fun hangup() = onQueue { hangupLocked() }
    fun setMuted(on: Boolean) = onQueue { muteLocked(on) }
    fun mute() = setMuted(true)
    fun unmute() = setMuted(false)
    fun setOnHold(on: Boolean) = onQueue { holdLocked(on) }
    fun hold() = setOnHold(true)
    fun unhold() = setOnHold(false)
    /** DTMF tones (0-9, *, #, A-D) in the audio (RFC 4733), or by SIP INFO as a fallback. */
    fun sendDtmf(digits: String) = onQueue { dtmfLocked(digits) }
    /** Hands the call to another number or extension; hangs up once it is accepted. */
    fun blindTransfer(target: String) = onQueue { blindTransferLocked(target) }

    /** Holds this call and calls [target]: `complete()` joins the two, `cancel()` goes back. */
    fun attendedTransfer(target: String): AttendedTransfer {
        val p = phone ?: throw PhoneError(PhoneError.Code.NOT_STARTED, "The phone is gone.")
        return p.sync {
            holdLocked(true)
            AttendedTransfer(this, p.callLocked(target, emptyMap()))
        }
    }

    private fun onQueue(body: () -> Unit) { phone?.async(body) }

    // MARK: Outbound

    internal fun startOutbound() {
        media.createOffer(false) { result ->
            phone?.async {
                if (status == CallStatus.ENDED) return@async
                result.fold(
                    onSuccess = { sendInvite(it) },
                    onFailure = {
                        phone?.log("offer failed: $it")
                        finish(EndOriginator.SYSTEM, "Media Error", null)
                    },
                )
            }
        }
    }

    private fun sendInvite(sdp: String) {
        val p = phone ?: return
        if (cancelRequested) return finish(EndOriginator.LOCAL, "Canceled", null)
        val req = SipMessage.request("INVITE", targetUri)
        req.add("Via", p.via())
        req.add("Max-Forwards", "70")
        req.add("To", "<$targetUri>")
        req.add("From", NameAddr(p.config.displayName ?: "", p.localUri, emptyList()).withTag(localTag).serialized())
        req.add("Call-ID", callIdValue)
        req.add("CSeq", "$inviteCSeq INVITE")
        req.add("Contact", p.contactHeader())
        req.add("Allow", Phone.ALLOW)
        req.add("Supported", "ice,replaces,outbound")
        req.add("User-Agent", p.userAgent)
        for ((k, v) in extraHeaders.toSortedMap()) req.add(k, v)
        req.add("Content-Type", "application/sdp")
        req.body = sdp
        sendInviteRequest(req, false)
    }

    private fun sendInviteRequest(req: SipMessage, authTried: Boolean) {
        invite = req
        phone?.sendRequest(req) { inviteResponse(it, req, authTried) }
    }

    private fun inviteResponse(res: SipMessage, req: SipMessage, authTried: Boolean) {
        val p = phone ?: return
        val code = res.statusCode
        if (code < 200) {
            if (code <= 100) return
            gotProvisional = true
            if (cancelRequested) return sendCancel()
            if (vkCallId == null) res.header("x-vk-call-id")?.let { vkCallId = it }
            if (status == CallStatus.CALLING) setStatus(CallStatus.CONNECTING)
            if (res.hasSdp && earlySdp == null && res.to?.tag != null) {
                earlySdp = res.body
                media.setAnswer(res.body) { e -> if (e != null) phone?.log("early media answer failed: $e") }
            }
            publishInfo()
            return
        }
        if (code in 200..299) {
            makeUacDialog(res, req)
            sendAck(res.cseq?.first ?: inviteCSeq)
            if (cancelRequested || status == CallStatus.ENDED) {
                sendBye()
                return finish(EndOriginator.LOCAL, "Canceled", null)
            }
            res.header("x-vk-call-id")?.let { vkCallId = it }
            if (res.hasSdp && res.body != earlySdp) {
                media.setAnswer(res.body) { e ->
                    if (e != null) phone?.async {
                        phone?.log("answer SDP refused: $e")
                        sendBye()
                        finish(EndOriginator.SYSTEM, "Bad Media Description", null)
                    }
                }
            }
            connected()
            return
        }
        if ((code == 401 || code == 407) && !authTried && !cancelRequested) {
            val authed = p.authorize(req, res, inviteCSeq)
            if (authed != null) {
                inviteCSeq = authed.second
                return sendInviteRequest(authed.first, true)
            }
        }
        val originator = when {
            cancelRequested -> EndOriginator.LOCAL
            res.reason == "Connection Lost" -> EndOriginator.SYSTEM
            else -> EndOriginator.REMOTE
        }
        finish(originator, cause(code, res.reason), code)
    }

    private fun makeUacDialog(res: SipMessage, req: SipMessage) {
        if (dialog != null) return
        val local = (req.from ?: NameAddr("", phone?.localUri ?: "", emptyList())).withoutTag()
        val contact = res.values("contact").firstOrNull()?.let { NameAddr.parse(it)?.uri } ?: targetUri
        dialog = Dialog(callIdValue, localTag, res.to?.tag ?: "", local, NameAddr("", targetUri, emptyList()),
            inviteCSeq, 0, contact, res.values("record-route").reversed())
    }

    private fun sendCancel() {
        val p = phone ?: return
        val inv = invite ?: return
        val c = SipMessage.request("CANCEL", inv.requestUri)
        c.add("Via", inv.values("via").firstOrNull() ?: p.via())
        c.add("Max-Forwards", "70")
        for (r in inv.values("route")) c.add("Route", r)
        c.add("To", inv.header("to") ?: "")
        c.add("From", inv.header("from") ?: "")
        c.add("Call-ID", inv.callId)
        c.add("CSeq", "${inv.cseq?.first ?: inviteCSeq} CANCEL")
        c.add("User-Agent", p.userAgent)
        p.sendRequest(c) {}
    }

    private fun sendAck(cseq: Int) {
        val p = phone ?: return
        val d = dialog ?: return
        val ack = SipMessage.request("ACK", d.remoteTarget)
        ack.add("Via", p.via())
        ack.add("Max-Forwards", "70")
        for (r in d.routeSet) ack.add("Route", r)
        ack.add("To", d.remoteAddr.withTag(d.remoteTag).serialized())
        ack.add("From", d.localAddr.withTag(d.localTag).serialized())
        ack.add("Call-ID", d.callId)
        ack.add("CSeq", "$cseq ACK")
        ack.add("User-Agent", p.userAgent)
        lastAck = ack
        p.send(ack)
    }

    internal fun resendAck(res: SipMessage) {
        val ack = lastAck ?: return
        if (ack.cseq?.first == res.cseq?.first) phone?.send(ack)
    }

    // MARK: Inbound

    internal fun startInbound() {
        val p = phone ?: return
        val inv = invite ?: return
        val ringing = p.response(inv, 180, "Ringing", localTag, recordRoute = true)
        ringing.add("Contact", p.contactHeader(false))
        p.send(ringing)
    }

    internal fun answerLocked() {
        if (direction != CallDirection.INBOUND || status != CallStatus.RINGING) return
        val inv = invite ?: return
        setStatus(CallStatus.CONNECTING)
        val reply: (Result<String>) -> Unit = { result ->
            phone?.async {
                if (status != CallStatus.CONNECTING) return@async
                result.fold(
                    onSuccess = {
                        sendFinal2xx(inv, it)
                        connected()
                    },
                    onFailure = {
                        phone?.log("answer failed: $it")
                        phone?.let { p -> p.send(p.response(inv, 488, "Not Acceptable Here", localTag)) }
                        finish(EndOriginator.SYSTEM, "Media Error", null)
                    },
                )
            }
        }
        if (inv.hasSdp) media.createAnswer(inv.body, reply)
        else {
            awaitingAckAnswer = true
            media.createOffer(false, reply)
        }
    }

    internal fun rejectLocked(code: Int = 486, reason: String = "Busy Here") {
        if (direction != CallDirection.INBOUND || status != CallStatus.RINGING) return
        val p = phone ?: return
        val inv = invite ?: return
        p.send(p.response(inv, code, reason, localTag))
        finish(EndOriginator.LOCAL, "Rejected", null)
    }

    private fun sendFinal2xx(req: SipMessage, sdp: String) {
        val p = phone ?: return
        val res = p.response(req, 200, "OK", localTag, recordRoute = true)
        res.add("Contact", p.contactHeader(false))
        res.add("Allow", Phone.ALLOW)
        res.add("Supported", "ice,replaces,outbound")
        res.add("Content-Type", "application/sdp")
        res.body = sdp
        pending2xx = res
        p.send(res)
        scheduleRetransmit(0.5, 0.0)
    }

    private fun scheduleRetransmit(interval: Double, elapsed: Double) {
        retransmit?.cancel(false)
        retransmit = phone?.after(interval) {
            val res = pending2xx ?: return@after
            if (status == CallStatus.ENDED) return@after
            if (elapsed + interval >= 32) {
                pending2xx = null
                phone?.log("no ACK for our 200 OK: ending the call")
                sendBye()
                finish(EndOriginator.SYSTEM, "No ACK", null)
                return@after
            }
            phone?.send(res)
            scheduleRetransmit(min(4.0, interval * 2), elapsed + interval)
        }
    }

    internal fun receiveAck(req: SipMessage) {
        val pending = pending2xx ?: return
        if (pending.cseq?.first != req.cseq?.first) return
        pending2xx = null
        retransmit?.cancel(false)
        retransmit = null
        reinviteIn = false
        if (awaitingAckAnswer) {
            awaitingAckAnswer = false
            if (req.hasSdp) media.setAnswer(req.body) { e -> if (e != null) phone?.log("ACK answer refused: $e") }
        }
    }

    internal fun remoteCancel() {
        if (direction != CallDirection.INBOUND) return
        if (status != CallStatus.RINGING && status != CallStatus.CONNECTING) return
        if (pending2xx != null) return
        val p = phone ?: return
        val inv = invite ?: return
        p.send(p.response(inv, 487, "Request Terminated", localTag))
        finish(EndOriginator.REMOTE, "Canceled", null)
    }

    // MARK: Matching

    internal fun matches(req: SipMessage): Boolean {
        val d = dialog ?: return false
        return req.callId == d.callId && req.to?.tag == d.localTag && (req.from?.tag ?: "") == d.remoteTag
    }

    internal fun matchesCancel(req: SipMessage): Boolean =
        direction == CallDirection.INBOUND && invite?.callId == req.callId && invite?.topBranch == req.topBranch

    // MARK: In-dialog requests from the far end

    internal fun receiveInDialog(req: SipMessage) {
        val p = phone ?: return
        val d = dialog ?: return
        req.cseq?.first?.let { d.remoteCSeq = max(d.remoteCSeq, it) }
        when (req.method) {
            "BYE" -> {
                p.send(p.response(req, 200, "OK"))
                finish(EndOriginator.REMOTE, if (transferPending) "Transferred" else "Terminated", null)
            }
            "INVITE" -> receiveReinvite(req)
            "UPDATE" -> {
                if (req.hasSdp) {
                    media.createAnswer(req.body) { result ->
                        phone?.async {
                            val pp = phone ?: return@async
                            result.fold(
                                onSuccess = {
                                    val res = pp.response(req, 200, "OK")
                                    res.add("Contact", pp.contactHeader(false))
                                    res.add("Content-Type", "application/sdp")
                                    res.body = it
                                    pp.send(res)
                                },
                                onFailure = { pp.send(pp.response(req, 488, "Not Acceptable Here")) },
                            )
                        }
                    }
                } else {
                    val res = p.response(req, 200, "OK")
                    res.add("Contact", p.contactHeader(false))
                    p.send(res)
                }
            }
            "NOTIFY" -> {
                p.send(p.response(req, 200, "OK"))
                if ((req.header("event") ?: "").lowercase().startsWith("refer")) referProgress(req)
            }
            "OPTIONS" -> {
                val res = p.response(req, 200, "OK")
                res.add("Allow", Phone.ALLOW)
                p.send(res)
            }
            "INFO", "MESSAGE" -> p.send(p.response(req, 200, "OK"))
            "REFER" -> p.send(p.response(req, 603, "Decline"))
            else -> {
                val res = p.response(req, 405, "Method Not Allowed")
                res.add("Allow", Phone.ALLOW)
                p.send(res)
            }
        }
    }

    private fun receiveReinvite(req: SipMessage) {
        val p = phone ?: return
        if (reinviteOut || reinviteIn || pending2xx != null) {
            val res = p.response(req, 491, "Request Pending")
            res.add("Retry-After", "${Random.nextInt(1, 4)}")
            p.send(res)
            return
        }
        reinviteIn = true
        req.values("contact").firstOrNull()?.let { NameAddr.parse(it)?.uri }?.let { dialog?.remoteTarget = it }
        val reply: (Result<String>) -> Unit = { result ->
            phone?.async {
                val pp = phone ?: return@async
                if (status == CallStatus.ENDED) return@async
                result.fold(
                    onSuccess = { sendFinal2xx(req, it) },
                    onFailure = {
                        reinviteIn = false
                        awaitingAckAnswer = false
                        pp.send(pp.response(req, 488, "Not Acceptable Here"))
                    },
                )
            }
        }
        if (req.hasSdp) media.createAnswer(req.body, reply)
        else {
            awaitingAckAnswer = true
            media.createOffer(false, reply)
        }
    }

    private fun referProgress(req: SipMessage) {
        val line = req.body.lineSequence().firstOrNull()?.trim() ?: ""
        val parts = line.split(" ")
        val code = parts.getOrNull(1)?.toIntOrNull() ?: return
        if (code < 200 || !transferPending) return
        transferPending = false
        val ok = code < 300
        phone?.let { p -> p.notify { it.onTransferResult(p, this, ok, code) } }
        if (ok) {
            sendBye()
            finish(EndOriginator.LOCAL, "Transferred", null)
        }
    }

    // MARK: In-dialog requests from us

    private fun makeRequest(method: String): SipMessage? {
        val p = phone ?: return null
        val d = dialog ?: return null
        d.localCSeq++
        val req = SipMessage.request(method, d.remoteTarget)
        req.add("Via", p.via())
        req.add("Max-Forwards", "70")
        for (r in d.routeSet) req.add("Route", r)
        req.add("To", d.remoteAddr.withTag(d.remoteTag).serialized())
        req.add("From", d.localAddr.withTag(d.localTag).serialized())
        req.add("Call-ID", d.callId)
        req.add("CSeq", "${d.localCSeq} $method")
        req.add("User-Agent", p.userAgent)
        return req
    }

    private fun sendInDialog(req: SipMessage, authTried: Boolean = false, handler: (SipMessage) -> Unit) {
        val p = phone ?: return
        p.sendRequest(req) { res ->
            val d = dialog
            if ((res.statusCode == 401 || res.statusCode == 407) && !authTried && d != null) {
                val authed = p.authorize(req, res, d.localCSeq)
                if (authed != null) {
                    d.localCSeq = authed.second
                    sendInDialog(authed.first, true, handler)
                    return@sendRequest
                }
            }
            handler(res)
        }
    }

    private fun sendBye() {
        val req = makeRequest("BYE") ?: return
        sendInDialog(req) {}
    }

    private fun sendReinvite(iceRestart: Boolean, done: (Boolean) -> Unit) {
        if (reinviteOut || reinviteIn || pending2xx != null) {
            phone?.after(0.5) {
                if (status == CallStatus.TALKING || status == CallStatus.HOLD) sendReinvite(iceRestart, done) else done(false)
            }
            return
        }
        reinviteOut = true
        media.setHold(held)
        media.createOffer(iceRestart) { result ->
            phone?.async {
                if (status == CallStatus.ENDED) return@async
                val p = phone
                val sdp = result.getOrNull()
                val req = if (sdp != null && p != null) makeRequest("INVITE") else null
                if (sdp == null || p == null || req == null) {
                    reinviteOut = false
                    done(false)
                    return@async
                }
                req.add("Contact", p.contactHeader())
                req.add("Allow", Phone.ALLOW)
                req.add("Supported", "ice,replaces,outbound")
                req.add("Content-Type", "application/sdp")
                req.body = sdp
                sendInDialog(req) { res ->
                    if (res.statusCode < 200) return@sendInDialog
                    reinviteOut = false
                    val code = res.statusCode
                    if (code in 200..299) {
                        res.values("contact").firstOrNull()?.let { NameAddr.parse(it)?.uri }?.let { dialog?.remoteTarget = it }
                        sendAck(res.cseq?.first ?: 0)
                        if (res.hasSdp) media.setAnswer(res.body) {}
                        done(true)
                        return@sendInDialog
                    }
                    media.rollback()
                    when {
                        code == 491 -> phone?.after(Random.nextDouble(2.1, 4.0)) {
                            if (status == CallStatus.TALKING || status == CallStatus.HOLD) sendReinvite(iceRestart, done) else done(false)
                        }
                        code == 481 || code == 408 -> {
                            if (res.reason != "Connection Lost") {
                                sendBye()
                                finish(EndOriginator.SYSTEM, "Dialog Error", code)
                            }
                            done(false)
                        }
                        else -> done(false)
                    }
                }
            }
        }
    }

    internal fun refreshAfterReconnect() {
        if (dialog == null) return
        sendReinvite(true) { ok -> phone?.log(if (ok) "call moved to the new connection" else "could not move the call to the new connection") }
    }

    // MARK: Actions

    internal fun hangupLocked() {
        when {
            status == CallStatus.ENDED -> return
            status == CallStatus.RINGING -> rejectLocked(480, "Temporarily Unavailable")
            direction == CallDirection.OUTBOUND && dialog == null -> {
                cancelRequested = true
                if (gotProvisional) sendCancel()
                finish(EndOriginator.LOCAL, "Canceled", null)
            }
            direction == CallDirection.INBOUND && status == CallStatus.CONNECTING && pending2xx == null -> {
                val p = phone ?: return
                val inv = invite ?: return
                p.send(p.response(inv, 480, "Temporarily Unavailable", localTag))
                finish(EndOriginator.LOCAL, "Rejected", null)
            }
            else -> {
                sendBye()
                finish(EndOriginator.LOCAL, "Terminated", null)
            }
        }
    }

    internal fun muteLocked(on: Boolean) {
        if (status == CallStatus.ENDED || muted == on) return
        muted = on
        media.setMuted(on || held)
        publishInfo()
    }

    internal fun holdLocked(on: Boolean) {
        if (status != CallStatus.TALKING && status != CallStatus.HOLD) return
        if (held == on) return
        held = on
        media.setMuted(muted || on)
        setStatus(if (on) CallStatus.HOLD else CallStatus.TALKING)
        sendReinvite(false) { ok ->
            if (!ok && held == on && status != CallStatus.ENDED) {
                held = !on
                media.setHold(!on)
                media.setMuted(muted || !on)
                setStatus(if (!on) CallStatus.HOLD else CallStatus.TALKING)
            }
        }
    }

    internal fun dtmfLocked(digits: String) {
        val clean = digits.filter { it in "0123456789*#ABCDabcd" }.uppercase()
        if (clean.isEmpty() || (status != CallStatus.TALKING && status != CallStatus.HOLD)) return
        if (media.sendDtmf(clean)) return
        for (ch in clean) {
            val req = makeRequest("INFO") ?: return
            req.add("Content-Type", "application/dtmf-relay")
            req.body = "Signal=$ch\r\nDuration=160\r\n"
            sendInDialog(req) {}
        }
    }

    internal fun blindTransferLocked(target: String) {
        if (status != CallStatus.TALKING && status != CallStatus.HOLD) return
        val p = phone ?: return
        val uri = try { p.targetUri(target) } catch (_: PhoneError) { return }
        val req = makeRequest("REFER") ?: return
        req.add("Refer-To", "<$uri>")
        req.add("Referred-By", "<${p.localUri}>")
        req.add("Contact", p.contactHeader())
        sendRefer(req)
    }

    internal fun referReplaces(consult: Call) {
        if (status != CallStatus.TALKING && status != CallStatus.HOLD) return
        val p = phone ?: return
        val cd = consult.dialog ?: return
        val req = makeRequest("REFER") ?: return
        val replaces = "${cd.callId};to-tag=${cd.remoteTag};from-tag=${cd.localTag}"
        val escaped = URLEncoder.encode(replaces, "UTF-8").replace("+", "%20")
        req.add("Refer-To", "<${cd.remoteAddr.uri}?Replaces=$escaped>")
        req.add("Referred-By", "<${p.localUri}>")
        req.add("Contact", p.contactHeader())
        sendRefer(req)
    }

    private fun sendRefer(req: SipMessage) {
        transferPending = true
        sendInDialog(req) { res ->
            if (res.statusCode >= 300) {
                transferPending = false
                phone?.let { p -> p.notify { it.onTransferResult(p, this, false, res.statusCode) } }
            }
        }
    }

    // MARK: State

    private fun connected() {
        if (answeredAt == null) answeredAt = Instant.now()
        setStatus(if (held) CallStatus.HOLD else CallStatus.TALKING)
        startQuality()
    }

    private fun startQuality() {
        val p = phone ?: return
        val every = p.config.qualityInterval
        if (qualityTimer != null || every <= 0) return
        qualityTimer = p.queue.scheduleAtFixedRate({
            if (status == CallStatus.ENDED) return@scheduleAtFixedRate
            media.quality { q ->
                if (q == null) return@quality
                phone?.async {
                    val pp = phone ?: return@async
                    if (status == CallStatus.ENDED) return@async
                    quality = q
                    publishInfo(false)
                    pp.notify { it.onCallQuality(pp, this, q) }
                }
            }
        }, (every * 1000).toLong(), (every * 1000).toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun setStatus(next: CallStatus) {
        if (next == status || status == CallStatus.ENDED) return
        status = next
        publishInfo()
    }

    internal fun finish(originator: EndOriginator, cause: String, code: Int?) {
        if (status == CallStatus.ENDED) return
        retransmit?.cancel(false)
        retransmit = null
        qualityTimer?.cancel(false)
        qualityTimer = null
        val duration = answeredAt?.let { max(0, ((System.currentTimeMillis() - it.toEpochMilli()) / 1000.0).roundToInt()) } ?: 0
        val end = CallEndInfo(originator, cause, code, duration)
        endInfo = end
        status = CallStatus.ENDED
        media.close()
        publishInfo()
        val p = phone ?: return
        p.callEnded(this)
        p.notify { it.onCallEnded(p, this, end) }
    }

    private fun publishInfo(notifyChange: Boolean = true) {
        snapshot = snapshot.copy(status = status, callId = vkCallId, muted = muted, held = held, answeredAt = answeredAt,
            quality = quality, end = endInfo)
        val p = phone ?: return
        p.publish()
        if (notifyChange) p.notify { it.onCallChanged(p, this) }
    }
}

/** A consultation call made by [Call.attendedTransfer]. */
class AttendedTransfer internal constructor(val original: Call, val consult: Call) {
    /** Joins the original caller with the consulted party. Both calls end on this phone. */
    fun complete() { original.phone?.async { original.referReplaces(consult) } }

    /** Ends the consultation and takes the original call off hold. */
    fun cancel() {
        original.phone?.async {
            consult.hangupLocked()
            original.holdLocked(false)
        }
    }
}
