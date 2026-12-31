// 妍宇远程 · 手机端（Android 控制端）视觉主题
// 对应视觉稿：ui_mockup_mobile\style.css
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

/// 1.5.55：版本号由构建注入（build_android_local.ps1 从 pubspec.yaml 解析后传
/// `--dart-define=YY_APP_VERSION=<version>`），不再手改常量；未注入时回退默认值。
/// 关于/我的/设置页显示与更新检查（app_state.dart 用 kAppVersion 请求 /api/v1/update/latest）都随它变化。
const String kAppVersion = String.fromEnvironment('YY_APP_VERSION', defaultValue: '1.0.0');

class YYColors {
  YYColors._();

  // ===== 设计 token（design/tokens.json · light 盘，1.4.10 冻结）=====
  static const Color ink = Color(0xFF171B26);
  static const Color ink2 = Color(0xFF3E4759);
  static const Color inkSoft = Color(0xFF3E4759);
  static const Color muted = Color(0xFF667085);
  static const Color faint = Color(0xFF8A94A6);
  static const Color line = Color(0xFFE4E8F0);
  static const Color line2 = Color(0xFFEEF1F6);
  static const Color lineStrong = Color(0xFFD3D9E5);
  static const Color primary = Color(0xFF5B4BD7);
  static const Color primaryHover = Color(0xFF4D3FC4);
  static const Color primaryPressed = Color(0xFF4235AE);
  static const Color primary2 = Color(0xFF2F66D9);
  static const Color primarySoft = Color(0xFFEEECFF);
  static const Color primarySoft2 = Color(0xFFE2DEFF);
  static const Color onPrimary = Color(0xFFFFFFFF);
  static const Color blueSoft = Color(0xFFEAF1FF);
  static const Color coral = Color(0xFFB42318);
  static const Color coralSoft = Color(0xFFFDEDEA);
  static const Color surface = Color(0xFFFFFFFF);
  static const Color surface2 = Color(0xFFF8F9FC);
  static const Color surface3 = Color(0xFFF1F3F8);
  static const Color surfaceSoft = Color(0xFFF8F9FC);
  static const Color bg1 = Color(0xFFF6F7FB);
  static const Color bg2 = Color(0xFFEEF1F8);
  static const Color success = Color(0xFF0B7F50);
  static const Color successDark = Color(0xFF0B7F50);
  static const Color successSoft = Color(0xFFE7F6EE);
  static const Color warn = Color(0xFFB45309);
  static const Color warnSoft = Color(0xFFFFF4DC);
  static const Color danger = Color(0xFFB42318);
  static const Color dangerSoft = Color(0xFFFDEDEA);
  static const Color info = Color(0xFF2459C4);
  static const Color infoSoft = Color(0xFFEAF1FF);
  static const Color online = Color(0xFF0E9F6E);
  static const Color fieldLabel = Color(0xFF667085);
  static const Color inputText = Color(0xFF171B26);
  static const Color placeholder = Color(0xFF8A94A6);
  static const Color link = Color(0xFF5B4BD7);
  // 深色播放器 / 看图器底色（阅读器深色模式也用）
  static const Color darkBg = Color(0xFF0B0D13);
  static const Color darkSurface = Color(0xFF171A22);

  // 品牌渐变只用于 Logo / 登录 hero / 头像；普通按钮用纯色 primary。
  static const LinearGradient gradient = LinearGradient(
    begin: Alignment.topLeft,
    end: Alignment.bottomRight,
    colors: [Color(0xFF5B4BD7), Color(0xFF4A5FE4), Color(0xFF2F66D9)],
    stops: [0.0, 0.48, 1.0],
  );

  static const LinearGradient avatarGradient = LinearGradient(
    begin: Alignment.topLeft,
    end: Alignment.bottomRight,
    colors: [Color(0xFF5B4BD7), Color(0xFF4A5FE4)],
  );

  static const LinearGradient iconTileGradient = LinearGradient(
    begin: Alignment.topLeft,
    end: Alignment.bottomRight,
    colors: [Color(0xFFEEECFF), Color(0xFFEAF1FF)],
  );

