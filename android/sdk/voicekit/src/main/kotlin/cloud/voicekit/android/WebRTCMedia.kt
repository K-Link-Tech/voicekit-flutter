package cloud.voicekit.android

import android.content.Context
import android.media.AudioManager
import cloud.voicekit.CallQuality
import cloud.voicekit.MediaEngine
import cloud.voicekit.MediaSession
import livekit.org.webrtc.AudioTrack
import livekit.org.webrtc.DataChannel
import livekit.org.webrtc.IceCandidate
import livekit.org.webrtc.MediaConstraints
import livekit.org.webrtc.MediaStream
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.RtpReceiver
import livekit.org.webrtc.RtpTransceiver
import livekit.org.webrtc.SdpObserver
import livekit.org.webrtc.SessionDescription
import livekit.org.webrtc.audio.JavaAudioDeviceModule
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** STUN or TURN server. Usually not needed: VoiceKit media servers have public IPs. */
data class IceServer(val urls: List<String>, val username: String? = null, val credential: String? = null)

/** Audio for VoiceKit calls on Google's WebRTC. One engine per phone. */
class WebRTCMediaEngine(context: Context, val iceServers: List<IceServer> = emptyList()) : MediaEngine {
    private val appContext = context.applicationContext
    internal val factory: PeerConnectionFactory
    internal val timers = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "voicekit-media").also { it.isDaemon = true } }
    /** Seconds to wait for ICE candidates before sending an offer or answer anyway. */
    var gatheringTimeout: Double = 2.0
    private var openSessions = 0
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    init {
        initialize(appContext)
        val adm = JavaAudioDeviceModule.builder(appContext)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        factory = PeerConnectionFactory.builder().setAudioDeviceModule(adm).createPeerConnectionFactory()
    }

    companion object {
        private val initialized = AtomicBoolean(false)
        internal fun initialize(context: Context) {
            if (initialized.compareAndSet(false, true)) {
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
            }
        }
    }

    override fun makeSession(): MediaSession = WebRTCMediaSession(this)

    /** Voice-call audio mode while any call is open. */
    @Synchronized internal fun sessionOpened() {
        if (openSessions++ == 0) audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
    }

    @Synchronized internal fun sessionClosed() {
        if (--openSessions == 0) audioManager.mode = AudioManager.MODE_NORMAL
    }
}

internal class WebRTCMediaSession(private val engine: WebRTCMediaEngine) : MediaSession, PeerConnection.Observer {
    private val pc: PeerConnection?
    private val track: AudioTrack
    private val transceiver: RtpTransceiver?
    private val gatheringWaiters = mutableListOf<() -> Unit>()
    private val closed = AtomicBoolean(false)

    init {
        val config = PeerConnection.RTCConfiguration(engine.iceServers.map {
            PeerConnection.IceServer.builder(it.urls).setUsername(it.username ?: "").setPassword(it.credential ?: "").createIceServer()
        })
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        // Balanced, like browsers: the edge answers without a=group:BUNDLE, which max-bundle refuses.
        config.bundlePolicy = PeerConnection.BundlePolicy.BALANCED
        config.rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        config.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        pc = engine.factory.createPeerConnection(config, this)
        val source = engine.factory.createAudioSource(MediaConstraints())
        track = engine.factory.createAudioTrack("vk-audio-" + UUID.randomUUID().toString().take(8), source)
        // addTrack, not addTransceiver: an incoming offer only reuses a transceiver that addTrack
        // created. One from addTransceiver stays unmatched, WebRTC adds a receive-only one, and the
        // answer to every incoming call says a=recvonly (the caller hears nothing).
        val sender = pc?.addTrack(track, listOf("vk"))
        transceiver = pc?.transceivers?.firstOrNull { it.sender.id() == sender?.id() }
    }

    private val audioOpened = AtomicBoolean(false)

    /** Call audio mode from the first offer or answer: at answer for an incoming call, at dial for
     *  an outgoing one. Not when the INVITE arrives, or Android cuts the ringtone and plays it on
     *  the earpiece while the phone is still ringing. */
    private fun openAudio() {
        if (!closed.get() && audioOpened.compareAndSet(false, true)) engine.sessionOpened()
    }

