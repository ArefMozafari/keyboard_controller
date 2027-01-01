// A device check for stuck keyboard phases. Run: flutter run -t lib/phase_probe.dart
import 'dart:async';

import 'package:flutter/material.dart';
import 'package:keyboard_controller/keyboard_controller.dart';

void main() => runApp(const PhaseProbeApp());

/// Shows the live keyboard state and flags a phase that stays mid-cycle.
class PhaseProbeApp extends StatelessWidget {
  const PhaseProbeApp({super.key});

  @override
  Widget build(BuildContext context) => MaterialApp(
    builder: (context, child) => KeyboardScope(child: child!),
    home: const PhaseProbeScreen(),
  );
}

class PhaseProbeScreen extends StatefulWidget {
  const PhaseProbeScreen({super.key});

  @override
  State<PhaseProbeScreen> createState() => _PhaseProbeScreenState();
}

class _PhaseProbeScreenState extends State<PhaseProbeScreen>
    with WidgetsBindingObserver {
  /// Longer than any keyboard animation plus the scope's own 500 ms wait.
  static const Duration stuckAfter = Duration(seconds: 2);

  final Stopwatch _clock = Stopwatch()..start();
  final List<String> _log = [];
  KeyboardController? _keyboard;
  Timer? _stuckTimer;
  bool _stuck = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (_keyboard != null) return;
    _keyboard = KeyboardScope.of(context)..phase.addListener(_handlePhase);
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) =>
      _record('app ${state.name}');

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _stuckTimer?.cancel();
    _keyboard?.phase.removeListener(_handlePhase);
    super.dispose();
  }

  void _handlePhase() {
    final phase = _keyboard!.phase.value;
    _stuckTimer?.cancel();
    _stuck = false;
    _record('phase ${phase.name}');
    if (phase == KeyboardPhase.opening || phase == KeyboardPhase.closing) {
      _stuckTimer = Timer(stuckAfter, () {
        _stuck = true;
        _record('STUCK in ${phase.name}');
      });
    }
  }

  void _record(String event) {
    final keyboard = _keyboard;
    final line =
        '${_clock.elapsedMilliseconds} ms  $event  '
        'height=${keyboard?.height.value.toStringAsFixed(0)} '
        'target=${keyboard?.targetHeight.value.toStringAsFixed(0)}';
    debugPrint('PROBE $line');
    if (mounted) setState(() => _log.insert(0, line));
  }

  @override
  Widget build(BuildContext context) {
    final keyboard = _keyboard!;
    return Scaffold(
      backgroundColor: _stuck ? Colors.red.shade200 : null,
      body: SafeArea(
        child: Padding(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const TextField(
                decoration: InputDecoration(hintText: 'Tap to open'),
              ),
              const SizedBox(height: 12),
              ListenableBuilder(
                listenable: Listenable.merge([
                  keyboard.phase,
                  keyboard.height,
                  keyboard.targetHeight,
                ]),
                builder: (context, _) => Text(
                  '${_stuck ? 'STUCK: ' : ''}${keyboard.phase.value.name}\n'
                  'height ${keyboard.height.value.toStringAsFixed(0)}, '
                  'target ${keyboard.targetHeight.value.toStringAsFixed(0)}',
                  style: Theme.of(context).textTheme.headlineSmall,
                ),
              ),
              Wrap(
                spacing: 8,
                children: [
                  FilledButton(
                    onPressed: () =>
                        FocusManager.instance.primaryFocus?.unfocus(),
                    child: const Text('Hide'),
                  ),
                  OutlinedButton(
                    onPressed: () => setState(_log.clear),
                    child: const Text('Clear log'),
                  ),
                ],
              ),
              Expanded(
                child: ListView(
                  children: [for (final line in _log) Text(line)],
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}
