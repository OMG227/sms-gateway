import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

const gw = MethodChannel('gw');
void main() => runApp(MaterialApp(
    debugShowCheckedModeBanner: false,
    theme: ThemeData(
        colorSchemeSeed: const Color(0xFF00796B),
        inputDecorationTheme:
            const InputDecorationTheme(border: OutlineInputBorder())),
    home: const Home()));

class Home extends StatefulWidget {
  const Home({super.key});
  @override
  State<Home> createState() => _HomeState();
}

class _HomeState extends State<Home> {
  final to = TextEditingController(), text = TextEditingController();
  final bot = TextEditingController(), chat = TextEditingController(), admin = TextEditingController();
  List sims = [], inbox = [];
  String token = '';
  int sim = 1, tab = 0;
  bool running = false;
  Timer? timer;

  @override
  void initState() {
    super.initState();
    load();
    timer = Timer.periodic(const Duration(seconds: 5), (_) => load());
  }

  @override
  void dispose() {
    timer?.cancel();
    super.dispose();
  }

  Future<T?> read<T>(String m) async {
    try {
      return await gw.invokeMethod<T>(m);
    } on PlatformException {
      return null;
    }
  }

  Future<void> load() async {
    final i = await read<Map>('info');
    final s = await read<List>('sims');
    final m = await read<List>('inbox');
    if (!mounted) return;
    setState(() {
      if (i != null) {
        token = i['token'];
        sim = i['sim'];
        running = i['running'];
      }
      sims = s ?? [];
      inbox = m ?? [];
    });
  }

  void say(String s) => ScaffoldMessenger.of(context)
      .showSnackBar(SnackBar(content: Text(s)));

  Future<bool> call(String m, [Object? a]) async {
    var ok = true;
    try {
      final r = await gw.invokeMethod(m, a);
      if (r is String && mounted) say(r);
    } on PlatformException catch (e) {
      ok = false;
      if (mounted) say(e.message ?? 'Gagal');
    }
    await load();
    return ok;
  }

  void copy(String s) {
    Clipboard.setData(ClipboardData(text: s));
    say('Disalin');
  }

  Widget simPicker() => sims.isEmpty
      ? const Text('SIM belum terbaca. Pasang SIM dan beri izin aplikasi.')
      : Wrap(spacing: 8, children: [
          for (final s in sims)
            ChoiceChip(
                label: Text('SIM ${s['slot']} ${s['name']}'),
                selected: sim == s['slot'],
                onSelected: (_) => call('setSim', s['slot']))
        ]);

  List<Widget> home() => [
        Card(
            color: running ? Colors.green.shade100 : Colors.grey.shade200,
            child: SwitchListTile(
                title: Text(running ? 'Server aktif' : 'Server mati'),
                subtitle: const Text('Geser untuk menyalakan atau mematikan'),
                value: running,
                onChanged: (v) => call(v ? 'start' : 'stop'))),
        const SizedBox(height: 16),
        const Text('Kirim pakai SIM'),
        simPicker(),
        const SizedBox(height: 16),
        FilledButton.icon(
            icon: const Icon(Icons.copy),
            label: Text('Salin token: $token'),
            onPressed: () => copy(token)),
        const SizedBox(height: 8),
        OutlinedButton.icon(
            icon: const Icon(Icons.refresh),
            label: const Text('Ganti token'),
            onPressed: () => call('newToken')),
        const SizedBox(height: 8),
        OutlinedButton.icon(
            icon: const Icon(Icons.link),
            label: const Text('Salin alamat web'),
            onPressed: () =>
                copy('http://127.0.0.1:8080')),
        const SizedBox(height: 24),
        const Text('Bot Telegram'),
        const SizedBox(height: 8),
        TextField(controller: bot, obscureText: true, decoration: const InputDecoration(labelText: 'Token bot')),
        const SizedBox(height: 8),
        TextField(controller: chat, decoration: const InputDecoration(labelText: 'Chat ID')),
        const SizedBox(height: 8),
        TextField(
            controller: admin,
            decoration: const InputDecoration(
                labelText: 'ID admin (pisah koma, kosong = semua boleh kirim)')),
        const SizedBox(height: 8),
        Row(children: [
          Expanded(
              child: FilledButton(
                  onPressed: () => call('setBot',
                      {'token': bot.text, 'chat': chat.text, 'admin': admin.text}),
                  child: const Text('Simpan bot'))),
          const SizedBox(width: 8),
          Expanded(
              child: OutlinedButton(
                  onPressed: () async {
                    final r = await gw.invokeMethod<String>(
                        'testBot', {'token': bot.text, 'chat': chat.text});
                    if (r != null) say(r);
                  },
                  child: const Text('Tes bot'))),
        ]),
      ];

  List<Widget> compose() => [
        simPicker(),
        const SizedBox(height: 12),
        TextField(
            controller: to,
            keyboardType: TextInputType.phone,
            decoration: const InputDecoration(
                labelText: 'Nomor tujuan', hintText: '08xxxxxxxxxx')),
        const SizedBox(height: 12),
        TextField(
            controller: text,
            minLines: 3,
            maxLines: 6,
            decoration: const InputDecoration(labelText: 'Isi pesan')),
        const SizedBox(height: 12),
        FilledButton.icon(
            icon: const Icon(Icons.send),
            label: const Text('Kirim SMS'),
            onPressed: () async {
              if (await call('send', {'to': to.text, 'text': text.text})) {
                text.clear();
              }
            }),
      ];

  String when(String ms) {
    final d = DateTime.fromMillisecondsSinceEpoch(int.tryParse(ms) ?? 0);
    String p(int n) => '$n'.padLeft(2, '0');
    return '${p(d.day)}/${p(d.month)} ${p(d.hour)}:${p(d.minute)}';
  }

  List<Widget> messages() => [
        if (inbox.isEmpty)
          const Text('Belum ada SMS, atau izin SMS belum diberikan.'),
        for (final m in inbox)
          Card(
              child: ListTile(
                  title: Text('${m['from']}'),
                  subtitle: Text(
                      '${m['text']}\n${when(m['time'])}${m['sim'] == 0 ? '' : ', SIM ${m['sim']}'}'),
                  onTap: () => setState(() {
                        to.text = m['from'];
                        tab = 1;
                      }))),
      ];

  @override
  Widget build(BuildContext context) => Scaffold(
        appBar: AppBar(title: const Text('SMS Gateway')),
        body: ListView(
            key: ValueKey(tab),
            padding: const EdgeInsets.all(12),
            children: [home, compose, messages][tab]()),
        bottomNavigationBar: NavigationBar(
            selectedIndex: tab,
            onDestinationSelected: (i) => setState(() => tab = i),
            destinations: const [
              NavigationDestination(icon: Icon(Icons.home), label: 'Beranda'),
              NavigationDestination(icon: Icon(Icons.send), label: 'Kirim'),
              NavigationDestination(icon: Icon(Icons.inbox), label: 'Masuk'),
            ]),
      );
}