  static const LinearGradient keepBodyGradient = LinearGradient(
    begin: Alignment.topLeft,
    end: Alignment.bottomRight,
    colors: [Color(0xFFF8F7FF), Color(0xFFF7FAFF)],
  );

  // shadow token（light）：sm 用于列表/设备卡；pop 用于弹层/传输条（模糊 ≤ 36）。
  static List<BoxShadow> get cardShadow => [
        const BoxShadow(color: Color(0x0A101828), blurRadius: 8, offset: Offset(0, 2)),
      ];

  static List<BoxShadow> get softShadow => [
        const BoxShadow(color: Color(0x0A101828), blurRadius: 4, offset: Offset(0, 1)),
      ];

  static List<BoxShadow> get popShadow => [
        const BoxShadow(color: Color(0x29101828), blurRadius: 28, offset: Offset(0, 10)),
        const BoxShadow(color: Color(0x0F101828), blurRadius: 6, offset: Offset(0, 2)),
      ];

  static List<BoxShadow> get primaryShadow => [
        const BoxShadow(color: Color(0x145B4BD7), blurRadius: 8, offset: Offset(0, 2)),
      ];

  static Color alpha(Color c, double a) => c.withValues(alpha: a);
}

ThemeData buildYYTheme() {
  final scheme = ColorScheme.fromSeed(
    seedColor: YYColors.primary,
    brightness: Brightness.light,
  ).copyWith(
    primary: YYColors.primary,
    secondary: YYColors.primary2,
    error: YYColors.danger,
    surface: Colors.white,
    onSurface: YYColors.ink,
  );
  return ThemeData(
    useMaterial3: true,
    brightness: Brightness.light,
    colorScheme: scheme,
    scaffoldBackgroundColor: YYColors.bg1,
    dividerColor: YYColors.line,
    splashFactory: InkRipple.splashFactory,
    textSelectionTheme: const TextSelectionThemeData(
      cursorColor: YYColors.primary,
      selectionColor: Color(0x336C5CE7),
      selectionHandleColor: YYColors.primary,
    ),
    appBarTheme: const AppBarTheme(
      backgroundColor: Colors.transparent,
      surfaceTintColor: Colors.transparent,
      elevation: 0,
      foregroundColor: YYColors.ink,
    ),
    dialogTheme: DialogThemeData(
      backgroundColor: Colors.white,
      surfaceTintColor: Colors.transparent,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(24)),
      titleTextStyle: const TextStyle(fontSize: 18, fontWeight: FontWeight.w700, color: YYColors.ink, height: 1.35),
      contentTextStyle: const TextStyle(fontSize: 15, color: YYColors.ink2, height: 1.6),
    ),
    bottomSheetTheme: const BottomSheetThemeData(
      backgroundColor: Colors.white,
      surfaceTintColor: Colors.transparent,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.vertical(top: Radius.circular(24))),
    ),
    snackBarTheme: SnackBarThemeData(
      behavior: SnackBarBehavior.floating,
      backgroundColor: const Color(0xFF232A3D),
      contentTextStyle: const TextStyle(fontSize: 13.5, color: Colors.white, height: 1.45),
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(14)),
      insetPadding: const EdgeInsets.fromLTRB(16, 0, 16, 16),
    ),
    textButtonTheme: TextButtonThemeData(
      style: TextButton.styleFrom(
        foregroundColor: YYColors.primary,
        textStyle: const TextStyle(fontSize: 14, fontWeight: FontWeight.w600),
        // 可点击按钮的最小触控 48dp（文本链接样式请用 YYTextLink）。
        minimumSize: const Size(48, 48),
        tapTargetSize: MaterialTapTargetSize.padded,
      ),
    ),
    progressIndicatorTheme: const ProgressIndicatorThemeData(color: YYColors.primary),
  );
}

/// 浅色渐变背景 + 光斑，对应视觉稿 .phone / .deco。
class YYBackdrop extends StatelessWidget {
  const YYBackdrop({super.key, required this.child, this.color});

  final Widget child;

