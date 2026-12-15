import Flutter
import UIKit
import VoiceKit

/// Flutter plugin over the VoiceKit iOS SDK. One phone per process, shared by every Flutter
/// engine. The phone and CallKit are set up when the plugin registers (at app launch), so a
/// VoIP push that launched the app is reported to CallKit at once, as iOS requires; the phone
/// then waits for the Dart token provider (`VoiceKit.start`).
public final class VoiceKitPlugin: NSObject, FlutterPlugin, FlutterStreamHandler {
    private let methods: FlutterMethodChannel
    private var sink: FlutterEventSink?
    /// This engine called `start` (it has a Dart token provider).
    private var started = false

    init(methods: FlutterMethodChannel) {
        self.methods = methods
    }

    public static func register(with registrar: FlutterPluginRegistrar) {
        let methods = FlutterMethodChannel(name: "cloud.voicekit/phone", binaryMessenger: registrar.messenger())
        let events = FlutterEventChannel(name: "cloud.voicekit/events", binaryMessenger: registrar.messenger())
        let plugin = VoiceKitPlugin(methods: methods)
        registrar.addMethodCallDelegate(plugin, channel: methods)
        events.setStreamHandler(plugin)
        registrar.publish(plugin)
        Bridge.shared.plugins.append(Weak(plugin))
        Bridge.shared.setUp(displayName: nil, callWaiting: true)
    }

    public func detachFromEngine(for registrar: FlutterPluginRegistrar) {
        Bridge.shared.plugins.removeAll { $0.value == nil || $0.value === self }
        if Bridge.shared.tokenSource === self {
            Bridge.shared.tokenSource = Bridge.shared.plugins.last { $0.value?.started == true }?.value
        }
    }

    // MARK: Events

    public func onListen(withArguments arguments: Any?, eventSink events: @escaping FlutterEventSink) -> FlutterError? {
        sink = events
        if let phone = Bridge.shared.phone { events(["type": "state", "state": phone.state.map]) }
        return nil
    }

    public func onCancel(withArguments arguments: Any?) -> FlutterError? {
        sink = nil
        return nil
    }

    fileprivate func emit(_ event: [String: Any?]) {
        sink?(event.compact)
    }

    // MARK: Commands

