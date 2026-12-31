import 'dart:async';
import 'dart:convert';
import 'dart:math';
import 'package:flutter/material.dart';
import 'package:dio/dio.dart';
import '../../document_studio/models/visual_preview_model.dart';
import '../models/document_workspace_model.dart';
import '../models/valuation_models.dart';
import '../models/workspace_view_model.dart';
import '../services/document_workspace_api_service.dart';
import '../services/placeholder_registry.dart';
import '../services/valuation_calculator.dart';

import '../services/placeholder_normalization_registry.dart';
import '../services/value_normalization_engine.dart';
import '../services/numeric_formula_engine.dart';
import '../../../services/token_storage.dart';
import '../../../services/api_service.dart';
import '../../../services/indexed_db_draft_service.dart';
import '../../../services/workspace_sse_service.dart';
import '../services/workspace_lease_client.dart';
import '../services/workspace_autosave_queue.dart';

enum SaveState {
  saved,
  saving,
  error,
  dirtyLocal,
}

enum DocumentScrollMode {
  continuous,
  sectionBySection,
}

class DocumentWorkspaceProvider extends ChangeNotifier {
  final DocumentWorkspaceApiService _apiService;

  DocumentWorkspaceProvider({DocumentWorkspaceApiService? apiService})
      : _apiService = apiService ?? DocumentWorkspaceApiService();

  String? _validationError;
  String? get validationError => _validationError;

  bool _isLoading = false;
  bool _isSaving = false;
  bool _isAutoSaving = false;
  bool _isSubmitting = false;
  bool _isCompilingPreview = false;
  bool _isDirty = false;
  String? _errorMessage;
  String? _compileStatusMessage;
  DateTime? _lastSavedAt;

  // SPRINT 6 EMERGENCY HOTFIX: Zero Data Loss state machine
  SaveState _saveState = SaveState.saved;
  SaveState get saveState => _saveState;
  String? saveErrorMessage;
  bool hasRecoveredLocalDraft = false;

  WorkspaceViewMode _viewMode = WorkspaceViewMode.tableEdit;
  DocumentScrollMode _scrollMode = DocumentScrollMode.continuous;
  DocumentWorkspaceModel? _workspaceModel;
  DocumentWorkspaceVm? _workspaceVm;
  VisualPreviewModel? _livePreviewModel;
  final PlaceholderRegistry placeholderRegistry = PlaceholderRegistry();

  ValuationDataModel? _valuationData;
  List<ValuationLandItemModel> _landItems = [];
  List<ValuationBuildingItemModel> _buildingItems = [];
  List<ValuationComparableSaleModel> _comparables = [];
  List<ValuationCompositeItemModel> _compositeItems = [];

  int _activeSectionIndex = 0;
  final ValueNotifier<int?> scrollToSectionRequested = ValueNotifier<int?>(null);

  Map<String, String> _activeValues = {};
  final Map<String, String> _deltaValues = {};

  // Standard zoom preset levels: 50%, 75%, 100%, 125%, 150%, 200%
  static const List<double> zoomLevels = [0.5, 0.75, 1.0, 1.25, 1.5, 2.0];
  int _zoomIndex = 2; // Default: 100% (1.0)

  String? _hoveredKey;
  String? _focusedKey;

  Timer? _autoSaveTimer;

  // FIX 4 & Phase 3: Multi-tab session lease & isolation
  final String _tabSessionId = '${DateTime.now().millisecondsSinceEpoch}_${Random().nextInt(999999)}';
  final WorkspaceLeaseClient _leaseClient = WorkspaceLeaseClient();
  WorkspaceAutosaveQueue? _autosaveQueue;
  StreamSubscription<WorkspaceSseEvent>? _sseSubscription;
  Timer? _heartbeatTimer;

  WorkspaceDraftModel? pendingDraft;
  bool hasPendingDraftRecovery = false;
  bool sessionEvicted = false;

  bool _isReadOnly = false;
  bool _isSameUserConflict = false;
  bool _isDifferentUserConflict = false;
  String? _activeEditorName;
  String? _activeEditorRole;

  bool hasActiveSessionConflict = false;
  bool sessionTakenOver = false;
  Timer? _sessionLeaseTimer;
  Timer? _telemetryTimer;

  // FIX 1 & FIX 3: Revision conflict detection
  bool hasRevisionConflict = false;

  // FIX 8: Real-time invalidation notice
  String? invalidationNotice;

  // FIX 6: Stale local draft quarantine
  bool hasPendingStaleLocalDraft = false;
  Map<String, dynamic>? pendingStaleDraftMetadata;
  Map<String, String>? _pendingStaleDraftValues;

  // Getters
  bool get isLoading => _isLoading;
  bool get isSaving => _isSaving;
  bool get isAutoSaving => _isAutoSaving;
  bool get isSubmitting => _isSubmitting;
  bool get isCompilingPreview => _isCompilingPreview;
  bool get isDirty => _isDirty;
  String? get errorMessage => _errorMessage;
  String? get compileStatusMessage => _compileStatusMessage;
  DateTime? get lastSavedAt => _lastSavedAt;

  String get sessionId => TokenStorage.getSessionId();
  String get tabSessionId => _tabSessionId;

  bool get isOnline => _autosaveQueue != null ? (_autosaveQueue!.syncStatus.value != QueueSyncStatus.offline) : true;
  QueueSyncStatus get syncStatus => _autosaveQueue?.syncStatus.value ?? QueueSyncStatus.idle;
  int get pendingSyncCount => _autosaveQueue?.pendingSyncCount.value ?? _deltaValues.length;

  bool get isSameUserConflict => _isSameUserConflict;
  bool get isDifferentUserConflict => _isDifferentUserConflict;
  String? get activeEditorName => _activeEditorName;
  String? get activeEditorRole => _activeEditorRole;

  WorkspaceViewMode get viewMode => _viewMode;
  DocumentWorkspaceModel? get workspaceModel => _workspaceModel;
  DocumentWorkspaceVm? get workspaceVm => _workspaceVm;
  VisualPreviewModel? get livePreviewModel => _livePreviewModel;
  ValuationDataModel? get valuationData => _valuationData;
  List<ValuationLandItemModel> get landItems => _landItems;
  List<ValuationBuildingItemModel> get buildingItems => _buildingItems;
  List<ValuationComparableSaleModel> get comparables => _comparables;
  List<ValuationCompositeItemModel> get compositeItems => _compositeItems;

  bool get isCompositeProperty {
    final cat = (_activeValues['PROPERTY_CATEGORY'] ?? _activeValues['property_category'] ?? _activeValues['PROPERTY_TYPE'] ?? '').toLowerCase();

    // 0. Hard negative guard: Land Only / Vacant Plot is never a composite property
    if (cat.contains('land') || cat.contains('plot') || cat.contains('open land') || cat.contains('vacant land') || cat.contains('agricultural') || cat.contains('site')) {
      return false;
    }

    // 1. Template markers (highest priority)
    if (_workspaceVm != null) {
      for (final s in _workspaceVm!.sections) {
        for (final b in s.orderedBlocks) {
          if (b is ValuationCompositeBlockVm) return true;
        }
      }
    }
    for (final k in _activeValues.keys) {
      if (DocumentWorkspaceVm.isCompositeTableKey(k)) {
        return true;
      }
    }

    // 2. Property category
    if (cat.contains('flat') || cat.contains('apartment') || cat.contains('commercial space') ||
        cat.contains('office') || cat.contains('retail') || cat.contains('shop') || cat.contains('commercial unit') ||
        cat.contains('commercial complex') || cat.contains('composite')) {
      return true;
    }
    if (cat.contains('house') || cat.contains('bungalow') || cat.contains('villa') || cat.contains('industrial') || cat.contains('factory')) {
      return false;
    }

    // 3. Existing composite items
    if (_compositeItems.isNotEmpty) return true;

    // 4. Composite placeholders
    if (_activeValues.containsKey('SALEABLE_AREA') || _activeValues.containsKey('SALEABLE_RATE') || _activeValues.containsKey('MARKET_RATE_FLAT')) {
      return true;
    }

    // 5. Methodology value (last fallback check)
    final meth = (_activeValues['VALUATION_METHODOLOGY'] ?? _valuationData?.valuationMethodology ?? '').toUpperCase();
    if (meth == 'COMPOSITE' || meth == 'COMPOSITE_RATE' || meth == 'FLAT_APARTMENT') return true;
    if (meth.contains('LAND') || meth.contains('BUILDING') || meth == 'PHYSICAL' || meth == 'LAND_ONLY') {
      return false;
    }

    return false;
  }
  int get activeSectionIndex => _activeSectionIndex;
  Map<String, String> get activeValues => _activeValues;
  Map<String, String> get deltaValues => _deltaValues;

  double get zoomScale => zoomLevels[_zoomIndex];
  int get zoomPercentage => (zoomScale * 100).round();
  bool get canZoomIn => _zoomIndex < zoomLevels.length - 1;
  bool get canZoomOut => _zoomIndex > 0;

  String? get hoveredKey => _hoveredKey;
  String? get focusedKey => _focusedKey;
  bool get hasWorkspace => _workspaceModel != null;
  bool get isReadOnly =>
      _isReadOnly ||
      (_workspaceModel?.readOnly ?? false) ||
      _isSameUserConflict ||
      _isDifferentUserConflict ||
      hasActiveSessionConflict ||
      sessionTakenOver ||
      hasRevisionConflict ||
      invalidationNotice != null;

  DocumentScrollMode get scrollMode => _scrollMode;

  void setScrollMode(DocumentScrollMode mode) {
    if (_scrollMode != mode) {
      _scrollMode = mode;
      notifyListeners();
    }
  }

  void requestScrollToSection(int index) {
    _activeSectionIndex = index;
    scrollToSectionRequested.value = index;
    notifyListeners();
  }

  void setActiveSectionIndex(int index) {
    if (_activeSectionIndex != index) {
      _activeSectionIndex = index;
      notifyListeners();
    }
  }

  void initAutoSave() {
    _autoSaveTimer?.cancel();
    if (isReadOnly) return;
    // Auto-save every 30 seconds if dirty
    _autoSaveTimer = Timer.periodic(const Duration(seconds: 30), (_) {
      if (_isDirty && !_isSaving && !_isAutoSaving && !isReadOnly) {
        saveChanges(isAutoSave: true);
      }
    });
  }

  @override
  void dispose() {
    _autoSaveTimer?.cancel();
    _sessionLeaseTimer?.cancel();
    _telemetryTimer?.cancel();
    _heartbeatTimer?.cancel();
    _sseSubscription?.cancel();
    _autosaveQueue?.dispose();
    if (_workspaceModel != null) {
      if (!_isReadOnly) {
        _leaseClient.releaseLock(orderId: _workspaceModel!.orderId, sessionId: sessionId);
      }
      TokenStorage.releaseActiveWorkspaceSession(_workspaceModel!.orderId, _tabSessionId);
    }
    super.dispose();
  }

