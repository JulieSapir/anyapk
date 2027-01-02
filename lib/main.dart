import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_miuix/miuix.dart';
import 'package:get/get.dart';
import 'package:sentry_flutter/sentry_flutter.dart';

const _channel = MethodChannel('local.anyapk/apk');
const _sentryDsn = String.fromEnvironment('SENTRY_DSN');
final _sentryEnabled = true.obs;

Future<void> main() async {
  if (_sentryDsn.isEmpty) {
    WidgetsFlutterBinding.ensureInitialized();
  } else {
    SentryWidgetsFlutterBinding.ensureInitialized();
  }
  try {
    _sentryEnabled.value =
        await _channel.invokeMethod<bool>('sentryEnabled') == true;
  } on PlatformException {
    _sentryEnabled.value = false;
  }
  if (_sentryEnabled.value) await _initSentry();
  runApp(const AnyApk());
}

Future<void> _initSentry() async {
  if (_sentryDsn.isEmpty) return;
  await SentryFlutter.init((options) {
    const mappingUuid = String.fromEnvironment('SENTRY_PROGUARD_UUID');
    if (mappingUuid.isNotEmpty) options.proguardUuid = mappingUuid;
    options
      ..dsn = _sentryDsn
      ..environment = kReleaseMode ? 'production' : 'development'
      ..tracesSampleRate = kReleaseMode ? 0.1 : 1.0
      ..sendDefaultPii = false
      ..replay.sessionSampleRate = 0
      ..replay.onErrorSampleRate = 0
      ..attachScreenshot = false
      ..attachViewHierarchy = false
      ..enableAutoSessionTracking = false
      ..enableAutoNativeBreadcrumbs = false
      ..enablePrintBreadcrumbs = false
      ..recordHttpBreadcrumbs = false
      ..reportPackages = false
      ..maxCacheItems = 3
      ..tracePropagationTargets.clear();
  });
}

class AnyApk extends StatelessWidget {
  const AnyApk({super.key});

  @override
  Widget build(BuildContext context) => _sentryDsn.isEmpty
      ? _app(false)
      : Obx(() => _app(_sentryEnabled.value && Sentry.isEnabled));