    public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
        let args = call.arguments as? [String: Any] ?? [:]
        let bridge = Bridge.shared
        do {
            switch call.method {
            case "start":
                started = true
                bridge.tokenSource = self
                bridge.setUp(displayName: args["displayName"] as? String, callWaiting: args["callWaiting"] as? Bool ?? true)
                // Signed out and back in with the same phone: PushKit won't report the token again.
                bridge.callKit?.refreshPushToken()
                // Never restart a working phone (a VoIP push may have started it, a call may be
                // up). Idle or failed: start; reconnecting: try now.
                bridge.phone?.reconnectNow()
                result(nil)
            case "stop":
                bridge.phone?.stop()
                result(nil)
            case "call":
                let c = try bridge.requirePhone().call(args["target"] as? String ?? "", headers: args["headers"] as? [String: String] ?? [:])
                result(c.info.map)
            case "answer":
                if let id = args["id"] as? String { try bridge.requireCall(id).answer() } else { try bridge.requirePhone().answer() }
                result(nil)
            case "reject":
                try bridge.requireCall(args["id"]).reject()
                result(nil)
            case "hangup":
                try bridge.requireCall(args["id"]).hangup()
                result(nil)
            case "setMuted":
                try bridge.requireCall(args["id"]).setMuted(args["on"] as? Bool ?? false)
                result(nil)
            case "setOnHold":
                try bridge.requireCall(args["id"]).setOnHold(args["on"] as? Bool ?? false)
                result(nil)
            case "sendDtmf":
                try bridge.requireCall(args["id"]).sendDTMF(args["digits"] as? String ?? "")
                result(nil)
            case "blindTransfer":
                try bridge.requireCall(args["id"]).blindTransfer(to: args["target"] as? String ?? "")
                result(nil)
            case "attendedTransfer":
                let t = try bridge.requireCall(args["id"]).attendedTransfer(to: args["target"] as? String ?? "")
                let id = UUID().uuidString.lowercased()
                bridge.transfers[id] = t
                result(["transferId": id, "consult": t.consult.info.map])
            case "completeTransfer":
                if let id = args["transferId"] as? String { bridge.transfers.removeValue(forKey: id)?.complete() }
                result(nil)
            case "cancelTransfer":
                if let id = args["transferId"] as? String { bridge.transfers.removeValue(forKey: id)?.cancel() }
                result(nil)
            case "setSpeaker":
                try VoiceKitAudio.setSpeaker(args["on"] as? Bool ?? false)
                result(nil)
            case "isSpeakerOn":
                result(VoiceKitAudio.isSpeakerOn)
            case "requestPermissions":
                VoiceKitAudio.requestMicrophone { result($0) }
            case "removePushToken":
                bridge.phone?.removePushToken()
                result(nil)
            case "getState":
                result(bridge.phone?.state.map)
            case "setPushToken", "handlePush":
                // iOS: VoIP pushes come through PushKit and CallKit, set up by the plugin.
                result(call.method == "handlePush" ? false : nil)
            default:
                result(FlutterMethodNotImplemented)
            }
        } catch let e as PhoneError {
            result(FlutterError(code: e.code.rawValue, message: e.message, details: nil))
        } catch {
            result(FlutterError(code: "call_failed", message: "\(error)", details: nil))
        }
    }

    /// Asks this engine's Dart code for the sdk-token JSON.
    fileprivate func fetchToken() async throws -> String {
        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<String, Error>) in
            DispatchQueue.main.async {
                self.methods.invokeMethod("fetchToken", arguments: nil) { value in
                    if let text = value as? String {
                        cont.resume(returning: text)
                    } else if let e = value as? FlutterError {
                        cont.resume(throwing: PhoneError(.tokenFailed, e.message ?? e.code))
                    } else {
                        cont.resume(throwing: PhoneError(.tokenInvalid, "The token provider returned no JSON text."))
                    }
                }
            }
        }
    }
}

private final class Weak {
    weak var value: VoiceKitPlugin?
    init(_ value: VoiceKitPlugin) { self.value = value }
}

/// The process-wide phone, CallKit and the engines listening.
private final class Bridge: NSObject, PhoneDelegate {
    static let shared = Bridge()

    var plugins: [Weak] = []
    /// The engine whose Dart code supplies tokens: the last one that called `start`.
    weak var tokenSource: VoiceKitPlugin?
    private(set) var phone: Phone?
    private(set) var callKit: VoiceKitCallKit?
    private var settings: (displayName: String?, callWaiting: Bool)?
    var transfers: [String: AttendedTransfer] = [:]

    /// How long the phone waits for `VoiceKit.start` when a push launched the app.
    private static let providerWait: TimeInterval = 15

    /// Creates the phone and CallKit, or makes them again when `start` asks for other settings
    /// and no call is in progress.
    func setUp(displayName: String?, callWaiting: Bool) {
        if let s = settings, phone != nil {
            if s.displayName == displayName && s.callWaiting == callWaiting { return }
            guard phone?.activeCalls.isEmpty != false else { return }
            phone?.removeObserver(self)
            phone?.stop()
            callKit?.provider.invalidate()
        }
        settings = (displayName, callWaiting)
        var config = Phone.Configuration(tokenProvider: { [weak self] in
            guard let self else { throw PhoneError(.tokenFailed, "The phone is gone.") }
            let json = try await self.tokenJSON()
            do {
                return try SdkToken.decode(Data(json.utf8))
            } catch {
                throw PhoneError(.tokenInvalid, "Not an sdk-token: \(error)")
            }
        })
        config.displayName = displayName
        config.callWaiting = callWaiting ? .allow : .reject
        let p = Phone(configuration: config)
        p.addObserver(self)
        let ck = VoiceKitCallKit(phone: p)
        ck.start()
        phone = p
        callKit = ck
    }

