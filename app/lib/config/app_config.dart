// 稳骥 Pacer · 全局网络配置（支持编译期 --dart-define 定制私有化地址与品牌信息）
class AppConfig {
  static const String appName = String.fromEnvironment(
    'PACER_APP_NAME',
    defaultValue: '稳骥 Pacer',
  );
  static const String appVersion = '1.1.0';
  static const String buildNumber = '20261216.1';

  /// 编译期企业内网离线隔离宏：--dart-define=PACER_AIR_GAPPED=true 时物理阻断一切外部遥测与外网请求
  static const bool airGappedMode = bool.fromEnvironment(
    'PACER_AIR_GAPPED',
    defaultValue: false,
  );
  static const String officialWebsite = String.fromEnvironment(
    'PACER_WEBSITE',
    defaultValue: 'https://pacer.example.com',
  );
  static const String officialEmail = String.fromEnvironment(
    'PACER_SUPPORT_EMAIL',
    defaultValue: 'support@example.com',
  );

  static const String defaultBaseUrl = String.fromEnvironment(
    'PACER_API_URL',
    defaultValue: 'http://127.0.0.1:8088',
  );

  // 可通过 --dart-define=PACER_API_URL / PACER_BACKUP_API_URL 配置主备网关
  static const String backupBaseUrl = String.fromEnvironment(
    'PACER_BACKUP_API_URL',
    defaultValue: 'http://127.0.0.1:8088',
  );

  static const List<GatewayNode> gatewayNodes = [
    GatewayNode(
      name: '默认业务主站',
      baseUrl: defaultBaseUrl,
      carrierTag: '主线路',
      isDefault: true,
    ),
    GatewayNode(
      name: '容灾备用节点',
      baseUrl: backupBaseUrl,
      carrierTag: '备用线路',
      isDefault: false,
    ),
  ];
}

class GatewayNode {
  final String name;
  final String baseUrl;
  final String carrierTag;
  final bool isDefault;

  const GatewayNode({
    required this.name,
    required this.baseUrl,
    required this.carrierTag,
    this.isDefault = false,
  });
}
