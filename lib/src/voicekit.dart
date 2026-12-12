import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'types.dart';

/// Returns the sdk-token JSON from YOUR backend, unchanged (the body of
/// `POST /v1/tenants/{tenant}/agents/{user}/sdk-token`, fetched by your server with its API key).
typedef TokenProvider = Future<String> Function();

/// The VoiceKit phone: registers one extension and makes and takes calls, using the native
/// iOS and Android SDKs. There is one phone per app; use [VoiceKit.instance].
class VoiceKit {
  VoiceKit._() {
    _methods.setMethodCallHandler(_onNativeCall);
  }

  /// The app's phone.
  static final VoiceKit instance = VoiceKit._();

  static const _methods = MethodChannel('cloud.voicekit/phone');
  static const _events = EventChannel('cloud.voicekit/events');

  TokenProvider? _tokenProvider;
  final _state = ValueNotifier(const PhoneState());
  Stream<VoiceKitEvent>? _stream;

  /// The phone's current state. Updates on every change, so a `ValueListenableBuilder` keeps a
  /// call screen in step.
  ValueListenable<PhoneState> get state {
    _listen();
    return _state;
  }

  /// Every phone event: registration, incoming calls, call changes and ends, quality,
  /// transfer results, errors.
  Stream<VoiceKitEvent> get events => _listen();

  Stream<VoiceKitEvent> _listen() => _stream ??= _events
      .receiveBroadcastStream()
      .map((e) {
        final m = e as Map;
        if (m['type'] == 'state') {
          _state.value = PhoneState.fromMap(m['state'] as Map);
          return null;
        }
        return eventFromMap(m);
      })
      .where((e) => e != null)
      .cast<VoiceKitEvent>()
      .asBroadcastStream();

  Future<Object?> _onNativeCall(MethodCall call) async {
    if (call.method == 'fetchToken') {
      final p = _tokenProvider;
      if (p == null) throw PlatformException(code: 'not_started', message: 'VoiceKit.start was not called.');
      return p();
    }
    throw MissingPluginException(call.method);
  }

  /// Starts the phone: it fetches a token with [tokenProvider], registers the extension and
  /// keeps it registered, asking for a new token before the old one expires. Call it early
  /// (also from a background push handler, see [handlePush]); calling it again replaces the
  /// token provider.
  ///
  /// It never restarts a phone that is working: when the phone is already registered,
  /// connecting or on a call (for example started by a push in another Flutter engine), this
  /// engine only becomes the token provider. A phone waiting to reconnect tries at once. To sign
  /// in as another user, call [removePushToken] and [stop] first. [displayName] and
  /// [callWaiting] apply when the phone is created.
  ///
  /// [callWaiting] false: a second incoming call during a call is refused as busy.
  Future<void> start({required TokenProvider tokenProvider, String? displayName, bool callWaiting = true}) async {
    _tokenProvider = tokenProvider;
    _listen();
    await _methods.invokeMethod('start', {'displayName': displayName, 'callWaiting': callWaiting});
  }

  /// Stops call pushes to this device: call it when the user signs out, before [stop] (it needs
  /// the phone's current token). Then call [setPushToken] again after the next sign-in.
  Future<void> removePushToken() => _invoke('removePushToken');

  /// The phone's state now, read from the native phone (for an engine that just opened, before
  /// any event). Also updates [state]. Before any phone exists: the idle state.
  Future<PhoneState> getState() async {
    _listen();
    final m = await _invoke<Map>('getState');
    final s = m == null ? const PhoneState() : PhoneState.fromMap(m);
    _state.value = s;
    return s;
  }

  /// Unregisters and hangs up every call.
  Future<void> stop() => _methods.invokeMethod('stop');

  /// Calls a phone number (E.164 or as dialled), an extension, or `*43` (echo test).
  Future<CallInfo> call(String target, {Map<String, String> headers = const {}}) async {
    final m = await _invoke<Map>('call', {'target': target, 'headers': headers});
    return CallInfo.fromMap(m!);
  }

