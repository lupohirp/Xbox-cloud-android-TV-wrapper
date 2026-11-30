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
