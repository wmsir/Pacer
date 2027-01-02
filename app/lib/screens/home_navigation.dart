import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';
import '../l10n/app_localizations.dart';
import '../services/api_service.dart';
import '../services/app_lock_gate_service.dart';
import '../services/auth_service.dart';
import '../services/offline_push_gateway_service.dart';
import '../services/realtime_sse_service.dart';
import '../services/ticket_service.dart';
import '../theme/pacer_theme.dart';
import '../widgets/governance/app_lock_pin_sheet.dart';
import 'dashboard_screen.dart';
import 'db_instance_screen.dart';
import 'governance_guard_screen.dart';
import 'login_screen.dart';
import 'oncall_ops_screen.dart';
import 'profile_screen.dart';
import 'ticket_list_screen.dart';

class HomeNavigation extends StatefulWidget {
  const HomeNavigation({super.key});

  @override
  State<HomeNavigation> createState() => _HomeNavigationState();
}

class _HomeNavigationState extends State<HomeNavigation>
    with WidgetsBindingObserver {
  int _currentIndex = 0;
  StreamSubscription<RealtimePushEvent>? _sseSub;
  StreamSubscription<PushWakeRouteTarget>? _wakeRouteSub;
  DateTime? _lastTicketRefreshAt;
  bool _showingIdleUnlockSheet = false;

  // 手机端 BottomNavigationBar 保持 5 项清晰不拥挤（治理应急台可通过宽屏 NavigationRail 或工作台顶部卡片一键进入）
  static const List<int> _narrowScreenIndices = [0, 1, 2, 4, 5];

  final List<Widget> _screens = const [
    TicketListScreen(),
    DbInstanceScreen(),
    OnCallOpsScreen(),
    GovernanceGuardScreen(),
    DashboardScreen(),
    ProfileScreen(),
  ];

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    TicketService().addListener(_onStateChanged);
    LocaleController.instance.addListener(_onStateChanged);
    ApiService().sandboxDemoModeNotifier.addListener(_onSandboxModeChanged);
    RealtimeSseService().stateNotifier.addListener(_onStateChanged);

    // 仅在非沙箱且存在真实令牌时挂载 SSE 实时推送流，避免轮询并杜绝沙箱误连生产
    RealtimeSseService().attachConsumer();
    _sseSub = RealtimeSseService().events.listen(_handleRealtimeEvent);
    _wakeRouteSub =
        OfflinePushGatewayService().wakeRoutes.listen(_handlePushWakeRoute);
    final pendingWake = OfflinePushGatewayService().consumePendingWakeRoute();
    if (pendingWake != null) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _handlePushWakeRoute(pendingWake);
      });
    }
  }

  void _handlePushWakeRoute(PushWakeRouteTarget target) {
    if (!mounted) return;
    unawaited(OfflinePushGatewayService().navigateToWakeTarget(context, target));
  }

  void _onStateChanged() {
    if (!mounted) return;
    if (SchedulerBinding.instance.schedulerPhase ==
        SchedulerPhase.persistentCallbacks) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) setState(() {});
      });
      return;
    }
    setState(() {});
  }

  void _onSandboxModeChanged() {
    if (ApiService().isSandboxDemoMode) {
      RealtimeSseService().disconnect();
    } else if (AuthService().hasLiveToken) {
      unawaited(RealtimeSseService().connect());
    }
    if (mounted) setState(() {});
  }

  void _handleRealtimeEvent(RealtimePushEvent event) {
    if (!mounted || ApiService().isSandboxDemoMode) return;

    if (event.isTicketApproval) {
      final now = DateTime.now();
      if (_lastTicketRefreshAt == null ||
          now.difference(_lastTicketRefreshAt!) >= const Duration(seconds: 2)) {
        _lastTicketRefreshAt = now;
        unawaited(TicketService().fetchTickets(forceRefresh: true));
      }
    }

    if (event.isSchemaDrift ||
        event.isCdcAlert ||
        event.isBreakglassActivated) {
      final color = event.isBreakglassActivated || event.isSchemaDrift
          ? PacerTheme.riskHigh
          : PacerTheme.riskMedium;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(event.title),
          backgroundColor: color,
          duration: const Duration(seconds: 4),
        ),
      );
    }
  }

  Future<void> _exitSandboxMode() async {
    await AuthService().logout();
    if (!mounted) return;
    Navigator.of(context).pushAndRemoveUntil(
      MaterialPageRoute(builder: (_) => const LoginScreen()),
      (route) => false,
    );
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    AppLockGateService().onLifecycleStateChanged(state);
    if (state == AppLifecycleState.resumed &&
        AppLockGateService().requiresUnlock &&
        !_showingIdleUnlockSheet &&
        mounted) {
      _showingIdleUnlockSheet = true;
      WidgetsBinding.instance.addPostFrameCallback((_) async {
        if (!mounted) {
          _showingIdleUnlockSheet = false;
          return;
        }
        try {
          await AppLockPinSheet.ensureUnlocked(context);
        } finally {
          _showingIdleUnlockSheet = false;
        }
      });
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _sseSub?.cancel();
    _wakeRouteSub?.cancel();
    RealtimeSseService().detachConsumer();
    RealtimeSseService().stateNotifier.removeListener(_onStateChanged);
    ApiService().sandboxDemoModeNotifier.removeListener(_onSandboxModeChanged);
    TicketService().removeListener(_onStateChanged);
    LocaleController.instance.removeListener(_onStateChanged);
    super.dispose();
  }

  Widget _buildSandboxBanner() {
    return Material(
      key: const Key('sandbox_demo_banner'),
      color: const Color(0xFFF59E0B),
      child: SafeArea(
        bottom: false,
        child: Container(
          width: double.infinity,
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 7),
          decoration: const BoxDecoration(
            color: Color(0xFFF59E0B),
            border: Border(
              bottom: BorderSide(color: Color(0xFFD97706), width: 1),
            ),
          ),
          child: Row(
            children: [
              const Icon(
                Icons.warning_amber_rounded,
                size: 18,
                color: Color(0xFF451A03),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  appTr('sandboxDemoBanner'),
                  style: const TextStyle(
                    fontSize: 12.5,
                    fontWeight: FontWeight.bold,
                    color: Color(0xFF451A03),
                  ),
                ),
              ),
              const SizedBox(width: 8),
              TextButton(
                key: const Key('sandbox_exit_btn'),
                style: TextButton.styleFrom(
                  backgroundColor: const Color(0xFF78350F),
                  foregroundColor: Colors.white,
                  padding: const EdgeInsets.symmetric(
                    horizontal: 10,
                    vertical: 4,
                  ),
                  minimumSize: const Size(0, 28),
                  tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                ),
                onPressed: _exitSandboxMode,
                child: Text(
                  appTr('sandboxExitButton'),
                  style: const TextStyle(
                    fontSize: 11.5,
                    fontWeight: FontWeight.w600,
                  ),
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _buildRailConnectionPill() {
    final state = RealtimeSseService().connectionState;
    final Color dotColor;
    final String label;
    switch (state) {
      case RealtimeConnectionState.connected:
        dotColor = PacerTheme.riskLow;
        label = appTr('sseConnected');
        break;
      case RealtimeConnectionState.connecting:
        dotColor = PacerTheme.accentCyan;
        label = appTr('sseConnecting');
        break;
      case RealtimeConnectionState.reconnecting:
        dotColor = PacerTheme.riskMedium;
        label = appTr('sseReconnecting');
        break;
      case RealtimeConnectionState.sandboxSkipped:
        dotColor = const Color(0xFFF59E0B);
        label = appTr('sseSandboxSkipped');
        break;
      case RealtimeConnectionState.disconnected:
        dotColor = const Color(0xFF94A3B8);
        label = appTr('sseDisconnected');
        break;
    }

    return Tooltip(
      message: label,
      child: Container(
        key: const Key('home_sse_status_badge'),
        margin: const EdgeInsets.only(top: 10, bottom: 6),
        padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 4),
        decoration: BoxDecoration(
          color: dotColor.withValues(alpha: 0.14),
          borderRadius: BorderRadius.circular(10),
          border: Border.all(color: dotColor.withValues(alpha: 0.4)),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Container(
              width: 7,
              height: 7,
              decoration: BoxDecoration(
                shape: BoxShape.circle,
                color: dotColor,
              ),
            ),
            const SizedBox(width: 4),
            Text(
              state == RealtimeConnectionState.connected ? 'LIVE' : 'SSE',
              style: TextStyle(
                fontSize: 9.5,
                fontWeight: FontWeight.bold,
                color: dotColor,
              ),
            ),
          ],
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final pendingCount = TicketService().pendingCount;
    final isSandbox = ApiService().isSandboxDemoMode;
    final isDark = Theme.of(context).brightness == Brightness.dark;
    final unselectedColor =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final surfaceColor = isDark ? const Color(0xFF1E293B) : Colors.white;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);

    return LayoutBuilder(
      builder: (context, constraints) {
        final isWide = constraints.maxWidth >= 720;

        final mainContent = isWide
            ? Row(
                children: [
                  NavigationRail(
                    selectedIndex: _currentIndex,
                    onDestinationSelected: (index) =>
                        setState(() => _currentIndex = index),
                    leading: _buildRailConnectionPill(),
                    backgroundColor: surfaceColor,
                    labelType: NavigationRailLabelType.all,
                    selectedIconTheme:
                        const IconThemeData(color: PacerTheme.primaryBlue),
                    unselectedIconTheme: IconThemeData(color: unselectedColor),
                    selectedLabelTextStyle: const TextStyle(
                      color: PacerTheme.primaryBlue,
                      fontSize: 12,
                      fontWeight: FontWeight.bold,
                    ),
                    unselectedLabelTextStyle: TextStyle(
                      color: unselectedColor,
                      fontSize: 12,
                    ),
                    destinations: [
                      NavigationRailDestination(
                        icon: Badge(
                          isLabelVisible: pendingCount > 0,
                          label: Text('$pendingCount'),
                          backgroundColor: const Color(0xFFEF4444),
                          child: const Icon(Icons.assignment_turned_in_outlined),
                        ),
                        selectedIcon: Badge(
                          isLabelVisible: pendingCount > 0,
                          label: Text('$pendingCount'),
                          backgroundColor: const Color(0xFFEF4444),
                          child: const Icon(Icons.assignment_turned_in),
                        ),
                        label: Text(appTr('navTickets')),
                      ),
                      NavigationRailDestination(
                        icon: const Icon(Icons.dns_outlined),
                        selectedIcon: const Icon(Icons.dns),
                        label: Text(appTr('navInstances')),
                      ),
                      NavigationRailDestination(
                        icon: const Icon(Icons.emergency_outlined),
                        selectedIcon: const Icon(Icons.emergency),
                        label: Text(appTr('navOnCall')),
                      ),
                      NavigationRailDestination(
                        icon: const Icon(Icons.verified_user_outlined),
                        selectedIcon: const Icon(Icons.verified_user),
                        label: Text(appTr('navGovernance')),
                      ),
                      NavigationRailDestination(
                        icon: const Icon(Icons.analytics_outlined),
                        selectedIcon: const Icon(Icons.analytics),
                        label: Text(appTr('navDashboard')),
                      ),
                      NavigationRailDestination(
                        icon: const Icon(Icons.person_outline),
                        selectedIcon: const Icon(Icons.person),
                        label: Text(appTr('navProfile')),
                      ),
                    ],
                  ),
                  VerticalDivider(thickness: 1, width: 1, color: borderColor),
                  Expanded(
                    child: IndexedStack(
                      index: _currentIndex,
                      children: _screens,
                    ),
                  ),
                ],
              )
            : IndexedStack(
                index: _currentIndex,
                children: _screens,
              );

        return Scaffold(
          body: Column(
            children: [
              if (isSandbox) _buildSandboxBanner(),
              Expanded(child: mainContent),
            ],
          ),
          bottomNavigationBar: isWide
              ? null
              : BottomNavigationBar(
                  currentIndex: _narrowScreenIndices.contains(_currentIndex)
                      ? _narrowScreenIndices.indexOf(_currentIndex)
                      : 3,
                  onTap: (index) => setState(
                    () => _currentIndex = _narrowScreenIndices[index],
                  ),
                  type: BottomNavigationBarType.fixed,
                  backgroundColor: surfaceColor,
                  selectedItemColor: PacerTheme.primaryBlue,
                  unselectedItemColor: unselectedColor,
                  selectedFontSize: 12,
                  unselectedFontSize: 12,
                  selectedLabelStyle:
                      const TextStyle(fontWeight: FontWeight.bold),
                  items: [
                    BottomNavigationBarItem(
                      icon: Badge(
                        isLabelVisible: pendingCount > 0,
                        label: Text('$pendingCount'),
                        backgroundColor: const Color(0xFFEF4444),
                        child: const Icon(Icons.assignment_turned_in_outlined),
                      ),
                      activeIcon: Badge(
                        isLabelVisible: pendingCount > 0,
                        label: Text('$pendingCount'),
                        backgroundColor: const Color(0xFFEF4444),
                        child: const Icon(Icons.assignment_turned_in),
                      ),
                      label: appTr('navTickets'),
                    ),
                    BottomNavigationBarItem(
                      icon: const Icon(Icons.dns_outlined),
                      activeIcon: const Icon(Icons.dns),
                      label: appTr('navInstances'),
                    ),
                    BottomNavigationBarItem(
                      icon: const Icon(Icons.emergency_outlined),
                      activeIcon: const Icon(Icons.emergency),
                      label: appTr('navOnCall'),
                    ),
                    BottomNavigationBarItem(
                      icon: const Icon(Icons.analytics_outlined),
                      activeIcon: const Icon(Icons.analytics),
                      label: appTr('navDashboard'),
                    ),
                    BottomNavigationBarItem(
                      icon: const Icon(Icons.person_outline),
                      activeIcon: const Icon(Icons.person),
                      label: appTr('navProfile'),
                    ),
                  ],
                ),
        );
      },
    );
  }
}
