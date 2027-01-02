import 'package:flutter/material.dart';
import 'package:google_fonts/google_fonts.dart';

/// Ultra-Luxury Architectural & Monochromatic Design Tokens
/// Inspired by: Apple Vision Pro launch films, Foster + Partners, Porsche Design,
/// high-end architectural visualization, and tactile crystal materials.
/// Pure white background, platinum highlights, pearl white, soft graphite, zero tint.
class LandingTheme {
  LandingTheme._();

  // ── Unified Responsive Tokens & Grid ───────────────────────────────────────
  static const double tabletBreakpoint = 768.0;
  static const double compactDesktopBreakpoint = 1050.0; // desktopBreakpoint - 50px
  static const double desktopBreakpoint = 1100.0;
  static const double wideDesktopBreakpoint = 1600.0;
  static const double maxContentWidth = 1760.0;

  /// DPI-aware desktop detection:
  /// Evaluates true for screens >= 1100px OR compact desktop viewports (1050px - 1099px)
  /// such as 1366x768 Windows laptop displays running at 125% DPI scaling (~1093 logical px)
  /// while preserving proper tablet layout for true tablet devices (e.g. 2.0x Retina iPads).
  static bool isDesktop(BuildContext context) {
    final mediaQuery = MediaQuery.of(context);
    final double width = mediaQuery.size.width;
    if (width >= desktopBreakpoint) return true;

    if (width >= compactDesktopBreakpoint) {
      // Scaled Windows laptops report dpr in 1.15..1.50 range. Actual tablets (e.g. Retina iPads)
      // report dpr >= 2.0.
      if (mediaQuery.devicePixelRatio < 1.85) {
        return true;
      }
    }
    return false;
  }

  /// Determines whether the screen qualifies as a tablet (768px up to desktop).
  static bool isTablet(BuildContext context) {
    if (isDesktop(context)) return false;
    final double width = MediaQuery.of(context).size.width;
    return width >= tabletBreakpoint;
  }

  // ── Executive Editorial Alabaster, Obsidian Navy & Antique Gold Palette ────
  static const Color primaryBg = Color(0xFFFAF9F5); // Soft Warm Alabaster Canvas
  static const Color headerBg = Color(0xFFFAF9F5); // Soft Warm Alabaster Header
  static const Color headerBorder = Color(0xFFEAE6DC); // Subtle Header/Metrics Divider
  static const Color secondaryBg = Color(0xFFFFFFFF); // Pure White Surface
  static const Color tertiaryBg = Color(0xFFF5F3EC); // Warm Stone Tint
  static const Color ambientPearl = Color(0xFFFAF9F5); // Soft Warm Alabaster

  // ── Card & Surface Materials ───────────────────────────────────────────────
  static const Color surfaceGlass = Color(0xFFFFFFFF); // Pure White
  static const Color surfaceGlassDense = Color(0xFFFFFFFF); // Pure White
  static const Color surfaceGlassUltra = Color(0xFFFFFFFF); // Pure White
  static const Color surfaceGlassLight = Color(0xCCFAF9F5); // Warm Alabaster Tint

  // ── Deep Obsidian Navy & Brushed Antique Gold Accent Palette ───────────────
  static const Color obsidianNavy = Color(0xFF0F172A); // Deep Obsidian Navy
  static const Color antiqueGold = Color(0xFF9A7B3E); // Brushed Antique Gold
  static const Color primaryAccent = obsidianNavy; // Primary Ink / Buttons
  static const Color brandGreen = Color(0xFF005C5C); // Preserved for non-hero legacy sections
  static const Color brandTeal = antiqueGold; // Editorial Accent Alias
  static const Color secondaryAccent = Color(0xFF334155); // Nav / Pill Text Slate
  static const Color platinumHighlight = Color(0xFFE5E0D5); // Soft Stone
  static const Color pearlWhite = Color(0xFFFFFFFF); // Pure White
  static const Color softGraphite = Color(0xFF475569); // Muted Slate Charcoal
  static const Color accentSubtle = Color(0xFFF5F3EC); // Soft Warm Stone Backing

  // ── Soft Stone Borders & Dividers ──────────────────────────────────────────
  static const Color hairlineBorder = Color(0xFFE5E0D5); // Soft Stone
  static const Color pillBorder = Color(0xFFE2DDD2); // Credential Pill / WA Border
  static const Color glassBorderTop = Color(0xFFE5E0D5);
  static const Color glassBorderBottom = Color(0xFFEAE6DC);
  static const Color borderHover = Color(0xFF9A7B3E);
  static const Color borderActive = obsidianNavy;

  // ── High-Contrast Executive Editorial Typography Colors ────────────────────
  static const Color textPrimary = obsidianNavy; // Deep Obsidian Navy
  static const Color textSecondary = Color(0xFF475569); // Muted Slate Charcoal
  static const Color textMuted = Color(0xFF64748B); // Eyebrow / Subtle Meta
  static const Color textTertiary = Color(0xFFCBD5E1);

