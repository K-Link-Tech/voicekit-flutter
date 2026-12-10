import 'package:material_ui/material_ui.dart';
import 'package:voicekit_flutter/voicekit_flutter.dart';

/// VoiceKit example: paste an sdk-token, then call `*43` (echo test), an extension or a number.
///
/// In your app the token provider asks YOUR backend, which calls
/// `POST /v1/tenants/{tenant}/agents/{user}/sdk-token` with its API key.
void main() => runApp(const MaterialApp(title: 'VoiceKit example', home: PhoneScreen()));

class PhoneScreen extends StatefulWidget {
  const PhoneScreen({super.key});

  @override
  State<PhoneScreen> createState() => _PhoneScreenState();
}

class _PhoneScreenState extends State<PhoneScreen> {
  final _phone = VoiceKit.instance;
  final _token = TextEditingController();
  final _dial = TextEditingController(text: '*43');
  final _log = <String>[];

  @override
  void initState() {
    super.initState();
    _phone.events.listen((e) {
      final line = switch (e) {
        RegistrationChanged(:final state) => 'registration: ${state.name}',
        IncomingCall(:final call) => 'incoming from ${call.number}',
        CallEnded(:final call, :final info) => 'ended ${call.number}: ${info.cause}',
        TransferResult(:final succeeded) => 'transfer ${succeeded ? 'done' : 'refused'}',
        PhoneErrorEvent(:final error) => 'error $error',
        PushRegistered(:final ready) => 'push registered (key ready: $ready)',
        _ => null,
      };
      if (line != null) setState(() => _log.insert(0, line));
    });
  }

  Future<void> _start() async {
    await _phone.requestPermissions();
    await _phone.start(tokenProvider: () async => _token.text.trim());
  }

  Future<void> _run(Future<void> Function() action) async {
    try {
      await action();
    } on PhoneError catch (e) {
      if (mounted) ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('$e')));
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('VoiceKit')),
      body: ValueListenableBuilder<PhoneState>(
        valueListenable: _phone.state,
        builder: (context, state, _) => ListView(
          padding: const EdgeInsets.all(16),
          children: [
            Text('Registration: ${state.registration.name}${state.extension == null ? '' : ' as ${state.extension}'}'),
            if (state.registration == RegistrationState.idle || state.registration == RegistrationState.failed) ...[
              TextField(controller: _token, maxLines: 3, decoration: const InputDecoration(labelText: 'sdk-token JSON')),
              FilledButton(onPressed: () => _run(_start), child: const Text('Start')),
            ],
            Row(children: [
              Expanded(child: TextField(controller: _dial, decoration: const InputDecoration(labelText: 'Number or extension'))),
              IconButton(icon: const Icon(Icons.call), onPressed: () => _run(() => _phone.call(_dial.text.trim()))),
            ]),
            for (final c in state.calls) _CallCard(call: c, run: _run),
            const Divider(),
            for (final l in _log) Text(l, style: Theme.of(context).textTheme.bodySmall),
          ],
        ),
      ),
    );
  }
}

class _CallCard extends StatelessWidget {
  const _CallCard({required this.call, required this.run});

  final CallInfo call;
  final Future<void> Function(Future<void> Function()) run;

  @override
  Widget build(BuildContext context) {
    final phone = VoiceKit.instance;
    final ringing = call.direction == CallDirection.inbound && call.status == CallStatus.ringing;
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(12),
        child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
          Text('${call.name.isEmpty ? call.number : call.name} · ${call.status.name}'
              '${call.queue == null ? '' : ' · queue ${call.queue}'}'),
          if (call.quality?.mos != null) Text('MOS ${call.quality!.mos!.toStringAsFixed(1)} (${call.quality!.codec})'),
          Wrap(spacing: 8, children: [
            if (ringing) ...[
              FilledButton(onPressed: () => run(() => phone.answer(call.id)), child: const Text('Answer')),
              OutlinedButton(onPressed: () => run(() => phone.reject(call.id)), child: const Text('Decline')),
            ] else ...[
              OutlinedButton(
                  onPressed: () => run(() => phone.setMuted(call.id, !call.muted)), child: Text(call.muted ? 'Unmute' : 'Mute')),
              OutlinedButton(
                  onPressed: () => run(() => phone.setOnHold(call.id, !call.held)), child: Text(call.held ? 'Resume' : 'Hold')),
              OutlinedButton(onPressed: () => run(() => phone.sendDtmf(call.id, '1')), child: const Text('Key 1')),
              OutlinedButton(
                  onPressed: () => run(() async => phone.setSpeaker(!await phone.isSpeakerOn())), child: const Text('Speaker')),
              FilledButton(onPressed: () => run(() => phone.hangup(call.id)), child: const Text('Hang up')),
            ],
          ]),
        ]),
      ),
    );
  }
}
