## 0.2.6

- Android: the ringtone of a call that woke the app plays until it is answered. When the call's
  INVITE arrived, the SDK posted the push's ringing notification a second time, and some phones
  (OPPO, Android 12) stopped the ringtone at that repost. The notification is now posted once;
  Answer and Decline use the same call id. Native SDKs 0.1.8 (no iOS change).

## 0.2.5

- Android: the ringtone of a call that woke the app (in the background or closed) plays in full
  on the loudspeaker. The phone switched to call audio mode when the INVITE arrived, so Android
  cut the ringtone after half a second and played it on the earpiece. Call audio mode now starts
  when the call is answered (incoming) or dialled (outgoing). Native SDKs 0.1.7.
- Android: a late cancel push from an earlier queue round no longer hides the next round's
  ringing notification (every round has the same call id). New `Phone.cancelPushEnds()`.
- iOS: `start()` after `removePushToken()` in the same app run (sign out, then in again as the
  same user) sends the VoIP token again, so calls wake the app again without a relaunch. New
  `VoiceKitCallKit.refreshPushToken()`. On Android, call `setPushToken` again after sign-in.

## 0.2.4

- Android: an incoming call shows its caller and the Answer and Decline buttons on the lock
  screen of phones that hide sensitive notification content. The call notifications are now
  public themselves; Android ignores the channel's lock screen setting when an app sets it, so
  they were shown as hidden text. Native iOS and Android SDKs 0.1.6 (no iOS change).

## 0.2.3

- iOS: the first call answered after the app starts has audio. The audio session was still in
  its default category when CallKit's answer action was fulfilled, so CallKit never activated it
  and WebRTC never started audio (silent both ways until an outgoing call had set the category).
  The SDK now sets the voice category, without activating the session, before it fulfills
  CallKit's start and answer actions (new `VoiceKitAudio.prepareForCall()`). Native iOS and
  Android SDKs 0.1.5 (no Android change).

## 0.2.2

- Audio on answered calls goes both ways again. The SDKs added the microphone in a way WebRTC
  does not reuse for an incoming offer, so the answer to every incoming call was receive only:
  the agent heard the caller, the caller heard nothing. Holding an answered call also offered a
  second audio section. Outgoing calls were not affected. Native iOS and Android SDKs 0.1.4.

## 0.2.1

- Android: a cancel push now also ends a call that is still ringing for that VoiceKit call id,
  when its SIP CANCEL was lost (for example on a connection that died while the app was in the
  background). Before, the stuck call kept "ringing" in the SDK and, with call waiting off, the
  phone answered Busy to every later call. A call whose INVITE came after the cancel was sent
  (the next queue round) keeps ringing. Native Android SDK 0.1.3, `Phone.handleCancelPush()`.
- iOS: when CallKit refuses a call (Do Not Disturb, a blocked number, a simulator), the call's
  push and its INVITE no longer report it twice; the call is declined once (native iOS SDK 0.1.3).
- The SDKs report their real version in the SIP User-Agent (it said 0.1.0 before).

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
