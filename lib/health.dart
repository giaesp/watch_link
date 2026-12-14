import 'dart:convert';
import 'dart:math' as math;

import 'package:flutter/material.dart';

import 'main.dart' show Watch;

/// Decoded V3 health data of one day, from the raw blocks the watch sends.
/// Time offsets: heart rate in seconds, stress/HRV in minutes, both as deltas from the
/// previous sample (the first one from midnight); steps come in `per_minute` slots.
class HealthDay {
  HealthDay(this.blocks);
  final Map<String, dynamic> blocks;

  Map<String, dynamic>? _b(String k) => blocks[k] as Map<String, dynamic>?;

  /// (minute of day, value) samples from delta offsets; zero values are "no reading".
  static List<(double, int)> _series(List? items, String val, String off, double toMin) {
    final out = <(double, int)>[];
    var t = 0.0;
    for (final i in items ?? const []) {
      t += (i[off] as num) * toMin;
      final v = (i[val] as num).toInt();
      if (v > 0 && v < 255) out.add((t, v));
    }
    return out;
  }

  // ---- steps / activity (7008)
  Map<String, dynamic>? get activity => _b('7008');
  int get steps => activity?['total_step'] ?? 0;
  int get distanceM => activity?['total_distances'] ?? 0;
  int get activeKcal => activity?['total_activity_calories'] ?? 0;
  int get restKcal => activity?['total_rest_activity_calories'] ?? 0;
  int get activeMin => activity?['total_active_time'] ?? 0;
  int get standingHours => activity?['standing_time'] ?? 0;
  List<(double, int)> get stepSlots {
    final a = activity;
    if (a == null) return [];
    final per = (a['per_minute'] as num?)?.toDouble() ?? 15;
    final items = (a['items'] as List?) ?? [];
    return [for (var i = 0; i < items.length; i++) (i * per, (items[i]['step_count'] as num).toInt())];
  }

  // ---- heart rate (7003)
  Map<String, dynamic>? get hr => _b('7003');
  List<(double, int)> get hrSeries => _series(hr?['items'], 'heartRateVal', 'offset', 1 / 60);
  int? get restingHr => hr?['silentHR'];
  int? get maxHr => hr == null ? null : hrSeries.map((e) => e.$2).fold<int>(0, math.max);
  int? get minHr => hr == null || hrSeries.isEmpty ? null : hrSeries.map((e) => e.$2).reduce(math.min);
  int? get avgHr {
    final s = hrSeries;
    return s.isEmpty ? null : (s.map((e) => e.$2).reduce((a, b) => a + b) / s.length).round();
  }

  /// Minutes in the 5 heart-rate zones (threshold = lower bound bpm).
  List<(int, int)> get hrZones =>
      [for (final z in (hr?['hrInterval'] as List?) ?? []) ((z['threshold'] as num).toInt(), (z['minute'] as num).toInt())];

  // ---- stress (7002), HRV (7016), respiratory rate (7014)
  List<(double, int)> get stress => _series(_b('7002')?['items'], 'value', 'offset', 1);
  List<(double, int)> get hrv => _series(_b('7016')?['items'], 'hrvValue', 'minOffset', 1);
  List<(double, int)> get resp {
    // start_time = seconds from midnight (absolute, not a delta); 255 = invalid
    return [
      for (final i in (_b('7014')?['items'] as List?) ?? [])
        if ((i['respid'] as num) > 0 && (i['respid'] as num) < 255)
          ((i['start_time'] as num) / 60, (i['respid'] as num).toInt())
    ];
  }

  // ---- other series that this watch may or may not send
  List<(double, int)> get spo2 => _series(_b('7001')?['items'], 'value', 'offset', 1);
  List<(double, int)> get bodyEnergy => _series(_b('7015')?['items'], 'value', 'offset', 1);

  // ---- sleep (7009)
  Map<String, dynamic>? get sleep {
    final s = _b('7009');
    return s == null || (s['total_sleep_time_mins'] ?? 0) == 0 ? null : s;
  }

