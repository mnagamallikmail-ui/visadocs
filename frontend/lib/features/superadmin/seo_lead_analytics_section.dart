import 'package:dio/dio.dart';
import 'package:fl_chart/fl_chart.dart';
import 'package:flutter/material.dart';
import 'package:intl/intl.dart';
import '../../services/api_service.dart';
import '../../theme/app_colors.dart';
import '../../theme/app_components.dart';
import '../../theme/app_typography.dart';

/// Super Admin-only SEO, AI Search & Lead Analytics dashboard.
/// Displays only live backend data or explicit UNAVAILABLE / NOT_AUTHORIZED / ERROR states.
class SeoLeadAnalyticsSection extends StatefulWidget {
  const SeoLeadAnalyticsSection({super.key});

  @override
  State<SeoLeadAnalyticsSection> createState() => _SeoLeadAnalyticsSectionState();
}

class _SeoLeadAnalyticsSectionState extends State<SeoLeadAnalyticsSection>
    with SingleTickerProviderStateMixin {
  final ApiService _api = ApiService();
  late final TabController _tabController;

  String _domain = 'PRO_VALUER';
  int _presetDays = 28;
  DateTime _startDate = DateTime.now().subtract(const Duration(days: 28));
  DateTime _endDate = DateTime.now().subtract(const Duration(days: 1));

  bool _loading = true;
  bool _refreshing = false;
  String? _error;

  Map<String, dynamic>? _overview;
  Map<String, dynamic>? _gsc;
  Map<String, dynamic>? _bing;
  Map<String, dynamic>? _ga4;
  Map<String, dynamic>? _leads;
  Map<String, dynamic>? _health;

  final DateFormat _iso = DateFormat('yyyy-MM-dd');

  @override
  void initState() {
    super.initState();
    _tabController = TabController(length: 6, vsync: this);
    _loadAll();
  }

  @override
  void dispose() {
    _tabController.dispose();
    super.dispose();
  }

  void _applyPreset(int days) {
    final today = DateTime.now();
    final end = DateTime(today.year, today.month, today.day).subtract(const Duration(days: 1));
    final start = end.subtract(Duration(days: days - 1));
    setState(() {
      _presetDays = days;
      _startDate = start;
      _endDate = end;
    });
    _loadAll();
  }

  Future<void> _pickCustomRange() async {
    final today = DateTime.now();
    final picked = await showDateRangePicker(
      context: context,
      firstDate: today.subtract(const Duration(days: 365)),
      lastDate: today,
      initialDateRange: DateTimeRange(start: _startDate, end: _endDate),
    );
    if (picked == null) return;
    setState(() {
      _presetDays = 0;
      _startDate = picked.start;
      _endDate = picked.end;
    });
    _loadAll();
  }

  Map<String, dynamic> _queryParams({int limit = 25}) => {
        'domain': _domain,
        'startDate': _iso.format(_startDate),
        'endDate': _iso.format(_endDate),
        'limit': limit,
      };

  Future<Map<String, dynamic>?> _safeGet(String path, {Map<String, dynamic>? params}) async {
    final res = await _api.dio.get(path, queryParameters: params);
    if (res.data is Map) {
      return Map<String, dynamic>.from(res.data as Map);
    }
    return null;
  }

  Future<void> _loadAll() async {
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final qp = _queryParams();
      final results = await Future.wait([
        _safeGet('/api/v1/superadmin/seo-analytics/overview', params: {
          'domain': _domain,
          'startDate': _iso.format(_startDate),
          'endDate': _iso.format(_endDate),
        }),
        _safeGet('/api/v1/superadmin/seo-analytics/gsc', params: qp),
        _safeGet('/api/v1/superadmin/seo-analytics/bing', params: qp),
        _safeGet('/api/v1/superadmin/seo-analytics/ga4', params: qp),
        _safeGet('/api/v1/superadmin/seo-analytics/leads', params: {
          'domain': _domain,
          'startDate': _iso.format(_startDate),
          'endDate': _iso.format(_endDate),
        }),
        _safeGet('/api/v1/superadmin/seo-analytics/health'),
      ]);
      if (!mounted) return;
      setState(() {
        _overview = results[0];
        _gsc = results[1];
        _bing = results[2];
        _ga4 = results[3];
        _leads = results[4];
        _health = results[5];
        _loading = false;
      });
    } on DioException catch (e) {
      if (!mounted) return;
      final code = e.response?.statusCode;
      setState(() {
        _loading = false;
        _error = code == 403
            ? 'Access denied: SEO & Lead Analytics is restricted to SUPER_ADMIN.'
            : 'Failed to load analytics (${code ?? 'network error'}).';
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loading = false;
        _error = 'Failed to load analytics: $e';
      });
    }
  }

  Future<void> _triggerRefresh() async {
    setState(() => _refreshing = true);
    try {
      await _api.dio.post('/api/v1/superadmin/seo-analytics/refresh');
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('Analytics cache refreshed.')),
        );
      }
      await _loadAll();
    } on DioException catch (e) {
      if (mounted) {
        final msg = e.response?.statusCode == 429
            ? 'Refresh is rate-limited (once every 5 minutes).'
            : 'Refresh failed (${e.response?.statusCode ?? 'network'}).';
        ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(msg)));
      }
    } finally {
      if (mounted) setState(() => _refreshing = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    return Column(
      children: [
        _buildTopBar(),
        Container(
          color: AppColors.surface,
          child: TabBar(
            controller: _tabController,
            isScrollable: true,
            labelColor: AppColors.brandBlue,
            unselectedLabelColor: AppColors.slate,
            indicatorColor: AppColors.brandBlue,
            tabs: const [
              Tab(text: 'Overview'),
              Tab(text: 'Google Search'),
              Tab(text: 'Bing Webmaster'),
              Tab(text: 'GA4 Traffic'),
              Tab(text: 'Leads & Orders'),
              Tab(text: 'Source Health'),
            ],
          ),
        ),
        if (_loading)
          const Expanded(child: Center(child: CircularProgressIndicator()))
        else if (_error != null)
          Expanded(child: _buildErrorState(_error!))
        else
          Expanded(
            child: TabBarView(
              controller: _tabController,
              children: [
                _buildOverviewTab(),
                _buildGscTab(),
                _buildBingTab(),
                _buildGa4Tab(),
                _buildLeadsTab(),
                _buildHealthTab(),
              ],
            ),
          ),
      ],
    );
  }

  Widget _buildTopBar() {
    final lastSynced = _overview?['lastSyncedAt']?.toString();
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 24, vertical: 16),
      decoration: const BoxDecoration(
        color: AppColors.surface,
        border: Border(bottom: BorderSide(color: AppColors.hairline)),
      ),
      child: Wrap(
        spacing: 12,
        runSpacing: 12,
        crossAxisAlignment: WrapCrossAlignment.center,
        alignment: WrapAlignment.spaceBetween,
        children: [
          Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text('SEO & Lead Analytics', style: AppTypography.heading3().copyWith(color: AppColors.ink)),
              Text(
                lastSynced != null ? 'Last synced: $lastSynced (IST reporting)' : 'SUPER_ADMIN read-only telemetry',
                style: AppTypography.caption(color: AppColors.slate),
              ),
            ],
          ),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              DropdownButton<String>(
                value: _domain,
                onChanged: (v) {
                  if (v == null) return;
                  setState(() => _domain = v);
                  _loadAll();
                },
                items: const [
                  DropdownMenuItem(value: 'PRO_VALUER', child: Text('Pro Valuer (provaluer.in)')),
                  DropdownMenuItem(value: 'VISADOCS', child: Text('Visadocs Legacy (visadocs.online)')),
                ],
              ),
              _presetChip('7d', 7),
              _presetChip('28d', 28),
              _presetChip('90d', 90),
              OutlinedButton.icon(
                onPressed: _pickCustomRange,
                icon: const Icon(Icons.date_range, size: 16),
                label: Text('${_iso.format(_startDate)} – ${_iso.format(_endDate)}'),
              ),
              ElevatedButton.icon(
                onPressed: _refreshing ? null : _triggerRefresh,
                icon: _refreshing
                    ? const SizedBox(width: 14, height: 14, child: CircularProgressIndicator(strokeWidth: 2))
                    : const Icon(Icons.refresh, size: 16),
                label: const Text('Refresh'),
                style: AppComponents.secondaryButtonStyle(),
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _presetChip(String label, int days) {
    final selected = _presetDays == days;
    return ChoiceChip(
      label: Text(label),
      selected: selected,
      onSelected: (_) => _applyPreset(days),
    );
  }

  Widget _buildOverviewTab() {
    final data = _asMap(_overview?['data']);
    final statuses = _asMap(_overview?['sourceStatus']);
    final warnings = _asStringList(_overview?['warnings']);
    final ga4 = _asMap(data['ga4Summary']);
    final gsc = _asMap(data['gscSummary']);
    final bing = _asMap(data['bingSummary']);
    final crm = _asMap(data['crmTotals']);

    return SingleChildScrollView(
      padding: const EdgeInsets.all(24),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          _statusChipRow(statuses),
          const SizedBox(height: 16),
          _kpiGrid([
            _kpiCard('GA4 Sessions', _metricOrNA(ga4, 'sessions', statuses['ga4'])),
            _kpiCard('Active Users', _metricOrNA(ga4, 'activeUsers', statuses['ga4'])),
            _kpiCard('Engagement Rate', _pctOrNA(ga4, 'engagementRate', statuses['ga4'])),
            _kpiCard('GSC Clicks', _metricOrNA(gsc, 'clicks', statuses['gsc'])),
            _kpiCard('GSC Impressions', _metricOrNA(gsc, 'impressions', statuses['gsc'])),
            _kpiCard('Bing Clicks', _metricOrNA(bing, 'clicks', statuses['bing'])),
            _kpiCard('GenAI Clicks (GSC)', statuses['gsc'] == 'OK' || statuses['gsc'] == 'PARTIAL' ? '${data['generativeAiClicks'] ?? 0}' : 'Unavailable'),
            _kpiCard('Contact Intent (New)', statuses['ga4'] == 'OK' ? '${data['contactIntentEvents'] ?? 0}' : 'Unavailable'),
            _kpiCard('CRM Leads (Period)', crm.isNotEmpty ? '${crm['leadsCount'] ?? 0}' : 'Unavailable'),
            _kpiCard('CRM Orders (Period)', crm.isNotEmpty ? '${crm['ordersCount'] ?? 0}' : 'Unavailable'),
          ]),
          if (warnings.isNotEmpty) ...[
            const SizedBox(height: 16),
            _warningsCard(warnings),
          ],
        ],
      ),
    );
  }

  Widget _buildGscTab() {
    final status = _asMap(_gsc?['sourceStatus'])['gsc']?.toString() ?? 'UNAVAILABLE';
    final data = _asMap(_gsc?['data']);
    final warnings = _asStringList(_gsc?['warnings']);
    if (data.isEmpty) return _buildUnavailableState('Google Search Console', status, warnings);

    final queries = _asMapList(data['topQueries']);
    final pages = _asMapList(data['topPages']);
    final genAi = _asMapList(data['generativeAiPages']);

    return SingleChildScrollView(
      padding: const EdgeInsets.all(24),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          if (warnings.isNotEmpty) ...[_warningsCard(warnings), const SizedBox(height: 16)],
          _tableCard('Top Search Queries', ['Query', 'Clicks', 'Impressions', 'CTR', 'Avg Pos'],
              queries.map((q) => [q['key'], q['clicks'], q['impressions'], _fmtPct(q['ctr']), _fmtNum(q['avgPosition'])]).toList()),
          const SizedBox(height: 16),
          _tableCard('Top Landing Pages', ['Page', 'Clicks', 'Impressions', 'CTR', 'Avg Pos'],
              pages.map((p) => [p['key'], p['clicks'], p['impressions'], _fmtPct(p['ctr']), _fmtNum(p['avgPosition'])]).toList()),
          const SizedBox(height: 16),
          _tableCard('Google Generative AI Pages (official scope)', ['Page', 'Clicks', 'Impressions', 'CTR'],
              genAi.map((p) => [p['page'], p['clicks'], p['impressions'], _fmtPct(p['ctr'])]).toList()),
        ],
      ),
    );
  }

  Widget _buildBingTab() {
    final status = _asMap(_bing?['sourceStatus'])['bing']?.toString() ?? 'UNAVAILABLE';
    final data = _asMap(_bing?['data']);
    final warnings = _asStringList(_bing?['warnings']);
    if (data.isEmpty) return _buildUnavailableState('Bing Webmaster Tools', status, warnings);

    final queries = _asMapList(data['topQueries']);
    final sitemaps = _asMapList(data['sitemaps']);
    return SingleChildScrollView(
      padding: const EdgeInsets.all(24),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          _kpiGrid([
            _kpiCard('Bing Clicks', '${_asMap(data['totals'])['clicks'] ?? 0}'),
            _kpiCard('Bing Impressions', '${_asMap(data['totals'])['impressions'] ?? 0}'),
            _kpiCard('Crawl Issues', '${data['crawlIssuesCount'] ?? 0}'),
          ]),
          const SizedBox(height: 16),
          if (warnings.isNotEmpty) ...[_warningsCard(warnings), const SizedBox(height: 16)],
          _tableCard('Top Bing Queries', ['Query', 'Clicks', 'Impressions'],
              queries.map((q) => [q['query'], q['clicks'], q['impressions']]).toList()),
          const SizedBox(height: 16),
          _tableCard('Sitemaps', ['URL', 'Status', 'URL Count'],
              sitemaps.map((s) => [s['url'], s['status'], s['urlCount']]).toList()),
        ],
      ),
    );
  }

  Widget _buildGa4Tab() {
    final status = _asMap(_ga4?['sourceStatus'])['ga4']?.toString() ?? 'UNAVAILABLE';
    final data = _asMap(_ga4?['data']);
    final warnings = _asStringList(_ga4?['warnings']);
    if (data.isEmpty) return _buildUnavailableState('Google Analytics 4', status, warnings);

    final devices = _asMapList(data['devices']);
    final sources = _asMapList(data['sourceMedium']);
    final aiRefs = _asMapList(data['aiReferrals']);

    return SingleChildScrollView(
      padding: const EdgeInsets.all(24),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          if (warnings.isNotEmpty) ...[_warningsCard(warnings), const SizedBox(height: 16)],
          if (devices.isNotEmpty) ...[_buildDeviceBarChart(devices), const SizedBox(height: 16)],
          _tableCard('Source / Medium (non-additive rows)', ['Source / Medium', 'Sessions', 'Users', 'Eng. Rate'],
              sources.map((r) => [r['dimension'], r['sessions'], r['activeUsers'], _fmtPct(r['engagementRate'])]).toList()),
          const SizedBox(height: 16),
          _tableCard('AI Assistant Referrals (GA4)', ['Source / Medium', 'Sessions', 'Users'],
              aiRefs.map((r) => [r['dimension'], r['sessions'], r['activeUsers']]).toList()),
        ],
      ),
    );
  }

  Widget _buildLeadsTab() {
    final data = _asMap(_leads?['data']);
    final warnings = _asStringList(_leads?['warnings']);
    final crm = _asMap(data['crmTotals']);
    final newEvents = _asMap(data['newEvents']);
    final legacyEvents = _asMap(data['legacyEvents']);

    return SingleChildScrollView(
      padding: const EdgeInsets.all(24),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          _kpiGrid([
            _kpiCard('CRM Leads (Date-Filtered)', crm.isNotEmpty ? '${crm['leadsCount'] ?? 0}' : 'Unavailable'),
            _kpiCard('CRM Orders (Date-Filtered)', crm.isNotEmpty ? '${crm['ordersCount'] ?? 0}' : 'Unavailable'),
            _kpiCard('GA4→CRM Attribution', '${data['attributionStatus'] ?? 'NOT_AVAILABLE'}'),
          ]),
          const SizedBox(height: 16),
          if (warnings.isNotEmpty) ...[_warningsCard(warnings), const SizedBox(height: 16)],
          _tableCard(
            'New Contact-Intent Events (since ${data['cutoverDate'] ?? '2027-01-01'})',
            ['Event', 'Event Count', 'Sessions'],
            newEvents.entries.map((e) {
              final m = _asMap(e.value);
              return [e.key, m['eventCount'] ?? 0, m['sessions'] ?? 0];
            }).toList(),
          ),
          const SizedBox(height: 16),
          _tableCard(
            'Legacy Contact Events (pre-cutover)',
            ['Event', 'Event Count', 'Sessions'],
            legacyEvents.entries.map((e) {
              final m = _asMap(e.value);
              return [e.key, m['eventCount'] ?? 0, m['sessions'] ?? 0];
            }).toList(),
          ),
        ],
      ),
    );
  }

  Widget _buildHealthTab() {
    final data = _asMap(_health?['data']);
    final providers = _asMapList(data['providers']);
    return SingleChildScrollView(
      padding: const EdgeInsets.all(24),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          _kpiGrid([
            _kpiCard('GA4 Property ID', '${data['ga4PropertyId'] ?? '—'}'),
            _kpiCard('Google Ads Linked', data['googleAdsLinked'] == true ? 'Yes' : 'No (Unlinked)'),
            _kpiCard('Cache TTL', '${data['cacheTtlSeconds'] ?? 0}s'),
          ]),
          const SizedBox(height: 16),
          _tableCard(
            'Provider Status',
            ['Provider', 'Configured', 'Status', 'Last Success', 'Error Code'],
            providers.map((p) => [
                  p['name'],
                  p['configured'] == true ? 'Yes' : 'No',
                  p['status'],
                  p['lastSuccessAt'] ?? '—',
                  p['lastErrorCode'] ?? '—',
                ]).toList(),
          ),
        ],
      ),
    );
  }

  Widget _buildDeviceBarChart(List<Map<String, dynamic>> devices) {
    return Container(
      height: 220,
      padding: const EdgeInsets.all(16),
      decoration: AppComponents.cardBase(),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text('Sessions by Device', style: AppTypography.bodySm().copyWith(fontWeight: FontWeight.w700, color: AppColors.ink)),
          const SizedBox(height: 12),
          Expanded(
            child: BarChart(
              BarChartData(
                alignment: BarChartAlignment.spaceAround,
                titlesData: FlTitlesData(
                  leftTitles: const AxisTitles(sideTitles: SideTitles(showTitles: true, reservedSize: 36)),
                  rightTitles: const AxisTitles(sideTitles: SideTitles(showTitles: false)),
                  topTitles: const AxisTitles(sideTitles: SideTitles(showTitles: false)),
                  bottomTitles: AxisTitles(
                    sideTitles: SideTitles(
                      showTitles: true,
                      getTitlesWidget: (val, meta) {
                        final idx = val.toInt();
                        if (idx < 0 || idx >= devices.length) return const SizedBox.shrink();
                        return Text('${devices[idx]['dimension']}', style: AppTypography.caption(color: AppColors.slate));
                      },
                    ),
                  ),
                ),
                barGroups: List.generate(devices.length, (i) {
                  final s = (devices[i]['sessions'] as num?)?.toDouble() ?? 0;
                  return BarChartGroupData(
                    x: i,
                    barRods: [BarChartRodData(toY: s, color: AppColors.brandBlue, width: 28, borderRadius: BorderRadius.circular(4))],
                  );
                }),
              ),
            ),
          ),
        ],
      ),
    );
  }

  Widget _statusChipRow(Map<String, dynamic> statuses) {
    return Wrap(
      spacing: 8,
      runSpacing: 8,
      children: statuses.entries.map((e) {
        final st = e.value?.toString() ?? 'UNAVAILABLE';
        final color = st == 'OK'
            ? AppColors.success
            : (st == 'PARTIAL' ? AppColors.warning : AppColors.slate);
        return Chip(
          label: Text('${e.key.toUpperCase()}: $st', style: TextStyle(fontSize: 11, fontWeight: FontWeight.w600, color: color)),
          backgroundColor: color.withValues(alpha: 0.1),
          side: BorderSide(color: color.withValues(alpha: 0.3)),
        );
      }).toList(),
    );
  }

  Widget _kpiGrid(List<Widget> cards) {
    return LayoutBuilder(
      builder: (context, constraints) {
        final cols = constraints.maxWidth > 1200 ? 5 : (constraints.maxWidth > 800 ? 3 : 2);
        return GridView.count(
          crossAxisCount: cols,
          shrinkWrap: true,
          physics: const NeverScrollableScrollPhysics(),
          crossAxisSpacing: 12,
          mainAxisSpacing: 12,
          childAspectRatio: 2.2,
          children: cards,
        );
      },
    );
  }

  Widget _kpiCard(String label, String value) => Container(
        padding: const EdgeInsets.all(14),
        decoration: AppComponents.cardBase(),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            Text(value, style: AppTypography.heading4().copyWith(color: AppColors.ink, fontWeight: FontWeight.w700)),
            const SizedBox(height: 4),
            Text(label, style: AppTypography.caption(color: AppColors.slate), maxLines: 1, overflow: TextOverflow.ellipsis),
          ],
        ),
      );

  Widget _warningsCard(List<String> warnings) => Container(
        width: double.infinity,
        padding: const EdgeInsets.all(14),
        decoration: BoxDecoration(
          color: AppColors.warning.withValues(alpha: 0.08),
          borderRadius: BorderRadius.circular(10),
          border: Border.all(color: AppColors.warning.withValues(alpha: 0.35)),
        ),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: warnings
              .map((w) => Padding(
                    padding: const EdgeInsets.symmetric(vertical: 2),
                    child: Text('• $w', style: AppTypography.bodySm().copyWith(color: AppColors.ink, fontSize: 12)),
                  ))
              .toList(),
        ),
      );

  Widget _tableCard(String title, List<String> headers, List<List<dynamic>> rows) => Container(
        width: double.infinity,
        padding: const EdgeInsets.all(16),
        decoration: AppComponents.cardBase(),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(title, style: AppTypography.bodySm().copyWith(fontWeight: FontWeight.w700, color: AppColors.ink)),
            const SizedBox(height: 10),
            if (rows.isEmpty)
              Text('No records in selected window.', style: AppTypography.caption(color: AppColors.slate))
            else
              SingleChildScrollView(
                scrollDirection: Axis.horizontal,
                child: DataTable(
                  columns: headers.map((h) => DataColumn(label: Text(h))).toList(),
                  rows: rows
                      .map((r) => DataRow(cells: r.map((c) => DataCell(Text('${c ?? '—'}'))).toList()))
                      .toList(),
                ),
              ),
          ],
        ),
      );

  Widget _buildUnavailableState(String source, String status, List<String> warnings) => Center(
        child: Padding(
          padding: const EdgeInsets.all(32),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              const Icon(Icons.cloud_off_outlined, size: 42, color: AppColors.slate),
              const SizedBox(height: 12),
              Text('$source — $status', style: AppTypography.heading4().copyWith(color: AppColors.ink)),
              const SizedBox(height: 8),
              ...warnings.map((w) => Text(w, style: AppTypography.bodySm(color: AppColors.slate), textAlign: TextAlign.center)),
            ],
          ),
        ),
      );

  Widget _buildErrorState(String message) => Center(
        child: Padding(
          padding: const EdgeInsets.all(32),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              const Icon(Icons.error_outline, size: 42, color: AppColors.brandRedDark),
              const SizedBox(height: 12),
              Text(message, style: AppTypography.bodySm(color: AppColors.ink), textAlign: TextAlign.center),
              const SizedBox(height: 12),
              ElevatedButton(onPressed: _loadAll, child: const Text('Retry')),
            ],
          ),
        ),
      );

  String _metricOrNA(Map<String, dynamic> m, String k, dynamic st) =>
      (st == 'OK' || st == 'PARTIAL') && m.containsKey(k) ? '${m[k]}' : 'Unavailable';
  String _pctOrNA(Map<String, dynamic> m, String k, dynamic st) =>
      (st == 'OK' || st == 'PARTIAL') && m.containsKey(k) ? _fmtPct(m[k]) : 'Unavailable';
  String _fmtPct(dynamic v) => v is num ? '${(v * 100).toStringAsFixed(2)}%' : '—';
  String _fmtNum(dynamic v) => v is num ? v.toStringAsFixed(2) : '—';
  Map<String, dynamic> _asMap(dynamic raw) => raw is Map ? Map<String, dynamic>.from(raw) : {};
  List<Map<String, dynamic>> _asMapList(dynamic raw) =>
      raw is List ? raw.map((e) => Map<String, dynamic>.from(e as Map)).toList() : [];
  List<String> _asStringList(dynamic raw) => raw is List ? raw.map((e) => e.toString()).toList() : [];
}