  /// Answers the call with [id], or the newest ringing call.
  Future<void> answer([String? id]) => _invoke('answer', {'id': id});

  Future<void> reject(String id) => _invoke('reject', {'id': id});

  Future<void> hangup(String id) => _invoke('hangup', {'id': id});

  Future<void> setMuted(String id, bool muted) => _invoke('setMuted', {'id': id, 'on': muted});

  /// Holds or resumes a call (your microphone is muted while held).
  Future<void> setOnHold(String id, bool held) => _invoke('setOnHold', {'id': id, 'on': held});

  /// Keypad tones: 0-9, *, #, A-D.
  Future<void> sendDtmf(String id, String digits) => _invoke('sendDtmf', {'id': id, 'digits': digits});

  /// Hands the call to [target] (number or extension); the call ends once it is accepted.
  Future<void> blindTransfer(String id, String target) => _invoke('blindTransfer', {'id': id, 'target': target});

  /// Holds the call and calls [target]. Then [AttendedTransfer.complete] joins the two, or
  /// [AttendedTransfer.cancel] ends the consultation and resumes the call.
  Future<AttendedTransfer> attendedTransfer(String id, String target) async {
    final m = (await _invoke<Map>('attendedTransfer', {'id': id, 'target': target}))!;
    return AttendedTransfer._(this, m['transferId'] as String, CallInfo.fromMap(m['consult'] as Map));
  }

  /// Call audio on the loudspeaker (true) or the earpiece / headset (false).
  Future<void> setSpeaker(bool on) => _invoke('setSpeaker', {'on': on});

  Future<bool> isSpeakerOn() async => (await _invoke<bool>('isSpeakerOn')) ?? false;

  /// Asks for the microphone permission (shows the system prompt the first time). Ask before
  /// the first call. Android 13+ also asks for notifications, used for incoming calls.
  Future<bool> requestPermissions() async => (await _invoke<bool>('requestPermissions')) ?? false;

  /// Android: the Firebase Cloud Messaging token (`FirebaseMessaging.instance.getToken()`, and
  /// again from `onTokenRefresh`), so calls wake the app when it is closed. iOS registers its
  /// VoIP push token by itself; this does nothing there.
  Future<void> setPushToken(String token) => _invoke('setPushToken', {'token': token});

  /// True for a push from VoiceKit (the `data` of a Firebase message).
  static bool isVoiceKitPush(Map<String, dynamic> data) => data.containsKey('vk_type');

  /// Android: handles a VoiceKit push (pass `RemoteMessage.data`, from `onMessage` and from the
  /// background handler). It connects the phone and shows the incoming call notification; the
  /// call then arrives as an [IncomingCall] event. In the background handler call [start]
  /// first. Returns false for a push that is not VoiceKit's. iOS handles its VoIP pushes by
  /// itself (PushKit and CallKit); this returns false there.
  Future<bool> handlePush(Map<String, dynamic> data) async {
    if (!isVoiceKitPush(data)) return false;
    final strings = {for (final e in data.entries) e.key: '${e.value}'};
    return (await _invoke<bool>('handlePush', {'data': strings})) ?? false;
  }

  Future<T?> _invoke<T>(String method, [Map<String, Object?>? args]) async {
    try {
      return await _methods.invokeMethod<T>(method, args);
    } on PlatformException catch (e) {
      throw PhoneError(e.code, e.message ?? '');
    }
  }
}

/// A consultation call made by [VoiceKit.attendedTransfer].
class AttendedTransfer {
  AttendedTransfer._(this._kit, this._id, this.consult);

  final VoiceKit _kit;
  final String _id;

  /// The call to the transfer target.
  final CallInfo consult;

  /// Joins the original caller with the consulted party. Both calls end on this phone.
  Future<void> complete() => _kit._invoke('completeTransfer', {'transferId': _id});

  /// Ends the consultation and takes the original call off hold.
  Future<void> cancel() => _kit._invoke('cancelTransfer', {'transferId': _id});
}
