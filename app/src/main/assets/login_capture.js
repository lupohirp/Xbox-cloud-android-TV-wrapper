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

  // Force MSAL.js to redeem its refresh token on this page load (otherwise it may only use
  // cached access tokens and we would never see a refresh_token).
  try {
    [window.localStorage, window.sessionStorage].forEach(function (st) {
      if (!st) return;
      var drop = [];
      for (var i = 0; i < st.length; i++) {
        var k = st.key(i);
        if (k && /accesstoken/i.test(k)) drop.push(k);
      }
      drop.forEach(function (k) { st.removeItem(k); });
    });
  } catch (e) {}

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
