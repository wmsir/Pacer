import 'dart:convert';
import 'dart:io';
import 'package:flutter_test/flutter_test.dart';
import 'package:pacer_app/l10n/app_localizations.dart';

void main() {
  const expectedLocales = [
    'en',
    'zh-CN',
    'zh-TW',
    'de',
    'ja',
    'hi',
    'fr',
    'ru',
    'it',
    'pt',
    'ko',
    'es',
    'tr',
    'id',
    'nl',
    'ar',
    'vi',
  ];

  test('supports all 17 canonical locales with native names and Arabic RTL', () {
    expect(LocaleController.supportedLocales.length, 17);
    expect(
      LocaleController.supportedLocales.map((e) => e.code).toList(),
      expectedLocales,
    );
    expect(LocaleController.nativeNameOf('ja'), '日本語');
    expect(LocaleController.nativeNameOf('ko'), '한국어');
    expect(LocaleController.nativeNameOf('vi'), 'Tiếng Việt');
    expect(LocaleController.nativeNameOf('ar'), 'العربية');

    final ar = LocaleController.supportedLocales.firstWhere((e) => e.code == 'ar');
    expect(ar.isRtl, isTrue);
    for (final opt in LocaleController.supportedLocales) {
      if (opt.code != 'ar') {
        expect(opt.isRtl, isFalse);
      }
    }
  });

  test('normalizeLocale maps regional variants and falls back to en', () {
    expect(LocaleController.normalizeLocale('zh_Hans_CN'), 'zh-CN');
    expect(LocaleController.normalizeLocale('zh-HK'), 'zh-TW');
    expect(LocaleController.normalizeLocale('pt_BR'), 'pt');
    expect(LocaleController.normalizeLocale('sv-SE'), 'en');
    expect(LocaleController.normalizeLocale('pl-PL'), 'en');
    expect(LocaleController.normalizeLocale(''), 'en');
    expect(LocaleController.normalizeLocale(null), 'en');
  });

  test('all 17 JSON locale assets exist and share identical non-empty keys', () {
    final enFile = File('assets/i18n/en.json');
    expect(enFile.existsSync(), isTrue, reason: 'assets/i18n/en.json missing');
    final enMap = jsonDecode(enFile.readAsStringSync()) as Map<String, dynamic>;
    final enKeys = enMap.keys.toSet();
    expect(enKeys.length, greaterThanOrEqualTo(50));

    for (final code in expectedLocales) {
      final f = File('assets/i18n/$code.json');
      expect(f.existsSync(), isTrue, reason: 'Missing assets/i18n/$code.json');
      final map = jsonDecode(f.readAsStringSync()) as Map<String, dynamic>;
      expect(map.keys.toSet(), enKeys, reason: 'Key mismatch in $code.json');
      for (final entry in map.entries) {
        expect(
          (entry.value as String).trim().isNotEmpty,
          isTrue,
          reason: 'Empty value for ${entry.key} in $code.json',
        );
      }
    }
  });
}
