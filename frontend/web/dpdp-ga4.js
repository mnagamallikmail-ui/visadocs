/* DPDP Act 2023 Statutory Consent-First Telemetry Controller (shared) */
window.__PROVALUER_GA4_ID__ = 'G-94DDGM6XDW';
// 1. Mandatory Default: Telemetry permanently disabled until affirmative consent
window['ga-disable-G-94DDGM6XDW'] = true;
window.__GA4_INITIALIZED__ = false;
window.dataLayer = window.dataLayer || [];
function gtag(){dataLayer.push(arguments);}

// Safe localStorage helpers (never throw in restricted/private browsing contexts)
function _pvGetConsent(key) {
  try {
    return window.localStorage ? window.localStorage.getItem(key) : null;
  } catch (_) {
    return null;
  }
}
function _pvSetConsent(key, value) {
  try {
    if (window.localStorage) {
      window.localStorage.setItem(key, value);
    }
  } catch (_) {}
}

// Helper: Determine if user is registered or identified as a minor (<18)
window.isMinorUser = function() {
  return _pvGetConsent('dpdp_is_minor') === 'true' ||
         _pvGetConsent('dpdp_analytics_consent') === 'minor_blocked';
};

// 3. Explicit Consent Gate: Only initialize GA4 when affirmative consent is verified
window.initializeGoogleAnalyticsIfConsented = function() {
  // 5. Section 9 Mandate: Minors (<18) must NEVER have analytics enabled
  if (window.isMinorUser()) {
    window['ga-disable-G-94DDGM6XDW'] = true;
    window.__GA4_INITIALIZED__ = false;
    console.log('[DPDP Section 9] Applicant is a minor (<18). Telemetry permanently disabled.');
    return;
  }

  var consent = _pvGetConsent('dpdp_analytics_consent');
  if (consent === 'granted') {
    window['ga-disable-G-94DDGM6XDW'] = false;
    if (!window.__GA4_INITIALIZED__) {
      gtag('js', new Date());
      gtag('config', window.__PROVALUER_GA4_ID__, {
        'anonymize_ip': true,
        'restricted_data_processing': true
      });
      // Dynamically load the Google Tag Manager library ONLY after explicit consent
      if (!document.getElementById('gtag-lib')) {
        var script = document.createElement('script');
        script.id = 'gtag-lib';
        script.async = true;
        script.src = 'https://www.googletagmanager.com/gtag/js?id=' + window.__PROVALUER_GA4_ID__;
        document.head.appendChild(script);
      }
      window.__GA4_INITIALIZED__ = true;
      console.log('[DPDP Act 2023] Statutory analytics consent granted. GA4 initialized.');
    }
  } else {
    window['ga-disable-G-94DDGM6XDW'] = true;
    window.__GA4_INITIALIZED__ = false;
  }
};

// 4. Consent Withdrawal Handler: Immediately kills all active and future telemetry
window.withdrawAnalyticsConsent = function() {
  _pvSetConsent('dpdp_analytics_consent', 'rejected');
  window['ga-disable-G-94DDGM6XDW'] = true;
  window.__GA4_INITIALIZED__ = false;
  console.log('[DPDP Act 2023] Statutory analytics consent withdrawn. Telemetry halted.');
};

// 5. Minor Workflow Enforcer: Permanent lockout for minors (<18)
window.markAsMinorApplicant = function() {
  _pvSetConsent('dpdp_is_minor', 'true');
  _pvSetConsent('dpdp_analytics_consent', 'minor_blocked');
  window['ga-disable-G-94DDGM6XDW'] = true;
  window.__GA4_INITIALIZED__ = false;
  console.log('[DPDP Section 9] Minor applicant registered. Telemetry killed.');
};

// Global Bridge for Flutter Web & Static Guide Telemetry
window.proValuerTrackEvent = function(eventName, params) {
  if (window['ga-disable-G-94DDGM6XDW'] === true || !window.__GA4_INITIALIZED__) {
    return; // Suppressed until explicit consent
  }
  if (typeof gtag === 'function') {
    params = params || {};
    params.timestamp = params.timestamp || new Date().toISOString();
    params.page_url = params.page_url || window.location.href;
    gtag('event', eventName, params);
    console.log('[GA4 Production Event Tracked]', eventName, params);
  }
};

window.proValuerTrackPageView = function(pagePath, pageTitle) {
  if (window['ga-disable-G-94DDGM6XDW'] === true || !window.__GA4_INITIALIZED__) {
    return; // Suppressed until explicit consent
  }
  if (typeof gtag === 'function') {
    var params = {
      page_path: pagePath,
      page_title: pageTitle || document.title,
      page_location: window.location.href,
      timestamp: new Date().toISOString()
    };
    gtag('event', 'page_view', params);
    console.log('[GA4 Production PageView Tracked]', params);
  }
};

// On initial page load: only initialize if previously granted
window.initializeGoogleAnalyticsIfConsented();