  /// Loads the Document Workspace payload and constructs the ViewModel hierarchy
  Future<void> loadWorkspace(int orderId) async {
    _isLoading = true;
    _errorMessage = null;
    hasActiveSessionConflict = false;
    sessionTakenOver = false;
    hasRevisionConflict = false;
    invalidationNotice = null;
    notifyListeners();

    try {
      final model = await _apiService.getDocumentWorkspace(orderId);
      _workspaceModel = model;
      _activeValues = Map<String, String>.from(model.values);
      _deltaValues.clear();

      // Phase 3: Real Pessimistic Lease Acquisition via Backend API
      final leaseResult = await _leaseClient.acquireLock(
        orderId: orderId,
        sessionId: sessionId,
        tabSessionId: _tabSessionId,
      );

      _isReadOnly = leaseResult.readOnly;
      _isSameUserConflict = leaseResult.isSameUserConflict;
      _isDifferentUserConflict = leaseResult.isDifferentUserConflict;
      _activeEditorName = leaseResult.currentEditorFullName ?? leaseResult.currentEditor;
      _activeEditorRole = leaseResult.currentEditorRole;

      if (leaseResult.workspaceRevision != null && leaseResult.workspaceRevision! > model.workspaceRevision) {
        _workspaceModel = _workspaceModel!.copyWith(workspaceRevision: leaseResult.workspaceRevision);
      }

      // Phase 3 Step 2: Initialize Autosave Queue
      _autosaveQueue?.dispose();
      _autosaveQueue = WorkspaceAutosaveQueue(
        orderId: orderId,
        sessionId: sessionId,
        tabSessionId: _tabSessionId,
        apiService: _apiService,
        leaseClient: _leaseClient,
        initialRevision: _workspaceModel?.workspaceRevision ?? 1,
      );
      _autosaveQueue!.canSaveCheck = () => !_isSaving && !_isAutoSaving && _saveMutex == null && !hasRevisionConflict;
      _autosaveQueue!.onConflictOrReadOnly = () {
        _isReadOnly = true;
        notifyListeners();
      };
      _autosaveQueue!.onRevisionConflict = () {
        hasRevisionConflict = true;
        _saveState = SaveState.error;
        saveErrorMessage = 'Revision conflict detected. Your changes are preserved locally. Click Refresh & Retry.';
        _errorMessage = saveErrorMessage;
        _autoSaveTimer?.cancel();
        _persistLocalDraft();
        notifyListeners();
      };
      _autosaveQueue!.onRevisionUpdated = (newRev) {
        if (_workspaceModel != null) {
          _workspaceModel = _workspaceModel!.copyWith(workspaceRevision: newRev);
        }
      };
      _autosaveQueue!.onCommitSuccess = (committed, serverRev) {
        if (_workspaceModel != null && serverRev != null && serverRev > _workspaceModel!.workspaceRevision) {
          _workspaceModel = _workspaceModel!.copyWith(workspaceRevision: serverRev);
        }
        committed.forEach((k, v) {
          if (_deltaValues[k] == v) {
            _deltaValues.remove(k);
          }
        });
        _isDirty = _deltaValues.isNotEmpty;
        _lastSavedAt = DateTime.now();
        hasRevisionConflict = false;
        if (_deltaValues.isEmpty && _workspaceModel != null) {
          TokenStorage.clearDraftFromStorage(_workspaceModel!.orderId);
          _saveState = SaveState.saved;
          saveErrorMessage = null;
          _errorMessage = null;
        }
        notifyListeners();
      };

      // Phase 3 Step 1 & 4: Check IndexedDB V2 Draft (Never restore automatically)
      final idbDraft = await IndexedDbDraftService.instance.getDraft(orderId);
      if (idbDraft != null && idbDraft.deltaValues.isNotEmpty) {
        pendingDraft = idbDraft;
        hasPendingDraftRecovery = true;
      } else {
        pendingDraft = null;
        hasPendingDraftRecovery = false;
      }

      // Check legacy local storage draft metadata
      final draftMeta = TokenStorage.loadDraftMetadataFromStorage(orderId);
      if (draftMeta != null && draftMeta['values'] is Map && (draftMeta['values'] as Map).isNotEmpty) {
        final draftRev = draftMeta['workspaceRevision'] as int? ?? 1;
        final serverRev = model.workspaceRevision;
        if (draftRev < serverRev) {
          hasPendingStaleLocalDraft = true;
          pendingStaleDraftMetadata = draftMeta;
          _pendingStaleDraftValues = Map<String, String>.from(
            (draftMeta['values'] as Map).map((k, v) => MapEntry(k.toString(), v?.toString() ?? '')),
          );
        }
      }

      _initValuationDataFromValues(orderId);

      if (model.documentDom != null) {
        _workspaceVm = DocumentWorkspaceVm.fromDocumentDom(model.documentDom!, _activeValues);
      } else {
        _workspaceVm = null;
      }

      _recalculateFormulas(notify: false);

      _isDirty = false;
      _lastSavedAt = DateTime.now();

      // Phase 3: Start 30-Second Heartbeat Timer if active editor
      _startHeartbeatTimer(orderId);

      // Phase 3: Start Real-Time SSE Listener
      _initSseListener(orderId);

      // Start multi-tab lease heartbeats and real-time backend telemetry
      _initRealtimeTelemetry(orderId);

      // Lazy background preview pre-compilation
      _initBackgroundPreview(orderId);
    } on DioException catch (dioErr) {
      if (dioErr.response?.statusCode == 403) {
        _errorMessage = 'Access to this order document workspace is restricted.';
      } else if (dioErr.response?.statusCode == 404) {
        _errorMessage = 'Order #$orderId was not found.';
      } else {
        _errorMessage = dioErr.message ?? 'Failed to load document workspace';
      }
    } catch (e) {
      _errorMessage = 'Unexpected error: $e';
    } finally {
      _isLoading = false;
      notifyListeners();
    }
  }

  void _startHeartbeatTimer(int orderId) {
    _heartbeatTimer?.cancel();
    if (isReadOnly) return;

    _heartbeatTimer = Timer.periodic(const Duration(seconds: 30), (_) async {
      if (!isReadOnly && _workspaceModel != null) {
        final alive = await _leaseClient.renewHeartbeat(
          orderId: orderId,
          sessionId: sessionId,
          tabSessionId: _tabSessionId,
        );
        if (!alive) {
          debugPrint('[Heartbeat] Lease renewal check failed or superseded');
        }
      }
    });
  }

  void _initSseListener(int orderId) {
    _sseSubscription?.cancel();
    final token = TokenStorage.getToken();
    if (token != null && token.isNotEmpty) {
      WorkspaceSseService.instance.connect(token, ApiService().dio.options.baseUrl);
      _sseSubscription = WorkspaceSseService.instance.eventStream.listen((event) {
        if (event.orderId != null && event.orderId != orderId) return;

        switch (event.eventType) {
          case 'FORCE_AUTOSAVE_REQUEST':
            debugPrint('[SSE] Received FORCE_AUTOSAVE_REQUEST for order #$orderId');
            _autosaveQueue?.flushImmediately();
            break;
          case 'LEASE_LOST':
            debugPrint('[SSE] Received LEASE_LOST for order #$orderId');
            _isReadOnly = true;
            _activeEditorName = event.newEditor;
            _heartbeatTimer?.cancel();
            notifyListeners();
            break;
          case 'WORKSPACE_INVALIDATED':
            debugPrint('[SSE] Received WORKSPACE_INVALIDATED for order #$orderId');
            invalidationNotice = event.reason ?? 'Document workspace was updated by an administrative action.';
            _isReadOnly = true;
            _heartbeatTimer?.cancel();
            notifyListeners();
            break;
          case 'SESSION_EVICTED':
            debugPrint('[SSE] Received SESSION_EVICTED');
            sessionEvicted = true;
            _heartbeatTimer?.cancel();
            notifyListeners();
            break;
        }
      });
    }
  }

  Future<bool> switchEditingToThisTab() async {
    if (_workspaceModel == null) return false;
    final orderId = _workspaceModel!.orderId;
    final result = await _leaseClient.switchTab(
      orderId: orderId,
      sessionId: sessionId,
      tabSessionId: _tabSessionId,
    );

    if (result.isActiveEditor) {
      _isReadOnly = false;
      _isSameUserConflict = false;
      _isDifferentUserConflict = false;
      _activeEditorName = result.currentEditorFullName ?? result.currentEditor;
      _activeEditorRole = result.currentEditorRole;
      _startHeartbeatTimer(orderId);
      notifyListeners();
      return true;
    }
    return false;
  }

  Future<bool> requestTakeover(String reason) async {
    if (_workspaceModel == null) return false;
    final orderId = _workspaceModel!.orderId;
    final result = await _leaseClient.takeoverLock(
      orderId: orderId,
      sessionId: sessionId,
      tabSessionId: _tabSessionId,
      reason: reason,
    );

    if (result.isActiveEditor) {
      _isReadOnly = false;
      _isDifferentUserConflict = false;
      _isSameUserConflict = false;
      _activeEditorName = result.currentEditorFullName ?? result.currentEditor;
      _activeEditorRole = result.currentEditorRole;
      _startHeartbeatTimer(orderId);
      notifyListeners();
      return true;
    }
    return false;
  }

  Future<void> restorePendingDraft() async {
    if (pendingDraft != null) {
      final draft = pendingDraft!;
      _activeValues.addAll(draft.deltaValues);
      _deltaValues.addAll(draft.deltaValues);
      _isDirty = true;
      hasPendingDraftRecovery = false;
      pendingDraft = null;

      for (final entry in draft.deltaValues.entries) {
        _autosaveQueue?.enqueueEdit(entry.key, entry.value, currentFullSnapshot: _activeValues);
      }
      _recalculateFormulas(notify: true);
      notifyListeners();
    }
  }

  Future<void> discardPendingDraft() async {
    if (_workspaceModel != null) {
      await IndexedDbDraftService.instance.deleteDraft(_workspaceModel!.orderId);
    }
    pendingDraft = null;
    hasPendingDraftRecovery = false;
    notifyListeners();
  }



  void _initRealtimeTelemetry(int orderId) {
    _telemetryTimer?.cancel();
    _telemetryTimer = Timer.periodic(const Duration(seconds: 15), (_) async {
      if (_workspaceModel == null || isReadOnly || sessionId.isEmpty) return;
      final telemetry = await _apiService.checkWorkspaceTelemetry(
        orderId,
        sessionId: sessionId,
        tabSessionId: _tabSessionId,
      );
      if (telemetry != null) {
        final currentStatus = telemetry['status'] as String? ?? '';
        final serverRev = telemetry['workspaceRevision'] as int? ?? _workspaceModel!.workspaceRevision;

        final isLocked = ['SPA_GATE', 'SPA_CONFIRMED', 'FINAL_DELIVERY', 'FINALIZED', 'CLOSED'].contains(currentStatus);
        if (isLocked && _workspaceModel!.status != currentStatus) {
          invalidationNotice = 'Order transitioned to $currentStatus and is now locked.';
          _autoSaveTimer?.cancel();
          _workspaceModel = _workspaceModel!.copyWith(status: currentStatus, readOnly: true);
          notifyListeners();
        } else if (serverRev > _workspaceModel!.workspaceRevision && !hasRevisionConflict) {
          hasRevisionConflict = true;
          _autoSaveTimer?.cancel();
          notifyListeners();
        }
      }
    });
  }