  // ---- workouts (7004_hhmmss)
  List<Map<String, dynamic>> get workouts {
    final w = [for (final e in blocks.entries) if (e.key.startsWith('7004_')) e.value as Map<String, dynamic>];
    w.sort((a, b) => (a['hour'] * 60 + a['minute']).compareTo(b['hour'] * 60 + b['minute']));
    return w;
  }

  static Future<HealthDay> load(String day) async {
    final raw = await Watch.call<Map>('healthDay', {'day': day}) ?? {};
    return HealthDay({for (final e in raw.entries) e.key as String: jsonDecode(e.value as String)});
  }
}

String hm(double minuteOfDay) {
  final m = minuteOfDay.round();
  return '${(m ~/ 60).toString().padLeft(2, '0')}:${(m % 60).toString().padLeft(2, '0')}';
}

String dur(int mins) => mins >= 60 ? '${mins ~/ 60} h ${mins % 60} min' : '$mins min';

class HealthPage extends StatefulWidget {
  const HealthPage({super.key, required this.ready});
  final bool ready;
  @override
  State<HealthPage> createState() => _HealthPageState();
}

class _HealthPageState extends State<HealthPage> {
  List<String> _days = [];
  String? _day;
  HealthDay? _data;
  bool _syncing = false;

  @override
  void initState() {
    super.initState();
    _reload();
    Watch.events.receiveBroadcastStream().listen((e) {
      final m = Map<String, dynamic>.from(e as Map);
      if (m['event'] == 'healthSynced') {
        if (mounted) setState(() => _syncing = false);
        _reload();
      }
    });
  }

  Future<void> _reload() async {
    final days = (await Watch.call<List>('healthDays') ?? []).cast<String>();
    final day = (_day != null && days.contains(_day)) ? _day : (days.isEmpty ? null : days.first);
    final data = day == null ? null : await HealthDay.load(day);
    if (mounted) setState(() { _days = days; _day = day; _data = data; });
  }

  @override
  Widget build(BuildContext context) {
    final d = _data;
    return Scaffold(
      appBar: AppBar(title: const Text('Salute'), actions: [
        if (_days.isNotEmpty)
          DropdownButton<String>(
            value: _day,
            underline: const SizedBox(),
            items: [for (final x in _days) DropdownMenuItem(value: x, child: Text(x))],
            onChanged: (v) async {
              final data = await HealthDay.load(v!);
              setState(() { _day = v; _data = data; });
            },
          ),
        IconButton(
          tooltip: 'Sincronizza',
          icon: _syncing
              ? const SizedBox(width: 20, height: 20, child: CircularProgressIndicator(strokeWidth: 2))
              : const Icon(Icons.sync),
          onPressed: !widget.ready || _syncing
              ? null
              : () { setState(() => _syncing = true); Watch.call('syncHealth'); },
        ),
      ]),
      body: d == null
          ? const Center(child: Text('Nessun dato. Collega l\'orologio e sincronizza.'))
          : RefreshIndicator(
              onRefresh: _reload,
              child: ListView(padding: const EdgeInsets.all(12), children: [
                _stepsCard(d),
                _hrCard(d),
                _sleepCard(d),
                if (d.stress.isNotEmpty) _seriesCard('Stress', Icons.psychology, d.stress, Colors.deepPurple, unit: ''),
                if (d.hrv.isNotEmpty) _seriesCard('HRV', Icons.monitor_heart, d.hrv, Colors.teal, unit: ' ms'),
                if (d.resp.isNotEmpty) _seriesCard('Respirazione', Icons.air, d.resp, Colors.blue, unit: ' atti/min'),
                if (d.spo2.isNotEmpty) _seriesCard('SpO₂', Icons.bloodtype, d.spo2, Colors.red, unit: '%'),
                if (d.bodyEnergy.isNotEmpty) _seriesCard('Energia corporea', Icons.bolt, d.bodyEnergy, Colors.amber, unit: ''),
                for (final w in d.workouts) _workoutCard(w),
              ]),
            ),
    );
  }

