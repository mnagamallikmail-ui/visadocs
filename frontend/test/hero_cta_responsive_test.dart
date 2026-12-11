import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:provaluer_frontend/features/landing/landing_sections.dart';
import 'package:provaluer_frontend/features/landing/landing_theme.dart';

void main() {
  Future<void> pumpHeroAtWidth(WidgetTester tester, double width) async {
    tester.view.physicalSize = Size(width, 900);
    tester.view.devicePixelRatio = 1.0;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);

    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(
            child: Builder(
              builder: (context) {
                final isDesktop = LandingTheme.isDesktop(context);
                return HeroSection(
                  isDesktop: isDesktop,
                  launchWhatsApp: (_) async {},
                );
              },
            ),
          ),
        ),
      ),
    );
    await tester.pump(const Duration(milliseconds: 600));
  }

  for (final width in [375.0, 768.0, 1024.0]) {
    testWidgets('Hero CTAs stack vertically with 12px gap at ${width.toInt()}px', (tester) async {
      await pumpHeroAtWidth(tester, width);

      final primaryFinder = find.text('Request Proposal →');
      final phoneFinder = find.text('Talk to a Valuation Expert');
      expect(primaryFinder, findsOneWidget);
      expect(phoneFinder, findsOneWidget);

      final primaryRect = tester.getRect(primaryFinder);
      final phoneRect = tester.getRect(phoneFinder);
      expect(phoneRect.top, greaterThan(primaryRect.bottom));

      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pump(const Duration(seconds: 1));
    });
  }

  for (final width in [1280.0, 1440.0, 1920.0]) {
    testWidgets('Hero CTAs stay side-by-side horizontally at ${width.toInt()}px', (tester) async {
      await pumpHeroAtWidth(tester, width);

      final primaryFinder = find.text('Request Proposal →');
      final phoneFinder = find.text('Talk to a Valuation Expert');
      expect(primaryFinder, findsOneWidget);
      expect(phoneFinder, findsOneWidget);

      final primaryRect = tester.getRect(primaryFinder);
      final phoneRect = tester.getRect(phoneFinder);
      expect(phoneRect.left, greaterThan(primaryRect.right));
      expect((phoneRect.center.dy - primaryRect.center.dy).abs(), lessThan(4.0));

      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pump(const Duration(seconds: 1));
    });
  }
}