  /// 非空时用指定底色（如会话模式黑色），默认浅色 bg1。
  final Color? color;

  @override
  Widget build(BuildContext context) {
    // 工作台改为纯色 bg（设计规范：去掉径向光斑/渐变，仅登录/引导保留品牌渐变）。
    return ColoredBox(color: color ?? YYColors.bg1, child: child);
  }
}

/// 会话/首页外壳（1.5.2 回归修复）：
/// active 切换只改**属性**（背景色黑/浅色、SafeArea 内边距 0/正常、TabBar 隐藏），**从不改变 widget 树结构**。
/// 1.5.1 曾在 HomeShell 里写 `if (active) return Scaffold(...)` 改变树结构 → IndexedStack 里的 RemoteHomePage 被卸载重建，
/// 旧 State.dispose() 调 _disposePeer() 关闭 WebRTC peer → 刚连上就断、进不了会话。
class SessionStableFrame extends StatelessWidget {
  const SessionStableFrame({super.key, required this.active, required this.child});

  final bool active;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    return YYBackdrop(
      color: active ? Colors.black : null,
      child: SafeArea(
        top: !active,
        left: !active,
        right: !active,
        bottom: false,
        child: child,
      ),
    );
  }
}

/// 官方 Logo（assets/brand/logo.png）。
class YYLogo extends StatelessWidget {
  const YYLogo({super.key, this.size = 33});

  final double size;

  @override
  Widget build(BuildContext context) {
    return Image.asset(
      'assets/brand/logo.png',
      width: size,
      height: size,
      fit: BoxFit.contain,
      filterQuality: FilterQuality.medium,
      errorBuilder: (_, _, _) => Icon(Icons.link_rounded, size: size * 0.8, color: YYColors.primary),
    );
  }
}

/// 书法体「妍宇远程」四字字标（全书法体，字体见 assets/fonts/MaShanZheng-Subset.ttf）。
class YYWordmark extends StatelessWidget {
  const YYWordmark({super.key, this.brushSize = 27, this.hero = false});

  final double brushSize;
  final bool hero;

  @override
  Widget build(BuildContext context) {
    return Text(
      '妍宇远程',
      maxLines: 1,
      softWrap: false,
      style: TextStyle(
        fontFamily: 'YYBrush',
        fontSize: brushSize,
        height: 1.05,
        letterSpacing: hero ? 1.2 : 0.6,
        color: const Color(0xFF23283A),
      ),
    );
  }
}

/// Logo + 字标组合。
class YYBrandLockup extends StatelessWidget {
  const YYBrandLockup({super.key, this.logoSize = 33, this.brushSize = 27});

  final double logoSize;
  final double brushSize;

  @override
  Widget build(BuildContext context) {
    return Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        YYLogo(size: logoSize),
        const SizedBox(width: 8),
        YYWordmark(brushSize: brushSize),
      ],
    );
  }
}

/// 账号头像：紫蓝渐变圆 + 首字 + 在线小圆点。
class YYAvatar extends StatelessWidget {
  const YYAvatar({super.key, required this.name, this.size = 27, this.showOnline = true, this.fontSize});

  final String name;
  final double size;
  final bool showOnline;
  final double? fontSize;

  @override
  Widget build(BuildContext context) {
    final trimmed = name.trim();
    final ch = trimmed.isEmpty ? '妍' : trimmed.substring(0, 1).toUpperCase();
    final dot = size * 0.30;
    return SizedBox(
      width: size,
      height: size,
      child: Stack(
        clipBehavior: Clip.none,
        children: [
          Container(
            width: size,
            height: size,
            alignment: Alignment.center,
            decoration: BoxDecoration(
              shape: BoxShape.circle,
              gradient: YYColors.avatarGradient,
              boxShadow: [
                BoxShadow(
                  color: const Color(0x385667EB),
                  blurRadius: size * 0.37,
                  offset: Offset(0, size * 0.15),
                ),
              ],
            ),
            child: Text(
              ch,
              style: TextStyle(
                fontFamily: 'YYBrush',
                fontSize: fontSize ?? size * 0.62,
                height: 1,
                color: Colors.white,
              ),
            ),
          ),
          if (showOnline)
            Positioned(
              right: -1,
              bottom: -1,
              child: Container(
                width: dot,
                height: dot,
                decoration: BoxDecoration(
                  shape: BoxShape.circle,
                  color: const Color(0xFF1DB477),
                  border: Border.all(color: const Color(0xFFF7F8FE), width: size * 0.075),
                ),
              ),
            ),
        ],
      ),
    );
  }
}

