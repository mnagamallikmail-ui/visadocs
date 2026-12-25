import 'package:flutter/foundation.dart';
import 'package:dio/dio.dart';
import 'token_storage.dart';
import 'global_error_service.dart';

class ApiService {
  static const String _envBaseUrl = String.fromEnvironment('API_BASE_URL', defaultValue: '');

  /// Resolves the API base URL without ever falling back to production on web origins.
  /// - Explicit `--dart-define=API_BASE_URL=...` always wins.
  /// - On web, always uses same-origin (`Uri.base.origin`), including `localhost`/`127.0.0.1`/pilot/prod.
  /// - On non-web without an override, preserves the existing production endpoint.
  static String resolveBaseUrl({
    required bool isWeb,
    required String origin,
    String overrideBaseUrl = '',
  }) {
    final trimmedOverride = overrideBaseUrl.trim();
    if (trimmedOverride.isNotEmpty) {
      return trimmedOverride;
    }
    if (isWeb && origin.trim().isNotEmpty) {
      return origin.trim();
    }
    return 'https://visadocs.online';
  }

  static String _determineBaseUrl() {
    String origin = '';
    if (kIsWeb) {
      try {
        origin = Uri.base.origin;
      } catch (_) {}
    }
    return resolveBaseUrl(
      isWeb: kIsWeb,
      origin: origin,
      overrideBaseUrl: _envBaseUrl,
    );
  }

  // 0.3 Dio Timeouts: Connect = 30s, Receive = 120s, Send = 30s
  final Dio dio = Dio(
    BaseOptions(
      baseUrl: _determineBaseUrl(),
      connectTimeout: const Duration(seconds: 30),
      receiveTimeout: const Duration(seconds: 120),
      sendTimeout: const Duration(seconds: 30),
      headers: {
        'Content-Type': 'application/json',
        'Accept': 'application/json',
      },
    ),
  );

  static final ApiService _instance = ApiService._internal();

  factory ApiService() => _instance;

  String? _inMemoryToken;
  String? get token => _inMemoryToken ?? TokenStorage.getToken();
  set token(String? val) {
    _inMemoryToken = val;
    if (val != null) {
      isSessionExpired = false;
      TokenStorage.saveToken(val);
    } else {
      TokenStorage.clearToken();
    }
  }

  Function(String)? onTcRequired;
  Function()? onSessionExpired;
  DateTime? _last401TriggeredAt;
  bool isSessionExpired = false;

  ApiService._internal() {
    dio.interceptors.add(
      InterceptorsWrapper(
        onRequest: (options, handler) {
          final currentToken = token;
          if (currentToken != null) {
            options.headers['Authorization'] = 'Bearer $currentToken';
          }
          return handler.next(options);
        },
        onError: (DioException e, handler) {
          // Centralized error tracking (exclude telemetry requests to prevent cascading recursion)
          if (!e.requestOptions.path.contains('/telemetry')) {
            GlobalErrorService.recordDioError(e);
          }

          if (e.response?.statusCode == 401) {
            isSessionExpired = true;
            final now = DateTime.now();
            if (_last401TriggeredAt == null ||
                now.difference(_last401TriggeredAt!).inSeconds > 4) {
              _last401TriggeredAt = now;
              if (onSessionExpired != null) {
                onSessionExpired!();
              }
            }
          } else if (e.response?.statusCode == 451) {
            if (onTcRequired != null) {
              final Map<String, dynamic> body =
                  e.response?.data is Map<String, dynamic>
                      ? e.response!.data as Map<String, dynamic>
                      : {'activeVersion': 'v1.0'};

              final String activeVer =
                  body['activeVersion']?.toString() ?? 'v1.0';

              onTcRequired!(activeVer);
            }
          }

          return handler.next(e);
        },
      ),
    );
  }

  /// User-friendly error message resolution for API exceptions
  static String getErrorMessage(dynamic error) {
    if (error is DioException) {
      switch (error.type) {
        case DioExceptionType.connectionTimeout:
        case DioExceptionType.sendTimeout:
          return 'Connection timed out. Please check your internet or server status.';
        case DioExceptionType.receiveTimeout:
          return 'The server took too long to respond. The document may still be processing in the background.';
        case DioExceptionType.badResponse:
          final data = error.response?.data;
          if (data is String && data.isNotEmpty) return data;
          if (data is Map && data.containsKey('message')) return data['message'].toString();
          return 'Server returned error (${error.response?.statusCode ?? 'unknown'}).';
        case DioExceptionType.connectionError:
          return 'Unable to reach the server. Please verify your connection.';
        case DioExceptionType.cancel:
          return 'Request was cancelled.';
        default:
          return 'Network error: ${error.message ?? 'An unexpected network error occurred.'}';
      }
    }
    return error?.toString() ?? 'An unexpected error occurred.';
  }
}