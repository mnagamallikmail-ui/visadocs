import 'package:flutter_test/flutter_test.dart';
import 'package:provaluer_frontend/services/api_service.dart';

void main() {
  test('Web origins use same-origin routing and never fall back to visadocs.online', () {
    expect(
      ApiService.resolveBaseUrl(isWeb: true, origin: 'http://localhost:18091'),
      'http://localhost:18091',
    );
    expect(
      ApiService.resolveBaseUrl(isWeb: true, origin: 'http://127.0.0.1:18091'),
      'http://127.0.0.1:18091',
    );
    expect(
      ApiService.resolveBaseUrl(isWeb: true, origin: 'http://pilot4c.localtest.me:18091'),
      'http://pilot4c.localtest.me:18091',
    );
    expect(
      ApiService.resolveBaseUrl(isWeb: true, origin: 'https://provaluer.in'),
      'https://provaluer.in',
    );
  });

  test('Explicit API_BASE_URL override always wins on web and non-web', () {
    expect(
      ApiService.resolveBaseUrl(
        isWeb: true,
        origin: 'http://localhost:18091',
        overrideBaseUrl: 'http://127.0.0.1:18082',
      ),
      'http://127.0.0.1:18082',
    );
    expect(
      ApiService.resolveBaseUrl(
        isWeb: false,
        origin: '',
        overrideBaseUrl: 'http://127.0.0.1:18082',
      ),
      'http://127.0.0.1:18082',
    );
  });

  test('Non-web without override preserves existing production default', () {
    expect(
      ApiService.resolveBaseUrl(isWeb: false, origin: ''),
      'https://visadocs.online',
    );
  });
}

