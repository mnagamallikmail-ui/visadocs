import 'package:flutter/material.dart';
import 'package:font_awesome_flutter/font_awesome_flutter.dart';
import 'package:url_launcher/url_launcher.dart';
import '../features/landing/landing_theme.dart';
import '../features/landing/landing_sections.dart';
import '../services/analytics_service.dart';

/// LandingPage — Apple Vision Pro Luxury Modern Redesign
/// Pure white background, liquid crystal glassmorphism, 50/50 hero layout,
/// massive whitespace, and minimal editorial sections.
class LandingPage extends StatefulWidget {
  const LandingPage({super.key});

  @override
  State<LandingPage> createState() => _LandingPageState();
}

class _LandingPageState extends State<LandingPage> {
  final _scrollController = ScrollController();
  final _scaffoldKey = GlobalKey<ScaffoldState>();
  final ValueNotifier<bool> _isScrolledNotifier = ValueNotifier<bool>(false);

  static const String _waUrl = "https://wa.me/918500880333";

  @override
  void initState() {
    super.initState();
    _scrollController.addListener(_onScroll);
  }

  void _onScroll() {
    final scrolled = _scrollController.offset > 40;
    if (scrolled != _isScrolledNotifier.value) {
      _isScrolledNotifier.value = scrolled;
    }
  }

  Future<void> _launchWhatsApp(String message) async {
    final target = "$_waUrl?text=${Uri.encodeComponent(message)}";
    AnalyticsService.logWhatsAppClicked(
      whatsappTarget: target,
      serviceType: 'LANDING_PAGE',
      pageUrl: Uri.base.toString(),
    );
    final url = Uri.parse(target);
    if (await canLaunchUrl(url)) {
      await launchUrl(url, mode: LaunchMode.externalApplication);
    }
  }

  @override
  void dispose() {
    _scrollController.dispose();
    _isScrolledNotifier.dispose();
    super.dispose();
  }

  final _servicesKey = GlobalKey();
  final _whyProValuerKey = GlobalKey();
  final _processKey = GlobalKey();
  final _credentialsKey = GlobalKey();

  void _scrollToSection(String sectionId) {
    GlobalKey? targetKey;
    switch (sectionId) {
      case 'services':
        targetKey = _servicesKey;
        break;
      case 'why-pro-valuer':
        targetKey = _whyProValuerKey;
        break;
      case 'process':
        targetKey = _processKey;
        break;
      case 'credentials':
        targetKey = _credentialsKey;
        break;
    }
    if (targetKey != null && targetKey.currentContext != null) {
      Scrollable.ensureVisible(
        targetKey.currentContext!,
        duration: const Duration(milliseconds: 650),
        curve: Curves.easeInOutCubic,
        alignment: 0.06,
      );
    }
  }

