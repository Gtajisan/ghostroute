package dev.ghostroute.app.core

import org.json.JSONObject

/**
 * Builds the JavaScript injected at document start into the sandboxed container.
 * The patch set targets the surfaces Meta's web clients use to link accounts and devices:
 * canvas/WebGL/audio entropy, timezone + locale, screen geometry, WebRTC local IP leak,
 * hardware hints and the navigator surface.
 */
object FingerprintScript {

    fun build(profile: IdentityProfile): String {
        val q = { s: String -> JSONObject.quote(s) }
        val screen = "screen"
        val inner = "inner"

        return """
(function(){
  'use strict';
  var SEED = ${profile.canvasSeed};
  var AUDIO_SEED = ${profile.audioSeed};
  var patched = new WeakSet();
  var nativeToString = Function.prototype.toString;
  Function.prototype.toString = function(){
    if (patched.has(this)) return 'function () { [native code] }';
    return nativeToString.call(this);
  };
  function mark(fn){ patched.add(fn); return fn; }
  function def(obj, prop, value){
    try {
      Object.defineProperty(obj, prop, { get: mark(function(){ return value; }), configurable: true });
    } catch(e) {}
  }
  function mulberry(a){
    return function(){
      a |= 0; a = (a + 0x6D2B79F5) | 0;
      var t = Math.imul(a ^ (a >>> 15), 1 | a);
      t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
      return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
    };
  }

  var N = navigator;
  def(N, 'language', ${q(profile.locale)});
  def(N, 'languages', Object.freeze([${q(profile.locale)}, ${q(profile.locale.substring(0, 2))}]));
  def(N, 'platform', 'Linux armv8l');
  def(N, 'vendor', 'Google Inc.');
  def(N, 'hardwareConcurrency', ${profile.hardwareConcurrency});
  def(N, 'deviceMemory', ${profile.deviceMemoryGb});
  def(N, 'maxTouchPoints', ${profile.touchPoints});
  def(N, 'webdriver', false);
  def(N, 'doNotTrack', '1');
  try { Object.defineProperty(N, 'userAgent', { get: mark(function(){ return ${q(profile.userAgent)}; }), configurable: true }); } catch(e) {}
  try { Object.defineProperty(N, 'userAgentData', { get: function(){ return undefined; }, configurable: true }); } catch(e) {}

  // Screen geometry
  def(screen, 'width', ${profile.screenWidth});
  def(screen, 'height', ${profile.screenHeight});
  def(screen, 'availWidth', ${profile.screenWidth});
  def(screen, 'availHeight', ${profile.screenHeight - 48});
  def(screen, 'colorDepth', 24);
  def(screen, 'pixelDepth', 24);
  def(window, 'devicePixelRatio', ${profile.dpr});
  def(window, 'innerWidth', ${profile.screenWidth});
  def(window, 'innerHeight', ${profile.screenHeight - 120});
  def(window, 'outerWidth', ${profile.screenWidth});
  def(window, 'outerHeight', ${profile.screenHeight - 48});

  // Timezone: offset + Intl zone
  var TZ = ${q(profile.timezone)};
  var LOCALE = ${q(profile.locale)};
  (function(){
    var off = 0;
    try {
      var parts = new Intl.DateTimeFormat('en-US', { timeZone: TZ, timeZoneName: 'shortOffset' })
        .formatToParts(new Date()).find(function(p){ return p.type === 'timeZoneName'; });
      var m = parts && parts.value.match(/GMT([+-])(\d{1,2})(?::(\d{2}))?/);
      if (m) off = (m[1] === '-' ? -1 : 1) * (parseInt(m[2], 10) * 60 + parseInt(m[3] || '0', 10));
      else off = 0;
    } catch(e) {}
    var origOffset = Date.prototype.getTimezoneOffset;
    Date.prototype.getTimezoneOffset = mark(function(){
      // getTimezoneOffset is minutes behind UTC (inverse sign of the offset above)
      return -off;
    });
    var OrigDTF = Intl.DateTimeFormat;
    var handler = {
      construct: function(target, args, newTarget){
        var opts = args[1] ? Object.assign({}, args[1]) : {};
        opts.timeZone = TZ;
        args[1] = opts;
        if (!args[0]) args[0] = LOCALE;
        return Reflect.construct(target, args, newTarget);
      },
      apply: function(target, thisArg, args){
        var opts = args[1] ? Object.assign({}, args[1]) : {};
        opts.timeZone = TZ;
        args[1] = opts;
        if (!args[0]) args[0] = LOCALE;
        return Reflect.apply(target, thisArg, args);
      }
    };
    Intl.DateTimeFormat = new Proxy(OrigDTF, handler);
    var origResolved = Intl.DateTimeFormat.prototype.resolvedOptions;
    Intl.DateTimeFormat.prototype.resolvedOptions = mark(function(){
      var r = origResolved.call(this);
      r.timeZone = TZ;
      r.locale = LOCALE;
      return r;
    });
    try {
      Object.defineProperty(Intl.DateTimeFormat, 'supportedLocalesOf', {
        value: mark(function(list){ return Array.isArray(list) ? list.slice(0, 1) : [LOCALE]; }),
        configurable: true
      });
    } catch(e) {}
  })();

  // Canvas readback noise: deterministic per identity, tiny so rendering stays identical to the eye
  (function(){
    var C = HTMLCanvasElement.prototype;
    var origDataUrl = C.toDataURL;
    var origToBlob = C.toBlob;
    var origGetImageData = CanvasRenderingContext2D.prototype.getImageData;
    function hashStr(s){ var h = SEED | 0; for (var i = 0; i < s.length; i++) h = (Math.imul(h, 31) + s.charCodeAt(i)) | 0; return h; }
    function tweak(ctx, w, h, salt){
      try {
        if (!w || !h) return;
        var img = origGetImageData.call(ctx, 0, 0, w, h);
        var d = img.data;
        var rnd = mulberry((SEED ^ salt) >>> 0);
        var steps = Math.min(24, Math.floor((w * h) / 64));
        for (var i = 0; i < steps; i++) {
          var idx = Math.floor(rnd() * (d.length / 4)) * 4;
          var delta = (rnd() < 0.5 ? 1 : -1);
          d[idx] = Math.max(0, Math.min(255, d[idx] + delta));
          d[idx + 1] = Math.max(0, Math.min(255, d[idx + 1] + delta));
        }
        ctx.putImageData(img, 0, 0);
      } catch(e) {}
    }
    C.toDataURL = mark(function(){
      try { tweak(this.getContext('2d'), this.width, this.height, hashStr('dataurl')); } catch(e) {}
      return origDataUrl.apply(this, arguments);
    });
    if (origToBlob) {
      C.toBlob = mark(function(){
        try { tweak(this.getContext('2d'), this.width, this.height, hashStr('blob')); } catch(e) {}
        return origToBlob.apply(this, arguments);
      });
    }
    CanvasRenderingContext2D.prototype.getImageData = mark(function(x, y, w, h){
      var img = origGetImageData.apply(this, arguments);
      try {
        var rnd = mulberry((SEED ^ ((x * 31 + y * 17) | 0)) >>> 0);
        var d = img.data;
        var steps = Math.min(8, Math.floor(d.length / 4));
        for (var i = 0; i < steps; i++) {
          var idx = Math.floor(rnd() * (d.length / 4)) * 4;
          d[idx] = Math.max(0, Math.min(255, d[idx] + (rnd() < 0.5 ? 1 : -1)));
        }
      } catch(e) {}
      return img;
    });
  })();

  // WebGL vendor / renderer
  (function(){
    var vendors = { 37445: ${q(profile.webglVendor)}, 37446: ${q(profile.webglRenderer)} };
    function patchProto(proto){
      if (!proto || !proto.getParameter) return;
      var orig = proto.getParameter;
      proto.getParameter = mark(function(p){
        if (p in vendors) return vendors[p];
        return orig.apply(this, arguments);
      });
      var origExt = proto.getExtension;
      proto.getExtension = mark(function(name){
        if (String(name).toLowerCase() === 'webgl_debug_renderer_info') {
          return { UNMASKED_VENDOR_WEBGL: 37445, UNMASKED_RENDERER_WEBGL: 37446 };
        }
        return origExt.apply(this, arguments);
      });
    }
    if (typeof WebGLRenderingContext !== 'undefined') patchProto(WebGLRenderingContext.prototype);
    if (typeof WebGL2RenderingContext !== 'undefined') patchProto(WebGL2RenderingContext.prototype);
  })();

  // Audio fingerprint noise
  (function(){
    if (typeof AnalyserNode === 'undefined') return;
    var orig = AnalyserNode.prototype.getFloatFrequencyData;
    AnalyserNode.prototype.getFloatFrequencyData = mark(function(arr){
      orig.apply(this, arguments);
      try {
        var rnd = mulberry(AUDIO_SEED);
        for (var i = 0; i < arr.length; i += 97) arr[i] = arr[i] + (rnd() - 0.5) * 0.0002;
      } catch(e) {}
      return arr;
    });
  })();

  // WebRTC: kill local/public candidate leaks entirely
  try {
    var blocked = function(){ throw new Error('WebRTC is disabled'); };
    window.RTCPeerConnection = blocked;
    window.webkitRTCPeerConnection = blocked;
    window.RTCDataChannel = undefined;
    if (navigator.mediaDevices) {
      navigator.mediaDevices.enumerateDevices = mark(function(){
        return Promise.resolve([]);
      });
    }
  } catch(e) {}

  // Battery, plugins and misc surface cleanup
  try { delete navigator.getBattery; } catch(e) {}
  try {
    Object.defineProperty(navigator, 'plugins', { get: mark(function(){ return { length: 0, item: function(){ return null; }, namedItem: function(){ return null; } }; }), configurable: true });
    Object.defineProperty(navigator, 'mimeTypes', { get: mark(function(){ return { length: 0, item: function(){ return null; }, namedItem: function(){ return null; } }; }), configurable: true });
  } catch(e) {}
  try {
    Object.defineProperty(navigator, 'connection', { get: mark(function(){ return { effectiveType: '4g', rtt: 50, downlink: 10, saveData: false }; }), configurable: true });
  } catch(e) {}
})();
        """.trimIndent()
    }

    /**
     * Runs after the page loads, to keep the injected constants aligned when a page mutates the
     * navigator object back. Light touch on purpose.
     */
    fun afterLoad(profile: IdentityProfile): String = """
(function(){
  try {
    if (navigator.language !== ${JSONObject.quote(profile.locale)}) {
      Object.defineProperty(navigator, 'language', { get: function(){ return ${JSONObject.quote(profile.locale)}; }, configurable: true });
    }
    if (navigator.webdriver) {
      Object.defineProperty(navigator, 'webdriver', { get: function(){ return false; }, configurable: true });
    }
  } catch(e) {}
})();
    """.trimIndent()
}