  Widget _app(bool observeNavigation) => GetMaterialApp(
    title: 'AnyAPK',
    debugShowCheckedModeBanner: false,
    navigatorObservers: [
      if (observeNavigation)
        SentryNavigatorObserver(
          routeNameExtractor: (settings) {
            final name = settings?.name;
            return name == null
                ? null
                : RouteSettings(name: Uri.decodeFull(name));
          },
        ),
    ],
    darkTheme: ThemeData.dark(),
    initialBinding: BindingsBuilder.put(_HomeController.new),
    onDispose: Get.delete<_HomeController>,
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

class _HomeController extends GetxController {
  late final appInfo = _channel.invokeMapMethod<String, dynamic>('appInfo');
  final messages = MiuixSnackbarHostState();
  final selected = Rxn<Map<String, dynamic>>();
  final replacement = RxnString();
  final updateUrl = RxnString();
  final autoCheckUpdates = true.obs;
  final changingSentry = false.obs;
  final settings = false.obs;
  final busy = true.obs;
  final active = false.obs;
  final stopping = false.obs;
  final vending = false.obs;
  final showNotice = false.obs;
  final stateReady = false.obs;
  bool _incoming = false;

  @override
  void onInit() {
    super.onInit();
    _channel.setMethodCallHandler(_onNativeCall);
    _load();
  }

  @override
  void onClose() {
    _channel.setMethodCallHandler(null);
    _setApk(null);
    messages.dispose();
    super.onClose();
  }

  void _setApk(Map<String, dynamic>? apk) {
    final icon = selected.value?['icon'];
    if (icon is Uint8List) MemoryImage(icon).evict();
    selected.value = apk;
  }

  Future<dynamic> _onNativeCall(MethodCall call) async {
    if (!isClosed && call.method == 'state' && call.arguments is Map) {
      _applyState(Map<String, dynamic>.from(call.arguments as Map));
      _openIncoming();
    }
    return null;
  }

  Future<void> _load() async {
    try {
      final apk = await _channel.invokeMapMethod<String, dynamic>('selected');
      final state = await _channel.invokeMapMethod<String, dynamic>('state');
      if (isClosed) return;
      _setApk(apk);
      if (state != null) _applyState(state, initial: true);
      if (autoCheckUpdates.value) _checkUpdate();
    } on PlatformException catch (error) {
      Sentry.logger.warn('Failed to load app state');
      if (!isClosed) messages.showSnackbar(error.message ?? '操作失败，请重试');
    } finally {
      if (!isClosed) {
        busy.value = false;
        stateReady.value = true;
        _openIncoming();
      }
    }
  }

  Future<void> _checkUpdate() async {
    try {
      final url = await _channel.invokeMethod<String>('checkUpdate');
      if (!isClosed && autoCheckUpdates.value && url != null) {
        updateUrl.value = url;
      }
    } on PlatformException {
      return;
    }
  }

  Future<void> setAutoCheckUpdates(bool enabled) async {
    autoCheckUpdates.value = enabled;
    if (!enabled) updateUrl.value = null;
    try {
      await _channel.invokeMethod<void>('setAutoCheckUpdates', enabled);
    } on PlatformException {
      Sentry.logger.warn('Failed to save the update preference');
      if (isClosed) return;
      autoCheckUpdates.value = !enabled;
      messages.showSnackbar('保存设置失败，请重试');
    }
  }

  Future<void> setSentryEnabled(bool enabled) async {
    if (changingSentry.value || enabled == _sentryEnabled.value) return;
    changingSentry.value = true;
    try {
      await _channel.invokeMethod<void>('setSentryEnabled', enabled);
      if (enabled) {
        await _initSentry();
      } else {
        await Sentry.close();
      }
      _sentryEnabled.value = enabled;
    } on PlatformException {
      if (!isClosed) messages.showSnackbar('保存设置失败，请重试');
    } finally {
      changingSentry.value = false;
    }
  }

  void openUpdate() {
    _channel.invokeMethod<void>('openUpdate', updateUrl.value);
    updateUrl.value = null;
  }

  void openRepository() => _channel.invokeMethod<void>('openRepository');

  void _applyState(Map<String, dynamic> state, {bool initial = false}) {
    final wasActive = active.value;
    _incoming = state['incoming'] == true;
    if (initial) autoCheckUpdates.value = state['autoCheckUpdates'] != false;
    if (state['selected'] == false) _setApk(null);
    active.value = state['active'] == true;
    stopping.value = state['stopping'] == true;
    vending.value = state['vending'] == true;
    if (!initial &&
        stateReady.value &&
        active.value &&
        !wasActive &&
        !vending.value) {
      showNotice.value = true;
    }
    if (!active.value || vending.value) showNotice.value = false;
  }

  void _openIncoming() {
    if (!_incoming ||
        busy.value ||
        stopping.value ||
        replacement.value != null) {
      return;
    }
    _incoming = false;
    settings.value = false;
    showNotice.value = false;
    Get.until((route) => route.isFirst);
    run('openPackage');
  }

  Future<void> run(String method, [bool? accept]) async {
    if (busy.value) return;
    busy.value = true;
    if (method == 'replace') replacement.value = null;
    try {
      final apk = await _channel.invokeMapMethod<String, dynamic>(
        method,
        accept,
      );
      if (!isClosed && apk != null) {
        replacement.value = apk['confirm'];
        if (replacement.value == null) _setApk(apk);
      }
    } on PlatformException catch (error) {
      if (error.code == 'read') Sentry.logger.warn('Package import failed');
      if (!isClosed) messages.showSnackbar(error.message ?? '操作失败，请重试');
    } finally {
      if (!isClosed) {
        busy.value = false;
        _openIncoming();
      }
    }
  }

  Future<Map<String, List<LicenseEntry>>> loadLicenses() async {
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
}

class _Home extends GetView<_HomeController> {
  const _Home();

  @override
  Widget build(BuildContext context) {
    final c = controller;
    final home = _page(context, settings: false);
    final preferences = _page(context, settings: true);
    final messages = MiuixSnackbarHost(state: c.messages);
    final tabs = Obx(() {
      final settings = c.settings.value;
      return PopScope(
        canPop: !settings,
        onPopInvokedWithResult: (didPop, _) {
          if (!didPop && settings) c.settings.value = false;
        },
        child: Column(
          children: [
            Expanded(
              child: Stack(
                fit: StackFit.expand,
                children: [
                  Offstage(
                    offstage: settings,
                    child: TickerMode(enabled: !settings, child: home),
                  ),
                  Offstage(
                    offstage: !settings,
                    child: TickerMode(enabled: settings, child: preferences),
                  ),
                  messages,
                ],
              ),
            ),
            MiuixNavigationBar(
              children: [
                MiuixNavigationBarItem(
                  label: '主页',
                  icon: Icon(
                    settings ? Icons.home_outlined : Icons.home_rounded,
                  ),
                  selected: !settings,
                  onPressed: () => c.settings.value = false,
                ),
                MiuixNavigationBarItem(
                  label: '设置',
                  icon: Icon(
                    settings ? Icons.settings_rounded : Icons.settings_outlined,
                  ),
                  selected: settings,
                  onPressed: () => c.settings.value = true,
                ),
              ],
            ),
          ],
        ),
      );
    });
    return MiuixSurface(
      child: MiuixPopupScope(
        child: Stack(
          children: [
            ..._dialogs(context),
            MiuixPopupHost(child: tabs),
          ],
        ),
      ),
    );
  }

  Widget _page(BuildContext context, {required bool settings}) {
    final c = controller;
    final size = MediaQuery.sizeOf(context);
    final compact = size.height < 560;
    final sideActions = !settings && compact && size.width > size.height;
    final theme = MiuixTheme.of(context);
    final body = Align(
      alignment: settings ? Alignment.topCenter : Alignment.center,
      child: SingleChildScrollView(
        primary: false,
        padding: const EdgeInsets.all(20),
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 480),
          child: settings
              ? _settingsCard()
              : Obx(() {
                  if (c.busy.value) {
                    return MiuixInfiniteProgressIndicator(
                      color: theme.colors.primary,
                    );
                  }
                  final apk = c.selected.value;
                  return apk == null
                      ? _empty(theme, compact)
                      : _details(theme, apk, compact);
                }),
        ),
      ),
    );
    final actions = Obx(() => _actions(context));
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        MediaQuery.withNoTextScaling(
          child: settings
              ? _header(theme, compact, '设置')
              : Obx(() {
                  final status = c.stopping.value
                      ? '正在关闭接管'
                      : c.active.value
                      ? '正在接管出境易'
                      : '未接管出境易';
                  return _header(theme, compact, 'AnyAPK', status);
                }),
        ),
        Expanded(
          child: SafeArea(
            top: false,
            bottom: false,
            child: sideActions
                ? Row(
                    children: [
                      Expanded(child: body),
                      Expanded(
                        child: SingleChildScrollView(
                          primary: false,
                          child: actions,
                        ),
                      ),
                    ],
                  )
                : body,
          ),
        ),
        if (!settings && !sideActions) actions,
      ],
    );
  }

  Widget _header(
    MiuixThemeData theme,
    bool compact,
    String title, [
    String status = '',
  ]) {
    if (compact) return MiuixSmallTopAppBar(title: title, subtitle: status);
    return SafeArea(
      bottom: false,
      child: Padding(
        padding: EdgeInsets.fromLTRB(
          MiuixTopAppBarDefaults.titlePadding,
          MiuixTopAppBarDefaults.collapsedHeight,
          MiuixTopAppBarDefaults.titlePadding,
          status.isEmpty
              ? MiuixTopAppBarDefaults.largeTitleBottomPadding
              : MiuixTopAppBarDefaults.subtitleBottomPadding,
        ),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            MiuixText(
              title,
              style: theme.textStyles.title1,
              fontWeight: FontWeight.normal,
            ),
            if (status.isNotEmpty)
              MiuixText(
                status,
                style: theme.textStyles.body2,
                color: theme.colors.onSurfaceVariantSummary,
              ),
          ],
        ),
      ),
    );
  }

  List<Widget> _dialogs(BuildContext context) {
    final c = controller;
    return [
      Obx(
        () => MiuixOverlayDialog(
          show:
              c.showNotice.value &&
              !c.settings.value &&
              c.replacement.value == null,
          title: '接管已开启',
          summary: '需要手动打开出境易安装',
          onDismissRequest: () => c.showNotice.value = false,
          content: Align(
            alignment: Alignment.centerRight,
            child: MiuixTextButton(
              '知道了',
              onPressed: () => c.showNotice.value = false,
            ),
          ),
        ),
      ),
      Obx(
        () => MiuixOverlayDialog(
          show: c.replacement.value != null,
          title: '更换安装包？',
          summary: '将切换到 ${c.replacement.value ?? ''}。当前接管会关闭，需手动重新开启。',
          onDismissRequest: () => c.run('replace', false),
          content: Row(
            spacing: 12,
            children: [
              Expanded(
                child: MiuixTextButton(
                  '取消',
                  onPressed: () => c.run('replace', false),
                ),
              ),
              Expanded(
                child: MiuixTextButton(
                  '确认更换',
                  colors: MiuixButtonDefaults.buttonColorsPrimary(context),
                  onPressed: () => c.run('replace', true),
                ),
              ),
            ],
          ),
        ),
      ),
      Obx(
        () => MiuixOverlayDialog(
          show:
              c.updateUrl.value != null &&
              !c.showNotice.value &&
              c.replacement.value == null,
          title: '发现更新',
          summary: '有新版本可用，是否前往更新？',
          onDismissRequest: () => c.updateUrl.value = null,
          content: Row(
            spacing: 12,
            children: [
              Expanded(
                child: MiuixTextButton(
                  '稍后',
                  onPressed: () => c.updateUrl.value = null,
                ),
              ),
              Expanded(
                child: MiuixTextButton(
                  '去更新',
                  colors: MiuixButtonDefaults.buttonColorsPrimary(context),
                  onPressed: c.openUpdate,
                ),
              ),
            ],
          ),
        ),
      ),
    ];
  }

  Widget _actions(BuildContext context) {
    final c = controller;
    final apk = c.selected.value;
    final enabled = !c.busy.value && !c.stopping.value;
    final installEnabled = c.active.value && enabled && apk != null;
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
                      onPressed: () => c.run('pick'),
                    ),
                  ),
                  Expanded(
                    child: MiuixTextButton(
                      c.stopping.value
                          ? '正在关闭接管'
                          : c.active.value
                          ? '关闭接管'
                          : '接管',
                      minHeight: 52,
                      enabled: enabled,
                      onPressed: () => c.run('toggle'),
                    ),
                  ),
                ],
              ),
              if (c.vending.value)
                SizedBox(
                  width: double.infinity,
                  child: MiuixTextButton(
                    '开始安装',
                    minHeight: 52,
                    enabled: installEnabled,
                    colors: MiuixButtonDefaults.buttonColorsPrimary(context),
                    onPressed: () => c.run('install'),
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
        Obx(
          () => MiuixSwitchPreference(
            key: ValueKey(controller.stateReady.value),
            title: '自动检查更新',
            startAction: const Icon(Icons.update_rounded),
            value: controller.autoCheckUpdates.value,
            enabled: controller.stateReady.value,
            onChanged: controller.setAutoCheckUpdates,
          ),
        ),
        const Padding(
          padding: EdgeInsets.only(left: 56, right: 20),
          child: MiuixHorizontalDivider(),
        ),
        Obx(
          () => MiuixSwitchPreference(
            title: 'Sentry',
            summary: '上报错误数据',
            startAction: const Icon(Icons.bug_report_outlined),
            value: _sentryEnabled.value,
            enabled: !controller.changingSentry.value,
            onChanged: controller.setSentryEnabled,
          ),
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
    Get.to<void>(
      () => MiuixSurface(
        child: Column(
          children: [
            MiuixSmallTopAppBar(
              title: title,
              navigationIcon: const BackButton(),
            ),
            Expanded(
              child: SafeArea(
                top: false,
                child: Padding(
                  padding: const EdgeInsets.all(20),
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
          ],
        ),
      ),
      routeName: '/$title',
    );
  }

  Future<void> _showAbout() async {
    final c = controller;
    final info = await c.appInfo;
    if (c.isClosed || !c.settings.value || info == null) return;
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
                    onClick: c.openRepository,
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }

  void _showLicenses() {
    const direct = {
      'flutter_miuix': 'Apache-2.0',
      'get': 'MIT',
      'sentry_flutter': 'MIT',
      'hev-socks5-tunnel': 'MIT',
    };
    _openPage(
      '开源许可',
      FutureBuilder(
        future: controller.loadLicenses(),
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
          controller.vending.value
              ? '接管出境易后，点击开始安装打开商店详情页'
              : '未检测到出境易，接管后需手动打开出境易安装',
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
