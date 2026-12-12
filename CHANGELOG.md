## 0.2.0

- `removePushToken()`: stop call pushes to this device at sign-out (call it before `stop()`).
- `start()` never restarts a phone that is registered, connecting or on a call: the engine
  only becomes the token provider. Before, on Android it reconnected and dropped a call in
  progress (push in the background engine, answered, then the main engine called `start()`).
- A call push connects a phone that was waiting to reconnect at once, with its backoff reset
  (native SDKs 0.1.2, `Phone.reconnectNow()`). Before, it only started an idle or failed phone,
  so on Android 16 a backgrounded phone often reconnected after the caller gave up.
- `getState()`: read the phone's state on demand.
- Docs: `CallStatus.connecting` also covers an outgoing call ringing at the far end.

## 0.1.0

- First release: calls, mute, hold, keypad, blind and attended transfer, speaker, call
  quality, CallKit on iOS, push for incoming calls (VoIP on iOS, Firebase on Android).