  /// FIX 2: Reclaim session with Two-Phase Safe Reload & Reapplication (Zero Data Loss)
  Future<void> takeOverSession() async {
    if (_workspaceModel == null) return;
    final orderId = _workspaceModel!.orderId;

    // 1. Capture pending _deltaValues to prevent data loss
    final pendingDeltas = Map<String, String>.from(_deltaValues);

    // 2. Claim session lease
    TokenStorage.claimActiveWorkspaceSession(orderId, _tabSessionId);
    hasActiveSessionConflict = false;
    sessionTakenOver = false;

    // 3. Reload latest authoritative workspace from server
    await loadWorkspace(orderId);

    // 4. Reapply pending local edits onto refreshed model
    if (pendingDeltas.isNotEmpty) {
      _activeValues.addAll(pendingDeltas);
      _deltaValues.addAll(pendingDeltas);
      _isDirty = true;
      hasRecoveredLocalDraft = true;

      // 5. Persist local draft under new server revision
      _persistLocalDraft();
    }

    // 6. Resume autosave
    initAutoSave();
    notifyListeners();
  }

  void keepReadOnlySession() {
    hasActiveSessionConflict = false;
    _autoSaveTimer?.cancel();
    notifyListeners();
  }

  void applyPendingStaleDraft() {
    if (_pendingStaleDraftValues != null && _workspaceModel != null) {
      _activeValues.addAll(_pendingStaleDraftValues!);
      _deltaValues.addAll(_pendingStaleDraftValues!);
      _isDirty = true;
      hasRecoveredLocalDraft = true;
      hasPendingStaleLocalDraft = false;
      _pendingStaleDraftValues = null;
      _recalculateFormulas(notify: true);
      _persistLocalDraft();
      notifyListeners();
    }
  }

  void discardPendingStaleDraft() {
    if (_workspaceModel != null) {
      TokenStorage.clearDraftFromStorage(_workspaceModel!.orderId);
    }
    hasPendingStaleLocalDraft = false;
    _pendingStaleDraftValues = null;
    pendingStaleDraftMetadata = null;
    notifyListeners();
  }

  void _initValuationDataFromValues(int orderId) {
    _valuationData = ValuationDataModel(orderId: orderId);

    // Pre-seed dual values for any existing area/rate/percentage inputs
    _activeValues.keys.toList().forEach((k) {
      final uk = k.toUpperCase();
      final val = _activeValues[k];
      if (val != null && val.isNotEmpty && !uk.endsWith('_RAW') && !uk.endsWith('_NUMERIC') && !uk.endsWith('_UNIT') && !uk.endsWith('_STANDARD_SQFT')) {
        if (PlaceholderNormalizationRegistry.isAreaKey(uk) ||
            PlaceholderNormalizationRegistry.isRateKey(uk) ||
            PlaceholderNormalizationRegistry.isPercentageKey(uk)) {
          final dual = ValueNormalizationEngine.createDualValueResult(uk, val);
          dual.valuesToStore.forEach((dk, dv) {
            _activeValues[dk] = dv;
          });
        }
      }
    });

    // 1. Land Items
    final rawLand = _activeValues['RAW_LAND_ITEMS_JSON'];
    if (rawLand != null && rawLand.trim().isNotEmpty) {
      try {
        final List<dynamic> decoded = jsonDecode(rawLand);
        _landItems = decoded.map((j) => ValuationLandItemModel.fromJson(j as Map<String, dynamic>)).toList();
      } catch (_) {}
    }

    // 2. Building Items
    final rawBldg = _activeValues['RAW_BUILDING_ITEMS_JSON'];
    if (rawBldg != null && rawBldg.trim().isNotEmpty) {
      try {
        final List<dynamic> decoded = jsonDecode(rawBldg);
        _buildingItems = decoded.map((j) => ValuationBuildingItemModel.fromJson(j as Map<String, dynamic>)).toList();
      } catch (_) {}
    }

    // 3. Comparables
    final rawComp = _activeValues['RAW_COMPARABLES_JSON'];
    if (rawComp != null && rawComp.trim().isNotEmpty) {
      try {
        final List<dynamic> decoded = jsonDecode(rawComp);
        _comparables = decoded.map((j) => ValuationComparableSaleModel.fromJson(j as Map<String, dynamic>)).toList();
      } catch (_) {}
    }

    // 3b. Composite Items
    final rawCompItems = _activeValues['RAW_COMPOSITE_ITEMS_JSON'];
    if (rawCompItems != null && rawCompItems.trim().isNotEmpty) {
      try {
        final List<dynamic> decoded = jsonDecode(rawCompItems);
        _compositeItems = decoded.map((j) => ValuationCompositeItemModel.fromJson(j as Map<String, dynamic>)).toList();
      } catch (_) {}
    }
    if (_compositeItems.isNotEmpty) {
      final existingIdx = _compositeItems.indexWhere((i) => i.itemCategory.toUpperCase() == 'MAIN_UNIT');
      if (existingIdx >= 0) {
        final mUnit = _compositeItems[existingIdx];
        final rawArea = _activeValues['SALEABLE_AREA_STANDARD_SQFT'] ??
            _activeValues['SALEABLE_AREA_NUMERIC'] ??
            _activeValues['SALEABLE_AREA'];
        if (rawArea != null && rawArea.isNotEmpty) {
          // D7: extractNumericValue throws on failure (Java semantics) — must wrap in try/catch.
          // Strip area unit suffixes (sft, sqft, sq.ft, sq ft) and commas before fallback parse.
          double? parsedNum;
          try {
            parsedNum = ValueNormalizationEngine.extractNumericValue(rawArea);
          } catch (_) {
            final cleaned = rawArea
                .replaceAll(RegExp(r'sq\.?\s*ft|sft|sqft', caseSensitive: false), '')
                .replaceAll(',', '')
                .trim();
            parsedNum = double.tryParse(cleaned);
          }
          if (parsedNum != null && parsedNum > 0) {
            mUnit.quantity = parsedNum;
          }
        }
        final rawRate = _activeValues['SALEABLE_RATE'] ??
            _activeValues['MARKET_RATE_FLAT'] ??
            _activeValues['COMPOSITE_RATE'] ??
            _activeValues['CURRENT_MARKET_RATE'] ??
            _activeValues['FLAT_MARKET_RATE'] ??
            _activeValues['BUILDING_MARKET_RATE'];
        if (rawRate != null && rawRate.isNotEmpty) {
          // D7: same treatment for rate — wrap in try/catch with comma-stripping fallback
          double? parsedRate;
          try {
            parsedRate = ValueNormalizationEngine.extractNumericValue(rawRate);
          } catch (_) {
            parsedRate = double.tryParse(rawRate.replaceAll(',', '').trim());
          }
          if (parsedRate != null && parsedRate > 0) {
            mUnit.rate = parsedRate;
          }
        }
      }
    }

    // 4. Percentages & Overrides
    final landRealStr = _activeValues['LAND_REALIZABLE_PERCENTAGE'];
    if (landRealStr != null) {
      _valuationData!.landRealizablePercentage = double.tryParse(landRealStr) ?? 85.0;
    }
    final bldgRealStr = _activeValues['BUILDING_REALIZABLE_PERCENTAGE'];
    if (bldgRealStr != null) {
      _valuationData!.buildingRealizablePercentage = double.tryParse(bldgRealStr) ?? 85.0;
    }
    final landDistStr = _activeValues['LAND_DISTRESS_PERCENTAGE'];
    if (landDistStr != null) {
      _valuationData!.landDistressPercentage = double.tryParse(landDistStr) ?? 75.0;
    }
    final bldgDistStr = _activeValues['BUILDING_DISTRESS_PERCENTAGE'];
    if (bldgDistStr != null) {
      _valuationData!.buildingDistressPercentage = double.tryParse(bldgDistStr) ?? 75.0;
    }

    // 5. Government Rate vs Government Value
    final govtRateStr = _activeValues['GOVERNMENT_RATE'] ??
        _activeValues['GUIDELINE_RATE'] ??
        _activeValues['CIRCLE_RATE'] ??
        _activeValues['government_rate'] ??
        _activeValues['guideline_rate'];
    if (govtRateStr != null) {
      final cleanRate = govtRateStr.replaceAll(',', '').replaceAll('₹', '').trim();
      _valuationData!.governmentRate = double.tryParse(cleanRate) ?? 0.0;
    }

    final govtStr = _activeValues['GOVERNMENT_VALUE'] ??
        _activeValues['TOTAL_GOVERNMENT_VALUE'] ??
        _activeValues['GUIDELINE_VALUE'] ??
        _activeValues['government_value'];
    if (govtStr != null) {
      final cleanGovt = govtStr.replaceAll(',', '').replaceAll('₹', '').trim();
      final parsedGovt = double.tryParse(cleanGovt) ?? 0.0;
      if (parsedGovt > 0 && _valuationData!.governmentRate <= 0 && parsedGovt <= 500000 && _landItems.isNotEmpty) {
        _valuationData!.governmentRate = parsedGovt;
      } else {
        _valuationData!.governmentValue = parsedGovt;
      }
    }

    if (isCompositeProperty) {
      _valuationData!.valuationMethodology = 'COMPOSITE';

      final govtCompRateStr = _activeValues['COMPOSITE_GOVERNMENT_RATE'];
      if (govtCompRateStr != null) {
        _valuationData!.compositeGovernmentRate = double.tryParse(govtCompRateStr.replaceAll(',', '')) ?? 0.0;
      }
      final constCostStr = _activeValues['COMPOSITE_CONSTRUCTION_COST'];
      if (constCostStr != null) {
        _valuationData!.compositeConstructionCost = double.tryParse(constCostStr.replaceAll(',', '')) ?? 2000.0;
      }

      final realStr = _activeValues['REALIZABLE_PERCENTAGE'];
      if (realStr != null) {
        _valuationData!.realizablePercentage = double.tryParse(realStr) ?? 85.0;
      }
      final distStr = _activeValues['DISTRESS_SALE_PERCENTAGE'];
      if (distStr != null) {
        _valuationData!.distressSalePercentage = double.tryParse(distStr) ?? 75.0;
      }

      if (_compositeItems.isEmpty) {
        final subType = _activeValues['PROPERTY_SUB_TYPE'] ?? _activeValues['PROPERTY_TYPE'] ?? 'Main Unit';
        final rawArea = _activeValues['SALEABLE_AREA'] ?? _activeValues['SUPER_BUILT_UP_AREA'] ?? _activeValues['PROPERTY_AREA_SFT'] ?? _activeValues['SBUA'] ?? _activeValues['FLAT_AREA'] ?? '1000';
        final dualArea = ValueNormalizationEngine.createDualValueResult('SALEABLE_AREA', rawArea);
        final areaVal = dualArea.standardSqftValue;
        dualArea.valuesToStore.forEach((k, v) {
          _activeValues[k] = v;
        });

        final rawRate = _activeValues['SALEABLE_RATE'] ?? _activeValues['MARKET_RATE_FLAT'] ?? _activeValues['COMPOSITE_RATE'] ?? _activeValues['CURRENT_MARKET_RATE'] ?? _activeValues['FLAT_MARKET_RATE'] ?? _activeValues['BUILDING_MARKET_RATE'] ?? '0';
        final dualRate = ValueNormalizationEngine.createDualValueResult('MARKET_RATE_FLAT', rawRate);
        final compRate = dualRate.numericValue;
        dualRate.valuesToStore.forEach((k, v) {
          _activeValues[k] = v;
        });

        final constCost = _valuationData!.compositeConstructionCost > 0 ? _valuationData!.compositeConstructionCost : 2000.0;
        final age = double.tryParse((_activeValues['COMPOSITE_BUILDING_AGE'] ?? '0').replaceAll(',', '')) ?? 0.0;
        final life = double.tryParse((_activeValues['COMPOSITE_BUILDING_TOTAL_LIFE'] ?? '60').replaceAll(',', '')) ?? 60.0;

        _compositeItems = [
          ValuationCompositeItemModel(
            orderId: orderId,
            itemCategory: 'MAIN_UNIT',
            description: subType,
            enteredUnit: dualArea.detectedUnit,
            quantity: areaVal,
            rate: compRate,
            constructionCost: constCost,
            buildingAge: age,
            totalLife: life,
            sortOrder: 0,
          ),
          ValuationCompositeItemModel(
            orderId: orderId,
            itemCategory: 'INTERIOR_WORK',
            description: 'Interior Works & Improvements',
            enteredUnit: 'LS',
            quantity: 1.0,
            rate: 0.0,
            amount: 0.0,
            depreciationMode: 'DIRECT_AMOUNT',
            depreciationAmount: 0.0,
            isInsurable: true,
            sortOrder: 1,
          ),
          ValuationCompositeItemModel(
            orderId: orderId,
            itemCategory: 'PARKING',
            description: 'Car Parking',
            enteredUnit: 'Slot',
            quantity: 1.0,
            rate: 0.0,
            amount: 0.0,
            depreciationAmount: 0.0,
            isInsurable: false,
            sortOrder: 2,
          ),
        ];
      } else {
        ensureCompositeMainUnit();
      }

      ValuationCalculator.recalculateCompositeSummary(_valuationData!, _compositeItems);
      final initialPlaceholders = ValuationCalculator.generatePlaceholders(
        orderInfo: {
          'id': _workspaceModel?.orderId ?? orderId,
          'clientName': _activeValues['CLIENT_NAME'] ?? _activeValues['client_name'] ?? '',
          'bankName': _activeValues['BANK_NAME'] ?? _activeValues['bank_name'] ?? '',
          'branchName': _activeValues['BRANCH_NAME'] ?? _activeValues['branch_name'] ?? '',
          'propertyCategory': _activeValues['PROPERTY_CATEGORY'] ?? _activeValues['property_category'] ?? '',
        },
        data: _valuationData!,
        landItems: _landItems,
        buildingItems: _buildingItems,
        comparables: _comparables,
        compositeItems: _compositeItems,
      );
      _mergePlaceholdersPreservingRaw(initialPlaceholders);
    } else {
      _valuationData!.valuationMethodology = 'LAND_AND_BUILDING';
      // Phase 4: Only clear composite items when positively confirmed as Land Only or Land & Building
      final cat = (_activeValues['PROPERTY_CATEGORY'] ?? _activeValues['property_category'] ?? _activeValues['PROPERTY_TYPE'] ?? '').toLowerCase();
      final isConfirmedLandOnly = cat.contains('land') || cat.contains('plot') || cat.contains('open land') || cat.contains('vacant land') || cat.contains('agricultural') || cat.contains('site');
      final isConfirmedLandBuilding = cat.contains('house') || cat.contains('bungalow') || cat.contains('villa') || cat.contains('industrial') || cat.contains('factory') || cat == 'land & building' || cat == 'land_and_building';
      if (isConfirmedLandOnly || isConfirmedLandBuilding) {
        _compositeItems = [];
      }
      for (final item in _landItems) {
        ValuationCalculator.calculateLandItem(item);
      }
      for (final item in _buildingItems) {
        ValuationCalculator.calculateBuildingItem(item);
      }
      ValuationCalculator.recalculateSummary(_valuationData!, _landItems, _buildingItems);
      final initialPlaceholders = ValuationCalculator.generatePlaceholders(
        orderInfo: {
          'id': _workspaceModel?.orderId ?? orderId,
          'clientName': _activeValues['CLIENT_NAME'] ?? _activeValues['client_name'] ?? '',
          'bankName': _activeValues['BANK_NAME'] ?? _activeValues['bank_name'] ?? '',
          'branchName': _activeValues['BRANCH_NAME'] ?? _activeValues['branch_name'] ?? '',
          'propertyCategory': _activeValues['PROPERTY_CATEGORY'] ?? _activeValues['property_category'] ?? '',
        },
        data: _valuationData!,
        landItems: _landItems,
        buildingItems: _buildingItems,
        comparables: _comparables,
      );
      _mergePlaceholdersPreservingRaw(initialPlaceholders);
    }
  }