  Widget _card(String title, IconData icon, Color c, List<Widget> children) => Card(
        child: Padding(
          padding: const EdgeInsets.all(14),
          child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
            Row(children: [Icon(icon, color: c), const SizedBox(width: 8), Text(title, style: Theme.of(context).textTheme.titleMedium)]),
            const SizedBox(height: 10),
            ...children,
          ]),
        ),
      );

  Widget _stats(List<(String, String)> s) => Wrap(spacing: 20, runSpacing: 8, children: [
        for (final (k, v) in s)
          Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
            Text(v, style: Theme.of(context).textTheme.titleLarge),
            Text(k, style: Theme.of(context).textTheme.bodySmall),
          ]),
      ]);

  Widget _stepsCard(HealthDay d) => _card('Attività', Icons.directions_walk, Colors.orange, [
        _stats([
          ('passi', '${d.steps}'),
          ('km', (d.distanceM / 1000).toStringAsFixed(2)),
          ('kcal attive', '${d.activeKcal}'),
          ('kcal totali', '${d.activeKcal + d.restKcal}'),
          ('min attivi', '${d.activeMin}'),
          ('ore in piedi', '${d.standingHours}'),
        ]),
        const SizedBox(height: 12),
        SizedBox(height: 90, child: Chart(d.stepSlots, Colors.orange, bars: true)),
      ]);

  Widget _hrCard(HealthDay d) => d.hr == null
      ? const SizedBox()
      : _card('Battito', Icons.favorite, Colors.red, [
          _stats([
            ('a riposo', '${d.restingHr ?? '-'}'),
            ('media', '${d.avgHr ?? '-'}'),
            ('min', '${d.minHr ?? '-'}'),
            ('max', '${d.maxHr ?? '-'}'),
          ]),
          const SizedBox(height: 12),
          SizedBox(height: 120, child: Chart(d.hrSeries, Colors.red)),
          const SizedBox(height: 8),
          for (final (thr, min) in d.hrZones.where((z) => z.$2 > 0))
            Text('≥ $thr bpm: ${dur(min)}', style: Theme.of(context).textTheme.bodySmall),
        ]);

  Widget _sleepCard(HealthDay d) {
    final s = d.sleep;
    if (s == null) {
      return _card('Sonno', Icons.bedtime, Colors.indigo, [const Text('Nessun dato del sonno per questo giorno.')]);
    }
    String t(String p) => '${s['${p}_hour'].toString().padLeft(2, '0')}:${s['${p}_minte'].toString().padLeft(2, '0')}';
    // Stage codes (IDO V3): 1 awake, 2 light, 3 deep, 4 REM.
    const stageColor = {1: Colors.orange, 2: Colors.lightBlue, 3: Colors.indigo, 4: Colors.purple};
    final items = (s['items'] as List?) ?? [];
    final total = items.fold<int>(0, (a, i) => a + (i['duration'] as num).toInt());
    return _card('Sonno', Icons.bedtime, Colors.indigo, [
      _stats([
        ('totale', dur(s['total_sleep_time_mins'])),
        ('addormentato', t('fall_asleep')),
        ('sveglia', t('get_up')),
        if ((s['sleep_score'] ?? 0) > 0) ('punteggio', '${s['sleep_score']}'),
      ]),
      const SizedBox(height: 10),
      if (total > 0)
        ClipRRect(
          borderRadius: BorderRadius.circular(4),
          child: SizedBox(
            height: 22,
            child: Row(children: [
              for (final i in items)
                Expanded(
                  flex: math.max(1, (i['duration'] as num).toInt()),
                  child: Container(color: stageColor[i['stage']] ?? Colors.grey),
                ),
            ]),
          ),
        ),
      const SizedBox(height: 8),
      _stats([
        ('profondo', dur(s['deep_mins'] ?? 0)),
        ('leggero', dur(s['light_mins'] ?? 0)),
        ('REM', dur(s['rem_mins'] ?? 0)),
        ('sveglio', dur(s['wake_mins'] ?? 0)),
        if ((s['sleep_avg_hr_value'] ?? 0) > 0) ('battito medio', '${s['sleep_avg_hr_value']}'),
        if ((s['sleep_avg_spo2_value'] ?? 0) > 0) ('SpO₂ medio', '${s['sleep_avg_spo2_value']}%'),
        if ((s['sleep_avg_respir_rate_value'] ?? 0) > 0) ('respiro medio', '${s['sleep_avg_respir_rate_value']}'),
      ]),
    ]);
  }

  Widget _seriesCard(String title, IconData icon, List<(double, int)> s, Color c, {required String unit}) {
    final vals = s.map((e) => e.$2).toList();
    final avg = (vals.reduce((a, b) => a + b) / vals.length).round();
    return _card(title, icon, c, [
      _stats([
        ('ultimo (${hm(s.last.$1)})', '${vals.last}$unit'),
        ('media', '$avg$unit'),
        ('min', '${vals.reduce(math.min)}$unit'),
        ('max', '${vals.reduce(math.max)}$unit'),
        ('misure', '${vals.length}'),
      ]),
      const SizedBox(height: 12),
      SizedBox(height: 90, child: Chart(s, c)),
    ]);
  }

  Widget _workoutCard(Map<String, dynamic> w) {
    final start = '${w['hour'].toString().padLeft(2, '0')}:${w['minute'].toString().padLeft(2, '0')}';
    final secs = (w['durations'] as num?)?.toInt() ?? 0;
    return _card('Allenamento (tipo ${w['type']}) · $start', Icons.fitness_center, Colors.green, [
      _stats([
        ('durata', dur(secs ~/ 60)),
        if ((w['distance'] ?? 0) > 0) ('km', ((w['distance'] as num) / 1000).toStringAsFixed(2)),
        ('kcal', '${w['calories'] ?? 0}'),
        if ((w['step'] ?? 0) > 0) ('passi', '${w['step']}'),
        if ((w['avg_hr_value'] ?? 0) > 0) ('battito medio', '${w['avg_hr_value']}'),
        if ((w['max_hr_value'] ?? 0) > 0) ('battito max', '${w['max_hr_value']}'),
      ]),
    ]);
  }
}

