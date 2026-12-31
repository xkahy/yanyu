// 依宇远程 · Android 控制端
// 视觉稿：ui_mockup_mobile（6 屏浅色紫蓝设计）
// 功能：登录/注册（Go API）、WebRTC 远程画面、局域网/P2P/TURN、画质切换、
//       缩放查看、锁屏降级进入（自动 RDP）、音频播放、文本与快捷按键、自动保存配置。
import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math';
import 'dart:ui' show PlatformDispatcher;

import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';
import 'package:flutter/foundation.dart' show Factory;
import 'package:flutter/rendering.dart' show PlatformViewHitTestBehavior;
import 'package:flutter/services.dart';
import 'package:flutter_webrtc/flutter_webrtc.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'agreement.dart';
import 'app_state.dart';
import 'app_theme.dart';
import 'file_share.dart';
import 'file_share_page.dart';
import 'session_region.dart';
import 'session_status_bar.dart';
import 'game_controls.dart';
import 'window_picker.dart';
import 'updater.dart';

void main() {
  runZonedGuarded(() {
    WidgetsFlutterBinding.ensureInitialized();
    // 1.5.2：未捕获异常同时写 Logcat YanYuRemote（原生 log channel）+ error.log 文件（+原有 _diag 上报），便于定位回归
    FlutterError.onError = (FlutterErrorDetails d) {
      _diag('flutter_error: ${d.exceptionAsString()}', '');
      FlutterError.presentError(d);
      try {
        Updater.nativeLog('[err] flutter_error: ${d.exceptionAsString()}');
        unawaited(Updater.appendErrorLog('flutter_error: ${d.exceptionAsString()}\n${d.stack ?? ''}'));
      } catch (_) {}
    };
    PlatformDispatcher.instance.onError = (Object e, StackTrace st) {
      try {
        _diag('platform_error: $e', '');
        Updater.nativeLog('[err] platform_error: $e');
        unawaited(Updater.appendErrorLog('platform_error: $e\n$st'));
      } catch (_) {}
      return true;
    };
    runApp(const YYRemoteApp());
  }, (e, st) {
    _diag('zone_error: $e | $st', '');
    try {
      Updater.nativeLog('[err] zone_error: $e');
      unawaited(Updater.appendErrorLog('zone_error: $e\n$st'));
    } catch (_) {}
  });
}

// 旧信令/诊断站点的回退地址（正常取自 AppState.signalBase，与 API 同源）。
const String _kFallbackSignalBase = 'https://remote.example.com';
const String _kTurnHost = '203.0.113.10';
const String _kTurnUser = 'CHANGE_ME_TURN_USER';
const String _kTurnPass = 'CHANGE_ME_TURN_PASS';

final HttpClient _diagHttp = HttpClient();
String _diagBase = _kFallbackSignalBase;

void _diag(String msg, [String id = '']) {
  try {
    final body = jsonEncode({'src': 'android', 'id': id, 'msg': msg});
    _diagHttp.postUrl(Uri.parse('$_diagBase/signal/diag')).then((req) {
      req.headers.contentType = ContentType.json;
      req.write(body);
      return req.close();
    }).then((resp) {
      resp.drain<void>();
    }).catchError((_) {});
  } catch (_) {}
}

// ---------------------------------------------------------------------------
// 应用根
// ---------------------------------------------------------------------------
class YYRemoteApp extends StatefulWidget {
  const YYRemoteApp({super.key});

  @override
  State<YYRemoteApp> createState() => _YYRemoteAppState();
}

class _YYRemoteAppState extends State<YYRemoteApp> {
  final AppState _app = AppState();
  final GlobalKey<ScaffoldMessengerState> _messengerKey = GlobalKey<ScaffoldMessengerState>();
  bool _updateHintShown = false;
  bool _startupUpdateChecked = false;

  @override
  void initState() {
    super.initState();
    _diagBase = _app.signalBase;
    _app.addListener(_onAppChanged);
    _app.init().then((_) async {
      if (!mounted) return;
      // 启动时立即检查更新（不节流；强制更新不受「自动检查更新」开关影响）。
      // 启动页最多等待 2 秒：超时先进入正常界面；检查结果晚到且为强制更新时仍由根部阻塞页接管。
      await _app.silentCheckUpdate().timeout(const Duration(seconds: 2), onTimeout: () => null);
      if (mounted) setState(() => _startupUpdateChecked = true);
    });
  }

  /// 静默/手动检查到新版本：非强制时用非阻塞的 SnackBar 提示一次（并有设置页角标）；
  /// 强制更新由根部 MandatoryUpdateGate 阻塞页接管，不走此提示。
  void _onAppChanged() {
    final up = _app.pendingUpdate;
    if (up != null && !up.mandatory && !_updateHintShown) {
      _updateHintShown = true;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        final m = _messengerKey.currentState;
        if (m == null) return;
        m.showSnackBar(SnackBar(
          content: Text('发现新版本 v${up.version}，可在「设置 → 检查更新」中升级'),
          duration: const Duration(seconds: 6),
          action: SnackBarAction(label: '知道了', textColor: const Color(0xFFB9B3FF), onPressed: () {}),
        ));
      });
    } else if (up == null) {
      _updateHintShown = false;
    }
  }

  @override
  void dispose() {
    _app.removeListener(_onAppChanged);
    _app.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: '依宇远程',
      debugShowCheckedModeBanner: false,
      scaffoldMessengerKey: _messengerKey,
      theme: buildYYTheme(),
      home: AnimatedBuilder(
        animation: _app,
        builder: (context, _) {
          _diagBase = _app.signalBase;
          if (!_app.initialized || !_startupUpdateChecked) return const _SplashPage();
          // 强制更新：阻塞页在协议页 / 登录页 / 主界面之前，未更新不能进入正常使用界面（不可取消、无「稍后」）。
          final pending = _app.pendingUpdate;
          if (pending != null && pending.hasUpdate && pending.mandatory) {
            return MandatoryUpdateGate(key: const ValueKey('yy-mandatory-update'), info: pending);
          }
          // 首次启动 / 协议版本升级：在登录页与主界面之前必须先勾选同意用户协议。
          if (!_app.agreementAccepted) return AgreementGatePage(key: const ValueKey('yy-agreement'), app: _app);
          if (!_app.canUseApp) return LoginPage(key: const ValueKey('yy-login'), app: _app);
          return HomeShell(key: const ValueKey('yy-shell'), app: _app);
        },
      ),
    );
  }
}

class _SplashPage extends StatelessWidget {
  const _SplashPage();

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      body: YYBackdrop(
        child: Center(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              const YYLogo(size: 64),
              const SizedBox(height: 12),
              const YYWordmark(brushSize: 44, hero: true),
              const SizedBox(height: 18),
              const SizedBox(
                width: 18,
                height: 18,
                child: CircularProgressIndicator(strokeWidth: 2, color: YYColors.primary),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

// ---------------------------------------------------------------------------
// 用户协议（首次启动 / 协议版本升级必须先勾选同意；设置/关于/注册页可随时查看同一份全文）
// ---------------------------------------------------------------------------
class AgreementGatePage extends StatefulWidget {
  const AgreementGatePage({super.key, required this.app});

  final AppState app;

  @override
  State<AgreementGatePage> createState() => _AgreementGatePageState();
}

class _AgreementGatePageState extends State<AgreementGatePage> {
  bool _agreed = false; // 默认未勾选
  bool _busy = false;

  Future<void> _accept() async {
    if (!_agreed || _busy) return;
    setState(() => _busy = true);
    await widget.app.acceptAgreement();
    if (mounted) setState(() => _busy = false);
  }

  Future<void> _decline() async {
    // 不同意：退出 App（Android 上 SystemNavigator.pop 关闭根 Activity）。
    try {
      await SystemNavigator.pop();
    } catch (_) {}
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      backgroundColor: YYColors.bg1,
      body: YYBackdrop(
        child: SafeArea(
          child: Padding(
            padding: const EdgeInsets.fromLTRB(18, 12, 18, 8),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                const Row(children: [YYBrandLockup(logoSize: 30, brushSize: 25)]),
                const SizedBox(height: 10),
                const Text(
                  '用户协议',
                  style: TextStyle(fontSize: 22, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.3, letterSpacing: 0.2),
                ),
                const SizedBox(height: 2),
                Text(
                  '依宇远程用户协议 · 版本 $kAgreementVersion · 生效日期 $kAgreementDate',
                  style: _brushStyle(size: 13.5, color: YYColors.muted, height: 1.4),
                ),
                const SizedBox(height: 10),
                const Expanded(
                  child: YYCard(padding: EdgeInsets.zero, child: _AgreementTextView()),
                ),
                const SizedBox(height: 10),
                GestureDetector(
                  behavior: HitTestBehavior.opaque,
                  onTap: () => setState(() => _agreed = !_agreed),
                  child: Row(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Padding(
                        padding: const EdgeInsets.only(top: 1),
                        child: YYCheckbox(value: _agreed, onChanged: (v) => setState(() => _agreed = v)),
                      ),
                      const SizedBox(width: 7),
                      Expanded(
                        // 含品牌名「依宇远程」的整句使用同一书法体。
                        child: Text(
                          '我已阅读并同意$kAgreementName',
                          style: _brushStyle(size: 14, color: const Color(0xFF3B4355), height: 1.35),
                        ),
                      ),
                    ],
                  ),
                ),
                const SizedBox(height: 10),
                YYPrimaryButton(
                  label: '同意并继续',
                  onTap: _agreed ? _accept : null,
                  loading: _busy,
                  height: 46,
                  radius: 13,
                ),
                SizedBox(
                  height: 38,
                  child: TextButton(
                    onPressed: _decline,
                    child: const Text('不同意并退出', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: YYColors.muted)),
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

/// 协议全文正文（可滚动、可选中复制）。与 AGREEMENT.md 逐字一致。
class _AgreementTextView extends StatefulWidget {
  const _AgreementTextView();

  @override
  State<_AgreementTextView> createState() => _AgreementTextViewState();
}

class _AgreementTextViewState extends State<_AgreementTextView> {
  final ScrollController _controller = ScrollController();

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Scrollbar(
      controller: _controller,
      child: SingleChildScrollView(
        controller: _controller,
        padding: const EdgeInsets.fromLTRB(16, 14, 16, 16),
        child: SelectableText(
          kAgreementText,
          style: const TextStyle(fontSize: 12.5, height: 1.75, color: Color(0xFF2A3143)),
        ),
      ),
    );
  }
}

/// 随时查看用户协议的整页视图（设置/关于/注册页链接共用同一份文本）。
class AgreementViewPage extends StatelessWidget {
  const AgreementViewPage({super.key, this.title = '用户协议'});

  final String title;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      backgroundColor: YYColors.bg1,
      body: YYBackdrop(
        child: SafeArea(
          child: Padding(
            padding: const EdgeInsets.fromLTRB(18, 10, 18, 12),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Row(
                  children: [
                    GestureDetector(
                      behavior: HitTestBehavior.opaque,
                      onTap: () => Navigator.of(context).maybePop(),
                      child: Container(
                        width: 36,
                        height: 36,
                        decoration: BoxDecoration(
                          color: Colors.white.withValues(alpha: 0.78),
                          shape: BoxShape.circle,
                          border: Border.all(color: Colors.white.withValues(alpha: 0.95)),
                          boxShadow: YYColors.softShadow,
                        ),
                        child: const Icon(Icons.chevron_left_rounded, size: 22, color: YYColors.inkSoft),
                      ),
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(title, style: const TextStyle(fontSize: 17, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.3)),
                          Text(
                            '依宇远程用户协议 · 版本 $kAgreementVersion · 生效日期 $kAgreementDate',
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: _brushStyle(size: 12, color: YYColors.muted, height: 1.4),
                          ),
                        ],
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 10),
                const Expanded(
                  child: YYCard(padding: EdgeInsets.zero, child: _AgreementTextView()),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

// ---------------------------------------------------------------------------
// 通用小组件 / 小工具
// ---------------------------------------------------------------------------
int _qualityInt(dynamic v) => v is num ? v.toInt() : int.tryParse('${v ?? ''}') ?? 0;

Widget _yyLabel(String text, {String? hint, double fontSize = 11.5, Color? color}) {
  return Padding(
    padding: const EdgeInsets.only(bottom: 6),
    child: Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          text,
          style: TextStyle(fontSize: fontSize, fontWeight: FontWeight.w600, color: color ?? YYColors.fieldLabel, height: 1.5),
        ),
        if (hint != null)
          Expanded(
            child: Text(
              hint,
              textAlign: TextAlign.right,
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: const TextStyle(fontSize: 10.5, color: Color(0xFFA0A8BA), height: 1.5),
            ),
          ),
      ],
    ),
  );
}

/// 品牌相关句子（含「依宇」）整句使用书法体，见 lead 要求。
TextStyle _brushStyle({double size = 21, Color color = YYColors.ink, double height = 1.15}) {
  return TextStyle(fontFamily: 'YYBrush', fontSize: size, fontWeight: FontWeight.w400, color: color, height: height);
}

class _ErrorBox extends StatelessWidget {
  const _ErrorBox(this.message);

  final String message;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
      decoration: BoxDecoration(
        color: YYColors.coralSoft,
        borderRadius: BorderRadius.circular(10),
        border: Border.all(color: YYColors.coral.withValues(alpha: 0.28)),
      ),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          const Padding(
            padding: EdgeInsets.only(top: 1),
            child: Icon(Icons.error_outline_rounded, size: 14, color: Color(0xFFE07A6C)),
          ),
          const SizedBox(width: 6),
          Expanded(
            child: Text(message, style: const TextStyle(fontSize: 11.5, color: Color(0xFFC25B4F), height: 1.45)),
          ),
        ],
      ),
    );
  }
}

class _RoleBadge extends StatelessWidget {
  const _RoleBadge(this.text);

  final String text;

  @override
  Widget build(BuildContext context) {
    return Container(
      height: 24,
      padding: const EdgeInsets.symmetric(horizontal: 11),
      decoration: BoxDecoration(
        color: Colors.white.withValues(alpha: 0.62),
        borderRadius: BorderRadius.circular(999),
        border: Border.all(color: YYColors.primary.withValues(alpha: 0.13)),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Container(
            width: 5,
            height: 5,
            decoration: const BoxDecoration(shape: BoxShape.circle, gradient: YYColors.gradient),
          ),
          const SizedBox(width: 6),
          Text(text, style: const TextStyle(fontSize: 10, fontWeight: FontWeight.w700, letterSpacing: 1, color: Color(0xFF6A64D9), height: 1)),
        ],
      ),
    );
  }
}

class _Chevron extends StatelessWidget {
  const _Chevron({this.size = 18});

  final double size;

  @override
  Widget build(BuildContext context) {
    return Icon(Icons.chevron_right_rounded, size: size, color: const Color(0xFFB9C0CF));
  }
}

Future<void> _showInfoDialog(BuildContext context, {required Widget title, required String body, String action = '知道了'}) {
  return showDialog<void>(
    context: context,
    builder: (ctx) => AlertDialog(
      title: title,
      content: Text(body),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(ctx).pop(),
          child: Text(action),
        ),
      ],
    ),
  );
}

// ---------------------------------------------------------------------------
// 登录页
// ---------------------------------------------------------------------------
class LoginPage extends StatefulWidget {
  const LoginPage({super.key, required this.app});

  final AppState app;

  @override
  State<LoginPage> createState() => _LoginPageState();
}

class _LoginPageState extends State<LoginPage> {
  late final TextEditingController _account;
  final TextEditingController _password = TextEditingController();
  bool _obscure = true;
  bool _remember = true;
  bool _busy = false;
  String? _error;

  @override
  void initState() {
    super.initState();
    _remember = widget.app.rememberAccount;
    _account = TextEditingController(text: widget.app.savedAccount);
  }

  @override
  void dispose() {
    _account.dispose();
    _password.dispose();
    super.dispose();
  }

  Future<void> _submit() async {
    if (_busy) return;
    final account = _account.text.trim();
    final pass = _password.text;
    if (account.isEmpty) {
      setState(() => _error = '请输入账号');
      return;
    }
    if (pass.isEmpty) {
      setState(() => _error = '请输入密码');
      return;
    }
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      await widget.app.login(account, pass);
      // 登录成功后由根部的 AuthGate 自动切到主界面。
    } on ApiException catch (e) {
      if (mounted) setState(() => _error = e.message);
    } catch (e) {
      if (mounted) setState(() => _error = '登录失败：$e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _openRegister() async {
    await Navigator.of(context).push(
      MaterialPageRoute<void>(builder: (_) => RegisterPage(app: widget.app)),
    );
  }

  void _toggleRemember(bool v) {
    setState(() => _remember = v);
    widget.app.setRememberAccount(v);
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      backgroundColor: YYColors.bg1,
      body: YYBackdrop(
        child: SafeArea(
          child: LayoutBuilder(
            builder: (context, constraints) {
              const vPad = 42.0;
              final minH = (constraints.maxHeight - vPad).clamp(0.0, double.infinity);
              return SingleChildScrollView(
                padding: const EdgeInsets.fromLTRB(22, 26, 22, 16),
                child: ConstrainedBox(
                  constraints: BoxConstraints(minHeight: minH),
                  child: Column(
                    mainAxisAlignment: MainAxisAlignment.spaceBetween,
                    children: [
                      Column(
                        children: [
                          _buildBrand(),
                          const SizedBox(height: 18),
                          _buildCard(),
                          const SizedBox(height: 10),
                          TextButton(
                            onPressed: widget.app.skipLogin,
                            child: const Text(
                              '跳过登录，直接连接设备',
                              style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w600, color: YYColors.muted),
                            ),
                          ),
                        ],
                      ),
                      Padding(
                        padding: const EdgeInsets.only(top: 14),
                        child: Text(
                          'Android 控制端 · 版本 $kAppVersion',
                          style: const TextStyle(fontSize: 9.5, color: Color(0xFFA5ADC0), height: 1.4),
                        ),
                      ),
                    ],
                  ),
                ),
              );
            },
          ),
        ),
      ),
    );
  }

  Widget _buildBrand() {
    return Column(
      children: [
        SizedBox(
          width: 66,
          height: 66,
          child: Stack(
            clipBehavior: Clip.none,
            children: [
              const YYLogo(size: 66),
              Positioned(
                right: -3,
                top: -3,
                child: Container(
                  width: 13,
                  height: 13,
                  decoration: BoxDecoration(
                    shape: BoxShape.circle,
                    color: YYColors.coral,
                    border: Border.all(color: const Color(0xFFF3F4FC), width: 2.5),
                    boxShadow: [BoxShadow(color: YYColors.coral.withValues(alpha: 0.30), blurRadius: 10, offset: const Offset(0, 4))],
                  ),
                ),
              ),
            ],
          ),
        ),
        const SizedBox(height: 13),
        const YYWordmark(brushSize: 46, hero: true),
        const SizedBox(height: 7),
        const Text(
          '轻松连接每一台设备',
          style: TextStyle(fontSize: 12.5, color: Color(0xFF7C869B), letterSpacing: 0.9, height: 1.6),
        ),
        const SizedBox(height: 11),
        const _RoleBadge('手机控制端'),
      ],
    );
  }

  Widget _buildCard() {
    return YYCard(
      padding: const EdgeInsets.fromLTRB(22, 22, 22, 19),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          const YYeyebrow('欢迎回来'),
          const SizedBox(height: 6),
          Text('登录依宇远程', style: _brushStyle(size: 25, height: 1.2)),
          const SizedBox(height: 4),
          const Text(
            '连接你的 Windows 电脑，随时随地远程控制。',
            style: TextStyle(fontSize: 11.5, color: YYColors.muted, height: 1.65),
          ),
          const SizedBox(height: 13),
          _yyLabel('账号'),
          YYInputField(
            controller: _account,
            hint: '请输入账号',
            icon: Icons.person_outline_rounded,
            keyboardType: TextInputType.text,
            textInputAction: TextInputAction.next,
            onSubmitted: (_) => _submit(),
          ),
          const SizedBox(height: 13),
          _yyLabel('密码', hint: '注意大小写'),
          YYInputField(
            controller: _password,
            hint: '请输入密码',
            icon: Icons.lock_outline_rounded,
            obscure: _obscure,
            textInputAction: TextInputAction.done,
            onSubmitted: (_) => _submit(),
            suffix: YYObscureToggle(obscure: _obscure, onTap: () => setState(() => _obscure = !_obscure)),
          ),
          const SizedBox(height: 13),
          Row(
            children: [
              GestureDetector(
                behavior: HitTestBehavior.opaque,
                onTap: () => _toggleRemember(!_remember),
                child: Row(
                  children: [
                    YYCheckbox(value: _remember, onChanged: _toggleRemember),
                    const SizedBox(width: 6),
                    const Text('记住账号', style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w500, color: Color(0xFF5F687B))),
                  ],
                ),
              ),
              const Spacer(),
              TextButton(
                onPressed: () => _showInfoDialog(
                  context,
                  title: const Text('忘记密码'),
                  body: '请联系管理员在项目管理后台（/admin/）重置账号密码，或在已登录的设备上修改密码。',
                ),
                child: const Text('忘记密码？', style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w700, color: YYColors.link)),
              ),
            ],
          ),
          if (_error != null) ...[
            const SizedBox(height: 4),
            _ErrorBox(_error!),
            const SizedBox(height: 10),
          ] else
            const SizedBox(height: 4),
          YYPrimaryButton(
            label: '登录',
            loading: _busy,
            onTap: _submit,
            height: 49,
            icon: const Icon(Icons.arrow_forward_rounded, size: 17, color: Colors.white),
          ),
          const SizedBox(height: 14),
          Center(
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                const Text('还没有账号？', style: TextStyle(fontSize: 12, color: YYColors.muted)),
                const SizedBox(width: 3),
                GestureDetector(
                  behavior: HitTestBehavior.opaque,
                  onTap: _openRegister,
                  child: const Padding(
                    padding: EdgeInsets.symmetric(vertical: 4),
                    child: Text('立即注册', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: YYColors.link)),
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

// ---------------------------------------------------------------------------
// 注册页
// ---------------------------------------------------------------------------
class RegisterPage extends StatefulWidget {
  const RegisterPage({super.key, required this.app});

  final AppState app;

  @override
  State<RegisterPage> createState() => _RegisterPageState();
}

class _RegisterPageState extends State<RegisterPage> {
  final TextEditingController _username = TextEditingController();
  final TextEditingController _email = TextEditingController();
  final TextEditingController _password = TextEditingController();
  final TextEditingController _confirm = TextEditingController();
  bool _obscure1 = true;
  bool _obscure2 = true;
  bool _agree = true;
  bool _confirmTouched = false;
  bool _busy = false;
  String? _error;

  @override
  void dispose() {
    _username.dispose();
    _email.dispose();
    _password.dispose();
    _confirm.dispose();
    super.dispose();
  }

  int _strength(String p) {
    if (p.isEmpty) return 0;
    var s = 0;
    final hasLetter = RegExp(r'[A-Za-z]').hasMatch(p);
    final hasDigit = RegExp(r'[0-9]').hasMatch(p);
    final hasSpecial = RegExp(r'[^A-Za-z0-9]').hasMatch(p);
    if (p.length >= 8) s++;
    if (p.length >= 8 && hasLetter && hasDigit) s++;
    if (p.length >= 10 && hasLetter && hasDigit && hasSpecial) s++;
    return s.clamp(0, 3);
  }

  String _strengthLabel(int s) {
    switch (s) {
      case 1:
        return '弱';
      case 2:
        return '中';
      case 3:
        return '强';
      default:
        return '—';
    }
  }

  bool get _confirmMismatch => _confirm.text.isNotEmpty && _confirm.text != _password.text;

  void _onPasswordChanged(String _) {
    setState(() {});
  }

  void _onConfirmChanged(String _) {
    setState(() => _confirmTouched = true);
  }

  Future<void> _submit() async {
    if (_busy) return;
    final username = _username.text.trim().toLowerCase();
    final mail = _email.text.trim();
    final pass = _password.text;
    final confirm = _confirm.text;
    String? err;
    if (!RegExp(r'^[a-z0-9_]{3,20}$').hasMatch(username)) {
      err = '用户名需为 3-20 位小写字母、数字或下划线';
    } else if (!RegExp(r'^[^@\s]+@[^@\s]+\.[^@\s]+$').hasMatch(mail)) {
      err = '请输入正确的邮箱地址';
    } else if (pass.length < 8 || pass.length > 64) {
      err = '密码长度需为 8-64 位';
    } else if (!RegExp(r'[A-Za-z]').hasMatch(pass) || !RegExp(r'[0-9]').hasMatch(pass)) {
      err = '密码需同时包含字母和数字';
    } else if (confirm != pass) {
      err = '两次输入的密码不一致';
    } else if (!_agree) {
      err = '请先阅读并同意《用户协议》和《隐私政策》';
    }
    if (err != null) {
      setState(() {
        _error = err;
        _confirmTouched = true;
      });
      return;
    }
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      await widget.app.register(username, mail, pass);
      if (!mounted) return;
      Navigator.of(context).popUntil((r) => r.isFirst);
    } on ApiException catch (e) {
      if (mounted) setState(() => _error = e.message);
    } catch (e) {
      if (mounted) setState(() => _error = '注册失败：$e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  void _showLegal(String title) {
    // 注册页的《用户协议》《隐私政策》链接都打开同一份完整用户协议全文。
    Navigator.of(context).push(
      MaterialPageRoute<void>(builder: (_) => AgreementViewPage(title: title)),
    );
  }

  @override
  Widget build(BuildContext context) {
    final strength = _strength(_password.text);
    final mismatch = _confirmMismatch;
    return Scaffold(
      backgroundColor: YYColors.bg1,
      body: YYBackdrop(
        child: SafeArea(
          child: SingleChildScrollView(
            padding: const EdgeInsets.fromLTRB(22, 16, 22, 14),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                _buildTopBar(),
                const SizedBox(height: 18),
                _buildCard(strength, mismatch),
                const SizedBox(height: 14),
                const _RegisterFootnote(),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _buildTopBar() {
    return Row(
      children: [
        GestureDetector(
          behavior: HitTestBehavior.opaque,
          onTap: () => Navigator.of(context).maybePop(),
          child: Container(
            width: 36,
            height: 36,
            decoration: BoxDecoration(
              color: Colors.white.withValues(alpha: 0.78),
              shape: BoxShape.circle,
              border: Border.all(color: Colors.white.withValues(alpha: 0.95)),
              boxShadow: YYColors.softShadow,
            ),
            child: const Icon(Icons.chevron_left_rounded, size: 22, color: YYColors.inkSoft),
          ),
        ),
        const SizedBox(width: 10),
        const YYBrandLockup(logoSize: 30, brushSize: 25),
        const Spacer(),
        Container(
          height: 26,
          padding: const EdgeInsets.symmetric(horizontal: 10),
          decoration: BoxDecoration(
            color: Colors.white.withValues(alpha: 0.62),
            borderRadius: BorderRadius.circular(999),
            border: Border.all(color: YYColors.primary.withValues(alpha: 0.13)),
          ),
          child: const Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(Icons.account_tree_outlined, size: 13, color: Color(0xFF6A64D9)),
              SizedBox(width: 5),
              Text('创建账号', style: TextStyle(fontSize: 10, fontWeight: FontWeight.w700, letterSpacing: 0.8, color: Color(0xFF6A64D9), height: 1)),
            ],
          ),
        ),
      ],
    );
  }

  Widget _buildCard(int strength, bool mismatch) {
    return YYCard(
      padding: const EdgeInsets.fromLTRB(20, 20, 20, 18),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text('加入依宇远程', style: _brushStyle(size: 14, color: YYColors.primary, height: 1.3)),
          const SizedBox(height: 6),
          Text('注册依宇远程', style: _brushStyle(size: 25, height: 1.2)),
          const SizedBox(height: 4),
          const Text(
            '一个账号，连接并管理你的所有 Windows 电脑。',
            style: TextStyle(fontSize: 11.5, color: YYColors.muted, height: 1.65),
          ),
          const SizedBox(height: 13),
          _yyLabel('用户名', hint: '3-20 位小写字母/数字/下划线'),
          YYInputField(
            controller: _username,
            hint: '请输入用户名',
            icon: Icons.person_outline_rounded,
            height: 44,
            radius: 12,
            textInputAction: TextInputAction.next,
          ),
          const SizedBox(height: 12),
          _yyLabel('邮箱（用于找回密码）'),
          YYInputField(
            controller: _email,
            hint: '请输入邮箱',
            icon: Icons.mail_outline_rounded,
            height: 44,
            radius: 12,
            keyboardType: TextInputType.emailAddress,
            textInputAction: TextInputAction.next,
          ),
          const SizedBox(height: 12),
          _yyLabel('密码', hint: '至少 8 位，含字母与数字'),
          YYInputField(
            controller: _password,
            hint: '请设置登录密码',
            icon: Icons.lock_outline_rounded,
            height: 44,
            radius: 12,
            obscure: _obscure1,
            textInputAction: TextInputAction.next,
            onChanged: _onPasswordChanged,
            suffix: YYObscureToggle(obscure: _obscure1, onTap: () => setState(() => _obscure1 = !_obscure1)),
          ),
          const SizedBox(height: 8),
          _StrengthBars(score: strength, label: _strengthLabel(strength)),
          const SizedBox(height: 12),
          _yyLabel('确认密码'),
          YYInputField(
            controller: _confirm,
            hint: '请再次输入密码',
            icon: Icons.lock_outline_rounded,
            height: 44,
            radius: 12,
            obscure: _obscure2,
            error: mismatch,
            textInputAction: TextInputAction.done,
            onChanged: _onConfirmChanged,
            onSubmitted: (_) => _submit(),
            suffix: YYObscureToggle(obscure: _obscure2, onTap: () => setState(() => _obscure2 = !_obscure2)),
          ),
          if (_confirmTouched && mismatch) ...[
            const SizedBox(height: 6),
            const Row(
              children: [
                Icon(Icons.error_outline_rounded, size: 13, color: Color(0xFFE07A6C)),
                SizedBox(width: 5),
                Text('两次输入的密码不一致', style: TextStyle(fontSize: 10.5, color: Color(0xFFD4665A), height: 1.4)),
              ],
            ),
          ],
          const SizedBox(height: 13),
          Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Padding(
                padding: const EdgeInsets.only(top: 2),
                child: YYCheckbox(value: _agree, onChanged: (v) => setState(() => _agree = v)),
              ),
              const SizedBox(width: 6),
              Expanded(
                child: Wrap(
                  crossAxisAlignment: WrapCrossAlignment.center,
                  children: [
                    const Text('我已阅读并同意', style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w500, color: Color(0xFF5F687B), height: 1.5)),
                    GestureDetector(
                      onTap: () => _showLegal('用户协议'),
                      child: const Text('《用户协议》', style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w700, color: YYColors.link, height: 1.5)),
                    ),
                    const Text('和', style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w500, color: Color(0xFF5F687B), height: 1.5)),
                    GestureDetector(
                      onTap: () => _showLegal('隐私政策'),
                      child: const Text('《隐私政策》', style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w700, color: YYColors.link, height: 1.5)),
                    ),
                  ],
                ),
              ),
            ],
          ),
          if (_error != null) ...[
            const SizedBox(height: 10),
            _ErrorBox(_error!),
          ],
          const SizedBox(height: 15),
          YYPrimaryButton(
            label: '注册并登录',
            loading: _busy,
            onTap: _submit,
            height: 47,
            icon: const Icon(Icons.arrow_forward_rounded, size: 17, color: Colors.white),
          ),
          const SizedBox(height: 14),
          Center(
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                const Text('已有账号？', style: TextStyle(fontSize: 12, color: YYColors.muted)),
                const SizedBox(width: 3),
                GestureDetector(
                  behavior: HitTestBehavior.opaque,
                  onTap: () => Navigator.of(context).maybePop(),
                  child: const Padding(
                    padding: EdgeInsets.symmetric(vertical: 4),
                    child: Text('返回登录', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: YYColors.link)),
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

class _StrengthBars extends StatelessWidget {
  const _StrengthBars({required this.score, required this.label});

  final int score;
  final String label;

  @override
  Widget build(BuildContext context) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            for (var i = 0; i < 3; i++) ...[
              if (i > 0) const SizedBox(width: 5),
              Expanded(
                child: AnimatedContainer(
                  duration: const Duration(milliseconds: 180),
                  height: 4,
                  decoration: BoxDecoration(
                    borderRadius: BorderRadius.circular(999),
                    gradient: (i < score && score > 0) ? YYColors.gradient : null,
                    color: (i < score && score > 0) ? null : const Color(0xFFE7EAF4),
                  ),
                ),
              ),
            ],
          ],
        ),
        const SizedBox(height: 6),
        Row(
          children: [
            const Text('密码强度', style: TextStyle(fontSize: 10, color: Color(0xFF8E97AA), height: 1.4)),
            const Spacer(),
            Text(
              label,
              style: TextStyle(fontSize: 10, fontWeight: FontWeight.w700, color: score == 0 ? YYColors.muted : const Color(0xFF5854DA), height: 1.4),
            ),
          ],
        ),
      ],
    );
  }
}

class _RegisterFootnote extends StatelessWidget {
  const _RegisterFootnote();

  @override
  Widget build(BuildContext context) {
    return Wrap(
      alignment: WrapAlignment.center,
      crossAxisAlignment: WrapCrossAlignment.center,
      spacing: 5,
      children: const [
        Icon(Icons.verified_user_outlined, size: 12, color: Color(0xFF8E97AA)),
        Text('加密传输', style: TextStyle(fontSize: 10, color: Color(0xFF8E97AA), height: 1.5)),
        Text('·', style: TextStyle(fontSize: 10, color: Color(0xFFC3CADB), height: 1.5)),
        Text('账号信息仅用于登录与找回密码', style: TextStyle(fontSize: 10, color: Color(0xFF8E97AA), height: 1.5)),
      ],
    );
  }
}

// ---------------------------------------------------------------------------
// 主壳：远程 / 设备 / 设置 + 底部导航
// ---------------------------------------------------------------------------
class HomeShell extends StatefulWidget {
  const HomeShell({super.key, required this.app});

  final AppState app;

  @override
  State<HomeShell> createState() => _HomeShellState();
}

class _HomeShellState extends State<HomeShell> {
  int _tab = 0;
  final ValueNotifier<bool> _sessionActive = ValueNotifier<bool>(false);
  final ValueNotifier<String?> _peerFill = ValueNotifier<String?>(null);
  // 设备列表「文件」→ 仅文件连接请求（直接连该设备只建 DataChannel + 文件共享，不进远程会话 UI）
  final ValueNotifier<FileConnectRequest?> _fileReq = ValueNotifier<FileConnectRequest?>(null);
  // 设备卡「连接中…」状态 + 取消连接（来自远程页的普通连接流程）
  final ValueNotifier<String?> _connectingDevice = ValueNotifier<String?>(null);
  final ValueNotifier<VoidCallback?> _connectCancel = ValueNotifier<VoidCallback?>(null);
  late final RemoteHomePage _remotePage;
  late final DevicesPage _devicesPage;
  late final ProfilePage _profilePage;

  @override
  void initState() {
    super.initState();
    _remotePage = RemoteHomePage(
      app: widget.app,
      sessionActive: _sessionActive,
      peerFill: _peerFill,
      fileReq: _fileReq,
      connectingDevice: _connectingDevice,
      connectCancel: _connectCancel,
      onSwitchTab: _selectTab,
    );
    _devicesPage = DevicesPage(
      app: widget.app,
      onConnect: _connectToDevice,
      onFile: _fileConnectToDevice,
      busyDevice: _connectingDevice,
      onCancelConnect: () => _connectCancel.value?.call(),
      onAddDevice: () => _selectTab(0),
      onProfile: () => _selectTab(2),
    );
    // 1.5.50：底部 tab 改为 远程 / 设备 / 我的；设置收进「我的」二级页（设置页由 ProfilePage onOpenSettings push）
    _profilePage = ProfilePage(app: widget.app, onOpenSettings: _openSettings);
  }

  /// 1.5.50：「我的」→ 设置二级页（push 全屏路由，覆盖底部导航，带圆形返回按钮）。
  void _openSettings() {
    if (!mounted) return;
    Navigator.of(context).push(MaterialPageRoute<void>(
      builder: (_) => Scaffold(
        backgroundColor: YYColors.bg1,
        body: SafeArea(child: SettingsPage(app: widget.app)),
      ),
    ));
  }

  void _selectTab(int i) {
    if (!mounted) return;
    setState(() => _tab = i);
  }

  void _connectToDevice(String deviceId) {
    _peerFill.value = deviceId;
    _selectTab(0);
  }

  /// 设备列表「文件」：发起仅文件连接（不切到远程画面页；连接成功后由远程页 push 文件页）。
  void _fileConnectToDevice(String deviceId, String code, String deviceName) {
    _fileReq.value = FileConnectRequest(deviceId: deviceId, code: code, deviceName: deviceName);
  }

  @override
  void dispose() {
    _sessionActive.dispose();
    _peerFill.dispose();
    _fileReq.dispose();
    _connectingDevice.dispose();
    _connectCancel.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return ValueListenableBuilder<bool>(
      valueListenable: _sessionActive,
      builder: (context, active, _) {
        // 1.5.2 回归修复：会话/首页用**同一棵稳定 widget 树**（SessionStableFrame），只切换属性（黑底/浅色、SafeArea 内边距、TabBar 隐藏）。
        // 绝不能用 `if (active) return Scaffold(...)` 改变树结构：那会卸载重建 IndexedStack 里的 RemoteHomePage，
        // 旧 State.dispose() → _disposePeer() 关闭 WebRTC peer → 刚连上就断、进不了会话（1.5.1 的严重回归）。
        return Scaffold(
          backgroundColor: active ? Colors.black : YYColors.bg1,
          body: SessionStableFrame(
            active: active,
            child: Column(
              children: [
                Expanded(
                  child: IndexedStack(
                    index: _tab,
                    children: [_remotePage, _devicesPage, _profilePage],
                  ),
                ),
                ValueListenableBuilder<bool>(
                  valueListenable: _sessionActive,
                  builder: (context, active, _) {
                    if (active) return const SizedBox.shrink();
                    return _YYTabBar(index: _tab, onChanged: _selectTab);
                  },
                ),
              ],
            ),
          ),
        );
      },
    );
  }
}

class _YYTabBar extends StatelessWidget {
  const _YYTabBar({required this.index, required this.onChanged});

  final int index;
  final ValueChanged<int> onChanged;

  @override
  Widget build(BuildContext context) {
    final bottom = MediaQuery.of(context).padding.bottom;
    return Padding(
      padding: EdgeInsets.fromLTRB(14, 4, 14, 10 + bottom),
      child: Container(
        height: 64,
        padding: const EdgeInsets.symmetric(horizontal: 6),
        decoration: BoxDecoration(
          color: Colors.white.withValues(alpha: 0.92),
          borderRadius: BorderRadius.circular(24),
          border: Border.all(color: Colors.white.withValues(alpha: 0.96)),
          boxShadow: const [BoxShadow(color: Color(0x1F444E8A), blurRadius: 26, offset: Offset(0, 12))],
        ),
        child: Row(
          children: [
            // 1.5.50：底部导航 3 项 = 远程 / 设备 / 我的（设置收进「我的」二级页）
            _item(0, Icons.desktop_windows_outlined, Icons.desktop_windows_rounded, '远程'),
            _item(1, Icons.grid_view_outlined, Icons.grid_view_rounded, '设备'),
            _item(2, Icons.person_outline_rounded, Icons.person_rounded, '我的'),
          ],
        ),
      ),
    );
  }

  /// 1.5.50：选中项 = 88×44 圆角胶囊（#EEECFF 底 + #E2DEFF 描边，图标/文字品牌紫）；其余 #8A94A6。
  Widget _item(int i, IconData icon, IconData activeIcon, String label) {
    final active = index == i;
    return Expanded(
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: () => onChanged(i),
        child: SizedBox(
          height: 48,
          child: Center(
            child: Container(
              width: 86,
              height: 42,
              decoration: BoxDecoration(
                color: active ? const Color(0xFFEEECFF) : Colors.transparent,
                borderRadius: BorderRadius.circular(21),
                border: Border.all(color: active ? const Color(0xFFE2DEFF) : Colors.transparent),
              ),
              child: Column(
                mainAxisAlignment: MainAxisAlignment.center,
                children: [
                  Icon(active ? activeIcon : icon, size: 20, color: active ? const Color(0xFF5B4BD7) : const Color(0xFF8A94A6)),
                  const SizedBox(height: 2),
                  Text(
                    label,
                    style: TextStyle(
                      fontSize: 10,
                      fontWeight: active ? FontWeight.w700 : FontWeight.w600,
                      color: active ? const Color(0xFF5B4BD7) : const Color(0xFF8A94A6),
                      height: 1.2,
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}

// ---------------------------------------------------------------------------
// 首页（远程）：控制端
// ---------------------------------------------------------------------------
/// 会话页宿主接口（1.5.4）：NormalSessionScreen / GameSessionScreen 两个独立页面共享同一个会话控制器
/// （由 RemoteHomePage 的 State 实现：连接/Peer/会话状态都在控制器里，切页不重建连接不断流）。
abstract class SessionPageHost {
  double padTop();
  double padBottom();
  double panelReserve();
  bool portraitGame();
  double gameTop();
  double gameVideoH();
  bool gameModeOn();
  bool regionSelecting();
  Widget videoArea();
  /// 1.5.4：游戏按钮自由布局层（WASD + 自定义；归一化位置 → 按 area 换算；编辑模式只拖动/缩放、不发键）。
  Widget gameButtons(Size area);
  bool isEditing();
  Widget editBar();
  Widget editEntry();
  /// 1.5.50：游戏设置弹层入口（摇杆大小/透明度滑杆 + 恢复默认布局）。
  Widget gameSettingsEntry();
  List<Widget> chrome({required bool portraitGame, required double gameTop});
}

/// 正常模式会话页（1.5.0 原布局，独立页面）：全屏 contain 视频（居中）+ 工具条/浮层；无 WASD、无控制区。
/// 只保留黑底/沉浸/挖孔、工具栏最上层、横屏居中这些修正。
class NormalSessionScreen extends StatelessWidget {
  const NormalSessionScreen({super.key, required this.host});

  final SessionPageHost host;

  @override
  Widget build(BuildContext context) {
    return ColoredBox(
      color: Colors.black,
      child: Stack(
        children: [
          Positioned(
            left: 0,
            right: 0,
            top: 0,
            bottom: host.panelReserve(),
            child: host.videoArea(),
          ),
          ...host.chrome(portraitGame: false, gameTop: 0),
        ],
      ),
    );
  }
}

/// 游戏模式会话页（独立页面）：横屏 = 视频全屏居中 + 左侧 WASD（自定义按钮在竖屏控制区）；
/// 竖屏 = 顶部视频在工具栏之下 + 下方可滚动控制区（WASD + 自定义按钮 +「＋ 添加按钮」/「设置」）。
class GameSessionScreen extends StatelessWidget {
  const GameSessionScreen({super.key, required this.host});

  final SessionPageHost host;

  @override
  Widget build(BuildContext context) {
    final portrait = host.portraitGame();
    final gTop = host.gameTop();
    final vh = host.gameVideoH();
    return ColoredBox(
      color: Colors.black,
      child: Stack(
        children: [
          if (portrait && vh > 0)
            Positioned(
              left: 0,
              right: 0,
              top: gTop,
              height: vh,
              child: host.videoArea(),
            )
          else
            Positioned(
              left: 0,
              right: 0,
              top: 0,
              bottom: host.panelReserve(),
              child: host.videoArea(),
            ),
          // 1.5.4：游戏按钮自由布局层（WASD + 自定义按钮；可在画面任意位置，编辑模式拖动/缩放，不弹对话框不盖遮罩）
          if (host.gameModeOn() && !host.regionSelecting())
            Positioned.fill(
              child: LayoutBuilder(builder: (context, c) => host.gameButtons(Size(c.maxWidth, c.maxHeight))),
            ),
          // 编辑浮条（不挡画面）；1.5.50：原右下角「摇杆/设置」入口已收进顶栏「更多」菜单，不再浮在画面上遮 A/B/X 键
          if (host.gameModeOn() && !host.regionSelecting()) ...[
            if (host.isEditing())
              Positioned(
                left: 8,
                right: 8,
                // 1.5.9：编辑条移到顶部（现有顶栏之下、紧凑单行 ~44dp；拖拽按钮时自动折叠成小胶囊），不再用底部全宽栏挡按钮
                top: (portrait && vh > 0) ? gTop : (host.padTop() + 70),
                child: host.editBar(),
              ),
          ],
          ...host.chrome(portraitGame: portrait && vh > 0, gameTop: gTop),
        ],
      ),
    );
  }
}

class RemoteHomePage extends StatefulWidget {
  const RemoteHomePage({
    super.key,
    required this.app,
    required this.sessionActive,
    required this.peerFill,
    required this.fileReq,
    this.connectingDevice,
    this.connectCancel,
    required this.onSwitchTab,
  });

  final AppState app;
  final ValueNotifier<bool> sessionActive;
  final ValueNotifier<String?> peerFill;

  /// 仅文件连接请求（设备列表「文件」→ 只建 DataChannel + 文件共享，不进入远程会话 UI）。
  final ValueNotifier<FileConnectRequest?> fileReq;

  /// 普通连接进行中的设备 ID（设备卡显示「连接中…」）+ 取消回调。
  final ValueNotifier<String?>? connectingDevice;
  final ValueNotifier<VoidCallback?>? connectCancel;
  final ValueChanged<int> onSwitchTab;

  @override
  State<RemoteHomePage> createState() => _RemoteHomePageState();
}

class _RemoteHomePageState extends State<RemoteHomePage> implements SessionPageHost {
  final TextEditingController _peerCtl = TextEditingController();
  final TextEditingController _codeCtl = TextEditingController();
  final TextEditingController _textCtl = TextEditingController();
  final TextEditingController _keepUserCtl = TextEditingController(text: 'xk');
  final TextEditingController _keepPassCtl = TextEditingController();
  final FocusNode _codeFocus = FocusNode();
  final FocusNode _textFocus = FocusNode();
  final GlobalKey _panelKey = GlobalKey();
  // 1.5.4：游戏按钮自由布局 / 画面内布局编辑（不弹对话框、不盖整屏遮罩；归一化位置持久化 yy_game_wasd_pos + yy_game_buttons 的 x/y）
  bool _gameEditing = false;
  bool _gameDragging = false; // 1.5.9：拖拽编辑中 → 编辑条自动折叠为半透明小胶囊（松手恢复顶部紧凑条）
  String? _gameSelId;
  Map<String, Offset> _wasdPos = {};
  // 1.5.4 布局预设：yy_game_presets（[{name, buttons:[{label,vk,size,x,y}], wasdSize, wasdPos}]）+ yy_game_preset_current
  List<GameLayoutPreset> _gamePresets = [];
  String _gamePresetName = '';
  List<GameButton> _editSnapButtons = [];
  Map<String, Offset> _editSnapWasd = {};
  double _editSnapWasdSize = kGameBtnDefaultSize;
  bool _editSnapCustom = false; // 1.5.50：进入编辑前的自定义态（取消时恢复）
  bool _gameResetInEdit = false; // 1.5.50：编辑中点了「恢复默认布局」→ 完成保存时回到默认态（不写 yy_game_buttons）
  DateTime _lastOrientCallAt = DateTime.fromMillisecondsSinceEpoch(0);
  // 1.5.5：进入会话默认锁定横屏（正常/游戏模式都默认横屏；工具条「旋转」可切换；退出会话回首页恢复竖屏）；
  // 默认横屏期间忽略远端方向自动切换（用户手动旋转后 _defaultLandscape=false 恢复正常逻辑）。
  bool _defaultLandscape = true;
  // 游戏模式 + 虚拟按键（1.5.1）：开关默认关；按钮配置持久化（yy_game_mode / yy_game_buttons / yy_game_wasd_size）
  // 1.5.2：默认正常模式（普通「连接」/最近连接 = 正常模式，保持 1.5.0 原布局）；
  // 首页「游戏模式」独立入口连接时 = 游戏模式；会话内工具条「游戏」按钮可随时切换（不持久化）。
  bool _gameMode = false;
  List<GameButton> _gameButtons = [];
  double _gameWasdSize = kGameBtnDefaultSize;
  // 1.5.50：是否自定义态 —— yy_game_buttons key 存在且为合法 JSON 数组（含空数组）→ true：只渲染该数组、不补默认三键；
  // 不存在 / 损坏 → false：默认布局（左侧摇杆 + 右侧 A/B/X 三圆键）。摇杆始终显示。
  bool _gameCustom = false;
  double _gameJoySize = kGameJoyDefaultSize;
  double _gameJoyOpacity = kGameJoyDefaultOpacity;
  final Set<String> _gameJoyDirs = <String>{}; // 摇杆当前按下的方向（W/A/S/D），松手/退出时必须补发 up
  // 渲染指定窗口（1.5.3）：工具条「窗口」侧栏；win_list 列表；win_select{id} 选窗口 / id:0 整屏；win_state 状态
  bool _winPanelOpen = false;
  bool _winListLoading = false;
  bool _winListGot = false;
  bool _winListUnsupported = false;
  List<WinInfo> _wins = [];
  String _winQuery = '';
  WinState? _winState;
  Timer? _winListTimer;
  // 局部区域渲染（1.4.11）：主机屏幕像素选区 + 选区模式；区域模式下触摸带 relTo:"region"
  HostRegion _region = HostRegion.full;
  bool _regionSelecting = false;
  // 仅文件连接（fileOnly）：只建 DataChannel + 文件共享，不进入远程会话 UI / 不协商视频 / 不启动首帧看门狗
  bool _fileOnly = false;
  String _fileDeviceName = '';
  final FileOnlyGate _fileGate = FileOnlyGate();
  // 文件互传 / 共享文件夹：DataChannel 文本 fs_* + 二进制 FSDL/FSUL 帧（协议同桌面端）
  late final FsController _fs = FsController(
    outbound: _DcFsOutbound(this),
    ensureDownloadDir: _ensureShareDir,
    ensureMediaDir: _ensureMediaPreviewDir,
  );

  final Random _rnd = Random.secure();
  late final String _myId;
  late final String _mySecret;

  WebSocket? _ws;
  bool _signalOnline = false;
  bool _disposed = false;

  RTCPeerConnection? _pc;
  RTCDataChannel? _dc;
  late final RTCVideoRenderer _remote;
  bool _rendererReady = false;
  bool _remoteSet = false;
  bool _lanDetected = false;
  final List<Map<String, dynamic>> _pendingSignals = [];
  final List<Map<String, dynamic>> _pendingCandidates = [];

  String? _targetId;
  bool _connecting = false;
  bool _connected = false;
  // 1.5.8：后台/省电导致连接中断 → 非用户断开时自动重连（保留目标 ID/配对码，退避最多 3 次）；用户断开/退出时停前台服务保活
  int _autoReconnectAttempts = 0;
  bool _userClosedSession = false;
  Timer? _autoReconnectTimer;
  String? _reconnectPeer;
  String _reconnectCode = '';
  String _status = '未连接';
  String _transport = '-';
  int _connectSeq = 0;
  double _lastW = 0, _lastH = 0;

  // 锁屏降级进入（自动 RDP）：开关 + Windows 账号密码；连接被拒 no_screen 时才自动触发
  bool _keepExpanded = false;
  bool _keepObscure = true;
  bool _keepFallbackActive = false; // 正在自动启动/等待 RDP 就绪
  bool _keepAutoStarted = false; // 本次连接中自动启动过 keepalive（结束时需要 stop）

  // 会话延迟显示：DataChannel ping/pong 的 RTT 滑动平均 + 视频统计（抖动/丢包，取不到省略）
  Timer? _latencyTimer;
  int? _lastPingSentTs;
  bool _pendingPing = false;
  bool _latencyLogged = false;
  double? _rttMs;
  double? _jitterMs;
  double? _lossPct;

  // 鼠标移动节流：≥16ms 发送一次，间隔内的移动合并为末尾最新一点补发
  Timer? _moveSendTimer;
  Offset? _pendingMoveNorm;
  int _lastMoveSentMs = 0;

  // 网络状态面板（ms / 帧延迟 frm / FPS / Mbps / loss% / 连接方式）
  bool _showNetPanel = false;
  bool _showQualityPanel = false; // 顶部工具条下方的画质浮层（Popover）
  // 展开态顶部工具条实测高度：让网络状态面板 / 画质浮层始终紧贴在工具条下方
  double _topBarH = 0;
  final GlobalKey _topBarKey = GlobalKey();
  // 会话页布局：底部文本面板占用的高度（面板打开时视频画面区缩到面板上方，完整显示不裁切）
  double _panelHeight = 0;
  bool _zoomResetScheduled = false;
  double? _fpsValue;
  double? _frameDelayMs;
  double? _mbps;
  // 1.5.50：主机经 data channel 主动下发的真实统计（安全桌面 / helper 主源期间，手机本地 WebRTC 统计不是真实画面数据）。
  //   {"t":"stats","secure":true,"src":"helper","fps":29.5,"kbps":547,"frames":1234,"bytes":89123}；退出 {"t":"stats","secure":false}
  //   secure 期间：左上角 fps / 网络面板/遥测的 Mbps 改用 _secureStatsFps / _secureStatsMbps；
  //   _lossPct 与延迟仍取本地 WebRTC inbound 实测（主机不下发、也不覆盖）。
  bool _secureStatsActive = false;
  double? _secureStatsFps;
  double? _secureStatsMbps;
  int? _lastBytesReceived;
  int? _lastBytesAtMs;
  bool _qualityAuto = false; // quality_state.auto：被控端弱网自动降档中

  // 对端鼠标指针叠加（被控端通过数据通道发 {"t":"cursor", x,y,sw,sh,v}）
  final ValueNotifier<_CursorState> _cursor = ValueNotifier<_CursorState>(const _CursorState());

  // 连接加载/首帧看门狗：已连接 2.5s 无首帧 → 提示并尝试锁屏降级进入；任何 loading 都有超时与文字提示
  Timer? _firstFrameTimer;
  bool _firstFrameSeen = false;
  bool _noFrameWarning = false;
  // 被控端编码器（quality_state.encoder：zero/injector/native）：zero 零拷贝冷启动首帧可能 4~12s，
  // 首帧看门狗放宽到 15s（其余 2.5s）；quality_state 晚到时会重排看门狗定时器。
  String _encoder = '';
  bool _qualityStateSeen = false;
  int _firstFrameWatchStartMs = 0;
  String _statusDetail = '';

  // HEVC（H.265）接收能力探测结果（null = 尚未探测）
  bool? _hevcCapable;
  bool _codecPrefApplied = false;

  Timer? _statsTimer;
  Timer? _saveTimer;
  String _fpsText = '';
  // FPS 目标 vs 实际：低帧率提示跟踪（实际连续 < 目标 70% 达 5s）+ 日志去重；传输方式 diag 去重
  final LowFpsTracker _lowFps = LowFpsTracker();
  bool _fpsLowHint = false;
  int _lastFpsLogTarget = 0;
  int? _lastFpsLogActual;
  String _lastTransportDiag = '';
  String _qualityLabel = '1080P 30';
  // 被控端模式：null = 还没收到 quality_state（保守只显示 RDP 可用档位）；
  // true = 保活/RDP；false = 正常控制台。
  bool? _qualityRemote;
  // 被控端画质能力（quality_state: screenW/screenH/maxW/maxH/maxFps；0 = 尚未收到/字段缺失 → 保守档位）
  int _qScreenW = 0, _qScreenH = 0, _qMaxW = 0, _qMaxH = 0, _qMaxFps = 0;
  int _qualityW = 1920;
  int _qualityH = 1080;
  int _qualityFps = 30;
  // 当前“选档”（用户选择 / 回退后的目标上限），与 _qualityW/H/Fps（被控端实际生效值）分开
  int _qualityReqW = 1920;
  int _qualityReqH = 1080;
  int _qualityReqFps = 30;
  String _qualityFallbackKey = '';
  bool _qualityUserAuto = true; // 客户端画质模式：自动（推荐）/ 手动；默认自动
  final ValueNotifier<int> _qualitySheetTick = ValueNotifier<int>(0);

  // 会话 UI / 缩放
  bool _showPanel = false;
  bool _barCollapsed = false;
  double _zoom = 1.0;
  Offset _pan = Offset.zero;
  bool _sessionUi = false;
  int _lastVW = 0, _lastVH = 0;
  bool? _landscapeLock;
  bool? _manualLandscape; // 用户手动旋转选择（非空时本次会话不再跟随远端画面方向）
  int _orientationGen = 0;
  double _zoomBase = 1.0;
  Offset _panBase = Offset.zero;
  Offset _focal0 = Offset.zero;
  double _distBase = 1.0;

  // 手势状态：单指操控 / 双指缩放平移（同一套 Listener，无需切换模式）
  final Map<int, Offset> _touches = <int, Offset>{};
  int _gestureMode = 0; // 0 空闲 / 1 单指待定 / 2 左键拖动 / 3 右键长按 / 4 双指缩放 / 5 忽略
  int? _primaryPointer;
  Offset _downPos = Offset.zero;
  Timer? _longPressTimer;

  String _lastSavedTransport = '';
  late String _lastSignalBase;
  bool _recentExpanded = false;

  // 信令连接健壮性：应用层心跳 / 超过 30s 无 pong+消息的看门狗 / 指数退避重连
  Timer? _signalHeartbeatTimer;
  Timer? _signalWatchdogTimer;
  Timer? _signalReconnectTimer;
  DateTime _signalLastRxAt = DateTime.now();
  int _signalRetry = 0;
  int _signalConnectGen = 0;
  bool _signalConnecting = false;

  // 设备在线状态（/api/v1/devices 的 online）定时刷新
  Timer? _deviceRefreshTimer;

  // ------------------------------------------------------------------ 生命周期
  // 1.5.76：Flutter 帧耗时探针（每秒汇总：[uv] flutter frame fps=… buildMs=… rasterMs=…）
  int _ftBuildUs = 0, _ftRasterUs = 0, _ftCount = 0, _ftT0 = 0;
  void _onFrameTimings(List<FrameTiming> timings) {
    try {
      for (final t in timings) {
        _ftBuildUs += t.buildDuration.inMicroseconds;
        _ftRasterUs += t.rasterDuration.inMicroseconds;
        _ftCount++;
      }
      final now = DateTime.now().millisecondsSinceEpoch;
      if (_ftT0 == 0) _ftT0 = now;
      if (_ftCount > 0 && now - _ftT0 >= 1000) {
        final msg = '[uv] flutter frame fps=$_ftCount buildMs=${(_ftBuildUs / 1000 / _ftCount).toStringAsFixed(2)} rasterMs=${(_ftRasterUs / 1000 / _ftCount).toStringAsFixed(2)}';
        debugPrint(msg);
        Updater.nativeLog(msg);
        _ftBuildUs = 0;
        _ftRasterUs = 0;
        _ftCount = 0;
        _ftT0 = now;
      }
    } catch (_) {}
  }
  @override
  void initState() {
    super.initState();
    // 1.5.76：Flutter 帧耗时探针（每秒 [uv] flutter frame fps/build/raster）
    try { SchedulerBinding.instance.addTimingsCallback(_onFrameTimings); } catch (_) {}
    widget.app.addListener(_onAppChanged);
    widget.peerFill.addListener(_onPeerFill);
    widget.fileReq.addListener(_onFileReq);
    Updater.onDownloadRequested = _onPlayDownload;
    // 1.5.5：设置项与 RemoteHomePage 同源（AppState 全局 notifier；设置页改动立即反映到会话，不再只读一次 prefs）
    _gameButtons = decodeGameButtons(widget.app.prefs?.getString(kPrefGameButtons));
    _gameWasdSize = loadGameWasdSize(widget.app.prefs);
    _wasdPos = parseWasdPositions(widget.app.prefs?.getString('yy_game_wasd_pos'));
    _gamePresets = decodeGamePresets(widget.app.prefs?.getString(kPrefGamePresets));
    _gamePresetName = widget.app.prefs?.getString(kPrefGamePresetCurrent) ?? '';
    // 1.5.50：自定义态以 yy_game_buttons key 为准（存在且合法数组，含空数组）；损坏/不存在 → 默认摇杆+A/B/X。
    _gameCustom = loadGameButtonsState(widget.app.prefs).custom;
    _gameJoySize = loadGameJoystickSize(widget.app.prefs);
    _gameJoyOpacity = loadGameJoystickOpacity(widget.app.prefs);
    _lastSignalBase = widget.app.signalBase;
    widget.app.signalStatus.value = SignalStatus.connecting;
    _myId = (920000000 + _rnd.nextInt(70000000)).toString();
    final sb = List<int>.generate(32, (_) => _rnd.nextInt(256));
    _mySecret = sb.map((b) => b.toRadixString(16).padLeft(2, '0')).join();
    _remote = RTCVideoRenderer();
    _remote.addListener(_onRendererChanged);
    _remote.onFirstFrameRendered = _onFirstFrameRendered;
    _textFocus.addListener(_onTextFocusChanged);
    for (final c in [_peerCtl, _codeCtl, _keepUserCtl, _keepPassCtl]) {
      c.addListener(_scheduleSave);
    }
    _loadPrefs();
    _init();
    // 已登录时定时刷新设备在线状态（来自 /api/v1/devices 的 online）。
    if (widget.app.loggedIn) {
      widget.app.refreshDevicesQuietly();
      _deviceRefreshTimer = Timer.periodic(const Duration(seconds: 15), (_) {
        if (widget.app.loggedIn && _pc == null && !_connecting && !_connected) {
          widget.app.refreshDevicesQuietly();
        }
      });
    }
  }

  Future<void> _loadPrefs() async {
    try {
      final sp = await SharedPreferences.getInstance();
      if (!mounted) return;
      final peer = sp.getString('xk_peer') ?? '';
      final code = sp.getString('xk_code') ?? '';
      final ku = sp.getString('xk_keep_user') ?? '';
      final kp = sp.getString('xk_keep_pass') ?? '';
      if (peer.isNotEmpty) _peerCtl.text = peer;
      if (code.isNotEmpty) _codeCtl.text = code;
      if (ku.isNotEmpty) _keepUserCtl.text = ku;
      if (kp.isNotEmpty) _keepPassCtl.text = kp;
      _diag('prefs_loaded');
    } catch (e) {
      _diag('prefs_load_err $e');
    }
  }

  void _scheduleSave() {
    _saveTimer?.cancel();
    _saveTimer = Timer(const Duration(milliseconds: 500), () {
      _savePrefs();
    });
  }

  Future<void> _savePrefs() async {
    if (!widget.app.autoSave) return;
    // 先同步读取控制器内容：dispose 时控制器会在 await 之后被释放。
    final peer = _peerCtl.text.trim();
    final code = _codeCtl.text.trim();
    final keepUser = _keepUserCtl.text.trim();
    final keepPass = _keepPassCtl.text;
    try {
      final sp = await SharedPreferences.getInstance();
      await sp.setString('xk_peer', peer);
      await sp.setString('xk_code', code);
      await sp.setString('xk_keep_user', keepUser);
      await sp.setString('xk_keep_pass', keepPass);
    } catch (e) {
      _diag('prefs_save_err $e');
    }
  }

  Future<void> _init() async {
    try {
      await _remote.initialize();
      _rendererReady = true;
      _diag('renderer_ready');
    } catch (e) {
      _diag('renderer_init_err $e');
    }
    _diag('app_start id=$_myId');
    // 探测 Android 端视频解码能力（H.264 / HEVC），结果写入 diag 日志（不影响建链）。
    unawaited(_probeVideoCodecs());
    _connectSignal();
  }

  /// 探测接收方向视频编解码能力（H.264 / H.265-HEVC），结果记入 diag。
  Future<void> _probeVideoCodecs() async {
    try {
      final caps = await RTCFactoryNative.instance.getRtpReceiverCapabilities('video');
      final codecs = caps.codecs ?? const <RTCRtpCodecCapability>[];
      final mimes = codecs.map((c) => c.mimeType).where((m) => m.isNotEmpty).toSet().toList()..sort();
      final hasH264 = mimes.any((m) => m.toUpperCase().contains('H264'));
      final hasHevc = mimes.any((m) => m.toUpperCase().contains('H265') || m.toUpperCase().contains('HEVC'));
      _hevcCapable = hasHevc;
      _diag('video_codecs h264=$hasH264 hevc=$hasHevc list=${mimes.join(',')}');
    } catch (e) {
      _diag('codec_probe_err $e');
    }
  }

  /// 主机 offer 带 H.265/HEVC 且本机支持时：把视频 transceiver 的编解码偏好调整为
  /// HEVC 优先（其余编码保持在后，由 libwebrtc 与远端 offer 求交集）；任何异常都忽略。
  Future<void> _preferHevcIfOffered(RTCPeerConnection pc, String offerSdp) async {
    if (_codecPrefApplied) return;
    _codecPrefApplied = true;
    try {
      // 能力探测是异步的：如果 offer 先到了，这里补一次等待（失败则为 null → 跳过）。
      if (_hevcCapable == null) await _probeVideoCodecs();
      if (_hevcCapable != true) {
        _diag('hevc_skip not_supported');
        return;
      }
      if (!RegExp(r'h265|hevc', caseSensitive: false).hasMatch(offerSdp)) {
        _diag('hevc_skip not_offered');
        return;
      }
      final caps = await RTCFactoryNative.instance.getRtpReceiverCapabilities('video');
      final codecs = caps.codecs ?? const <RTCRtpCodecCapability>[];
      if (codecs.isEmpty) return;
      bool isHevc(RTCRtpCodecCapability c) {
        final m = c.mimeType.toUpperCase();
        return m.contains('H265') || m.contains('HEVC');
      }
      final sorted = <RTCRtpCodecCapability>[
        ...codecs.where(isHevc),
        ...codecs.where((c) => !isHevc(c)),
      ];
      final transceivers = await pc.getTransceivers();
      var applied = 0;
      for (final t in transceivers) {
        try {
          if (t.receiver.track?.kind == 'video') {
            await t.setCodecPreferences(sorted);
            applied++;
          }
        } catch (_) {}
      }
      _diag('hevc_pref_applied transceivers=$applied');
    } catch (e) {
      _diag('hevc_pref_err $e');
    }
  }

  void _onAppChanged() {
    if (!mounted) return;
    final sb = widget.app.signalBase;
    if (sb != _lastSignalBase) {
      _lastSignalBase = sb;
      _restartSignalConnection();
    }
    setState(() {});
  }

  void _onPeerFill() {
    final id = widget.peerFill.value;
    if (id == null || id.isEmpty) return;
    widget.peerFill.value = null;
    if (!mounted) return;
    // 设备页「连接」：填入设备 ID；最近连接里已有该设备配对码时顺带填上，否则让用户输入。
    String code = '';
    for (final r in widget.app.recents) {
      if (r.deviceId == id) {
        code = r.code;
        break;
      }
    }
    setState(() {
      _peerCtl.text = id;
      _codeCtl.text = code;
      _status = '未连接';
    });
    if (code.isEmpty) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _codeFocus.requestFocus();
      });
    }
  }

  @override
  void dispose() {
    try { SchedulerBinding.instance.removeTimingsCallback(_onFrameTimings); } catch (_) {}
    _disposed = true;
    // 退出：区域模式自动发全屏（若还连着），再释放连接
    _resetRegion();
    widget.app.removeListener(_onAppChanged);
    _autoReconnectTimer?.cancel();
    _autoReconnectTimer = null;
    widget.peerFill.removeListener(_onPeerFill);
    widget.fileReq.removeListener(_onFileReq);
    if (Updater.onDownloadRequested == _onPlayDownload) Updater.onDownloadRequested = null;
    _saveTimer?.cancel();
    _savePrefs();
    _exitSessionUi();
    // 退出时：仅当本次连接中自动启动过“锁屏降级进入”才停止 keepalive。
    _stopAutoKeepIfNeeded();
    _signalHeartbeatTimer?.cancel();
    _signalWatchdogTimer?.cancel();
    _signalReconnectTimer?.cancel();
    _deviceRefreshTimer?.cancel();
    try {
      _ws?.close();
    } catch (_) {}
    _disposePeer();
    _remote.removeListener(_onRendererChanged);
    try {
      _remote.dispose();
    } catch (_) {}
    _peerCtl.dispose();
    _codeCtl.dispose();
    _textCtl.dispose();
    _keepUserCtl.dispose();
    _keepPassCtl.dispose();
    _codeFocus.dispose();
    _textFocus.dispose();
    _cursor.dispose();
    _qualitySheetTick.dispose();
    _fs.dispose();
    super.dispose();
  }

  /// 文件互传下载目录：应用外部私有目录 shared/（无需存储权限，随应用卸载清理）。
  Future<Directory> _ensureShareDir() async {
    final ext = await Updater.externalFilesDir();
    final dir = Directory('$ext/shared');
    await dir.create(recursive: true);
    return dir;
  }

  /// 媒体预览临时目录：app cacheDir/preview（不落 shared 下载目录，播放/退出/断线时清理）。
  Future<Directory> _ensureMediaPreviewDir() async {
    final cache = await Updater.cacheDir();
    final dir = Directory('$cache/preview');
    await dir.create(recursive: true);
    return dir;
  }

  // ------------------------------------------------------------------ 会话 UI / 渲染器
  void _notifySessionFlag(bool active) {
    if (widget.sessionActive.value == active) return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      if (widget.sessionActive.value != active) widget.sessionActive.value = active;
    });
  }

  void _onRendererChanged() {
    final vw = _remote.videoWidth, vh = _remote.videoHeight;
    if (vw > 0 && vh > 0 && (vw != _lastVW || vh != _lastVH)) {
      _lastVW = vw;
      _lastVH = vh;
      _diag('video_dims ${vw}x$vh');
      // 看到视频尺寸（收到帧）→ 解除“已连接但没收到画面”的看门狗。
      _markFirstFrame();
      // 进入会话后按远端画面方向自动锁定；用户点过「旋转」后以用户选择为准（本次会话不弹回）。
      _applyOrientation(vw >= vh);
      if (mounted) setState(() {});
    }
  }

  /// 原生首帧渲染回调：收到首帧即解除 2.5s 无画面看门狗。
  void _onFirstFrameRendered() {
    _markFirstFrame();
    if (mounted) setState(() {});
  }

  void _markFirstFrame() {
    if (_firstFrameSeen && !_noFrameWarning) return;
    _firstFrameSeen = true;
    _firstFrameTimer?.cancel();
    _firstFrameTimer = null;
    if (_noFrameWarning) {
      _noFrameWarning = false;
      _statusDetail = '';
      if (_connected) _status = '已连接';
    }
  }

  /// DataChannel 已打开（已连接）后启动首帧看门狗：
  /// · encoder=zero（零拷贝）冷启动首帧可能 4~12s → 放宽到 15s；
  /// · 其余（injector/native / 旧被控端缺字段）保持 2.5s；
  /// · quality_state 还没到时先按 15s 等 encoder 信息（避免 2.5s 误杀 zero），收到后立即按实际 encoder 重排；
  /// 超时仍无首帧 → 提示 + 现有「锁屏降级进入」自动流程。
  void _startFirstFrameWatchdog() {
    _firstFrameTimer?.cancel();
    _firstFrameTimer = null;
    if (_firstFrameSeen) return;
    _firstFrameWatchStartMs = DateTime.now().millisecondsSinceEpoch;
    _diag('first_frame_watchdog_start encoder=$_encoder first_frame_timeout=${firstFrameTimeoutMs(_encoder)}');
    _scheduleFirstFrameWatchdog();
  }

  /// 按当前 encoder / quality_state 状态重排首帧看门狗（总时长从看门狗启动时刻起算）。
  void _scheduleFirstFrameWatchdog() {
    _firstFrameTimer?.cancel();
    _firstFrameTimer = null;
    if (_disposed || !_connected || _firstFrameSeen) return;
    final start = _firstFrameWatchStartMs > 0 ? _firstFrameWatchStartMs : DateTime.now().millisecondsSinceEpoch;
    final elapsed = DateTime.now().millisecondsSinceEpoch - start;
    final remaining = firstFrameWatchdogRemainingMs(
      encoder: _encoder,
      qualityStateSeen: _qualityStateSeen,
      elapsedMs: elapsed,
    );
    _firstFrameTimer = Timer(Duration(milliseconds: remaining), _onFirstFrameWatchdogFire);
  }

  void _onFirstFrameWatchdogFire() {
    _firstFrameTimer = null;
    if (_disposed || !_connected || _firstFrameSeen) return;
    if (_remote.videoWidth > 0 && _remote.videoHeight > 0) {
      _markFirstFrame();
      if (mounted) setState(() {});
      return;
    }
    final start = _firstFrameWatchStartMs > 0 ? _firstFrameWatchStartMs : DateTime.now().millisecondsSinceEpoch;
    final elapsed = DateTime.now().millisecondsSinceEpoch - start;
    final remaining = firstFrameWatchdogRemainingMs(
      encoder: _encoder,
      qualityStateSeen: _qualityStateSeen,
      elapsedMs: elapsed,
    );
    if (remaining > 0) {
      // 期间 encoder 变化（例如刚收到 encoder=zero）→ 继续等到新的时长。
      _firstFrameTimer = Timer(Duration(milliseconds: remaining), _onFirstFrameWatchdogFire);
      return;
    }
    unawaited(_onNoVideoAfterConnect());
  }

  /// 收到/变化 quality_state.encoder：打日志并按新 encoder 重排首帧看门狗（zero → 15s，其余 → 2.5s）。
  void _onEncoderUpdated() {
    final timeout = firstFrameTimeoutMs(_encoder);
    _diag('encoder=${_encoder.isEmpty ? 'unknown' : _encoder} first_frame_timeout=$timeout');
    if (_disposed || !_connected || _firstFrameSeen) return;
    _scheduleFirstFrameWatchdog();
  }

  /// 已连接但 2.5s 内没有任何视频帧：明确提示，而不是一直黑屏转圈。
  /// 开关开着且 Windows 凭据齐全 → 自动走“锁屏降级进入”（每次连接只触发一次）；否则留在会话页给提示与重试/断开。
  Future<void> _onNoVideoAfterConnect() async {
    if (_disposed || !_connected || _firstFrameSeen) return;
    _diag('no_first_frame_${firstFrameTimeoutMs(_encoder)}ms encoder=${_encoder.isEmpty ? 'unknown' : _encoder}');
    final canFallback = canAutoEnterOnLockScreen(
      enabled: _keepExpanded,
      user: _keepUserCtl.text,
      password: _keepPassCtl.text,
    );
    final alreadyTried = _keepAutoStarted || _keepFallbackActive;
    final action = decideNoScreenAction(canFallback: canFallback, alreadyTried: alreadyTried);
    if (mounted) {
      setState(() {
        _noFrameWarning = true;
        _status = '对方已连接，但还没收到画面（可能已锁屏或会话已断开）';
        _statusDetail = switch (action) {
          NoScreenAction.alreadyTried => '已尝试过“锁屏降级进入”但仍未收到画面，请检查电脑端后点“重试”',
          NoScreenAction.fallback => '正在尝试“锁屏降级进入”，请稍候…',
          NoScreenAction.guidance => '请在首页“连接到设备”旁开启“锁屏降级进入”并填写 Windows 账号密码后重试',
        };
      });
    }
    if (action != NoScreenAction.fallback) return;
    // 让“没收到画面”的提示先显示一下，再进入锁屏降级进入流程。
    await Future<void>.delayed(const Duration(milliseconds: 800));
    if (_disposed || !_connected || _firstFrameSeen) return;
    await _triggerLockScreenFallback('no_first_frame');
  }

  void _applyOrientation(bool landscape) {
    // 1.5.5：进入会话默认锁定横屏 —— 默认横屏期间不因远端画面方向自动改方向（用户点「旋转」后恢复）
    if (_defaultLandscape) return;
    unawaited(_applyOrientationLock(landscape, manual: false));
  }

  bool _isLandscapeNow() {
    final locked = _manualLandscape ?? _landscapeLock;
    if (locked != null) return locked;
    return MediaQuery.of(context).orientation == Orientation.landscape;
  }

  /// 会话页「旋转」按钮：在横屏 ↔ 竖屏之间强制切换（系统开了自动旋转锁定也能转）。
  void _toggleOrientation() {
    if (!_sessionUi) return;
    _defaultLandscape = false; // 用户手动旋转后接管方向（此后可跟随远端/再次切换）
    final target = !_isLandscapeNow();
    _diag('manual_rotate target=${target ? 'landscape' : 'portrait'}');
    unawaited(_applyOrientationLock(target, manual: true));
    if (mounted) setState(() {});
  }

  /// 应用屏幕方向锁定。
  /// · manual=false：远端画面方向变化时自动锁定（若用户手动选择过则忽略）。
  /// · manual=true ：用户点击旋转；先清空方向再设目标，规避部分 Android ROM 对
  ///   相同/单次 setPreferredOrientations 不生效的问题，保证点一次就转。
  Future<void> _applyOrientationLock(bool landscape, {required bool manual}) async {
    if (!_sessionUi || _disposed) return;
    if (!manual) {
      if (_manualLandscape != null) return; // 用户已手动选择，本次会话不弹回
      if (_landscapeLock == landscape) return;
      // 1.5.4：防抖（build/MediaQuery 变化时可能连续触发）—— 250ms 内忽略重复自动方向请求，避免 setPreferredOrientations 抖动/卡顿
      final now = DateTime.now();
      if (now.difference(_lastOrientCallAt).inMilliseconds < 250) return;
      _lastOrientCallAt = now;
    } else {
      _lastOrientCallAt = DateTime.now();
    }
    if (manual) _manualLandscape = landscape;
    _landscapeLock = landscape;
    final gen = ++_orientationGen;
    Updater.nativeLog('[rotate] orientation=${landscape ? 'landscape' : 'portrait'} manual=$manual gen=$gen videoView=stable engine=webrtc');
    final target = landscape
        ? const [DeviceOrientation.landscapeLeft, DeviceOrientation.landscapeRight]
        : const [DeviceOrientation.portraitUp];
    try {
      if (manual) {
        await SystemChrome.setPreferredOrientations(const []);
        await Future<void>.delayed(const Duration(milliseconds: 80));
        if (gen != _orientationGen || !_sessionUi || _disposed) return;
      }
      await SystemChrome.setPreferredOrientations(target);
      if (gen != _orientationGen || !_sessionUi || _disposed) return;
      // 旋转后系统栏可能闪出：保持沉浸式全屏。
      await SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
      if (gen == _orientationGen && _sessionUi && !_disposed) {
        Updater.nativeLog('[rotate] orientation applied ${landscape ? 'landscape(sensor)' : 'portrait'} manual=$manual default=$_defaultLandscape');
      }
    } catch (_) {}
  }

  void _enterSessionUi() {
    if (_sessionUi) return;
    _sessionUi = true;
    // 1.5.8：会话开始 → 前台服务保活（连接保持，切后台不断开；通知栏「正在远程控制 <设备>」）
    unawaited(Updater.startKeepAlive((_reconnectPeer ?? _targetId ?? '远程设备')));
    Updater.nativeLog('[keep] fg start device=${_reconnectPeer ?? _targetId ?? ''}');
    Updater.nativeLog('[connect] session ui shown (gameMode=$_gameMode)');
    _qualityLabel = '1080P 30';
    _qualityRemote = null;
    _qScreenW = 0;
    _qScreenH = 0;
    _qMaxW = 0;
    _qMaxH = 0;
    _qMaxFps = 0;
    _qualityW = 1920;
    _qualityH = 1080;
    _qualityFps = 30;
    _qualityReqW = 1920;
    _qualityReqH = 1080;
    _qualityReqFps = 30;
    _qualityFallbackKey = '';
    _qualityAuto = false;
    _qualityUserAuto = true;
    _lowFps.reset();
    _fpsLowHint = false;
    _lastFpsLogTarget = 0;
    _lastFpsLogActual = null;
    _lastTransportDiag = '';
    _encoder = '';
    _qualityStateSeen = false;
    _firstFrameWatchStartMs = 0;
    _showPanel = false;
    _barCollapsed = false;
    _showNetPanel = false;
    _showQualityPanel = false;
    _region = HostRegion.full;
    _regionSelecting = false;
    _fpsValue = null;
    _frameDelayMs = null;
    _mbps = null;
    _secureStatsActive = false;
    _secureStatsFps = null;
    _secureStatsMbps = null;
    _lastBytesReceived = null;
    _lastBytesAtMs = null;
    _cursor.value = const _CursorState();
    _codecPrefApplied = false;
    _noFrameWarning = false;
    _statusDetail = '';
    _panelHeight = 0;
    _zoomResetScheduled = false;
    // 新会话：1.5.5 默认锁定横屏（正常/游戏模式都默认横屏进入；不先按竖屏初始化——
    // 显示路径 gl/direct 只由超分开关在 uvStart 决定一次，与 view 尺寸无关，不会因默认横屏触发切换/重建）。
    _manualLandscape = null;
    _landscapeLock = null;
    _defaultLandscape = true;
    _orientationGen++;
    _lastOrientCallAt = DateTime.fromMillisecondsSinceEpoch(0);
    unawaited(_applyOrientationLock(true, manual: false)); // → [DeviceOrientation.landscapeLeft, landscapeRight]
    // 1.5.1 会话页沉浸全屏 + 黑底透明系统栏（视频/黑底铺满到挖孔/导航区；状态栏图标白色可读）
    // 1.5.2：系统栏调用失败绝不能影响会话（try/catch 兜底）
    try {
      SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
      SystemChrome.setSystemUIOverlayStyle(const SystemUiOverlayStyle(
        statusBarColor: Colors.transparent,
        statusBarIconBrightness: Brightness.light,
        statusBarBrightness: Brightness.dark,
        systemNavigationBarColor: Colors.black,
        systemNavigationBarDividerColor: Colors.black,
        systemNavigationBarIconBrightness: Brightness.light,
      ));
    } catch (e) {
      debugPrint('[ui] enter session chrome error: $e');
    }
    _statsTimer?.cancel();
    _statsTimer = Timer.periodic(const Duration(milliseconds: 1500), (_) => _pollStats());
    _pollStats();
  }

  void _exitSessionUi() {
    if (!_sessionUi) return;
    _sessionUi = false;
    // 1.5.50：断开会话前松开摇杆按住的方向
    _releaseGameJoyKeys();
    // 1.5.8：会话结束/断开/失败/退出 → 停前台服务保活（释放 WiFi/CPU 锁）
    unawaited(Updater.stopKeepAlive());
    Updater.nativeLog('[keep] fg stop');
    // 会话结束：清理连接状态
    // 1.5.3：断开/退出会话 → 清窗口抽屉与窗口模式状态
    _resetWinState();
    // 会话结束：取消进行中的文件传输、删除未完成的 .part（文件页若仍开着会显示「会话已断开」）。
    _fs.onSessionClosed('会话已断开');
    _showPanel = false;
    _noFrameWarning = false;
    _statusDetail = '';
    _panelHeight = 0;
    _zoomResetScheduled = false;
    _firstFrameTimer?.cancel();
    _firstFrameTimer = null;
    // 会话结束：收起键盘（失焦后监听器不会再把沉浸式贴回来，因为 _sessionUi 已为 false）。
    _textFocus.unfocus();
    _barCollapsed = false;
    _showNetPanel = false;
    _showQualityPanel = false;
    _cursor.value = const _CursorState();
    _zoom = 1.0;
    _pan = Offset.zero;
    _fpsText = '';
    _secureStatsActive = false;
    _secureStatsFps = null;
    _secureStatsMbps = null;
    _lowFps.reset();
    _fpsLowHint = false;
    _lastFpsLogTarget = 0;
    _lastFpsLogActual = null;
    _lastTransportDiag = '';
    _encoder = '';
    _qualityStateSeen = false;
    _firstFrameWatchStartMs = 0;
    _touches.clear();
    _gestureMode = 0;
    _primaryPointer = null;
    _cancelLongPress();
    _statsTimer?.cancel();
    _statsTimer = null;
    // 退出会话/回首页：恢复 edgeToEdge 与浅色页面样式（深色状态栏图标、透明系统栏），不残留黑底/白图标
    try {
      SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge);
      SystemChrome.setSystemUIOverlayStyle(SystemUiOverlayStyle.dark.copyWith(
        statusBarColor: Colors.transparent,
        statusBarIconBrightness: Brightness.dark,
        statusBarBrightness: Brightness.light,
        systemNavigationBarColor: Colors.transparent,
        systemNavigationBarDividerColor: Colors.transparent,
        systemNavigationBarIconBrightness: Brightness.dark,
      ));
      // 1.5.5：退出会话回首页 → 恢复竖屏（原 App 竖屏方向）
      SystemChrome.setPreferredOrientations(const [DeviceOrientation.portraitUp]);
    } catch (e) {
      debugPrint('[ui] exit session chrome error: $e');
    }
    _landscapeLock = null;
    _manualLandscape = null;
    _orientationGen++;
  }

  /// 1.5.8：只刷新「连接方式」（候选对 → 局域网/直连/中继）。
  Future<void> _refreshTransportOnly() async {
    final pc = _pc;
    if (pc == null) return;
    try {
      final stats = await pc.getStats();
      final byId = <String, dynamic>{};
      for (final s in stats) {
        byId[s.id] = s;
      }
      dynamic pair;
      for (final s in stats) {
        if (s.type != 'candidate-pair') continue;
        final v = s.values;
        if (v['state'] != 'succeeded') continue;
        if (pair == null || v['nominated'] == true) pair = s;
      }
      if (pair == null) return;
      final lc = byId['${pair.values['localCandidateId']}'];
      Object? ctv;
      if (lc != null) ctv = (lc.values as Map)['candidateType'];
      final t = transportLabel(candidateType: ctv?.toString(), lanDetected: _lanDetected);
      if (t.isNotEmpty && t != _transport && mounted) {
        _diag('transport $t');
        setState(() => _transport = t);
      }
    } catch (_) {}
  }

  Future<void> _pollStats() async {
    final pc = _pc;
    if (pc == null) return;
    try {
      final stats = await pc.getStats();
      final byId = <String, dynamic>{};
      for (final s in stats) {
        byId[s.id] = s;
      }
      dynamic pair;
      for (final s in stats) {
        if (s.type != 'candidate-pair') continue;
        final v = s.values;
        if (v['state'] != 'succeeded') continue;
        if (pair == null || v['nominated'] == true) pair = s;
      }
      if (pair != null) {
        final lc = byId['${pair.values['localCandidateId']}'];
        Object? ctv;
        if (lc != null) {
          final lv = lc.values as Map;
          ctv = lv['candidateType'];
        }
        final ct = ctv?.toString();
        // 判定：relay → 中继 (TURN)；否则配对阶段服务端已判定局域网（lan=true）→ 局域网 (LAN)；
        // 否则直连 (P2P)。手机本地候选类型可能是 srflx/prflx（非 host），不再要求 ct=='host'。
        final t = transportLabel(candidateType: ct, lanDetected: _lanDetected);
        final diagKey = '$t|$ct|$_lanDetected';
        if (t.isNotEmpty && (t != _transport || diagKey != _lastTransportDiag)) {
          _lastTransportDiag = diagKey;
          _diag('transport $t ct=$ct lan=$_lanDetected');
        }
        if (t.isNotEmpty && t != _transport) {
          if (mounted) setState(() => _transport = t);
          final peer = _targetId;
          if (peer != null && t != _lastSavedTransport) {
            _lastSavedTransport = t;
            widget.app.updateRecentTransport(peer, t);
          }
          // 路由变化（TURN 中继 ↔ 局域网/直连）会改变画质上限：立即校核当前档位，不可用则回退；
          // 自动模式下重新选推荐档（TURN→LAN 可升级到 1440P 60，LAN→TURN 回退到 1080P 60）。
          _enforceQualityForCurrentConstraints();
          _syncAutoQuality();
          _bumpQualitySheet();
        }
      }
      double? jitterMs;
      double? lossPct;
      double? fpsNow;
      double? frameDelayMs;
      double? bytesReceived;
      for (final s in stats) {
        if (s.type != 'inbound-rtp') continue;
        final v = s.values;
        if (v['kind'] == 'video' || v['mediaType'] == 'video') {
          final fps = v['framesPerSecond'];
          if (fps is num) fpsNow = fps.toDouble();
          // 抖动（秒 → 毫秒）与丢包率（packetsLost / (lost + received)），取不到就不显示。
          final jitter = v['jitter'];
          if (jitter is num) jitterMs = jitter.toDouble() * 1000;
          final lost = v['packetsLost'];
          final received = v['packetsReceived'];
          if (lost is num && received is num && (lost + received) > 0 && lost >= 0) {
            lossPct = lost / (lost + received) * 100;
          }
          // 帧延迟估算（frm）：抖动缓冲平均延迟 + 平均解码耗时（单位 ms）。
          //   jitterBufferDelay / jitterBufferEmittedCount + totalDecodeTime / totalDecodedFrames
          final jbDelay = v['jitterBufferDelay'];
          final jbCount = v['jitterBufferEmittedCount'];
          final decTime = v['totalDecodeTime'];
          final decFrames = v['totalDecodedFrames'];
          final frm = estimateFrameDelayMs(jbDelay, jbCount, decTime, decFrames);
          if (frm != null) frameDelayMs = frm;
          final bytes = v['bytesReceived'];
          if (bytes is num) bytesReceived = bytes.toDouble();
        }
      }
      // 带宽（Mbps）：inbound-rtp.bytesReceived 的每秒差值。
      double? newMbps = _mbps;
      if (bytesReceived != null) {
        final nowMs = DateTime.now().millisecondsSinceEpoch;
        final prevBytes = _lastBytesReceived;
        final prevAt = _lastBytesAtMs;
        final calcMbps = estimateMbps(bytesNow: bytesReceived, prevBytes: prevBytes, prevMs: prevAt, nowMs: nowMs);
        if (calcMbps != null) newMbps = calcMbps;
        _lastBytesReceived = bytesReceived.round();
        _lastBytesAtMs = nowMs;
      }
      final newFpsText = fpsNow != null ? '${fpsNow.toStringAsFixed(0)}fps' : _fpsText;
      // 目标帧率（当前档位 `_qualityFps`）vs 实际帧率（fpsNow / `_fpsText`）：
      // 实际连续低于目标 70% 达 5 秒 → 规格行显示低帧率提示；日志记录 fps_target / fps_actual。
      final lowNow = _lowFps.update(
        targetFps: _qualityFps,
        actualFps: fpsNow,
        nowMs: DateTime.now().millisecondsSinceEpoch,
      );
      final lowChanged = lowNow != _fpsLowHint;
      final actualInt = fpsNow?.round();
      final targetChanged = _qualityFps != _lastFpsLogTarget;
      final actualChanged = actualInt != null && (_lastFpsLogActual == null || (actualInt - _lastFpsLogActual!).abs() >= 5);
      if (targetChanged || actualChanged || lowChanged) {
        _lastFpsLogTarget = _qualityFps;
        if (actualInt != null) _lastFpsLogActual = actualInt;
        _diag('fps_target=$_qualityFps fps_actual=${actualInt ?? _lastFpsLogActual ?? '--'} low=${lowNow ? 1 : 0}');
      }
      if (mounted) {
        final changed = newFpsText != _fpsText ||
            lowChanged ||
            (jitterMs != null && (_jitterMs == null || (jitterMs - _jitterMs!).abs() >= 0.5)) ||
            (lossPct != null && (_lossPct == null || (lossPct - _lossPct!).abs() >= 0.05)) ||
            (frameDelayMs != null && (_frameDelayMs == null || (frameDelayMs - _frameDelayMs!).abs() >= 1.0)) ||
            (newMbps != null && (_mbps == null || (newMbps - _mbps!).abs() >= 0.05));
        if (changed) {
          setState(() {
            _fpsText = newFpsText;
            _fpsLowHint = lowNow;
            if (fpsNow != null) _fpsValue = fpsNow;
            if (jitterMs != null) _jitterMs = jitterMs;
            if (lossPct != null) _lossPct = lossPct;
            if (frameDelayMs != null) _frameDelayMs = frameDelayMs;
            if (newMbps != null) _mbps = newMbps;
          });
        }
      }
    } catch (e) {
      _diag('stats_err $e');
    }
  }

  // ------------------------------------------------------------------ 信令
  String _signalWsUrl() => widget.app.signalWsUrl;

  // 心跳：每 15s 一次（协议层 ping 帧 + 应用层 {"type":"ping"}）；超过 ~30s 没有任何
  // pong/消息即判定半开连接，丢弃并退避重连（1s → 2s → 5s）。
  static const Duration _signalHeartbeatInterval = Duration(seconds: 15);
  static const Duration _signalWatchdogInterval = Duration(seconds: 5);
  static const Duration _signalIdleTimeout = Duration(seconds: 30);

  void _updateSignalStatus(SignalStatus s) {
    if (widget.app.signalStatus.value != s) widget.app.signalStatus.value = s;
    if (mounted) setState(() {});
  }

  void _cancelSignalTimers() {
    _signalHeartbeatTimer?.cancel();
    _signalHeartbeatTimer = null;
    _signalWatchdogTimer?.cancel();
    _signalWatchdogTimer = null;
    _signalReconnectTimer?.cancel();
    _signalReconnectTimer = null;
  }

  /// 以指数退避安排重连：1s → 2s → 5s（之后保持 5s）。
  void _scheduleSignalReconnect() {
    if (_disposed) return;
    _signalReconnectTimer?.cancel();
    final delay = signalReconnectDelay(_signalRetry);
    if (_signalRetry < 2) _signalRetry++;
    _diag('signal_reconnect_in ${delay.inSeconds}s retry=$_signalRetry');
    _signalReconnectTimer = Timer(delay, () {
      _signalReconnectTimer = null;
      if (!_disposed) _connectSignal();
    });
  }

  Future<void> _connectSignal() async {
    if (_disposed || _ws != null || _signalConnecting) return;
    _signalConnecting = true;
    final gen = ++_signalConnectGen;
    _signalReconnectTimer?.cancel();
    _signalReconnectTimer = null;
    final attempt = _signalRetry;
    _diag('signal_connect attempt=$attempt gen=$gen');
    try {
      final ws = await WebSocket.connect(_signalWsUrl());
      if (_disposed || gen != _signalConnectGen) {
        // 页面已销毁，或这次迟到的连接已被更新的重连流程取代：丢弃，避免重复连接。
        try {
          ws.close();
        } catch (_) {}
        return;
      }
      _signalConnecting = false;
      _ws = ws;
      _signalLastRxAt = DateTime.now();
      // 1) 协议层心跳：每 15s 发 WebSocket ping 帧；15s 内无 pong 时 dart:io 会关闭连接，
      //    最迟 ~30s 发现半开连接，onDone/onError 触发退避重连。
      try {
        ws.pingInterval = _signalHeartbeatInterval;
      } catch (_) {}
      ws.listen((data) {
        // 任何服务端消息（welcome / relay / pong / 业务消息）都算连接活跃。
        _signalLastRxAt = DateTime.now();
        if (data is String) {
          try {
            _onSignal(jsonDecode(data) as Map<String, dynamic>);
          } catch (_) {}
        }
      }, onDone: () => _onSignalDown(ws), onError: (_) => _onSignalDown(ws), cancelOnError: true);
      // 2) 应用层心跳：每 15s 发 {"type":"ping"}，xk-signal 会回 {"type":"pong"}。
      _signalHeartbeatTimer?.cancel();
      _signalHeartbeatTimer = Timer.periodic(_signalHeartbeatInterval, (_) {
        final cur = _ws;
        if (_disposed || cur == null) return;
        try {
          cur.add(jsonEncode({'type': 'ping'}));
        } catch (_) {}
      });
      // 3) 看门狗：超过 ~30s 没有任何 pong/消息 → 判定半开连接，主动丢弃并重连。
      _signalWatchdogTimer?.cancel();
      _signalWatchdogTimer = Timer.periodic(_signalWatchdogInterval, (_) {
        if (_disposed || _ws == null) return;
        final idle = DateTime.now().difference(_signalLastRxAt);
        if (idle > _signalIdleTimeout) {
          _dropSignal('idle_${idle.inSeconds}s');
        }
      });
      ws.add(jsonEncode({
        'type': 'hello',
        'id': _myId,
        'secret': _mySecret,
        'name': 'Android-${_myId.substring(_myId.length - 4)}',
      }));
    } catch (e) {
      if (_disposed || gen != _signalConnectGen) return;
      _signalConnecting = false;
      _diag('signal_connect_err $e');
      _onSignalDown(null);
    }
  }

  /// 连接断开（onDone / onError / 连接失败）回调；旧连接的迟到事件直接忽略。
  void _onSignalDown(WebSocket? ws) {
    if (ws != null && !identical(_ws, ws)) return;
    _dropSignal('closed');
  }

  /// 主动丢弃当前信令连接、置为离线并安排退避重连。
  void _dropSignal(String reason) {
    if (_disposed) return;
    _diag('signal_drop $reason retry=$_signalRetry');
    _signalConnectGen++;
    final ws = _ws;
    _ws = null;
    _signalConnecting = false;
    _cancelSignalTimers();
    if (ws != null) {
      try {
        ws.close();
      } catch (_) {}
    }
    _signalOnline = false;
    _updateSignalStatus(SignalStatus.offline);
    _scheduleSignalReconnect();
  }

  /// 信令站点变化时立即重连（重置退避与状态）。
  void _restartSignalConnection() {
    _signalConnectGen++;
    final ws = _ws;
    _ws = null;
    _signalConnecting = false;
    _signalRetry = 0;
    _cancelSignalTimers();
    if (ws != null) {
      try {
        ws.close();
      } catch (_) {}
    }
    _signalOnline = false;
    _updateSignalStatus(SignalStatus.connecting);
    _connectSignal();
  }

  void _onSignal(Map<String, dynamic> m) {
    final type = m['type'];
    if (type == 'welcome') {
      _diag('signal_welcome');
      _signalRetry = 0;
      _signalOnline = true;
      _updateSignalStatus(SignalStatus.online);
      // 重连成功后刷新设备在线状态（online 由后端 /api/v1/devices 与信令联动）。
      if (widget.app.loggedIn) widget.app.refreshDevicesQuietly();
    } else if (type == 'pong') {
      // 应用层心跳回应；_signalLastRxAt 已在消息监听里刷新。
    } else if (type == 'relay') {
      final from = (m['from'] ?? '').toString();
      final data = m['data'];
      if (data is Map<String, dynamic>) _onRelay(from, data);
    } else if (type == 'relay_error') {
      if (_connecting && _pc == null) _fail('对方不在线（电脑端未运行或信令已断开）');
    } else if (type == 'error') {
      if (m['code'] == 'replaced') {
        _dropSignal('replaced');
      }
    }
  }

  void _relay(String to, Map<String, dynamic> data) {
    final ws = _ws;
    if (ws == null) return;
    try {
      ws.add(jsonEncode({'type': 'relay', 'to': to, 'data': data}));
    } catch (_) {}
  }

  // ------------------------------------------------------------------ WebRTC 视频
  Map<String, dynamic> _iceConfig() {
    return {
      'iceServers': [
        {'urls': 'stun:$_kTurnHost:3478'},
        {'urls': 'turn:$_kTurnHost:3478', 'username': _kTurnUser, 'credential': _kTurnPass},
        {'urls': 'turn:$_kTurnHost:3478?transport=tcp', 'username': _kTurnUser, 'credential': _kTurnPass},
      ],
      'sdpSemantics': 'unified-plan',
    };
  }

  Future<void> _connect({bool afterFallback = false, bool? gameMode}) async {
    // 1.5.2：连接入口决定本次会话模式——普通连接/最近连接 = 正常模式（false）；首页「游戏模式」入口 = 游戏模式（true）。
    // afterFallback（锁屏降级进入后的自动重试）默认沿用当前模式，除非显式传入。
    if (gameMode != null) {
      _gameMode = gameMode;
    } else if (!afterFallback) {
      _gameMode = false;
    }
    await _startConnect(peer: _peerCtl.text.trim(), code: _codeCtl.text.trim(), afterFallback: afterFallback);
  }

  /// 首页「游戏模式」独立入口：用当前填写的对方 ID/配对码，以游戏模式进入会话（横屏左侧 WASD / 竖屏顶部视频 + 下方控制区）。
  Future<void> _connectGameMode() => _connect(gameMode: true);

  /// 设备列表「文件」：仅文件连接（信令 connect 加 fileOnly:true；不进远程会话 UI、不协商视频）。
  Future<void> _connectFileOnly(FileConnectRequest req) async {
    await _startConnect(peer: req.deviceId.trim(), code: req.code.trim(), fileOnly: true, deviceName: req.deviceName);
  }

  void _onFileReq() {
    final req = widget.fileReq.value;
    if (req == null) return;
    widget.fileReq.value = null;
    if (!mounted) return;
    unawaited(_connectFileOnly(req));
  }

  /// 内置播放器（PlayActivity）点「下载到手机」：走 fs_dl 下载到 shared/（文件页 dock 显示进度）。
  void _onPlayDownload(String name, String path) {
    if (path.isEmpty || _fs.transfer != null) return;
    _fs.download(name, path);
  }

  /// 仅文件连接在发起阶段的失败：提示 + 回到设备列表（不进入远程会话 UI）。
  void _failFileOnly(String reason) {
    _fileOnly = false;
    _fileDeviceName = '';
    _fileGate.reset();
    if (mounted) showYYToast(context, reason, error: true);
  }

  Future<void> _startConnect({
    required String peer,
    required String code,
    bool afterFallback = false,
    bool fileOnly = false,
    String deviceName = '',
  }) async {
    if (!fileOnly) _savePrefs();
    if (!RegExp(r'^\d{6,12}$').hasMatch(peer)) {
      if (fileOnly) {
        _failFileOnly('设备 ID 格式不正确（6-12 位数字）');
      } else {
        _fail('对方 ID 格式不正确（6-12 位数字）');
      }
      return;
    }
    if (code.isEmpty) {
      if (fileOnly) {
        _failFileOnly('请填写配对码');
      } else {
        _fail('请填写配对码');
      }
      return;
    }
    if (!_signalOnline) {
      final msg = widget.app.signalStatus.value == SignalStatus.connecting ? '信令连接中，请稍候…' : '信令离线，正在自动重连，请稍候…';
      if (fileOnly) {
        _failFileOnly(msg);
      } else {
        _fail(msg);
      }
      return;
    }
    if (_pc != null) _disposePeer();
    final seq = ++_connectSeq;
    List<String> lanIps = [];
    try {
      lanIps = await _lanIps();
    } catch (_) {}
    if (fileOnly) {
      _fileOnly = true;
      _fileDeviceName = deviceName.isEmpty ? '设备 $peer' : deviceName;
      _fileGate.reset();
    } else {
      // 设备卡「连接中…」态：记录当前连接设备与取消入口
      widget.connectingDevice?.value = peer;
      widget.connectCancel?.value = _disconnect;
    }
    // 1.5.8：记录重连参数（自动重连用同一设备 ID/配对码）；新连接重置自动重连状态
    _reconnectPeer = peer;
    _reconnectCode = code;
    _autoReconnectAttempts = 0;
    _userClosedSession = false;
    _autoReconnectTimer?.cancel();
    _autoReconnectTimer = null;
    setState(() {
      _targetId = peer;
      _connecting = true;
      _connected = false;
      _noFrameWarning = false;
      _status = fileOnly ? '正在向 $peer 发起文件连接…' : '正在向 $peer 发起配对…';
      _statusDetail = afterFallback ? '锁屏降级进入已就绪，正在重新配对…' : '';
      _transport = '-';
      _lanDetected = false;
      _lastSavedTransport = '';
    });
    _diag('connect_clicked peer=$peer afterFallback=$afterFallback fileOnly=$fileOnly lan=$lanIps');
    Updater.nativeLog('[connect] signaling request peer=$peer fileOnly=$fileOnly afterFallback=$afterFallback');
    _relay(
      peer,
      buildConnectMessage(
        code: code,
        from: _myId,
        name: 'Android-${_myId.substring(_myId.length - 4)}',
        lanIps: lanIps,
        fileOnly: fileOnly,
      ),
    );
    Timer(const Duration(seconds: 15), () {
      // 正在自动“锁屏降级进入”时由降级流程自己的 40s 超时接管，避免 15s 把降级打断。
      if (_connecting && seq == _connectSeq && _pc == null && !_disposed && !_keepFallbackActive) {
        if (_fileOnly) {
          _failFileOnly('文件连接请求超时（对方不在线、未开启允许被控或未接受）');
          if (mounted) {
            setState(() {
              _connecting = false;
              _targetId = null;
              _status = '未连接';
            });
          }
        } else {
          _fail('请求超时（对方不在线、未开启允许被控或未接受）');
        }
      }
    });
  }

  Future<List<String>> _lanIps() async {
    try {
      final ifs = await NetworkInterface.list(type: InternetAddressType.IPv4, includeLoopback: false);
      final out = <String>[];
      for (final ni in ifs) {
        for (final a in ni.addresses) {
          final ip = a.address;
          if (!out.contains(ip)) out.add(ip);
        }
      }
      return out;
    } catch (_) {
      return <String>[];
    }
  }

  Future<void> _onRelay(String from, Map<String, dynamic> data) async {
    if (_targetId == null || from != _targetId) return;
    final kind = data['kind'];
    _diag('relay kind=$kind from=$from');
    if (kind == 'reject') {
      final reason = (data['reason'] ?? '').toString();
      if (reason == 'no_screen') {
        // 锁屏/无可采集屏幕：不直接失败，走“锁屏降级进入”自动流程
        // （开关关闭或凭据不全时，内部会给出中文指引并失败/提示）。
        _diag('relay_reject no_screen -> auto fallback');
        await _onPeerNoScreen(source: 'reject', peerMsg: (data['msg'] ?? '').toString());
        return;
      }
      String msg;
      switch (reason) {
        case 'bad_code':
          msg = '配对码错误';
          break;
        case 'busy':
          msg = '对方正忙（已有控制端连接）';
          break;
        case 'disabled':
          msg = '对方未开启允许被控';
          break;
        case 'start_failed':
          msg = '对方启动视频采集失败';
          break;
        case 'rate_limited':
          msg = '尝试次数过多，请稍后再试';
          break;
        default:
          msg = '对方拒绝：$reason';
      }
      _fail(msg);
    } else if (kind == 'accept') {
      if (_pc != null) return;
      Updater.nativeLog('[connect] signaling ok (accept) → create peer');
      _lanDetected = data['lan'] == true;
      if (mounted) {
        setState(() => _status = _fileOnly
            ? '配对成功，正在建立文件连接…'
            : (_lanDetected ? '配对成功（局域网），正在建立连接…' : '配对成功，正在建立视频连接…'));
      }
      await _createAnswererPeer();
      final seq = _connectSeq;
      Timer(const Duration(seconds: 20), () {
        if (!_disposed && seq == _connectSeq && _pc != null && !_connected) {
          _fail(_fileOnly ? '建立文件连接超时（对方可能未响应）' : '建立视频连接超时（对方可能锁屏或没有可采集的屏幕，可先开启“锁屏降级进入”）');
        }
      });
    } else if (kind == 'signal') {
      final raw = data['msg'];
      if (raw is Map) {
        final msg = Map<String, dynamic>.from(raw);
        if (_pc == null) {
          _pendingSignals.add(msg);
        } else {
          _handleSignal(msg);
        }
      }
    } else if (kind == 'bye') {
      _fail('对方已断开');
    }
  }

  Future<void> _createAnswererPeer() async {
    try {
      _diag('peer_create_begin');
      final pc = await createPeerConnection(_iceConfig());
      if (_pc != null) {
        try {
          await pc.close();
        } catch (_) {}
        return;
      }
      _pc = pc;
      _remoteSet = false;
      _pendingCandidates.clear();
      // 新 peer：首帧看门狗重新计时（尺寸归零，保证新流首帧会触发 _onRendererChanged）。
      _firstFrameSeen = false;
      _lastVW = 0;
      _lastVH = 0;
      _firstFrameTimer?.cancel();
      _firstFrameTimer = null;
      _diag('peer_create_ok fileOnly=$_fileOnly');
      Updater.nativeLog('[connect] peer created fileOnly=$_fileOnly');
      // 仅文件连接：不进入远程会话 UI（不显示远程画面/工具条，不隐藏底部导航）；只等 DataChannel open。
      if (!_fileOnly) _enterSessionUi();
      pc.onIceCandidate = (c) {
        final peer = _targetId;
        if (peer == null) return;
        _relay(peer, {
          'kind': 'signal',
          'msg': {
            'candidate': c.candidate ?? '',
            'sdpMid': c.sdpMid,
            'sdpMLineIndex': c.sdpMLineIndex,
          }
        });
      };
      pc.onConnectionState = (s) {
        _diag('pc_conn_state $s');
        // 1.5.8：后台被系统省电/网络切换导致连接失败/断开 → 非用户断开 → 自动重连（同设备 ID/配对码，退避，最多 3 次）
        final st = s.toString();
        final bad = st.contains('failed') || st.contains('closed') || st.contains('disconnected');
        if (bad && _sessionUi && !_userClosedSession && _autoReconnectAttempts < 3 && identical(_pc, pc)) {
          _scheduleAutoReconnect(st);
        }
      };
      pc.onIceConnectionState = (s) {
        _diag('pc_ice_state $s');
      };
      pc.onTrack = (RTCTrackEvent event) {
        try {
          _diag('onTrack kind=${event.track.kind} streams=${event.streams.length}');
          if (event.streams.isNotEmpty) {
            _remote.srcObject = event.streams[0];
            if (mounted) setState(() {});
          }
        } catch (e) {
          _diag('onTrack_err $e');
        }
      };
      pc.onDataChannel = (channel) {
        _diag('onDataChannel label=${channel.label}');
        _bindDc(channel);
      };
      final queued = List<Map<String, dynamic>>.from(_pendingSignals);
      _pendingSignals.clear();
      for (final m in queued) {
        _handleSignal(m);
      }
    } catch (e) {
      _diag('peer_create_err $e');
      _fail('创建连接失败: $e');
    }
  }

  int _answerCount = 0;

  Future<void> _handleSignal(Map<String, dynamic> msg) async {
    final pc = _pc;
    if (pc == null) {
      _pendingSignals.add(msg);
      return;
    }
    final type = msg['type'];
    try {
      if (type == 'offer') {
        final sdp = msg['sdp'];
        if (sdp is! String) return;
        if (_answerCount > 0) {
          _diag('duplicate_offer_ignored');
          return;
        }
        Updater.nativeLog('[connect] offer received len=${sdp.length}');
        _answerCount++;
        _diag('offer_received len=${sdp.length}');
        await pc.setRemoteDescription(RTCSessionDescription(sdp, 'offer'));
        _remoteSet = true;
        _drainPendingCandidates();
        // 主机 offer 带 H.265 且本机支持时：把视频编解码偏好调整为 HEVC 优先（失败不影响建链）。
        // 仅文件连接的 offer 只有 DataChannel（可能没有 m=video）：不改编解码偏好。
        if (!_fileOnly) await _preferHevcIfOffered(pc, sdp);
        final answer = await pc.createAnswer();
        await pc.setLocalDescription(answer);
        final peer = _targetId;
        if (peer != null) {
          _relay(peer, {
            'kind': 'signal',
            'msg': {'type': 'answer', 'sdp': answer.sdp}
          });
        }
        _diag('answer_sent len=${(answer.sdp ?? '').length}');
        Updater.nativeLog('[connect] answer sent');
      } else if (type == 'answer') {
        final sdp = msg['sdp'];
        if (sdp is String) {
          await pc.setRemoteDescription(RTCSessionDescription(sdp, 'answer'));
          _remoteSet = true;
          _drainPendingCandidates();
          _diag('setRemote_ok');
        }
      } else if (msg.containsKey('candidate')) {
        final cand = <String, dynamic>{
          'candidate': (msg['candidate'] ?? '').toString(),
          'sdpMid': msg['sdpMid'],
          'sdpMLineIndex': msg['sdpMLineIndex'],
        };
        if (cand['candidate'].isEmpty) return;
        if (_remoteSet) {
          _addIce(cand);
        } else {
          _pendingCandidates.add(cand);
        }
      }
    } catch (e) {
      _diag('signal_err $e');
      _fail('处理信令失败: $e');
    }
  }

  void _addIce(Map<String, dynamic> c) {
    final pc = _pc;
    if (pc == null) return;
    final sdp = (c['candidate'] ?? '').toString();
    if (sdp.isEmpty) return;
    final idx = c['sdpMLineIndex'] is int ? c['sdpMLineIndex'] as int : int.tryParse('${c['sdpMLineIndex']}');
    pc.addCandidate(RTCIceCandidate(sdp, c['sdpMid']?.toString(), idx)).catchError((e) {
      _diag('addIce_err $e');
    });
  }

  void _drainPendingCandidates() {
    if (_pendingCandidates.isEmpty) return;
    final list = List<Map<String, dynamic>>.from(_pendingCandidates);
    _pendingCandidates.clear();
    for (final c in list) {
      _addIce(c);
    }
  }

  // ------------------------------------------------------------------ 画质
  /// 当前约束下可用的画质档位（主机能力 screenW/screenH/maxW/maxH/maxFps + 模式 remote + 路由 transport）。
  List<QualityTier> _availableQualityTiersNow() {
    final all = availableQualityTiers(
      remoteMode: _qualityRemote,
      screenW: _qScreenW,
      screenH: _qScreenH,
      maxW: _qMaxW,
      maxH: _qMaxH,
      maxFps: _qMaxFps,
      transport: _transport,
    );
    return all;
  }

  void _bumpQualitySheet() {
    if (_disposed) return;
    _qualitySheetTick.value++;
  }

  /// 自动档位文案，如「自动 · 1080P 60」。
  String _autoQualityText() {
    if (_qualityUserAuto) return '自动 · $_qualityLabel';
    final rec = recommendedQualityTier(
      remoteMode: _qualityRemote,
      screenW: _qScreenW,
      screenH: _qScreenH,
      maxW: _qMaxW,
      maxH: _qMaxH,
      maxFps: _qMaxFps,
      transport: _transport,
    );
    return '自动 · ${rec?.label ?? _qualityLabel}';
  }

  /// 自动（推荐）模式：按 host caps + remote + 当前路由选档并发送 quality。
  /// 规则：remote / TURN / 路由未知 → 1080P 60（不可用时 1080P 30 → 720P 30）；
  /// 正常控制台 + LAN/P2P → 主机 ≥1440P 时 1440P 60，否则 1080P 60（都不可用时依次回退）。
  /// 仅在推荐档位与最近一次已发送档位不同时才发送，避免与 quality_state 形成死循环。
  void _syncAutoQuality() {
    if (!_connected || !_qualityUserAuto) return;
    final rec = recommendedQualityTier(
      remoteMode: _qualityRemote,
      screenW: _qScreenW,
      screenH: _qScreenH,
      maxW: _qMaxW,
      maxH: _qMaxH,
      maxFps: _qMaxFps,
      transport: _transport,
    );
    if (rec == null) return;
    if (_qualityReqW == rec.width && _qualityReqH == rec.height && _qualityReqFps == rec.fps) return;
    _diag('quality_auto rec=${rec.label} route=$_transport rdp=$_qualityRemote');
    _sendQuality(rec.fps, rec.width, rec.height);
  }

  void _pickQualityAuto() {
    _qualityUserAuto = true;
    _qualityFallbackKey = '';
    _syncAutoQuality();
    if (mounted) setState(() {});
    _bumpQualitySheet();
  }

  /// 用户点分辨率 chip：立即生效、弹层保持打开；该分辨率下无当前帧率时自动取最近合法帧率。
  void _pickQualityResolution(int width) {
    final allowed = _availableQualityTiersNow();
    final t = nearestAllowedQualityTier(allowed, desiredWidth: width, desiredFps: _qualityReqFps, keepWidth: true);
    if (t == null) return;
    _qualityUserAuto = false; // 手动选档即切到手动
    _qualityFallbackKey = '';
    _sendQuality(t.fps, t.width, t.height);
  }

  /// 用户点帧率 chip：保留帧率优先、分辨率取最近合法值；立即生效、弹层保持打开。
  void _pickQualityFps(int fps) {
    final allowed = _availableQualityTiersNow();
    final t = nearestAllowedQualityTier(allowed, desiredWidth: _qualityReqW, desiredFps: fps, keepWidth: false);
    if (t == null) return;
    _qualityUserAuto = false;
    _qualityFallbackKey = '';
    _sendQuality(t.fps, t.width, t.height);
  }

  /// 顶部「画质」按钮：在按钮下方打开/关闭画质浮层（Popover）；再点一次按钮也关闭。
  void _toggleQualityPanel() {
    setState(() {
      _showQualityPanel = !_showQualityPanel;
      if (_showQualityPanel) _showNetPanel = false;
    });
    _bumpQualitySheet();
  }

  Widget _buildQualityPanel() {
    final tiers = _availableQualityTiersNow();
    final capsKnown = _qScreenW > 0 && _qScreenH > 0 && _qMaxW > 0 && _qMaxH > 0 && _qMaxFps > 0;
    final capW = _qScreenW < _qMaxW ? _qScreenW : _qMaxW;
    final capH = _qScreenH < _qMaxH ? _qScreenH : _qMaxH;
    final rdp = _qualityRemote == true;
    final highRoute = isHighThroughputRoute(_transport);
    final routeText = _transport == '-' ? '连接方式确定中' : _transport;

    // 「分辨率」chips：720P / 1080P / 2K / 4K。超出主机屏幕/上限的直接隐藏；
    // 被模式或路由限制的置灰并显示原因（保活模式最高 1080P / 中继模式最高 1080P）。
    const resChips = <Map<String, Object>>[
      {'label': '720P', 'w': 1280, 'h': 720},
      {'label': '1080P', 'w': 1920, 'h': 1080},
      {'label': '2K', 'w': 2560, 'h': 1440},
      {'label': '4K', 'w': 3840, 'h': 2160},
    ];
    final resolutions = <QualityResolutionChoice>[];
    for (final rc in resChips) {
      final w = rc['w'] as int;
      final h = rc['h'] as int;
      if (capsKnown && (w > capW || h > capH)) continue; // 超出能力：隐藏
      final enabled = tiers.any((t) => t.width == w && t.height == h);
      String reason = '';
      if (!enabled) {
        if (!capsKnown) {
          reason = '等待能力回报';
        } else if (w > 1920) {
          reason = rdp ? '保活模式最高 1080P' : (highRoute ? '当前能力不支持' : '中继模式最高 1080P');
        } else {
          reason = '主机能力不支持';
        }
      }
      resolutions.add(QualityResolutionChoice(
        label: rc['label'] as String,
        width: w,
        height: h,
        enabled: enabled,
        selected: _qualityReqW == w,
        reason: reason,
      ));
    }

    // 「帧率」chips：30 / 60 / 120（remote / TURN 下只有 30/60，120 置灰并显示原因）。
    final fpsChoices = <QualityFpsChoice>[];
    for (final fps in const [30, 60, 120]) {
      final enabled = tiers.any((t) => t.fps == fps);
      String reason = '';
      if (!enabled) {
        if (!capsKnown) {
          reason = '等待能力回报';
        } else if (fps > 60) {
          reason = rdp ? '保活模式最高 60fps' : (highRoute ? '主机最高 $_qMaxFps fps' : '中继模式最高 60fps');
        } else {
          reason = '主机最高 $_qMaxFps fps';
        }
      }
      fpsChoices.add(QualityFpsChoice(
        fps: fps,
        enabled: enabled,
        selected: _qualityReqFps == fps,
        reason: reason,
      ));
    }

    return QualityPanelView(
      resolutions: resolutions,
      fpsChoices: fpsChoices,
      autoSelected: _qualityUserAuto,
      autoText: _autoQualityText(),
      onAuto: _pickQualityAuto,
      onResolution: _pickQualityResolution,
      onFps: _pickQualityFps,
      onClose: () => setState(() => _showQualityPanel = false),
      effectiveLine: '$_qualityW×$_qualityH · ${_qualityFps}fps · H.264 · $routeText',
      selectedTierText: qualityTierLabel(_qualityReqW, _qualityReqH, _qualityReqFps),
      autoBadge: _qualityUserAuto || _qualityAuto,
      capsLine: capsKnown ? '被控端 $_qScreenW×$_qScreenH · 上限 $capW×$capH @ $_qMaxFps fps · 路由 $routeText' : '',
    );
  }


  void _sendQuality(int fps, int w, int h) {
    if (!_connected) return;
    _sendMsg({'t': 'quality', 'fps': fps, 'width': w, 'height': h});
    _diag('quality_request ${fps}fps ${w}x$h');
    setState(() {
      // 先乐观显示请求档位；收到 quality_state 后按被控端实际生效值更新。
      _qualityLabel = qualityTierLabel(w, h, fps);
      _qualityAuto = false; // 用户手动选档（自己的上限），等被控端回 quality_state 再确认
      _qualityW = w;
      _qualityH = h;
      _qualityFps = fps;
      // 记录“当前选档”（回退判断用；与 quality_state 回报的实际生效值分开）。
      _qualityReqW = w;
      _qualityReqH = h;
      _qualityReqFps = fps;
    });
    _bumpQualitySheet();
  }

  /// 当前选档 / 实际生效值在新 caps、模式或路由下不可用时：
  /// 自动回退到允许档位中接近的较低档并重发 quality（_qualityFallbackKey 防死循环）。
  void _enforceQualityForCurrentConstraints() {
    if (!_connected) return;
    final tiers = _availableQualityTiersNow();
    if (tiers.isEmpty) return;
    final reqOk = tiers.any((t) => t.width == _qualityReqW && t.height == _qualityReqH && t.fps == _qualityReqFps);
    final actualOk = qualityWithinConstraints(
      width: _qualityW,
      height: _qualityH,
      fps: _qualityFps,
      remoteMode: _qualityRemote,
      screenW: _qScreenW,
      screenH: _qScreenH,
      maxW: _qMaxW,
      maxH: _qMaxH,
      maxFps: _qMaxFps,
      transport: _transport,
    );
    if (reqOk && actualOk) return;
    final target = pickFallbackQualityTier(tiers, currentWidth: _qualityReqW, currentFps: _qualityReqFps);
    if (target == null) return;
    String tag(int w, int h, int fps) => '${w}x$h@$fps';
    final caps = '${_qScreenW}x$_qScreenH/${_qMaxW}x$_qMaxH@$_qMaxFps';
    final reqStr = tag(_qualityReqW, _qualityReqH, _qualityReqFps);
    final actStr = tag(_qualityW, _qualityH, _qualityFps);
    final toStr = tag(target.width, target.height, target.fps);
    final key = '$_qualityRemote|${isHighThroughputRoute(_transport)}|$caps|req=$reqStr|act=$actStr|to=$toStr';
    if (_qualityFallbackKey == key) return;
    _qualityFallbackKey = key;
    _diag('quality_fallback req=$reqStr act=$actStr route=$_transport rdp=$_qualityRemote -> $toStr');
    Updater.nativeLog('[uv] quality_fallback req=$reqStr act=$actStr route=$_transport rdp=$_qualityRemote -> $toStr');
    _sendQuality(target.fps, target.width, target.height);
  }

  // ------------------------------------------------------------------ 数据通道
  void _bindDc(RTCDataChannel dc) {
    _dc = dc;
    dc.onDataChannelState = (state) {
      _diag('dc_state $state');
      if (state == RTCDataChannelState.RTCDataChannelOpen) {
        Updater.nativeLog('[connect] datachannel open fileOnly=$_fileOnly');
        if (!_connected && mounted) {
          setState(() {
            _connected = true;
            _connecting = false;
            _status = '已连接';
            _autoReconnectAttempts = 0;
            _userClosedSession = false;
          });
        }
        widget.connectingDevice?.value = null;
        widget.connectCancel?.value = null;
        if (_fileOnly) {
          // 仅文件连接：只等 DataChannel open → 直接打开文件页；不协商视频、不启动延迟探测/首帧看门狗/锁屏降级。
          _diag('file_dc_open device=$_fileDeviceName');
          _onFileOnlyDcOpen();
          return;
        }
        // 延迟探测：立即发一个带 ts 的 ping，之后每 2s 一次（替代旧的单次 {"t":"ping"}）。
        _startLatencyProbe();
        // 首帧看门狗：已连接 2.5s 没有任何视频帧 → 明确提示（必要时走锁屏降级进入），不再无限黑屏转圈。
        _startFirstFrameWatchdog();
        // 数据通道打开后的会话建立
        try {
          Helper.setSpeakerphoneOn(true);
        } catch (_) {}
        final peer = _targetId;
        if (peer != null) {
          final tr = _transport == '-' ? '' : _transport;
          _lastSavedTransport = tr;
          widget.app.addRecent(deviceId: peer, code: _codeCtl.text.trim(), transport: tr);
        }
      } else if (state == RTCDataChannelState.RTCDataChannelClosed) {
        if (_connected) _fail('数据通道已关闭');
      }
    };
    dc.onMessage = (msg) {
      if (msg.isBinary) {
        // 文件互传二进制帧（[4B tag "FSDL"/"FSUL"][4B 大端 id][≤16KB 数据]）→ 文件状态机
        try {
          _fs.onBinary(msg.binary);
        } catch (_) {}
        return;
      }
      final text = msg.text;
      Map<String, dynamic>? parsed;
      try {
        final decoded = jsonDecode(text);
        if (decoded is Map) parsed = Map<String, dynamic>.from(decoded);
      } catch (_) {}
      if (parsed == null) {
        if (text.contains('pong')) {
          _diag('pong');
          return;
        }
        _diag('text_msg $text');
        return;
      }
      final m = parsed;
      final mt = (m['t'] ?? '').toString();
      if (mt.startsWith('fs_')) {
        // 共享文件协议（fs_info / fs_list / fs_dl_* / fs_ul_* / fs_err）→ 文件状态机
        _fs.onText(m);
        return;
      }
      if (m['t'] == 'ping') {
        // 被控端反向心跳：回 pong 并原样回显 ts（方便桌面端也计算延迟）。
        _sendMsg({'t': 'pong', if (m['ts'] != null) 'ts': m['ts']});
        return;
      }
      if (m['t'] == 'cursor') {
        // 被控端不再把指针画进视频，改为发屏像素坐标：{x,y,sw,sh,v}。
        _onCursorMessage(m);
        return;
      }
      if (m['t'] == 'stats') {
        // 1.5.50：主机经数据通道主动下发的真实统计（安全桌面 / helper 主源期间用）：
        //   {"t":"stats","secure":true,"src":"helper","fps":29.5,"kbps":547,"frames":1234,"bytes":89123}
        //   退出安全桌面：{"t":"stats","secure":false}
        _onStatsMessage(m);
        return;
      }
      if (m['t'] == 'no_screen') {
        // 已连接后 2s 无首帧等场景：被控端通过数据通道回报 {t:"no_screen", msg:"..."}，按 no_screen 处理。
        unawaited(_onPeerNoScreen(source: 'dc', peerMsg: (m['msg'] ?? '').toString()));
        return;
      }
      if (m['t'] == 'pong') {
        // {t:"pong", ts:<原样回显>} → RTT = now - ts；
        // 不回显 ts 的旧被控端（HostEngine 目前回 {"t":"pong"}）用最近发送的 ts 兜底。
        _onLatencyPong(m);
        return;
      }
      // 1.5.3：屏幕开关类旧消息（功能已移除）直接忽略，无处理分支。
      if (m['t'] == 'win_list') {
        // 1.5.3 窗口渲染：主机窗口列表（打开侧栏发 win_get 后 ~1s/变化时推）
        _onWinListMsg(m);
        return;
      }
      if (m['t'] == 'win_state') {
        // 1.5.3 窗口渲染：当前窗口/模式状态（active + mode window/rect/full + min）
        _onWinStateMsg(m);
        return;
      }
      if (m['t'] == 'region_state') {
        // 主机对 {t:"region"} 的回报：active=false 表示已回全屏（隐藏徽标）。
        final st = parseRegionState(m);
        if (st != null) {
          _diag('region_state active=${st.active} x=${st.x} y=${st.y} ${st.w}x${st.h}');
          if (mounted) {
            setState(() {
              _region = st;
              if (!st.active) _regionSelecting = false;
              if (st.active) {
                _zoom = 1.0;
                _pan = Offset.zero;
              }
            });
          }
        }
        return;
      }
      if (m['t'] == 'quality_state') {
        final w = _qualityInt(m['width']);
        final h = _qualityInt(m['height']);
        final fps = _qualityInt(m['fps']);
        final remote = m['remote'] == true;
        final auto = m['auto'] == true; // 被控端弱网自动降档中（实际生效档位）
        final label = qualityTierLabel(w, h, fps);
        final hasValues = w > 0 && h > 0 && fps > 0;
        // 画质能力与路由相关字段（新协议）；旧被控端缺字段时为 0 → 按保守档位显示。
        final sw = _qualityInt(m['screenW']);
        final sh = _qualityInt(m['screenH']);
        final mw = _qualityInt(m['maxW']);
        final mh = _qualityInt(m['maxH']);
        final mfps = _qualityInt(m['maxFps']);
        // 被控端编码器：zero（零拷贝，冷启动首帧 4~12s → 首帧看门狗 15s）/ injector / native（2.5s）。
        final enc = (m['encoder'] ?? '').toString().trim();
        final encChanged = enc != _encoder || !_qualityStateSeen;
        _qualityStateSeen = true;
        _encoder = enc;
        _diag('quality_state w=$w h=$h fps=$fps remote=$remote auto=$auto label=$label screen=${sw}x$sh max=${mw}x$mh maxFps=$mfps tier=${m['tier']} backend=${m['backend']} encoder=${enc.isEmpty ? 'unknown' : enc}');
        if (mounted) {
          setState(() {
            _qualityRemote = remote;
            _qualityLabel = label;
            _qualityAuto = auto;
            if (hasValues) {
              _qualityW = w;
              _qualityH = h;
              _qualityFps = fps;
            }
            _qScreenW = sw;
            _qScreenH = sh;
            _qMaxW = mw;
            _qMaxH = mh;
            _qMaxFps = mfps;
          });
        }
        // 当前选档或实际生效值在新 caps / 模式 / 路由下不可用 → 自动回退并重发 quality；
        // 自动模式下再按最新 caps/路由校正推荐档位（弹层保持打开时实时刷新）。
        _enforceQualityForCurrentConstraints();
        _syncAutoQuality();
        _bumpQualitySheet();
        // encoder 变化（或首次得知）：打 encoder/first_frame_timeout 日志并重排首帧看门狗。
        if (encChanged) _onEncoderUpdated();
      } else {
        _diag('text_msg $text');
      }
    };
  }

  // ------------------------------------------------------------------ 延迟显示（DataChannel RTT，每 2s 探测）
  void _startLatencyProbe() {
    _latencyTimer?.cancel();
    _pendingPing = false;
    _latencyLogged = false;
    if (mounted) {
      setState(() {
        _rttMs = null;
        _jitterMs = null;
        _lossPct = null;
      });
    }
    _sendLatencyPing();
    _latencyTimer = Timer.periodic(const Duration(seconds: 2), (_) => _sendLatencyPing());
  }

  void _sendLatencyPing() {
    if (!_connected || _dc == null) return;
    final ts = DateTime.now().millisecondsSinceEpoch;
    _lastPingSentTs = ts;
    _pendingPing = true;
    _sendMsg({'t': 'ping', 'ts': ts});
  }

  void _onLatencyPong(Map<String, dynamic> m) {
    final now = DateTime.now().millisecondsSinceEpoch;
    int? sentTs;
    final echo = m['ts'];
    if (echo is num) {
      sentTs = echo.toInt();
    } else if (echo is String) {
      sentTs = int.tryParse(echo);
    }
    // 兼容不回显 ts 的旧版被控端：用最近一次发出的 ping 时间戳。
    if (sentTs == null && _pendingPing) sentTs = _lastPingSentTs;
    _pendingPing = false;
    if (sentTs == null) return;
    final rtt = now - sentTs;
    if (rtt < 0 || rtt > 30000) return;
    final prev = _rttMs;
    final next = smoothRtt(prev, rtt);
    if (!_latencyLogged) {
      _latencyLogged = true;
      _diag('latency_first ${rtt}ms');
    }
    if (mounted) setState(() => _rttMs = next);
  }

  String _latencyLabel() => latencyText(_rttMs);

  /// 1.5.50：视频左上角小字「60 fps · 9 ms · 0.0%」；fps 用 _displayFps（安全桌面期间为主机下发值），
  /// 延迟/丢包保持本地实测（_rttMs / _lossPct）；未测到显示 --。
  String _fpsLatencyOverlayText() {
    final f = _displayFps;
    final fps = f == null ? '--' : '${f.round()} fps';
    final ms = _rttMs == null ? '-- ms' : '${_rttMs!.round()} ms';
    final loss = _lossPct == null ? '--' : '${_lossPct!.toStringAsFixed(1)}%';
    return '$fps · $ms · $loss';
  }

  /// 顶部画质 chip / 弹层显示：自动降档时带「自动 · 」前缀（如「自动 · 720P 30」）。
  String _qualityDisplayLabel() => qualityDisplayLabel(_qualityLabel, _qualityUserAuto || _qualityAuto);

  double _toDoubleField(dynamic v) => v is num ? v.toDouble() : double.tryParse('${v ?? ''}') ?? 0;

  /// 1.5.50：主机下发真实统计（data channel）。{"t":"stats","secure":true,"src":"helper","fps":29.5,"kbps":547,...}
  /// 退出：{"t":"stats","secure":false}。
  /// secure==true → 记 _secureStatsActive=true、_secureStatsFps=fps、_secureStatsMbps=kbps/1000.0（kbps 是千比特每秒）；
  /// secure==false → _secureStatsActive=false 并清空主机值，显示回到本地 WebRTC 实测。setState 触发界面刷新。
  void _onStatsMessage(Map<String, dynamic> m) {
    final rawSecure = m['secure'];
    final secure = rawSecure == true || rawSecure == 1 || rawSecure == 'true' || rawSecure == '1';
    if (!secure) {
      // 退出安全桌面：主机明确告知 secure=false；即使当前未激活也安全忽略
      if (!_secureStatsActive && _secureStatsFps == null && _secureStatsMbps == null) return;
      if (!mounted) return;
      setState(() {
        _secureStatsActive = false;
        _secureStatsFps = null;
        _secureStatsMbps = null;
      });
      return;
    }
    double? numField(Object? v) {
      if (v is num) return v.toDouble();
      if (v is String) return double.tryParse(v.trim());
      return null;
    }

    final fps = numField(m['fps']);
    final kbps = numField(m['kbps']);
    if (!mounted) return;
    setState(() {
      _secureStatsActive = true;
      if (fps != null && fps.isFinite && fps >= 0) _secureStatsFps = fps;
      // kbps = 千比特每秒 → Mbps = kbps / 1000
      if (kbps != null && kbps.isFinite && kbps >= 0) _secureStatsMbps = kbps / 1000.0;
    });
    _diag('stats secure=true fps=$fps kbps=$kbps');
  }

  /// 1.5.50：显示用实际帧率 / 码率（Mbps）：安全桌面（helper 主源）期间取主机下发的真实值，其余取本地 WebRTC 实测。
  /// 本地 _pollStats 的赋值照常更新，只是不覆盖这里的显示取值。
  double? get _displayFps => _secureStatsActive ? _secureStatsFps : _fpsValue;
  double? get _displayMbps => _secureStatsActive ? _secureStatsMbps : _mbps;

  /// 1.5.50：显示用「实际 fps」文本（遥测/spec）：secure 期间用主机 fps（1 位小数），其余沿用本地 _fpsText。
  String get _displayFpsText {
    if (_secureStatsActive && _secureStatsFps != null) return '${_secureStatsFps!.toStringAsFixed(1)}fps';
    return _fpsText;
  }

  /// 被控端鼠标指针：x,y 为屏像素，sw/sh 为屏宽高 → nx=x/sw, ny=y/sh（0..1）。
  /// v=false 隐藏；位置未变不触发重绘。
  void _onCursorMessage(Map<String, dynamic> m) {
    final rawVisible = m['v'];
    final visible = !(rawVisible == false || rawVisible == 0 || rawVisible == 'false');
    if (!visible) {
      if (_cursor.value.visible) _cursor.value = const _CursorState();
      return;
    }
    final sw = _toDoubleField(m['sw']);
    final sh = _toDoubleField(m['sh']);
    if (sw <= 0 || sh <= 0) return;
    final nx = (_toDoubleField(m['x']) / sw).clamp(0.0, 1.0).toDouble();
    final ny = (_toDoubleField(m['y']) / sh).clamp(0.0, 1.0).toDouble();
    final cur = _cursor.value;
    if (cur.visible && (cur.nx - nx).abs() < 0.0005 && (cur.ny - ny).abs() < 0.0005) return;
    _cursor.value = _CursorState(nx: nx, ny: ny, visible: true);
  }

  void _stopLatencyProbe() {
    _latencyTimer?.cancel();
    _latencyTimer = null;
    _pendingPing = false;
    _lastPingSentTs = null;
    _latencyLogged = false;
    _rttMs = null;
    _jitterMs = null;
    _lossPct = null;
  }

  // ------------------------------------------------------------------ 鼠标移动节流（≥16ms 一点，尾部补发）
  void _queueMove(Offset local) {
    final p = _toNorm(local);
    if (p == null) return;
    final now = DateTime.now().millisecondsSinceEpoch;
    final elapsed = now - _lastMoveSentMs;
    if (elapsed >= 16 && _moveSendTimer == null) {
      _lastMoveSentMs = now;
      _sendMove(p.dx, p.dy);
      return;
    }
    _pendingMoveNorm = p;
    _moveSendTimer ??= Timer(Duration(milliseconds: elapsed >= 16 ? 1 : 16 - elapsed), () {
      _moveSendTimer = null;
      final pp = _pendingMoveNorm;
      _pendingMoveNorm = null;
      if (pp == null || _disposed) return;
      _lastMoveSentMs = DateTime.now().millisecondsSinceEpoch;
      _sendMove(pp.dx, pp.dy);
    });
  }

  /// 发送点击/抬起前，把节流期间积压的最后一个点补发出去，保证位置不落后。
  void _flushPendingMove() {
    final timer = _moveSendTimer;
    _moveSendTimer = null;
    timer?.cancel();
    final pp = _pendingMoveNorm;
    _pendingMoveNorm = null;
    if (pp != null) {
      _lastMoveSentMs = DateTime.now().millisecondsSinceEpoch;
      _sendMove(pp.dx, pp.dy);
    }
  }

  void _cancelPendingMove() {
    _moveSendTimer?.cancel();
    _moveSendTimer = null;
    _pendingMoveNorm = null;
  }

  // ------------------------------------------------------------------ 锁屏降级进入（自动 RDP）
  Future<Map<String, dynamic>> _signalJson(String method, String path, [Map<String, dynamic>? body]) {
    return AppState.httpJson(widget.app.signalBase, method, path, body: body);
  }

  void _onKeepSwitch(bool on) {
    setState(() => _keepExpanded = on);
  }

  /// 仅当本次连接中自动启动过“锁屏降级进入”时，在断开/失败/退出时停止 keepalive。
  void _stopAutoKeepIfNeeded() {
    if (!_keepAutoStarted) return;
    _keepAutoStarted = false;
    _keepFallbackActive = false;
    _diag('keepalive_auto_stop');
    unawaited(_postKeepStop());
  }

  Future<void> _postKeepStop() async {
    try {
      await _signalJson('POST', '/signal/keepalive/stop', {'owner': _myId});
      _diag('keepalive_stop_ok');
    } catch (e) {
      _diag('keepalive_stop_err $e');
    }
  }

  bool _isCurrentConnect(int seq) => !_disposed && _connecting && seq == _connectSeq && _targetId != null;

  /// 降级进入过程中被断开/被新连接取代：补发一次 stop，避免残留后台上行。
  void _abortStaleFallback() {
    _keepFallbackActive = false;
    _keepAutoStarted = false;
    _diag('keepalive_fallback_aborted');
    unawaited(_postKeepStop());
  }

  /// 统一的 no_screen 处理入口：
  ///  · 连接前被拒（reject reason=no_screen）→ 直接走锁屏降级进入（不满足条件时给出中文指引并失败）；
  ///  · 已连接/已有 peer（WebRTC 无首帧 或 数据通道 {"t":"no_screen"}）→ 显示“没收到画面”提示，
  ///    满足条件则走锁屏降级进入（每次连接只触发一次），否则留在会话页给出提示与重试/断开。
  Future<void> _onPeerNoScreen({required String source, String? peerMsg}) async {
    if (_disposed || _targetId == null) return;
    _diag('no_screen source=$source msg=${peerMsg ?? ''}');
    if (_keepFallbackActive) return; // 已在降级流程中
    final connectedOrPeer = _pc != null || _connected;
    if (!connectedOrPeer) {
      // 连接前被拒：仍在“发起配对”阶段，交给统一降级入口。
      await _triggerLockScreenFallback(source);
      return;
    }
    final canFallback = canAutoEnterOnLockScreen(
      enabled: _keepExpanded,
      user: _keepUserCtl.text,
      password: _keepPassCtl.text,
    );
    final alreadyTried = _keepAutoStarted;
    final action = decideNoScreenAction(canFallback: canFallback, alreadyTried: alreadyTried);
    if (mounted) {
      setState(() {
        _noFrameWarning = true;
        _status = '对方已连接，但还没收到画面（可能已锁屏或会话已断开）';
        _statusDetail = switch (action) {
          NoScreenAction.alreadyTried => '已尝试过“锁屏降级进入”但仍未收到画面，请检查电脑端后点“重试”',
          NoScreenAction.fallback => '正在尝试“锁屏降级进入”，请稍候…',
          NoScreenAction.guidance => (peerMsg != null && peerMsg.isNotEmpty)
              ? peerMsg
              : '请在首页“连接到设备”旁开启“锁屏降级进入”并填写 Windows 账号密码后重试',
        };
      });
    }
    if (action != NoScreenAction.fallback) return;
    await Future<void>.delayed(const Duration(milliseconds: 600));
    if (_disposed || _firstFrameSeen || _pc == null) return;
    await _triggerLockScreenFallback(source);
  }

  /// 锁屏降级进入：开关开着且 Windows 账号密码已填 → 自动 POST keepalive/start，
  /// 轮询 GET keepalive/status?owner=... 直到 running（超时 40s），然后自动重新发起 connect。
  /// 每次连接只允许触发一次（_keepAutoStarted）；所有失败/超时都给出中文原因并结束流程。
  Future<void> _triggerLockScreenFallback(String source) async {
    if (_disposed) return;
    final peer = _targetId;
    if (peer == null) return;
    if (_keepFallbackActive) return;
    final connectedOrPeer = _pc != null || _connected;
    final enabled = _keepExpanded;
    final user = _keepUserCtl.text.trim();
    final pass = _keepPassCtl.text;
    final canFallback = canAutoEnterOnLockScreen(enabled: enabled, user: user, password: pass);

    if (_keepAutoStarted) {
      // 已经自动降级过一次：不再循环，只给提示。
      _diag('lock_fallback_skip already_tried source=$source');
      if (connectedOrPeer) {
        if (mounted) {
          setState(() {
            _noFrameWarning = true;
            _status = '对方已连接，但还没收到画面（可能已锁屏或会话已断开）';
            _statusDetail = '已尝试过“锁屏降级进入”但仍未收到画面，请检查电脑端后点“重试”';
          });
        }
      } else {
        _fail('已尝试过“锁屏降级进入”，但仍无法进入桌面，请检查电脑端后重试');
      }
      return;
    }
    if (!canFallback) {
      _diag('lock_fallback_skipped source=$source enabled=$enabled hasUser=${user.isNotEmpty} hasPass=${pass.isNotEmpty}');
      if (connectedOrPeer) {
        if (mounted) {
          setState(() {
            _noFrameWarning = true;
            _status = '对方已连接，但还没收到画面（可能已锁屏或会话已断开）';
            _statusDetail = '请在首页“连接到设备”旁开启“锁屏降级进入”并填写 Windows 账号密码后重试';
          });
        }
      } else {
        _fail(enabled
            ? '检测到电脑锁屏：请在“连接到设备”旁填好“锁屏降级进入”的 Windows 用户名和密码后再连接'
            : '检测到电脑锁屏：请在“连接到设备”旁开启“锁屏降级进入”并填写 Windows 账号密码后再连接');
      }
      return;
    }

    if (connectedOrPeer) {
      // 已连接但没收到画面：先拆掉当前 WebRTC（保留 _targetId / 配对码），
      // 继续留在会话页显示降级进度（不再是黑屏转圈）。
      _disposePeer();
      _firstFrameTimer?.cancel();
      _firstFrameTimer = null;
      _connected = false;
      _connecting = true;
      _enterSessionUi();
    }
    _keepFallbackActive = true;
    _keepAutoStarted = true; // 先置位：启动失败/被中断时同样会补发 stop
    _noFrameWarning = false;
    final seq = ++_connectSeq; // 让之前的 15s/20s 超时定时器失效，由本流程的 40s 超时接管
    if (mounted) {
      setState(() {
        _status = '检测到电脑锁屏，正在降级进入…';
        _statusDetail = '正在向电脑请求启动 RDP 会话…';
      });
    }
    _diag('keepalive_auto_start peer=$peer source=$source');
    try {
      final r = await _signalJson('POST', '/signal/keepalive/start', {
        'owner': _myId,
        'user': user,
        'password': pass,
        'width': 1920,
        'height': 1080,
      });
      _diag('keepalive_start_resp $r');
    } catch (e) {
      _diag('keepalive_start_err $e');
      if (!_isCurrentConnect(seq)) {
        _abortStaleFallback();
        return;
      }
      _fail('降级进入失败：无法启动 RDP 会话（$e）');
      return;
    }
    if (mounted) setState(() => _statusDetail = 'RDP 会话启动中…');
    // 轮询 keepalive 状态，直到 running（失败/停止给出中文原因），超时约 40s。
    final deadline = DateTime.now().add(const Duration(seconds: 40));
    final startedAt = DateTime.now();
    while (true) {
      if (_disposed || !_isCurrentConnect(seq)) {
        _abortStaleFallback();
        return;
      }
      try {
        final s = await _signalJson('GET', '/signal/keepalive/status?owner=$_myId');
        final state = (s['state'] ?? '').toString();
        final msg = (s['message'] ?? '').toString();
        _diag('keepalive_poll state=$state');
        final poll = interpretKeepAliveState(state);
        if (poll == KeepAlivePollState.running) {
          _diag('keepalive_running w=${s['width']} h=${s['height']}');
          _keepFallbackActive = false;
          if (mounted) {
            setState(() {
              _status = '检测到电脑锁屏，正在降级进入…';
              _statusDetail = 'RDP 会话已就绪，正在重新连接…';
            });
          }
          _connect(afterFallback: true); // 自动重新发起 connect；成功后直接进入远程会话
          return;
        }
        if (poll == KeepAlivePollState.failed) {
          _diag('keepalive_failed $msg');
          _fail('降级进入失败：${msg.isEmpty ? 'RDP 会话启动失败' : msg}');
          return;
        }
        if (poll == KeepAlivePollState.stopped) {
          _diag('keepalive_stopped_unexpected');
          _fail('降级进入失败：RDP 会话已停止（未就绪）');
          return;
        }
        final waited = DateTime.now().difference(startedAt).inSeconds;
        if (mounted) setState(() => _statusDetail = 'RDP 会话启动中（已等待 $waited 秒）…');
      } catch (e) {
        // 状态查询失败：提示并停止重试循环（不再无限等待）。
        _diag('keepalive_poll_err $e');
        _fail('降级进入失败：查询 RDP 会话状态失败（$e）');
        return;
      }
      if (DateTime.now().isAfter(deadline)) {
        _diag('keepalive_timeout');
        _fail('降级进入超时（40 秒内 RDP 会话未就绪），请检查 Windows 账号密码或电脑网络');
        return;
      }
      await Future<void>.delayed(const Duration(milliseconds: 1200));
    }
  }

  /// 会话页“没收到画面”提示里的「重试」：断开当前 peer 后对同一目标重新发起配对。
  void _retryConnection() {
    final peer = _targetId;
    final code = _codeCtl.text.trim();
    if (peer == null || !RegExp(r'^\d{6,12}$').hasMatch(peer) || code.isEmpty) {
      _disconnect();
      return;
    }
    _relay(peer, {'kind': 'bye'});
    _disposePeer();
    _firstFrameTimer?.cancel();
    _firstFrameTimer = null;
    _noFrameWarning = false;
    _firstFrameSeen = false;
    _statusDetail = '';
    if (!mounted) return;
    setState(() {
      _connecting = true;
      _connected = false;
      _targetId = peer;
      _status = '正在向 $peer 再次发起配对…';
      _transport = '-';
      _lanDetected = false;
    });
    _enterSessionUi();
    _connect();
  }

  // ------------------------------------------------------------------ 渲染指定窗口（1.5.3）

  /// 当前是否处于窗口模式（主机只发所选窗口画面）：win_state active 且 id≠0 且 mode 为 window/rect。
  bool get _winModeActive => winStateIsWindowMode(_winState);

  /// 打开「对方打开的窗口」侧栏：发 win_get 请求列表（之后主机每 ~1s/变化推 win_list）；1.5s 无响应 → 旧主机提示。
  void _openWindowPanel() {
    if (!_connected || _dc == null) {
      showYYToast(context, '尚未连接，无法获取窗口列表', error: true);
      return;
    }
    _winListTimer?.cancel();
    setState(() {
      _winPanelOpen = true;
      _winListLoading = true;
      _winListGot = false;
      _winListUnsupported = false;
      _winQuery = '';
    });
    _sendMsg(winGetMessage());
    _diag('win_get sent');
    Updater.nativeLog('[win] win_get sent');
    _winListTimer = Timer(kWinListTimeout, () {
      if (!mounted || !_winPanelOpen || _winListGot) return;
      setState(() {
        _winListLoading = false;
        _winListUnsupported = true;
      });
      _diag('win_list timeout → 旧主机不支持窗口渲染');
      Updater.nativeLog('[win] win_list timeout (old host)');
    });
  }

  void _closeWindowPanel() {
    _winListTimer?.cancel();
    _winListTimer = null;
    if (!mounted) return;
    setState(() => _winPanelOpen = false);
  }

  /// 主机推 win_list：更新窗口列表（侧栏打开时实时刷新；选中高亮由 win_state.id 判断）。
  void _onWinListMsg(Map<String, dynamic> m) {
    final parsed = parseWinList(m);
    if (parsed == null) return;
    _winListTimer?.cancel();
    _winListTimer = null;
    if (!mounted) return;
    setState(() {
      _wins = parsed.wins;
      _winListGot = true;
      _winListLoading = false;
      _winListUnsupported = false;
    });
    _diag('win_list n=${parsed.wins.length}');
  }

  /// 主机推 win_state：窗口模式徽标/整屏按钮/最小化提示；进入窗口模式时退出区域模式（互斥）。
  void _onWinStateMsg(Map<String, dynamic> m) {
    final ws = parseWinState(m);
    if (ws == null) return;
    _diag('win_state id=${ws.id} mode=${ws.mode} active=${ws.active} min=${ws.min} title=${ws.title}');
    Updater.nativeLog('[win] win_state id=${ws.id} mode=${ws.mode} active=${ws.active} min=${ws.min}');
    if (!mounted) return;
    final becameWindow = winStateIsWindowMode(ws);
    if (becameWindow && _region.active) {
      // 主机按窗口矩形映射触摸；若本地还在区域模式 → 发全屏 region 清掉（主机收到 region 会清窗口态）
      _fullscreenRegion();
    }
    setState(() {
      _winState = ws;
      if (becameWindow) _regionSelecting = false;
    });
  }

  /// 选一个窗口：发 win_select{id}；与区域模式互斥（active 先发全屏 region 清掉）；最小化窗口不可选。
  void _selectWindow(WinInfo w) {
    if (w.min) {
      showYYToast(context, '窗口已最小化，无法预览');
      return;
    }
    if (_region.active) _fullscreenRegion();
    _regionSelecting = false;
    _winListTimer?.cancel();
    _winListTimer = null;
    setState(() => _winPanelOpen = false);
    _sendMsg(winSelectMessage(w.id));
    _diag('win_select id=${w.id}');
    Updater.nativeLog('[win] win_select id=${w.id}');
  }

  /// 回整屏：发 win_select{id:0}（主机恢复整屏画面；窗口状态由主机 win_state(mode:"full") 确认）。
  void _selectFullWindow() {
    _sendMsg(winSelectMessage(0));
    _diag('win_select full(0)');
    Updater.nativeLog('[win] win_select id=0 (整屏)');
    _winListTimer?.cancel();
    _winListTimer = null;
    if (!mounted) return;
    setState(() {
      _winState = null;
      _winPanelOpen = false;
    });
  }

  /// 退出会话/断开：清窗口抽屉与窗口模式状态（主机侧断开自动回整屏）。
  void _resetWinState() {
    _winListTimer?.cancel();
    _winListTimer = null;
    _winPanelOpen = false;
    _winListLoading = false;
    _winListGot = false;
    _winListUnsupported = false;
    _wins = [];
    _winQuery = '';
    _winState = null;
  }

  // ------------------------------------------------------------------ 游戏模式 + 虚拟按键（1.5.1）

  /// 会话内临时开关（工具条「游戏」按钮）；默认每次连上都开，断开重连由 _enterSessionUi 复位为开。
  void _setGameMode(bool on) {
    // 1.5.50：退出游戏模式前先松开摇杆按住的方向，避免远端键卡住
    if (!on) _releaseGameJoyKeys();
    setState(() {
      _gameMode = on;
      if (!on) {
        _gameEditing = false;
        _gameSelId = null;
      }
    });
    debugPrint('[game] mode=$on');
  }

  void _sendGameKeyDown(int vk) => _sendKey(vk, true);
  void _sendGameKeyUp(int vk) => _sendKey(vk, false);

  // ---------------- 1.5.50：摇杆默认布局（左摇杆 → W/A/S/D 方向键；松手回中并补发 up） ----------------
  static const Map<String, int> _gameJoyVk = {'W': vkW, 'A': vkA, 'S': vkS, 'D': vkD};

  /// 摇杆向量变化：先 Up 离开的旧方向、再 Down 新增方向（避免粘键）；死区内 → 全部 up（松手回中）。
  void _onGameJoyVector(Offset v) {
    if (!_gameMode || _gameEditing) return;
    final dirs = joystickDirections(v);
    final released = _gameJoyDirs.where((d) => !dirs.contains(d)).toList();
    for (final d in released) {
      _gameJoyDirs.remove(d);
      _sendGameKeyUp(_gameJoyVk[d]!);
    }
    for (final d in dirs) {
      if (_gameJoyDirs.add(d)) _sendGameKeyDown(_gameJoyVk[d]!);
    }
  }

  /// 摇杆当前按住的全部方向补发 up（退出游戏模式/进入布局编辑/断开会话前调用）。
  void _releaseGameJoyKeys() {
    if (_gameJoyDirs.isEmpty) return;
    for (final d in _gameJoyDirs) {
      _sendGameKeyUp(_gameJoyVk[d]!);
    }
    _gameJoyDirs.clear();
  }

  // ---------------- 1.5.4 画面内布局编辑（所见即所得；不发键；归一化位置持久化） ----------------

  Future<void> _persistGameLayout() async {
    // 1.5.50：默认态不写 yy_game_buttons（保持 key 不存在 = 默认布局）；自定义态才写入（含清空后的空数组）
    if (_gameCustom) {
      await saveGameButtons(widget.app.prefs, _gameButtons);
    } else {
      await clearGameButtons(widget.app.prefs);
    }
    await saveGameWasdSize(widget.app.prefs, _gameWasdSize);
    try {
      final sp = widget.app.prefs;
      await sp?.setString('yy_game_wasd_pos', encodeWasdPositions(_wasdPos));
      await sp?.setString(kPrefGamePresets, encodeGamePresets(_gamePresets));
      await sp?.setString(kPrefGamePresetCurrent, _gamePresetName);
      await saveGameJoystickSize(widget.app.prefs, _gameJoySize);
      await saveGameJoystickOpacity(widget.app.prefs, _gameJoyOpacity);
    } catch (_) {}
  }

  /// 1.5.50：当前生效的按钮列表（自定义态 = yy_game_buttons；默认态 = 默认 A/B/X 三圆键，按当前区域/安全区计算）。
  List<GameButton> _effectiveGameButtons() {
    if (_gameCustom || _gameEditing) return _gameButtons;
    return _defaultGameLayoutFor(MediaQuery.of(context).size)
        .buttons
        .map((b) => GameButton(label: b.label, vk: b.vk, size: b.size, nx: b.nx, ny: b.ny))
        .toList();
  }

  /// 当前布局快照（WASD 大小/位置 + 生效按钮：默认态把 A/B/X 一起保存，规范 6 节）。
  GameLayoutPreset _currentLayoutSnapshot(String name) => GameLayoutPreset(
        name: name,
        buttons: _effectiveGameButtons().map((b) => GameButton(label: b.label, vk: b.vk, size: b.size, nx: b.nx, ny: b.ny)).toList(),
        wasdSize: _gameWasdSize,
        wasdPos: Map<String, Offset>.from(_wasdPos),
      );

  /// 另存为预设：空名字自动「预设 N」；重名覆盖该预设；设当前预设名并持久化。
  void _saveGamePreset(String rawName) {
    final name = saveGamePresetInto(_gamePresets, _currentLayoutSnapshot(rawName), rawName);
    setState(() => _gamePresetName = name);
    unawaited(_persistGameLayout());
    Updater.nativeLog('[game] preset saved name=$name');
  }

  /// 覆盖当前预设（无当前预设则新存一个）。
  void _overwriteGamePreset() {
    if (_gamePresetName.isEmpty) {
      _saveGamePreset('');
      return;
    }
    _saveGamePreset(_gamePresetName);
  }

  /// 套用预设：按钮位置/大小/标签/键值 + WASD 大小/位置全部替换，立即生效（编辑模式和退出后游戏模式都用这套）。
  void _applyGamePreset(String name) {
    final idx = _gamePresets.indexWhere((p) => p.name == name);
    if (idx < 0) return;
    final p = _gamePresets[idx];
    setState(() {
      _gameButtons = p.buttons.map((b) => GameButton(label: b.label, vk: b.vk, size: b.size, nx: b.nx, ny: b.ny)).toList();
      _gameWasdSize = p.wasdSize;
      _wasdPos = Map<String, Offset>.from(p.wasdPos);
      _gamePresetName = p.name;
      _gameSelId = null;
      _gameCustom = true; // 规范 6 节：套用预设 → 写入 yy_game_buttons，进入自定义态
    });
    unawaited(_persistGameLayout());
    Updater.nativeLog('[game] preset applied name=$name');
  }

  void _renameGamePreset(String oldName, String rawNew) {
    final nn = renameGamePreset(_gamePresets, oldName, rawNew);
    if (nn == oldName) {
      if (rawNew.trim().isEmpty) {
        showYYToast(context, '预设名不能为空');
      } else if (rawNew.trim() != oldName) {
        showYYToast(context, '已有同名预设', error: true);
      }
      return;
    }
    setState(() {
      if (_gamePresetName == oldName) _gamePresetName = nn;
    });
    unawaited(_persistGameLayout());
  }

  void _deleteGamePreset(String name) {
    setState(() {
      _gamePresets = List<GameLayoutPreset>.from(_gamePresets)..removeWhere((p) => p.name == name);
      if (_gamePresetName == name) _gamePresetName = '';
    });
    unawaited(_persistGameLayout());
  }

  /// 1.5.50：默认布局几何（规范 4 节）。安全区内边距叠加在 24/28 边距之上；竖屏以视频区之下的控制区为上边界。
  ({Offset joystick, double joystickSize, List<GameButton> buttons}) _defaultGameLayoutFor(Size area) {
    final landscape = _isLandscapeNow();
    var padTop = this.padTop();
    final padBottom = this.padBottom();
    final padding = MediaQuery.of(context).padding;
    if (!landscape && _gameMode) {
      final g = _gameGeom();
      if (g.portrait && g.h > 0) {
        final top = g.top + g.h;
        if (top > 0 && top < area.height) padTop = top; // 竖屏：控制区从视频区底部开始
      }
    } else if (landscape) {
      // 横屏：坐标区从顶栏下方开始（规范 4.1「状态栏下方会话画面区域」）→ 默认 A 键不被顶栏遮挡
      padTop = sessionOverlayTop(padTop: padTop, collapsed: _barCollapsed, expandedBarHeight: _topBarH);
    }
    return defaultGameLayout(
      area: area,
      landscape: landscape,
      joystickSize: _gameJoySize,
      padTop: padTop,
      padBottom: padBottom,
      padLeft: padding.left,
      padRight: padding.right,
    );
  }

  /// 1.5.50：当前生效的按钮落位（自定义态/编辑中 = _gameButtons；默认态 = 默认 A/B/X 三圆键）。
  List<GameButtonPlacement> _activeGamePlacements(Size area) {
    final landscape = _isLandscapeNow();
    final btns = (_gameCustom || _gameEditing) ? _gameButtons : _defaultGameLayoutFor(area).buttons;
    return resolveCustomGameButtons(area: area, landscape: landscape, custom: btns);
  }

  /// 进入布局编辑模式：不弹对话框、不盖整屏遮罩，视频照常可见；按钮只可拖动/缩放/选中，绝不发键。
  void _enterGameEdit() {
    if (!_gameMode || _gameEditing) return;
    _releaseGameJoyKeys();
    // 快照要在补默认三键之前取：默认态取消编辑 → 恢复 (custom=false, 空列表) → 仍渲染默认三圆键
    _editSnapButtons = _gameButtons.map((b) => GameButton(label: b.label, vk: b.vk, size: b.size, nx: b.nx, ny: b.ny)).toList();
    _editSnapWasd = Map<String, Offset>.from(_wasdPos);
    _editSnapWasdSize = _gameWasdSize;
    _editSnapCustom = _gameCustom;
    _gameResetInEdit = false;
    // 1.5.50：默认态首次进入编辑 → 把当前生效的默认 A/B/X 落成可拖拽按钮（不写盘；保存时转入自定义态）
    if (!_gameCustom) {
      _gameButtons = _effectiveGameButtons();
    }
    setState(() {
      _gameEditing = true;
      _gameSelId = null;
    });
    debugPrint('[game] enter layout edit');
    Updater.nativeLog('[game] enter layout edit');
  }

  /// 退出布局编辑：完成=保存（归一化位置/大小 → SharedPreferences）；取消=恢复进入前快照。
  void _exitGameEdit({required bool save}) {
    if (!_gameEditing) return;
    if (!save) {
      _gameButtons = _editSnapButtons;
      _wasdPos = _editSnapWasd;
      _gameWasdSize = _editSnapWasdSize;
    }
    setState(() {
      _gameEditing = false;
      _gameSelId = null;
      _gameDragging = false;
      // 1.5.50：编辑保存 → 生效列表（含默认 A/B/X）写入 yy_game_buttons，转入自定义态（清空也保持空数组）；
      // 编辑中点了「恢复默认布局」后保存 → 回默认态（清除 yy_game_buttons）；取消 → 恢复进入前自定义态。
      _gameCustom = save ? !_gameResetInEdit : _editSnapCustom;
      _gameResetInEdit = false;
    });
    unawaited(_persistGameLayout()); // 保存/取消都落盘：取消时把进入前快照（含自定义态/预设/摇杆参数）写回
    Updater.nativeLog('[game] exit layout edit save=$save');
  }

  /// 1.5.50：恢复默认布局（规范 6 节）——清空 yy_game_buttons（key 移除 → 默认态）、摇杆 150/0.55、
  /// WASD 旧配置归位；预设名清空。默认态重新渲染左侧摇杆 + 右侧 A/B/X 三圆键。
  void _resetGameLayout() {
    setState(() {
      _wasdPos = {};
      _gameButtons = [];
      _gameCustom = false;
      _gameJoySize = kGameJoyDefaultSize;
      _gameJoyOpacity = kGameJoyDefaultOpacity;
      _gameWasdSize = kGameBtnDefaultSize;
      _gameSelId = null;
      _gamePresetName = '';
      if (_gameEditing) {
        // 编辑中重置：默认 A/B/X 重新落成可编辑按钮；完成保存时回到默认态（清 key），取消则恢复进入前快照
        _gameResetInEdit = true;
        _gameButtons = _defaultGameLayoutFor(MediaQuery.of(context).size)
            .buttons
            .map((b) => GameButton(label: b.label, vk: b.vk, size: b.size, nx: b.nx, ny: b.ny))
            .toList();
      }
    });
    unawaited(_persistGameLayout());
    Updater.nativeLog('[game] reset layout to default');
  }

  void _onGameSelect(String id) {
    if (!_gameEditing) return;
    setState(() => _gameSelId = id);
  }

  /// 拖动：像素增量 → 归一化中心（clamp 在屏内，按钮不越界）→ wtite 回模型。
  void _onGameMoveBy(String id, Offset deltaPx, Size area) {
    if (area.width <= 0 || area.height <= 0) return;
    final ps = _activeGamePlacements(area);
    GameButtonPlacement? p;
    for (final x in ps) {
      if (x.id == id) {
        p = x;
        break;
      }
    }
    if (p == null) return;
    final hit = p.hit;
    // 1.5.9：没有底部编辑栏遮挡 → 可拖到屏幕底部/左右角（clamp 在屏内）；
    // 顶部只避开现有顶栏 + 编辑紧凑条（状态栏+顶栏+间隙 ~70 + 条高 48）。
    final topReserve = _gameEditing ? (padTop() + 70.0 + 48.0) : 0.0;
    final minCy = topReserve + hit / 2;
    final maxCy = area.height - hit / 2;
    final cx = (p.center.dx + deltaPx.dx).clamp(hit / 2, (area.width - hit / 2).clamp(hit / 2, double.infinity)).toDouble();
    final cy = (p.center.dy + deltaPx.dy).clamp(minCy <= maxCy ? minCy : hit / 2, maxCy < hit / 2 ? hit / 2 : maxCy).toDouble();
    final nx = cx / area.width;
    final ny = cy / area.height;
    setState(() {
      // 拖拽开始 → 编辑条立刻折叠成小胶囊（_editBar 依据 _gameDragging）
      _gameDragging = true;
      if (id == 'W' || id == 'A' || id == 'S' || id == 'D') {
        _wasdPos = {..._wasdPos, id: Offset(nx, ny)};
      } else {
        final idx = int.tryParse(id.substring(1)) ?? -1;
        if (idx >= 0 && idx < _gameButtons.length) {
          _gameButtons[idx].nx = nx;
          _gameButtons[idx].ny = ny;
        }
      }
    });
  }

  /// 拖拽抬手/取消 → 编辑条恢复为顶部紧凑条（属性/预设小面板也重新可用）。
  void _onGameDragEnd() {
    if (_gameDragging && mounted) setState(() => _gameDragging = false);
  }

  void _onGameResizeBy(String id, double deltaPx) {
    double apply(double cur) => (cur + deltaPx).clamp(kGameBtnMinSize, kGameBtnMaxSize).toDouble();
    setState(() {
      if (id == 'W' || id == 'A' || id == 'S' || id == 'D') {
        _gameWasdSize = apply(_gameWasdSize);
      } else {
        final idx = int.tryParse(id.substring(1)) ?? -1;
        if (idx >= 0 && idx < _gameButtons.length) _gameButtons[idx].size = apply(_gameButtons[idx].size);
      }
    });
  }

  void _onEditAdd() {
    setState(() {
      _gameButtons = [..._gameButtons, GameButton(label: 'F', vk: 0x46, size: kGameBtnDefaultSize, nx: 0.5, ny: 0.5)];
      _gameSelId = 'c${_gameButtons.length - 1}';
    });
  }

  void _onEditDelete() {
    final sel = _gameSelId;
    if (sel == null) return;
    if (sel == 'W' || sel == 'A' || sel == 'S' || sel == 'D') {
      showYYToast(context, 'WASD 是固定按键，不能删除');
      return;
    }
    final idx = int.tryParse(sel.substring(1)) ?? -1;
    if (idx < 0 || idx >= _gameButtons.length) return;
    setState(() {
      _gameButtons = List<GameButton>.from(_gameButtons)..removeAt(idx);
      _gameSelId = null;
    });
  }

  void _onEditLabel(String text) {
    final sel = _gameSelId;
    if (sel == null || !sel.startsWith('c')) return; // WASD 标签固定
    final idx = int.tryParse(sel.substring(1)) ?? -1;
    final t = text.trim();
    if (idx < 0 || idx >= _gameButtons.length || t.isEmpty) return;
    setState(() => _gameButtons[idx].label = t.length > 6 ? t.substring(0, 6) : t);
  }

  void _onEditKey(String text) {
    final vk = gameVkFromText(text);
    if (vk == null) {
      showYYToast(context, '按键无效：单个字符（A–Z/0–9/空格）或 Enter/Esc/Tab/Shift/Ctrl/Alt', error: true);
      return;
    }
    final sel = _gameSelId;
    if (sel == null || !sel.startsWith('c')) return;
    final idx = int.tryParse(sel.substring(1)) ?? -1;
    if (idx < 0 || idx >= _gameButtons.length) return;
    setState(() {
      final b = _gameButtons[idx];
      b.vk = vk;
    });
  }

  /// 竖屏游戏模式：顶部视频区高度（状态栏下、宽度撑满、按当前视频宽高比，未知 16:9；控制区至少留 220）。
  /// 1.5.2：异常/非法值只返回 0（调用方据此降级为不显示游戏布局），绝不向 build 抛异常。
  double _portraitGameVideoHeight(double padTop) {
    try {
      final size = MediaQuery.of(context).size;
      final vs = (_remote.videoWidth > 0 && _remote.videoHeight > 0) ? Size(_remote.videoWidth.toDouble(), _remote.videoHeight.toDouble()) : null;
      final aspect = vs != null ? vs.width / vs.height : null;
      final h = portraitGameVideoHeight(screenWidth: size.width, screenHeight: size.height, padTop: padTop, aspect: aspect);
      return (h.isFinite && h > 0) ? h : 0;
    } catch (e) {
      debugPrint('[game] portrait video height error: $e');
      return 0;
    }
  }


  // ------------------------------------------------------------------ 输入
  void _sendMsg(Map<String, dynamic> m) {
    final dc = _dc;
    if (dc == null || !_connected) return;
    try {
      dc.send(RTCDataChannelMessage(jsonEncode(m)));
    } catch (_) {}
  }

  /// 主机整屏像素尺寸（用于选区显示 x,y,w,h）：优先主机上报的 screenW/screenH，其次视频分辨率，兜底 1920×1080。
  Size _hostFrameSize() {
    if (_qScreenW > 0 && _qScreenH > 0) return Size(_qScreenW.toDouble(), _qScreenH.toDouble());
    final vw = _remote.videoWidth, vh = _remote.videoHeight;
    if (vw > 0 && vh > 0) return Size(vw.toDouble(), vh.toDouble());
    return const Size(1920, 1080);
  }

  /// 进入选区模式（工具条「区域」按钮）：复位缩放（选区基于未缩放画面），关掉其它浮层。
  void _startRegionSelect() {
    _releaseGameJoyKeys(); // 1.5.50：选区模式会隐藏游戏层，先松开摇杆方向
    if (!_connected || _dc == null) {
      showYYToast(context, '尚未连接，无法框选区域', error: true);
      return;
    }
    // 与窗口模式互斥：进入区域选择时退出窗口态（发 win_select id=0 回整屏）
    if (_winModeActive) {
      _sendMsg(winSelectMessage(0));
      _diag('win_select id=0 (进入区域选择，退出窗口模式)');
      _winState = null;
    }
    setState(() {
      _regionSelecting = true;
      _showQualityPanel = false;
      _showNetPanel = false;
      _zoom = 1.0;
      _pan = Offset.zero;
    });
  }

  void _cancelRegionSelect() {
    if (!_regionSelecting) return;
    setState(() => _regionSelecting = false);
  }

  void _toggleRegionSelect() {
    if (_regionSelecting) {
      _cancelRegionSelect();
    } else {
      _startRegionSelect();
    }
  }

  /// 选区确定：发 region（主机像素 x,y,w,h），本地进入区域模式并退出选区。
  void _confirmRegion(int x, int y, int w, int h) {
    _sendMsg(regionMessage(x: x, y: y, w: w, h: h));
    _diag('region_send x=$x y=$y w=$w h=$h');
    if (!mounted) return;
    setState(() {
      _region = (w > 0 && h > 0) ? HostRegion(x, y, w, h, active: true) : HostRegion.full;
      _regionSelecting = false;
      _zoom = 1.0;
      _pan = Offset.zero;
      // 区域模式与窗口模式互斥：主机收到 region 会清窗口态，本地同步清掉窗口徽标
      _winState = null;
    });
  }

  /// 徽标「全屏」：发 region w:0,h:0，退出区域模式。
  void _fullscreenRegion() {
    _sendMsg(fullRegionMessage());
    _diag('region_send full');
    if (!mounted) return;
    setState(() {
      _region = HostRegion.full;
      _regionSelecting = false;
      _zoom = 1.0;
      _pan = Offset.zero;
    });
  }

  /// 退出会话/断开/销毁：区域模式自动发全屏（w:0,h:0）并清本地状态。
  void _resetRegion({bool sendFull = true}) {
    if (sendFull && _region.active) _sendMsg(fullRegionMessage());
    _region = HostRegion.full;
    _regionSelecting = false;
  }

  /// 鼠标移动：坐标 = 相对当前画面的归一化 0..1；区域模式下画面即选区画面 → 区域内归一化 + relTo:"region"。
  // 窗口模式（1.5.3）：主机只发所选窗口画面，归一化坐标同样发 relTo:"region"（主机按窗口矩形映射）
  void _sendMove(double nx, double ny) => _sendMsg(moveMessage(x: nx, y: ny, regionMode: _region.active || _winModeActive));
  void _sendBtn(int b, bool down) => _sendMsg({'t': down ? 'down' : 'up', 'b': b});
  void _sendWheel(int d) => _sendMsg({'t': 'wheel', 'd': d});
  void _sendKey(int vk, bool down) => _sendMsg(keyMessage(vk, down));
  void _tapKey(int vk) {
    _sendKey(vk, true);
    _sendKey(vk, false);
  }

  void _sendText(String s) {
    if (s.isNotEmpty) _sendMsg({'t': 'text', 's': s});
  }

  void _sendTextNow() {
    final s = _textCtl.text;
    if (s.isNotEmpty) {
      _sendText(s);
      _textCtl.clear();
    }
    // 发送后保留输入焦点/键盘，方便连续输入（输入框已清空）。
    if (!_textFocus.hasFocus) _focusTextInput();
  }

  void _showSoftKeyboard() {
    SystemChannels.textInput.invokeMethod<void>('TextInput.show').catchError((Object _) {});
  }

  /// 点击输入框/发送后：立即聚焦，并在下一帧显式调用 TextInput.show，
  /// 确保 Android 上即使处于全屏沉浸模式也会弹出软键盘。
  void _focusTextInput() {
    _textFocus.requestFocus();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      _showSoftKeyboard();
    });
  }

  /// 底部面板刚展开时：等这一帧把 TextField 挂到树上，再聚焦并弹键盘。
  void _focusTextAfterFrame() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      _textFocus.requestFocus();
      _showSoftKeyboard();
    });
  }

  void _restoreSessionImmersive() {
    if (!_sessionUi || _disposed) return;
    SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky);
  }

  void _hideTextInput() {
    _textFocus.unfocus();
    SystemChannels.textInput.invokeMethod<void>('TextInput.hide').catchError((Object _) {});
    _restoreSessionImmersive();
  }

  void _onTextFocusChanged() {
    // 键盘收起（失焦）后，Android 可能会重新显示系统栏：补一次沉浸式全屏。
    if (!_textFocus.hasFocus) _restoreSessionImmersive();
  }

  /// 顶部「键盘/文本」按钮：展开时自动聚焦输入框并弹出软键盘；收起时隐藏键盘并恢复沉浸式。
  void _toggleTextPanel() {
    if (_showPanel) {
      setState(() => _showPanel = false);
      _hideTextInput();
    } else {
      setState(() => _showPanel = true);
      _focusTextAfterFrame();
    }
  }

  /// 点底部面板之外（视频区/顶部条）才收起键盘；面板内（如「发送文本」按钮）保持焦点。
  void _onTextTapOutside(PointerDownEvent event) {
    if (!_textFocus.hasFocus) return;
    final box = _panelKey.currentContext?.findRenderObject() as RenderBox?;
    var inside = false;
    if (box != null && box.hasSize) {
      final local = box.globalToLocal(event.position);
      inside = local.dx >= 0 && local.dy >= 0 && local.dx <= box.size.width && local.dy <= box.size.height;
    }
    if (!inside) _hideTextInput();
  }

  Offset? _toNorm(Offset local) {
    // 有效视频尺寸：WebRTC 视频尺寸（区域模式下帧即选区画面 → 区域内归一化）。
    final vs = (_remote.videoWidth > 0 && _remote.videoHeight > 0) ? Size(_remote.videoWidth.toDouble(), _remote.videoHeight.toDouble()) : null;
    if (vs == null || _lastW <= 0 || _lastH <= 0) return null;
    // 每次都按“当前”视频分辨率与当前画面区尺寸重新算 contain 矩形 + 缩放/平移逆变换，
    // 不在会话里缓存旧分辨率（1536×864 → 1920×1080、画质切换后立即生效）。
    return normalizedFromScreen(
      screen: local,
      viewSize: Size(_lastW, _lastH),
      videoSize: vs,
      zoom: _zoom,
      pan: _pan,
    );
  }

  void _resetZoom() {
    if (!mounted) return;
    if (_zoom <= 1.001 && _pan == Offset.zero) return;
    setState(() {
      _zoom = 1.0;
      _pan = Offset.zero;
    });
  }

  // ---------------- 触控手势：单指操控 + 双指捏合/平移（同一套 Listener） ----------------
  void _cancelLongPress() {
    _longPressTimer?.cancel();
    _longPressTimer = null;
  }

  void _onPointerDown(PointerDownEvent e) {
    _touches[e.pointer] = e.localPosition;
    if (_touches.length == 1) {
      _primaryPointer = e.pointer;
      _gestureMode = 1; // 单指待定：可能是点击 / 拖动 / 长按右键
      _downPos = e.localPosition;
      _cancelLongPress();
      _cancelPendingMove(); // 新手势开始：清掉上一次节流积压的移动点
      _longPressTimer = Timer(const Duration(milliseconds: 520), () {
        if (!mounted || _gestureMode != 1 || _touches.length != 1) return;
        _gestureMode = 3;
        final p = _toNorm(_downPos);
        if (p != null) {
          _sendMove(p.dx, p.dy);
          _sendBtn(3, true);
        }
      });
    } else if (_touches.length == 2) {
      // 第二根手指落下：若已触发左/右键按下，先补发抬起，避免远端按键卡住。
      _cancelLongPress();
      _cancelPendingMove(); // 进入双指缩放后不再补发鼠标移动
      if (_gestureMode == 2) _sendBtn(1, false);
      if (_gestureMode == 3) _sendBtn(3, false);
      _gestureMode = 4;
      _beginTwoFinger();
    } else {
      _gestureMode = 5; // 三指及以上忽略
    }
  }

  void _onPointerMove(PointerMoveEvent e) {
    if (!_touches.containsKey(e.pointer)) return;
    _touches[e.pointer] = e.localPosition;
    if (_gestureMode == 1 || _gestureMode == 2) {
      if (e.pointer != _primaryPointer) return;
      if (_gestureMode == 1) {
        if ((e.localPosition - _downPos).distance > 12.0) {
          _cancelLongPress();
          _gestureMode = 2;
          // 左键按下位置取手指最初落点，避免拖动起点偏移（拖动窗口/标题栏时更准）。
          final pDown = _toNorm(_downPos);
          if (pDown != null) {
            _sendMove(pDown.dx, pDown.dy);
            _sendBtn(1, true);
          }
          _lastMoveSentMs = DateTime.now().millisecondsSinceEpoch;
          final p = _toNorm(e.localPosition);
          if (p != null) _sendMove(p.dx, p.dy);
        }
      } else {
        // 拖动中：mousemove 节流（≥16ms 一点），避免高频移动指令堆积增加延迟。
        _queueMove(e.localPosition);
      }
    } else if (_gestureMode == 4) {
      _updateTwoFinger();
    }
  }

  void _onPointerUp(PointerEvent e, {bool isCancel = false}) {
    if (!_touches.containsKey(e.pointer)) return;
    _touches.remove(e.pointer);
    final mode = _gestureMode;
    if (mode == 1) {
      _cancelLongPress();
      // 单指未移动即抬起 = 左键点击（取消事件不算点击）
      if (!isCancel && e.pointer == _primaryPointer && _touches.isEmpty) {
        final p = _toNorm(e.localPosition);
        if (p != null) {
          _sendMove(p.dx, p.dy);
          _sendBtn(1, true);
          _sendBtn(1, false);
        }
      }
      _gestureMode = _touches.isEmpty ? 0 : 5;
    } else if (mode == 2) {
      // 抬起前补发节流期间最后一个移动点，保证远端光标停在手指最终位置。
      _flushPendingMove();
      if (e.pointer == _primaryPointer) _sendBtn(1, false);
      _gestureMode = _touches.isEmpty ? 0 : 5;
    } else if (mode == 3) {
      if (e.pointer == _primaryPointer) _sendBtn(3, false);
      _gestureMode = _touches.isEmpty ? 0 : 5;
    } else if (mode == 4) {
      // 双指抬起一根后，剩余手指不再触发操控，等全部抬起再重新开始。
      _gestureMode = _touches.isEmpty ? 0 : 5;
    } else if (_touches.isEmpty) {
      _gestureMode = 0;
    }
  }

  void _onPointerSignal(PointerSignalEvent e) {
    if (e is PointerScrollEvent) {
      final p = _toNorm(e.localPosition);
      if (p != null) {
        _sendMove(p.dx, p.dy);
        _sendWheel(e.scrollDelta.dy > 0 ? 1 : -1);
      }
    }
  }

  void _beginTwoFinger() {
    final pts = _touches.values.toList();
    if (pts.length < 2) return;
    _focal0 = (pts[0] + pts[1]) / 2;
    _distBase = max((pts[0] - pts[1]).distance, 1.0);
    _zoomBase = _zoom;
    _panBase = _pan;
  }

  void _updateTwoFinger() {
    if (_touches.length < 2) return;
    final pts = _touches.values.toList();
    final focal = (pts[0] + pts[1]) / 2;
    final dist = (pts[0] - pts[1]).distance;
    final result = computeTwoFingerTransform(
      zoomBase: _zoomBase,
      panBase: _panBase,
      focal0: _focal0,
      focal: focal,
      distance: dist,
      distanceBase: _distBase,
      viewSize: Size(_lastW, _lastH),
    );
    setState(() {
      _zoom = result.$1;
      _pan = result.$2;
    });
  }

  /// 仅文件连接 DataChannel 已打开：直接 push FileSharePage（设备名 + 整机磁盘列表/共享目录），
  /// 不进入远程会话 UI；关闭文件页 → 断开这个文件连接并回到设备列表。
  void _onFileOnlyDcOpen() {
    if (!mounted) return;
    if (!_fileGate.onDcOpen(_fileOnly)) return;
    final navigator = Navigator.of(context, rootNavigator: true);
    navigator
        .push(MaterialPageRoute<void>(
          builder: (_) => FileSharePage(controller: _fs, deviceName: _fileDeviceName),
        ))
        .then((_) {
      if (!mounted) return;
      if (_fileGate.onPageClosed()) {
        _diag('file_page_closed -> disconnect peer=$_targetId');
        _disconnect();
      }
    });
  }

  void _fail(String reason) {
    Updater.nativeLog('[connect] fail: $reason');
    if (_region.active) _sendMsg(fullRegionMessage());
    _region = HostRegion.full;
    _regionSelecting = false;
    widget.connectingDevice?.value = null;
    widget.connectCancel?.value = null;
    final wasFileOnly = _fileOnly;
    final hadFilePage = _fileGate.pageOpen;
    _fileOnly = false;
    _fileDeviceName = '';
    _fileGate.reset();
    _disposePeer();
    _firstFrameTimer?.cancel();
    _firstFrameTimer = null;
    // 连接失败退出：仅当本次连接自动启动过降级进入时停止 keepalive。
    _stopAutoKeepIfNeeded();
    if (!mounted) return;
    setState(() {
      _connecting = false;
      _connected = false;
      _targetId = null;
      _noFrameWarning = false;
      _statusDetail = '';
      _status = reason;
    });
    if (wasFileOnly) {
      // 仅文件连接失败/断开：关掉文件页（含其上的预览页）回到设备列表，并提示原因。
      if (hadFilePage) {
        try {
          Navigator.of(context, rootNavigator: true).popUntil((r) => r.isFirst);
        } catch (_) {}
      }
      showYYToast(context, reason, error: true);
    }
  }

  /// 1.5.8：自动重连（后台被系统回收/省电断流、非用户断开）：保留目标设备 ID/配对码，退避 1.2s×n，最多 3 次；
  /// UI 显示「重新连接中…」，恢复后自动恢复视频/控制（_enterSessionUi/_startConnect 内走正常流程）。
  void _scheduleAutoReconnect(String why) {
    if (_autoReconnectTimer != null) return;
    final n = ++_autoReconnectAttempts;
    Updater.nativeLog('[connect] auto-reconnect $n/3 why=$why');
    if (mounted) {
      setState(() {
        _status = '重新连接中…($n/3)';
        _statusDetail = why;
        _connected = false;
      });
    }
    _autoReconnectTimer = Timer(Duration(milliseconds: 1200 * n), () {
      _autoReconnectTimer = null;
      if (!mounted || _userClosedSession) return;
      final id = _reconnectPeer;
      final code = _reconnectCode;
      if (id == null || id.isEmpty || code.isEmpty) return;
      Updater.nativeLog('[connect] auto-reconnect fire attempt=$n peer=$id');
      unawaited(_startConnect(peer: id, code: code));
    });
  }

  void _disconnect() {
    _disconnectInternal();
  }

  void _disconnectInternal() {
    // 1.5.8：用户主动断开 → 不再自动重连；取消定时器；停保活
    _userClosedSession = true;
    _autoReconnectAttempts = 0;
    _autoReconnectTimer?.cancel();
    _autoReconnectTimer = null;
    _resetRegion();
    widget.connectingDevice?.value = null;
    widget.connectCancel?.value = null;
    _fileOnly = false;
    _fileDeviceName = '';
    _fileGate.reset();
    final peer = _targetId;
    if (peer != null) _relay(peer, {'kind': 'bye'});
    // 用户主动断开/退出会话：仅当本次连接自动启动过降级进入时停止 keepalive。
    _stopAutoKeepIfNeeded();
    _disposePeer();
    _firstFrameTimer?.cancel();
    _firstFrameTimer = null;
    if (mounted) {
      setState(() {
        _connecting = false;
        _connected = false;
        _targetId = null;
        _noFrameWarning = false;
        _statusDetail = '';
        _status = '未连接';
      });
    }
  }

  void _disposePeer() {
    Updater.nativeLog('[connect] disposePeer hadPc=${_pc != null}');
    _exitSessionUi();
    // 媒体在线播放中（App 内播放器 PlayActivity 正在放本地回环流）：先结束播放器，再关流
    if (_fs.preview?.kind == FsPreviewKind.media || _fs.mediaStreaming) {
      unawaited(Updater.stopPlayback());
    }
    // 断开/销毁：文件状态机清理（取消进行中的传输、删除未完成 .part / 媒体临时文件；文件页显示会话已断开）。
    _fs.onSessionClosed('连接已断开');
    // 会话结束：停止延迟探测、丢弃节流积压的移动点（不再发送任何输入）。
    _stopLatencyProbe();
    _cancelPendingMove();
    _connected = false;
    _remoteSet = false;
    _answerCount = 0;
    _pendingSignals.clear();
    _pendingCandidates.clear();
    final dc = _dc;
    _dc = null;
    final pc = _pc;
    _pc = null;
    try {
      dc?.close();
    } catch (_) {}
    try {
      pc?.close();
    } catch (_) {}
    try {
      _remote.srcObject = null;
    } catch (_) {}
  }

  // ------------------------------------------------------------------ 构建
  @override
  Widget build(BuildContext context) {
    // 仅文件连接不计入远程会话 UI（_buildRemote / 底部导航隐藏）：只打开文件页，不进远程画面。
    final inSession = remoteSessionUiVisible(
      fileOnly: _fileOnly,
      hasPeer: _pc != null,
      connecting: _connecting,
      connected: _connected,
    );
    _notifySessionFlag(inSession);
    if (inSession) return _buildRemote();
    return _buildHome();
  }

  // ============================== 首页 ==============================
  Widget _buildHome() {
    return ListView(
      padding: const EdgeInsets.fromLTRB(18, 14, 18, 16),
      children: [
        _homeHeader(),
        const SizedBox(height: 13),
        _homeHero(),
        const SizedBox(height: 12),
        _connectCard(),
        const SizedBox(height: 10),
        // 1.5.2：独立「游戏模式」入口（普通「连接」= 正常模式；点这里 = 以游戏模式进入）
        _gameModeEntry(),
        const SizedBox(height: 13),
        _recentSection(),
        // 1.5.50：页脚（设计稿）
        const SizedBox(height: 20),
        const Center(
          child: Text(
            '轻松连接每一台设备 · © 2026 依宇远程',
            style: TextStyle(fontSize: 11, color: Color(0xFF8A94A6), height: 1.5),
          ),
        ),
        const SizedBox(height: 6),
      ],
    );
  }

  Widget _homeHeader() {
    final app = widget.app;
    final logged = app.loggedIn;
    return Row(
      children: [
        const YYBrandLockup(logoSize: 33, brushSize: 27),
        const Spacer(),
        GestureDetector(
          behavior: HitTestBehavior.opaque,
          // 1.5.50：首页头像/用户 chip → 切到「我的」tab（原为设置；未登录也进「我的」的未登录态）
          onTap: () => widget.onSwitchTab(2),
          child: Container(
            height: 34,
            padding: const EdgeInsets.fromLTRB(4, 0, 9, 0),
            decoration: BoxDecoration(
              color: Colors.white.withValues(alpha: 0.72),
              borderRadius: BorderRadius.circular(999),
              border: Border.all(color: Colors.white.withValues(alpha: 0.92)),
              boxShadow: YYColors.softShadow,
            ),
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                if (logged)
                  YYAvatar(name: app.username, size: 27)
                else
                  Container(
                    width: 27,
                    height: 27,
                    decoration: const BoxDecoration(shape: BoxShape.circle, color: YYColors.primarySoft),
                    child: const Icon(Icons.person_outline_rounded, size: 16, color: YYColors.primary),
                  ),
                const SizedBox(width: 6),
                ConstrainedBox(
                  constraints: const BoxConstraints(maxWidth: 96),
                  child: Text(
                    logged ? app.username : '未登录 · 去登录',
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: const TextStyle(fontSize: 10.5, fontWeight: FontWeight.w600, color: Color(0xFF5B657B), height: 1),
                  ),
                ),
              ],
            ),
          ),
        ),
      ],
    );
  }

  String _greeting() {
    final h = DateTime.now().hour;
    if (h < 6) return '凌晨好';
    if (h < 12) return '上午好';
    if (h < 14) return '中午好';
    if (h < 18) return '下午好';
    return '晚上好';
  }

  Widget _homeHero() {
    final app = widget.app;
    final kicker = app.loggedIn ? '${_greeting()}，${app.username}' : '${_greeting()}，欢迎使用';
    return Row(
      crossAxisAlignment: CrossAxisAlignment.end,
      children: [
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(kicker, maxLines: 1, overflow: TextOverflow.ellipsis, style: const TextStyle(fontSize: 11, color: Color(0xFF7D879C), height: 1.5)),
              const SizedBox(height: 2),
              const Text('远程连接', style: TextStyle(fontSize: 25, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.25, letterSpacing: 0.2)),
            ],
          ),
        ),
        const SizedBox(width: 10),
        _signalChip(),
      ],
    );
  }

  /// 手机端自身信令连接状态：在线 / 连接中 / 离线·重连中（离线时点一下可立即重连）。
  Widget _signalChip() {
    final st = widget.app.signalStatus.value;
    String text;
    Color fg;
    Color bg;
    Color border;
    if (st == SignalStatus.online) {
      text = '信令在线';
      fg = YYColors.successDark;
      bg = YYColors.successSoft.withValues(alpha: 0.78);
      border = YYColors.success.withValues(alpha: 0.14);
    } else if (st == SignalStatus.connecting) {
      text = '信令连接中…';
      fg = const Color(0xFF5D55D9);
      bg = YYColors.primarySoft.withValues(alpha: 0.86);
      border = YYColors.primary.withValues(alpha: 0.16);
    } else {
      text = '信令离线 · 重连中';
      fg = const Color(0xFFC25B4F);
      bg = YYColors.coralSoft;
      border = YYColors.coral.withValues(alpha: 0.24);
    }
    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: st == SignalStatus.online
          ? null
          : () {
              _diag('signal_manual_retry');
              _restartSignalConnection();
            },
      child: Container(
        height: 26,
        margin: const EdgeInsets.only(bottom: 3),
        padding: const EdgeInsets.symmetric(horizontal: 9),
        decoration: BoxDecoration(color: bg, borderRadius: BorderRadius.circular(999), border: Border.all(color: border)),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Container(width: 6, height: 6, decoration: BoxDecoration(shape: BoxShape.circle, color: fg)),
            const SizedBox(width: 5),
            Text(text, style: TextStyle(fontSize: 9.5, fontWeight: FontWeight.w700, color: fg, height: 1)),
          ],
        ),
      ),
    );
  }

  /// 首页「游戏模式」独立入口卡片：手柄图标 +「游戏模式」+ 说明；点它用当前 ID/配对码以游戏模式连接。
  Widget _gameModeEntry() {
    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: _connectGameMode,
      child: YYCard(
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
        child: Row(
          children: [
            Container(
              width: 38,
              height: 38,
              decoration: BoxDecoration(color: const Color(0xFFF1EEFF), borderRadius: BorderRadius.circular(12)),
              child: const Icon(Icons.sports_esports_outlined, size: 20, color: Color(0xFF635BD9)),
            ),
            const SizedBox(width: 10),
            const Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text('游戏模式', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.35)),
                  SizedBox(height: 2),
                  Text(
                    '连接后显示摇杆 + A/B/X 按键（与普通连接分离）',
                    maxLines: 2,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 12, color: YYColors.muted, height: 1.42),
                  ),
                ],
              ),
            ),
            const SizedBox(width: 8),
            const Icon(Icons.arrow_forward_ios_rounded, size: 14, color: YYColors.faint),
          ],
        ),
      ),
    );
  }

  Widget _connectCard() {
    final keepOn = _keepExpanded;
    return YYCard(
      padding: const EdgeInsets.fromLTRB(18, 16, 18, 15),
      radius: 22, // 1.5.50：主卡圆角 22（设计稿）
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              const YYIconTile(icon: Icons.desktop_windows_outlined, size: 38, iconSize: 20),
              const SizedBox(width: 10),
              const Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text('连接到设备', style: TextStyle(fontSize: 15.5, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.35)),
                    SizedBox(height: 2),
                    Text('输入 Windows 电脑上的 ID 与配对码', style: TextStyle(fontSize: 10.5, color: YYColors.muted, height: 1.45)),
                  ],
                ),
              ),
              const YYTag('控制端', color: Color(0xFF635BD9), background: Color(0xFFF1EEFF), height: 22, fontSize: 9.5),
            ],
          ),
          const SizedBox(height: 12),
          Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Expanded(
                flex: 145,
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    _yyLabel('对方 ID', fontSize: 11),
                    YYInputField(
                      controller: _peerCtl,
                      hint: '输入对方 ID',
                      icon: Icons.desktop_windows_outlined,
                      height: 43,
                      radius: 12,
                      fontSize: 13.5,
                      fontWeight: FontWeight.w700,
                      letterSpacing: 0.5,
                      fillColor: const Color(0xFFF8F9FE),
                      keyboardType: TextInputType.number,
                      inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                      maxLength: 12,
                      textInputAction: TextInputAction.next,
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 10),
              Expanded(
                flex: 100,
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    _yyLabel('配对码', fontSize: 11),
                    YYInputField(
                      controller: _codeCtl,
                      hint: '6 位配对码',
                      icon: Icons.lock_outline_rounded,
                      height: 43,
                      radius: 12,
                      fontSize: 13.5,
                      fontWeight: FontWeight.w700,
                      letterSpacing: 1.6,
                      fillColor: const Color(0xFFF8F9FE),
                      keyboardType: TextInputType.number,
                      inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                      maxLength: 12,
                      focusNode: _codeFocus,
                      textInputAction: TextInputAction.done,
                      onSubmitted: (_) => _connect(),
                    ),
                  ],
                ),
              ),
            ],
          ),
          const SizedBox(height: 9),
          Container(
            constraints: const BoxConstraints(minHeight: 34),
            padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 6),
            decoration: BoxDecoration(
              color: const Color(0xFFFAFBFE),
              borderRadius: BorderRadius.circular(11),
              border: Border.all(color: const Color(0xFFEDF0F8)),
            ),
            child: Row(
              children: [
                const Icon(Icons.route_outlined, size: 14, color: Color(0xFF8A8FD6)),
                const SizedBox(width: 7),
                Expanded(
                  child: Text.rich(
                    TextSpan(
                      style: const TextStyle(fontSize: 9.5, color: Color(0xFF7E889C), height: 1.5),
                      children: const [
                        TextSpan(text: '局域网 LAN', style: TextStyle(color: Color(0xFF5B6479), fontWeight: FontWeight.w600)),
                        TextSpan(text: ' 优先 '),
                        TextSpan(text: '→', style: TextStyle(color: Color(0xFFB1B9CA))),
                        TextSpan(text: ' 直连 P2P', style: TextStyle(color: Color(0xFF5B6479), fontWeight: FontWeight.w600)),
                        TextSpan(text: ' '),
                        TextSpan(text: '→', style: TextStyle(color: Color(0xFFB1B9CA))),
                        TextSpan(text: ' 中继 TURN', style: TextStyle(color: Color(0xFF5B6479), fontWeight: FontWeight.w600)),
                      ],
                    ),
                  ),
                ),
              ],
            ),
          ),
          const SizedBox(height: 11),
          Container(height: 1, color: YYColors.line),
          const SizedBox(height: 11),
          Row(
            children: [
              Container(
                width: 30,
                height: 30,
                decoration: BoxDecoration(color: const Color(0xFFF1F2FE), borderRadius: BorderRadius.circular(10)),
                child: const Icon(Icons.lock_open_rounded, size: 16, color: Color(0xFF6670E8)),
              ),
              const SizedBox(width: 9),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        const Text('锁屏降级进入', style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w700, color: Color(0xFF2C3345), height: 1.4)),
                        if (keepOn) ...[
                          const SizedBox(width: 6),
                          const YYTag('已开启', color: YYColors.successDark, background: Color(0xFFEDF8F3), height: 16, fontSize: 8.5),
                        ],
                      ],
                    ),
                    const SizedBox(height: 1),
                    Text(
                      '连接时若被控电脑锁屏，自动用 Windows 账号通过 RDP 进入',
                      maxLines: 2,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(fontSize: 9.5, color: Color(0xFF939CB0), height: 1.45),
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 8),
              YYSwitch(value: keepOn, onChanged: _onKeepSwitch),
            ],
          ),
          if (keepOn) _keepBody(),
          const SizedBox(height: 12),
          // 1.5.50：主按钮 48 高 + 右侧 ›（设计稿；放在锁屏降级进入之后）
          YYPrimaryButton(
            label: _connecting ? '连接中…' : '连接',
            onTap: _connect,
            height: 48,
            radius: 14,
            fontSize: 14.5,
            icon: const Icon(Icons.arrow_forward_rounded, size: 17, color: Colors.white),
            trailing: const Icon(Icons.chevron_right_rounded, size: 20, color: Colors.white),
          ),
          if (_status != '未连接') ...[
            const SizedBox(height: 9),
            Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(child: _ErrorBox(_status)),
                const SizedBox(width: 8),
                // 连接失败/超时/需要开启锁屏降级进入时的「重试」按钮。
                YYSoftButton(
                  label: '重试',
                  height: 34,
                  radius: 10,
                  fontSize: 11.5,
                  onTap: _connect,
                ),
              ],
            ),
          ],
        ],
      ),
    );
  }

  Widget _keepBody() {
    return Container(
      margin: const EdgeInsets.only(top: 10),
      padding: const EdgeInsets.fromLTRB(11, 11, 11, 10),
      decoration: BoxDecoration(
        gradient: YYColors.keepBodyGradient,
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: const Color(0xFFE9E7FF)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Expanded(
                flex: 92,
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    _yyLabel('Windows 用户名', fontSize: 10, color: const Color(0xFF657087)),
                    YYInputField(
                      controller: _keepUserCtl,
                      hint: 'xk',
                      icon: Icons.person_outline_rounded,
                      height: 38,
                      radius: 11,
                      fontSize: 12,
                      fontWeight: FontWeight.w600,
                      fillColor: Colors.white,
                      borderColor: const Color(0xFFE5E8F5),
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 9),
              Expanded(
                flex: 108,
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    _yyLabel('Windows 密码', fontSize: 10, color: const Color(0xFF657087)),
                    YYInputField(
                      controller: _keepPassCtl,
                      hint: '密码',
                      icon: Icons.lock_outline_rounded,
                      height: 38,
                      radius: 11,
                      fontSize: 12,
                      fontWeight: FontWeight.w600,
                      obscure: _keepObscure,
                      fillColor: Colors.white,
                      borderColor: const Color(0xFFE5E8F5),
                      suffix: YYObscureToggle(obscure: _keepObscure, onTap: () => setState(() => _keepObscure = !_keepObscure)),
                    ),
                  ],
                ),
              ),
            ],
          ),
          const SizedBox(height: 9),
          const Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Padding(
                padding: EdgeInsets.only(top: 1),
                child: Icon(Icons.info_outline_rounded, size: 12, color: Color(0xFF9BA4B7)),
              ),
              SizedBox(width: 5),
              Expanded(
                child: Text(
                  '仅在连接被拒且确认是锁屏时自动使用；占用 VPS / 上行带宽，连接结束或断开后自动停止。',
                  style: TextStyle(fontSize: 9.5, color: Color(0xFF8B94A8), height: 1.5),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _recentSection() {
    final all = widget.app.recents;
    final shown = _recentExpanded ? all : all.take(3).toList();
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Padding(
          padding: const EdgeInsets.only(left: 2, right: 2, bottom: 7),
          child: Row(
            children: [
              const Text('最近连接', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.4)),
              const Spacer(),
              if (all.length > 3)
                GestureDetector(
                  behavior: HitTestBehavior.opaque,
                  onTap: () => setState(() => _recentExpanded = !_recentExpanded),
                  child: Row(
                    children: [
                      Text(_recentExpanded ? '收起' : '查看全部', style: const TextStyle(fontSize: 10, fontWeight: FontWeight.w600, color: Color(0xFF7D879C))),
                      const Icon(Icons.chevron_right_rounded, size: 13, color: Color(0xFF7D879C)),
                    ],
                  ),
                ),
            ],
          ),
        ),
        YYCard(
          padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 3),
          radius: 18,
          child: shown.isEmpty
              ? const Padding(
                  padding: EdgeInsets.symmetric(vertical: 16),
                  child: Center(
                    child: Text(
                      '还没有连接记录 · 连接成功后自动保存在本地',
                      textAlign: TextAlign.center,
                      style: TextStyle(fontSize: 10.5, color: YYColors.muted, height: 1.5),
                    ),
                  ),
                )
              : Column(
                  children: [
                    for (var i = 0; i < shown.length; i++) ...[
                      if (i > 0) Container(height: 1, color: const Color(0xFFF0F2F8)),
                      _recentItem(shown[i]),
                    ],
                  ],
                ),
        ),
      ],
    );
  }

  Widget _recentItem(RecentConnection r) {
    // 1.5.50：最近连接行 = 图标块 34 + 名称 + 「ID · 时间 · 路由/在线」+ ›（整行点击连接；长按删除记录）。
    // 在线/离线优先用 /api/v1/devices 的 online；未登录或没拉到设备列表时退回最近一次连接的传输方式标签。
    final online = widget.app.deviceOnline[r.deviceId];
    final String route = online != null ? (online ? '在线' : '离线') : r.tag;
    final subtitle = 'ID ${r.deviceId} · ${r.timeText}${route.isEmpty ? '' : ' · $route'}';
    return InkWell(
      borderRadius: BorderRadius.circular(12),
      onTap: () => _connectRecent(r),
      onLongPress: () => _confirmRemoveRecent(r),
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 4, vertical: 10),
        child: Row(
          children: [
            const YYIconTile(icon: Icons.desktop_windows_outlined, size: 34, iconSize: 17, radius: 11),
            const SizedBox(width: 10),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    r.name.isNotEmpty ? r.name : '设备 ${r.deviceId}',
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: const TextStyle(fontSize: 13.5, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.4),
                  ),
                  const SizedBox(height: 2),
                  Text(
                    subtitle,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: const TextStyle(fontSize: 10.5, color: YYColors.muted, height: 1.45),
                  ),
                ],
              ),
            ),
            const SizedBox(width: 6),
            const _Chevron(size: 16),
          ],
        ),
      ),
    );
  }

  void _connectRecent(RecentConnection r) {
    _peerCtl.text = r.deviceId;
    if (r.code.isEmpty) {
      showYYToast(context, '请先填写配对码');
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _codeFocus.requestFocus();
      });
      return;
    }
    _codeCtl.text = r.code;
    _connect();
  }

  Future<void> _confirmRemoveRecent(RecentConnection r) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('删除连接记录'),
        content: Text('删除「${r.name.isNotEmpty ? r.name : '设备 ${r.deviceId}'}」的本地记录？'),
        actions: [
          TextButton(onPressed: () => Navigator.of(ctx).pop(false), child: const Text('取消', style: TextStyle(color: YYColors.muted))),
          TextButton(onPressed: () => Navigator.of(ctx).pop(true), child: const Text('删除', style: TextStyle(color: YYColors.danger))),
        ],
      ),
    );
    if (ok == true) await widget.app.removeRecent(r.deviceId);
  }

  // ============================== 会话页 ==============================
  // ================================================================ 1.5.4：会话页拆分
  // 正常模式（NormalSessionScreen）与游戏模式（GameSessionScreen）是两个独立页面/路由（各自布局），
  // 共享同一个会话控制器 = 本 State（连接/Peer/状态都在这里，切页只替换页面 widget，不重建连接、不断流）。
  // 视频区用同一个 GlobalKey（_videoGlobalKey）包裹：旋转、正常↔游戏切页时视频 widget/平台视图/解码器都是同一个 element。
  final GlobalKey _videoGlobalKey = GlobalKey(debugLabel: 'session-video');

  Widget _buildRemote() {
    // 展开态顶部工具条高度实测（按钮换行时高度会变化，网络面板 / 画质浮层按实测值定位）。
    if (!_barCollapsed) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (!mounted) return;
        final h = _topBarKey.currentContext?.size?.height;
        if (h != null && h > 0 && (_topBarH - h).abs() > 0.5) {
          setState(() => _topBarH = h);
        }
      });
    }
    return _gameMode
        ? GameSessionScreen(key: const ValueKey('game-session-page'), host: this)
        : NormalSessionScreen(key: const ValueKey('normal-session-page'), host: this);
  }

  // ---------------- SessionPageHost 实现 ----------------
  @override
  double padTop() {
    final t = MediaQuery.of(context).padding.top;
    return (t.isFinite && t > 0) ? t : 0.0;
  }

  @override
  double padBottom() {
    final b = MediaQuery.of(context).padding.bottom;
    return (b.isFinite && b > 0) ? b : 0.0;
  }

  @override
  double panelReserve() {
    // 底部文本面板打开时：视频画面区缩到面板上方（完整显示整个视频，不被面板/键盘遮住）。
    final r = _showPanel ? (_panelHeight > 0 ? _panelHeight : 160.0 + padBottom()) : 0.0;
    if (_showPanel) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (!mounted) return;
        final h = _panelKey.currentContext?.size?.height;
        if (h != null && h > 0 && (_panelHeight - h).abs() > 0.5) {
          setState(() => _panelHeight = h);
        }
      });
    }
    return r;
  }

  /// 游戏模式竖屏几何（工具栏之下放 16:9 视频 + 下方控制区）；任何异常只降级为「不显示游戏布局」。
  ({bool portrait, double top, double h}) _gameGeom() {
    try {
      final portrait = gamePortraitLayout(_gameMode, _isLandscapeNow());
      if (!portrait) return (portrait: false, top: 0.0, h: 0.0);
      final pt = padTop();
      final barH = _barCollapsed ? 32.0 : ((_topBarH.isFinite && _topBarH > 0) ? _topBarH : 56.0);
      final top = pt + 6 + barH + 8;
      var h = _portraitGameVideoHeight(top);
      if (!h.isFinite || h <= 0) {
        debugPrint('[game] invalid gameVideoH=$h → disable portrait game layout');
        Updater.nativeLog('[game] invalid gameVideoH → disable portrait game layout');
        return (portrait: false, top: 0.0, h: 0.0);
      }
      return (portrait: true, top: top, h: h);
    } catch (e, st) {
      debugPrint('[game] layout calc error (non-fatal, session continues): $e\n$st');
      Updater.nativeLog('[game] layout calc error: $e');
      return (portrait: false, top: 0.0, h: 0.0);
    }
  }

  @override
  bool portraitGame() => _gameGeom().portrait;
  @override
  double gameTop() => _gameGeom().top;
  @override
  double gameVideoH() => _gameGeom().h;
  @override
  bool gameModeOn() => _gameMode;
  @override
  bool regionSelecting() => _regionSelecting;

  /// 稳定视频区（RTCVideoView）：同一个 GlobalKey → 旋转/切页不重建 element。
  @override
  Widget videoArea() => KeyedSubtree(key: _videoGlobalKey, child: _remoteCanvas());

  @override
  Widget gameButtons(Size area) {
    try {
      // 1.5.50 游戏模式布局：左侧虚拟摇杆（W/A/S/D 方向）常驻；右侧按键 = 自定义态用 yy_game_buttons（不补默认三键），
      // 否则用默认 A/B/X 三圆键（横屏 64 / 竖屏 58，镜像 L）。默认态三键为圆形；自定义按键为圆角方形。
      final landscape = _isLandscapeNow();
      final l = _defaultGameLayoutFor(area);
      final btns = (_gameCustom || _gameEditing) ? _gameButtons : l.buttons;
      final placements = resolveCustomGameButtons(area: area, landscape: landscape, custom: btns);
      final js = _gameJoySize;
      final joy = Offset(l.joystick.dx * area.width, l.joystick.dy * area.height);
      return Stack(
        clipBehavior: Clip.none,
        children: [
          GameButtonsLayer(
            placements: placements,
            editing: _gameEditing,
            selectedId: _gameSelId,
            roundButtons: !_gameCustom,
            onKeyDown: _sendGameKeyDown,
            onKeyUp: _sendGameKeyUp,
            onSelect: _onGameSelect,
            onMoveBy: (id, d) => _onGameMoveBy(id, d, area),
            onResizeBy: _onGameResizeBy,
            onDragEnd: (_) => _onGameDragEnd(),
          ),
          Positioned(
            left: joy.dx - js / 2,
            top: joy.dy - js / 2,
            width: js,
            height: js,
            child: IgnorePointer(
              ignoring: _gameEditing,
              child: Opacity(
                opacity: _gameEditing ? 0.35 : 1.0,
                child: JoystickPad(
                  key: const ValueKey('game-joystick'),
                  size: js,
                  opacity: _gameJoyOpacity,
                  onVector: _onGameJoyVector,
                ),
              ),
            ),
          ),
        ],
      );
    } catch (e, st) {
      debugPrint('[game] layer build error (non-fatal): $e\n$st');
      Updater.nativeLog('[game] layer build error: $e');
      return const SizedBox.shrink();
    }
  }

  @override
  bool isEditing() => _gameEditing;

  @override
  Widget editEntry() {
    return Semantics(
      button: true,
      label: '游戏布局设置',
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: _enterGameEdit,
        child: Container(
          constraints: const BoxConstraints(minHeight: 44, minWidth: 48),
          padding: const EdgeInsets.symmetric(horizontal: 12),
          alignment: Alignment.center,
          decoration: BoxDecoration(
            color: const Color(0xE61B1F35),
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: Colors.white.withValues(alpha: 0.18)),
          ),
          child: const Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(Icons.tune_rounded, size: 14, color: Color(0xFFB3A7FF)),
              SizedBox(width: 5),
              Text('设置', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: Color(0xFFEFF1FB), height: 1.2)),
            ],
          ),
        ),
      ),
    );
  }

  /// 1.5.50：游戏设置弹层入口（摇杆大小/透明度滑杆 + 恢复默认布局）。
  @override
  Widget gameSettingsEntry() {
    return Semantics(
      button: true,
      label: '摇杆设置',
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: _openGameSettings,
        child: Container(
          constraints: const BoxConstraints(minHeight: 44, minWidth: 48),
          padding: const EdgeInsets.symmetric(horizontal: 12),
          alignment: Alignment.center,
          decoration: BoxDecoration(
            color: const Color(0xE61B1F35),
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: Colors.white.withValues(alpha: 0.18)),
          ),
          child: const Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(Icons.settings_rounded, size: 14, color: Color(0xFFB3A7FF)),
              SizedBox(width: 5),
              Text('摇杆', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: Color(0xFFEFF1FB), height: 1.2)),
            ],
          ),
        ),
      ),
    );
  }

  /// 1.5.50：设置弹层（规范 5.2/6 节）——滑杆即时预览并写 prefs；编辑按键 → 生效列表写入 yy_game_buttons（转自定义态）；
  /// 「恢复默认布局」→ 清空 yy_game_buttons（key 移除）+ 摇杆 150/0.55。弹层打开前先松开摇杆按住的方向（不发键）。
  Future<void> _openGameSettings() async {
    _releaseGameJoyKeys();
    await showDialog<void>(
      context: context,
      builder: (ctx) => GameSettingsDialog(
        buttons: _effectiveGameButtons(),
        wasdSize: _gameWasdSize,
        customState: _gameCustom,
        joystickSize: _gameJoySize,
        joystickOpacity: _gameJoyOpacity,
        onChanged: (buttons, wasdSize) {
          setState(() {
            _gameButtons = buttons;
            _gameWasdSize = wasdSize;
            _gameCustom = true; // 规范 6 节：首次编辑（含默认态 A/B/X）→ 写入 yy_game_buttons，转入自定义态
          });
          unawaited(_persistGameLayout());
        },
        onWasdSizeChanged: (wasdSize) {
          setState(() => _gameWasdSize = wasdSize);
          unawaited(_persistGameLayout());
        },
        onJoystickChanged: (size, opacity) {
          setState(() {
            _gameJoySize = size.clamp(kGameJoyMinSize, kGameJoyMaxSize).toDouble();
            _gameJoyOpacity = opacity.clamp(kGameJoyMinOpacity, kGameJoyMaxOpacity).toDouble();
          });
          unawaited(_persistGameLayout());
        },
        onResetDefault: _resetGameLayout,
      ),
    );
  }

  @override
  Widget editBar() {
    String label = '';
    String key = '';
    double size = kGameBtnDefaultSize;
    var has = false;
    final sel = _gameSelId;
    if (sel != null) {
      if (sel == 'W' || sel == 'A' || sel == 'S' || sel == 'D') {
        label = sel;
        key = sel;
        size = _gameWasdSize;
        has = true;
      } else {
        final idx = int.tryParse(sel.substring(1)) ?? -1;
        if (idx >= 0 && idx < _gameButtons.length) {
          final b = _gameButtons[idx];
          label = b.label;
          key = gameKeyLabel(b.vk);
          size = b.clampedSize;
          has = true;
        }
      }
    }
    return GameEditBar(
      // 1.5.9：拖拽按钮时自动折叠为小胶囊（仅「完成」），松手恢复顶部紧凑条
      collapsed: _gameDragging,
      selectedLabel: label,
      selectedKey: key,
      selectedSize: size,
      hasSelection: has,
      onDone: () => _exitGameEdit(save: true),
      onReset: _resetGameLayout,
      onCancel: () => _exitGameEdit(save: false),
      onAdd: _onEditAdd,
      onDelete: _onEditDelete,
      onLabelSubmitted: _onEditLabel,
      onKeySubmitted: _onEditKey,
      onSizeDelta: (d) {
        if (sel != null) _onGameResizeBy(sel, d.toDouble());
      },
      presets: _gamePresets,
      currentPresetName: _gamePresetName,
      onSavePreset: _saveGamePreset,
      onOverwritePreset: _overwriteGamePreset,
      onApplyPreset: _applyGamePreset,
      onRenamePreset: _renameGamePreset,
      onDeletePreset: _deleteGamePreset,
    );
  }

  /// 两页共用的会话浮层（区域/窗口徽标、选区层、网络/画质浮层、底部面板、窗口抽屉、工具栏——工具栏永远最上层）。
  @override
  List<Widget> chrome({required bool portraitGame, required double gameTop}) {
    final pt = padTop();
    final pb = padBottom();
    final pr = panelReserve();
    final double overlayAnchor = sessionOverlayTop(padTop: pt, collapsed: _barCollapsed, expandedBarHeight: _topBarH);
    final bool badgeAtTop = (_region.active && !_regionSelecting) || _winModeActive || (_winState?.min ?? false);
    return <Widget>[
        // 1.5.60：帧率 · 延迟 · 丢包小字 —— 跟随**实际视频显示矩形**（contain 后）左上角内缩 8dp/6dp，不再贴屏幕左上角
        // （之前固定 left:14/top 落在左右黑边上，黑字黑底看不见）。展开态用现有 sessionOverlayTop/顶栏下沿做下限（取 max 避开顶栏）；
        // 收起态避开顶部居中胶囊；竖屏游戏模式加 gameTop 偏移；区域选区时不显示（保持原条件）。黑色字体 + 半透明浅底（深色画面也看得清）。
        if (_connected && !_regionSelecting)
          Positioned.fill(
            child: IgnorePointer(
              child: LayoutBuilder(
                builder: (ctx, c) {
                  final bool gamePortrait = portraitGame && gameTop > 0;
                  final double areaTop = gamePortrait ? gameTop : 0.0;
                  final double areaH = (gamePortrait
                          ? gameVideoH()
                          : (c.maxHeight - pr))
                      .clamp(0.0, c.maxHeight)
                      .toDouble();
                  final double expandedTop = overlayAnchor + (badgeAtTop ? 34 : 2);
                  final double collapsedPillBottom = pt + 3 + 32; // 收起态居中胶囊（高 32）下沿
                  double left = 14;
                  double top = _barCollapsed ? (collapsedPillBottom + 2) : expandedTop;
                  if (areaH > 0 && c.maxWidth > 0) {
                    final vs = (_remote.videoWidth > 0 && _remote.videoHeight > 0) ? Size(_remote.videoWidth.toDouble(), _remote.videoHeight.toDouble()) : null;
                    if (vs != null && vs.width > 0 && vs.height > 0) {
                      final rect = videoContainRect(Size(c.maxWidth, areaH), vs);
                      left = rect.left + 8;
                      top = areaTop + rect.top + 6;
                      if (!_barCollapsed) {
                        // 展开态：不低于顶栏/徽标下沿
                        if (top < expandedTop) top = expandedTop;
                      } else {
                        // 收起态：若与顶部居中胶囊在水平/高度上重叠 → 下移到胶囊下沿之下
                        final centerX = c.maxWidth / 2;
                        final overlapsPill = (left + 110 > centerX - 80) && (left < centerX + 80);
                        if (overlapsPill && top < collapsedPillBottom + 2) top = collapsedPillBottom + 2;
                      }
                      // 不超出视频矩形下沿（保留一行行高）
                      final bottomLimit = areaTop + rect.bottom - 18;
                      if (bottomLimit > areaTop && top > bottomLimit) top = bottomLimit;
                    }
                  }
                  return Stack(
                    children: [
                      Positioned(
                        left: left,
                        top: top,
                        child: Container(
                          padding: const EdgeInsets.symmetric(horizontal: 5, vertical: 2),
                          decoration: BoxDecoration(
                            color: Colors.white.withValues(alpha: 0.66),
                            borderRadius: BorderRadius.circular(6),
                            border: Border.all(color: Colors.black.withValues(alpha: 0.10)),
                          ),
                          child: Text(
                            _fpsLatencyOverlayText(),
                            key: const ValueKey('fps-latency-overlay'),
                            style: const TextStyle(
                              fontSize: 10,
                              fontWeight: FontWeight.w600,
                              color: Colors.black,
                              height: 1.2,
                            ),
                          ),
                        ),
                      ),
                    ],
                  );
                },
              ),
            ),
          ),
        // 区域模式徽标 +「全屏」（选区模式时不显示）
        if (_region.active && !_regionSelecting)
          Positioned(
            top: sessionOverlayTop(padTop: pt, collapsed: _barCollapsed, expandedBarHeight: _topBarH) + 4,
            left: 14,
            child: RegionModeBadge(region: _region, onFullscreen: _fullscreenRegion),
          ),
        // 窗口模式徽标 +「整屏」（1.5.3；窗口最小化 → 提示「窗口已最小化，显示整屏」按主机实际状态显示）
        if (_winModeActive || (_winState?.min ?? false))
          Positioned(
            top: sessionOverlayTop(padTop: pt, collapsed: _barCollapsed, expandedBarHeight: _topBarH) + 4,
            left: 14,
            child: WindowModeBadge(
              title: _winState?.title ?? '',
              minimized: _winState?.min ?? false,
              onFullscreen: _selectFullWindow,
            ),
          ),
        // 选区模式：半透明遮罩（吞掉视频区外触摸，避免误触远程）+ 视频显示矩形上的选区遮罩
        if (_regionSelecting) Positioned.fill(child: _buildRegionSelectLayer(pr, portraitGame: portraitGame, topInset: portraitGame ? gameTop : pt)),
        // 画质浮层打开时：点浮层外任意位置关闭（顶部工具条在它之上，仍可点击 / 再点画质按钮关闭）。
        if (_showQualityPanel)
          Positioned.fill(
            child: GestureDetector(
              behavior: HitTestBehavior.translucent,
              onTap: () => setState(() => _showQualityPanel = false),
              child: const SizedBox.expand(),
            ),
          ),
        if (_showNetPanel)
          Positioned(
            // 展开条按实测高度、收起胶囊 32 高；面板紧跟在其下方。
            top: sessionOverlayTop(padTop: pt, collapsed: _barCollapsed, expandedBarHeight: _topBarH),
            left: 11,
            right: 11,
            child: Listener(
              behavior: HitTestBehavior.opaque,
              child: _networkPanel(),
            ),
          ),
        // 1.5.9：编辑模式下隐藏「控制端声音已开启」轻提示（不再挡左下按钮；非编辑态照旧）
        // 1.5.50：游戏模式下隐藏（会压住左下摇杆）；正常模式照旧
        if (_connected && !_showPanel && !portraitGame && !_gameEditing && !_gameMode)
          Positioned(
            left: 14,
            bottom: 18 + pb,
            child: Container(
              height: 28,
              padding: const EdgeInsets.symmetric(horizontal: 10),
              decoration: BoxDecoration(
                color: Colors.white.withValues(alpha: 0.68),
                borderRadius: BorderRadius.circular(999),
                border: Border.all(color: Colors.white.withValues(alpha: 0.78)),
                boxShadow: const [BoxShadow(color: Color(0x1A48508A), blurRadius: 18, offset: Offset(0, 8))],
              ),
              child: const Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Icon(Icons.volume_up_rounded, size: 13, color: Color(0xFF666FDF)),
                  SizedBox(width: 6),
                  Text('控制端声音已开启', style: TextStyle(fontSize: 9, fontWeight: FontWeight.w600, color: Color(0xFF667089), height: 1)),
                ],
              ),
            ),
          ),
        if (_showPanel)
          Positioned(
            left: 0,
            right: 0,
            bottom: 0,
            child: Listener(
              behavior: HitTestBehavior.opaque,
              child: _sessionPanel(MediaQuery.of(context).padding),
            ),
          ),
        // 画质浮层（Popover）：锚在顶部工具条下方右侧，宽度 260~300 或 屏宽-24，内部可滚动。
        if (_showQualityPanel)
          Positioned(
            top: sessionOverlayTop(padTop: pt, collapsed: _barCollapsed, expandedBarHeight: _topBarH),
            right: 11,
            child: SizedBox(
              width: ((MediaQuery.of(context).size.width - 24) < 300) ? (MediaQuery.of(context).size.width - 24) : 300,
              child: Listener(
                behavior: HitTestBehavior.opaque,
                child: ValueListenableBuilder<int>(
                  valueListenable: _qualitySheetTick,
                  builder: (ctx, _, _) => _buildQualityPanel(),
                ),
              ),
            ),
          ),
        // 1.5.3 窗口列表抽屉：右侧滑出深色半透明面板（点左侧遮罩关闭）；只在会话里；工具栏仍在它之上
        if (_winPanelOpen)
          Positioned.fill(
            child: Stack(
              children: [
                Positioned.fill(
                  child: GestureDetector(
                    behavior: HitTestBehavior.opaque,
                    onTap: _closeWindowPanel,
                    child: const ColoredBox(color: Color(0x66000000)),
                  ),
                ),
                Positioned(
                  top: 0,
                  right: 0,
                  bottom: 0,
                  width: (MediaQuery.of(context).size.width * 0.42).clamp(280.0, 360.0).toDouble(),
                  child: WindowPanel(
                    wins: _wins,
                    currentId: _winState?.id ?? 0,
                    windowActive: _winModeActive,
                    query: _winQuery,
                    loading: _winListLoading,
                    gotList: _winListGot,
                    unsupported: _winListUnsupported,
                    onQueryChanged: (v) => setState(() => _winQuery = v),
                    onClose: _closeWindowPanel,
                    onSelect: _selectWindow,
                    onFull: _selectFullWindow,
                  ),
                ),
              ],
            ),
          ),
        // 1.5.1 工具栏/状态条永远在 Stack 最上层（在视频、游戏按键、浮层、窗口抽屉之上；半透明深色底，视频上可读可点）
        Positioned(
          top: pt + 6,
          left: 11,
          right: 11,
          child: _barCollapsed ? _sessionCollapsedBar() : _sessionTopBar(),
        ),
    ];
  }

  /// 选区模式层：整屏半透明遮罩 + 位于视频画面显示矩形（contain，黑边外不选）上的 RegionSelectOverlay。
  Widget _buildRegionSelectLayer(double panelReserve, {bool portraitGame = false, double topInset = 0}) {
    final vw = _remote.videoWidth, vh = _remote.videoHeight;
    final frame = _hostFrameSize();
    final effective = (vw > 0 && vh > 0) ? Size(vw.toDouble(), vh.toDouble()) : null;
    final videoSize = effective ?? frame;
    final Rect? initial = _region.active
        ? Rect.fromLTRB(
            _region.x / frame.width,
            _region.y / frame.height,
            (_region.x + _region.w) / frame.width,
            (_region.y + _region.h) / frame.height,
          )
        : null;
    return LayoutBuilder(
      builder: (context, constraints) {
        final canvasH = portraitGame ? _portraitGameVideoHeight(topInset) : max(0.0, constraints.maxHeight - panelReserve);
        final rect = videoContainRect(Size(constraints.maxWidth, canvasH), videoSize);
        return Stack(
          fit: StackFit.expand,
          children: [
            Positioned.fill(
              child: GestureDetector(
                behavior: HitTestBehavior.opaque,
                onTap: () {},
                child: const ColoredBox(color: Color(0x33000000)),
              ),
            ),
            if (rect.width > 1 && rect.height > 1)
              Positioned(
                left: rect.left,
                top: topInset + rect.top,
                width: rect.width,
                height: rect.height,
                child: RegionSelectOverlay(
                  displaySize: rect.size,
                  frameSize: frame,
                  initial: initial,
                  onConfirm: _confirmRegion,
                  onCancel: _cancelRegionSelect,
                ),
              ),
          ],
        );
      },
    );
  }

  /// 连接过程 / 无画面提示层：任何 loading 状态都有文字（主状态 + 细节），
  /// 已连接但 2.5s 无首帧时显示警示图标、明确原因与「重试 / 断开」按钮，不再无限转圈。
  Widget _buildConnectOverlay() {
    final warning = _noFrameWarning;
    final fatal = warning;
    final mainText = (_connected && !warning) ? '等待画面…' : _status;
    final detailText = _statusDetail;
    return Container(
      color: Colors.black.withValues(alpha: fatal ? 0.78 : 0.45),
      alignment: Alignment.center,
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 28),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Container(
              width: 46,
              height: 46,
              decoration: BoxDecoration(
                color: fatal ? const Color(0x33FFC46B) : Colors.white.withValues(alpha: 0.10),
                borderRadius: BorderRadius.circular(14),
                border: Border.all(color: fatal ? const Color(0x66FFC46B) : Colors.white.withValues(alpha: 0.16)),
              ),
              child: Icon(
                fatal ? Icons.warning_amber_rounded : Icons.desktop_windows_outlined,
                size: 23,
                color: fatal ? const Color(0xFFFFC46B) : Colors.white70,
              ),
            ),
            const SizedBox(height: 14),
            if (!fatal) ...[
              const SizedBox(
                width: 20,
                height: 20,
                child: CircularProgressIndicator(strokeWidth: 2, color: Colors.white70),
              ),
              const SizedBox(height: 12),
            ],
            Text(
              mainText,
              textAlign: TextAlign.center,
              maxLines: 4,
              overflow: TextOverflow.ellipsis,
              style: TextStyle(
                color: fatal ? const Color(0xFFFFE1B0) : Colors.white,
                fontSize: 12.5,
                fontWeight: FontWeight.w600,
                height: 1.5,
              ),
            ),
            if (detailText.isNotEmpty) ...[
              const SizedBox(height: 8),
              Text(
                detailText,
                textAlign: TextAlign.center,
                maxLines: 4,
                overflow: TextOverflow.ellipsis,
                style: const TextStyle(color: Color(0xFFB9C1D6), fontSize: 11, height: 1.5),
              ),
            ],
            if (fatal) ...[
              const SizedBox(height: 14),
              Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  _darkActionButton('重试', _retryConnection),
                  const SizedBox(width: 10),
                  _darkActionButton('断开', _disconnect),
                ],
              ),
            ],
          ],
        ),
      ),
    );
  }

  Widget _darkActionButton(String label, VoidCallback onTap) {
    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: onTap,
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 18, vertical: 8),
        decoration: BoxDecoration(
          color: Colors.white.withValues(alpha: 0.14),
          borderRadius: BorderRadius.circular(10),
          border: Border.all(color: Colors.white.withValues(alpha: 0.28)),
        ),
        child: Text(label, style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: Colors.white, height: 1.2)),
      ),
    );
  }

  Widget _remoteCanvas() {
    return LayoutBuilder(
      builder: (ctx, constraints) {
        final prevW = _lastW, prevH = _lastH;
        _lastW = constraints.maxWidth;
        _lastH = constraints.maxHeight;
        if (prevW > 0 && prevH > 0 && (prevW != _lastW || prevH != _lastH)) {
          // 1.5.4 旋转/布局变化日志：视频区尺寸变了，但视频视图（GlobalKey）保持同一个（不重建）
          final msg = '[rotate] layout ${prevW.toInt()}x${prevH.toInt()} → ${_lastW.toInt()}x${_lastH.toInt()} orientation=${_isLandscapeNow() ? 'landscape' : 'portrait'} videoView=stable engine=webrtc';
          debugPrint(msg);
          Updater.nativeLog(msg);
        }
        // 画面区尺寸变化（横竖屏旋转、键盘弹出/收起、文本面板展开/收起）：
        // 复位缩放/平移，按新的画面区重新 contain，保证完整显示整个视频而不是停留在旧位置的裁切画面。
        if (prevW > 0 && prevH > 0 && (prevW != _lastW || prevH != _lastH) && (_zoom != 1.0 || _pan != Offset.zero) && !_zoomResetScheduled) {
          _zoomResetScheduled = true;
          WidgetsBinding.instance.addPostFrameCallback((_) {
            _zoomResetScheduled = false;
            if (!mounted || !_sessionUi) return;
            _resetZoom();
          });
        }
        final vw = _remote.videoWidth, vh = _remote.videoHeight;
        final videoSize = (vw > 0 && vh > 0) ? Size(vw.toDouble(), vh.toDouble()) : const Size(1920, 1080);
        final showVideo = _rendererReady && _remote.srcObject != null;
        final showVideoFrame = showVideo && vw > 0 && vh > 0;
        // 没有可用视频帧、或已连接但还没收到首帧（可能锁屏）时显示文字提示层，不再只黑屏转圈。
        final showConnectOverlay = !showVideoFrame || !_firstFrameSeen || _noFrameWarning;
        final videoChild = ColoredBox(
          color: Colors.black,
          // 视频按 contain 矩形摆放（与触摸/指针映射共用 videoContainRect），完整显示不裁切；
          child: ContainedVideoViewport(
            videoSize: videoSize,
            child: showVideoFrame
                ? RTCVideoView(_remote, objectFit: RTCVideoViewObjectFit.RTCVideoViewObjectFitContain, mirror: false)
                : const SizedBox.shrink(),
          ),
        );
        final zoomedChild = Transform.translate(
          offset: _pan,
          child: Transform.scale(scale: _zoom, child: videoChild),
        );
        // 操控与缩放共用一套原始指针监听：
        //   · 单指：点击=左键、拖动=左键拖拽、长按=右键（保持原行为）
        //   · 双指：捏合缩放 + 拖动平移（任意时候可用，无需切换查看模式）
        // 坐标统一经 _toNorm -> _invTransform 按当前缩放/平移逆变换映射。
        return ClipRect(
          child: Stack(
            fit: StackFit.expand,
            children: [
              Listener(
                behavior: HitTestBehavior.opaque,
                onPointerDown: _onPointerDown,
                onPointerMove: _onPointerMove,
                onPointerUp: _onPointerUp,
                onPointerCancel: (e) => _onPointerUp(e, isCancel: true),
                onPointerSignal: _onPointerSignal,
                child: zoomedChild,
              ),
              // 对端鼠标指针叠加层（在 RTCVideoView 的 contain 矩形内，按缩放/平移后的位置绘制）；
              // IgnorePointer 不拦截触摸，操控手势照常落在下层 Listener。
              Positioned.fill(
                child: IgnorePointer(
                  child: CustomPaint(
                    painter: _RemoteCursorPainter(
                      cursor: _cursor,
                      viewSize: Size(constraints.maxWidth, constraints.maxHeight),
                      zoom: _zoom,
                      pan: _pan,
                      videoSize: videoSize,
                    ),
                  ),
                ),
              ),
              // 连接/加载/无画面提示层（不随缩放/平移变换，文字始终可读；带重试/断开按钮）。
              if (showConnectOverlay) Positioned.fill(child: _buildConnectOverlay()),
            ],
          ),
        );
      },
    );
  }

  /// 1.5.8：视频通道独立 chip。
  String _videoChannelChipText() {
    if (!_connected) return '';
    return 'WebRTC';
  }
  /// 1.5.5：当前画质摘要（真实状态：解码/画面尺寸、实际 fps、超分/显示路径）。正常/游戏两页状态栏都显示。
  String _qualityChipText() {
    return _qualityLabel;
  }
  String _qualityFullText() {
    final fps = _displayFps == null ? '--' : _displayFps!.toStringAsFixed(1);
    return '$_qualityLabel · ${_remote.videoWidth}x${_remote.videoHeight} · $fps';
  }
  Widget _sessionTopBar() {
    final vw = _remote.videoWidth;
    final vh = _remote.videoHeight;
    // 规格行：H.264 · 分辨率 · 「目标 <目标fps> · 实际 <实际fps>」· 抖动 · 丢包；
    // 实际帧率长期低于目标 70% 时追加「实际仅 Xfps · 受采集/编码/带宽限制」。
    final spec = sessionSpecText(
      videoWidth: vw,
      videoHeight: vh,
      targetFps: _qualityFps,
      actualFpsText: _displayFpsText, // 1.5.50：安全桌面期间用主机下发 fps 文本
      jitterMs: _jitterMs,
      lossPct: _lossPct,
      fpsLowHint: _fpsLowHint,
      codec: 'H.264',
    );
    return SessionTopBar(
      key: _topBarKey,
      connected: _connected,
      noFrameWarning: _noFrameWarning,
      status: _status,
      // 1.5.8：顶栏传输 pill 显示 WebRTC ICE/路由的连接方式（局域网/直连/中继）；视频通道独立 chip 显示
      transport: _transport,
      latencyText: _latencyLabel(),
      latencyHigh: _rttMs != null && _rttMs! >= 150,
      showNetPanel: _showNetPanel,
      onLatencyTap: () => setState(() {
        _showNetPanel = !_showNetPanel;
        if (_showNetPanel) _showQualityPanel = false;
      }),
      onCollapse: () => setState(() {
        _barCollapsed = true;
        _showQualityPanel = false;
      }),
      onDisconnect: _disconnect,
      qualityLabel: _qualityDisplayLabel(),
      onQualityTap: _toggleQualityPanel,
      spec: spec,
      zoom: _zoom,
      isLandscape: _isLandscapeNow(),
      panelOpen: _showPanel,
      onRotate: _toggleOrientation,
      onKeyboardTap: _toggleTextPanel,
      onZoomReset: _resetZoom,
      regionActive: _region.active || _regionSelecting,
      onRegionTap: _toggleRegionSelect,
      gameActive: _gameMode,
      onGameTap: () => _setGameMode(!_gameMode),
      winActive: _winModeActive,
      onWinTap: _openWindowPanel,
      // 1.5.50：游戏模式里「摇杆设置 / 布局编辑」收进顶栏「更多」菜单
      onGameSettingsTap: _openGameSettings,
      onEditLayoutTap: _enterGameEdit,
      qualityChip: _qualityChipText(),
      videoChannelChip: _videoChannelChipText(),
      // 1.5.50（A）：新设计状态栏（结构化遥测 + 回退/通道/窄屏宽度）
      telemetry: SessionTelemetry(
        codec: 'H.264',
        targetFps: _qualityFps,
        actualFpsText: _displayFpsText, // 1.5.50：安全桌面期间用主机下发 fps 文本
        jitterMs: _jitterMs,
        lossPct: _lossPct,
        fpsLowHint: _fpsLowHint,
        resolution: (_remote.videoWidth > 0 && _remote.videoHeight > 0)
        ? '${_remote.videoWidth}x${_remote.videoHeight}'
            : '',
        qualityChip: _qualityChipText(),
        qualityFull: _qualityFullText(),
        spec: spec,
      ),
      barWidth: MediaQuery.of(context).size.width,
    );
  }

  /// 收起状态：只保留一个小胶囊（已连接 · 传输方式 · 延迟），点它展开；旁边是旋转与 1:1。
  Widget _sessionCollapsedBar() {
    return SessionCollapsedBar(
      connected: _connected,
      noFrameWarning: _noFrameWarning,
      status: _status,
      // 1.5.8：收起态同样保留连接方式（局域网/直连/中继）；视频通道单独 chip
      transport: _transport,
      latencyText: _latencyLabel(),
      latencyHigh: _rttMs != null && _rttMs! >= 150,
      zoom: _zoom,
      onExpand: () => setState(() => _barCollapsed = false),
      onRotate: _toggleOrientation,
      onZoomReset: _resetZoom,
      qualityChip: _qualityChipText(),
      videoChannelChip: _videoChannelChipText(),
    );
  }

  /// 网络状态浮层：ms（RTT）/ frm（帧延迟估算）/ FPS / Mbps / loss% / 连接方式。
  Widget _networkPanel() {
    final ms = _rttMs == null ? '--' : '${_rttMs!.round()} ms';
    final frm = _frameDelayMs == null ? '--' : '${_frameDelayMs!.round()} ms';
    // 1.5.4：FPS 显示 1 位小数（如 59.8）
    // 1.5.50：安全桌面（helper 主源）期间 FPS / Mbps 改用主机经 data channel 下发的真实统计（_displayFps / _displayMbps）
    final dfps = _displayFps;
    final dmps = _displayMbps;
    final fps = dfps == null ? '--' : (_secureStatsActive ? dfps.toStringAsFixed(1) : '${dfps.round()}');
    final mbps = dmps == null ? '--' : dmps.toStringAsFixed(1);
    final loss = _lossPct == null ? '--' : '${_lossPct!.toStringAsFixed(1)}%';
    // 1.5.8：连接方式 = WebRTC ICE/路由（局域网 (LAN) / 直连 (P2P) / 中继 (TURN)），无连接 '--'；与视频通道独立
    final conn = _transport == '-' ? '--' : _transport;
    return Container(
      padding: const EdgeInsets.fromLTRB(14, 10, 8, 12),
      decoration: BoxDecoration(
        color: const Color(0xE61B1F35),
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: Colors.white.withValues(alpha: 0.14)),
        boxShadow: const [BoxShadow(color: Color(0x3D1C2246), blurRadius: 26, offset: Offset(0, 12))],
      ),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              const Icon(Icons.monitor_heart_outlined, size: 13, color: Color(0xFF8FE3C0)),
              const SizedBox(width: 6),
              const Text('网络状态', style: TextStyle(fontSize: 11, fontWeight: FontWeight.w700, color: Color(0xFFF2F4FF), height: 1)),
              const Spacer(),
              GestureDetector(
                behavior: HitTestBehavior.opaque,
                onTap: () => setState(() => _showNetPanel = false),
                child: const Padding(
                  padding: EdgeInsets.all(5),
                  child: Icon(Icons.close_rounded, size: 14, color: Color(0xFFBFC7E4)),
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          // 1.5.4：最上面「视频通道」行 —— WebRTC
          Row(
            children: [
              Container(
                width: 7,
                height: 7,
                decoration: BoxDecoration(
                  shape: BoxShape.circle,
                  color: const Color(0xFF9BA4B8),
                ),
              ),
              const SizedBox(width: 6),
              const Text('视频通道', style: TextStyle(fontSize: 9, fontWeight: FontWeight.w600, color: Color(0xFF9BA4B8), height: 1.2)),
              const SizedBox(width: 8),
              Text(
                'WebRTC',
                style: const TextStyle(fontSize: 11, fontWeight: FontWeight.w700, color: Color(0xFFF2F4FF), height: 1.2),
              ),
            ],
          ),
          const SizedBox(height: 4),
          // 1.5.5：当前画质摘要（完整信息：分辨率/实际↔目标 fps/超分开→上采样输出尺寸/直出/超分不可用）
          Text(
            '当前画质：${_qualityFullText()}',
            key: const ValueKey('quality-summary-full'),
            maxLines: 2,
            overflow: TextOverflow.ellipsis,
            style: const TextStyle(fontSize: 11, fontWeight: FontWeight.w600, color: Color(0xFFDDE2F5), height: 1.3),
          ),
          const SizedBox(height: 8),
          Wrap(
            spacing: 10,
            runSpacing: 8,
            children: [
              _netStat('ms（延迟）', ms),
              _netStat('frm（帧延迟）', frm),
              _netStat('FPS', fps),
              _netStat('Mbps', mbps),
              _netStat('loss%', loss),
              _netStat('连接方式', conn, width: 104),
            ],
          ),
        ],
      ),
    );
  }

  Widget _netStat(String label, String value, {double width = 92}) {
    return SizedBox(
      width: width,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(label, style: const TextStyle(fontSize: 8.5, fontWeight: FontWeight.w600, color: Color(0xFF9BA4B8), height: 1.2)),
          const SizedBox(height: 3),
          Text(
            value,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: const TextStyle(fontSize: 11.5, fontWeight: FontWeight.w700, color: Color(0xFFF2F4FF), height: 1.2),
          ),
        ],
      ),
    );
  }

  /// 当前画质档位标签（720P 30 / 1080P 30 / 1080P 60 / 1080P 120 / 4K 120），点击也可打开画质弹层。
  Widget _sessionPanel(EdgeInsets pad) {
    return Container(
      key: _panelKey,
      padding: EdgeInsets.fromLTRB(14, 7, 14, 12 + pad.bottom),
      decoration: const BoxDecoration(
        color: Colors.white,
        borderRadius: BorderRadius.vertical(top: Radius.circular(24)),
        boxShadow: [BoxShadow(color: Color(0x29525C6E), blurRadius: 36, offset: Offset(0, -16))],
      ),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Center(
            child: Container(
              width: 34,
              height: 4,
              decoration: BoxDecoration(color: const Color(0xFFDDE2EE), borderRadius: BorderRadius.circular(999)),
            ),
          ),
          const SizedBox(height: 8),
          Row(
            children: [
              const Text('发送文本', style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w700, color: Color(0xFF2A3143), height: 1.4)),
              const Spacer(),
              const YYTag('手机端 · 软键盘增强', color: Color(0xFF5D55D9), background: Color(0xFFF0EDFF), height: 19, fontSize: 8.5),
            ],
          ),
          const SizedBox(height: 7),
          Row(
            children: [
              Expanded(
                child: Container(
                  height: 40,
                  padding: const EdgeInsets.symmetric(horizontal: 11),
                  decoration: BoxDecoration(
                    color: const Color(0xFFF9FAFE),
                    borderRadius: BorderRadius.circular(12),
                    border: Border.all(color: const Color(0xFFE9ECF6)),
                  ),
                  alignment: Alignment.centerLeft,
                  child: TextField(
                    controller: _textCtl,
                    focusNode: _textFocus,
                    style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w500, color: Color(0xFF303850)),
                    textInputAction: TextInputAction.send,
                    // 点击输入框：立即聚焦并在下一帧显式 show 软键盘（沉浸模式下也能弹起）。
                    onTap: _focusTextInput,
                    onTapOutside: _onTextTapOutside,
                    onSubmitted: (_) => _sendTextNow(),
                    decoration: const InputDecoration(
                      isDense: true,
                      border: InputBorder.none,
                      enabledBorder: InputBorder.none,
                      focusedBorder: InputBorder.none,
                      contentPadding: EdgeInsets.zero,
                      hintText: '输入要发送到电脑的文字',
                      hintStyle: TextStyle(fontSize: 12, fontWeight: FontWeight.w400, color: Color(0xFFA9B1C3)),
                    ),
                  ),
                ),
              ),
              const SizedBox(width: 7),
              SizedBox(
                width: 84,
                child: YYPrimaryButton(
                  label: '发送文本',
                  onTap: _sendTextNow,
                  height: 40,
                  radius: 12,
                  fontSize: 11.5,
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          Row(
            children: [
              // 桌面端 InputInjector 直接把这些值传给 java.awt.Robot.keyPress，
              // 因此使用 Java KeyEvent.VK_* 常量（VK_ENTER=10、VK_DELETE=127）。
              _keyBtn('回车', 10, accent: true),
              _keyBtn('退格', 8),
              _keyBtn('Esc', 27),
              _keyBtn('Tab', 9),
              _keyBtn('Del', 127),
              _keyBtn('←', 37, arrow: true),
              _keyBtn('↑', 38, arrow: true),
              _keyBtn('↓', 40, arrow: true),
              _keyBtn('→', 39, arrow: true),
            ],
          ),
          const SizedBox(height: 8),
          const Row(
            children: [
              Icon(Icons.info_outline_rounded, size: 11, color: Color(0xFF9BA4B8)),
              SizedBox(width: 5),
              Expanded(
                child: Text(
                  '手机端保留发送文本，可直接输入中文到电脑。',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(fontSize: 9, color: Color(0xFF8D96AA), height: 1.45),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _keyBtn(String label, int vk, {bool accent = false, bool arrow = false}) {
    return Expanded(
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 2),
        child: GestureDetector(
          behavior: HitTestBehavior.opaque,
          onTap: () => _tapKey(vk),
          child: Container(
            height: 34,
            alignment: Alignment.center,
            decoration: BoxDecoration(
              color: accent ? const Color(0xFFF4F2FF) : const Color(0xFFF8F9FD),
              borderRadius: BorderRadius.circular(9),
              border: Border.all(color: accent ? const Color(0xFFDDD9FF) : const Color(0xFFE8ECF6)),
            ),
            child: Text(
              label,
              maxLines: 1,
              overflow: TextOverflow.clip,
              style: TextStyle(
                fontSize: arrow ? 14 : 9.5,
                fontWeight: accent || arrow ? FontWeight.w700 : FontWeight.w600,
                color: accent ? const Color(0xFF5750D8) : (arrow ? const Color(0xFF6D65E2) : const Color(0xFF556079)),
                height: 1,
              ),
            ),
          ),
        ),
      ),
    );
  }
}

// ---------------------------------------------------------------------------
// 设备页
// ---------------------------------------------------------------------------
// ---------------------------------------------------------------------------
// 1.5.50：我的（底部 tab；账号卡 + 账号与安全 + 设置入口 → 设置二级页）
// ---------------------------------------------------------------------------
class ProfilePage extends StatefulWidget {
  const ProfilePage({super.key, required this.app, required this.onOpenSettings});

  final AppState app;

  /// 进入「设置」二级页（HomeShell 负责 push，带返回按钮、无底部导航）。
  final VoidCallback onOpenSettings;

  @override
  State<ProfilePage> createState() => _ProfilePageState();
}

class _ProfilePageState extends State<ProfilePage> {
  int _deviceCount = 0;
  bool _loadedDevices = false;

  @override
  void initState() {
    super.initState();
    widget.app.addListener(_onAppChanged);
    _loadDevices();
  }

  @override
  void dispose() {
    widget.app.removeListener(_onAppChanged);
    super.dispose();
  }

  void _onAppChanged() {
    if (!mounted) return;
    if (widget.app.loggedIn && !_loadedDevices) {
      _loadDevices();
    } else if (!widget.app.loggedIn) {
      _deviceCount = 0;
      _loadedDevices = false;
    }
    setState(() {});
  }

  /// 已绑定设备数（/api/v1/devices）；失败静默，不影响页面。
  Future<void> _loadDevices() async {
    if (!widget.app.loggedIn) return;
    try {
      final list = await widget.app.fetchDevices();
      if (!mounted) return;
      setState(() {
        _deviceCount = list.length;
        _loadedDevices = true;
      });
    } catch (_) {
      if (mounted) setState(() => _loadedDevices = true);
    }
  }

  /// 最近连接统计：今天 / 昨天 / N 天前 / —。
  String _recentStat() {
    final recents = widget.app.recents;
    if (recents.isEmpty) return '—';
    var t = 0;
    for (final r in recents) {
      if (r.lastAt > t) t = r.lastAt;
    }
    if (t <= 0) return '—';
    final d = DateTime.fromMillisecondsSinceEpoch(t);
    final now = DateTime.now();
    final today = DateTime(now.year, now.month, now.day);
    final that = DateTime(d.year, d.month, d.day);
    final diff = today.difference(that).inDays;
    if (diff <= 0) return '今天';
    if (diff == 1) return '昨天';
    if (diff < 30) return '$diff 天前';
    return '${d.month}/${d.day}';
  }

  Future<void> _openChangePassword() async {
    if (!widget.app.loggedIn) {
      showYYToast(context, '请先登录账号后再修改密码');
      return;
    }
    final ok = await showModalBottomSheet<bool>(
      context: context,
      isScrollControlled: true,
      backgroundColor: Colors.white,
      builder: (ctx) => _ChangePasswordSheet(app: widget.app),
    );
    if (!mounted || ok != true) return;
    showYYToast(context, '密码已修改，其他设备需重新登录');
  }

  Future<void> _logout() async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('退出登录'),
        content: const Text('退出后需要重新输入账号与密码。'),
        actions: [
          TextButton(onPressed: () => Navigator.of(ctx).pop(false), child: const Text('取消', style: TextStyle(color: YYColors.muted))),
          TextButton(onPressed: () => Navigator.of(ctx).pop(true), child: const Text('退出登录', style: TextStyle(color: YYColors.danger))),
        ],
      ),
    );
    if (ok == true) await widget.app.logout();
  }

  @override
  Widget build(BuildContext context) {
    final app = widget.app;
    final logged = app.loggedIn;
    return ListView(
      padding: const EdgeInsets.fromLTRB(18, 14, 18, 18),
      children: [
        // 品牌条 + 版本 chip
        Row(
          children: [
            const YYBrandLockup(logoSize: 30, brushSize: 25),
            const Spacer(),
            Container(
              height: 24,
              padding: const EdgeInsets.symmetric(horizontal: 9),
              decoration: BoxDecoration(
                color: Colors.white.withValues(alpha: 0.72),
                borderRadius: BorderRadius.circular(999),
                border: Border.all(color: Colors.white.withValues(alpha: 0.92)),
                boxShadow: YYColors.softShadow,
              ),
              child: const Center(child: Text('v$kAppVersion', style: TextStyle(fontSize: 9.5, fontWeight: FontWeight.w600, color: Color(0xFF7B8599), height: 1))),
            ),
          ],
        ),
        const SizedBox(height: 14),
        const Text('我的', style: TextStyle(fontSize: 25, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.3, letterSpacing: 0.2)),
        const SizedBox(height: 3),
        const Text('账号与设置', style: TextStyle(fontSize: 11, color: Color(0xFF8791A5), height: 1.6)),
        const SizedBox(height: 12),
        _accountCard(app, logged),
        if (logged) ...[
          const _GroupLabel('账号与安全'),
          YYCard(
            padding: const EdgeInsets.symmetric(horizontal: 13, vertical: 2),
            radius: 18,
            child: Column(
              children: [
                _row(icon: Icons.lock_outline_rounded, title: '修改密码', sub: '定期更换密码，保障账号安全', onTap: _openChangePassword),
                Container(height: 1, color: const Color(0xFFF0F2F8)),
                _row(icon: Icons.logout_rounded, title: '退出登录', sub: '退出后需重新输入账号与密码', danger: true, onTap: _logout),
              ],
            ),
          ),
          const _GroupLabel('设置'),
          YYCard(
            padding: const EdgeInsets.symmetric(horizontal: 13, vertical: 2),
            radius: 18,
            child: Column(
              children: [
                _row(icon: Icons.bar_chart_rounded, title: '连接与画质', sub: '画质档位 · 自动保存', onTap: widget.onOpenSettings),
                Container(height: 1, color: const Color(0xFFF0F2F8)),
                _row(icon: Icons.refresh_rounded, title: '体验', sub: '自动检查更新 · 仅 Wi-Fi 预加载视频', onTap: widget.onOpenSettings),
                Container(height: 1, color: const Color(0xFFF0F2F8)),
                _row(icon: Icons.info_outline_rounded, title: '关于', sub: '版本 $kAppVersion · 检查更新 · 用户协议', onTap: widget.onOpenSettings),
              ],
            ),
          ),
        ],
        const SizedBox(height: 20),
        const Center(
          child: Text('© 2026 依宇远程 · 轻松连接每一台设备', style: TextStyle(fontSize: 11, color: Color(0xFF8A94A6), height: 1.5)),
        ),
        const SizedBox(height: 6),
      ],
    );
  }

  Widget _accountCard(AppState app, bool logged) {
    return YYCard(
      padding: const EdgeInsets.fromLTRB(14, 14, 14, 12),
      radius: 22,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Container(
            padding: const EdgeInsets.all(12),
            decoration: BoxDecoration(
              gradient: const LinearGradient(begin: Alignment.topLeft, end: Alignment.bottomRight, colors: [Color(0xFFF3F0FF), Color(0xFFF1F6FF)]),
              borderRadius: BorderRadius.circular(16),
              border: Border.all(color: const Color(0xFFEAE7FF)),
            ),
            child: Row(
              children: [
                logged
                    ? YYAvatar(name: app.username, size: 52, showOnline: true)
                    : Container(
                        width: 52,
                        height: 52,
                        decoration: const BoxDecoration(shape: BoxShape.circle, color: YYColors.primarySoft),
                        child: const Icon(Icons.person_outline_rounded, size: 28, color: YYColors.primary),
                      ),
                const SizedBox(width: 12),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(logged ? app.username : '未登录', maxLines: 1, overflow: TextOverflow.ellipsis, style: const TextStyle(fontSize: 18, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.3)),
                      const SizedBox(height: 2),
                      Text(
                        logged ? (app.email.isEmpty ? '未填写邮箱' : app.email) : '登录后可同步设备列表与账号信息',
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(fontSize: 10.5, color: Color(0xFF7D879C), height: 1.45),
                      ),
                      if (logged) ...[
                        const SizedBox(height: 6),
                        const YYTag('手机控制端', color: Color(0xFF5E57DB), background: Color(0xFFEDEAFF), height: 20, fontSize: 9),
                      ],
                    ],
                  ),
                ),
              ],
            ),
          ),
          if (logged) ...[
            const SizedBox(height: 12),
            Row(
              children: [
                _stat('$_deviceCount 台', '已绑定设备'),
                _stat(_recentStat(), '最近连接'),
                _stat('正常', '账号状态', valueColor: YYColors.successDark),
              ],
            ),
          ] else ...[
            const SizedBox(height: 12),
            YYPrimaryButton(label: '去登录', onTap: app.leaveGuest, height: 46, radius: 14, fontSize: 14),
          ],
        ],
      ),
    );
  }

  Widget _stat(String value, String label, {Color? valueColor}) {
    return Expanded(
      child: Column(
        children: [
          Text(value, maxLines: 1, overflow: TextOverflow.ellipsis, style: TextStyle(fontSize: 15.5, fontWeight: FontWeight.w800, color: valueColor ?? YYColors.ink, height: 1.25)),
          const SizedBox(height: 2),
          Text(label, style: const TextStyle(fontSize: 10, color: Color(0xFF7D879C), height: 1.4)),
        ],
      ),
    );
  }

  Widget _row({required IconData icon, required String title, required String sub, VoidCallback? onTap, bool danger = false}) {
    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: onTap,
      child: ConstrainedBox(
        constraints: const BoxConstraints(minHeight: 58),
        child: Padding(
          padding: const EdgeInsets.symmetric(vertical: 8),
          child: Row(
            children: [
              Container(
                width: 32,
                height: 32,
                alignment: Alignment.center,
                decoration: BoxDecoration(color: danger ? const Color(0xFFFFF2EF) : const Color(0xFFF2EFFF), borderRadius: BorderRadius.circular(10)),
                child: Icon(icon, size: 16, color: danger ? const Color(0xFFE4786B) : const Color(0xFF5F66E3)),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      title,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(fontSize: 13, fontWeight: FontWeight.w700, color: danger ? const Color(0xFFD4665A) : const Color(0xFF2B3244), height: 1.4),
                    ),
                    const SizedBox(height: 1),
                    Text(sub, maxLines: 1, overflow: TextOverflow.ellipsis, style: const TextStyle(fontSize: 10, color: Color(0xFF939CB0), height: 1.45)),
                  ],
                ),
              ),
              const _Chevron(size: 16),
            ],
          ),
        ),
      ),
    );
  }
}

class DevicesPage extends StatefulWidget {
  const DevicesPage({
    super.key,
    required this.app,
    required this.onConnect,
    required this.onFile,
    this.devicesLoader,
    this.busyDevice,
    this.onCancelConnect,
    this.onAddDevice,
    this.onProfile,
  });

  final AppState app;
  final ValueChanged<String> onConnect;

  /// 1.5.50：右上头像点击 → 切到「我的」tab。
  final VoidCallback? onProfile;

  /// 点设备行「文件」：发起仅文件连接 (deviceId, 配对码, 设备名)。
  final void Function(String deviceId, String code, String deviceName) onFile;

  /// 设备列表数据源（默认 app.fetchDevices；测试可注入）。
  final Future<List<DeviceInfo>> Function()? devicesLoader;

  /// 正在连接中的设备 ID（卡片显示「连接中…」+ 取消）；null 表示无。
  final ValueNotifier<String?>? busyDevice;

  /// 取消进行中的连接（按钮「取消」）。
  final VoidCallback? onCancelConnect;

  /// 列表尾部「添加设备」入口。
  final VoidCallback? onAddDevice;

  @override
  State<DevicesPage> createState() => _DevicesPageState();
}

class _DevicesPageState extends State<DevicesPage> {
  Future<List<DeviceInfo>>? _future;
  bool _wasLoggedIn = false;
  SignalStatus _lastSignalStatus = SignalStatus.connecting;
  int _deviceCount = 0;
  final ValueNotifier<String?> _fallbackBusy = ValueNotifier<String?>(null);

  @override
  void initState() {
    super.initState();
    _wasLoggedIn = widget.app.loggedIn;
    _lastSignalStatus = widget.app.signalStatus.value;
    widget.app.addListener(_onAppChanged);
    widget.app.signalStatus.addListener(_onSignalStatus);
    if (_wasLoggedIn) _reload();
  }

  @override
  void dispose() {
    widget.app.removeListener(_onAppChanged);
    widget.app.signalStatus.removeListener(_onSignalStatus);
    _fallbackBusy.dispose();
    super.dispose();
  }

  /// 信令从离线恢复为在线时，自动刷新一次设备「在线/离线」（来自 /api/v1/devices 的 online）。
  void _onSignalStatus() {
    final cur = widget.app.signalStatus.value;
    final wasOffline = _lastSignalStatus == SignalStatus.offline;
    _lastSignalStatus = cur;
    if (!mounted) return;
    if (cur == SignalStatus.online && wasOffline && widget.app.loggedIn) {
      _reload();
    }
  }

  Future<List<DeviceInfo>> _fetchDevices() {
    final loader = widget.devicesLoader;
    final f = loader != null ? loader() : widget.app.fetchDevices();
    f.then((list) {
      if (mounted && list.length != _deviceCount) setState(() => _deviceCount = list.length);
    }).catchError((_) {});
    return f;
  }

  void _onAppChanged() {
    if (!mounted) return;
    if (widget.app.loggedIn != _wasLoggedIn) {
      _wasLoggedIn = widget.app.loggedIn;
      setState(() {
        _future = _wasLoggedIn ? _fetchDevices() : null;
      });
    } else if (_wasLoggedIn) {
      setState(() {});
    }
  }

  void _reload() {
    setState(() {
      _future = _fetchDevices();
    });
  }

  Future<void> _refresh() async {
    if (!widget.app.loggedIn) return;
    final f = _fetchDevices();
    setState(() => _future = f);
    try {
      await f;
    } catch (_) {}
  }

  /// 「文件」按钮：发起仅文件连接。最近连接里有配对码就直接用；没有则弹出「连接文件」底部弹层输入配对码。
  Future<void> _fileConnect(DeviceInfo d) async {
    final name = d.name.isNotEmpty ? d.name : '设备 ${d.id}';
    String code = '';
    for (final r in widget.app.recents) {
      if (r.deviceId == d.id && r.code.isNotEmpty) {
        code = r.code;
        break;
      }
    }
    if (code.isEmpty) {
      // 不用 TextEditingController（弹层退出动画期间不能提前 dispose）：用 onChanged 记录输入。
      var typed = '';
      final got = await showModalBottomSheet<String>(
        context: context,
        isScrollControlled: true,
        showDragHandle: true,
        backgroundColor: Colors.white,
        builder: (ctx) {
          final bottom = MediaQuery.of(ctx).viewInsets.bottom;
          return Padding(
            padding: EdgeInsets.fromLTRB(20, 4, 20, 20 + bottom),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Text('连接文件 · $name', style: const TextStyle(fontSize: 20, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.4)),
                const SizedBox(height: 6),
                const Text('只建立文件通道，不显示远程画面。', style: TextStyle(fontSize: 14, color: YYColors.muted, height: 1.5)),
                const SizedBox(height: 16),
                Container(
                  height: 52,
                  padding: const EdgeInsets.symmetric(horizontal: 14),
                  alignment: Alignment.centerLeft,
                  decoration: BoxDecoration(
                    color: YYColors.surface2,
                    borderRadius: BorderRadius.circular(12),
                    border: Border.all(color: YYColors.line),
                  ),
                  child: TextField(
                    autofocus: true,
                    keyboardType: TextInputType.number,
                    style: const TextStyle(fontSize: 16, color: YYColors.ink, letterSpacing: 2),
                    decoration: const InputDecoration(
                      isCollapsed: true,
                      border: InputBorder.none,
                      hintText: '输入配对码',
                      hintStyle: TextStyle(fontSize: 15, color: YYColors.faint, letterSpacing: 0),
                    ),
                    onChanged: (v) => typed = v,
                    onSubmitted: (v) => Navigator.of(ctx).pop(v.trim()),
                  ),
                ),
                const SizedBox(height: 16),
                YYPrimaryButton(label: '连接文件', height: 50, onTap: () => Navigator.of(ctx).pop(typed.trim())),
                const SizedBox(height: 8),
                YYSoftButton(label: '取消', height: 48, expand: true, onTap: () => Navigator.of(ctx).pop()),
              ],
            ),
          );
        },
      );
      if (!mounted || got == null || got.trim().isEmpty) return;
      code = got.trim();
    }
    widget.onFile(d.id, code, name);
  }

  static String _relativeTime(int ms) {
    if (ms <= 0) return '';
    final diff = DateTime.now().millisecondsSinceEpoch - ms;
    if (diff < 60 * 1000) return '刚刚';
    if (diff < 60 * 60 * 1000) return '${diff ~/ (60 * 1000)} 分钟前';
    if (diff < 24 * 60 * 60 * 1000) return '${diff ~/ (60 * 60 * 1000)} 小时前';
    return '${diff ~/ (24 * 60 * 60 * 1000)} 天前';
  }

  @override
  Widget build(BuildContext context) {
    final logged = widget.app.loggedIn;
    return RefreshIndicator(
      onRefresh: _refresh,
      color: YYColors.primary,
      child: ListView(
        physics: const AlwaysScrollableScrollPhysics(),
        padding: const EdgeInsets.fromLTRB(16, 12, 16, 24),
        children: [
          Row(
            children: [
              const YYBrandLockup(logoSize: 30, brushSize: 25),
              const Spacer(),
              // 1.5.50：头像点击进「我的」tab（未登录时仍进「我的」的未登录态）
              GestureDetector(
                behavior: HitTestBehavior.opaque,
                onTap: widget.onProfile,
                child: logged
                    ? YYAvatar(name: widget.app.username, size: 34, showOnline: true)
                    : const Icon(Icons.person_outline_rounded, size: 24, color: YYColors.muted),
              ),
            ],
          ),
          const SizedBox(height: 16),
          Row(
            crossAxisAlignment: CrossAxisAlignment.end,
            children: [
              const Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text('我的设备', style: TextStyle(fontSize: 26, height: 1.3, fontWeight: FontWeight.w700, color: YYColors.ink, letterSpacing: -0.2)),
                    SizedBox(height: 2),
                    Text('已绑定到账号的电脑', style: TextStyle(fontSize: 13, height: 1.5, color: YYColors.muted)),
                  ],
                ),
              ),
              if (logged && _deviceCount > 0)
                Container(
                  padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
                  decoration: BoxDecoration(color: YYColors.surface3, borderRadius: BorderRadius.circular(999)),
                  child: Text('$_deviceCount 台', style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: YYColors.muted, height: 1.2)),
                ),
            ],
          ),
          const SizedBox(height: 14),
          if (!logged) _loginPrompt() else _deviceList(),
        ],
      ),
    );
  }

  Widget _loginPrompt() {
    return YYCard(
      padding: const EdgeInsets.fromLTRB(18, 24, 18, 22),
      child: Column(
        children: [
          Container(
            width: 64,
            height: 64,
            decoration: const BoxDecoration(shape: BoxShape.circle, color: YYColors.primarySoft),
            child: const Icon(Icons.cloud_outlined, size: 30, color: YYColors.primary),
          ),
          const SizedBox(height: 14),
          const Text('登录后同步设备', style: TextStyle(fontSize: 18, fontWeight: FontWeight.w600, color: YYColors.ink, height: 1.45)),
          const SizedBox(height: 6),
          const Text(
            '使用你的账号登录，已绑定的 Windows 电脑会显示在这里。',
            textAlign: TextAlign.center,
            style: TextStyle(fontSize: 13, color: YYColors.muted, height: 1.55),
          ),
          const SizedBox(height: 18),
          YYPrimaryButton(label: '去登录', onTap: widget.app.leaveGuest),
        ],
      ),
    );
  }

  Widget _skeletonCard() {
    Widget box(double w, double h) => Container(
          width: w,
          height: h,
          decoration: BoxDecoration(color: YYColors.surface3, borderRadius: BorderRadius.circular(8)),
        );
    return Container(
      margin: const EdgeInsets.only(bottom: 12),
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(color: Colors.white, borderRadius: BorderRadius.circular(20), border: Border.all(color: YYColors.line)),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Container(width: 48, height: 48, decoration: BoxDecoration(color: YYColors.surface3, borderRadius: BorderRadius.circular(14))),
              const SizedBox(width: 12),
              Column(crossAxisAlignment: CrossAxisAlignment.start, children: [box(110, 14), const SizedBox(height: 8), box(150, 12)]),
            ],
          ),
          const SizedBox(height: 14),
          box(160, 12),
          const SizedBox(height: 14),
          box(double.infinity, 48),
        ],
      ),
    );
  }

  Widget _deviceList() {
    return FutureBuilder<List<DeviceInfo>>(
      future: _future,
      builder: (context, snap) {
        if (snap.connectionState == ConnectionState.waiting) {
          return Column(children: [_skeletonCard(), _skeletonCard()]);
        }
        if (snap.hasError) {
          final msg = snap.error is ApiException ? (snap.error as ApiException).message : '加载设备失败';
          return YYCard(
            padding: const EdgeInsets.all(16),
            child: Column(
              children: [
                _ErrorBox(msg),
                const SizedBox(height: 12),
                YYSoftButton(label: '重试', onTap: _reload, height: 48, expand: true),
              ],
            ),
          );
        }
        final list = snap.data ?? <DeviceInfo>[];
        if (list.isEmpty) {
          return Column(
            children: [
              YYCard(
                padding: const EdgeInsets.symmetric(horizontal: 18, vertical: 28),
                child: const Column(
                  children: [
                    Icon(Icons.desktop_access_disabled_outlined, size: 40, color: YYColors.faint),
                    SizedBox(height: 12),
                    Text('还没有绑定的电脑', style: TextStyle(fontSize: 18, fontWeight: FontWeight.w600, color: YYColors.ink, height: 1.45)),
                    SizedBox(height: 6),
                    Text(
                      '在电脑上登录同一账号并打开「允许被控」，这台电脑会出现在这里。',
                      textAlign: TextAlign.center,
                      style: TextStyle(fontSize: 13, color: YYColors.muted, height: 1.55),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: 12),
              _addDeviceTile(),
              _hintCard(),
            ],
          );
        }
        return ValueListenableBuilder<String?>(
          valueListenable: widget.busyDevice ?? _fallbackBusy,
          builder: (context, busyId, _) {
            return Column(
              children: [
                for (final d in list) _deviceCard(d, busyId),
                const SizedBox(height: 2),
                _addDeviceTile(),
                _hintCard(),
              ],
            );
          },
        );
      },
    );
  }

  Widget _deviceCard(DeviceInfo d, String? busyId) {
    final name = d.name.isNotEmpty ? d.name : '设备 ${d.id}';
    final isBusy = busyId != null && busyId == d.id;
    final online = d.online;
    final enabled = online && !isBusy;
    String recent = '';
    for (final r in widget.app.recents) {
      if (r.deviceId == d.id) {
        if (r.lastAt > 0) {
          final t = _relativeTime(r.lastAt);
          recent = '最近连接：$t${r.transport.isNotEmpty ? ' · ${r.transport}' : ''}';
        }
        break;
      }
    }
    if (recent.isEmpty) {
      recent = d.lastSeen.isNotEmpty ? '最近在线：${d.lastSeen}' : (online ? '最近连接：刚刚' : '还没有连接记录');
    }
    final cardBg = online ? Colors.white : YYColors.surface2;
    final borderColor = isBusy ? YYColors.warn : YYColors.line;
    return Container(
      margin: const EdgeInsets.only(bottom: 12),
      padding: const EdgeInsets.fromLTRB(14, 14, 14, 14),
      decoration: BoxDecoration(
        color: cardBg,
        borderRadius: BorderRadius.circular(20),
        border: Border.all(color: borderColor),
        boxShadow: online ? YYColors.cardShadow : null,
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Stack(
                clipBehavior: Clip.none,
                children: [
                  Container(
                    width: 48,
                    height: 48,
                    alignment: Alignment.center,
                    decoration: BoxDecoration(
                      color: online ? YYColors.primarySoft : YYColors.surface3,
                      borderRadius: BorderRadius.circular(14),
                    ),
                    child: Icon(Icons.desktop_windows_outlined, size: 24, color: online ? YYColors.primary : YYColors.faint),
                  ),
                  Positioned(
                    right: -1,
                    bottom: -1,
                    child: Container(
                      width: 12,
                      height: 12,
                      decoration: BoxDecoration(
                        color: online ? YYColors.online : YYColors.faint,
                        shape: BoxShape.circle,
                        border: Border.all(color: cardBg, width: 2),
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      name,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(fontSize: 15.5, fontWeight: FontWeight.w700, height: 1.45, color: online ? YYColors.ink : YYColors.faint),
                    ),
                    const SizedBox(height: 2),
                    Text(
                      'ID ${d.id} · Windows',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(fontSize: 12, color: YYColors.muted, height: 1.5),
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 8),
              Container(
                height: 26,
                padding: const EdgeInsets.symmetric(horizontal: 10),
                decoration: BoxDecoration(
                  color: isBusy ? YYColors.warnSoft : (online ? YYColors.successSoft : YYColors.surface3),
                  borderRadius: BorderRadius.circular(999),
                ),
                child: Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Container(
                      width: 6,
                      height: 6,
                      decoration: BoxDecoration(
                        color: isBusy ? YYColors.warn : (online ? YYColors.online : YYColors.faint),
                        shape: BoxShape.circle,
                      ),
                    ),
                    const SizedBox(width: 5),
                    Text(
                      isBusy ? '连接中' : (online ? '在线' : '离线'),
                      style: TextStyle(
                        fontSize: 12,
                        fontWeight: FontWeight.w700,
                        // 1.5.50：在线绿 / 离线灰（设计稿语义色）
                        color: isBusy ? YYColors.warn : (online ? YYColors.successDark : YYColors.faint),
                        height: 1.2,
                      ),
                    ),
                  ],
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          Row(
            children: [
              Icon(isBusy ? Icons.autorenew_rounded : Icons.schedule_rounded, size: 14, color: isBusy ? YYColors.warn : YYColors.faint),
              const SizedBox(width: 4),
              Expanded(
                child: Text(
                  isBusy ? '正在建立局域网直连…' : recent,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(fontSize: 12, height: 1.5, color: isBusy ? YYColors.warn : YYColors.muted),
                ),
              ),
            ],
          ),
          const SizedBox(height: 12),
          Opacity(
            opacity: online ? 1 : 0.62,
            child: Row(
              children: [
                Expanded(
                  child: YYPrimaryButton(
                    // 1.5.50：离线主按钮改「离线」并禁用；在线为「连接」
                    label: isBusy ? '连接中…' : (online ? '连接' : '离线'),
                    icon: (isBusy || !online) ? null : const Icon(Icons.arrow_forward_rounded, size: 17, color: Colors.white),
                    loading: isBusy,
                    height: 42,
                    radius: 14,
                    fontSize: 14.5,
                    onTap: enabled ? () => widget.onConnect(d.id) : null,
                  ),
                ),
                const SizedBox(width: 10),
                SizedBox(
                  width: 96,
                  child: isBusy
                      ? YYSoftButton(label: '取消', height: 42, radius: 14, fontSize: 14.5, expand: true, onTap: widget.onCancelConnect)
                      : YYSoftButton(
                          label: '文件',
                          icon: const Icon(Icons.folder_outlined, size: 17, color: YYColors.ink),
                          height: 42,
                          radius: 14,
                          fontSize: 14.5,
                          expand: true,
                          onTap: enabled ? () => _fileConnect(d) : null,
                        ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _addDeviceTile() {
    // 1.5.50：整行「＋ 添加设备」——浅底整行 + 圆形 ＋ 图标
    return Semantics(
      button: true,
      label: '添加设备',
      child: InkWell(
        borderRadius: BorderRadius.circular(16),
        onTap: widget.onAddDevice,
        child: Container(
          width: double.infinity,
          height: 60,
          decoration: BoxDecoration(
            color: YYColors.surface2,
            borderRadius: BorderRadius.circular(16),
            border: Border.all(color: YYColors.lineStrong),
          ),
          alignment: Alignment.center,
          child: const Row(
            mainAxisAlignment: MainAxisAlignment.center,
            mainAxisSize: MainAxisSize.min,
            children: [
              SizedBox(
                width: 26,
                height: 26,
                child: DecoratedBox(
                  decoration: BoxDecoration(color: YYColors.primarySoft, shape: BoxShape.circle),
                  child: Icon(Icons.add_rounded, size: 17, color: YYColors.primary),
                ),
              ),
              SizedBox(width: 8),
              Text('添加设备', style: TextStyle(fontSize: 15, fontWeight: FontWeight.w600, color: YYColors.ink)),
            ],
          ),
        ),
      ),
    );
  }

  /// 1.5.50：浅蓝提示卡（设计稿 `#EAF1FF` 信息块）。
  Widget _hintCard() {
    return Container(
      width: double.infinity,
      margin: const EdgeInsets.only(top: 12),
      padding: const EdgeInsets.fromLTRB(13, 12, 13, 12),
      decoration: BoxDecoration(
        color: YYColors.infoSoft,
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: const Color(0xFFD6E4FF)),
      ),
      child: const Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Padding(
            padding: EdgeInsets.only(top: 1),
            child: Icon(Icons.info_outline_rounded, size: 15, color: YYColors.info),
          ),
          SizedBox(width: 8),
          Expanded(
            child: Text(
              '电脑端登录同一账号并开启「允许被控」后，这台电脑会自动出现在这里。',
              style: TextStyle(fontSize: 11, color: YYColors.info, height: 1.55),
            ),
          ),
        ],
      ),
    );
  }
}

// ---------------------------------------------------------------------------
// 设置页
// ---------------------------------------------------------------------------
class SettingsPage extends StatefulWidget {
  const SettingsPage({super.key, required this.app});

  final AppState app;

  @override
  State<SettingsPage> createState() => _SettingsPageState();
}

class _SettingsPageState extends State<SettingsPage> {
  bool _checkingUpdate = false;
  bool _preloadWifiOnly = true; // 1.5.42：仅 Wi-Fi 预加载视频（SharedPreferences yy_preload_wifi_only）

  @override
  void initState() {
    super.initState();
    widget.app.addListener(_onAppChanged);
    SharedPreferences.getInstance().then((sp) {
      if (!mounted) return;
      setState(() => _preloadWifiOnly = sp.getBool('yy_preload_wifi_only') ?? true);
    }).catchError((_) {});
  }

  Future<void> _setPreloadWifiOnly(bool v) async {
    setState(() => _preloadWifiOnly = v);
    try {
      final sp = await SharedPreferences.getInstance();
      await sp.setBool('yy_preload_wifi_only', v);
    } catch (_) {}
    if (mounted) showYYToast(context, v ? '仅 Wi-Fi 预加载视频：开' : '流量下也按网速自适应预加载');
  }

  @override
  void dispose() {
    widget.app.removeListener(_onAppChanged);
    super.dispose();
  }

  void _onAppChanged() {
    if (mounted) setState(() {});
  }

  void _about() {
    showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Row(
          children: [
            const YYLogo(size: 34),
            const SizedBox(width: 10),
            Expanded(child: Text('关于依宇远程', style: _brushStyle(size: 22, height: 1.2))),
          ],
        ),
        content: const Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text('版本 $kAppVersion（Android 控制端）', style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.5)),
            SizedBox(height: 6),
            Text(
              '轻松连接每一台设备。\n本应用用于连接并远程控制你的 Windows 电脑，支持局域网、P2P 直连与中继，内置锁屏降级进入、画质切换与文本输入。',
              style: TextStyle(fontSize: 12.5, color: YYColors.inkSoft, height: 1.65),
            ),
          ],
        ),
        actions: [
          TextButton(
            onPressed: () {
              Navigator.of(ctx).pop();
              _openAgreement();
            },
            child: const Text('用户协议'),
          ),
          TextButton(onPressed: () => Navigator.of(ctx).pop(), child: const Text('知道了')),
        ],
      ),
    );
  }

  /// 随时查看用户协议全文（与首次启动/注册页链接是同一份文本）。
  void _openAgreement() {
    Navigator.of(context).push(MaterialPageRoute<void>(builder: (_) => const AgreementViewPage()));
  }

  // ---------------- 应用更新 ----------------
  /// 手动检查更新：调用后端接口；有更新弹出对话框（版本号 / 更新说明 / 大小 / 立即更新 / 稍后）。
  Future<void> _openCheckUpdate() async {
    if (_checkingUpdate) return;
    setState(() => _checkingUpdate = true);
    UpdateInfo info;
    try {
      info = await widget.app.checkUpdate();
    } catch (e) {
      if (mounted) {
        setState(() => _checkingUpdate = false);
        showYYToast(context, '检查更新失败：${e is ApiException ? e.message : e}', error: true);
      }
      return;
    }
    if (!mounted) return;
    setState(() => _checkingUpdate = false);
    if (info.hasUpdate && info.mandatory) {
      // 强制更新：根部会直接切到 MandatoryUpdateGate 阻塞页（不可取消），这里不再弹普通对话框。
      return;
    }
    if (!info.hasUpdate) {
      showYYToast(context, '当前已是最新版本（v$kAppVersion）');
      return;
    }
    final start = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('发现新版本'),
        content: ConstrainedBox(
          constraints: BoxConstraints(maxHeight: MediaQuery.of(ctx).size.height * 0.5),
          child: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text('v${info.version}（当前 v$kAppVersion）', style: const TextStyle(fontSize: 13, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.5)),
                if (info.sizeText.isNotEmpty) ...[
                  const SizedBox(height: 2),
                  Text('安装包大小：${info.sizeText}', style: const TextStyle(fontSize: 11.5, color: YYColors.muted, height: 1.5)),
                ],
                if (info.publishedAt.isNotEmpty) ...[
                  const SizedBox(height: 2),
                  Text('发布时间：${info.publishedAt}', style: const TextStyle(fontSize: 11.5, color: YYColors.muted, height: 1.5)),
                ],
                const SizedBox(height: 10),
                Text(info.notes.trim().isEmpty ? '性能优化与问题修复。' : info.notes.trim(), style: const TextStyle(fontSize: 12.5, color: YYColors.inkSoft, height: 1.65)),
              ],
            ),
          ),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.of(ctx).pop(false), child: const Text('稍后', style: TextStyle(color: YYColors.muted))),
          TextButton(onPressed: () => Navigator.of(ctx).pop(true), child: const Text('立即更新')),
        ],
      ),
    );
    if (start == true && mounted) await _downloadAndInstall(info);
  }

  /// 立即更新：下载到应用外部私有目录（/updates/xxx.apk）→ SHA-256 校验 → 平台通道拉起系统安装器。
  Future<void> _downloadAndInstall(UpdateInfo info) async {
    if (info.downloadUrl.isEmpty) {
      showYYToast(context, '更新信息缺少下载地址，请稍后重试', error: true);
      return;
    }
    if (!info.downloadUrl.startsWith('http://') && !info.downloadUrl.startsWith('https://')) {
      showYYToast(context, '下载地址无效：${info.downloadUrl}', error: true);
      return;
    }
    final result = await showDialog<UpdateInstallResult>(
      context: context,
      barrierDismissible: false,
      builder: (ctx) => UpdateDownloadDialog(info: info),
    );
    if (!mounted || result == null) return;
    if (result.canceled) {
      showYYToast(context, '已取消更新');
      return;
    }
    if (result.launched) {
      showYYToast(context, '已打开系统安装器，请按提示完成安装');
      return;
    }
    if (result.errorCode == 'NEED_PERMISSION') {
      final go = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          title: const Text('需要允许安装未知应用'),
          content: const Text('请在系统设置中允许「依宇远程」安装未知应用，返回后再点“立即更新”即可继续（已下载的安装包会复用，不会重复下载）。'),
          actions: [
            TextButton(onPressed: () => Navigator.of(ctx).pop(false), child: const Text('取消', style: TextStyle(color: YYColors.muted))),
            TextButton(onPressed: () => Navigator.of(ctx).pop(true), child: const Text('去设置')),
          ],
        ),
      );
      if (go == true) {
        try {
          await Updater.openInstallSettings();
        } catch (e) {
          if (mounted) showYYToast(context, e.toString(), error: true);
        }
      }
      return;
    }
    // 其他失败：提示 APK 路径 + 打开浏览器下载页兜底。
    await showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('无法拉起系统安装器'),
        content: ConstrainedBox(
          constraints: BoxConstraints(maxHeight: MediaQuery.of(ctx).size.height * 0.45),
          child: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(result.error ?? '安装失败', style: const TextStyle(fontSize: 12.5, color: YYColors.inkSoft, height: 1.6)),
                if (result.path != null && result.path!.isNotEmpty) ...[
                  const SizedBox(height: 8),
                  const Text('安装包已下载到：', style: TextStyle(fontSize: 11.5, color: YYColors.muted)),
                  const SizedBox(height: 2),
                  SelectableText(result.path!, style: const TextStyle(fontSize: 11, color: YYColors.inkSoft, height: 1.5)),
                ],
              ],
            ),
          ),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.of(ctx).pop(), child: const Text('关闭', style: TextStyle(color: YYColors.muted))),
          if (info.downloadUrl.isNotEmpty)
            TextButton(
              onPressed: () {
                Navigator.of(ctx).pop();
                _openDownloadPage(info.downloadUrl);
              },
              child: const Text('用浏览器打开下载页'),
            ),
        ],
      ),
    );
  }

  Future<void> _openDownloadPage(String url) async {
    try {
      await Updater.openUrl(url);
    } catch (e) {
      if (mounted) showYYToast(context, e.toString(), error: true);
    }
  }

  @override
  Widget build(BuildContext context) {
    final app = widget.app;
    // 1.5.50 二级页（我的 → 设置）：顶部圆形返回按钮 + 「设置」标题，无底部导航；内容按 连接 / 体验 / 关于 分组卡。
    return ListView(
      padding: const EdgeInsets.fromLTRB(18, 12, 18, 20),
      children: [
        Row(
          children: [
            if (Navigator.of(context).canPop())
              Semantics(
                button: true,
                label: '返回',
                child: GestureDetector(
                  behavior: HitTestBehavior.opaque,
                  onTap: () => Navigator.of(context).maybePop(),
                  child: Container(
                    key: const ValueKey('settings-back-button'),
                    width: 40,
                    height: 40,
                    decoration: BoxDecoration(
                      color: Colors.white,
                      shape: BoxShape.circle,
                      border: Border.all(color: YYColors.line2),
                      boxShadow: YYColors.softShadow,
                    ),
                    child: const Icon(Icons.chevron_left_rounded, size: 22, color: YYColors.ink),
                  ),
                ),
              ),
            if (Navigator.of(context).canPop()) const SizedBox(width: 10),
            const Text('设置', style: TextStyle(fontSize: 20, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.3)),
          ],
        ),
        const _GroupLabel('连接'),
        YYCard(
          padding: const EdgeInsets.symmetric(horizontal: 13, vertical: 2),
          radius: 18,
          child: Column(
            children: [
              _row(
                icon: Icons.bookmark_added_outlined,
                title: '自动保存配置',
                sub: '记住上次的连接地址与 Windows 凭据',
                trailing: YYSwitch(value: app.autoSave, onChanged: (v) => app.setAutoSave(v)),
              ),
            ],
          ),
        ),
        const _GroupLabel('体验'),
        YYCard(
          padding: const EdgeInsets.symmetric(horizontal: 13, vertical: 2),
          radius: 18,
          child: Column(
            children: [
              _row(
                icon: Icons.refresh_rounded,
                title: '自动检查更新',
                sub: '启动时静默检查新版本，发现后仅非阻塞提示',
                trailing: YYSwitch(value: app.autoCheckUpdate, onChanged: (v) => app.setAutoCheckUpdate(v)),
              ),
              Container(height: 1, color: const Color(0xFFF0F2F8)),
              _row(
                icon: Icons.wifi_rounded,
                title: '仅 Wi-Fi 预加载视频',
                sub: '开：只在 Wi-Fi 下后台预加载；关：流量下也按网速自适应预加载（慢网自动停）',
                trailing: YYSwitch(value: _preloadWifiOnly, onChanged: _setPreloadWifiOnly),
              ),
            ],
          ),
        ),
        const _GroupLabel('关于'),
        YYCard(
          padding: const EdgeInsets.symmetric(horizontal: 13, vertical: 2),
          radius: 18,
          child: Column(
            children: [
              _row(
                icon: Icons.system_update_alt_rounded,
                title: '检查更新',
                sub: _checkingUpdate
                    ? '正在检查…'
                    : (app.pendingUpdate != null ? '发现新版本 v${app.pendingUpdate!.version}（当前 v$kAppVersion）' : ''),
                onTap: _checkingUpdate ? null : _openCheckUpdate,
                trailing: _checkingUpdate
                    ? const SizedBox(
                        width: 16,
                        height: 16,
                        child: CircularProgressIndicator(strokeWidth: 2, color: YYColors.primary),
                      )
                    : Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          if (app.pendingUpdate != null) ...[
                            const YYTag('新版本', color: Colors.white, background: Color(0xFFE4786B), height: 17, fontSize: 8.5),
                            const SizedBox(width: 4),
                          ] else
                            const Text(
                              '已是最新 v$kAppVersion',
                              style: TextStyle(fontSize: 10.5, color: YYColors.muted, height: 1.4),
                            ),
                          const _Chevron(size: 16),
                        ],
                      ),
              ),
              Container(height: 1, color: const Color(0xFFF0F2F8)),
              _row(
                icon: Icons.description_outlined,
                title: '用户协议',
                sub: '版本 $kAgreementVersion · 生效日期 $kAgreementDate',
                onTap: _openAgreement,
              ),
              Container(height: 1, color: const Color(0xFFF0F2F8)),
              _row(
                icon: Icons.info_outline_rounded,
                title: '关于依宇远程',
                sub: '版本 $kAppVersion · 轻松连接每一台设备',
                onTap: _about,
              ),
            ],
          ),
        ),
        const SizedBox(height: 22),
        Center(
          child: Text(
            '轻松连接每一台设备 · © 2026 依宇远程',
            style: _brushStyle(size: 12, color: const Color(0xFFA1A9BB), height: 1.5),
          ),
        ),
        const SizedBox(height: 8),
      ],
    );
  }
  Widget _row({
    required IconData? icon,
    Widget? iconWidget,
    required String title,
    required String sub,
    VoidCallback? onTap,
    bool danger = false,
    bool brushTitle = false,
    bool dimmed = false,
    Widget? trailing,
  }) {
    // 1.5.50：设置行 —— 浅紫图标块 30 + 标题 13.5 + 副标题 10.5 + 开关/›
    final iconColor = dimmed ? YYColors.faint : (danger ? const Color(0xFFE4786B) : const Color(0xFF5F66E3));
    final titleColor = dimmed ? YYColors.faint : (danger ? const Color(0xFFD4665A) : YYColors.ink);
    final iconBox = Container(
      width: 30,
      height: 30,
      alignment: Alignment.center,
      child: iconWidget ??
          Container(
            alignment: Alignment.center,
            decoration: BoxDecoration(
              color: danger ? const Color(0xFFFFF2EF) : (dimmed ? YYColors.surface3 : const Color(0xFFF2EFFF)),
              borderRadius: BorderRadius.circular(10),
            ),
            child: Icon(icon, size: 16, color: iconColor),
          ),
    );
    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: onTap,
      child: ConstrainedBox(
        constraints: const BoxConstraints(minHeight: 56),
        child: Padding(
          padding: const EdgeInsets.symmetric(vertical: 8),
          child: Row(
            children: [
              iconBox,
              const SizedBox(width: 10),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      title,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: brushTitle
                          ? _brushStyle(size: 16, color: titleColor, height: 1.3)
                          : TextStyle(fontSize: 13.5, fontWeight: FontWeight.w700, color: titleColor, height: 1.45),
                    ),
                    if (sub.isNotEmpty) ...[
                      const SizedBox(height: 1),
                      Text(
                        sub,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: TextStyle(fontSize: 10.5, color: dimmed ? YYColors.faint : const Color(0xFF939CB0), height: 1.45),
                      ),
                    ],
                  ],
                ),
              ),
              const SizedBox(width: 8),
              trailing ?? const _Chevron(size: 16),
            ],
          ),
        ),
      ),
    );
  }
}

class _GroupLabel extends StatelessWidget {
  const _GroupLabel(this.text);

  final String text;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.fromLTRB(3, 14, 3, 7),
      child: Text(
        text,
        style: const TextStyle(fontSize: 10.5, fontWeight: FontWeight.w700, letterSpacing: 0.6, color: Color(0xFF8B94A8), height: 1.4),
      ),
    );
  }
}

// ---------------------------------------------------------------------------
// 修改密码（设置页 → 底部弹层，真正调用 /api/v1/auth/change-password）
// ---------------------------------------------------------------------------
class _ChangePasswordSheet extends StatefulWidget {
  const _ChangePasswordSheet({required this.app});

  final AppState app;

  @override
  State<_ChangePasswordSheet> createState() => _ChangePasswordSheetState();
}

class _ChangePasswordSheetState extends State<_ChangePasswordSheet> {
  final TextEditingController _oldCtl = TextEditingController();
  final TextEditingController _newCtl = TextEditingController();
  final TextEditingController _confirmCtl = TextEditingController();
  bool _obscureOld = true;
  bool _obscureNew = true;
  bool _obscureConfirm = true;
  bool _confirmTouched = false;
  bool _busy = false;
  String? _error;

  @override
  void dispose() {
    _oldCtl.dispose();
    _newCtl.dispose();
    _confirmCtl.dispose();
    super.dispose();
  }

  int _strength(String p) {
    if (p.isEmpty) return 0;
    var s = 0;
    final hasLetter = RegExp(r'[A-Za-z]').hasMatch(p);
    final hasDigit = RegExp(r'[0-9]').hasMatch(p);
    final hasSpecial = RegExp(r'[^A-Za-z0-9]').hasMatch(p);
    if (p.length >= 8) s++;
    if (p.length >= 8 && hasLetter && hasDigit) s++;
    if (p.length >= 10 && hasLetter && hasDigit && hasSpecial) s++;
    return s.clamp(0, 3);
  }

  String _strengthLabel(int s) {
    switch (s) {
      case 1:
        return '弱';
      case 2:
        return '中';
      case 3:
        return '强';
      default:
        return '—';
    }
  }

  Future<void> _submit() async {
    if (_busy) return;
    final oldP = _oldCtl.text;
    final newP = _newCtl.text;
    final confirm = _confirmCtl.text;
    String? err;
    if (oldP.isEmpty) {
      err = '请输入原密码';
    } else if (newP.length < 8 || newP.length > 64) {
      err = '新密码长度需为 8-64 位';
    } else if (!RegExp(r'[A-Za-z]').hasMatch(newP) || !RegExp(r'[0-9]').hasMatch(newP)) {
      err = '新密码需同时包含字母和数字';
    } else if (newP == oldP) {
      err = '新密码不能与原密码相同';
    } else if (confirm != newP) {
      err = '两次输入的新密码不一致';
    }
    if (err != null) {
      setState(() {
        _error = err;
        _confirmTouched = true;
      });
      return;
    }
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      await widget.app.changePassword(oldP, newP);
      if (!mounted) return;
      Navigator.of(context).pop(true);
    } on ApiException catch (e) {
      // 直接展示后端返回的中文 message（如“原密码不正确”）。
      if (mounted) setState(() => _error = e.message);
    } catch (e) {
      if (mounted) setState(() => _error = '修改失败：$e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final strength = _strength(_newCtl.text);
    final mismatch = _confirmCtl.text.isNotEmpty && _confirmCtl.text != _newCtl.text;
    return Padding(
      padding: EdgeInsets.only(bottom: MediaQuery.of(context).viewInsets.bottom),
      child: SafeArea(
        child: SingleChildScrollView(
          padding: const EdgeInsets.fromLTRB(20, 8, 20, 16),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Center(
                child: Container(
                  width: 34,
                  height: 4,
                  decoration: BoxDecoration(color: const Color(0xFFDDE2EE), borderRadius: BorderRadius.circular(999)),
                ),
              ),
              const SizedBox(height: 12),
              const Text('修改密码', style: TextStyle(fontSize: 16, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.35)),
              const SizedBox(height: 3),
              const Text(
                '修改成功后，其他设备需使用新密码重新登录。',
                style: TextStyle(fontSize: 11, color: YYColors.muted, height: 1.55),
              ),
              const SizedBox(height: 14),
              _yyLabel('原密码'),
              YYInputField(
                controller: _oldCtl,
                hint: '请输入原密码',
                icon: Icons.lock_outline_rounded,
                height: 44,
                radius: 12,
                obscure: _obscureOld,
                textInputAction: TextInputAction.next,
                suffix: YYObscureToggle(obscure: _obscureOld, onTap: () => setState(() => _obscureOld = !_obscureOld)),
              ),
              const SizedBox(height: 12),
              _yyLabel('新密码', hint: '至少 8 位，含字母与数字'),
              YYInputField(
                controller: _newCtl,
                hint: '请设置新密码',
                icon: Icons.lock_reset_rounded,
                height: 44,
                radius: 12,
                obscure: _obscureNew,
                textInputAction: TextInputAction.next,
                onChanged: (_) => setState(() {}),
                suffix: YYObscureToggle(obscure: _obscureNew, onTap: () => setState(() => _obscureNew = !_obscureNew)),
              ),
              const SizedBox(height: 8),
              _StrengthBars(score: strength, label: _strengthLabel(strength)),
              const SizedBox(height: 12),
              _yyLabel('确认新密码'),
              YYInputField(
                controller: _confirmCtl,
                hint: '请再次输入新密码',
                icon: Icons.lock_outline_rounded,
                height: 44,
                radius: 12,
                obscure: _obscureConfirm,
                error: mismatch,
                textInputAction: TextInputAction.done,
                onChanged: (_) => setState(() => _confirmTouched = true),
                onSubmitted: (_) => _submit(),
                suffix: YYObscureToggle(obscure: _obscureConfirm, onTap: () => setState(() => _obscureConfirm = !_obscureConfirm)),
              ),
              if (_confirmTouched && mismatch) ...[
                const SizedBox(height: 6),
                const Row(
                  children: [
                    Icon(Icons.error_outline_rounded, size: 13, color: Color(0xFFE07A6C)),
                    SizedBox(width: 5),
                    Text('两次输入的新密码不一致', style: TextStyle(fontSize: 10.5, color: Color(0xFFD4665A), height: 1.4)),
                  ],
                ),
              ],
              if (_error != null) ...[
                const SizedBox(height: 10),
                _ErrorBox(_error!),
              ],
              const SizedBox(height: 15),
              YYPrimaryButton(
                label: '确认修改',
                loading: _busy,
                onTap: _submit,
                height: 47,
              ),
            ],
          ),
        ),
      ),
    );
  }
}


// ---------------------------------------------------------------------------
// 对端鼠标指针（数据通道 {"t":"cursor",x,y,sw,sh,v}）叠加绘制
// ---------------------------------------------------------------------------
class _CursorState {
  const _CursorState({this.nx = 0, this.ny = 0, this.visible = false});

  final double nx; // x / sw（0..1）
  final double ny; // y / sh（0..1）
  final bool visible;
}

class _RemoteCursorPainter extends CustomPainter {
  _RemoteCursorPainter({
    required this.cursor,
    required this.viewSize,
    required this.zoom,
    required this.pan,
    required this.videoSize,
  }) : super(repaint: cursor);

  final ValueNotifier<_CursorState> cursor;
  final Size viewSize;
  final double zoom;
  final Offset pan;
  final Size videoSize;

  @override
  void paint(Canvas canvas, Size size) {
    final c = cursor.value;
    if (!c.visible) return;
    if (videoSize.width <= 0 || videoSize.height <= 0 || viewSize.width <= 0 || viewSize.height <= 0) return;
    // contain 适配（居中留黑边）+ 缩放/平移后的屏幕位置（与输入逆变换同一套公式）。
    final pos = cursorScreenPosition(
      nx: c.nx,
      ny: c.ny,
      viewSize: viewSize,
      videoSize: videoSize,
      zoom: zoom,
      pan: pan,
    );

    // 经典箭头光标（热点在左上尖端）。
    final path = Path()
      ..moveTo(0, 0)
      ..lineTo(0, 16.4)
      ..lineTo(4.3, 12.6)
      ..lineTo(7.2, 18.6)
      ..lineTo(9.7, 17.4)
      ..lineTo(6.8, 11.5)
      ..lineTo(12.0, 11.3)
      ..close();
    canvas.save();
    canvas.translate(pos.dx, pos.dy);
    final fill = Paint()
      ..style = PaintingStyle.fill
      ..color = Colors.white;
    final stroke = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 1.3
      ..strokeJoin = StrokeJoin.round
      ..color = const Color(0xE61B1F2A);
    canvas.drawPath(path, fill);
    canvas.drawPath(path, stroke);
    canvas.restore();
  }

  @override
  bool shouldRepaint(_RemoteCursorPainter oldDelegate) {
    return oldDelegate.zoom != zoom ||
        oldDelegate.pan != pan ||
        oldDelegate.viewSize != viewSize ||
        oldDelegate.videoSize != videoSize ||
        oldDelegate.cursor != cursor;
  }
}


// ---------------------------------------------------------------------------
// 视频 contain 显示区（与触摸/指针映射共用 videoContainRect，几何完全一致）
// ---------------------------------------------------------------------------
/// 把视频按 contain 规则放进画面区：等比缩放、完整显示、居中、其余留黑边（不裁切）。
/// 与 [videoContainRect] / [normalizedFromScreen] / [cursorScreenPosition] 共用同一套几何，
/// 视频分辨率变化（1536×864 → 1920×1080、画质切换）或画面区尺寸变化（旋转 / 键盘 / 面板）时立即重排。
class ContainedVideoViewport extends StatelessWidget {
  const ContainedVideoViewport({super.key, required this.videoSize, required this.child});

  final Size videoSize;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    return LayoutBuilder(
      builder: (context, constraints) {
        final viewSize = Size(constraints.maxWidth, constraints.maxHeight);
        final rect = videoContainRect(viewSize, videoSize);
        if (rect.width <= 0 || rect.height <= 0) return const SizedBox.expand();
        return Stack(
          fit: StackFit.expand,
          children: [
            Positioned(
              left: rect.left,
              top: rect.top,
              width: rect.width,
              height: rect.height,
              child: child,
            ),
          ],
        );
      },
    );
  }
}


// ---------------------------------------------------------------------------
// 画质浮层（Popover）：标题+关闭 / 自动卡片 / 分辨率 chips / 帧率 chips / 当前生效状态
// ---------------------------------------------------------------------------
class QualityResolutionChoice {
  const QualityResolutionChoice({
    required this.label,
    required this.width,
    required this.height,
    required this.enabled,
    required this.selected,
    this.reason = '',
  });

  final String label;
  final int width;
  final int height;
  final bool enabled;
  final bool selected;
  final String reason;
}

class QualityFpsChoice {
  const QualityFpsChoice({required this.fps, required this.enabled, required this.selected, this.reason = ''});

  final int fps;
  final bool enabled;
  final bool selected;
  final String reason;
}

/// 画质浮层（挂在顶部画质按钮下方，宽度由父级给定，最大 300 / 屏宽-24）：
///  · 标题「画质」+ 右上角关闭按钮；
///  · 「自动（推荐）」选项：显示「自动 · XXX」，点击进入自动模式（按 caps/remote/路由推荐）；
///  · 「分辨率」chips（720P / 1080P / 2K / 4K）与「帧率」chips（30 / 60 / 120）：
///    两组独立选择、Wrap 换行；不可用项置灰并在下方显示 ≤2 行原因小字；
///  · 底部一行「当前生效」：分辨率 · fps · H.264 · 连接方式（收到 quality_state 后同步）。
/// 整块内容在限高（屏高 62%）的 SingleChildScrollView 内，小屏（360×640、320×568）也能滚动看全、
/// 不出现 RenderFlex overflow。选中立即回调（由会话页发送 quality），不强制关闭浮层。
class QualityPanelView extends StatelessWidget {
  const QualityPanelView({
    super.key,
    required this.resolutions,
    required this.fpsChoices,
    required this.autoSelected,
    required this.autoText,
    required this.onAuto,
    required this.onResolution,
    required this.onFps,
    required this.onClose,
    required this.effectiveLine,
    required this.selectedTierText,
    required this.autoBadge,
    required this.capsLine,
  });

  final List<QualityResolutionChoice> resolutions;
  final List<QualityFpsChoice> fpsChoices;
  final bool autoSelected;
  final String autoText;
  final VoidCallback onAuto;
  final ValueChanged<int> onResolution;
  final ValueChanged<int> onFps;
  final VoidCallback onClose;
  final String effectiveLine;
  final String selectedTierText;
  final bool autoBadge;
  final String capsLine;

  @override
  Widget build(BuildContext context) {
    return Container(
      decoration: BoxDecoration(
        color: Colors.white,
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: const Color(0xFFE7EAF5)),
        boxShadow: const [BoxShadow(color: Color(0x33525C8A), blurRadius: 26, offset: Offset(0, 12))],
      ),
      clipBehavior: Clip.antiAlias,
      child: ConstrainedBox(
        constraints: BoxConstraints(maxHeight: MediaQuery.of(context).size.height * 0.62),
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              // 标题 + 关闭
              Padding(
                padding: const EdgeInsets.fromLTRB(14, 8, 8, 2),
                child: Row(
                  children: [
                    const Text('画质', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.3)),
                    const Spacer(),
                    GestureDetector(
                      behavior: HitTestBehavior.opaque,
                      onTap: onClose,
                      child: Container(
                        width: 28,
                        height: 28,
                        alignment: Alignment.center,
                        decoration: const BoxDecoration(color: Color(0xFFF4F5FA), shape: BoxShape.circle),
                        child: const Icon(Icons.close_rounded, size: 15, color: YYColors.muted),
                      ),
                    ),
                  ],
                ),
              ),
              // 「自动（推荐）」选项
              Padding(
                padding: const EdgeInsets.fromLTRB(12, 4, 12, 2),
                child: GestureDetector(
                  behavior: HitTestBehavior.opaque,
                  onTap: onAuto,
                  child: Container(
                    padding: const EdgeInsets.fromLTRB(10, 9, 10, 9),
                    decoration: BoxDecoration(
                      gradient: autoSelected
                          ? const LinearGradient(begin: Alignment.topLeft, end: Alignment.bottomRight, colors: [Color(0xFFF0EDFF), Color(0xFFEAF1FF)])
                          : null,
                      color: autoSelected ? null : const Color(0xFFFAFBFE),
                      borderRadius: BorderRadius.circular(12),
                      border: Border.all(color: autoSelected ? const Color(0xFFCFC8FF) : YYColors.line),
                    ),
                    child: Row(
                      children: [
                        Container(
                          width: 30,
                          height: 30,
                          decoration: BoxDecoration(color: Colors.white.withValues(alpha: 0.75), borderRadius: BorderRadius.circular(9)),
                          child: const Icon(Icons.auto_awesome_rounded, size: 16, color: YYColors.primary),
                        ),
                        const SizedBox(width: 8),
                        const Expanded(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text('自动（推荐）', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.3)),
                              SizedBox(height: 1),
                              Text(
                                '按能力、保活模式与当前路由自动选档',
                                maxLines: 2,
                                overflow: TextOverflow.ellipsis,
                                style: TextStyle(fontSize: 9, color: YYColors.muted, height: 1.35),
                              ),
                            ],
                          ),
                        ),
                        const SizedBox(width: 6),
                        Flexible(
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.end,
                            children: [
                              Text(
                                autoText,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: const TextStyle(fontSize: 10, fontWeight: FontWeight.w700, color: Color(0xFF5D55D9), height: 1.3),
                              ),
                              const SizedBox(height: 2),
                              Icon(
                                autoSelected ? Icons.check_circle_rounded : Icons.radio_button_unchecked_rounded,
                                size: 15,
                                color: autoSelected ? YYColors.primary : const Color(0xFFC3CADB),
                              ),
                            ],
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
              ),
              const SizedBox(height: 6),
              // 分辨率
              const Padding(
                padding: EdgeInsets.fromLTRB(14, 2, 14, 2),
                child: Text('分辨率', style: TextStyle(fontSize: 10.5, fontWeight: FontWeight.w700, color: Color(0xFF7D879C), height: 1.4, letterSpacing: 0.3)),
              ),
              Padding(
                padding: const EdgeInsets.fromLTRB(12, 2, 12, 0),
                child: Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: [
                    for (final r in resolutions)
                      _QualityChoiceChip(
                        label: r.label,
                        selected: r.selected && r.enabled,
                        enabled: r.enabled,
                        reason: r.reason,
                        onTap: () => onResolution(r.width),
                      ),
                  ],
                ),
              ),
              const SizedBox(height: 6),
              // 帧率
              const Padding(
                padding: EdgeInsets.fromLTRB(14, 2, 14, 2),
                child: Text('帧率', style: TextStyle(fontSize: 10.5, fontWeight: FontWeight.w700, color: Color(0xFF7D879C), height: 1.4, letterSpacing: 0.3)),
              ),
              Padding(
                padding: const EdgeInsets.fromLTRB(12, 2, 12, 0),
                child: Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: [
                    for (final f in fpsChoices)
                      _QualityChoiceChip(
                        label: f.fps.toString(),
                        selected: f.selected && f.enabled,
                        enabled: f.enabled,
                        reason: f.reason,
                        onTap: () => onFps(f.fps),
                      ),
                  ],
                ),
              ),
              const SizedBox(height: 6),
              const Divider(height: 1, color: YYColors.line),
              // 当前生效状态
              Padding(
                padding: const EdgeInsets.fromLTRB(14, 7, 14, 9),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        const Text('当前生效', style: TextStyle(fontSize: 9, color: YYColors.muted, height: 1.3)),
                        if (autoBadge) ...[
                          const SizedBox(width: 5),
                          const YYTag('自动', color: Color(0xFF5D55D9), background: Color(0xFFF0EDFF), height: 15, fontSize: 8),
                        ],
                        const Spacer(),
                        Flexible(
                          child: Text(
                            '档位 $selectedTierText',
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: const TextStyle(fontSize: 9, fontWeight: FontWeight.w700, color: Color(0xFF5D55D9), height: 1.3),
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 3),
                    Text(effectiveLine, style: const TextStyle(fontSize: 10.5, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.4)),
                    if (capsLine.isNotEmpty) ...[
                      const SizedBox(height: 2),
                      Text(capsLine, style: const TextStyle(fontSize: 8.5, color: Color(0xFF9AA3B6), height: 1.4)),
                    ],
                  ],
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _QualityChoiceChip extends StatelessWidget {
  const _QualityChoiceChip({required this.label, required this.selected, required this.enabled, required this.reason, required this.onTap});

  final String label;
  final bool selected;
  final bool enabled;
  final String reason;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    // 浮层内每行最多 4 个：宽 62（320 小屏 4 个 + 间距仍可放下，放不下时 Wrap 自动换行）。
    return SizedBox(
      width: 62,
      child: Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          GestureDetector(
            behavior: HitTestBehavior.opaque,
            onTap: enabled ? onTap : null,
            child: Container(
              height: 32,
              alignment: Alignment.center,
              decoration: BoxDecoration(
                gradient: selected ? YYColors.gradient : null,
                color: selected ? null : (enabled ? const Color(0xFFF7F8FC) : const Color(0xFFF3F4F8)),
                borderRadius: BorderRadius.circular(9),
                border: Border.all(color: selected ? Colors.transparent : YYColors.line),
              ),
              child: Text(
                label,
                maxLines: 1,
                style: TextStyle(
                  fontSize: 11,
                  fontWeight: FontWeight.w700,
                  color: selected ? Colors.white : (enabled ? const Color(0xFF3B4355) : const Color(0xFFB7BECB)),
                  height: 1,
                ),
              ),
            ),
          ),
          if (reason.isNotEmpty) ...[
            const SizedBox(height: 2),
            Text(
              reason,
              textAlign: TextAlign.center,
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
              style: const TextStyle(fontSize: 7.5, color: Color(0xFFA9B1C2), height: 1.25),
            ),
          ],
        ],
      ),
    );
  }
}

// ---------------------------------------------------------------------------
// 应用内更新：下载进度对话框（普通更新，可取消）与强制更新阻塞页（不可关闭）
// ---------------------------------------------------------------------------
class UpdateDownloadDialog extends StatefulWidget {
  const UpdateDownloadDialog({super.key, required this.info});

  final UpdateInfo info;

  @override
  State<UpdateDownloadDialog> createState() => _UpdateDownloadDialogState();
}

class _UpdateDownloadDialogState extends State<UpdateDownloadDialog> {
  double _progress = 0;
  String _status = '准备下载…';
  String _bytesText = '';
  bool _canceled = false;
  bool _finished = false;
  HttpClient? _client;

  @override
  void initState() {
    super.initState();
    unawaited(_run());
  }

  @override
  void dispose() {
    _client?.close(force: true);
    super.dispose();
  }

  void _cancel() {
    _canceled = true;
    _client?.close(force: true);
    if (mounted && !_finished) {
      _finished = true;
      Navigator.of(context).pop(const UpdateInstallResult(canceled: true));
    }
  }

  Future<void> _run() async {
    final result = await UpdateInstaller.run(
      info: widget.info,
      isCancelled: () => _canceled,
      onClient: (c) => _client = c,
      onProgress: (p, s, b) {
        if (!mounted || _finished) return;
        setState(() {
          _progress = p;
          _status = s;
          _bytesText = b;
        });
      },
    );
    _client = null;
    if (!mounted || _finished) return;
    _finished = true;
    Navigator.of(context).pop(result);
  }

  @override
  Widget build(BuildContext context) {
    final sizePart = widget.info.sizeText.isEmpty ? '' : ' · ${widget.info.sizeText}';
    return AlertDialog(
      title: const Text('正在更新'),
      content: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(_status, style: const TextStyle(fontSize: 12.5, color: YYColors.inkSoft, height: 1.5)),
          const SizedBox(height: 12),
          ClipRRect(
            borderRadius: BorderRadius.circular(999),
            child: LinearProgressIndicator(
              value: _progress > 0 ? _progress : null,
              minHeight: 6,
              backgroundColor: YYColors.line,
              color: YYColors.primary,
            ),
          ),
          const SizedBox(height: 8),
          Text(
            _bytesText.isEmpty ? 'v${widget.info.version}$sizePart' : '${(_progress * 100).round()}% · $_bytesText',
            style: const TextStyle(fontSize: 11, color: YYColors.muted, height: 1.4),
          ),
        ],
      ),
      actions: [
        TextButton(onPressed: _cancel, child: const Text('取消', style: TextStyle(color: YYColors.muted))),
      ],
    );
  }
}

/// 强制更新阻塞页（hasUpdate && mandatory）：
///  · 不可关闭：PopScope(canPop: false)，无「稍后」/无返回键关闭、不可点击外部关闭；
///  · 由根部在协议页 / 登录页 / 主界面之前直接显示，未更新前无法进入正常使用界面；
///  · 文案「此版本为强制更新，必须更新后才能继续使用」+「立即更新」；
///  · 下载 / 安装失败提供「重试」与「退出 App」（强制更新状态不因退出而解除，重启后仍会阻塞）。
class MandatoryUpdateGate extends StatefulWidget {
  const MandatoryUpdateGate({super.key, required this.info});

  final UpdateInfo info;

  @override
  State<MandatoryUpdateGate> createState() => _MandatoryUpdateGateState();
}

class _MandatoryUpdateGateState extends State<MandatoryUpdateGate> {
  bool _running = false;
  bool _launched = false;
  double _progress = 0;
  String _status = '';
  String _bytesText = '';
  String? _error;
  String? _errorCode;
  HttpClient? _client;

  @override
  void dispose() {
    _client?.close(force: true);
    super.dispose();
  }

  Future<void> _start() async {
    if (_running) return;
    setState(() {
      _running = true;
      _launched = false;
      _error = null;
      _errorCode = null;
      _progress = 0;
      _status = '准备下载…';
      _bytesText = '';
    });
    final result = await UpdateInstaller.run(
      info: widget.info,
      isCancelled: () => false,
      onClient: (c) => _client = c,
      onProgress: (p, s, b) {
        if (mounted) {
          setState(() {
            _progress = p;
            _status = s;
            _bytesText = b;
          });
        }
      },
    );
    _client = null;
    if (!mounted) return;
    setState(() {
      _running = false;
      if (result.launched) {
        _launched = true;
        _status = '已打开系统安装器，请按提示完成安装';
        _bytesText = '';
      } else if (result.canceled) {
        _status = '';
        _progress = 0;
      } else {
        _status = '';
        _bytesText = '';
        _error = result.error ?? '更新失败';
        _errorCode = result.errorCode;
      }
    });
  }

  Future<void> _exitApp() async {
    // 强制更新失败时的「退出 App」：关闭根 Activity；不修改强制更新状态，重启后仍会阻塞。
    try {
      await SystemNavigator.pop();
    } catch (_) {}
  }

  Future<void> _openSettings() async {
    try {
      await Updater.openInstallSettings();
    } catch (_) {}
  }

  @override
  Widget build(BuildContext context) {
    final info = widget.info;
    final meta = 'v${info.version}（当前 v$kAppVersion）${info.sizeText.isEmpty ? '' : ' · ${info.sizeText}'}';
    return PopScope(
      canPop: false,
      child: Scaffold(
        backgroundColor: YYColors.bg1,
        body: YYBackdrop(
          child: SafeArea(
            child: Center(
              child: SingleChildScrollView(
                padding: const EdgeInsets.fromLTRB(18, 14, 18, 14),
                child: YYCard(
                  padding: const EdgeInsets.fromLTRB(18, 16, 18, 14),
                  radius: 20,
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      const Row(children: [YYBrandLockup(logoSize: 28, brushSize: 22)]),
                      const SizedBox(height: 14),
                      const Text(
                        '此版本为强制更新，必须更新后才能继续使用',
                        style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.5),
                      ),
                      const SizedBox(height: 6),
                      Text(meta, style: const TextStyle(fontSize: 11, color: YYColors.muted, height: 1.5)),
                      if (info.notes.trim().isNotEmpty) ...[
                        const SizedBox(height: 10),
                        Container(
                          constraints: const BoxConstraints(maxHeight: 150),
                          padding: const EdgeInsets.fromLTRB(10, 8, 10, 8),
                          decoration: BoxDecoration(
                            color: const Color(0xFFF8F9FD),
                            borderRadius: BorderRadius.circular(12),
                            border: Border.all(color: YYColors.line),
                          ),
                          child: SingleChildScrollView(
                            child: Text(info.notes.trim(), style: const TextStyle(fontSize: 12, color: YYColors.inkSoft, height: 1.6)),
                          ),
                        ),
                      ],
                      if (_status.isNotEmpty) ...[
                        const SizedBox(height: 12),
                        Text(_status, style: const TextStyle(fontSize: 12, color: YYColors.inkSoft, height: 1.5)),
                      ],
                      if (_running) ...[
                        const SizedBox(height: 8),
                        ClipRRect(
                          borderRadius: BorderRadius.circular(999),
                          child: LinearProgressIndicator(
                            value: _progress > 0 ? _progress : null,
                            minHeight: 6,
                            backgroundColor: YYColors.line,
                            color: YYColors.primary,
                          ),
                        ),
                        if (_bytesText.isNotEmpty) ...[
                          const SizedBox(height: 6),
                          Text('${(_progress * 100).round()}% · $_bytesText', style: const TextStyle(fontSize: 10.5, color: YYColors.muted, height: 1.4)),
                        ],
                      ],
                      if (_error != null) ...[
                        const SizedBox(height: 12),
                        Container(
                          padding: const EdgeInsets.fromLTRB(10, 8, 10, 8),
                          decoration: BoxDecoration(
                            color: const Color(0xFFFFF4F1),
                            borderRadius: BorderRadius.circular(12),
                            border: Border.all(color: const Color(0xFFFFDCD4)),
                          ),
                          child: Text(_error!, style: const TextStyle(fontSize: 11.5, color: Color(0xFFD4665A), height: 1.5)),
                        ),
                      ],
                      const SizedBox(height: 14),
                      if (_error != null) ...[
                        YYPrimaryButton(label: '重试', onTap: _running ? null : _start, height: 46, radius: 13),
                        const SizedBox(height: 4),
                        Row(
                          mainAxisAlignment: MainAxisAlignment.center,
                          children: [
                            if (_errorCode == 'NEED_PERMISSION')
                              TextButton(onPressed: _openSettings, child: const Text('去设置允许安装', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600))),
                            TextButton(
                              onPressed: _exitApp,
                              child: const Text('退出 App', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: YYColors.muted)),
                            ),
                          ],
                        ),
                      ] else
                        YYPrimaryButton(
                          label: _launched ? '重新打开系统安装器' : '立即更新',
                          onTap: _running ? null : _start,
                          loading: _running,
                          height: 46,
                          radius: 13,
                        ),
                    ],
                  ),
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}


// ---------------------------------------------------------------------------
// 会话顶部工具条（展开态 / 收起态）——展示型组件：紧凑单行 + 可横向滑动按钮，便于小屏布局与交互测试
// ---------------------------------------------------------------------------
class SessionTopBar extends StatelessWidget {
  const SessionTopBar({
    super.key,
    required this.connected,
    required this.noFrameWarning,
    required this.status,
    required this.transport,
    required this.latencyText,
    required this.latencyHigh,
    required this.showNetPanel,
    required this.onLatencyTap,
    required this.onCollapse,
    required this.onDisconnect,
    required this.qualityLabel,
    required this.onQualityTap,
    required this.spec,
    required this.zoom,
    required this.isLandscape,
    required this.panelOpen,
    required this.onRotate,
    required this.onKeyboardTap,
    required this.onZoomReset,
    this.regionActive = false,
    this.onRegionTap,
    this.gameActive = false,
    this.onGameTap,
    this.onGameSettingsTap,
    this.onEditLayoutTap,
    this.winActive = false,
    this.onWinTap,
    this.qualityChip = '',
    this.videoChannelChip = '',
    this.telemetry,
    this.fallback = false,
    this.barWidth = 800,
  });

  /// 1.5.50：结构化遥测（非空 → 新设计状态栏 SessionStatusBar；为空 → 旧版工具条，兼容旧调用方/旧测试）。
  final SessionTelemetry? telemetry;
  final bool fallback;

  /// 1.5.50：状态栏可用宽度（dp）→ <600 走窄屏布局。
  final double barWidth;

  final bool connected;
  final bool noFrameWarning;
  final String status;
  final String transport;
  final String latencyText;
  final bool latencyHigh;
  final bool showNetPanel;
  final VoidCallback onLatencyTap;
  final VoidCallback onCollapse;
  final VoidCallback onDisconnect;
  final String qualityLabel;
  final VoidCallback onQualityTap;
  final String spec;
  final double zoom;
  final bool isLandscape;
  final bool panelOpen;
  final VoidCallback onRotate;
  final VoidCallback onKeyboardTap;
  final VoidCallback onZoomReset;

  /// 区域选区模式：工具条「区域」按钮高亮 + 点击进入/取消选区。
  final bool regionActive;
  final VoidCallback? onRegionTap;

  /// 游戏模式：工具条「游戏」按钮高亮 + 点击切换（1.5.1）。
  final bool gameActive;
  final VoidCallback? onGameTap;

  /// 1.5.50：原右下角浮动的「摇杆设置」「布局编辑」入口收进顶栏「更多」菜单后，经这里回调。
  final VoidCallback? onGameSettingsTap;
  final VoidCallback? onEditLayoutTap;

  /// 渲染指定窗口（1.5.3）：工具条「窗口」按钮高亮（处于窗口模式）+ 打开窗口侧栏。
  final bool winActive;
  final VoidCallback? onWinTap;

  /// 1.5.5 当前画质紧凑 chip（如「1080P·59.8fps·超分开」「…·直出」「…·超分不可用」）。
  final String qualityChip;

  /// 1.5.8 视频通道独立 chip。
  final String videoChannelChip;

  @override
  Widget build(BuildContext context) {
    final statusText = (connected && !noFrameWarning) ? '已连接' : status;
    final zoomed = zoom > 1.001;
    // 1.5.50（A）：telemetry 非空 → 新设计状态栏（品牌/状态胶囊/路由/延迟/画质/通道/图标托盘/遥测 ribbon + 详情折叠）
    final tel = telemetry;
    if (tel != null) {
      final view = buildSessionStatusView(SessionStatusInput(
        connected: connected,
        noFrameWarning: noFrameWarning,
        status: status,
        transport: transport,
        latencyText: latencyText,
        latencyHigh: latencyHigh,
        fallback: fallback,
        qualityLabel: qualityLabel,
        videoChannelChip: videoChannelChip,
        spec: spec,
        telemetry: tel,
        gameActive: gameActive,
        width: barWidth,
      ));
      return SessionStatusBar(
        view: view,
        onRotate: onRotate,
        onKeyboardTap: onKeyboardTap,
        onRegionTap: onRegionTap ?? () {},
        onGameTap: onGameTap ?? () {},
        onWinTap: onWinTap ?? () {},
        onZoomReset: onZoomReset,
        onCollapse: onCollapse,
        onDisconnect: onDisconnect,
        onQualityTap: onQualityTap,
        onLatencyTap: onLatencyTap,
        onMoreAction: (a) {
          if (a == 'collapse') {
            onCollapse();
          } else if (a == 'zoom') {
            onZoomReset();
          } else if (a == 'net') {
            onLatencyTap();
          } else if (a == 'gameSettings') {
            onGameSettingsTap?.call();
          } else if (a == 'editLayout') {
            onEditLayoutTap?.call();
          }
        },
        zoom: zoom,
        isLandscape: isLandscape,
        panelOpen: panelOpen,
        regionActive: regionActive,
        gameActive: gameActive,
        winActive: winActive,
        showNetPanel: showNetPanel,
      );
    }
    return Listener(
      behavior: HitTestBehavior.opaque,
      child: Container(
        padding: const EdgeInsets.fromLTRB(11, 9, 11, 10),
        decoration: BoxDecoration(
          color: const Color(0xE01B1F35),
          borderRadius: BorderRadius.circular(19),
          border: Border.all(color: Colors.white.withValues(alpha: 0.14)),
          boxShadow: const [BoxShadow(color: Color(0x3D1C2246), blurRadius: 30, offset: Offset(0, 16))],
        ),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            // 1.5.5：当前画质摘要（真实状态：分辨率/实际fps/超分/显示路径），正常/游戏两页状态栏都显示
            if (qualityChip.isNotEmpty)
              Padding(
                padding: const EdgeInsets.only(bottom: 4),
                child: Row(
                  children: [
                    const Icon(Icons.high_quality_outlined, size: 11, color: Color(0xFFB3A7FF)),
                    const SizedBox(width: 4),
                    Expanded(
                      child: Text(
                        qualityChip,
                        key: const ValueKey('quality-summary-chip'),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(fontSize: 10.5, fontWeight: FontWeight.w600, color: Color(0xFFDDE2F5), height: 1.2),
                      ),
                    ),
                  ],
                ),
              ),
            // 行1：状态行（连接 / 传输方式 / 延迟 / 收起 / 断开）
            Row(
              children: [
                Container(
                  width: 7,
                  height: 7,
                  decoration: BoxDecoration(
                    shape: BoxShape.circle,
                    color: connected ? const Color(0xFF38D99A) : const Color(0xFFFFC46B),
                    boxShadow: [
                      BoxShadow(
                        color: (connected ? const Color(0xFF38D99A) : const Color(0xFFFFC46B)).withValues(alpha: 0.18),
                        spreadRadius: 3,
                      ),
                    ],
                  ),
                ),
                const SizedBox(width: 5),
                Expanded(
                  child: Row(
                    children: [
                      Flexible(
                        child: Text(
                          statusText,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: const TextStyle(fontSize: 11, fontWeight: FontWeight.w700, color: Color(0xFFF2F4FF), height: 1),
                        ),
                      ),
                      if (transport != '-') ...[
                        const SizedBox(width: 7),
                        Flexible(child: _SessionTransportPill(transport)),
                      ],
                      const SizedBox(width: 5),
                      Flexible(
                        child: _SessionLatencyToggle(
                          text: latencyText,
                          high: latencyHigh,
                          active: showNetPanel,
                          onTap: onLatencyTap,
                        ),
                      ),
                    ],
                  ),
                ),
                const SizedBox(width: 6),
                _SessionBarIconButton(
                  icon: Icons.keyboard_arrow_up_rounded,
                  tooltip: '收起工具栏',
                  onTap: onCollapse,
                ),
                const SizedBox(width: 6),
                GestureDetector(
                  behavior: HitTestBehavior.opaque,
                  onTap: onDisconnect,
                  child: Container(
                    height: 25,
                    padding: const EdgeInsets.symmetric(horizontal: 9),
                    decoration: BoxDecoration(
                      color: const Color(0x1FFF7A6B),
                      borderRadius: BorderRadius.circular(8),
                      border: Border.all(color: const Color(0x52FF7A6B)),
                    ),
                    child: const Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Icon(Icons.power_settings_new_rounded, size: 12, color: Color(0xFFFFA69B)),
                        SizedBox(width: 4),
                        Text('断开', style: TextStyle(fontSize: 9.5, fontWeight: FontWeight.w700, color: Color(0xFFFFA69B), height: 1)),
                      ],
                    ),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 6),
            // 行2（单行紧凑）：画质 chip（唯一画质入口，点开画质浮层）+ 规格文字（Expanded 省略号）
            // + 右侧工具按钮（旋转 / 键盘/文本 / 放大百分比）放在横向 ScrollView 里：
            // 窄屏可横向滑动查看，不换行、不溢出、不挤压 chip 与规格文字。
            LayoutBuilder(
              builder: (context, constraints) {
                return Row(
                  children: [
                    // 左侧（占剩余宽度）：画质 chip（唯一画质入口，可收缩省略）+ 规格文字（Expanded 省略号）
                    Expanded(
                      child: Row(
                        children: [
                          Flexible(
                            flex: 4,
                            child: _SessionQualityChipButton(label: qualityLabel, onTap: onQualityTap),
                          ),
                          const SizedBox(width: 6),
                          Expanded(
                            flex: 5,
                            child: Text(
                              spec,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: const TextStyle(fontSize: 9, fontWeight: FontWeight.w600, letterSpacing: 0.15, color: Color(0xFFBFC7E4), height: 1.3),
                            ),
                          ),
                          const SizedBox(width: 6),
                          if (videoChannelChip.isNotEmpty) _SessionVideoChip(videoChannelChip),
                        ],
                      ),
                    ),
                    // 右侧：工具按钮（旋转 / 键盘/文本 / 放大百分比）最多占行宽 40%，
                    // 超出部分在横向 ScrollView 里滑动查看：不换行、不溢出、不挤压左侧 chip 与规格文字。
                    ConstrainedBox(
                      constraints: BoxConstraints(maxWidth: constraints.maxWidth * 0.40),
                      child: SingleChildScrollView(
                        scrollDirection: Axis.horizontal,
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            _SessionToolButton(label: '旋转', active: isLandscape, onTap: onRotate),
                            const SizedBox(width: 6),
                            _SessionToolButton(label: '键盘/文本', active: panelOpen, onTap: onKeyboardTap),
                            const SizedBox(width: 6),
                            // 1.4.11 局部区域渲染：进入选区（框选）模式 / 再点取消选区
                            _SessionToolButton(label: '区域', active: regionActive, onTap: onRegionTap ?? () {}),
                            const SizedBox(width: 6),
                            // 1.5.1 游戏模式：会话内快速切换虚拟按键层
                            if (gameActive) _SessionToolButton(label: '游戏', active: gameActive, onTap: onGameTap ?? () {}), // 1.5.50：正常模式隐藏游戏按钮（入口保留在首页）
                            const SizedBox(width: 6),
                            // 1.5.3 渲染指定窗口：打开「对方打开的窗口」侧栏（win_get / win_select）
                            _SessionToolButton(label: '窗口', active: winActive, onTap: onWinTap ?? () {}),
                            if (zoomed) ...[
                              const SizedBox(width: 6),
                              // 放大后显示当前缩放百分比；点击复位到 1:1。
                              _SessionToolButton(label: '${(zoom * 100).round()}%', active: true, onTap: onZoomReset),
                            ],
                          ],
                        ),
                      ),
                    ),
                  ],
                );
              },
            ),
          ],
        ),
      ),
    );
  }
}

/// 收起态工具条：小胶囊（已连接 · 传输方式 · 延迟，点它展开）+ 旋转 + 放大时的 1:1 复位。
class SessionCollapsedBar extends StatelessWidget {
  const SessionCollapsedBar({
    super.key,
    required this.connected,
    required this.noFrameWarning,
    required this.status,
    required this.transport,
    required this.latencyText,
    required this.latencyHigh,
    required this.zoom,
    required this.onExpand,
    required this.onRotate,
    required this.onZoomReset,
    this.qualityChip = '',
    this.videoChannelChip = '',
  });

  final bool connected;
  final bool noFrameWarning;
  final String status;
  final String transport;
  final String latencyText;
  final bool latencyHigh;
  final double zoom;
  final VoidCallback onExpand;
  final VoidCallback onRotate;
  final VoidCallback onZoomReset;

  /// 1.5.5：当前画质紧凑 chip（收起条也显示）。
  final String qualityChip;

  /// 1.5.8 视频通道独立 chip。
  final String videoChannelChip;

  @override
  Widget build(BuildContext context) {
    final zoomed = zoom > 1.001;
    return Row(
      mainAxisAlignment: MainAxisAlignment.center,
      children: [
        Flexible(
          child: GestureDetector(
            behavior: HitTestBehavior.opaque,
            onTap: onExpand,
            child: Container(
              height: 32,
              padding: const EdgeInsets.fromLTRB(11, 0, 7, 0),
              decoration: BoxDecoration(
                color: const Color(0xD91B1F35),
                borderRadius: BorderRadius.circular(999),
                border: Border.all(color: Colors.white.withValues(alpha: 0.14)),
                boxShadow: const [BoxShadow(color: Color(0x3D1C2246), blurRadius: 20, offset: Offset(0, 8))],
              ),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Container(
                    width: 7,
                    height: 7,
                    decoration: BoxDecoration(
                      shape: BoxShape.circle,
                      color: connected ? const Color(0xFF38D99A) : const Color(0xFFFFC46B),
                    ),
                  ),
                  const SizedBox(width: 6),
                  Flexible(
                    child: ConstrainedBox(
                      constraints: const BoxConstraints(maxWidth: 150),
                      child: Text(
                        ((connected && !noFrameWarning) ? '已连接' : status) + (qualityChip.isEmpty ? '' : ' · $qualityChip') + (videoChannelChip.isEmpty ? '' : ' · $videoChannelChip'),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(fontSize: 10.5, fontWeight: FontWeight.w700, color: Color(0xFFF2F4FF), height: 1),
                      ),
                    ),
                  ),
                  if (transport != '-') ...[
                    const SizedBox(width: 6),
                    Flexible(child: _SessionTransportPill(transport)),
                  ],
                  // 1.5.50：展开入口改明显——带「展开」文字的加粗下拉胶囊（整条胶囊仍可点）
                  const SizedBox(width: 6),
                  Container(
                    height: 22,
                    padding: const EdgeInsets.symmetric(horizontal: 7),
                    decoration: BoxDecoration(
                      color: const Color(0x3D6C5CE7),
                      borderRadius: BorderRadius.circular(999),
                      border: Border.all(color: const Color(0x66A099FF)),
                    ),
                    child: const Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Text('展开', style: TextStyle(fontSize: 10, fontWeight: FontWeight.w800, color: Color(0xFFF1EEFF), height: 1.1)),
                        SizedBox(width: 1),
                        Icon(Icons.keyboard_arrow_down_rounded, size: 18, color: Color(0xFFF1EEFF)),
                      ],
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
        // 收起状态下也能一键手动旋转（横屏 ↔ 竖屏）。
        const SizedBox(width: 6),
        Tooltip(
          message: '旋转画面（横屏 ↔ 竖屏）',
          child: GestureDetector(
            behavior: HitTestBehavior.opaque,
            onTap: onRotate,
            child: Container(
              width: 36,
              height: 32,
              alignment: Alignment.center,
              decoration: BoxDecoration(
                color: const Color(0xE61B1F35),
                borderRadius: BorderRadius.circular(999),
                border: Border.all(color: Colors.white.withValues(alpha: 0.14)),
              ),
              child: const Icon(Icons.screen_rotation_rounded, size: 16, color: Color(0xFFDDE2F5)),
            ),
          ),
        ),
        if (zoomed) ...[
          const SizedBox(width: 6),
          GestureDetector(
            behavior: HitTestBehavior.opaque,
            onTap: onZoomReset,
            child: Container(
              height: 32,
              padding: const EdgeInsets.symmetric(horizontal: 9),
              decoration: BoxDecoration(
                color: const Color(0xE61B1F35),
                borderRadius: BorderRadius.circular(999),
                border: Border.all(color: Colors.white.withValues(alpha: 0.14)),
              ),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  const Text('1:1', style: TextStyle(fontSize: 10, fontWeight: FontWeight.w700, color: Color(0xFFDDE2F5), height: 1)),
                  const SizedBox(width: 4),
                  Text('${(zoom * 100).round()}%', style: const TextStyle(fontSize: 9, fontWeight: FontWeight.w600, color: Color(0xFFBFC7E4), height: 1)),
                ],
              ),
            ),
          ),
        ],
      ],
    );
  }
}

/// 画质 chip：唯一画质入口（点开/关闭画质浮层），显示当前档位（如「自动 · 1080P 60」）。
class _SessionQualityChipButton extends StatelessWidget {
  const _SessionQualityChipButton({required this.label, required this.onTap});

  final String label;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return Tooltip(
      message: '画质设置',
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: onTap,
        child: Container(
          height: 20,
          padding: const EdgeInsets.symmetric(horizontal: 6),
          decoration: BoxDecoration(
            color: const Color(0x3D6C5CE7),
            borderRadius: BorderRadius.circular(6),
            border: Border.all(color: const Color(0x66A099FF)),
          ),
          child: Center(
            widthFactor: 1,
            child: Text(
              label,
              maxLines: 1,
              softWrap: false,
              overflow: TextOverflow.ellipsis,
              style: const TextStyle(fontSize: 8.5, fontWeight: FontWeight.w700, color: Color(0xFFEDEAFF), height: 1),
            ),
          ),
        ),
      ),
    );
  }
}

/// 顶部状态行的延迟按钮：显示「延迟 23 ms」+ 展开/收起箭头，点按切换网络状态面板。
class _SessionLatencyToggle extends StatelessWidget {
  const _SessionLatencyToggle({required this.text, required this.high, required this.active, required this.onTap});

  final String text;
  final bool high;
  final bool active;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final color = high ? const Color(0xFFFFC46B) : const Color(0xFFBFC7E4);
    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: onTap,
      child: Padding(
        padding: const EdgeInsets.symmetric(vertical: 4, horizontal: 2),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Flexible(
              child: Text(
                text,
                maxLines: 1,
                softWrap: false,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(fontSize: 9, fontWeight: FontWeight.w700, color: color, height: 1),
              ),
            ),
            const SizedBox(width: 2),
            Icon(active ? Icons.keyboard_arrow_up_rounded : Icons.keyboard_arrow_down_rounded, size: 12, color: color),
          ],
        ),
      ),
    );
  }
}

/// 顶部工具条状态行右侧的收起按钮。
class _SessionBarIconButton extends StatelessWidget {
  const _SessionBarIconButton({required this.icon, required this.tooltip, required this.onTap});

  final IconData icon;
  final String tooltip;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return Tooltip(
      message: tooltip,
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: onTap,
        child: Container(
          width: 25,
          height: 25,
          alignment: Alignment.center,
          decoration: BoxDecoration(
            color: const Color(0x14FFFFFF),
            borderRadius: BorderRadius.circular(8),
            border: Border.all(color: const Color(0x21FFFFFF)),
          ),
          child: Icon(icon, size: 16, color: const Color(0xFFDDE2F5)),
        ),
      ),
    );
  }
}

/// 1.5.8：视频通道 chip。
class _SessionVideoChip extends StatelessWidget {
  const _SessionVideoChip(this.text);

  final String text;

  @override
  Widget build(BuildContext context) {
        final fb = text.contains('回退');
    final Color bg;
    final Color border;
    final Color fg;
    {
      bg = const Color(0x264A7DFF);
      border = const Color(0x404A7DFF);
      fg = const Color(0xFFA9C4FF);
    }
    return Container(
      key: const ValueKey('video-channel-chip'),
      height: 20,
      padding: const EdgeInsets.symmetric(horizontal: 7),
      decoration: BoxDecoration(color: bg, borderRadius: BorderRadius.circular(6), border: Border.all(color: border)),
      child: Center(
        widthFactor: 1,
        child: Text(
          text,
          maxLines: 1,
          softWrap: false,
          overflow: TextOverflow.ellipsis,
          style: TextStyle(fontSize: 9, fontWeight: FontWeight.w700, letterSpacing: 0.2, color: fg, height: 1),
        ),
      ),
    );
  }
}

class _SessionTransportPill extends StatelessWidget {
  const _SessionTransportPill(this.text);

  final String text;

  @override
  Widget build(BuildContext context) {
    final t = text;
    Color bg, border, fg;
    if (t.contains('局域网') || t.toUpperCase().contains('LAN')) {
      bg = const Color(0x262BC893);
      border = const Color(0x3866E8B9);
      fg = const Color(0xFF7FEBC6);
    } else if (t.contains('中继') || t.toUpperCase().contains('TURN')) {
      bg = const Color(0x26FFB86B);
      border = const Color(0x3DFFB86B);
      fg = const Color(0xFFFFD2A1);
    } else {
      bg = const Color(0x264A7DFF);
      border = const Color(0x404A7DFF);
      fg = const Color(0xFFA9C4FF);
    }
    return Container(
      height: 20,
      padding: const EdgeInsets.symmetric(horizontal: 7),
      decoration: BoxDecoration(color: bg, borderRadius: BorderRadius.circular(6), border: Border.all(color: border)),
      child: Center(
        widthFactor: 1,
        child: Text(
          t,
          maxLines: 1,
          softWrap: false,
          overflow: TextOverflow.ellipsis,
          style: TextStyle(fontSize: 9, fontWeight: FontWeight.w700, letterSpacing: 0.2, color: fg, height: 1),
        ),
      ),
    );
  }
}

class _SessionToolButton extends StatelessWidget {
  const _SessionToolButton({required this.label, required this.active, required this.onTap});

  final String label;
  final bool active;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: onTap,
      child: Container(
        height: 27,
        padding: const EdgeInsets.symmetric(horizontal: 7),
        alignment: Alignment.center,
        decoration: BoxDecoration(
          color: active ? const Color(0x526C5CE7) : const Color(0x12FFFFFF),
          borderRadius: BorderRadius.circular(8),
          border: Border.all(color: active ? const Color(0x70A099FF) : const Color(0x21FFFFFF)),
        ),
        child: Text(
          label,
          style: TextStyle(fontSize: 9, fontWeight: FontWeight.w600, color: active ? const Color(0xFFF1EEFF) : const Color(0xFFDDE2F5), height: 1),
        ),
      ),
    );
  }
}

/// 文件互传的 DataChannel 发送适配：文本 / 二进制帧 / bufferedAmount 都走会话现有的 "xk" 通道。
class _DcFsOutbound implements FsOutbound {
  _DcFsOutbound(this._owner);

  final _RemoteHomePageState _owner;

  @override
  bool get isConnected => _owner._connected && _owner._dc != null;

  @override
  int get bufferedAmount => _owner._dc?.bufferedAmount ?? 0;

  @override
  Future<void> sendText(String text) async {
    final dc = _owner._dc;
    if (dc == null || !_owner._connected) throw StateError('未连接');
    await dc.send(RTCDataChannelMessage(text));
  }

  @override
  Future<void> sendBinary(Uint8List frame) async {
    final dc = _owner._dc;
    if (dc == null || !_owner._connected) throw StateError('未连接');
    await dc.send(RTCDataChannelMessage.fromBinary(frame));
  }
}
