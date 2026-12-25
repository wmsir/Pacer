import 'package:flutter/material.dart';
import 'config/app_config.dart';
import 'l10n/app_localizations.dart';
import 'screens/splash_screen.dart';
import 'services/fwpt_telemetry_service.dart';
import 'theme/pacer_theme.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  await LocaleController.instance.init();
  if (!AppConfig.airGappedMode && FwptTelemetryService.enabled) {
    FwptTelemetryService.start();
  }
  runApp(const PacerApp());
}

class PacerApp extends StatelessWidget {
  const PacerApp({super.key});

  @override
  Widget build(BuildContext context) {
    return AnimatedBuilder(
      animation: LocaleController.instance,
      builder: (context, _) {
        final ctrl = LocaleController.instance;
        return MaterialApp(
          title: ctrl.t('appName').isNotEmpty ? ctrl.t('appName') : AppConfig.appName,
          debugShowCheckedModeBanner: false,
          theme: PacerTheme.lightTheme,
          darkTheme: PacerTheme.darkTheme,
          themeMode: ThemeMode.system,
          builder: (context, child) {
            return Directionality(
              textDirection: ctrl.textDirection,
              child: child ?? const SizedBox.shrink(),
            );
          },
          home: const SplashScreen(),
        );
      },
    );
  }
}