/// 白色圆角卡片。
class YYCard extends StatelessWidget {
  const YYCard({
    super.key,
    required this.child,
    this.padding = const EdgeInsets.all(16),
    this.margin,
    this.radius = 20,
    this.color = Colors.white,
    this.gradient,
    this.border = true,
    this.shadow = true,
  });

  final Widget child;
  final EdgeInsetsGeometry padding;
  final EdgeInsetsGeometry? margin;
  final double radius;
  final Color color;
  final Gradient? gradient;
  final bool border;
  final bool shadow;

  @override
  Widget build(BuildContext context) {
    return Container(
      margin: margin,
      padding: padding,
      decoration: BoxDecoration(
        color: gradient == null ? color : null,
        gradient: gradient,
        borderRadius: BorderRadius.circular(radius),
        border: border ? Border.all(color: YYColors.line) : null,
        boxShadow: shadow ? YYColors.cardShadow : null,
      ),
      child: child,
    );
  }
}

/// 紫蓝渐变主按钮。
class YYPrimaryButton extends StatelessWidget {
  const YYPrimaryButton({
    super.key,
    required this.label,
    this.icon,
    this.onTap,
    this.height = 50,
    this.radius = 14,
    this.loading = false,
    this.fontSize = 15,
    this.expand = true,
    this.trailing,
  });

  final String label;
  final Widget? icon;
  final VoidCallback? onTap;
  final double height;
  final double radius;
  final bool loading;
  final double fontSize;
  final bool expand;

  /// 1.5.50：按钮文字右侧的尾随图标（如主按钮「连接」右侧的 ›）。
  final Widget? trailing;

