/// Registration of the extension with the VoiceKit edge.
enum RegistrationState { idle, connecting, registered, reconnecting, failed }

enum CallDirection { inbound, outbound }

/// `ringing`: incoming, not answered. `calling`: outgoing, no answer from the network yet.
/// `connecting`: outgoing and ringing at the far end (not answered yet), or an incoming call
/// you answered while its audio starts. `talking`: answered, audio flowing. `hold`: on hold.
/// `ended`: over, see [CallInfo.end].
enum CallStatus { ringing, calling, connecting, talking, hold, ended }

/// Who ended a call.
enum EndOriginator { local, remote, system }

T _enum<T extends Enum>(List<T> values, Object? name, T fallback) {
  for (final v in values) {
    if (v.name == name) return v;
  }
  return fallback;
}

double? _double(Object? v) => v is num ? v.toDouble() : null;

/// Audio quality of a call, sampled every few seconds.
class CallQuality {
  const CallQuality({this.jitter, this.packetLoss, this.rtt, this.mos, this.codec});

  /// Seconds.
  final double? jitter;

  /// 0 to 1.
  final double? packetLoss;

  /// Round trip, seconds.
  final double? rtt;

  /// Estimated mean opinion score, 1 to 4.5.
  final double? mos;
  final String? codec;

  static CallQuality? fromMap(Object? m) {
    if (m is! Map) return null;
    return CallQuality(
      jitter: _double(m['jitter']),
      packetLoss: _double(m['packetLoss']),
      rtt: _double(m['rtt']),
      mos: _double(m['mos']),
      codec: m['codec'] as String?,
    );
  }

  @override
  String toString() => 'CallQuality(codec: $codec, mos: $mos, jitter: $jitter, loss: $packetLoss, rtt: $rtt)';
}

/// How a call ended.
class CallEndInfo {
  const CallEndInfo({required this.originator, required this.cause, this.statusCode, required this.duration});

  final EndOriginator originator;

  /// For example `Busy`, `Rejected`, `Canceled`, `Unavailable`, `Hangup`.
  final String cause;

  /// SIP status code, when the call ended with one.
  final int? statusCode;

  /// Seconds the call was connected.
  final int duration;

  static CallEndInfo? fromMap(Object? m) {
    if (m is! Map) return null;
    return CallEndInfo(
      originator: _enum(EndOriginator.values, m['originator'], EndOriginator.system),
      cause: (m['cause'] as String?) ?? '',
      statusCode: (m['statusCode'] as num?)?.toInt(),
      duration: (m['duration'] as num?)?.toInt() ?? 0,
    );
  }

  @override
  String toString() => 'CallEndInfo($originator, $cause, $statusCode, ${duration}s)';
}

/// A snapshot of one call.
class CallInfo {
  const CallInfo({
    required this.id,
    this.callId,
    required this.direction,
    required this.status,
    required this.number,
    required this.name,
    this.queue,
    this.headers = const {},
    this.muted = false,
    this.held = false,
    this.answeredAt,
    this.quality,
    this.end,
  });

  /// This phone's id for the call (use it with [VoiceKit] call methods).
  final String id;

  /// The VoiceKit call id: the same one the Calls API, webhooks and call logs use.
  final String? callId;
  final CallDirection direction;
  final CallStatus status;

  /// The other side's number or extension.
  final String number;
  final String name;

  /// The queue an incoming call came from.
  final String? queue;

  /// The `X-*` headers of an incoming call (lower-case names).
  final Map<String, String> headers;
  final bool muted;
  final bool held;
  final DateTime? answeredAt;
  final CallQuality? quality;
  final CallEndInfo? end;

  /// Seconds since the call was answered.
  int get duration => answeredAt == null ? 0 : DateTime.now().difference(answeredAt!).inSeconds.clamp(0, 1 << 31);

  static CallInfo fromMap(Map m) {
    final at = (m['answeredAt'] as num?)?.toInt();
    return CallInfo(
      id: m['id'] as String,
      callId: m['callId'] as String?,
      direction: _enum(CallDirection.values, m['direction'], CallDirection.outbound),
      status: _enum(CallStatus.values, m['status'], CallStatus.ended),
      number: (m['number'] as String?) ?? '',
      name: (m['name'] as String?) ?? '',
      queue: m['queue'] as String?,
      headers: {for (final e in ((m['headers'] as Map?) ?? const {}).entries) '${e.key}': '${e.value}'},
      muted: m['muted'] == true,
      held: m['held'] == true,
      answeredAt: at == null ? null : DateTime.fromMillisecondsSinceEpoch(at),
      quality: CallQuality.fromMap(m['quality']),
      end: CallEndInfo.fromMap(m['end']),
    );
  }

