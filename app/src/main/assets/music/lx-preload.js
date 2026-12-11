// 洛雪音源宿主预加载：只提供 window.lx 与常用运行时垫片，不包含任何音源。
(function () {
  var handlers = {};
  var requestCallbacks = {};
  var requestSeq = 0;
  var timers = {};
  var timerSeq = 0;

  function parseJson(text, fallback) {
    try { return JSON.parse(text); } catch (e) { return fallback; }
  }
  function bytesToBase64(bytes) {
    var chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
    var out = '';
    for (var i = 0; i < bytes.length; i += 3) {
      var a = bytes[i], b = i + 1 < bytes.length ? bytes[i + 1] : 0, c = i + 2 < bytes.length ? bytes[i + 2] : 0;
      out += chars[a >> 2] + chars[((a & 3) << 4) | (b >> 4)] + (i + 1 < bytes.length ? chars[((b & 15) << 2) | (c >> 6)] : '=') + (i + 2 < bytes.length ? chars[c & 63] : '=');
    }
    return out;
  }
  function base64ToBytes(text) {
    var chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
    text = String(text || '').replace(/[^A-Za-z0-9+/=]/g, '');
    var bytes = [];
    for (var i = 0; i < text.length; i += 4) {
      var a = chars.indexOf(text[i]), b = chars.indexOf(text[i + 1]);
      var c = text[i + 2] === '=' ? -1 : chars.indexOf(text[i + 2]);
      var d = text[i + 3] === '=' ? -1 : chars.indexOf(text[i + 3]);
      bytes.push(((a << 2) | (b >> 4)) & 255);
      if (c >= 0) bytes.push((((b & 15) << 4) | (c >> 2)) & 255);
      if (d >= 0) bytes.push((((c & 3) << 6) | d) & 255);
    }
    return bytes;
  }
  function utf8Bytes(text) {
    text = unescape(encodeURIComponent(String(text || '')));
    var bytes = [];
    for (var i = 0; i < text.length; i++) bytes.push(text.charCodeAt(i) & 255);
    return bytes;
  }
  function bytesToUtf8(bytes) {
    var text = '';
    for (var i = 0; i < bytes.length; i++) text += String.fromCharCode(bytes[i] & 255);
    try { return decodeURIComponent(escape(text)); } catch (e) { return text; }
  }
  function toBytes(value, encoding) {
    if (value == null) return [];
    if (Array.isArray(value)) return value.map(function (v) { return v & 255; });
    if (typeof value === 'object' && value.length != null) {
      var arr = [];
      for (var i = 0; i < value.length; i++) arr.push(value[i] & 255);
      return arr;
    }
    value = String(value);
    if (encoding === 'base64') return base64ToBytes(value);
    if (encoding === 'hex') {
      var bytes = [];
      for (var j = 0; j + 1 < value.length; j += 2) bytes.push(parseInt(value.substr(j, 2), 16) & 255);
      return bytes;
    }
    return utf8Bytes(value);
  }
  function bufferFrom(value, encoding) {
    var bytes = toBytes(value, encoding);
    bytes.toString = function (enc) {
      if (enc === 'base64') return bytesToBase64(bytes);
      if (enc === 'hex') return bytes.map(function (b) { return ('0' + b.toString(16)).slice(-2); }).join('');
      return bytesToUtf8(bytes);
    };
    return bytes;
  }

  globalThis.window = globalThis;
  globalThis.self = globalThis;
  // QuickJS 自带 console 方法会抛错（"you should be set a stdout of platform..."），
  // 必须无条件覆盖，不能只补缺失的方法，否则聚合等音源一调用 console 就加载失败。
  globalThis.console = globalThis.console || {};
  ['log', 'info', 'warn', 'error', 'debug'].forEach(function (level) {
    globalThis.console[level] = function () {
      var parts = [];
      for (var i = 0; i < arguments.length; i++) {
        try { parts.push(typeof arguments[i] === 'string' ? arguments[i] : JSON.stringify(arguments[i])); }
        catch (e) { parts.push(String(arguments[i])); }
      }
      __lxLog(level, parts.join(' '));
    };
  });
  globalThis.setTimeout = function (fn, delay) {
    var id = ++timerSeq;
    var args = Array.prototype.slice.call(arguments, 2);
    timers[id] = { fn: fn, args: args, repeat: false };
    __lxSetTimeout(id, Math.max(0, Number(delay) || 0), false);
    return id;
  };
  globalThis.setInterval = function (fn, delay) {
    var id = ++timerSeq;
    var args = Array.prototype.slice.call(arguments, 2);
    timers[id] = { fn: fn, args: args, repeat: true };
    __lxSetTimeout(id, Math.max(1, Number(delay) || 1), true);
    return id;
  };
  globalThis.clearTimeout = globalThis.clearInterval = function (id) {
    delete timers[id];
    __lxClearTimeout(Number(id) || 0);
  };
  globalThis.__lxFireTimer = function (id) {
    var timer = timers[id];
    if (!timer) return;
    if (!timer.repeat) delete timers[id];
    timer.fn.apply(null, timer.args);
  };
  globalThis.Buffer = { from: bufferFrom, alloc: function (size) { return bufferFrom(new Array(size).fill(0)); }, isBuffer: Array.isArray };
  if (!globalThis.btoa) globalThis.btoa = function (text) { return bytesToBase64(utf8Bytes(text)); };
  if (!globalThis.atob) globalThis.atob = function (text) { return bytesToUtf8(base64ToBytes(text)); };

  function lxRequest(url, options, callback) {
    if (typeof options === 'function') { callback = options; options = {}; }
    options = options || {};
    var id = ++requestSeq;
    var done = false;
    var promise = null;
    var resolvePromise, rejectPromise;
    if (!callback) promise = new Promise(function (resolve, reject) { resolvePromise = resolve; rejectPromise = reject; });
    requestCallbacks[id] = function (error, response) {
      if (done) return;
      done = true;
      delete requestCallbacks[id];
      if (callback) callback(error ? new Error(error) : null, response, response ? response.body : null);
      else if (error) rejectPromise(new Error(error));
      else resolvePromise(response);
    };
    __lxRequest(id, String(url), JSON.stringify(options));
    var cancel = function () {
      if (done) return;
      done = true;
      delete requestCallbacks[id];
      __lxCancelRequest(id);
    };
    return callback ? cancel : promise;
  }
  globalThis.__lxRequestDone = function (id, error, responseJson) {
    var callback = requestCallbacks[id];
    if (callback) callback(error || null, parseJson(responseJson, null));
  };

  var lx = {
    EVENT_NAMES: { request: 'request', inited: 'inited', updateAlert: 'updateAlert' },
    request: lxRequest,
    on: function (event, handler) { handlers[event] = handler; },
    send: function (event, data) { __lxSend(String(event), JSON.stringify(data == null ? null : data)); },
    utils: {
      crypto: {
        md5: function (text) { return __lxMd5(String(text == null ? '' : text)); },
        aesEncrypt: function (buffer, mode, key, iv) {
          return bufferFrom(__lxAes(true, bytesToBase64(toBytes(buffer)), String(mode || 'ecb'), bytesToBase64(toBytes(key)), bytesToBase64(toBytes(iv || ''))), 'base64');
        },
        aesDecrypt: function (buffer, mode, key, iv) {
          return bufferFrom(__lxAes(false, bytesToBase64(toBytes(buffer)), String(mode || 'ecb'), bytesToBase64(toBytes(key)), bytesToBase64(toBytes(iv || ''))), 'base64');
        },
        randomBytes: function (size) { return bufferFrom(__lxRandomBytes(Number(size) || 0), 'base64'); }
      },
      buffer: { from: bufferFrom, bufToString: function (buf, format) { return bufferFrom(buf).toString(format); } }
    },
    env: 'android',
    version: '1.0.0'
  };
  globalThis.lx = lx;
  globalThis.window.lx = lx;

  globalThis.__lxDispatch = function (id, payloadJson) {
    var payload = parseJson(payloadJson, {});
    var handler = handlers.request;
    if (!handler) { __lxReject(id, '音源未注册请求处理函数'); return; }
    try {
      Promise.resolve(handler(payload)).then(function (result) {
        __lxResolve(id, JSON.stringify(result == null ? null : result));
      }, function (error) {
        __lxReject(id, error && error.message ? error.message : String(error));
      });
    } catch (error) {
      __lxReject(id, error && error.message ? error.message : String(error));
    }
  };
})();
