'use strict';

globalThis.lx_setup = (key, id, name, description, version, author, homepage, rawScript) => {
  delete globalThis.lx_setup;
  const _nativeCall = globalThis.__lx_native_call__;
  delete globalThis.__lx_native_call__;

  const checkLength = (str, length = 1048576) => {
    if (typeof str === 'string' && str.length > length) throw new Error('Input too long');
    return str;
  };

  const nativeFuncNames = [
    '__lx_native_call__set_timeout',
    '__lx_native_call__utils_str2b64',
    '__lx_native_call__utils_b642buf',
    '__lx_native_call__utils_str2md5',
    '__lx_native_call__utils_aes_encrypt',
    '__lx_native_call__utils_rsa_encrypt',
    '__lx_native_call__utils_random_bytes',
  ];

  const nativeFuncs = {};
  for (const fnName of nativeFuncNames) {
    const nativeFunc = globalThis[fnName];
    delete globalThis[fnName];
    nativeFuncs[fnName.replace('__lx_native_call__', '')] = (...args) => {
      for (const arg of args) checkLength(arg);
      return nativeFunc(...args);
    };
  }

  const KEY_PREFIX = {
    publicKeyStart: '-----BEGIN PUBLIC KEY-----',
    publicKeyEnd: '-----END PUBLIC KEY-----',
    rsaPublicKeyStart: '-----BEGIN RSA PUBLIC KEY-----',
    rsaPublicKeyEnd: '-----END RSA PUBLIC KEY-----',
  };
  const RSA_PADDING = {
    OAEPWithSHA1AndMGF1Padding: 'RSA/ECB/OAEPWithSHA1AndMGF1Padding',
    NoPadding: 'RSA/ECB/NoPadding',
  };
  const AES_MODE = {
    CBC_128_PKCS7Padding: 'AES/CBC/PKCS7Padding',
    ECB_128_NoPadding: 'AES',
  };

  const nativeCall = (action, data) => {
    const json = JSON.stringify(data);
    checkLength(json, 2097152);
    _nativeCall(key, action, json);
  };

  if (typeof globalThis.console === 'undefined') {
    globalThis.console = {
      log() {},
      info() {},
      warn() {},
      error() {},
      debug() {},
    };
  }

  const callbacks = new Map();
  let timeoutId = 0;
  const _setTimeout = (callback, timeout = 0, ...params) => {
    if (typeof callback !== 'function') throw new Error('callback required a function');
    if (typeof timeout !== 'number' || timeout < 0) timeout = 0;
    if (timeoutId > 90000000000) throw new Error('max timeout');
    const tid = timeoutId++;
    callbacks.set(tid, { callback, params });
    nativeFuncs.set_timeout(tid, parseInt(timeout, 10) || 0);
    return tid;
  };
  const _clearTimeout = (tid) => {
    callbacks.delete(tid);
  };
  const handleSetTimeout = (tid) => {
    const target = callbacks.get(tid);
    if (!target) return;
    callbacks.delete(tid);
    target.callback(...target.params);
  };

  // UTF-8 <-> 字节数组（支持 1-4 字节 UTF-8）
  function bytesToString(bytes) {
    let result = '';
    let i = 0;
    while (i < bytes.length) {
      const b0 = bytes[i];
      if (b0 < 0x80) {
        result += String.fromCharCode(b0);
        i += 1;
      } else if ((b0 & 0xe0) === 0xc0 && i + 1 < bytes.length) {
        result += String.fromCharCode(((b0 & 0x1f) << 6) | (bytes[i + 1] & 0x3f));
        i += 2;
      } else if ((b0 & 0xf0) === 0xe0 && i + 2 < bytes.length) {
        result += String.fromCharCode(((b0 & 0x0f) << 12) | ((bytes[i + 1] & 0x3f) << 6) | (bytes[i + 2] & 0x3f));
        i += 3;
      } else if ((b0 & 0xf8) === 0xf0 && i + 3 < bytes.length) {
        const cp = ((b0 & 0x07) << 18) | ((bytes[i + 1] & 0x3f) << 12) | ((bytes[i + 2] & 0x3f) << 6) | (bytes[i + 3] & 0x3f);
        const adj = cp - 0x10000;
        result += String.fromCharCode(0xd800 + (adj >> 10), 0xdc00 + (adj & 0x3ff));
        i += 4;
      } else {
        i += 1;
      }
    }
    return result;
  }

  function stringToBytes(inputString) {
    const bytes = [];
    for (let i = 0; i < inputString.length; i++) {
      let code = inputString.charCodeAt(i);
      if (code < 0x80) {
        bytes.push(code);
      } else if (code < 0x800) {
        bytes.push((code >> 6) | 0xc0, (code & 0x3f) | 0x80);
      } else if (code >= 0xd800 && code <= 0xdbff && i + 1 < inputString.length) {
        const next = inputString.charCodeAt(i + 1);
        if (next >= 0xdc00 && next <= 0xdfff) {
          const cp = 0x10000 + ((code - 0xd800) << 10) + (next - 0xdc00);
          bytes.push(
            (cp >> 18) | 0xf0,
            ((cp >> 12) & 0x3f) | 0x80,
            ((cp >> 6) & 0x3f) | 0x80,
            (cp & 0x3f) | 0x80
          );
          i++;
          continue;
        }
        bytes.push((code >> 12) | 0xe0, ((code >> 6) & 0x3f) | 0x80, (code & 0x3f) | 0x80);
      } else {
        bytes.push((code >> 12) | 0xe0, ((code >> 6) & 0x3f) | 0x80, (code & 0x3f) | 0x80);
      }
    }
    return bytes;
  }

  const NATIVE_EVENTS_NAMES = {
    init: 'init',
    showUpdateAlert: 'showUpdateAlert',
    request: 'request',
    cancelRequest: 'cancelRequest',
    response: 'response',
  };
  const EVENT_NAMES = {
    request: 'request',
    inited: 'inited',
    updateAlert: 'updateAlert',
  };
  const eventNames = Object.values(EVENT_NAMES);
  const events = {
    request: null,
  };
  const allSources = ['kw', 'kg', 'tx', 'wy', 'mg', 'xm', 'local'];
  const supportQualitys = {
    kw: ['128k', '320k', 'flac', 'flac24bit'],
    kg: ['128k', '320k', 'flac', 'flac24bit'],
    tx: ['128k', '320k', 'flac', 'flac24bit'],
    wy: ['128k', '320k', 'flac', 'flac24bit'],
    mg: ['128k', '320k', 'flac', 'flac24bit'],
    xm: ['128k', '320k', 'flac', 'flac24bit'],
    local: [],
  };
  const supportActions = {
    kw: ['musicUrl', 'lyric'],
    kg: ['musicUrl', 'lyric'],
    tx: ['musicUrl', 'lyric'],
    wy: ['musicUrl', 'lyric'],
    mg: ['musicUrl', 'lyric'],
    xm: ['musicUrl', 'lyric'],
    local: ['musicUrl', 'lyric', 'pic'],
  };

  const requestQueue = new Map();
  // 原生侧超时取消的 musicUrl 请求：迟到的 JS 回包直接丢弃，不再回传给原生（M-11）
  const pendingMusicUrlRequests = new Map();
  let isInitedApi = false;
  let isShowedUpdateAlert = false;

  const sendNativeRequest = (url, options, callback) => {
    const requestKey = String(Math.random()) + '_' + Date.now();
    const requestInfo = {
      aborted: false,
      abort: () => {
        if (requestInfo.aborted) return;
        requestInfo.aborted = true;
        requestQueue.delete(requestKey);
        nativeCall(NATIVE_EVENTS_NAMES.cancelRequest, { requestKey });
      },
    };
    requestQueue.set(requestKey, { callback, requestInfo });
    nativeCall(NATIVE_EVENTS_NAMES.request, { requestKey, url, options });
    return requestInfo;
  };

  const handleNativeResponse = ({ requestKey, error, response }) => {
    const targetRequest = requestQueue.get(requestKey);
    if (!targetRequest) return;
    requestQueue.delete(requestKey);
    targetRequest.requestInfo.aborted = true;
    if (error == null) targetRequest.callback(null, response);
    else targetRequest.callback(new Error(error), null);
  };

  const handleRequest = ({ requestKey, data }) => {
    if (!events.request) {
      return nativeCall(NATIVE_EVENTS_NAMES.response, {
        requestKey,
        status: false,
        errorMessage: '脚本未注册 request 处理函数',
      });
    }
    pendingMusicUrlRequests.set(requestKey, true);
    try {
      const promise = events.request.call(globalThis.lx, {
        source: data.source,
        action: data.action,
        info: data.info,
      });
      Promise.resolve(promise)
        .then((response) => {
          if (!pendingMusicUrlRequests.has(requestKey)) return; // 原生侧已超时取消，迟到的回包直接丢弃（M-11）
          pendingMusicUrlRequests.delete(requestKey);
          let result;
          if (data.action === 'musicUrl') {
            if (typeof response !== 'string' || response.length > 2048 || !/^https?:/.test(response)) {
              throw new Error('脚本未返回有效的音频 URL');
            }
            result = {
              source: data.source,
              action: data.action,
              data: {
                type: data.info.type,
                url: response,
              },
            };
          } else if (data.action === 'lyric') {
            // 脚本回 {lyric, tlyric}（也有只回歌词字符串的）；原样回传，原生侧容错抠字段。
            if (typeof response === 'string') {
              result = { source: data.source, action: data.action, data: { lyric: response } };
            } else if (typeof response === 'object' && response !== null) {
              result = { source: data.source, action: data.action, data: response };
            } else {
              throw new Error('脚本未返回歌词');
            }
          } else if (data.action === 'search') {
            // 脚本回 {list,total,limit,page,source}，原样回传；原生侧做字段映射。
            // search 不在 init 声明的 actions 里，但分发认，不看声明。
            if (typeof response !== 'object' || response === null || !Array.isArray(response.list)) {
              throw new Error('脚本返回的搜索结果格式不对');
            }
            result = {
              source: data.source,
              action: data.action,
              data: response,
            };
          } else {
            throw new Error('不支持的操作类型: ' + data.action);
          }
          nativeCall(NATIVE_EVENTS_NAMES.response, { requestKey, status: true, result });
        })
        .catch((err) => {
          if (!pendingMusicUrlRequests.has(requestKey)) return; // 原生侧已超时取消，迟到的回包直接丢弃（M-11）
          pendingMusicUrlRequests.delete(requestKey);
          nativeCall(NATIVE_EVENTS_NAMES.response, {
            requestKey,
            status: false,
            errorMessage: (err && err.message) ? String(err.message) : String(err || '请求失败'),
          });
        });
    } catch (err) {
      pendingMusicUrlRequests.delete(requestKey);
      nativeCall(NATIVE_EVENTS_NAMES.response, {
        requestKey,
        status: false,
        errorMessage: (err && err.message) ? String(err.message) : String(err || '脚本执行异常'),
      });
    }
  };

  const jsCall = (action, data) => {
    switch (action) {
      case '__run_error__':
        if (!isInitedApi) isInitedApi = true;
        return;
      case '__set_timeout__':
        handleSetTimeout(data);
        return;
      case '__cancel_music_request__':
        pendingMusicUrlRequests.delete(data);
        return;
      case 'request':
        handleRequest(data);
        return;
      case 'response':
        handleNativeResponse(data);
        return;
    }
    return 'Unknown action: ' + action;
  };

  Object.defineProperty(globalThis, '__lx_native__', {
    enumerable: false,
    configurable: false,
    writable: false,
    value: (_key, action, data) => {
      if (key !== _key) return 'Invalid key';
      return data == null ? jsCall(action) : jsCall(action, JSON.parse(data));
    },
  });

  const handleInit = (info) => {
    if (!info || typeof info !== 'object') {
      nativeCall(NATIVE_EVENTS_NAMES.init, {
        info: null,
        status: false,
        errorMessage: '缺少初始化参数 info',
      });
      return;
    }
    const sourceInfo = { sources: {} };
    try {
      const inputSources = info.sources || {};
      for (const src of allSources) {
        const userSource = inputSources[src];
        if (!userSource || userSource.type !== 'music') continue;
        const qualitys = supportQualitys[src] || [];
        const actions = supportActions[src] || [];
        const declaredActions = Array.isArray(userSource.actions) ? userSource.actions : [];
        const declaredQualitys = Array.isArray(userSource.qualitys) ? userSource.qualitys : [];
        sourceInfo.sources[src] = {
          type: 'music',
          actions: actions.filter((a) => declaredActions.includes(a)),
          qualitys: qualitys.filter((q) => declaredQualitys.includes(q)),
        };
      }
    } catch (error) {
      nativeCall(NATIVE_EVENTS_NAMES.init, {
        info: null,
        status: false,
        errorMessage: error.message || '解析源声明失败',
      });
      return;
    }
    nativeCall(NATIVE_EVENTS_NAMES.init, { info: sourceInfo, status: true });
  };

  const handleShowUpdateAlert = (data, resolve, reject) => {
    if (!data || typeof data !== 'object') return reject(new Error('parameter format error.'));
    if (!data.log || typeof data.log !== 'string') return reject(new Error('log is required.'));
    nativeCall(NATIVE_EVENTS_NAMES.showUpdateAlert, {
      log: data.log.slice(0, 1024),
      updateUrl: typeof data.updateUrl === 'string' ? data.updateUrl.slice(0, 1024) : undefined,
      name,
    });
    resolve();
  };

  const toByteArray = (buf) => {
    if (buf instanceof Uint8Array) return Array.from(buf);
    if (ArrayBuffer.isView(buf)) return Array.from(new Uint8Array(buf.buffer, buf.byteOffset, buf.byteLength));
    if (buf instanceof ArrayBuffer) return Array.from(new Uint8Array(buf));
    if (Array.isArray(buf)) return buf;
    return null;
  };

  const dataToB64 = (data) => {
    if (typeof data === 'string') return nativeFuncs.utils_str2b64(data);
    const arr = toByteArray(data);
    if (arr) return utils.buffer.bufToString(arr, 'base64');
    throw new Error('data type error: ' + typeof data);
  };

  const utils = {
    crypto: {
      aesEncrypt(buffer, mode, key, iv) {
        switch (mode) {
          case 'aes-128-cbc':
            return utils.buffer.from(
              nativeFuncs.utils_aes_encrypt(dataToB64(buffer), dataToB64(key), dataToB64(iv || ''), AES_MODE.CBC_128_PKCS7Padding),
              'base64'
            );
          case 'aes-128-ecb':
            return utils.buffer.from(
              nativeFuncs.utils_aes_encrypt(dataToB64(buffer), dataToB64(key), '', AES_MODE.ECB_128_NoPadding),
              'base64'
            );
          default:
            throw new Error('Unsupported AES mode: ' + mode);
        }
      },
      rsaEncrypt(buffer, key) {
        if (typeof key !== 'string') throw new Error('Invalid RSA key');
        const cleanedKey = key
          .replace(KEY_PREFIX.publicKeyStart, '')
          .replace(KEY_PREFIX.publicKeyEnd, '')
          .replace(KEY_PREFIX.rsaPublicKeyStart, '')
          .replace(KEY_PREFIX.rsaPublicKeyEnd, '');
        return utils.buffer.from(
          nativeFuncs.utils_rsa_encrypt(dataToB64(buffer), cleanedKey, RSA_PADDING.NoPadding),
          'base64'
        );
      },
      randomBytes(size) {
        // 密码学随机：走原生 SecRandomCopyBytes 桥接（__lx_native_call__utils_random_bytes），不再用 Math.random()（M-10）。
        // 原生返回失败或长度不对时这里抛错，调用方不得把全零/短缺的字节当密钥材料用。
        if (!Number.isInteger(size) || size < 0) throw new Error('randomBytes requires a non-negative integer size');
        const arr = JSON.parse(nativeFuncs.utils_random_bytes(size));
        if (!Array.isArray(arr) || arr.length !== size) throw new Error('Secure random generation failed');
        return Uint8Array.from(arr);
      },
      md5(str) {
        if (typeof str !== 'string') throw new Error('param required a string');
        return nativeFuncs.utils_str2md5(str);
      },
    },
    buffer: {
      from(input, encoding) {
        if (typeof input === 'string') {
          switch (encoding) {
            case 'binary':
              throw new Error('Binary encoding is not supported for input strings');
            case 'base64':
              return new Uint8Array(JSON.parse(nativeFuncs.utils_b642buf(input)));
            case 'hex': {
              if (!input) return new Uint8Array(0);
              const pairs = input.match(/.{1,2}/g) || [];
              return new Uint8Array(pairs.map((byte) => parseInt(byte, 16)));
            }
            default:
              return new Uint8Array(stringToBytes(input));
          }
        }
        const arr = toByteArray(input);
        if (arr) return new Uint8Array(arr);
        throw new Error('Unsupported input type');
      },
      bufToString(buf, format) {
        const arr = toByteArray(buf);
        if (!arr) throw new Error('Input is not a valid buffer');
        switch (format) {
          case 'binary':
            return buf;
          case 'hex':
            return arr.map((byte) => (byte & 0xff).toString(16).padStart(2, '0')).join('');
          case 'base64':
            return nativeFuncs.utils_str2b64(bytesToString(arr));
          case 'utf8':
          case 'utf-8':
          default:
            return bytesToString(arr);
        }
      },
    },
  };

  globalThis.lx = {
    EVENT_NAMES,
    request(url, optionsOrCallback, maybeCallback) {
      let options = optionsOrCallback;
      let callback = maybeCallback;
      if (typeof optionsOrCallback === 'function') {
        callback = optionsOrCallback;
        options = {};
      }
      options = options || {};
      const { method = 'get', timeout, headers, body, form, formData, binary } = options;
      const reqOpts = { headers, binary: binary === true };
      if (typeof timeout === 'number' && timeout > 0) {
        reqOpts.timeout = Math.min(timeout, 20000);
      }

      let request = sendNativeRequest(url, { method, body, form, formData, ...reqOpts }, (err, resp) => {
        if (typeof callback !== 'function') return;
        if (err) {
          callback(err, null, null);
        } else {
          callback(
            null,
            {
              statusCode: resp.statusCode,
              statusMessage: resp.statusMessage,
              headers: resp.headers,
              body: resp.body,
            },
            resp.body
          );
        }
      });

      return () => {
        if (request && !request.aborted) request.abort();
        request = null;
      };
    },
    send(eventName, data) {
      return new Promise((resolve, reject) => {
        if (!eventNames.includes(eventName)) return reject(new Error('The event is not supported: ' + eventName));
        switch (eventName) {
          case EVENT_NAMES.inited:
            if (isInitedApi) return reject(new Error('Script is inited'));
            isInitedApi = true;
            handleInit(data);
            resolve();
            break;
          case EVENT_NAMES.updateAlert:
            if (isShowedUpdateAlert) return reject(new Error('The update alert can only be called once.'));
            isShowedUpdateAlert = true;
            handleShowUpdateAlert(data, resolve, reject);
            break;
          default:
            reject(new Error('Unknown event name: ' + eventName));
        }
      });
    },
    on(eventName, handler) {
      if (!eventNames.includes(eventName)) return Promise.reject(new Error('The event is not supported: ' + eventName));
      switch (eventName) {
        case EVENT_NAMES.request:
          events.request = handler;
          return Promise.resolve();
        default:
          return Promise.reject(new Error('The event is not supported: ' + eventName));
      }
    },
    utils,
    currentScriptInfo: {
      name,
      description,
      version,
      author,
      homepage,
      rawScript,
    },
    version: '2.0.0',
    env: 'mobile',
  };

  globalThis.setTimeout = _setTimeout;
  globalThis.clearTimeout = _clearTimeout;

  const freezeObject = (obj) => {
    if (!obj || typeof obj !== 'object') return;
    Object.freeze(obj);
    for (const subObj of Object.values(obj)) freezeObject(subObj);
  };
  freezeObject(globalThis.lx);

  const _toString = Function.prototype.toString;
  Function.prototype.toString = function () {
    const desc = Object.getOwnPropertyDescriptors(this);
    return (desc.name && desc.name.configurable)
      ? _toString.apply(this)
      : `function ${this.name}() { [native code] }`;
  };

  globalThis.eval = function () {
    throw new Error('eval is not available');
  };

  const proxyFunctionConstructor = new Proxy(Function.prototype.constructor, {
    apply() {
      throw new Error('Dynamic code execution is not allowed.');
    },
    construct() {
      throw new Error('Dynamic code execution is not allowed.');
    },
  });
  Object.defineProperty(Function.prototype, 'constructor', {
    value: proxyFunctionConstructor,
    writable: false,
    configurable: false,
    enumerable: false,
  });
  globalThis.Function = proxyFunctionConstructor;

  const excludes = [
    Function.prototype.toString,
    Function.prototype.toLocaleString,
    Object.prototype.toString,
  ];
  const freezeObjectProperty = (obj, freezedObj = new Set()) => {
    if (obj == null) return;
    if (typeof obj !== 'object' && typeof obj !== 'function') return;
    if (freezedObj.has(obj)) return;
    freezedObj.add(obj);
    for (const [propName, desc] of Object.entries(Object.getOwnPropertyDescriptors(obj))) {
      const config = { ...desc };
      if (!excludes.includes(config.value)) {
        if (config.writable) config.writable = false;
        if (config.configurable) config.configurable = false;
        try {
          Object.defineProperty(obj, propName, config);
        } catch (_) {}
      }
      freezeObjectProperty(config.value, freezedObj);
    }
  };
  freezeObjectProperty(globalThis);
};