  @override
  String toString() => 'CallInfo($id, $direction, $status, $number)';
}

/// What went wrong. [code] is one of `token_failed`, `token_invalid`, `registration_refused`,
/// `microphone_denied`, `not_started`, `call_failed`, `invalid_target`.
class PhoneError implements Exception {
  const PhoneError(this.code, this.message);

  final String code;
  final String message;

  static PhoneError? fromMap(Object? m) {
    if (m is! Map) return null;
    return PhoneError((m['code'] as String?) ?? 'call_failed', (m['message'] as String?) ?? '');
  }

  @override
  String toString() => '$code: $message';
}

/// Everything about the phone at one moment. Handy for UI state.
class PhoneState {
  const PhoneState({
    this.registration = RegistrationState.idle,
    this.connected = false,
    this.extension,
    this.calls = const [],
    this.error,
  });

  final RegistrationState registration;

  /// The secure WebSocket to the edge is open.
  final bool connected;

  /// The registered extension.
  final String? extension;

  /// Calls not yet ended, oldest first.
  final List<CallInfo> calls;
  final PhoneError? error;

  /// The newest incoming call that still rings.
  CallInfo? get incoming =>
      calls.lastWhereOrNull((c) => c.direction == CallDirection.inbound && c.status == CallStatus.ringing);

  /// The newest call that is not an unanswered incoming one.
  CallInfo? get active =>
      calls.lastWhereOrNull((c) => !(c.direction == CallDirection.inbound && c.status == CallStatus.ringing));

  static PhoneState fromMap(Map m) => PhoneState(
        registration: _enum(RegistrationState.values, m['registration'], RegistrationState.idle),
        connected: m['connected'] == true,
        extension: m['extension'] as String?,
        calls: [for (final c in (m['calls'] as List?) ?? const []) CallInfo.fromMap(c as Map)],
        error: PhoneError.fromMap(m['error']),
      );
}

extension<T> on List<T> {
  T? lastWhereOrNull(bool Function(T) test) {
    for (var i = length - 1; i >= 0; i--) {
      if (test(this[i])) return this[i];
    }
    return null;
  }
}

/// Phone events (from [VoiceKit.events]).
sealed class VoiceKitEvent {
  const VoiceKitEvent();
}

class RegistrationChanged extends VoiceKitEvent {
  const RegistrationChanged(this.state);
  final RegistrationState state;
}

/// A call is ringing on this phone. Answer with [VoiceKit.answer].
class IncomingCall extends VoiceKitEvent {
  const IncomingCall(this.call);
  final CallInfo call;
}

/// Status, mute, hold or call id changed.
class CallChanged extends VoiceKitEvent {
  const CallChanged(this.call);
  final CallInfo call;
}

class CallEnded extends VoiceKitEvent {
  const CallEnded(this.call, this.info);
  final CallInfo call;
  final CallEndInfo info;
}

class CallQualityChanged extends VoiceKitEvent {
  const CallQualityChanged(this.call, this.quality);
  final CallInfo call;
  final CallQuality quality;
}

/// A blind or attended transfer finished: [succeeded] false when the far end refused it.
class TransferResult extends VoiceKitEvent {
  const TransferResult(this.call, this.succeeded, this.statusCode);
  final CallInfo call;
  final bool succeeded;
  final int? statusCode;
}

class PhoneErrorEvent extends VoiceKitEvent {
  const PhoneErrorEvent(this.error);
  final PhoneError error;
}

/// The push token reached VoiceKit. [ready] false: the account has no push key for this app.
class PushRegistered extends VoiceKitEvent {
  const PushRegistered(this.ready);
  final bool ready;
}

/// Decodes one event from the native side; null for an unknown one.
VoiceKitEvent? eventFromMap(Map m) {
  CallInfo call() => CallInfo.fromMap(m['call'] as Map);
  switch (m['type']) {
    case 'registration':
      return RegistrationChanged(_enum(RegistrationState.values, m['state'], RegistrationState.idle));
    case 'incoming':
      return IncomingCall(call());
    case 'callChanged':
      return CallChanged(call());
    case 'callEnded':
      return CallEnded(call(), CallEndInfo.fromMap(m['end'])!);
    case 'quality':
      return CallQualityChanged(call(), CallQuality.fromMap(m['quality'])!);
    case 'transfer':
      return TransferResult(call(), m['succeeded'] == true, (m['statusCode'] as num?)?.toInt());
    case 'error':
      return PhoneErrorEvent(PhoneError.fromMap(m['error'])!);
    case 'pushRegistered':
      return PushRegistered(m['ready'] == true);
  }
  return null;
}
