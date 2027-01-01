import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_miuix/miuix.dart';

void main() => runApp(const AnyApk());

class AnyApk extends StatelessWidget {
  const AnyApk({super.key});

  @override
  Widget build(BuildContext context) => MaterialApp(
    title: 'AnyAPK',
    debugShowCheckedModeBanner: false,
    darkTheme: ThemeData.dark(),
    home: const _Home(),
    builder: (context, child) => MiuixSystemTheme(
      textStyles: defaultTextStyles().copy(
        title1: const TextStyle(fontFamily: 'Roboto', fontSize: 32),
      ),
      child: AnnotatedRegion<SystemUiOverlayStyle>(
        value: MediaQuery.platformBrightnessOf(context) == Brightness.dark
            ? SystemUiOverlayStyle.light
            : SystemUiOverlayStyle.dark,
        child: DefaultTextStyle(
          style: const TextStyle(fontFamily: 'Roboto'),
          child: child!,
        ),
      ),
    ),
  );
}

class _Home extends StatefulWidget {
  const _Home();

  @override
  State<_Home> createState() => _HomeState();
}

class _HomeState extends State<_Home> {
  static const _channel = MethodChannel('local.anyapk/apk');
  late final _appInfo = _channel.invokeMapMethod<String, dynamic>('appInfo');
  final _messages = MiuixSnackbarHostState();
  Map<String, dynamic>? _apk;
  String? _replacement;
  bool _incoming = false;
  String? _updateUrl;
  bool _autoCheckUpdates = true;
  bool _settings = false;
  bool _busy = true;
  bool _active = false;
  bool _stopping = false;
  bool _vending = false;
  bool _showNotice = false;
  bool _stateReady = false;

  @override
  void initState() {
    super.initState();
    _channel.setMethodCallHandler(_onNativeCall);
    _load();
  }

  @override
  void dispose() {
    _channel.setMethodCallHandler(null);
    _setApk(null);
    _messages.dispose();
    super.dispose();
  }

  void _setApk(Map<String, dynamic>? apk) {
    final icon = _apk?['icon'];
    if (icon is Uint8List) MemoryImage(icon).evict();
    _apk = apk;
  }

  Future<dynamic> _onNativeCall(MethodCall call) async {
    if (call.method == 'state' && call.arguments is Map) {
      final state = Map<String, dynamic>.from(call.arguments as Map);
      if (!mounted) return null;
      setState(() => _applyState(state));
      _openIncoming();
    }
    return null;
  }

  Future<void> _load() async {
    try {
      final apk = await _channel.invokeMapMethod<String, dynamic>('selected');
      final state = await _channel.invokeMapMethod<String, dynamic>('state');
      if (!mounted) return;
      setState(() {
        _setApk(apk);
        if (state != null) _applyState(state, initial: true);
      });
      if (_autoCheckUpdates) _checkUpdate();
    } on PlatformException catch (error) {
      if (mounted) _messages.showSnackbar(error.message ?? '操作失败，请重试');
    } finally {
      if (mounted) {
        setState(() {
          _busy = false;
          _stateReady = true;
        });
        _openIncoming();
      }
    }
  }

  Future<void> _checkUpdate() async {
    try {
      final url = await _channel.invokeMethod<String>('checkUpdate');
      if (mounted && _autoCheckUpdates && url != null) {
        setState(() => _updateUrl = url);
      }
    } on PlatformException {
      return;
    }
  }

  Future<void> _setAutoCheckUpdates(bool enabled) async {
    setState(() {
      _autoCheckUpdates = enabled;
      if (!enabled) _updateUrl = null;
    });
    try {
      await _channel.invokeMethod<void>('setAutoCheckUpdates', enabled);
    } on PlatformException {
      if (!mounted) return;
      setState(() => _autoCheckUpdates = !enabled);
      _messages.showSnackbar('保存设置失败，请重试');
    }
  }

  void _applyState(Map<String, dynamic> state, {bool initial = false}) {
    final wasActive = _active;
    _incoming = state['incoming'] == true;
    if (initial) _autoCheckUpdates = state['autoCheckUpdates'] != false;
    if (state['selected'] == false) _setApk(null);
    _active = state['active'] == true;
    _stopping = state['stopping'] == true;
    _vending = state['vending'] == true;
    if (!initial && _stateReady && _active && !wasActive && !_vending) {
      _showNotice = true;
    }
    if (!_active || _vending) {
      _showNotice = false;
    }
  }

