import 'package:flutter/material.dart';
import '../l10n/app_localizations.dart';
import '../services/ticket_service.dart';
import '../theme/pacer_theme.dart';
import 'dashboard_screen.dart';
import 'db_instance_screen.dart';
import 'oncall_ops_screen.dart';
import 'profile_screen.dart';
import 'ticket_list_screen.dart';

class HomeNavigation extends StatefulWidget {
  const HomeNavigation({super.key});

  @override
  State<HomeNavigation> createState() => _HomeNavigationState();
}

class _HomeNavigationState extends State<HomeNavigation> {
  int _currentIndex = 0;

  final List<Widget> _screens = const [
    TicketListScreen(),
    DbInstanceScreen(),
    OnCallOpsScreen(),
    DashboardScreen(),
    ProfileScreen(),
  ];

  @override
  void initState() {
    super.initState();
    TicketService().addListener(_onTicketUpdate);
    LocaleController.instance.addListener(_onTicketUpdate);
  }

  void _onTicketUpdate() {
    if (mounted) setState(() {});
  }

  @override
  void dispose() {
    TicketService().removeListener(_onTicketUpdate);
    LocaleController.instance.removeListener(_onTicketUpdate);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final pendingCount = TicketService().pendingCount;
    final isDark = Theme.of(context).brightness == Brightness.dark;
    final unselectedColor = isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final surfaceColor = isDark ? const Color(0xFF1E293B) : Colors.white;
    final borderColor = isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);

    return LayoutBuilder(
      builder: (context, constraints) {
        final isWide = constraints.maxWidth >= 720;

        return Scaffold(
          body: isWide
              ? Row(
                  children: [
                    NavigationRail(
                      selectedIndex: _currentIndex,
                      onDestinationSelected: (index) => setState(() => _currentIndex = index),
                      backgroundColor: surfaceColor,
                      labelType: NavigationRailLabelType.all,
                      selectedIconTheme: const IconThemeData(color: PacerTheme.primaryBlue),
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
                ),
          bottomNavigationBar: isWide
              ? null
              : BottomNavigationBar(
                  currentIndex: _currentIndex,
                  onTap: (index) => setState(() => _currentIndex = index),
                  type: BottomNavigationBarType.fixed,
                  backgroundColor: surfaceColor,
                  selectedItemColor: PacerTheme.primaryBlue,
                  unselectedItemColor: unselectedColor,
                  selectedFontSize: 12,
                  unselectedFontSize: 12,
                  selectedLabelStyle: const TextStyle(fontWeight: FontWeight.bold),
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