  static const Set<String> _protectedMetadataKeys = {
    'OWNER_NAME',
    'CLIENT_NAME',
    'BANK_NAME',
    'BRANCH_NAME',
    'PROPERTY_ADDRESS',
    'SITE_ADDRESS',
    'VALUATION_DATE',
    'INSPECTION_DATE',
    'REPORT_DATE',
  };

  void _mergePlaceholdersPreservingRaw(Map<String, String> placeholders) {
    final authorities = _workspaceModel?.fieldAuthorities ?? const <String, String>{};
    placeholders.forEach((k, v) {
      final uk = k.toUpperCase();
      // Never allow recalculation to overwrite metadata fields or SPA/ADMIN authority-approved fields
      if (_protectedMetadataKeys.contains(uk)) {
        return;
      }
      final authRole = authorities[uk];
      if (authRole == 'SPA' || authRole == 'ADMIN') {
        return;
      }
      if (isCalculatedValuationKey(uk)) {
        _activeValues[uk] = v;
        _deltaValues[uk] = v;
        return;
      }
      if (uk.endsWith('_RAW') || (uk.endsWith('_NUMERIC') && !uk.contains('AMOUNT') && !uk.contains('FAIR_VALUE') && !uk.contains('DEPRECIATION')) || (uk.endsWith('_UNIT') && !uk.contains('AMOUNT')) || uk.endsWith('_STANDARD_SQFT')) {
        if (_activeValues.containsKey(uk) && _activeValues[uk]!.isNotEmpty) {
          return;
        }
      }
      final rawKey = '${uk}_RAW';
      if (_activeValues.containsKey(rawKey) && _activeValues[rawKey]!.isNotEmpty) {
        if (!PlaceholderNormalizationRegistry.isAreaKey(uk) && !PlaceholderNormalizationRegistry.isRateKey(uk)) {
          _activeValues[uk] = _activeValues[rawKey]!;
          _deltaValues[uk] = _activeValues[rawKey]!;
        }
      } else {
        _activeValues[uk] = v;
        _deltaValues[uk] = v;
      }
    });
  }

