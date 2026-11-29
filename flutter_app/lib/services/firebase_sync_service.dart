import 'dart:convert';
import 'package:http/http.dart' as http;
import '../models/house_plan_model.dart';
import '../models/thermostat_state.dart';

class FirebaseSyncResult {
  final bool ok;
  final int? statusCode;
  final int? latencyMs;
  final String messageTr;
  final String messageEn;
  final double? remoteTargetTemp;
  final double? remoteRoomTemp;
  final BoilerHardwareSensors? remoteSensors;
  final Map<String, RoomEspTelemetry> remoteRooms;

  const FirebaseSyncResult({
    required this.ok,
    this.statusCode,
    this.latencyMs,
    required this.messageTr,
    required this.messageEn,
    this.remoteTargetTemp,
    this.remoteRoomTemp,
    this.remoteSensors,
    this.remoteRooms = const {},
  });
}

class FirebaseSyncService {
  FirebaseSyncService._();

  static final Map<String, String> _anonymousIdTokens = <String, String>{};

  static bool isWebApiKey(String? raw) {
    final trimmed = raw?.trim() ?? '';
    return trimmed.startsWith('AIza') && trimmed.length >= 30;
  }

  static String sanitizeNodePath(String raw) {
    var cleaned = raw.trim().replaceAll(RegExp(r'\.json$'), '');
    cleaned = cleaned.replaceAll(RegExp(r'^/+|/+$'), '');
    cleaned = cleaned.replaceAll(RegExp(r'[^a-zA-Z0-9_\-/]'), '');
    return cleaned.isEmpty ? 'kombi' : cleaned;
  }

  static bool validateRtdbUrl(String raw) {
    final trimmed = raw.trim().replaceAll(RegExp(r'/+$'), '');
    if (trimmed.isEmpty) return false;
    final uri = Uri.tryParse(trimmed);
    if (uri == null || !uri.hasAuthority) return false;
    return uri.scheme == 'https' || uri.scheme == 'http';
  }

  static Future<String?> _resolveRtdbAuthToken(String? apiKey) async {
    final key = apiKey?.trim() ?? '';
    if (key.isEmpty) return null;
    if (!isWebApiKey(key)) return key;

    final cached = _anonymousIdTokens[key];
    if (cached != null && cached.isNotEmpty) return cached;

    try {
      final authUri = Uri.parse(
        'https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=${Uri.encodeComponent(key)}',
      );
      final resp = await http
          .post(
            authUri,
            headers: const {'Content-Type': 'application/json'},
            body: jsonEncode({'returnSecureToken': true}),
          )
          .timeout(const Duration(seconds: 6));
      if (resp.statusCode >= 200 && resp.statusCode < 300) {
        final decoded = jsonDecode(resp.body);
        if (decoded is Map<String, dynamic> && decoded['idToken'] is String) {
          final idToken = decoded['idToken'] as String;
          if (idToken.isNotEmpty) {
            _anonymousIdTokens[key] = idToken;
            return idToken;
          }
        }
      }
    } catch (_) {
      // Anonymous auth may be disabled or offline; fall back cleanly.
    }
    return null;
  }

  static Uri? _buildEndpoint(
    String baseUrl,
    String? authToken, {
    String nodePath = 'kombi',
  }) {
    if (!validateRtdbUrl(baseUrl)) return null;
    final trimmed = baseUrl.trim().replaceAll(RegExp(r'/+$'), '');
    final safeNode = sanitizeNodePath(nodePath);
    final token = authToken?.trim() ?? '';
    final suffix = token.isNotEmpty
        ? '/$safeNode.json?auth=${Uri.encodeComponent(token)}'
        : '/$safeNode.json';
    return Uri.tryParse('$trimmed$suffix');
  }

  /// Builds only command fields owned by the app so ESP32 telemetry (roomTemp,
  /// pressureBar, supplyTemp, returnTemp, etc.) is never overwritten.
  static Map<String, dynamic> buildPayload({
    required String roomName,
    required String espDeviceId,
    required double targetTemp,
    required BoilerTelemetry boiler,
    DateTime? timestamp,
  }) {
    return {
      'targetTemp': targetTemp,
      'boilerActive': boiler.isHeating,
      'flamePercent': boiler.flamePercent,
      'roomName': roomName,
      'espDeviceId': espDeviceId,
      'updatedAt': (timestamp ?? DateTime.now()).toUtc().toIso8601String(),
    };
  }

