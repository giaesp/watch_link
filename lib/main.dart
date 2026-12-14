import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:permission_handler/permission_handler.dart';

import 'health.dart';

void main() => runApp(const WatchLinkApp());

class WatchLinkApp extends StatelessWidget {
  const WatchLinkApp({super.key});

  @override
  Widget build(BuildContext context) => MaterialApp(
        title: 'Watch Link',
        theme: ThemeData(colorSchemeSeed: const Color(0xFFFFC915), useMaterial3: true),
        darkTheme: ThemeData(
            colorSchemeSeed: const Color(0xFFFFC915), brightness: Brightness.dark, useMaterial3: true),
        home: const HomePage(),
      );
}

class Watch {
  static const cmd = MethodChannel('watch_link/cmd');
  static const events = EventChannel('watch_link/events');
  static Future<T?> call<T>(String m, [Map<String, dynamic>? a]) => cmd.invokeMethod<T>(m, a);
}

class HomePage extends StatefulWidget {
  const HomePage({super.key});
  @override
  State<HomePage> createState() => _HomePageState();
}

class _HomePageState extends State<HomePage> with WidgetsBindingObserver {
  StreamSubscription? _sub;
  String _state = 'IDLE';
  String _stateText = 'Disconnesso';
  int? _battery;
  String? _mac;
  List<Map> _bonded = [];
  bool _batteryOk = false;
  bool _notifOk = false;
  final List<String> _log = [];

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _sub = Watch.events.receiveBroadcastStream().listen(_onEvent);
    _init();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _sub?.cancel();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState s) {
    if (s == AppLifecycleState.resumed) _refreshChecks();
  }

  Future<void> _init() async {
    await [
      Permission.bluetoothConnect,
      Permission.bluetoothScan,
      Permission.notification,
      Permission.phone,
    ].request();
    final bonded = await Watch.call<List>('bondedWatches') ?? [];
    final mac = await Watch.call<String>('savedMac');
    final st = await Watch.call<String>('state') ?? 'IDLE';
    setState(() {
      _bonded = bonded.cast<Map>();
      _mac = mac ?? (bonded.isNotEmpty ? bonded.first['mac'] as String : null);
      _state = st;
    });
    await _refreshChecks();
    if (mac != null && st == 'IDLE') Watch.call('connect', {'mac': mac});
  }

  Future<void> _refreshChecks() async {
    final b = await Watch.call<bool>('isIgnoringBattery') ?? false;
    final n = await Watch.call<bool>('hasNotificationAccess') ?? false;
    if (mounted) setState(() { _batteryOk = b; _notifOk = n; });
  }

  void _onEvent(dynamic e) {
    final m = Map<String, dynamic>.from(e as Map);
    setState(() {
      switch (m['event']) {
        case 'state':
          _state = m['state'];
          _stateText = m['text'];
        case 'battery':
          _battery = m['level'];
        case 'log':
          _log.insert(0, '${TimeOfDay.now().format(context)}  ${m['msg']}');
          if (_log.length > 300) _log.removeLast();
      }
    });
  }

  Color get _stateColor => switch (_state) {
        'READY' => Colors.green,
        'CONNECTING' || 'DISCOVERING' => Colors.orange,
        'WAITING' => Colors.amber,
        _ => Colors.grey,
      };

  @override
  Widget build(BuildContext context) {
    final ready = _state == 'READY';
    // The saved MAC may be the BLE address (EF:..) while the bonded one is classic (50:..):
    // they differ only in the first byte, so match on the last 5.
    String tail(String? m) => (m ?? '').length > 3 ? m!.substring(3).toUpperCase() : '';
    final name = _bonded.firstWhere((d) => tail(d['mac'] as String?) == tail(_mac),
        orElse: () => {'name': _mac == null ? 'Nessun orologio' : 'Orologio'})['name'];
    return Scaffold(
      appBar: AppBar(title: const Text('Watch Link'), actions: [
        IconButton(
          tooltip: 'Salute',
          icon: const Icon(Icons.favorite),
          onPressed: () => Navigator.push(context, MaterialPageRoute(builder: (_) => HealthPage(ready: ready))),
        ),
      ]),
      body: ListView(padding: const EdgeInsets.all(16), children: [
        Card(
          child: ListTile(
            leading: Icon(Icons.watch, color: _stateColor, size: 40),
            title: Text('${name ?? ''}'),
            subtitle: Text('$_stateText\n${_mac ?? ''}'),
            isThreeLine: true,
            trailing: _battery == null
                ? null
                : Column(mainAxisAlignment: MainAxisAlignment.center, children: [
                    const Icon(Icons.battery_std),
                    Text('$_battery%'),
                  ]),
          ),
        ),
        if (_bonded.length > 1)
          DropdownButton<String>(
            value: _bonded.map((d) => d['mac'] as String).firstWhere((m) => tail(m) == tail(_mac), orElse: () => _bonded.first['mac'] as String),
            isExpanded: true,
            items: [
              for (final d in _bonded)
                DropdownMenuItem(value: d['mac'] as String, child: Text('${d['name']}  ${d['mac']}'))
            ],
            onChanged: (v) => setState(() => _mac = v),
          ),
        const SizedBox(height: 8),
        Wrap(spacing: 8, runSpacing: 8, children: [
          FilledButton.icon(
            icon: Icon(_state == 'IDLE' ? Icons.link : Icons.link_off),
            label: Text(_state == 'IDLE' ? 'Connetti' : 'Disconnetti'),
            onPressed: _mac == null
                ? null
                : () => _state == 'IDLE' ? Watch.call('connect', {'mac': _mac}) : Watch.call('disconnect'),
          ),
          OutlinedButton(onPressed: ready ? () => Watch.call('battery') : null, child: const Text('Batteria')),
          OutlinedButton(onPressed: ready ? () => Watch.call('syncTime') : null, child: const Text('Sincronizza ora')),
          OutlinedButton(onPressed: ready ? () => Watch.call('basicInfo') : null, child: const Text('Info')),
          OutlinedButton(onPressed: ready ? () => Watch.call('syncHealth') : null, child: const Text('Sync salute')),
          OutlinedButton(onPressed: ready ? () => Watch.call('testNotify') : null, child: const Text('Notifica test')),
        ]),
        const SizedBox(height: 16),
        _check('Esclusa da ottimizzazione batteria', _batteryOk, () => Watch.call('requestIgnoreBattery'),
            'Necessario per evitare che Android chiuda la connessione.'),
        _check('Accesso alle notifiche', _notifOk, () => Watch.call('openNotificationAccess'),
            'Per inoltrare le notifiche delle app all\'orologio.'),
        const SizedBox(height: 16),
        Text('Log', style: Theme.of(context).textTheme.titleMedium),
        const Divider(),
        for (final l in _log.take(100)) Text(l, style: const TextStyle(fontFamily: 'monospace', fontSize: 11)),
      ]),
    );
  }

  Widget _check(String t, bool ok, VoidCallback fix, String why) => ListTile(
        leading: Icon(ok ? Icons.check_circle : Icons.warning_amber, color: ok ? Colors.green : Colors.orange),
        title: Text(t),
        subtitle: Text(why),
        trailing: ok ? null : TextButton(onPressed: fix, child: const Text('Attiva')),
      );
}