    private open class Sdp(val onCreate: (SessionDescription) -> Unit = {}, val onSet: () -> Unit = {}, val onError: (String) -> Unit) : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) = onCreate(sdp)
        override fun onSetSuccess() = onSet()
        override fun onCreateFailure(error: String?) = onError(error ?: "create failed")
        override fun onSetFailure(error: String?) = onError(error ?: "set failed")
    }

    private fun fail(done: (Result<String>) -> Unit) = { e: String -> done(Result.failure(IllegalStateException(e))) }

    override fun createOffer(iceRestart: Boolean, done: (Result<String>) -> Unit) {
        val pc = pc ?: return done(Result.failure(IllegalStateException("WebRTC could not create a peer connection.")))
        openAudio()
        if (iceRestart) pc.restartIce()
        // No OfferToReceiveAudio: our transceiver covers audio, and the legacy option adds a second,
        // receive-only m= line whenever ours is send-only (on hold).
        val constraints = MediaConstraints()
        if (iceRestart) constraints.mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
        pc.createOffer(Sdp(onCreate = { sdp ->
            pc.setLocalDescription(Sdp(onSet = { whenGathered { done(localSdp()) } }, onError = fail(done)), sdp)
        }, onError = fail(done)), constraints)
    }

    override fun createAnswer(offer: String, done: (Result<String>) -> Unit) {
        val pc = pc ?: return done(Result.failure(IllegalStateException("WebRTC could not create a peer connection.")))
        openAudio()
        pc.setRemoteDescription(Sdp(onSet = {
            pc.createAnswer(Sdp(onCreate = { sdp ->
                pc.setLocalDescription(Sdp(onSet = { whenGathered { done(localSdp()) } }, onError = fail(done)), sdp)
            }, onError = fail(done)), MediaConstraints())
        }, onError = fail(done)), SessionDescription(SessionDescription.Type.OFFER, offer))
    }

    override fun setAnswer(sdp: String, done: (Throwable?) -> Unit) {
        val pc = pc ?: return done(IllegalStateException("No peer connection."))
        val answer = SessionDescription(SessionDescription.Type.ANSWER, sdp)
        val err = { e: String -> done(IllegalStateException(e)) }
        when (pc.signalingState()) {
            PeerConnection.SignalingState.HAVE_LOCAL_OFFER -> pc.setRemoteDescription(Sdp(onSet = { done(null) }, onError = err), answer)
            PeerConnection.SignalingState.STABLE -> {
                // The early answer (183) was applied already; a different final answer needs a new offer first.
                if (pc.remoteDescription?.description == sdp) return done(null)
                pc.createOffer(Sdp(onCreate = { offer ->
                    pc.setLocalDescription(Sdp(onSet = {
                        pc.setRemoteDescription(Sdp(onSet = { done(null) }, onError = err), answer)
                    }, onError = err), offer)
                }, onError = err), MediaConstraints())
            }
            else -> done(IllegalStateException("Not expecting an answer now."))
        }
    }

    override fun rollback() {
        val pc = pc ?: return
        if (pc.signalingState() == PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
            pc.setLocalDescription(Sdp(onError = {}), SessionDescription(SessionDescription.Type.ROLLBACK, ""))
        }
    }

    private fun localSdp(): Result<String> =
        pc?.localDescription?.description?.let { Result.success(it) } ?: Result.failure(IllegalStateException("No local description."))

    private fun whenGathered(body: () -> Unit) {
        val fired = AtomicBoolean(false)
        val once = { if (fired.compareAndSet(false, true)) body() }
        synchronized(gatheringWaiters) {
            if (pc?.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) {
                once()
                return
            }
            gatheringWaiters.add(once)
        }
        engine.timers.schedule({ once() }, (engine.gatheringTimeout * 1000).toLong(), TimeUnit.MILLISECONDS)
    }

    override fun setHold(held: Boolean) {
        transceiver?.direction = if (held) RtpTransceiver.RtpTransceiverDirection.SEND_ONLY else RtpTransceiver.RtpTransceiverDirection.SEND_RECV
    }

    override fun setMuted(muted: Boolean) {
        if (!closed.get()) track.setEnabled(!muted)
    }

    override fun sendDtmf(tones: String): Boolean {
        val dtmf = transceiver?.sender?.dtmf() ?: return false
        return dtmf.canInsertDtmf() && dtmf.insertDtmf(tones, 100, 70)
    }

    override fun quality(done: (CallQuality?) -> Unit) {
        val pc = pc ?: return done(null)
        pc.getStats { report ->
            var jitter: Double? = null
            var lost = 0.0
            var received = 0.0
            var rtt: Double? = null
            var codecId: String? = null
            val codecs = HashMap<String, String>()
            for ((id, s) in report.statsMap) {
                val m = s.members
                fun num(k: String) = (m[k] as? Number)?.toDouble()
                when (s.type) {
                    "inbound-rtp" -> if (m["kind"] == "audio") {
                        jitter = num("jitter") ?: jitter
                        lost += num("packetsLost") ?: 0.0
                        received += num("packetsReceived") ?: 0.0
                        codecId = (m["codecId"] as? String) ?: codecId
                    }
                    "remote-inbound-rtp" -> if (m["kind"] == "audio") num("roundTripTime")?.let { rtt = it }
                    "candidate-pair" -> if (m["state"] == "succeeded" && rtt == null) num("currentRoundTripTime")?.let { rtt = it }
                    "codec" -> (m["mimeType"] as? String)?.let { codecs[id] = it.removePrefix("audio/") }
                }
            }
            val loss = if (received + lost > 0) maxOf(0.0, lost) / (received + maxOf(0.0, lost)) * 100 else null
            done(CallQuality(jitter, loss, rtt, CallQuality.mos(rtt, jitter, loss), codecId?.let { codecs[it] }))
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val waiters = synchronized(gatheringWaiters) { gatheringWaiters.toList().also { gatheringWaiters.clear() } }
        track.setEnabled(false)
        pc?.dispose()
        if (audioOpened.get()) engine.sessionClosed()
        for (w in waiters) w()
    }

    // PeerConnection.Observer
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
        if (state != PeerConnection.IceGatheringState.COMPLETE) return
        val waiters = synchronized(gatheringWaiters) { gatheringWaiters.toList().also { gatheringWaiters.clear() } }
        for (w in waiters) w()
    }

    override fun onSignalingChange(state: PeerConnection.SignalingState) {}
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
    override fun onIceConnectionReceivingChange(receiving: Boolean) {}
    override fun onIceCandidate(candidate: IceCandidate) {}
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
    override fun onAddStream(stream: MediaStream) {}
    override fun onRemoveStream(stream: MediaStream) {}
    override fun onDataChannel(channel: DataChannel) {}
    override fun onRenegotiationNeeded() {}
    override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {}
}