  static String buildPayloadPreviewJson({
    required String roomName,
    required String espDeviceId,
    required double targetTemp,
    required BoilerTelemetry boiler,
    DateTime? timestamp,
  }) {
    return const JsonEncoder.withIndent('  ').convert(
      buildPayload(
        roomName: roomName,
        espDeviceId: espDeviceId,
        targetTemp: targetTemp,
        boiler: boiler,
        timestamp: timestamp,
      ),
    );
  }

  /// Parses an HTTP 200 RTDB JSON snapshot into target command, room temp, and OpenTherm bus telemetry.
  static FirebaseSyncResult parsePullResponseBody(
    String body, {
    required String safeNode,
    int? statusCode,
    int? latencyMs,
  }) {
    final decoded = jsonDecode(body);
    double? target;
    double? room;
    BoilerHardwareSensors? sensors;

    final roomsMap = <String, RoomEspTelemetry>{};
    if (decoded is Map<String, dynamic>) {
      if (decoded['targetTemp'] is num) {
        final rawTarget = (decoded['targetTemp'] as num).toDouble();
        if (rawTarget.isFinite) {
          target = ThermostatMath.snapTemperature(rawTarget);
        }
      }
      if (decoded['roomTemp'] is num) {
        final rawRoom = (decoded['roomTemp'] as num).toDouble();
        if (rawRoom.isFinite && rawRoom >= -20.0 && rawRoom <= 60.0) {
          room = double.parse(rawRoom.toStringAsFixed(1));
        }
      }
      final hasHardwareBus = decoded['hardwareConnected'] == true ||
          decoded['supplyTemp'] is num ||
          decoded['returnTemp'] is num ||
          decoded['ionizationUa'] is num;
      if (hasHardwareBus) {
        sensors = BoilerHardwareSensors(
          isConnected: true,
          supplyTempC: (decoded['supplyTemp'] as num?)?.toDouble(),
          returnTempC: (decoded['returnTemp'] as num?)?.toDouble(),
          flamePercent: (decoded['flamePercent'] as num?)?.round(),
          pumpRpm: (decoded['pumpRpm'] as num?)?.round(),
          waterPressureBar: (decoded['pressureBar'] as num?)?.toDouble(),
          ionizationUa: (decoded['ionizationUa'] as num?)?.toDouble(),
          roomHumidityPercent: (decoded['humidity'] as num?)?.toDouble(),
          protocolLabel: (decoded['protocol'] as String?) ?? 'ESP32 / OpenTherm',
        );
      } else if (decoded['hardwareConnected'] == false) {
        sensors = const BoilerHardwareSensors.disconnected();
      }
      final rawRooms = decoded['rooms'];
      if (rawRooms is Map) {
        for (final entry in rawRooms.entries) {
          final nodeId = entry.key.toString().trim();
          if (nodeId.isEmpty || entry.value is! Map) continue;
          final rMap = Map<String, dynamic>.from(entry.value as Map);
          final rTemp = (rMap['roomTemp'] as num?)?.toDouble();
          final radTemp = (rMap['radiatorTemp'] as num?)?.toDouble();
          final hum = (rMap['humidity'] as num?)?.toDouble();
          final rssi = (rMap['wifiRssi'] as num?)?.round();
          final radHeat = rMap['radiatorHeating'] as bool?;
          final explicitOnline = rMap['online'] as bool?;
          final lastSeen = (rMap['lastSeenAt'] as String?) ?? '';
          final isOnline = explicitOnline ?? (rTemp != null || radTemp != null || rssi != null);
          roomsMap[nodeId] = RoomEspTelemetry(
            espNodeId: nodeId,
            online: isOnline,
            roomTempC: (rTemp != null && rTemp.isFinite && rTemp >= -20 && rTemp <= 60)
                ? double.parse(rTemp.toStringAsFixed(1))
                : null,
            humidityPercent: (hum != null && hum.isFinite && hum >= 0 && hum <= 100) ? hum : null,
            radiatorTempC: (radTemp != null && radTemp.isFinite && radTemp >= -10 && radTemp <= 95)
                ? double.parse(radTemp.toStringAsFixed(1))
                : null,
            radiatorHeating: radHeat ?? (radTemp != null ? radTemp >= 35.0 : null),
            wifiRssiDbm: (rssi != null && rssi < 0 && rssi >= -110) ? rssi : null,
            lastSeenLabel: lastSeen,
          );
        }
      }
    }

    final msSuffix = latencyMs != null ? ' (${latencyMs}ms)' : '';
    final String msgTr;
    final String msgEn;
    if (target != null && room != null) {
      msgTr = 'RTDB /$safeNode çekildi: Oda ${room.toStringAsFixed(1)}°C · Hedef ${target.toStringAsFixed(1)}°C$msSuffix';
      msgEn = 'Pulled from /$safeNode: Room ${room.toStringAsFixed(1)}°C · Target ${target.toStringAsFixed(1)}°C$msSuffix';
    } else if (target != null) {
      msgTr = 'RTDB /$safeNode çekildi: Hedef ${target.toStringAsFixed(1)}°C$msSuffix';
      msgEn = 'Pulled from /$safeNode: Target ${target.toStringAsFixed(1)}°C$msSuffix';
    } else if (room != null) {
      msgTr = 'RTDB /$safeNode çekildi: Oda ${room.toStringAsFixed(1)}°C$msSuffix';
      msgEn = 'Pulled from /$safeNode: Room ${room.toStringAsFixed(1)}°C$msSuffix';
    } else {
      msgTr = 'Firebase bağlı (/$safeNode düğümü henüz boş$msSuffix).';
      msgEn = 'Firebase connected (/$safeNode node empty$msSuffix).';
    }

    return FirebaseSyncResult(
      ok: true,
      statusCode: statusCode,
      latencyMs: latencyMs,
      remoteTargetTemp: target,
      remoteRoomTemp: room,
      remoteSensors: sensors,
      remoteRooms: roomsMap,
      messageTr: msgTr,
      messageEn: msgEn,
    );
  }