  void _openIncoming() {
    if (!_incoming || _busy || _stopping || _replacement != null) return;
    _incoming = false;
    _settings = false;
    _showNotice = false;
    Navigator.of(context).popUntil((route) => route.isFirst);
    _run('openPackage');
  }

  Future<void> _run(String method, [bool? accept]) async {
    if (_busy) return;
    setState(() {
      _busy = true;
      if (method == 'replace') _replacement = null;
    });
    try {
      final apk = await _channel.invokeMapMethod<String, dynamic>(
        method,
        accept,
      );
      if (mounted && apk != null) {
        _replacement = apk['confirm'];
        if (_replacement == null) _setApk(apk);
      }
    } on PlatformException catch (error) {
      if (mounted) _messages.showSnackbar(error.message ?? '操作失败，请重试');
    } finally {
      if (mounted) {
        setState(() => _busy = false);
        _openIncoming();
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = MiuixTheme.of(context);
    final size = MediaQuery.sizeOf(context);
    final compact = size.height < 560;
    final sideActions = !_settings && compact && size.width > size.height;
    final apk = _apk;
    final title = _settings ? '设置' : 'AnyAPK';
    final status = _settings
        ? ''
        : _stopping
        ? '正在关闭接管'
        : _active
        ? '正在接管出境易'
        : '未接管出境易';
    final page = Align(
      alignment: _settings ? Alignment.topCenter : Alignment.center,
      child: SingleChildScrollView(
        key: ValueKey(_settings),
        padding: const EdgeInsets.all(20),
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 480),
          child: _settings
              ? _settingsCard()
              : _busy
              ? MiuixInfiniteProgressIndicator(color: theme.colors.primary)
              : apk == null
              ? _empty(theme, compact)
              : _details(theme, apk, compact),
        ),
      ),
    );
    return PopScope(
      canPop: !_settings,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop && _settings) setState(() => _settings = false);
      },
      child: MiuixScaffold(
        topBar: MediaQuery.withNoTextScaling(
          child: compact
              ? MiuixSmallTopAppBar(title: title, subtitle: status)
              : MiuixTopAppBar(title: title, subtitle: status),
        ),
        snackbarHost: MiuixSnackbarHost(state: _messages),
        content: (padding) => Stack(
          children: [
            Padding(
              padding: padding,
              child: sideActions
                  ? Row(
                      children: [
                        Expanded(child: page),
                        Expanded(
                          child: SingleChildScrollView(child: _actions()),
                        ),
                      ],
                    )
                  : page,
            ),
            MiuixOverlayDialog(
              show: !_settings && _showNotice && _replacement == null,
              title: '接管已开启',
              summary: '需要手动打开出境易安装',
              onDismissRequest: () => setState(() => _showNotice = false),
              content: Align(
                alignment: Alignment.centerRight,
                child: MiuixTextButton(
                  '知道了',
                  onPressed: () => setState(() => _showNotice = false),
                ),
              ),
            ),
            MiuixOverlayDialog(
              show: _replacement != null,
              title: '更换安装包？',
              summary: '将切换到 ${_replacement ?? ''}。当前接管会关闭，需手动重新开启。',
              onDismissRequest: () => _run('replace', false),
              content: Row(
                spacing: 12,
                children: [
                  Expanded(
                    child: MiuixTextButton(
                      '取消',
                      onPressed: () => _run('replace', false),
                    ),
                  ),
                  Expanded(
                    child: MiuixTextButton(
                      '确认更换',
                      colors: MiuixButtonDefaults.buttonColorsPrimary(context),
                      onPressed: () => _run('replace', true),
                    ),
                  ),
                ],
              ),
            ),
            MiuixOverlayDialog(
              show: _updateUrl != null && !_showNotice && _replacement == null,
              title: '发现更新',
              summary: '有新版本可用，是否前往更新？',
              onDismissRequest: () => setState(() => _updateUrl = null),
              content: Row(
                spacing: 12,
                children: [
                  Expanded(
                    child: MiuixTextButton(
                      '稍后',
                      onPressed: () => setState(() => _updateUrl = null),
                    ),
                  ),
                  Expanded(
                    child: MiuixTextButton(
                      '去更新',
                      colors: MiuixButtonDefaults.buttonColorsPrimary(context),
                      onPressed: () {
                        _channel.invokeMethod<void>('openUpdate', _updateUrl);
                        setState(() => _updateUrl = null);
                      },
                    ),
                  ),
                ],
              ),
            ),
          ],
        ),
        bottomBar: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            if (!_settings && !sideActions) _actions(),
            MiuixNavigationBar(
              children: [
                MiuixNavigationBarItem(
                  label: '主页',
                  icon: Icon(
                    _settings ? Icons.home_outlined : Icons.home_rounded,
                  ),
                  selected: !_settings,
                  onPressed: () => setState(() => _settings = false),
                ),
                MiuixNavigationBarItem(
                  label: '设置',
                  icon: Icon(
                    _settings
                        ? Icons.settings_rounded
                        : Icons.settings_outlined,
                  ),
                  selected: _settings,
                  onPressed: () => setState(() => _settings = true),
                ),
              ],
            ),
          ],
        ),
      ),
    );
  }

  Widget _actions() {
    final apk = _apk;
    final enabled = !_busy && !_stopping;
    final installEnabled = _active && enabled && apk != null;
    return SafeArea(
      top: false,
      bottom: false,
      minimum: const EdgeInsets.symmetric(horizontal: 24, vertical: 12),
      child: Center(
        heightFactor: 1,
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 480),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            spacing: 8,
            children: [
              Row(
                spacing: 12,
                children: [
                  Expanded(
                    child: MiuixTextButton(
                      apk == null ? '选择安装包' : '重新选择',
                      minHeight: 52,
                      enabled: enabled,
                      onPressed: () => _run('pick'),
                    ),
                  ),
                  Expanded(
                    child: MiuixTextButton(
                      _stopping
                          ? '正在关闭接管'
                          : _active
                          ? '关闭接管'
                          : '接管',
                      minHeight: 52,
                      enabled: enabled,
                      onPressed: () => _run('toggle'),
                    ),
                  ),
                ],
              ),
              if (_vending)
                SizedBox(
                  width: double.infinity,
                  child: MiuixTextButton(
                    '开始安装',
                    minHeight: 52,
                    enabled: installEnabled,
                    colors: MiuixButtonDefaults.buttonColorsPrimary(context),
                    onPressed: () => _run('install'),
                  ),
                ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _settingsCard() => MiuixCard(
    child: Column(
      children: [
        MiuixSwitchPreference(
          title: '自动检查更新',
          startAction: const Icon(Icons.update_rounded),
          value: _autoCheckUpdates,
          enabled: _stateReady,
          onChanged: _setAutoCheckUpdates,
        ),
        const Padding(
          padding: EdgeInsets.only(left: 56, right: 20),
          child: MiuixHorizontalDivider(),
        ),
        MiuixArrowPreference(
          title: '开源许可',
          startAction: const Icon(Icons.description_outlined),
          onClick: _showLicenses,
        ),
        const Padding(
          padding: EdgeInsets.only(left: 56, right: 20),
          child: MiuixHorizontalDivider(),
        ),
        MiuixArrowPreference(
          title: '关于',
          startAction: const Icon(Icons.info_outline_rounded),
          onClick: _showAbout,
        ),
      ],
    ),
  );

  void _openPage(String title, Widget child) {
    Navigator.of(context).push(
      MaterialPageRoute<void>(
        builder: (context) => MiuixScaffold(
          topBar: MiuixSmallTopAppBar(
            title: title,
            navigationIcon: const BackButton(),
          ),
          content: (padding) => Padding(
            padding: padding + const EdgeInsets.all(20),
            child: Align(
              alignment: Alignment.topCenter,
              child: ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: 560),
                child: child,
              ),
            ),
          ),
        ),
      ),
    );
  }

  Future<void> _showAbout() async {
    final info = await _appInfo;
    if (!mounted || info == null) return;
    final time = DateTime.fromMillisecondsSinceEpoch(info['buildTime']);
    _openPage(
      '关于',
      SingleChildScrollView(
        child: Column(
          children: [
            const SizedBox(height: 24),
            _icon(info, size: 96),
            const SizedBox(height: 16),
            const MiuixText(
              'AnyAPK',
              fontSize: 26,
              fontWeight: FontWeight.w600,
            ),
            const SizedBox(height: 32),
            MiuixCard(
              child: Column(
                children: [
                  MiuixBasicComponent(title: '版本', summary: info['version']),
                  MiuixBasicComponent(
                    title: '编译时间',
                    summary: time.toString().split('.').first,
                  ),
                  MiuixArrowPreference(
                    title: '仓库地址',
                    summary: info['repository'],
                    onClick: () =>
                        _channel.invokeMethod<void>('openRepository'),
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }

  Future<Map<String, List<LicenseEntry>>> _loadLicenses() async {
    final hev = await _channel.invokeMethod<String>('hevLicense');
    final licenses = <String, List<LicenseEntry>>{
      'hev-socks5-tunnel': [
        LicenseEntryWithLineBreaks(['hev-socks5-tunnel'], hev!),
      ],
    };
    await for (final entry in LicenseRegistry.licenses) {
      for (final package in entry.packages) {
        (licenses[package] ??= []).add(entry);
      }
    }
    return licenses;
  }

  void _showLicenses() {
    const direct = {'flutter_miuix': 'Apache-2.0', 'hev-socks5-tunnel': 'MIT'};
    _openPage(
      '开源许可',
      FutureBuilder(
        future: _loadLicenses(),
        builder: (context, snapshot) {
          if (snapshot.hasError) {
            return const Center(child: MiuixText('许可加载失败'));
          }
          final licenses = snapshot.data;
          if (licenses == null) {
            return const Center(child: MiuixInfiniteProgressIndicator());
          }
          final others =
              licenses.keys.where((name) => !direct.containsKey(name)).toList()
                ..sort();
          final names = [...direct.keys.where(licenses.containsKey), ...others];
          return MiuixCard(
            child: ListView.builder(
              padding: EdgeInsets.zero,
              itemCount: names.length,
              itemBuilder: (context, index) {
                final name = names[index];
                final entries = licenses[name]!;
                return MiuixArrowPreference(
                  title: name,
                  summary: direct[name] ?? '${entries.length} 项许可',
                  onClick: () => _showLicenseText(name, entries),
                );
              },
            ),
          );
        },
      ),
    );
  }

  void _showLicenseText(String name, List<LicenseEntry> entries) {
    _openPage(
      name,
      ListView.separated(
        padding: EdgeInsets.zero,
        itemCount: entries.length,
        separatorBuilder: (_, _) => const Padding(
          padding: EdgeInsets.symmetric(vertical: 20),
          child: MiuixHorizontalDivider(),
        ),
        itemBuilder: (context, index) => MiuixText(
          entries[index].paragraphs.map((p) => p.text).join('\n\n'),
          fontSize: 15,
          height: 1.5,
        ),
      ),
    );
  }

  Widget _empty(MiuixThemeData theme, bool compact) => Column(
    mainAxisSize: MainAxisSize.min,
    children: [
      if (!compact) ...[const _ApkFolder(), const SizedBox(height: 28)],
      MiuixText('安装本地应用', style: theme.textStyles.title2),
      const SizedBox(height: 8),
      MiuixText(
        '支持 APK、XAPK 和 APKS，兼容 .apk.1\n选择安装包，接管出境易后开始安装',
        style: theme.textStyles.body2,
        color: theme.colors.onSurfaceVariantSummary,
        textAlign: TextAlign.center,
      ),
      if (!compact) const SizedBox(height: 56),
    ],
  );

  Widget _details(
    MiuixThemeData theme,
    Map<String, dynamic> apk,
    bool compact,
  ) {
    final secondary = theme.colors.onSurfaceVariantSummary;
    final format = apk['format'] ?? 'APK';
    final count = apk['apkCount'] ?? 1;
    final fields = <String, String>{
      '安装包格式': count > 1 ? '$format（$count 个 APK）' : format,
      '版本名称': apk['versionName'] == '' ? '未提供' : apk['versionName'],
      '版本号': '${apk['versionCode']}',
      '文件大小': _size(apk['size']),
    };
    return Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        if (!compact) ...[_icon(apk), const SizedBox(height: 16)],
        MiuixText(
          apk['label'],
          style: theme.textStyles.title2,
          textAlign: TextAlign.center,
        ),
        const SizedBox(height: 6),
        MiuixText(
          apk['packageName'],
          style: theme.textStyles.body2,
          color: secondary,
          textAlign: TextAlign.center,
        ),
        const SizedBox(height: 28),
        MiuixCard(
          insideMargin: const EdgeInsets.symmetric(horizontal: 20, vertical: 6),
          child: Column(
            children: [
              for (final field in fields.entries)
                Padding(
                  padding: const EdgeInsets.symmetric(vertical: 14),
                  child: Row(
                    spacing: 12,
                    children: [
                      MiuixText(field.key, style: theme.textStyles.body1),
                      Expanded(
                        child: MiuixText(
                          field.value,
                          style: theme.textStyles.body1,
                          color: secondary,
                          textAlign: TextAlign.end,
                        ),
                      ),
                    ],
                  ),
                ),
            ],
          ),
        ),
        const SizedBox(height: 16),
        MiuixText(
          _vending ? '接管出境易后，点击开始安装打开商店详情页' : '未检测到出境易，接管后需手动打开出境易安装',
          style: theme.textStyles.footnote1,
          color: secondary,
        ),
      ],
    );
  }

  Widget _icon(Map<String, dynamic> apk, {double size = 88}) {
    final icon = apk['icon'];
    if (icon is List<int>) {
      return Image.memory(
        icon is Uint8List ? icon : Uint8List.fromList(icon),
        width: size,
        height: size,
      );
    }
    return SizedBox.square(
      dimension: size,
      child: const FittedBox(child: _ApkFolder()),
    );
  }

  String _size(int bytes) {
    if (bytes < 1024) return '$bytes B';
    if (bytes < 1024 * 1024) return '${(bytes / 1024).toStringAsFixed(1)} KB';
    return '${(bytes / (1024 * 1024)).toStringAsFixed(1)} MB';
  }
}

class _ApkFolder extends StatelessWidget {
  const _ApkFolder();

  @override
  Widget build(BuildContext context) => ExcludeSemantics(
    child: SizedBox(
      width: 144,
      height: 132,
      child: Stack(
        alignment: Alignment.bottomCenter,
        children: [
          Positioned(
            left: 4,
            top: 26,
            child: MiuixSurface(
              color: const Color(0xff286de9),
              cornerRadius: 14,
              child: const SizedBox(width: 68, height: 48),
            ),
          ),
          const MiuixSurface(
            color: Color(0xff286de9),
            cornerRadius: 20,
            child: SizedBox(width: 136, height: 94),
          ),
          Positioned(
            bottom: 20,
            child: Transform.rotate(
              angle: 0.12,
              child: Container(
                alignment: Alignment.topCenter,
                width: 90,
                height: 102,
                padding: const EdgeInsets.only(top: 14),
                decoration: const ShapeDecoration(
                  shape: MiuixSquircleBorder(cornerRadius: 16),
                  color: Colors.white,
                  shadows: [
                    BoxShadow(color: Color(0x242964ab), blurRadius: 14),
                  ],
                ),
                child: const Text(
                  'APK',
                  style: TextStyle(
                    color: Color(0xff377cea),
                    fontSize: 20,
                    fontWeight: FontWeight.w800,
                  ),
                ),
              ),
            ),
          ),
          Container(
            height: 76,
            decoration: const ShapeDecoration(
              shape: MiuixSquircleBorder(cornerRadius: 20),
              gradient: LinearGradient(
                begin: Alignment.topCenter,
                end: Alignment.bottomCenter,
                colors: [Color(0xff85caff), Color(0xff3482ff)],
              ),
              shadows: [
                BoxShadow(
                  color: Color(0x303482ff),
                  blurRadius: 24,
                  offset: Offset(0, 10),
                ),
              ],
            ),
            child: Center(
              child: MiuixIcon(
                vector: MiuixIcons.extended.byName('download'),
                size: 36,
                tint: Colors.white,
              ),
            ),
          ),
        ],
      ),
    ),
  );
}