  void recalculateValuation() {
    if (_valuationData == null) {
      _valuationData = ValuationDataModel(
        orderId: _workspaceModel?.orderId ?? 0,
        valuationMethodology: isCompositeProperty ? 'COMPOSITE' : 'LAND_AND_BUILDING',
      );
    }

    if (isCompositeProperty) {
      _valuationData!.valuationMethodology = 'COMPOSITE';
      ValuationCalculator.recalculateCompositeSummary(_valuationData!, _compositeItems);
      final placeholders = ValuationCalculator.generatePlaceholders(
        orderInfo: {
          'id': _workspaceModel?.orderId ?? 0,
          'clientName': _activeValues['CLIENT_NAME'] ?? _activeValues['client_name'] ?? '',
          'bankName': _activeValues['BANK_NAME'] ?? _activeValues['bank_name'] ?? '',
          'branchName': _activeValues['BRANCH_NAME'] ?? _activeValues['branch_name'] ?? '',
          'propertyCategory': _activeValues['PROPERTY_CATEGORY'] ?? _activeValues['property_category'] ?? '',
        },
        data: _valuationData!,
        landItems: _landItems,
        buildingItems: _buildingItems,
        comparables: _comparables,
        compositeItems: _compositeItems,
      );

      _mergePlaceholdersPreservingRaw(placeholders);

      try {
        final compJson = jsonEncode(_compositeItems.map((i) => i.toJson()).toList());
        _activeValues['RAW_COMPOSITE_ITEMS_JSON'] = compJson;
        _deltaValues['RAW_COMPOSITE_ITEMS_JSON'] = compJson;

        _activeValues['COMPOSITE_GOVERNMENT_RATE'] = _valuationData!.compositeGovernmentRate.toString();
        _deltaValues['COMPOSITE_GOVERNMENT_RATE'] = _valuationData!.compositeGovernmentRate.toString();
        _activeValues['COMPOSITE_CONSTRUCTION_COST'] = _valuationData!.compositeConstructionCost.toString();
        _deltaValues['COMPOSITE_CONSTRUCTION_COST'] = _valuationData!.compositeConstructionCost.toString();
        _activeValues['REALIZABLE_PERCENTAGE'] = _valuationData!.realizablePercentage.toString();
        _deltaValues['REALIZABLE_PERCENTAGE'] = _valuationData!.realizablePercentage.toString();
        _activeValues['DISTRESS_SALE_PERCENTAGE'] = _valuationData!.distressSalePercentage.toString();
        _deltaValues['DISTRESS_SALE_PERCENTAGE'] = _valuationData!.distressSalePercentage.toString();
      } catch (_) {}
    } else {
      _valuationData!.valuationMethodology = 'LAND_AND_BUILDING';
      for (final item in _landItems) {
        ValuationCalculator.calculateLandItem(item);
      }
      for (final item in _buildingItems) {
        ValuationCalculator.calculateBuildingItem(item);
      }
      ValuationCalculator.recalculateSummary(_valuationData!, _landItems, _buildingItems);
      final placeholders = ValuationCalculator.generatePlaceholders(
        orderInfo: {
          'id': _workspaceModel?.orderId ?? 0,
          'clientName': _activeValues['CLIENT_NAME'] ?? _activeValues['client_name'] ?? '',
          'bankName': _activeValues['BANK_NAME'] ?? _activeValues['bank_name'] ?? '',
          'branchName': _activeValues['BRANCH_NAME'] ?? _activeValues['branch_name'] ?? '',
          'propertyCategory': _activeValues['PROPERTY_CATEGORY'] ?? _activeValues['property_category'] ?? '',
        },
        data: _valuationData!,
        landItems: _landItems,
        buildingItems: _buildingItems,
        comparables: _comparables,
      );

      _mergePlaceholdersPreservingRaw(placeholders);

      try {
        final landJson = jsonEncode(_landItems.map((i) => i.toJson()).toList());
        final bldgJson = jsonEncode(_buildingItems.map((i) => i.toJson()).toList());
        final compJson = jsonEncode(_comparables.map((i) => i.toJson()).toList());
        _activeValues['RAW_LAND_ITEMS_JSON'] = landJson;
        _deltaValues['RAW_LAND_ITEMS_JSON'] = landJson;
        _activeValues['RAW_BUILDING_ITEMS_JSON'] = bldgJson;
        _deltaValues['RAW_BUILDING_ITEMS_JSON'] = bldgJson;
        _activeValues['RAW_COMPARABLES_JSON'] = compJson;
        _deltaValues['RAW_COMPARABLES_JSON'] = compJson;

        if (_valuationData != null) {
          _activeValues['LAND_REALIZABLE_PERCENTAGE'] = _valuationData!.landRealizablePercentage.toString();
          _deltaValues['LAND_REALIZABLE_PERCENTAGE'] = _valuationData!.landRealizablePercentage.toString();
          _activeValues['BUILDING_REALIZABLE_PERCENTAGE'] = _valuationData!.buildingRealizablePercentage.toString();
          _deltaValues['BUILDING_REALIZABLE_PERCENTAGE'] = _valuationData!.buildingRealizablePercentage.toString();
          _activeValues['LAND_DISTRESS_PERCENTAGE'] = _valuationData!.landDistressPercentage.toString();
          _deltaValues['LAND_DISTRESS_PERCENTAGE'] = _valuationData!.landDistressPercentage.toString();
          _activeValues['BUILDING_DISTRESS_PERCENTAGE'] = _valuationData!.buildingDistressPercentage.toString();
          _deltaValues['BUILDING_DISTRESS_PERCENTAGE'] = _valuationData!.buildingDistressPercentage.toString();
          _activeValues['GOVERNMENT_VALUE'] = _valuationData!.governmentValue.toString();
          _deltaValues['GOVERNMENT_VALUE'] = _valuationData!.governmentValue.toString();
          _activeValues['TOTAL_GOVERNMENT_VALUE'] = _valuationData!.governmentValue.toString();
          _deltaValues['TOTAL_GOVERNMENT_VALUE'] = _valuationData!.governmentValue.toString();
          _activeValues['LAND_GOVERNMENT_VALUE'] = _valuationData!.landGovernmentValue.toString();
          _deltaValues['LAND_GOVERNMENT_VALUE'] = _valuationData!.landGovernmentValue.toString();
          _activeValues['BUILDING_GOVERNMENT_VALUE'] = _valuationData!.buildingGovernmentValue.toString();
          _deltaValues['BUILDING_GOVERNMENT_VALUE'] = _valuationData!.buildingGovernmentValue.toString();
          _activeValues['GOVERNMENT_RATE'] = _valuationData!.governmentRate.toString();
          _deltaValues['GOVERNMENT_RATE'] = _valuationData!.governmentRate.toString();
          _activeValues['FINAL_VALUATION_AMOUNT'] = _valuationData!.fairValue.toString();
          _deltaValues['FINAL_VALUATION_AMOUNT'] = _valuationData!.fairValue.toString();
          _activeValues['TOTAL_VALUATION'] = _valuationData!.fairValue.toString();
          _deltaValues['TOTAL_VALUATION'] = _valuationData!.fairValue.toString();
          _activeValues['FAIR_MARKET_VALUE'] = _valuationData!.fairValue.toString();
          _deltaValues['FAIR_MARKET_VALUE'] = _valuationData!.fairValue.toString();
        }
      } catch (_) {}
    }

    _recalculateFormulas(notify: false);
    _isDirty = true;
    _persistLocalDraft();
    notifyListeners();
  }

  void addCompositeInteriorItem() {
    final orderId = _workspaceModel?.orderId ?? 0;
    final breakupCount = _compositeItems.where((i) => i.itemCategory == 'INTERIOR_WORK').length;
    _compositeItems.add(ValuationCompositeItemModel(
      orderId: orderId,
      itemCategory: 'INTERIOR_WORK',
      description: 'Interior Improvement #$breakupCount',
      enteredUnit: 'LS',
      quantity: 1.0,
      rate: 0.0,
      amount: 0.0,
      depreciationMode: 'DIRECT_AMOUNT',
      depreciationAmount: 0.0,
      isInsurable: true,
      sortOrder: _compositeItems.length,
    ));
    recalculateValuation();
  }

  void addCompositeParkingItem() {
    final orderId = _workspaceModel?.orderId ?? 0;
    final parkingCount = _compositeItems.where((i) => i.itemCategory.toUpperCase() == 'PARKING').length;
    _compositeItems.add(ValuationCompositeItemModel(
      orderId: orderId,
      itemCategory: 'PARKING',
      description: parkingCount == 0 ? 'Car Parking' : 'Parking Slot #${parkingCount + 1}',
      enteredUnit: 'Slot',
      quantity: 1.0,
      rate: 0.0,
      amount: 0.0,
      depreciationAmount: 0.0,
      isInsurable: false,
      sortOrder: _compositeItems.length,
    ));
    recalculateValuation();
  }

  void removeCompositeItem(int index) {
    if (index > 0 && index < _compositeItems.length) {
      _compositeItems.removeAt(index);
      recalculateValuation();
    }
  }

  void addLandItem() {
    final orderId = _workspaceModel?.orderId ?? 0;
    _landItems.add(ValuationLandItemModel(
      orderId: orderId,
      description: 'Plot ${_landItems.length + 1}',
      enteredArea: 0,
      enteredUnit: 'Sq.Ft',
      standardAreaSqft: 0,
      rate: 0,
      value: 0,
    ));
    recalculateValuation();
  }

  void removeLandItem(int index) {
    if (index >= 0 && index < _landItems.length) {
      _landItems.removeAt(index);
      recalculateValuation();
    }
  }

  void addBuildingItem() {
    final orderId = _workspaceModel?.orderId ?? 0;
    _buildingItems.add(ValuationBuildingItemModel(
      orderId: orderId,
      buildingType: 'RCC Commercial',
      structureType: 'Floor ${_buildingItems.length + 1}',
      description: 'Structure ${_buildingItems.length + 1}',
      enteredArea: 0,
      enteredUnit: 'Sq.Ft',
      standardAreaSqft: 0,
      replacementRate: 0,
      replacementCost: 0,
      buildingAge: 0,
      buildingUsefulLife: 60,
      salvagePercentage: 10,
      depreciationPercentage: 0,
      depreciationAmount: 0,
      buildingValue: 0,
    ));
    recalculateValuation();
  }

  void removeBuildingItem(int index) {
    if (index >= 0 && index < _buildingItems.length) {
      _buildingItems.removeAt(index);
      recalculateValuation();
    }
  }

  void addComparableItem() {
    final orderId = _workspaceModel?.orderId ?? 0;
    _comparables.add(ValuationComparableSaleModel(
      orderId: orderId,
      location: 'Property ${_comparables.length + 1}',
      enteredArea: 0,
      rate: 0,
      saleValue: 0,
    ));
    recalculateValuation();
  }

  void removeComparableItem(int index) {
    if (index >= 0 && index < _comparables.length) {
      _comparables.removeAt(index);
      recalculateValuation();
    }
  }

  void setLandRealizablePercentage(double val) {
    if (_valuationData != null) {
      _valuationData!.landRealizablePercentage = val;
      recalculateValuation();
    }
  }

  void setBuildingRealizablePercentage(double val) {
    if (_valuationData != null) {
      _valuationData!.buildingRealizablePercentage = val;
      recalculateValuation();
    }
  }

  void setLandDistressPercentage(double val) {
    if (_valuationData != null) {
      _valuationData!.landDistressPercentage = val;
      recalculateValuation();
    }
  }

  void setBuildingDistressPercentage(double val) {
    if (_valuationData != null) {
      _valuationData!.buildingDistressPercentage = val;
      recalculateValuation();
    }
  }

  void setGovernmentRate(double val) {
    if (_valuationData != null) {
      _valuationData!.governmentRate = val;
      _activeValues['GOVERNMENT_RATE'] = val.toString();
      _deltaValues['GOVERNMENT_RATE'] = val.toString();
      _activeValues['GUIDELINE_RATE'] = val.toString();
      _deltaValues['GUIDELINE_RATE'] = val.toString();
      _activeValues['CIRCLE_RATE'] = val.toString();
      _deltaValues['CIRCLE_RATE'] = val.toString();
      recalculateValuation();
    }
  }

  void setGovernmentValue(double val) {
    if (_valuationData != null) {
      _valuationData!.governmentValue = val;
      _activeValues['GOVERNMENT_VALUE'] = val.toString();
      _deltaValues['GOVERNMENT_VALUE'] = val.toString();
      _activeValues['TOTAL_GOVERNMENT_VALUE'] = val.toString();
      _deltaValues['TOTAL_GOVERNMENT_VALUE'] = val.toString();
      recalculateValuation();
    }
  }

  void setRealizablePercentage(double val) {
    if (_valuationData != null) {
      _valuationData!.realizablePercentage = val;
      recalculateValuation();
    }
  }

  void setDistressSalePercentage(double val) {
    if (_valuationData != null) {
      _valuationData!.distressSalePercentage = val;
      recalculateValuation();
    }
  }

  void setCompositeGovernmentRate(double val) {
    if (_valuationData != null) {
      _valuationData!.compositeGovernmentRate = val;
      recalculateValuation();
    }
  }

  void setCompositeConstructionCost(double val) {
    if (_valuationData != null) {
      _valuationData!.compositeConstructionCost = val;
      for (final item in _compositeItems) {
        if (item.itemCategory.toUpperCase() == 'MAIN_UNIT') {
          item.constructionCost = val;
        }
      }
      recalculateValuation();
    }
  }

  /// Asynchronously compiles preview in background without blocking workspace data entry
  void _initBackgroundPreview(int orderId) {
    if (_livePreviewModel != null && _livePreviewModel!.pages.isNotEmpty) return;
    _isCompilingPreview = true;

    Future.microtask(() async {
      try {
        final preview = await _apiService.compileLivePreview(orderId);
        _livePreviewModel = preview;
      } catch (_) {
        // Non-blocking background preview compilation
      } finally {
        _isCompilingPreview = false;
        notifyListeners();
      }
    });
  }

  /// Test helper to hydrate workspace model directly
  void setWorkspaceModelForTest(DocumentWorkspaceModel model) {
    _workspaceModel = model;
    _activeValues = Map<String, String>.from(model.values);
    _deltaValues.clear();
    _initValuationDataFromValues(model.orderId);
    if (model.documentDom != null) {
      _workspaceVm = DocumentWorkspaceVm.fromDocumentDom(model.documentDom!, _activeValues);
    }
    _isDirty = false;
    notifyListeners();
  }

  void markCleanForTest() {
    _deltaValues.clear();
    _isDirty = false;
    notifyListeners();
  }

