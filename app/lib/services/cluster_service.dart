import 'package:flutter/foundation.dart';
import 'package:flutter/scheduler.dart';
import '../models/db_instance_model.dart';
import 'api_service.dart';
import 'mock_data_service.dart';

class ClusterMetrics {
  final int totalQps;
  final int totalConnections;
  final int breakerCount;
  final double sla;
  final int activeBatchJobs;

  const ClusterMetrics({
    required this.totalQps,
    required this.totalConnections,
    required this.breakerCount,
    required this.sla,
    required this.activeBatchJobs,
  });
}

class ClusterService extends ChangeNotifier {
  static final ClusterService _instance = ClusterService._internal();
  factory ClusterService() => _instance;
  ClusterService._internal();

  List<DbInstance> _instances = [];
  bool _isLoading = false;
  String? _errorMessage;

  List<DbInstance> get instances => _instances;
  bool get isLoading => _isLoading;
  String? get errorMessage => _errorMessage;

  void _notifySafe() {
    if (SchedulerBinding.instance.schedulerPhase ==
        SchedulerPhase.persistentCallbacks) {
      SchedulerBinding.instance.addPostFrameCallback((_) => notifyListeners());
      return;
    }
    notifyListeners();
  }

  void clear() {
    _instances = [];
    _isLoading = false;
    _errorMessage = null;
    _notifySafe();
  }

  /// 拉取数据库实例列表：
  /// - 仅在显式开启本地演示沙箱模式时加载沙箱实例；
  /// - 生产模式下网络失败明确呈现真实错误，严禁静默降级为模拟数据。
  Future<void> fetchInstances({bool forceRefresh = false}) async {
    if (_instances.isNotEmpty && !forceRefresh) return;
    _isLoading = true;
    _errorMessage = null;
    _notifySafe();

    if (ApiService().isSandboxDemoMode) {
      _instances = MockDataService.getMockInstances();
      _isLoading = false;
      _notifySafe();
      return;
    }

    try {
      final resp = await ApiService().get('/api/v1/instance/list');
      if (resp is List) {
        _instances = resp
            .whereType<Map>()
            .map((item) => DbInstance.fromJson(Map<String, dynamic>.from(item)))
            .toList();
      } else if (resp is Map && resp['data'] is List) {
        _instances = (resp['data'] as List)
            .whereType<Map>()
            .map((item) => DbInstance.fromJson(Map<String, dynamic>.from(item)))
            .toList();
      } else {
        _instances = [];
      }
    } catch (e) {
      _errorMessage = '无法获取生产数据库实例列表：$e';
      debugPrint(_errorMessage);
    }

    _isLoading = false;
    _notifySafe();
  }

  ClusterMetrics getMetrics() {
    int totalQps = 0;
    int totalConn = 0;
    for (var inst in _instances) {
      totalQps += inst.qps;
      totalConn += inst.activeConnections;
    }
    return ClusterMetrics(
      totalQps: totalQps,
      totalConnections: totalConn,
      breakerCount: 0,
      sla: _instances.isEmpty ? 0.0 : 100.0,
      activeBatchJobs: 0,
    );
  }
}