  @override
  Widget build(BuildContext context) {
    final enabled = onTap != null && !loading;
    final content = Row(
      mainAxisSize: expand ? MainAxisSize.max : MainAxisSize.min,
      mainAxisAlignment: MainAxisAlignment.center,
      children: [
        if (loading)
          const SizedBox(
            width: 15,
            height: 15,
            child: CircularProgressIndicator(strokeWidth: 2, color: Colors.white),
          )
        else
          ?icon,
        if (loading || icon != null) const SizedBox(width: 7),
        Flexible(
          child: Text(
            label,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: TextStyle(fontSize: fontSize, fontWeight: FontWeight.w700, color: YYColors.onPrimary, letterSpacing: 0.2),
          ),
        ),
        if (trailing != null) ...[
          const SizedBox(width: 6),
          trailing!,
        ],
      ],
    );
    return Opacity(
      opacity: enabled ? 1 : 0.62,
      child: DecoratedBox(
        decoration: BoxDecoration(
          // 设计规范：应用内主按钮用纯色 primary（无渐变/无 24px 彩色大阴影）。
          color: YYColors.primary,
          borderRadius: BorderRadius.circular(radius),
          boxShadow: enabled ? YYColors.primaryShadow : null,
        ),
        child: Material(
          color: Colors.transparent,
          child: InkWell(
            onTap: enabled ? onTap : null,
            borderRadius: BorderRadius.circular(radius),
            child: SizedBox(
              height: height,
              width: expand ? double.infinity : null,
              child: Padding(
                padding: const EdgeInsets.symmetric(horizontal: 14),
                child: Center(widthFactor: expand ? 1 : 0, child: content),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

/// 浅色胶囊按钮（次要操作）。
class YYSoftButton extends StatelessWidget {
  const YYSoftButton({
    super.key,
    required this.label,
    this.onTap,
    this.height = 48,
    this.radius = 14,
    this.fontSize = 14,
    this.color = YYColors.ink,
    this.background = Colors.white,
    this.borderColor = YYColors.lineStrong,
    this.expand = false,
    this.icon,
  });

  final String label;
  final VoidCallback? onTap;
  final double height;
  final double radius;
  final double fontSize;
  final Color color;
  final Color background;
  final Color borderColor;
  final bool expand;
  final Widget? icon;

  @override
  Widget build(BuildContext context) {
    return Material(
      color: background,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(radius),
        side: BorderSide(color: borderColor),
      ),
      child: InkWell(
        onTap: onTap,
        borderRadius: BorderRadius.circular(radius),
        child: SizedBox(
          height: height,
          width: expand ? double.infinity : null,
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 10),
            child: Row(
              mainAxisSize: expand ? MainAxisSize.max : MainAxisSize.min,
              mainAxisAlignment: MainAxisAlignment.center,
              children: [
                if (icon != null) ...[icon!, const SizedBox(width: 4)],
                Text(label, style: TextStyle(fontSize: fontSize, fontWeight: FontWeight.w700, color: color, height: 1)),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

/// 与视觉稿一致的圆角输入框（前缀图标 + 可选尾部动作）。
class YYInputField extends StatelessWidget {
  const YYInputField({
    super.key,
    required this.controller,
    required this.hint,
    this.icon,
    this.height = 46,
    this.radius = 13,
    this.fontSize = 13,
    this.fontWeight = FontWeight.w500,
    this.letterSpacing,
    this.obscure = false,
    this.suffix,
    this.error = false,
    this.fillColor = YYColors.surfaceSoft,
    this.borderColor = YYColors.line,
    this.keyboardType,
    this.textInputAction,
    this.onChanged,
    this.onSubmitted,
    this.focusNode,
    this.autofocus = false,
    this.enabled = true,
    this.maxLength,
    this.inputFormatters,
  });

  final TextEditingController controller;
  final String hint;
  final IconData? icon;
  final double height;
  final double radius;
  final double fontSize;
  final FontWeight fontWeight;
  final double? letterSpacing;
  final bool obscure;
  final Widget? suffix;
  final bool error;
  final Color fillColor;
  final Color borderColor;
  final TextInputType? keyboardType;
  final TextInputAction? textInputAction;
  final ValueChanged<String>? onChanged;
  final ValueChanged<String>? onSubmitted;
  final FocusNode? focusNode;
  final bool autofocus;
  final bool enabled;
  final int? maxLength;
  final List<TextInputFormatter>? inputFormatters;

  @override
  Widget build(BuildContext context) {
    return Container(
      height: height,
      decoration: BoxDecoration(
        color: error ? const Color(0xFFFFF9F8) : fillColor,
        borderRadius: BorderRadius.circular(radius),
        border: Border.all(
          color: error ? YYColors.danger.withValues(alpha: 0.78) : borderColor,
        ),
        boxShadow: error
            ? [BoxShadow(color: YYColors.coral.withValues(alpha: 0.08), spreadRadius: 3)]
            : null,
      ),
      child: Row(
        children: [
          if (icon != null)
            Padding(
              padding: const EdgeInsets.only(left: 12, right: 8),
              child: Icon(icon, size: height < 42 ? 15 : 17, color: error ? const Color(0xFFE97B6E) : const Color(0xFF949DB1)),
            ),
          Expanded(
            child: TextField(
              controller: controller,
              obscureText: obscure,
              enabled: enabled,
              focusNode: focusNode,
              autofocus: autofocus,
              keyboardType: keyboardType,
              textInputAction: textInputAction,
              maxLength: maxLength,
              inputFormatters: inputFormatters,
              onChanged: onChanged,
              onSubmitted: onSubmitted,
              style: TextStyle(
                fontSize: fontSize,
                fontWeight: fontWeight,
                letterSpacing: letterSpacing,
                color: YYColors.inputText,
              ),
              cursorHeight: fontSize + 3,
              decoration: InputDecoration(
                isDense: true,
                counterText: '',
                border: InputBorder.none,
                enabledBorder: InputBorder.none,
                focusedBorder: InputBorder.none,
                disabledBorder: InputBorder.none,
                contentPadding: EdgeInsets.zero,
                hintText: hint,
                hintStyle: TextStyle(fontSize: fontSize, fontWeight: FontWeight.w400, color: YYColors.placeholder),
              ),
            ),
          ),
          if (suffix != null) Padding(padding: const EdgeInsets.only(right: 5), child: suffix!),
          if (icon == null && suffix == null) const SizedBox(width: 12),
        ],
      ),
    );
  }
}

/// 密码可见性切换按钮（放进 [YYInputField.suffix]）。
class YYObscureToggle extends StatelessWidget {
  const YYObscureToggle({super.key, required this.obscure, required this.onTap});

  final bool obscure;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return InkResponse(
      onTap: onTap,
      radius: 18,
      child: SizedBox(
        width: 32,
        height: 32,
        child: Icon(
          obscure ? Icons.visibility_outlined : Icons.visibility_off_outlined,
          size: 18,
          color: YYColors.muted,
        ),
      ),
    );
  }
}

/// 视觉稿风格开关（45×26 渐变轨道 + 白色滑块）。
class YYSwitch extends StatelessWidget {
  const YYSwitch({super.key, required this.value, this.onChanged});

  final bool value;
  final ValueChanged<bool>? onChanged;

  @override
  Widget build(BuildContext context) {
    final active = onChanged != null;
    return Semantics(
      button: true,
      toggled: value,
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: active ? () => onChanged!(!value) : null,
        child: AnimatedContainer(
          duration: const Duration(milliseconds: 180),
          curve: Curves.easeOut,
          width: 45,
          height: 26,
          padding: const EdgeInsets.all(3),
          decoration: BoxDecoration(
            borderRadius: BorderRadius.circular(999),
            gradient: value ? YYColors.gradient : null,
            color: value ? null : const Color(0xFFDCE2EE),
            boxShadow: value
                ? [const BoxShadow(color: Color(0x405767EE), blurRadius: 12, offset: Offset(0, 6))]
                : null,
          ),
          child: AnimatedAlign(
            duration: const Duration(milliseconds: 180),
            curve: Curves.easeOut,
            alignment: value ? Alignment.centerRight : Alignment.centerLeft,
            child: Container(
              width: 20,
              height: 20,
              decoration: const BoxDecoration(
                shape: BoxShape.circle,
                color: Colors.white,
                boxShadow: [BoxShadow(color: Color(0x382F3B5A), blurRadius: 5, offset: Offset(0, 2))],
              ),
            ),
          ),
        ),
      ),
    );
  }
}

/// 勾选框行（记住账号 / 用户协议）。
class YYCheckbox extends StatelessWidget {
  const YYCheckbox({super.key, required this.value, required this.onChanged, this.size = 16});

  final bool value;
  final ValueChanged<bool>? onChanged;
  final double size;

  @override
  Widget build(BuildContext context) {
    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: onChanged == null ? null : () => onChanged!(!value),
      child: AnimatedContainer(
        duration: const Duration(milliseconds: 140),
        width: size,
        height: size,
        decoration: BoxDecoration(
          borderRadius: BorderRadius.circular(5),
          gradient: value ? YYColors.gradient : null,
          color: value ? null : Colors.white,
          border: value ? null : Border.all(color: const Color(0xFFD4DAE9), width: 1.5),
          boxShadow: value
              ? [const BoxShadow(color: Color(0x385C67F2), blurRadius: 10, offset: Offset(0, 4))]
              : null,
        ),
        child: value ? Icon(Icons.check_rounded, size: size * 0.72, color: Colors.white) : null,
      ),
    );
  }
}

/// 小标签（局域网 / 离线 / 控制端 等）。
/// 触控命中区 ≥48dp 的包装（视觉尺寸可小，命中区固定 48；带语义 label）。
class YYHitBox extends StatelessWidget {
  const YYHitBox({
    super.key,
    required this.child,
    this.onTap,
    this.onLongPress,
    this.minSize = 48,
    this.semanticLabel,
    this.radius = 12,
  });

  final Widget child;
  final VoidCallback? onTap;
  final VoidCallback? onLongPress;
  final double minSize;
  final String? semanticLabel;
  final double radius;

  @override
  Widget build(BuildContext context) {
    final tappable = onTap != null || onLongPress != null;
    final box = ConstrainedBox(
      constraints: BoxConstraints(minWidth: minSize, minHeight: minSize),
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: onTap,
        onLongPress: onLongPress,
        child: Center(widthFactor: 1, heightFactor: 1, child: child),
      ),
    );
    return Semantics(
      button: tappable,
      label: semanticLabel,
      child: box,
    );
  }
}

/// 文本链接样式按钮（不强制 48 最小尺寸，用于“查看错误详情”之类内联文字链）。
class YYTextLink extends StatelessWidget {
  const YYTextLink(this.text, {super.key, this.onTap, this.color = YYColors.primary, this.fontSize = 13});

  final String text;
  final VoidCallback? onTap;
  final Color color;
  final double fontSize;

  @override
  Widget build(BuildContext context) {
    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: onTap,
      child: Padding(
        padding: const EdgeInsets.symmetric(vertical: 6),
        child: Text(text, style: TextStyle(fontSize: fontSize, fontWeight: FontWeight.w600, color: color, height: 1.4)),
      ),
    );
  }
}

class YYTag extends StatelessWidget {
  const YYTag(this.text, {super.key, this.color = YYColors.muted, this.background = YYColors.surface3, this.height = 24, this.fontSize = 12});

  final String text;
  final Color color;
  final Color background;
  final double height;
  final double fontSize;

  @override
  Widget build(BuildContext context) {
    return Container(
      height: height,
      padding: const EdgeInsets.symmetric(horizontal: 7),
      alignment: Alignment.center,
      decoration: BoxDecoration(color: background, borderRadius: BorderRadius.circular(7)),
      child: Text(
        text,
        style: TextStyle(fontSize: fontSize, fontWeight: FontWeight.w700, color: color, height: 1, letterSpacing: 0.2),
      ),
    );
  }
}

/// 图标底座（浅紫渐变圆角方块）。
class YYIconTile extends StatelessWidget {
  const YYIconTile({super.key, required this.icon, this.size = 38, this.iconSize = 20, this.color = const Color(0xFF5B5EE8), this.gradient = YYColors.iconTileGradient, this.radius = 12});

  final IconData icon;
  final double size;
  final double iconSize;
  final Color color;
  final Gradient? gradient;
  final double radius;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: size,
      height: size,
      alignment: Alignment.center,
      decoration: BoxDecoration(
        gradient: gradient,
        color: gradient == null ? color.withValues(alpha: 0.10) : null,
        borderRadius: BorderRadius.circular(radius),
      ),
      child: Icon(icon, size: iconSize, color: color),
    );
  }
}

/// 轻提示。
void showYYToast(BuildContext context, String message, {bool error = false}) {
  final messenger = ScaffoldMessenger.maybeOf(context);
  if (messenger == null) return;
  messenger.hideCurrentSnackBar();
  messenger.showSnackBar(
    SnackBar(
      content: Text(message),
      backgroundColor: error ? const Color(0xFFB94A3E) : null,
      duration: Duration(seconds: error ? 4 : 2),
    ),
  );
}

/// 小标题 + 珊瑚点（eyebrow）。
class YYeyebrow extends StatelessWidget {
  const YYeyebrow(this.text, {super.key});

  final String text;

  @override
  Widget build(BuildContext context) {
    return Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        Container(
          width: 6,
          height: 6,
          decoration: BoxDecoration(
            shape: BoxShape.circle,
            color: YYColors.coral,
            boxShadow: [BoxShadow(color: YYColors.coral.withValues(alpha: 0.14), spreadRadius: 3)],
          ),
        ),
        const SizedBox(width: 7),
        Text(text, style: const TextStyle(fontSize: 10.5, fontWeight: FontWeight.w700, letterSpacing: 0.8, color: YYColors.primary, height: 16 / 10.5)),
      ],
    );
  }
}