  @override
  Widget build(BuildContext context) {
    final isDesktop = LandingTheme.isDesktop(context);
    final isTablet = LandingTheme.isTablet(context);

    return Scaffold(
      key: _scaffoldKey,
      backgroundColor: LandingTheme.primaryBg,
      endDrawer: isDesktop
          ? null
          : MobileMenuDrawer(
              launchWhatsApp: _launchWhatsApp,
              onNavigate: _scrollToSection,
            ),
      body: Stack(
        children: [
          // ── Scrollable content ─────────────────────────────────────────
          SingleChildScrollView(
            controller: _scrollController,
            child: Column(
              children: [
                const SizedBox(height: 16), // Minimized clearance for floating header (elevating Hero higher above fold)
                // 1. Hero Section (Balanced Layout with Fluid Viewport Sizing)
                HeroSection(
                  isDesktop: isDesktop,
                  launchWhatsApp: _launchWhatsApp,
                ),
                // 2. Authority Metrics — Verified Track Record (₹ Valued, Assignments, Years, Cities)
                //    Immediately below hero to anchor social proof before service listings.
                //    DEPLOYMENT NOTE: Confirm all metric values before going live.
                AuthorityMetricsSection(
                  isDesktop: isDesktop,
                  isTablet: isTablet,
                ),
                // 3. Services Section (6 Luxury Glass Cards)
                ServicesSection(
                  key: _servicesKey,
                  isDesktop: isDesktop,
                  isTablet: isTablet,
                  launchWhatsApp: _launchWhatsApp,
                ),
                // 4. Why Pro Valuer (4 Spatial Glass Pillars)
                WhyProValuerSection(
                  key: _whyProValuerKey,
                  isDesktop: isDesktop,
                ),
                // 5. Process (4-Stage Crystal Flow)
                ProcessSection(
                  key: _processKey,
                  isDesktop: isDesktop,
                ),
                // 6. Credentials (Licensure & Bank Recognition)
                CredentialsSection(
                  key: _credentialsKey,
                  isDesktop: isDesktop,
                ),
                // 7. Final Consultation Section (Luxury Glass CTA)
                CtaBanner(launchWhatsApp: _launchWhatsApp),
                // 8. Luxury Minimal Footer
                LandingFooter(isDesktop: isDesktop),
              ],
            ),
          ),
          // ── Fixed Floating Glass Navbar ───────────────────────────────────
          Positioned(
            top: 0,
            left: 0,
            right: 0,
            child: ValueListenableBuilder<bool>(
              valueListenable: _isScrolledNotifier,
              builder: (context, isScrolled, _) {
                return LandingHeader(
                  isDesktop: isDesktop,
                  isScrolled: isScrolled,
                  launchWhatsApp: _launchWhatsApp,
                  onMenuTap: () => _scaffoldKey.currentState?.openEndDrawer(),
                  onNavigate: _scrollToSection,
                );
              },
            ),
          ),
          // ── Persistent Minimalist Floating WhatsApp Button ─────────────────
          Positioned(
            bottom: isDesktop ? 32 : 24,
            right: isDesktop ? 32 : 20,
            child: _MinimalWhatsAppButton(isDesktop: isDesktop),
          ),
        ],
      ),
    );
  }
}

class _MinimalWhatsAppButton extends StatefulWidget {
  final bool isDesktop;

  const _MinimalWhatsAppButton({required this.isDesktop});

  @override
  State<_MinimalWhatsAppButton> createState() => _MinimalWhatsAppButtonState();
}

class _MinimalWhatsAppButtonState extends State<_MinimalWhatsAppButton> {
  bool _isHovered = false;

  @override
  Widget build(BuildContext context) {
    return MouseRegion(
      cursor: SystemMouseCursors.click,
      onEnter: (_) => setState(() => _isHovered = true),
      onExit: (_) => setState(() => _isHovered = false),
      child: GestureDetector(
        onTap: () async {
          AnalyticsService.logWhatsAppClicked(
            whatsappTarget: 'https://wa.me/918500880333',
            serviceType: 'STICKY_FAB',
            pageUrl: Uri.base.toString(),
          );
          final uri = Uri.parse('https://wa.me/918500880333');
          if (await canLaunchUrl(uri)) {
            await launchUrl(uri, mode: LaunchMode.externalApplication);
          }
        },
        child: AnimatedContainer(
          duration: const Duration(milliseconds: 180),
          width: widget.isDesktop ? 56 : 50,
          height: widget.isDesktop ? 56 : 50,
          transform: _isHovered ? Matrix4.translationValues(0, -2, 0) : Matrix4.identity(),
          decoration: BoxDecoration(
            color: const Color(0xFFFFFFFF),
            shape: BoxShape.circle,
            border: Border.all(
              color: _isHovered ? const Color(0xFF15803D) : LandingTheme.pillBorder,
              width: 1.0,
            ),
            boxShadow: const [
              BoxShadow(
                color: Color(0x140F172A),
                blurRadius: 16,
                offset: Offset(0, 6),
              ),
            ],
          ),
          child: Center(
            child: FaIcon(
              FontAwesomeIcons.whatsapp,
              color: _isHovered ? const Color(0xFF15803D) : const Color(0xFF334155),
              size: widget.isDesktop ? 26 : 23,
            ),
          ),
        ),
      ),
    );
  }
}