  void setErrorMessageForTest(String? msg) {
    _errorMessage = msg;
    notifyListeners();
  }

  void setSavingForTest(bool saving) {
    _isSaving = saving;
  }

  void setAutoSavingForTest(bool autoSaving) {
    _isAutoSaving = autoSaving;
  }

  /// Switches between [Table Edit] and [Compiled Preview]
  Future<void> setViewMode(WorkspaceViewMode mode) async {
    if (_viewMode == mode) return;

    _viewMode = mode;
    notifyListeners();

    if (mode == WorkspaceViewMode.compiledPreview) {
      if (_deltaValues.isNotEmpty || (_livePreviewModel == null && !_isCompilingPreview)) {
        await refreshLivePreview();
      }
    }
  }

  /// Triggers server-side PDF compilation with current hydrated values
  Future<void> refreshLivePreview() async {
    if (_workspaceModel == null) return;

    _isCompilingPreview = true;
    _errorMessage = null;
    notifyListeners();

    try {
      // FIX 1: Route all preview-triggered save operations through saveChanges() to synchronize revision tokens
      if (_deltaValues.isNotEmpty) {
        final saveOk = await saveChanges(isAutoSave: false);
        if (!saveOk) {
          _errorMessage = saveErrorMessage ?? 'Live preview paused: draft save encountered conflict.';
          return;
        }
      }

      final preview = await _apiService.compileLivePreview(_workspaceModel!.orderId);
      _livePreviewModel = preview;
    } catch (e) {
      _errorMessage = 'Live preview compilation failed: $e';
    } finally {
      _isCompilingPreview = false;
      notifyListeners();
    }
  }

  /// Phase 8J: Applies a server-confirmed Document Intelligence value directly into
  /// workspace state WITHOUT enqueueing duplicate autosave writes or silently
  /// overwriting unsaved manual edits in [_deltaValues].
  ///
  /// Returns `true` when the active visible field value was updated, or `false`
  /// when a pending manual edit on the same field was preserved (the authoritative
  /// server revision and base model value are still synchronized).
  bool applyConfirmedDocIntelValue(String fieldKey, String confirmedValue, int serverRevision) {
    final model = _workspaceModel;
    if (model == null) return false;
    final upperKey = fieldKey.trim().toUpperCase();
    if (upperKey.isEmpty) return false;

    final nextRev = serverRevision > model.workspaceRevision ? serverRevision : model.workspaceRevision;
    final updatedModelValues = Map<String, String>.from(model.values);
    updatedModelValues[upperKey] = confirmedValue;

    _workspaceModel = model.copyWith(
      values: updatedModelValues,
      workspaceRevision: nextRev,
    );
    _autosaveQueue?.updateRevision(nextRev);

    final hasPendingManualEdit = _deltaValues.keys.any((k) => k.trim().toUpperCase() == upperKey);
    if (!hasPendingManualEdit) {
      _activeValues[upperKey] = confirmedValue;
      notifyListeners();
      return true;
    }

    // Preserve user's pending manual edit; never silently overwrite _deltaValues or _activeValues.
    notifyListeners();
    return false;
  }

  /// Updates an in-document input value directly with reactive dependency cascade
  /// and Value Normalization Engine integration.
  void updateValue(String key, String value, {bool notify = true}) {
    final upperKey = key.toUpperCase();

    // Phase 4B: Value Normalization Engine Validation & Normalization
    if (PlaceholderNormalizationRegistry.isAreaKey(upperKey) ||
        PlaceholderNormalizationRegistry.isRateKey(upperKey) ||
        PlaceholderNormalizationRegistry.isPercentageKey(upperKey) ||
        upperKey == 'GOVERNMENT_VALUE' ||
        upperKey == 'COMPOSITE_GOVERNMENT_RATE') {

      final numericVal = ValueNormalizationEngine.tryNormalize(upperKey, value);
      if (numericVal == null) {
        // Validation Rule: Reject when no numeric value exists.
        // No silent conversion to zero. Do NOT recalculate. Do NOT overwrite values.
        _validationError = ValueNormalizationEngine.validationErrorMsg;
        notifyListeners();
        return;
      }

      // Input is valid: clear any prior validation error
      _validationError = null;

      final dual = ValueNormalizationEngine.createDualValueResult(upperKey, value);
      dual.valuesToStore.forEach((k, v) {
        _activeValues[k] = v;
        _deltaValues[k] = v;
      });
      _isDirty = true;

      // Propagate authoritative area (STANDARD_SQFT) to calculation models
      if (PlaceholderNormalizationRegistry.isAreaKey(upperKey)) {
        ensureCompositeMainUnit();
        for (final item in _compositeItems) {
          if (item.itemCategory.toUpperCase() == 'MAIN_UNIT') {
            item.quantity = dual.standardSqftValue;
            item.enteredUnit = dual.detectedUnit;
            break;
          }
        }
        for (final land in _landItems) {
          land.standardAreaSqft = dual.standardSqftValue;
          land.enteredUnit = dual.detectedUnit;
          land.enteredArea = dual.numericValue;
        }

        // Publish runtime field values as required by Fix 3
        final stdSqftStr = ValueNormalizationEngine.formatNormalizedString(dual.standardSqftValue);
        _activeValues['SALEABLE_AREA'] = stdSqftStr;
        _deltaValues['SALEABLE_AREA'] = stdSqftStr;
        _activeValues['SALEABLE_AREA_RAW'] = value;
        _deltaValues['SALEABLE_AREA_RAW'] = value;
        _activeValues['SALEABLE_AREA_NUMERIC'] = ValueNormalizationEngine.formatNormalizedString(dual.numericValue);
        _deltaValues['SALEABLE_AREA_NUMERIC'] = _activeValues['SALEABLE_AREA_NUMERIC']!;
        _activeValues['SALEABLE_AREA_UNIT'] = dual.detectedUnit;
        _deltaValues['SALEABLE_AREA_UNIT'] = dual.detectedUnit;
        _activeValues['SALEABLE_AREA_STANDARD_SQFT'] = stdSqftStr;
        _deltaValues['SALEABLE_AREA_STANDARD_SQFT'] = stdSqftStr;

        recalculateValuation();
        return;
      } else if (PlaceholderNormalizationRegistry.isRateKey(upperKey)) {
        ensureCompositeMainUnit();
        for (final item in _compositeItems) {
          if (item.itemCategory.toUpperCase() == 'MAIN_UNIT') {
            item.rate = dual.numericValue;
            break;
          }
        }

        // Publish runtime field values as required by Fix 3
        final rateNumStr = ValueNormalizationEngine.formatNormalizedString(dual.numericValue);
        _activeValues['MARKET_RATE_FLAT'] = rateNumStr;
        _deltaValues['MARKET_RATE_FLAT'] = rateNumStr;
        _activeValues['SALEABLE_RATE'] = rateNumStr;
        _deltaValues['SALEABLE_RATE'] = rateNumStr;
        _activeValues['MARKET_RATE_FLAT_RAW'] = value;
        _deltaValues['MARKET_RATE_FLAT_RAW'] = value;
        _activeValues['SALEABLE_RATE_RAW'] = value;
        _deltaValues['SALEABLE_RATE_RAW'] = value;
        _activeValues['MARKET_RATE_FLAT_NUMERIC'] = rateNumStr;
        _deltaValues['MARKET_RATE_FLAT_NUMERIC'] = rateNumStr;

        recalculateValuation();
        return;
      } else if (upperKey == 'GOVERNMENT_RATE' || upperKey == 'GUIDELINE_RATE' || upperKey == 'CIRCLE_RATE') {
        if (_valuationData != null) {
          setGovernmentRate(dual.numericValue);
          return;
        }
      } else if (upperKey == 'GOVERNMENT_VALUE' || upperKey == 'TOTAL_GOVERNMENT_VALUE' || upperKey == 'GUIDELINE_VALUE') {
        if (_valuationData != null) {
          if (dual.numericValue > 0 && dual.numericValue <= 500000 && _landItems.isNotEmpty) {
            setGovernmentRate(dual.numericValue);
          } else {
            setGovernmentValue(dual.numericValue);
          }
          return;
        }
      } else if (upperKey == 'COMPOSITE_GOVERNMENT_RATE') {
        if (_valuationData != null) {
          _valuationData!.compositeGovernmentRate = dual.numericValue;
          recalculateValuation();
          return;
        }
      } else if (PlaceholderNormalizationRegistry.isPercentageKey(upperKey)) {
        if (_valuationData != null) {
          if (upperKey.contains('REALIZABLE')) {
            _valuationData!.realizablePercentage = dual.numericValue;
          } else if (upperKey.contains('DISTRESS')) {
            _valuationData!.distressSalePercentage = dual.numericValue;
          }
          recalculateValuation();
          return;
        }
      }
    } else if (upperKey == 'COMPOSITE_CONSTRUCTION_COST' ||
        upperKey == 'CONSTRUCTION_COST' ||
        upperKey == 'CONSTRUCTION_RATE' ||
        upperKey == 'COMPOSITE_CONSTRUCTION_RATE') {
      final cost = ValueNormalizationEngine.tryNormalize(upperKey, value) ??
          (double.tryParse(value.replaceAll('₹', '').replaceAll(',', '').trim()) ?? 2000.0);
      final costStr = cost.toString();
      _activeValues['COMPOSITE_CONSTRUCTION_COST'] = costStr;
      _deltaValues['COMPOSITE_CONSTRUCTION_COST'] = costStr;
      _activeValues['CONSTRUCTION_COST'] = costStr;
      _deltaValues['CONSTRUCTION_COST'] = costStr;
      ensureCompositeMainUnit();
      setCompositeConstructionCost(cost);
      return;
    } else if (upperKey == 'COMPOSITE_BUILDING_AGE') {
      final clean = value.replaceAll(RegExp(r'[^0-9.]'), '').trim();
      final age = double.tryParse(clean) ?? 0.0;
      _activeValues['COMPOSITE_BUILDING_AGE'] = clean;
      _deltaValues['COMPOSITE_BUILDING_AGE'] = clean;
      ensureCompositeMainUnit();
      for (final item in _compositeItems) {
        if (item.itemCategory.toUpperCase() == 'MAIN_UNIT') {
          item.buildingAge = age;
        }
      }
      if (_valuationData != null) {
        _valuationData!.compositeBuildingAge = age;
      }
      recalculateValuation();
      return;
    } else if (upperKey == 'COMPOSITE_BUILDING_TOTAL_LIFE' ||
        upperKey == 'USEFUL_LIFE' ||
        upperKey == 'BUILDING_USEFUL_LIFE' ||
        upperKey == 'TOTAL_LIFE' ||
        upperKey == 'BUILDING_TOTAL_LIFE') {
      final clean = value.replaceAll(RegExp(r'[^0-9.]'), '').trim();
      final life = double.tryParse(clean) ?? 60.0;
      _activeValues['COMPOSITE_BUILDING_TOTAL_LIFE'] = clean;
      _deltaValues['COMPOSITE_BUILDING_TOTAL_LIFE'] = clean;
      _activeValues['USEFUL_LIFE'] = clean;
      _deltaValues['USEFUL_LIFE'] = clean;
      ensureCompositeMainUnit();
      for (final item in _compositeItems) {
        if (item.itemCategory.toUpperCase() == 'MAIN_UNIT') {
          item.totalLife = life;
        }
      }
      if (_valuationData != null) {
        _valuationData!.compositeBuildingTotalLife = life;
      }
      recalculateValuation();
      return;
    } else {
      if (_activeValues[upperKey] != value) {
        _activeValues[upperKey] = value;
        _deltaValues[upperKey] = value;
        if (upperKey == 'IMG_COVER_PAGE' || upperKey == 'IMG_FRONT_PAGE' || upperKey == 'COVER_IMAGE') {
          _activeValues['IMG_COVER_PAGE'] = value;
          _deltaValues['IMG_COVER_PAGE'] = value;
          _activeValues['IMG_FRONT_PAGE'] = value;
          _deltaValues['IMG_FRONT_PAGE'] = value;
          _activeValues['COVER_IMAGE'] = value;
          _deltaValues['COVER_IMAGE'] = value;
        }
        _isDirty = true;
        _validationError = null;

        // LIVE DYNAMIC RECALCULATION: Recalculate dependent CALC fields immediately
        _recalculateFormulas(notify: false);

        // SPRINT 6 EMERGENCY HOTFIX: Zero Data Loss write-through
        _persistLocalDraft();

        if (notify) {
          notifyListeners();
        }
      }
    }
  }