    private func tokenJSON() async throws -> String {
        let deadline = Date().addingTimeInterval(Self.providerWait)
        while true {
            let source = await MainActor.run { self.tokenSource }
            if let source { return try await source.fetchToken() }
            if Date() > deadline { throw PhoneError(.tokenFailed, "VoiceKit.start was not called.") }
            try await Task.sleep(nanoseconds: 200_000_000)
        }
    }

    func requirePhone() throws -> Phone {
        guard let phone else { throw PhoneError(.notStarted, "Call VoiceKit.start first.") }
        return phone
    }

    func requireCall(_ id: Any?) throws -> Call {
        let id = id as? String ?? ""
        guard let call = try requirePhone().call(id: id) else { throw PhoneError(.callFailed, "No call \(id) on this phone.") }
        return call
    }

    private func emit(_ event: [String: Any?]) {
        for p in plugins { p.value?.emit(event) }
    }

    // MARK: PhoneDelegate (main queue)

    func phone(_ phone: Phone, registrationChanged state: RegistrationState) {
        emit(["type": "registration", "state": state.rawValue])
    }

    func phone(_ phone: Phone, incomingCall call: Call) {
        emit(["type": "incoming", "call": call.info.map])
    }

    func phone(_ phone: Phone, callChanged call: Call) {
        emit(["type": "callChanged", "call": call.info.map])
    }

    func phone(_ phone: Phone, callEnded call: Call, info: CallEndInfo) {
        transfers = transfers.filter { $0.value.original !== call && $0.value.consult !== call }
        emit(["type": "callEnded", "call": call.info.map, "end": info.map])
    }

    func phone(_ phone: Phone, call: Call, quality: CallQuality) {
        emit(["type": "quality", "call": call.info.map, "quality": quality.map])
    }

    func phone(_ phone: Phone, call: Call, transferSucceeded succeeded: Bool, statusCode: Int?) {
        emit(["type": "transfer", "call": call.info.map, "succeeded": succeeded, "statusCode": statusCode])
    }

    func phone(_ phone: Phone, error: PhoneError) {
        emit(["type": "error", "error": error.map])
    }

    func phone(_ phone: Phone, stateChanged state: PhoneState) {
        emit(["type": "state", "state": state.map])
    }

    func phone(_ phone: Phone, pushRegistered ready: Bool) {
        emit(["type": "pushRegistered", "ready": ready])
    }
}

// MARK: - Maps for the channels (nil values dropped)

private extension Dictionary where Key == String, Value == Any? {
    var compact: [String: Any] { compactMapValues { $0 } }
}

private extension CallQuality {
    var map: [String: Any] {
        ["jitter": jitter, "packetLoss": packetLoss, "rtt": rtt, "mos": mos, "codec": codec].compact
    }
}

private extension CallEndInfo {
    var map: [String: Any] {
        ["originator": originator.rawValue, "cause": cause, "statusCode": statusCode, "duration": duration].compact
    }
}

private extension PhoneError {
    var map: [String: Any] { ["code": code.rawValue, "message": message] }
}

private extension CallInfo {
    var map: [String: Any] {
        [
            "id": id,
            "callId": callId,
            "direction": direction.rawValue,
            "status": status.rawValue,
            "number": number,
            "name": name,
            "queue": queue,
            "headers": headers,
            "muted": muted,
            "held": held,
            "answeredAt": answeredAt.map { Int($0.timeIntervalSince1970 * 1000) },
            "quality": quality?.map,
            "end": end?.map,
        ].compact
    }
}

private extension PhoneState {
    var map: [String: Any] {
        [
            "registration": registration.rawValue,
            "connected": connected,
            "extension": `extension`,
            "calls": calls.map(\.map),
            "error": error?.map,
        ].compact
    }
}