  /// Pushes thermostat command state to Firebase Realtime Database via HTTP PATCH.
  static Future<FirebaseSyncResult> pushState({
    required String baseUrl,
    String? apiKey,
    String nodePath = 'kombi',
    required String roomName,
    required String espDeviceId,
    required double targetTemp,
    required BoilerTelemetry boiler,
  }) async {
    if (!validateRtdbUrl(baseUrl)) {
      return const FirebaseSyncResult(
        ok: false,
        messageTr: 'Geçerli bir Firebase RTDB URL adresi (https://...) girin.',
        messageEn: 'Enter a valid Firebase RTDB URL (https://...).',
      );
    }

    final sw = Stopwatch()..start();
    try {
      final authToken = await _resolveRtdbAuthToken(apiKey);
      final uri = _buildEndpoint(baseUrl, authToken, nodePath: nodePath);
      if (uri == null) {
        return const FirebaseSyncResult(
          ok: false,
          messageTr: 'Geçerli bir Firebase RTDB URL adresi (https://...) girin.',
          messageEn: 'Enter a valid Firebase RTDB URL (https://...).',
        );
      }
      final resp = await http
          .patch(
            uri,
            headers: const {'Content-Type': 'application/json'},
            body: jsonEncode(
              buildPayload(
                roomName: roomName,
                espDeviceId: espDeviceId,
                targetTemp: targetTemp,
                boiler: boiler,
              ),
            ),
          )
          .timeout(const Duration(seconds: 7));
      sw.stop();
      final ms = sw.elapsedMilliseconds;

      if (resp.statusCode == 401 && isWebApiKey(apiKey)) {
        _anonymousIdTokens.remove(apiKey?.trim());
      }

      if (resp.statusCode >= 200 && resp.statusCode < 300) {
        final safeNode = sanitizeNodePath(nodePath);
        return FirebaseSyncResult(
          ok: true,
          statusCode: resp.statusCode,
          latencyMs: ms,
          messageTr: 'RTDB /$safeNode senkronize edildi (HTTP ${resp.statusCode} · ${ms}ms).',
          messageEn: 'RTDB /$safeNode synced (HTTP ${resp.statusCode} · ${ms}ms).',
        );
      }
      return FirebaseSyncResult(
        ok: false,
        statusCode: resp.statusCode,
        latencyMs: ms,
        messageTr: formatHttpErrorMessage(resp.statusCode, resp.body, tr: true),
        messageEn: formatHttpErrorMessage(resp.statusCode, resp.body, tr: false),
      );
    } catch (e) {
      sw.stop();
      return FirebaseSyncResult(
        ok: false,
        latencyMs: sw.elapsedMilliseconds,
        messageTr: 'Bağlantı hatası: $e',
        messageEn: 'Connection error: $e',
      );
    }
  }