  void notifyChanges() {
    notifyListeners();
  }

  /// Discovers all <<CALC:...>> formula placeholders across workspace DOM and active values.
  Set<String> _getAllFormulaKeys() {
    final formulaKeys = <String>{};
    if (_workspaceVm != null) {
      for (final pk in _workspaceVm!.placeholderSummaries.keys) {
        if (NumericFormulaEngine.isFormulaCalcKey(pk)) {
          formulaKeys.add(pk.toUpperCase().trim());
        }
      }
      for (final section in _workspaceVm!.sections) {
        for (final bk in section.boundKeys) {
          if (NumericFormulaEngine.isFormulaCalcKey(bk)) {
            formulaKeys.add(bk.toUpperCase().trim());
          }
        }
      }
    }
    for (final k in _activeValues.keys) {
      if (NumericFormulaEngine.isFormulaCalcKey(k)) {
        formulaKeys.add(k.toUpperCase().trim());
      }
    }
    return formulaKeys;
  }

  /// LIVE DYNAMIC RECALCULATION ENGINE
  /// Evaluates all CALC fields without manual refresh or regenerate button.
  void _recalculateFormulas({bool notify = true}) {
    final formulaKeys = _getAllFormulaKeys();
    if (formulaKeys.isEmpty) return;

    final formulaMap = <String, String>{};
    for (final fKey in formulaKeys) {
      final expr = NumericFormulaEngine.extractFormulaExpression(fKey);
      formulaMap[fKey] = expr;
    }

    final cycleError = NumericFormulaEngine.detectCircularDependencies(formulaMap);

    bool changed = false;
    for (final fKey in formulaKeys) {
      final expr = formulaMap[fKey]!;
      String calcResultStr;
      if (cycleError != null) {
        calcResultStr = '[Error: $cycleError]';
      } else {
        final evalResult = NumericFormulaEngine.evaluate(expr, _activeValues);
        if (evalResult.isValid) {
          if (evalResult.allInputsUntouched) {
            calcResultStr = '';
          } else {
            final roundedVal = NumericFormulaEngine.applyRoundingGovernance(fKey, evalResult.value ?? 0.0);
            calcResultStr = NumericFormulaEngine.formatResult(roundedVal);
          }
        } else {
          calcResultStr = '[Error: ${evalResult.errorMessage}]';
        }
      }

      if (_activeValues[fKey] != calcResultStr) {
        _activeValues[fKey] = calcResultStr;
        _deltaValues[fKey] = calcResultStr;
        changed = true;
      }
    }

    if (changed && notify) {
      notifyListeners();
    }
  }

  String getValue(String key) {
    final upper = key.toUpperCase();
    if (upper == 'IMG_COVER_PAGE' || upper == 'IMG_FRONT_PAGE' || upper == 'COVER_IMAGE') {
      final img = _activeValues['IMG_COVER_PAGE'] ?? _activeValues['IMG_FRONT_PAGE'] ?? _activeValues['COVER_IMAGE'];
      if (img != null && img.isNotEmpty) return img;
    }
    if (upper == 'SALEABLE_RATE' || upper == 'MARKET_RATE_FLAT') {
      final rate = _activeValues['SALEABLE_RATE'] ?? _activeValues['MARKET_RATE_FLAT'] ?? _activeValues['MARKET_RATE_FLAT_NUMERIC'];
      if (rate != null && rate.isNotEmpty) return rate;
    }
    if (NumericFormulaEngine.isFormulaCalcKey(upper)) {
      final cached = _activeValues[upper] ?? _activeValues[key];
      if (cached != null && cached.isNotEmpty) return cached;
      final expr = NumericFormulaEngine.extractFormulaExpression(upper);
      final res = NumericFormulaEngine.evaluate(expr, _activeValues);
      if (!res.isValid) return '[Error: ${res.errorMessage}]';
      if (res.allInputsUntouched) return '';
      final roundedVal = NumericFormulaEngine.applyRoundingGovernance(upper, res.value ?? 0.0);
      return NumericFormulaEngine.formatResult(roundedVal);
    }
    return _activeValues[key.toUpperCase()] ?? _activeValues[key.toLowerCase()] ?? _activeValues[key] ?? '';
  }

  void ensureCompositeMainUnit() {
    final orderId = _workspaceModel?.orderId ?? 0;
    final areaStr = _activeValues['SALEABLE_AREA_STANDARD_SQFT'] ?? _activeValues['SALEABLE_AREA_NUMERIC'] ?? _activeValues['SALEABLE_AREA'] ?? '1000';
    final area = ValueNormalizationEngine.extractNumericValue(areaStr);
    final rateStr = _activeValues['SALEABLE_RATE'] ?? _activeValues['MARKET_RATE_FLAT_NUMERIC'] ?? _activeValues['MARKET_RATE_FLAT'] ?? '0';
    final rate = double.tryParse(rateStr.replaceAll(',', '').trim()) ?? 0.0;
    final costStr = _activeValues['COMPOSITE_CONSTRUCTION_COST'] ?? '2000';
    final cost = double.tryParse(costStr.replaceAll(',', '').trim()) ?? 2000.0;
    final ageStr = _activeValues['COMPOSITE_BUILDING_AGE'] ?? '0';
    final age = double.tryParse(ageStr.replaceAll(RegExp(r'[^0-9.]'), '').trim()) ?? 0.0;
    final lifeStr = _activeValues['COMPOSITE_BUILDING_TOTAL_LIFE'] ?? '60';
    final life = double.tryParse(lifeStr.replaceAll(RegExp(r'[^0-9.]'), '').trim()) ?? 60.0;

    if (_compositeItems.isEmpty) {
      _compositeItems.add(ValuationCompositeItemModel(
        orderId: orderId,
        itemCategory: 'MAIN_UNIT',
        description: _activeValues['PROPERTY_SUB_TYPE'] ?? _activeValues['PROPERTY_TYPE'] ?? 'Main Unit',
        enteredUnit: _activeValues['SALEABLE_AREA_UNIT'] ?? 'Sq.Ft',
        quantity: area,
        rate: rate,
        constructionCost: cost,
        buildingAge: age,
        totalLife: life,
        sortOrder: 0,
      ));
      _compositeItems.add(ValuationCompositeItemModel(
        orderId: orderId,
        itemCategory: 'INTERIOR_WORK',
        description: 'Interior Works & Improvements',
        enteredUnit: 'LS',
        quantity: 1.0,
        rate: 0.0,
        amount: 0.0,
        depreciationMode: 'DIRECT_AMOUNT',
        depreciationAmount: 0.0,
        isInsurable: true,
        sortOrder: 1,
      ));
      _compositeItems.add(ValuationCompositeItemModel(
        orderId: orderId,
        itemCategory: 'PARKING',
        description: 'Car Parking',
        enteredUnit: 'Slot',
        quantity: 1.0,
        rate: 0.0,
        amount: 0.0,
        depreciationAmount: 0.0,
        isInsurable: false,
        sortOrder: 2,
      ));
      return;
    }

    final existingIdx = _compositeItems.indexWhere((i) => i.itemCategory.toUpperCase() == 'MAIN_UNIT');
    if (existingIdx >= 0) {
      final item = _compositeItems[existingIdx];
      if (_activeValues.containsKey('SALEABLE_AREA_STANDARD_SQFT') || _activeValues.containsKey('SALEABLE_AREA_NUMERIC') || _activeValues.containsKey('SALEABLE_AREA')) {
        // area is already parsedArea ?? fallback, so use it directly
        if (area > 0) {
          item.quantity = area;
        }
        if (_activeValues.containsKey('SALEABLE_AREA_UNIT')) {
          item.enteredUnit = _activeValues['SALEABLE_AREA_UNIT']!;
        }
      }
      if (_activeValues.containsKey('SALEABLE_RATE') || _activeValues.containsKey('MARKET_RATE_FLAT_NUMERIC') || _activeValues.containsKey('MARKET_RATE_FLAT')) {
        item.rate = rate;
      }
      if (cost > 0) item.constructionCost = cost;
      if (_activeValues.containsKey('COMPOSITE_BUILDING_AGE')) item.buildingAge = age;
      if (_activeValues.containsKey('COMPOSITE_BUILDING_TOTAL_LIFE') && life > 0) item.totalLife = life;
    } else {
      final mainUnit = ValuationCompositeItemModel(
        orderId: orderId,
        itemCategory: 'MAIN_UNIT',
        description: _activeValues['PROPERTY_SUB_TYPE'] ?? _activeValues['PROPERTY_TYPE'] ?? 'Main Unit',
        enteredUnit: _activeValues['SALEABLE_AREA_UNIT'] ?? 'Sq.Ft',
        quantity: area,
        rate: rate,
        constructionCost: cost,
        buildingAge: age,
        totalLife: life,
        sortOrder: 0,
      );
      _compositeItems.insert(0, mainUnit);
    }
  }

  void updateValuesFromValuation(Map<String, String> newPlaceholders) {
    _activeValues.addAll(newPlaceholders);
    _deltaValues.addAll(newPlaceholders);
    _isDirty = true;
    _persistLocalDraft();
    if (_workspaceModel?.documentDom != null) {
      _workspaceVm = DocumentWorkspaceVm.fromDocumentDom(_workspaceModel!.documentDom!, _activeValues);
    }
    notifyListeners();
  }