/// Minimal line/bar chart over a 24 h axis.
class Chart extends StatelessWidget {
  const Chart(this.points, this.color, {super.key, this.bars = false});
  final List<(double, int)> points;
  final Color color;
  final bool bars;
  @override
  Widget build(BuildContext context) => CustomPaint(
        painter: _ChartPainter(points, color, bars, Theme.of(context).colorScheme.outlineVariant,
            Theme.of(context).textTheme.bodySmall!),
        size: Size.infinite,
      );
}

class _ChartPainter extends CustomPainter {
  _ChartPainter(this.p, this.c, this.bars, this.grid, this.label);
  final List<(double, int)> p;
  final Color c;
  final bool bars;
  final Color grid;
  final TextStyle label;

  @override
  void paint(Canvas canvas, Size size) {
    const lh = 14.0;
    final h = size.height - lh;
    final g = Paint()..color = grid..strokeWidth = 1;
    for (final hr in [0, 6, 12, 18, 24]) {
      final x = size.width * hr / 24;
      canvas.drawLine(Offset(x, 0), Offset(x, h), g);
      final tp = TextPainter(text: TextSpan(text: '$hr', style: label), textDirection: TextDirection.ltr)..layout();
      tp.paint(canvas, Offset((x - tp.width / 2).clamp(0, size.width - tp.width), h + 1));
    }
    if (p.isEmpty) return;
    final vals = p.map((e) => e.$2);
    final mx = vals.reduce(math.max).toDouble();
    final mn = bars ? 0.0 : vals.reduce(math.min).toDouble() * 0.9;
    double y(int v) => h - (v - mn) / math.max(1, mx - mn) * h;
    double x(double m) => size.width * m / 1440;
    final paint = Paint()..color = c..strokeWidth = bars ? math.max(1, size.width / 100) : 1.5..style = PaintingStyle.stroke;
    if (bars) {
      for (final (m, v) in p) {
        if (v > 0) canvas.drawLine(Offset(x(m), h), Offset(x(m), y(v)), paint);
      }
    } else {
      final path = Path()..moveTo(x(p.first.$1), y(p.first.$2));
      for (final (m, v) in p.skip(1)) {
        path.lineTo(x(m), y(v));
      }
      canvas.drawPath(path, paint);
    }
  }

  @override
  bool shouldRepaint(covariant _ChartPainter o) => o.p != p;
}
