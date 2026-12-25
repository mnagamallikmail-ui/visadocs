import 'dart:convert';
import 'dart:typed_data';
import 'package:dio/dio.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:provaluer_frontend/features/document_workspace/services/document_workspace_api_service.dart';
import 'package:provaluer_frontend/features/document_workspace/services/workspace_lease_client.dart';
import 'package:provaluer_frontend/services/api_service.dart';

class _CapturingAdapter implements HttpClientAdapter {
  RequestOptions? lastRequest;
  int statusCode = 200;
  Map<String, dynamic> responseJson = {'status': 'ACTIVE', 'serverTime': 1700000000000};

  @override
  void close({bool force = false}) {}

  @override
  Future<ResponseBody> fetch(
    RequestOptions options,
    Stream<Uint8List>? requestStream,
    Future<void>? cancelFuture,
  ) async {
    lastRequest = options;
    return ResponseBody.fromString(
      jsonEncode(responseJson),
      statusCode,
      headers: {
        Headers.contentTypeHeader: [Headers.jsonContentType],
      },
    );
  }
}

void main() {
  late _CapturingAdapter adapter;
  late DocumentWorkspaceApiService service;

  setUp(() {
    adapter = _CapturingAdapter();
    final api = ApiService();
    api.dio.httpClientAdapter = adapter;
    service = DocumentWorkspaceApiService();
  });

  test('checkWorkspaceTelemetry sends sessionId and tabSessionId body and headers', () async {
    final result = await service.checkWorkspaceTelemetry(
      42,
      sessionId: 'sess-real-uuid-123',
      tabSessionId: 'tab-real-uuid-456',
    );

    expect(result, isNotNull);
    expect(result!['status'], 'ACTIVE');
    expect(adapter.lastRequest, isNotNull);
    expect(adapter.lastRequest!.path, '/api/v1/orders/42/heartbeat');
    expect(adapter.lastRequest!.headers['X-Session-ID'], 'sess-real-uuid-123');
    expect(adapter.lastRequest!.headers['X-Tab-Session-ID'], 'tab-real-uuid-456');
    expect(adapter.lastRequest!.data, {
      'sessionId': 'sess-real-uuid-123',
      'tabSessionId': 'tab-real-uuid-456',
    });
  });

  test('checkWorkspaceTelemetry returns null on genuine 423 LEASE_LOST takeover', () async {
    adapter.statusCode = 423;
    adapter.responseJson = {
      'status': 'LEASE_LOST',
      'reason': 'ADMIN_TAKEOVER',
      'newEditor': 'Other Admin',
    };

    final result = await service.checkWorkspaceTelemetry(
      42,
      sessionId: 'stale-sess',
      tabSessionId: 'tab-1',
    );

    expect(result, isNull);
    expect(adapter.lastRequest!.headers['X-Session-ID'], 'stale-sess');
  });

  test('checkWorkspaceTelemetry returns null on expired 410 lease', () async {
    adapter.statusCode = 410;
    adapter.responseJson = {'status': 'LEASE_EXPIRED'};

    final result = await service.checkWorkspaceTelemetry(
      42,
      sessionId: 'expired-sess',
    );

    expect(result, isNull);
    expect(adapter.lastRequest!.headers['X-Session-ID'], 'expired-sess');
    expect(adapter.lastRequest!.headers.containsKey('X-Tab-Session-ID'), isFalse);
  });

  test('WorkspaceLeaseClient.renewHeartbeat accepts 200 ACTIVE and rejects 423/410', () async {
    final client = WorkspaceLeaseClient();

    adapter.statusCode = 200;
    adapter.responseJson = {'status': 'ACTIVE', 'serverTime': 1700000000000};
    expect(
      await client.renewHeartbeat(orderId: 42, sessionId: 's1', tabSessionId: 't1'),
      isTrue,
    );

    adapter.statusCode = 200;
    adapter.responseJson = {'status': 'ALIVE'};
    expect(
      await client.renewHeartbeat(orderId: 42, sessionId: 's1', tabSessionId: 't1'),
      isTrue,
    );

    adapter.statusCode = 423;
    adapter.responseJson = {'status': 'LEASE_LOST', 'reason': 'ADMIN_TAKEOVER'};
    expect(
      await client.renewHeartbeat(orderId: 42, sessionId: 's1', tabSessionId: 't1'),
      isFalse,
    );

    adapter.statusCode = 410;
    adapter.responseJson = {'status': 'LEASE_EXPIRED'};
    expect(
      await client.renewHeartbeat(orderId: 42, sessionId: 's1', tabSessionId: 't1'),
      isFalse,
    );
  });
}