  /// SPRINT 6 EMERGENCY HOTFIX & FIX 6: Zero Data Loss local draft persistence with revision
  void _persistLocalDraft() {
    final orderId = _workspaceModel?.orderId;
    if (orderId != null && orderId > 0 && _deltaValues.isNotEmpty) {
      final draft = WorkspaceDraftModel(
        orderId: orderId,
        revision: _workspaceModel?.workspaceRevision ?? 1,
        sourceSession: '${sessionId}_$tabSessionId',
        savedAt: DateTime.now(),
        deltaValues: Map.unmodifiable(_deltaValues),
        fullSnapshot: Map.unmodifiable(_activeValues),
      );
      IndexedDbDraftService.instance.saveDraft(draft);

      TokenStorage.saveDraftToStorage(
        orderId,
        _deltaValues,
        workspaceRevision: _workspaceModel?.workspaceRevision,
      );
      _saveState = SaveState.dirtyLocal;
    }
  }

  /// Direct entry point for user input fields
  void updateInputValue(String key, String value) {
    updateValue(key, value);
  }

  Completer<bool>? _saveMutex;

  /// Saves changed delta values to backend with a single shared save mutex & revision sync
  Future<bool> saveChanges({bool isAutoSave = false}) async {
    // 1. Shared save mutex: serialize all save attempts so autosave & manual save never race
    if (_saveMutex != null) {
      if (isAutoSave) return false;
      return await _saveMutex!.future;
    }

    // Wait for any in-flight WorkspaceAutosaveQueue flush to complete and update revision/deltas
    if (_autosaveQueue != null && _autosaveQueue!.isFlushing) {
      await _autosaveQueue!.waitForInFlight();
    }

    // Cancel any pending debounce flush so it cannot fire concurrently
    _autosaveQueue?.cancelPendingDebounce();

    // Re-entrancy protection - only one save may execute at a time
    if (_isSaving || _isAutoSaving || _saveMutex != null) {
      return false;
    }

    if (_workspaceModel == null || _deltaValues.isEmpty) {
      _isDirty = false;
      _saveState = SaveState.saved;
      saveErrorMessage = null;
      notifyListeners();
      return true;
    }

    // Never save if locked, session taken over, or revision conflict detected
    if (isReadOnly) {
      return false;
    }

    final mutex = Completer<bool>();
    _saveMutex = mutex;
    _saveState = SaveState.saving;
    if (isAutoSave) {
      _isAutoSaving = true;
    } else {
      _isSaving = true;
    }
    notifyListeners();

    bool outcome = false;
    try {
      final deltaToSave = Map<String, String>.from(_deltaValues);
      final saveResult = await _apiService.saveDocumentValues(
        _workspaceModel!.orderId,
        deltaToSave,
        workspaceRevision: _workspaceModel?.workspaceRevision,
      );

      if (saveResult != null && saveResult['status'] == 'SAVED') {
        final newRevStr = saveResult['workspaceRevision']?.toString();
        final newRev = int.tryParse(newRevStr ?? '') ?? (_workspaceModel!.workspaceRevision + 1);
        _workspaceModel = _workspaceModel!.copyWith(workspaceRevision: newRev);
        _autosaveQueue?.updateRevision(newRev);
        _autosaveQueue?.clearPendingKeys(deltaToSave.keys);
        hasRevisionConflict = false;

        deltaToSave.forEach((k, _) {
          if (_deltaValues[k] == deltaToSave[k]) {
            _deltaValues.remove(k);
          }
        });
        _isDirty = _deltaValues.isNotEmpty;
        _lastSavedAt = DateTime.now();
        if (_deltaValues.isEmpty) {
          TokenStorage.clearDraftFromStorage(_workspaceModel!.orderId);
          IndexedDbDraftService.instance.deleteDraft(_workspaceModel!.orderId);
          _saveState = SaveState.saved;
          saveErrorMessage = null;
          _errorMessage = null;
        } else {
          _persistLocalDraft();
        }
        outcome = true;
        return true;
      } else {
        _saveState = SaveState.error;
        saveErrorMessage = 'Save failed. Session expired or network unavailable. Your edits are preserved locally.';
        _errorMessage = saveErrorMessage;
        _persistLocalDraft();
        return false;
      }
    } on DioException catch (dioErr) {
      if (dioErr.response?.statusCode == 409) {
        hasRevisionConflict = true;
        _saveState = SaveState.error;
        saveErrorMessage = 'Revision conflict detected. Your changes are preserved locally. Click Refresh & Retry.';
        _errorMessage = saveErrorMessage;
        _autoSaveTimer?.cancel();
        _persistLocalDraft();
        notifyListeners();
        return false;
      } else if (dioErr.response?.statusCode == 403) {
        invalidationNotice = 'Order is locked or assigned elsewhere.';
        _saveState = SaveState.error;
        saveErrorMessage = 'Order access restricted or locked.';
        _errorMessage = saveErrorMessage;
        _autoSaveTimer?.cancel();
        _persistLocalDraft();
        notifyListeners();
        return false;
      } else if (dioErr.response?.statusCode == 401) {
        _saveState = SaveState.error;
        saveErrorMessage = 'Session expired — re-authentication required. Your edits are preserved locally.';
        _errorMessage = saveErrorMessage;
        _persistLocalDraft();
        return false;
      }
      _saveState = SaveState.error;
      saveErrorMessage = 'Save failed. Your edits are preserved locally.';
      _errorMessage = saveErrorMessage;
      _persistLocalDraft();
      return false;
    } catch (e) {
      _saveState = SaveState.error;
      saveErrorMessage = 'Save failed. Your edits are preserved locally.';
      _errorMessage = saveErrorMessage;
      _persistLocalDraft();
      return false;
    } finally {
      _isSaving = false;
      _isAutoSaving = false;
      if (!mutex.isCompleted) mutex.complete(outcome);
      _saveMutex = null;
      notifyListeners();
    }
  }

  /// Recovery flow: reload latest workspace revision, replay locally preserved draft, and retry save
  Future<bool> syncLatestRevisionAndRetrySave() async {
    if (_workspaceModel == null) return false;
    final orderId = _workspaceModel!.orderId;

    final pendingDeltas = Map<String, String>.from(_deltaValues);
    if (pendingDeltas.isEmpty) {
      final idbDraft = await IndexedDbDraftService.instance.getDraft(orderId);
      if (idbDraft != null && idbDraft.deltaValues.isNotEmpty) {
        pendingDeltas.addAll(idbDraft.deltaValues);
      } else {
        final stored = TokenStorage.loadDraftFromStorage(orderId);
        if (stored != null && stored.isNotEmpty) {
          pendingDeltas.addAll(stored);
        }
      }
    }

    hasRevisionConflict = false;
    _isReadOnly = false;
    saveErrorMessage = null;
    _errorMessage = null;

    await loadWorkspace(orderId);

    if (pendingDeltas.isNotEmpty) {
      _activeValues.addAll(pendingDeltas);
      _deltaValues.addAll(pendingDeltas);
      _isDirty = true;
      _persistLocalDraft();
      if (_workspaceModel?.documentDom != null) {
        _workspaceVm = DocumentWorkspaceVm.fromDocumentDom(_workspaceModel!.documentDom!, _activeValues);
      }
      notifyListeners();
    }

    initAutoSave();
    if (_deltaValues.isNotEmpty) {
      return await saveChanges(isAutoSave: false);
    }
    return true;
  }

  /// Submits order to SPA Review (PA Action)
  Future<bool> submitToSpa() async {
    if (_workspaceModel == null) return false;

    _isSubmitting = true;
    notifyListeners();

    try {
      if (_deltaValues.isNotEmpty) {
        final saved = await saveChanges(isAutoSave: false);
        if (!saved) {
          _errorMessage = saveErrorMessage ?? 'Failed to save pending changes before submitting to SPA.';
          return false;
        }
      }

      final success = await _apiService.submitToSpa(_workspaceModel!.orderId);
      if (success) {
        _workspaceModel = _workspaceModel!.copyWith(status: 'SPA_GATE');
        return true;
      }
      return false;
    } catch (e) {
      _errorMessage = 'Failed to submit to SPA: $e';
      return false;
    } finally {
      _isSubmitting = false;
      notifyListeners();
    }
  }

  /// Approves report and triggers DOCX report compilation (Word-First SPA Action)
  Future<bool> spaApprove(double finalValue) async {
    if (_workspaceModel == null) return false;

    _errorMessage = null;
    _compileStatusMessage = 'Compiling Word document...';
    _isSubmitting = true;
    notifyListeners();

    try {
      final modifiedValues = _deltaValues.isNotEmpty ? Map<String, String>.from(_deltaValues) : null;
      final result = await _apiService.spaApprove(
        _workspaceModel!.orderId,
        finalValue: finalValue,
        modifiedValues: modifiedValues,
      );

      // If backend returns HTTP 200 (status: SPA_CONFIRMED)
      if (result['status'] == 'SPA_CONFIRMED') {
        _errorMessage = null;
        _deltaValues.clear();
        _isDirty = false;
        TokenStorage.clearDraftFromStorage(_workspaceModel!.orderId);
        IndexedDbDraftService.instance.deleteDraft(_workspaceModel!.orderId);
        _workspaceModel = _workspaceModel!.copyWith(status: 'SPA_CONFIRMED');

        // Immediately refresh workspace, order state, documents & preview
        try {
          await loadWorkspace(_workspaceModel!.orderId);
        } catch (_) {
          // Status is already confirmed locally and on server
        }
        _errorMessage = null;
        return true;
      }

      _errorMessage = 'Unexpected approval status: ${result['status']}';
      return false;
    } catch (e) {
      _errorMessage = ApiService.getErrorMessage(e);
      return false;
    } finally {
      _compileStatusMessage = null;
      _isSubmitting = false;
      notifyListeners();
    }
  }

  bool _isGeneratingPdf = false;
  bool get isGeneratingPdf => _isGeneratingPdf;

  /// Generates PDF on-demand as a completely separate action after approval
  Future<bool> generatePdfOnDemand() async {
    if (_workspaceModel == null) return false;

    _errorMessage = null;
    _isGeneratingPdf = true;
    notifyListeners();

    try {
      await _apiService.generatePdf(_workspaceModel!.orderId);
      _errorMessage = null;
      // Reload workspace to pull newly saved PDF document and updated snapshot
      try {
        await loadWorkspace(_workspaceModel!.orderId);
      } catch (_) {}
      return true;
    } catch (e) {
      _errorMessage = ApiService.getErrorMessage(e);
      return false;
    } finally {
      _isGeneratingPdf = false;
      notifyListeners();
    }
  }

  // Zoom Controls: 50%, 75%, 100%, 125%, 150%, 200%
  void zoomIn() {
    if (canZoomIn) {
      _zoomIndex++;
      notifyListeners();
    }
  }

  void zoomOut() {
    if (canZoomOut) {
      _zoomIndex--;
      notifyListeners();
    }
  }

  void resetZoom() {
    _zoomIndex = 2; // 100%
    notifyListeners();
  }

  void setHoveredKey(String? key) {
    if (_hoveredKey != key) {
      _hoveredKey = key;
      notifyListeners();
    }
  }

  void setFocusedKey(String? key) {
    if (_focusedKey != key) {
      _focusedKey = key;
      notifyListeners();
    }
  }
}
