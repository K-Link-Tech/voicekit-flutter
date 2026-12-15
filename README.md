# VoiceKit for Flutter

Make and take calls in your Flutter app as a VoiceKit extension. The plugin runs VoiceKit's
native iOS and Android SDKs: SIP over secure WebSocket, WebRTC audio (Opus), CallKit on iOS, a
full-screen call notification on Android, and push so calls ring the app when it is closed.

Guide: https://docs.voicekit.cloud/sdks/flutter

## Install

```yaml
dependencies:
  voicekit_flutter:
    git:
      url: https://github.com/K-Link-Tech/voicekit-flutter
      ref: 0.2.5
```

- iOS 15+, through Swift Package Manager (on by default in current Flutter; otherwise
  `flutter config --enable-swift-package-manager`). Info.plist: `NSMicrophoneUsageDescription`,
  and `UIBackgroundModes` with `audio` and `voip`. Add the Push Notifications capability.
- Android 7.0+ (API 24). The plugin brings its permissions and call service.

## Use

```dart
import 'package:voicekit_flutter/voicekit_flutter.dart';

final phone = VoiceKit.instance;

await phone.requestPermissions();
await phone.start(tokenProvider: () async {
  // Ask YOUR backend. It calls POST /v1/tenants/{tenant}/agents/{user}/sdk-token with its
  // VoiceKit API key and returns the JSON unchanged. The app never sees the API key.
  final r = await http.post(Uri.parse('https://your-backend.example/api/voicekit-token'),
      headers: {'Authorization': 'Bearer $sessionToken'});
  return r.body;
});

phone.events.listen((e) {
  if (e is IncomingCall) showIncomingCall(e.call);  // then phone.answer(e.call.id)
});

final call = await phone.call('+14155550123');      // or '1002', or '*43' (echo test)
await phone.setMuted(call.id, true);
await phone.setOnHold(call.id, true);
await phone.sendDtmf(call.id, '1#');
await phone.blindTransfer(call.id, '1003');
await phone.hangup(call.id);
```

`phone.state` is a `ValueListenable<PhoneState>` (registration, calls, errors), handy with
`ValueListenableBuilder`.

## Push (calls while the app is closed)

- iOS: nothing to call. The plugin registers for VoIP pushes and reports calls to CallKit.
- Android, with `firebase_messaging`:

```dart
@pragma('vm:entry-point')
Future<void> onBackgroundMessage(RemoteMessage m) async {
  await VoiceKit.instance.start(tokenProvider: fetchVoiceKitToken);
  await VoiceKit.instance.handlePush(m.data);
}

FirebaseMessaging.onBackgroundMessage(onBackgroundMessage);
FirebaseMessaging.onMessage.listen((m) => VoiceKit.instance.handlePush(m.data));
await VoiceKit.instance.setPushToken((await FirebaseMessaging.instance.getToken())!);
FirebaseMessaging.instance.onTokenRefresh.listen(VoiceKit.instance.setPushToken);
```

Upload your app's Apple VoIP key and Firebase key in the VoiceKit dashboard (Developers, Mobile
push).

## Example

`example/` is a small app: paste an sdk-token, call `*43`, try mute, hold, keypad and speaker.

## License

MIT