  /// Pulls remote targetTemp, roomTemp, and ESP hardware telemetry from Firebase RTDB via HTTP GET.
  static Future<FirebaseSyncResult> pullState({
    required String baseUrl,
    String? apiKey,
    String nodePath = 'kombi',
  }) async {
    if (!validateRtdbUrl(baseUrl)) {
      return const FirebaseSyncResult(
        ok: false,
        messageTr: 'Geçerli bir Firebase RTDB URL adresi girin.',
        messageEn: 'Enter a valid Firebase RTDB URL.',
      );
    }

    final sw = Stopwatch()..start();
    try {
      final authToken = await _resolveRtdbAuthToken(apiKey);
      final uri = _buildEndpoint(baseUrl, authToken, nodePath: nodePath);
      if (uri == null) {
        return const FirebaseSyncResult(
          ok: false,
          messageTr: 'Geçerli bir Firebase RTDB URL adresi girin.',
          messageEn: 'Enter a valid Firebase RTDB URL.',
        );
      }
      final resp = await http.get(uri).timeout(const Duration(seconds: 7));
      sw.stop();
      final ms = sw.elapsedMilliseconds;
      final safeNode = sanitizeNodePath(nodePath);

      if (resp.statusCode == 401 && isWebApiKey(apiKey)) {
        _anonymousIdTokens.remove(apiKey?.trim());
      }

      if (resp.statusCode >= 200 && resp.statusCode < 300) {
        return parsePullResponseBody(
          resp.body,
          safeNode: safeNode,
          statusCode: resp.statusCode,
          latencyMs: ms,
        );
      }
      return FirebaseSyncResult(
        ok: false,
        statusCode: resp.statusCode,
        latencyMs: ms,
        messageTr: formatHttpErrorMessage(resp.statusCode, resp.body, tr: true),
        messageEn: formatHttpErrorMessage(resp.statusCode, resp.body, tr: false),
      );
    } catch (e) {
      sw.stop();
      return FirebaseSyncResult(
        ok: false,
        latencyMs: sw.elapsedMilliseconds,
        messageTr: 'Bağlantı hatası: $e',
        messageEn: 'Connection error: $e',
      );
    }
  }

  /// Sanitizes multi-line Firebase HTTP JSON errors (e.g. HTTP 401 Permission denied)
  /// into a clean single-line status string for banners & logs.
  static String formatHttpErrorMessage(
    int statusCode,
    String rawBody, {
    bool tr = true,
  }) {
    var detail = rawBody.replaceAll(RegExp(r'\s+'), ' ').trim();
    if (detail.startsWith('{')) {
      try {
        final parsed = jsonDecode(rawBody);
        if (parsed is Map && parsed['error'] is String) {
          detail = (parsed['error'] as String).trim();
        }
      } catch (_) {}
    }
    if (detail.isEmpty) {
      detail = tr
          ? 'Erişim reddedildi (Kuralları veya API anahtarını kontrol edin)'
          : 'Permission denied';
    }
    return 'Firebase HTTP $statusCode: $detail';
  }
}