  // ── Platinum & Specular Editorial Gradients ────────────────────────────────
  static const LinearGradient platinumButtonGradient = LinearGradient(
    begin: Alignment.topLeft,
    end: Alignment.bottomRight,
    colors: [
      Color(0xFF1E293B), // Deep Slate
      Color(0xFF0F172A), // Pure Obsidian Graphite
    ],
  );

  static const LinearGradient glassSpecularGradient = LinearGradient(
    begin: Alignment.topLeft,
    end: Alignment.bottomRight,
    colors: [
      Color(0xFFFFFFFF), // White Specular
      Color(0xFFF8FAFC), // Pearl
      Color(0xFFEEF2F7), // Soft Platinum
    ],
  );

  static const LinearGradient textPlatinumGradient = LinearGradient(
    begin: Alignment.topLeft,
    end: Alignment.bottomRight,
    colors: [
      Color(0xFF0F172A), // Deep Slate
      Color(0xFF475569), // Soft Graphite
      Color(0xFF1E293B), // Obsidian
    ],
  );

  // ── Multi-Layer Physical Crystal Shadows ──────────────────────────────────
  static const List<BoxShadow> glassShadow = [
    BoxShadow(
      color: Color(0x0A0F172A), // 4% ambient dark slate
      blurRadius: 36,
      spreadRadius: 0,
      offset: Offset(0, 16),
    ),
    BoxShadow(
      color: Color(0x05000000), // 2% contact shadow
      blurRadius: 8,
      spreadRadius: 0,
      offset: Offset(0, 2),
    ),
  ];

  static const List<BoxShadow> hoverShadow = [
    BoxShadow(
      color: Color(0x120F172A), // 7% lifted shadow
      blurRadius: 44,
      spreadRadius: -2,
      offset: Offset(0, 24),
    ),
    BoxShadow(
      color: Color(0x0A94A3B8), // 4% subtle platinum caustics
      blurRadius: 28,
      spreadRadius: 0,
      offset: Offset(0, 8),
    ),
  ];

  static const List<BoxShadow> subtleShadow = [
    BoxShadow(
      color: Color(0x080F172A),
      blurRadius: 16,
      offset: Offset(0, 4),
    ),
  ];

  static const List<BoxShadow> buttonShadow = [
    BoxShadow(
      color: Color(0x1F0F172A),
      blurRadius: 20,
      offset: Offset(0, 8),
    ),
  ];

  // ── Editorial Typography Scale (Plus Jakarta Sans / Inter) ─────────────────
  static TextStyle heroHeading(double screenWidth) {
    final double size = screenWidth >= 1280
        ? 78
        : screenWidth >= 1024
            ? 64
            : screenWidth >= 768
                ? 48
                : 36;
    return GoogleFonts.plusJakartaSans(
      fontSize: size,
      fontWeight: FontWeight.w800,
      color: textPrimary,
      letterSpacing: -2.8,
      height: 1.12,
    );
  }

  static TextStyle heroKeyword(double screenWidth) {
    final double size = screenWidth >= 1280
        ? 78
        : screenWidth >= 1024
            ? 64
            : screenWidth >= 768
                ? 48
                : 36;
    return GoogleFonts.plusJakartaSans(
      fontSize: size,
      fontWeight: FontWeight.w800,
      color: textPrimary,
      letterSpacing: -2.8,
      height: 1.05,
    );
  }

  static TextStyle sectionTitleResponsive(double screenWidth) {
    final double size = screenWidth >= 1024 ? 44 : (screenWidth >= 768 ? 36 : 28);
    return GoogleFonts.plusJakartaSans(
      fontSize: size,
      fontWeight: FontWeight.w800,
      color: textPrimary,
      letterSpacing: -1.6,
      height: 1.15,
    );
  }

  static TextStyle cardTitle = GoogleFonts.plusJakartaSans(
    fontSize: 20,
    fontWeight: FontWeight.w700,
    color: textPrimary,
    letterSpacing: -0.6,
    height: 1.3,
  );

  static TextStyle eyebrow = GoogleFonts.plusJakartaSans(
    fontSize: 12,
    fontWeight: FontWeight.w700,
    color: primaryAccent,
    letterSpacing: 1.8,
    height: 1.2,
  );

  static TextStyle bodyLargeResponsive(double screenWidth) {
    final double size = screenWidth >= 768 ? 19 : 16;
    return GoogleFonts.inter(
      fontSize: size,
      fontWeight: FontWeight.w400,
      color: textSecondary,
      letterSpacing: -0.3,
      height: 1.6,
    );
  }

  static TextStyle bodyMediumResponsive(double screenWidth) {
    final double size = screenWidth >= 768 ? 16 : 14.5;
    return GoogleFonts.inter(
      fontSize: size,
      fontWeight: FontWeight.w400,
      color: textSecondary,
      letterSpacing: -0.2,
      height: 1.6,
    );
  }
}
