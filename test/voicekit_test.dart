import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:voicekit_flutter/voicekit_flutter.dart';

const methods = MethodChannel('cloud.voicekit/phone');
const eventsName = 'cloud.voicekit/events';
const codec = StandardMethodCodec();

Map<String, Object?> callMap({String status = 'ringing', String direction = 'inbound'}) => {
      'id': 'c1',
      'callId': 'vk-1',
      'direction': direction,
      'status': status,
      'number': '1002',
      'name': 'Front desk',
      'queue': 'Sales',
      'headers': {'x-ticket': '42'},
      'muted': false,
      'held': false,
      'answeredAt': 1765000000000,
      'quality': {'mos': 4.4, 'codec': 'opus'},
    };

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  final calls = <MethodCall>[];

  /// Sends one event from the "native side" on the event channel.
  Future<void> nativeEvent(Map<String, Object?> event) => messenger.handlePlatformMessage(
        eventsName,
        codec.encodeSuccessEnvelope(event),
        (_) {},
      );

  setUp(() {
    calls.clear();
    messenger.setMockMethodCallHandler(methods, (call) async {
      calls.add(call);
      switch (call.method) {
        case 'call':
          return callMap(status: 'calling', direction: 'outbound');
        case 'hangup':
          throw PlatformException(code: 'call_failed', message: 'No call x on this phone.');
        case 'attendedTransfer':
          return {'transferId': 't1', 'consult': callMap(status: 'calling', direction: 'outbound')};
      }
      return null;
    });
    messenger.setMockStreamHandler(const EventChannel(eventsName), MockStreamHandler.inline(onListen: (_, _) {}));
  });

  test('start passes the settings, and the native side gets the token from Dart', () async {
    await VoiceKit.instance.start(tokenProvider: () async => '{"token":"json"}', displayName: 'Ana', callWaiting: false);
    expect(calls.single.method, 'start');
    expect(calls.single.arguments, {'displayName': 'Ana', 'callWaiting': false});

    final reply = Completer<ByteData?>();
    await messenger.handlePlatformMessage(
      'cloud.voicekit/phone',
      codec.encodeMethodCall(const MethodCall('fetchToken')),
      reply.complete,
    );
    expect(codec.decodeEnvelope((await reply.future)!), '{"token":"json"}');
  });

  test('call returns the new call', () async {
    final c = await VoiceKit.instance.call('*43', headers: {'X-Ref': '1'});
    expect(calls.single.arguments, {'target': '*43', 'headers': {'X-Ref': '1'}});
    expect(c.status, CallStatus.calling);
    expect(c.direction, CallDirection.outbound);
    expect(c.headers, {'x-ticket': '42'});
    expect(c.quality?.mos, 4.4);
    expect(c.answeredAt, DateTime.fromMillisecondsSinceEpoch(1765000000000));
  });

  test('native errors become PhoneError', () async {
    await expectLater(
      VoiceKit.instance.hangup('x'),
      throwsA(isA<PhoneError>().having((e) => e.code, 'code', 'call_failed')),
    );
  });

  test('attended transfer completes by its id', () async {
    final t = await VoiceKit.instance.attendedTransfer('c1', '1003');
    expect(t.consult.status, CallStatus.calling);
    await t.complete();
    expect(calls.last.method, 'completeTransfer');
    expect(calls.last.arguments, {'transferId': 't1'});
  });

  test('handlePush ignores pushes that are not VoiceKit and stringifies the data', () async {
    expect(await VoiceKit.instance.handlePush({'other': 1}), isFalse);
    expect(calls, isEmpty);
    await VoiceKit.instance.handlePush({'vk_type': 'call', 'vk_sent_at': 12});
    expect(calls.single.arguments, {
      'data': {'vk_type': 'call', 'vk_sent_at': '12'}
    });
  });

  test('events update the state and come out typed', () async {
    final got = <VoiceKitEvent>[];
    final sub = VoiceKit.instance.events.listen(got.add);
    await pumpEventQueue();
    await nativeEvent({
      'type': 'state',
      'state': {'registration': 'registered', 'connected': true, 'extension': '1001', 'calls': [callMap()]},
    });
    await nativeEvent({'type': 'incoming', 'call': callMap()});
    await nativeEvent({
      'type': 'callEnded',
      'call': callMap(status: 'ended'),
      'end': {'originator': 'remote', 'cause': 'Busy', 'statusCode': 486, 'duration': 0},
    });
    await nativeEvent({'type': 'something new'});
    await pumpEventQueue();

    final state = VoiceKit.instance.state.value;
    expect(state.registration, RegistrationState.registered);
    expect(state.extension, '1001');
    expect(state.incoming?.id, 'c1');
    expect(state.active, isNull);

    expect(got, hasLength(2));
    expect((got[0] as IncomingCall).call.queue, 'Sales');
    final ended = got[1] as CallEnded;
    expect(ended.info.originator, EndOriginator.remote);
    expect(ended.info.statusCode, 486);
    await sub.cancel();
  });
}
