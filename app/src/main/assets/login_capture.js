// Injected at document start on https://*.xbox.com inside LoginActivity.
// Captures the tokens the xbox.com web app obtains, so the native client can reuse them:
//  - MSAL token endpoint responses (refresh_token, client_id, scope)
//  - XSTS responses (relying party + token)
//  - xCloud /v2/login/user responses (gsToken + regions)
(function () {
  if (window.__xboxTvLoginCapture) return;
  window.__xboxTvLoginCapture = true;
  var bridge = window.XboxTvAuth;
  if (!bridge) return;

  // Renewal mode (set by LoginActivity): refresh tokens issued to this SPA expire after 24h and
  // rotating them does not extend that. Drop the cached refresh/access tokens before MSAL.js
  // starts, so it falls back to a silent sign-in (hidden iframe + login.live.com session cookie)
  // and issues a brand new 24h refresh token. Done once per page session, top window only.
  function dropCachedTokens() {
    try {
      if (!window.__xboxTvRenew || window.top !== window) return;
      if (sessionStorage.getItem('__xboxTvRenewDone')) return;
      sessionStorage.setItem('__xboxTvRenewDone', '1');
      var ls = window.localStorage, dropped = 0;
      for (var i = ls.length - 1; i >= 0; i--) {
        var key = ls.key(i);
        if (!key || key.indexOf('msal.token.keys.') !== 0) continue;
        var idx = JSON.parse(ls.getItem(key) || '{}');
        ['refreshToken', 'accessToken'].forEach(function (kind) {
          (idx[kind] || []).forEach(function (k) { ls.removeItem(k); dropped++; });
          idx[kind] = [];
        });
        ls.setItem(key, JSON.stringify(idx));
      }
      // Older MSAL versions without the key index: entries are keyed by their credential type.
      for (var j = ls.length - 1; j >= 0; j--) {
        var k2 = ls.key(j);
        if (k2 && /-(refreshtoken|accesstoken)-/i.test(k2)) { ls.removeItem(k2); dropped++; }
      }
      // The web app also caches its Xbox (XSTS) tokens in localStorage "Auth.User.*" and in
      // XBXXtk* cookies; while those are valid it never asks MSAL.js, so no renewal happens.
      for (var u = ls.length - 1; u >= 0; u--) {
        var k3 = ls.key(u);
        if (k3 && k3.indexOf('Auth.User.') === 0) { ls.removeItem(k3); dropped++; }
      }
      var exp = '=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/';
      document.cookie.split(';').forEach(function (c) {
        var name = c.split('=')[0].trim();
        if (name.indexOf('XBXXtk') !== 0 && name !== 'xbl_pa') return;
        ['', '; domain=.xbox.com', '; domain=' + location.hostname, '; domain=.' + location.hostname]
          .forEach(function (d) { document.cookie = name + exp + d; });
        dropped++;
      });
      console.log('[xboxtv] renew: dropped ' + dropped + ' cached tokens');
    } catch (e) {}
  }
  dropCachedTokens();

  // MSAL.js keeps its cache in localStorage (msal.token.keys.<clientId> -> entries).
  // Report the refresh token as soon as it exists (after sign-in or from a previous session).
  var lastReported = '';
  function scanMsalCache() {
    try {
      var ls = window.localStorage;
      for (var i = 0; i < ls.length; i++) {
        var key = ls.key(i);
        if (!key || key.indexOf('msal.token.keys.') !== 0) continue;
        var clientId = key.substring('msal.token.keys.'.length);
        var idx = JSON.parse(ls.getItem(key) || '{}');
        var rtKeys = idx.refreshToken || [];
        for (var j = 0; j < rtKeys.length; j++) {
          var entry = JSON.parse(ls.getItem(rtKeys[j]) || 'null');
          if (!entry || !entry.secret) continue;
          var realm = (entry.homeAccountId || '').split('.')[1] || 'consumers';
          if (entry.secret === lastReported) return;
          lastReported = entry.secret;
          bridge.onMsalCache(clientId, entry.secret, entry.environment || 'login.windows.net', realm, location.origin);
          return;
        }
      }
    } catch (e) {}
  }
  setInterval(scanMsalCache, 1500);
  scanMsalCache();

  function bodyToString(body) {
    if (body == null) return '';
    if (typeof body === 'string') return body;
    try { if (body instanceof URLSearchParams) return body.toString(); } catch (e) {}
    try { return JSON.stringify(body); } catch (e) {}
    return '';
  }

  function classify(url) {
    if (/oauth2\/v2\.0\/token|oauth20_token\.srf|\/oauth2\/token/i.test(url)) return 'msal';
    if (/xsts\.auth\.xboxlive\.com\/xsts\/authorize/i.test(url)) return 'xsts';
    if (/gssv-play-prod\.xboxlive\.com\/v2\/login\/user/i.test(url)) return 'gssv';
    if (/user\.auth\.xboxlive\.com\/user\/authenticate/i.test(url)) return 'user';
    return null;
  }

  function report(kind, url, reqBody, respText) {
    try { bridge.onCapture(kind, url, reqBody || '', respText || '', location.origin); } catch (e) {}
  }

  var nativeFetch = window.fetch;
  if (typeof nativeFetch === 'function') {
    window.fetch = function (input, init) {
      var url = typeof input === 'string' ? input : (input && input.url) || '';
      var kind = classify(url);
      var p = nativeFetch.apply(this, arguments);
      if (!kind) return p;
      var reqBody = bodyToString(init && init.body);
      if (!reqBody && input && typeof input.clone === 'function') {
        try { input.clone().text().then(function (t) { reqBody = t; }); } catch (e) {}
      }
      return p.then(function (resp) {
        try {
          resp.clone().text().then(function (t) { report(kind, url, reqBody, t); });
        } catch (e) {}
        return resp;
      });
    };
  }

  var xhrOpen = XMLHttpRequest.prototype.open;
  var xhrSend = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function (method, url) {
    this.__xbUrl = url;
    return xhrOpen.apply(this, arguments);
  };
  XMLHttpRequest.prototype.send = function (body) {
    var kind = classify(this.__xbUrl || '');
    if (kind) {
      var self = this, reqBody = bodyToString(body);
      this.addEventListener('load', function () {
        report(kind, self.__xbUrl, reqBody, self.responseText);
      });
    }
    return xhrSend.apply(this, arguments);
  };
})();
