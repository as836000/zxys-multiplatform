/* =============================================================================
 * MusicFree 插件沙箱引导脚本（宿主内置，不是插件）
 *
 * 由 App/MFEngine.swift 注入到每个插件自己的 JSVirtualMachine / JSContext 里。
 * 提供：module / exports / require(axios, cheerio, crypto-js, dayjs, he, ...)
 *       console / setTimeout / fetch / btoa / atob / URLSearchParams / Buffer ...
 * 与宿主的通信全部通过 __mf_* 原生 block（Swift 侧注册）。
 *
 * 宿主提供的原生接口：
 *   __mf_log(level:String, text:String)
 *   __mf_http(method:String, url:String, optionsJSON:String,
 *             resolve:(status:Int, headersJSON:String, isJSON:Bool, body:String)->Void,
 *             reject:(errorJSON:String)->Void)
 *   __mf_conv(value:String, from:String, to:String) -> String        // utf8/hex/base64/latin1
 *   __mf_hash(algo:String, value:String, valueIsHex:Bool) -> String  // 返回 hex
 *   __mf_hmac(algo:String, value:String, key:String, valueIsHex:Bool, keyIsHex:Bool) -> String
 *   __mf_aes_enc(plainHex:String, key:String, keyIsHex:Bool, ivHex:String) -> JSON String
 *   __mf_aes_dec(ctHex:String, key:String, keyIsHex:Bool, ivHex:String, saltHex:String) -> JSON String
 *   setTimeout(fn, ms) -> id / clearTimeout(id) / setInterval(fn, ms) -> id / clearInterval(id)
 * ============================================================================= */
(function (global) {
    "use strict";

    var SKIP = { __mfSkip: true };

    /* ------------------------------------------------------------------ *
     * 工具
     * ------------------------------------------------------------------ */
    function mfErrorText(e) {
        if (e === null || e === undefined) { return "未知错误"; }
        if (typeof e === "string") { return e; }
        if (typeof e === "object" && (e.message || e.msg)) { return String(e.message || e.msg); }
        try { return String(e); } catch (err) { return "未知错误"; }
    }

    function mfStringify(value) {
        var seen = [];
        function conv(v, depth) {
            if (v === undefined) { return SKIP; }
            if (v === null) { return null; }
            var t = typeof v;
            if (t === "boolean") { return v; }
            if (t === "number") { return isFinite(v) ? v : null; }
            if (t === "string") { return v; }
            if (t === "function" || t === "symbol") { return SKIP; }
            if (depth > 24) { return null; }
            if (v instanceof Date) { return v.toISOString(); }
            if (seen.indexOf(v) >= 0) { return null; }
            seen.push(v);
            var out, i, k, cv;
            if (Object.prototype.toString.call(v) === "[object Array]") {
                out = [];
                for (i = 0; i < v.length; i++) {
                    cv = conv(v[i], depth + 1);
                    out.push(cv === SKIP ? null : cv);
                }
            } else {
                out = {};
                for (k in v) {
                    if (!Object.prototype.hasOwnProperty.call(v, k)) { continue; }
                    cv = conv(v[k], depth + 1);
                    if (cv !== SKIP) { out[k] = cv; }
                }
            }
            seen.pop();
            return out;
        }
        var top = conv(value, 0);
        return top === SKIP ? "null" : JSON.stringify(top);
    }
    global.__mf_stringify = mfStringify;

    function mfArgsToText(args) {
        var parts = [], i, v;
        for (i = 0; i < args.length; i++) {
            v = args[i];
            if (typeof v === "string") { parts.push(v); }
            else if (v === null) { parts.push("null"); }
            else if (v === undefined) { parts.push("undefined"); }
            else { try { parts.push(JSON.stringify(v)); } catch (e) { try { parts.push(String(v)); } catch (e2) { parts.push("?"); } } }
        }
        return parts.join(" ");
    }

    /* ------------------------------------------------------------------ *
     * 安全：禁用 eval / Function / WebAssembly
     * ------------------------------------------------------------------ */
    var forbidden = function () {
        throw new Error("出于安全考虑，插件中禁止使用 eval 与 Function 构造器");
    };
    // eval / Function 不再禁：大量打包过的插件（webpack/混淆）启动就要 Function("return this")()，
    // 禁了就直接导入失败。JSContext 本身就是沙箱，没有文件/系统权限。
    try { global.WebAssembly = undefined; } catch (e) { /* 忽略 */ }
    try { global.importScripts = forbidden; } catch (e) { /* 忽略 */ }

    /* ------------------------------------------------------------------ *
     * console
     * ------------------------------------------------------------------ */
    function mkLog(level) {
        return function () { global.__mf_log(level, mfArgsToText(arguments)); };
    }
    global.console = {
        log: mkLog("log"),
        info: mkLog("info"),
        warn: mkLog("warn"),
        error: mkLog("error"),
        debug: mkLog("debug"),
        trace: mkLog("debug"),
        dir: mkLog("log"),
        table: mkLog("log"),
        time: function () { /* no-op */ },
        timeEnd: function () { /* no-op */ }
    };

    /* ------------------------------------------------------------------ *
     * process / Buffer / btoa / atob / URLSearchParams
     * ------------------------------------------------------------------ */
    global.process = {
        env: {},
        // 平台与版本由宿主在引导前注入（__mf_host_platform__/__mf_host_version__，见 MFPluginRuntime.init）；
        // 未注入时回退到 ios/16.0.0，别在这里写死新平台（M-21）。
        platform: (typeof __mf_host_platform__ !== "undefined" ? __mf_host_platform__ : "ios"),
        version: (typeof __mf_host_version__ !== "undefined" ? __mf_host_version__ : "16.0.0"),
        argv: [],
        versions: {},
        nextTick: function (fn) { global.setTimeout(fn, 0); }
    };

    function MFBuffer(hex) { this.hex = hex || ""; this.length = Math.floor((hex || "").length / 2); }
    MFBuffer.prototype.toString = function (enc) {
        var e = enc || "utf8";
        if (e === "hex") { return this.hex; }
        if (e === "base64") { return global.__mf_conv(this.hex, "hex", "base64"); }
        if (e === "utf8" || e === "utf-8") { return global.__mf_conv(this.hex, "hex", "utf8"); }
        if (e === "latin1" || e === "binary" || e === "ascii") { return global.__mf_conv(this.hex, "hex", "latin1"); }
        return this.hex;
    };
    var BufferShim = {
        from: function (v, enc) {
            if (v === null || v === undefined) { return new MFBuffer(""); }
            if (typeof v === "string") {
                var e = enc || "utf8";
                if (e === "hex") { return new MFBuffer(v); }
                if (e === "base64") { return new MFBuffer(global.__mf_conv(v, "base64", "hex")); }
                if (e === "latin1" || e === "binary") { return new MFBuffer(global.__mf_conv(v, "latin1", "hex")); }
                return new MFBuffer(global.__mf_conv(v, "utf8", "hex"));
            }
            if (typeof v === "number") { return new MFBuffer(global.__mf_conv(String(v), "utf8", "hex")); }
            throw new Error("Buffer.from 只支持字符串与数字（宿主子集实现）");
        },
        alloc: function (n) { return new MFBuffer(new Array(Math.max(0, n | 0) * 2 + 1).join("0")); },
        isBuffer: function (b) { return b instanceof MFBuffer; }
    };
    global.Buffer = BufferShim;

    global.btoa = function (s) { return global.__mf_conv(String(s), "utf8", "base64"); };
    global.atob = function (s) { return global.__mf_conv(String(s), "base64", "utf8"); };

    function URLSearchParamsShim(init) {
        this._p = [];
        var i, k, segs, kv;
        if (typeof init === "string") {
            var s = init.charAt(0) === "?" ? init.substring(1) : init;
            segs = s.split("&");
            for (i = 0; i < segs.length; i++) {
                if (!segs[i]) { continue; }
                kv = segs[i].split("=");
                this._p.push([decodeURIComponent(kv[0].replace(/\+/g, " ")), decodeURIComponent((kv[1] || "").replace(/\+/g, " "))]);
            }
        } else if (init && typeof init === "object") {
            for (k in init) { if (Object.prototype.hasOwnProperty.call(init, k)) { this._p.push([String(k), String(init[k])]); } }
        }
    }
    URLSearchParamsShim.prototype.append = function (k, v) { this._p.push([String(k), String(v)]); };
    URLSearchParamsShim.prototype.set = function (k, v) {
        var found = false;
        for (var i = 0; i < this._p.length; i++) { if (this._p[i][0] === String(k)) { this._p[i][1] = String(v); found = true; } }
        if (!found) { this._p.push([String(k), String(v)]); }
    };
    URLSearchParamsShim.prototype.get = function (k) {
        for (var i = 0; i < this._p.length; i++) { if (this._p[i][0] === String(k)) { return this._p[i][1]; } }
        return null;
    };
    URLSearchParamsShim.prototype.getAll = function (k) {
        var out = [];
        for (var i = 0; i < this._p.length; i++) { if (this._p[i][0] === String(k)) { out.push(this._p[i][1]); } }
        return out;
    };
    URLSearchParamsShim.prototype.has = function (k) { return this.get(k) !== null; };
    URLSearchParamsShim.prototype["delete"] = function (k) {
        var out = [];
        for (var i = 0; i < this._p.length; i++) { if (this._p[i][0] !== String(k)) { out.push(this._p[i]); } }
        this._p = out;
    };
    URLSearchParamsShim.prototype.forEach = function (fn) {
        for (var i = 0; i < this._p.length; i++) { fn(this._p[i][1], this._p[i][0], this); }
    };
    URLSearchParamsShim.prototype.toString = function () {
        var parts = [];
        for (var i = 0; i < this._p.length; i++) { parts.push(encodeURIComponent(this._p[i][0]) + "=" + encodeURIComponent(this._p[i][1])); }
        return parts.join("&");
    };
    global.URLSearchParams = URLSearchParamsShim;

    /* ------------------------------------------------------------------ *
     * axios 子集
     * ------------------------------------------------------------------ */
    function mfBuildResponse(status, headersJSON, isJSON, body) {
        var headers = {};
        try { headers = JSON.parse(headersJSON) || {}; } catch (e) { headers = {}; }
        var data = body;
        // 不管 Content-Type 是什么都试一次 JSON.parse：酷我等接口回 text/plain
        // 但内容就是 JSON，不解析插件拿到的是字符串、取 abslist 就报错。
        // 解析失败就原样返回字符串，行为与原来一致。
        try { data = JSON.parse(body); } catch (e) { data = body; }
        return { data: data, status: status, statusText: String(status), headers: headers, config: {} };
    }

    function mfAxiosError(payload) {
        var msg = String(payload && payload.message ? payload.message : "网络请求失败");
        var err = new Error(msg);
        err.isAxiosError = true;
        err.__mfAxiosError = true;
        if (payload && payload.status !== undefined && payload.status !== null) {
            err.response = {
                status: payload.status,
                statusText: String(payload.status),
                headers: (payload.headers && typeof payload.headers === "object") ? payload.headers : {},
                data: payload.data !== undefined ? payload.data : null
            };
        }
        return err;
    }

    function mfRequest(method, url, config, data) {
        return new Promise(function (resolve, reject) {
            var opts = {}, k;
            if (config && typeof config === "object") {
                for (k in config) { if (Object.prototype.hasOwnProperty.call(config, k)) { opts[k] = config[k]; } }
            }
            if (data !== undefined && data !== null) { opts.data = data; }
            if (!opts.headers || typeof opts.headers !== "object") { opts.headers = {}; }
            var optionsJSON;
            try { optionsJSON = JSON.stringify(opts); }
            catch (e) { reject(new Error("请求参数无法序列化：" + mfErrorText(e))); return; }
            global.__mf_http(String(method).toUpperCase(), String(url), optionsJSON,
                function (status, headersJSON, isJSON, body) {
                    resolve(mfBuildResponse(status, headersJSON, isJSON, body));
                },
                function (payloadJSON) {
                    var payload = null;
                    try { payload = JSON.parse(String(payloadJSON)); } catch (e) { payload = { message: String(payloadJSON) }; }
                    reject(mfAxiosError(payload));
                });
        });
    }

    function mfMergeConfig(defaults, cfg) {
        var m = {}, i;
        if (defaults && typeof defaults === "object") { for (i in defaults) { if (Object.prototype.hasOwnProperty.call(defaults, i) && i !== "headers") { m[i] = defaults[i]; } } }
        if (cfg && typeof cfg === "object") { for (i in cfg) { if (Object.prototype.hasOwnProperty.call(cfg, i) && i !== "headers") { m[i] = cfg[i]; } } }
        var h = {}, j;
        var dh = (defaults && defaults.headers && typeof defaults.headers === "object") ? defaults.headers : {};
        var ch = (cfg && cfg.headers && typeof cfg.headers === "object") ? cfg.headers : {};
        for (j in dh) { if (Object.prototype.hasOwnProperty.call(dh, j)) { h[j] = dh[j]; } }
        for (j in ch) { if (Object.prototype.hasOwnProperty.call(ch, j)) { h[j] = ch[j]; } }
        m.headers = h;
        return m;
    }

    function mfAxios(configOrUrl, maybeConfig) {
        var c;
        if (typeof configOrUrl === "string") {
            c = mfMergeConfig(null, maybeConfig);
            c.url = configOrUrl;
        } else {
            c = mfMergeConfig(null, configOrUrl);
        }
        return mfRequest(c.method || "GET", c.url, c, c.data);
    }
    mfAxios.request = function (c) { return mfAxios(c); };
    mfAxios.get = function (url, config) { return mfRequest("GET", url, config, undefined); };
    mfAxios.delete = function (url, config) { return mfRequest("DELETE", url, config, undefined); };
    mfAxios.head = function (url, config) { return mfRequest("HEAD", url, config, undefined); };
    mfAxios.options = function (url, config) { return mfRequest("OPTIONS", url, config, undefined); };
    mfAxios.post = function (url, data, config) { return mfRequest("POST", url, config, data); };
    mfAxios.put = function (url, data, config) { return mfRequest("PUT", url, config, data); };
    mfAxios.patch = function (url, data, config) { return mfRequest("PATCH", url, config, data); };
    mfAxios.create = function (defaults) {
        function one(method, withBody) {
            if (withBody) {
                return function (url, data, config) {
                    var m = mfMergeConfig(defaults, config);
                    return mfRequest(method, url, m, data !== undefined ? data : m.data);
                };
            }
            return function (url, config) {
                var m = mfMergeConfig(defaults, config);
                return mfRequest(method, url, m, m.data);
            };
        }
        var api = one("GET", false);
        api.request = function (c) { var m = mfMergeConfig(defaults, c); return mfRequest(m.method || "GET", m.url, m, m.data); };
        api.get = one("GET", false);
        api.delete = one("DELETE", false);
        api.head = one("HEAD", false);
        api.options = one("OPTIONS", false);
        api.post = one("POST", true);
        api.put = one("PUT", true);
        api.patch = one("PATCH", true);
        api.defaults = defaults || {};
        return api;
    };
    mfAxios.isAxiosError = function (e) { return !!(e && e.__mfAxiosError); };
    mfAxios.default = mfAxios;
    var axiosModule = mfAxios;

    /* ------------------------------------------------------------------ *
     * fetch 子集（基于 axios）
     * ------------------------------------------------------------------ */
    function MFHeaders(init) {
        this._h = {};
        var k;
        if (init && typeof init === "object") { for (k in init) { if (Object.prototype.hasOwnProperty.call(init, k)) { this._h[String(k).toLowerCase()] = String(init[k]); } } }
    }
    MFHeaders.prototype.get = function (k) { var v = this._h[String(k).toLowerCase()]; return v === undefined ? null : v; };
    MFHeaders.prototype.has = function (k) { return this._h[String(k).toLowerCase()] !== undefined; };
    MFHeaders.prototype.set = function (k, v) { this._h[String(k).toLowerCase()] = String(v); };
    MFHeaders.prototype.forEach = function (fn) { for (var k in this._h) { if (Object.prototype.hasOwnProperty.call(this._h, k)) { fn(this._h[k], k); } } };
    global.Headers = MFHeaders;

    global.fetch = function (url, options) {
        options = options || {};
        var config = {
            headers: options.headers || {},
            method: options.method || "GET"
        };
        var body = (options.body !== undefined && options.body !== null) ? options.body : undefined;
        return mfRequest(String(config.method).toUpperCase(), String(url), config, body).then(function (res) {
            var headers = new MFHeaders(res.headers);
            return {
                ok: res.status >= 200 && res.status < 300,
                status: res.status,
                statusText: String(res.status),
                url: String(url),
                headers: headers,
                text: function () {
                    return Promise.resolve(typeof res.data === "string" ? res.data : (res.data === null || res.data === undefined ? "" : JSON.stringify(res.data)));
                },
                json: function () {
                    var text = (typeof res.data === "string") ? res.data : JSON.stringify(res.data);
                    try { return Promise.resolve(JSON.parse(text)); }
                    catch (e) { return Promise.reject(new Error("fetch: 响应不是合法 JSON")); }
                }
            };
        });
    };

    /* ------------------------------------------------------------------ *
     * cheerio 子集（HTML 解析 + 选择器）
     * ------------------------------------------------------------------ */
    var VOID_TAGS = { area: 1, base: 1, basefont: 1, br: 1, col: 1, embed: 1, frame: 1, hr: 1, img: 1, input: 1, link: 1, meta: 1, param: 1, source: 1, track: 1, wbr: 1 };
    var RAW_TAGS = { script: 1, style: 1, textarea: 1, title: 1, xmp: 1, iframe: 1, noembed: 1, noframes: 1, plaintext: 1 };
    var AUTO_CLOSE = { li: 1, p: 1, tr: 1, td: 1, th: 1, option: 1, dt: 1, dd: 1, thead: 1, tbody: 1, tfoot: 1 };

    function mfNode(name, attribs) { return { type: "tag", name: name, attribs: attribs || {}, children: [], parent: null }; }
    function mfTextNode(t) { return { type: "text", name: "", attribs: {}, children: [], data: String(t), parent: null }; }
    function mfAppend(parent, child) { child.parent = parent; parent.children.push(child); return child; }

    function mfDecodeEntities(s) {
        if (s.indexOf("&") < 0) { return s; }
        var MAP = { amp: "&", lt: "<", gt: ">", quot: "\"", apos: "'", nbsp: " " };
        return s.replace(/&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z][a-zA-Z0-9]*);?/g, function (m, code) {
            var cp, named;
            if (code.charAt(0) === "#") {
                if (code.charAt(1) === "x" || code.charAt(1) === "X") { cp = parseInt(code.substring(2), 16); }
                else { cp = parseInt(code.substring(1), 10); }
                if (isNaN(cp)) { return m; }
                try { return String.fromCodePoint ? String.fromCodePoint(cp) : String.fromCharCode(cp); } catch (e) { return m; }
            }
            named = MAP[code] !== undefined ? MAP[code] : (MAP[code.toLowerCase()] !== undefined ? MAP[code.toLowerCase()] : null);
            return named === null ? m : named;
        });
    }

    function mfParseHTML(html) {
        var src = String(html === undefined || html === null ? "" : html);
        var root = mfNode("[document]");
        var stack = [root];
        var i = 0, n = src.length;
        var text = "";
        function flushText() {
            if (text.length) { mfAppend(stack[stack.length - 1], mfTextNode(text)); text = ""; }
        }
        while (i < n) {
            var lt = src.indexOf("<", i);
            if (lt < 0) { text += src.slice(i); break; }
            if (lt > i) { text += src.slice(i, lt); }
            flushText();
            var next = src.charAt(lt + 1);
            if (next === "!") {
                if (src.substr(lt + 1, 3) === "!--") {
                    var ce = src.indexOf("-->", lt + 4);
                    i = ce < 0 ? n : ce + 3;
                } else {
                    var de = src.indexOf(">", lt + 1);
                    i = de < 0 ? n : de + 1;
                }
                continue;
            }
            if (next === "?") {
                var pe = src.indexOf(">", lt + 1);
                i = pe < 0 ? n : pe + 1;
                continue;
            }
            if (next === "/") {
                var ge = src.indexOf(">", lt + 2);
                if (ge < 0) { i = n; break; }
                var closeName = src.slice(lt + 2, ge).replace(/[^a-zA-Z0-9:-]/g, "").toLowerCase();
                for (var s = stack.length - 1; s > 0; s--) {
                    if (stack[s].name === closeName) { stack.length = s; break; }
                }
                i = ge + 1;
                continue;
            }
            if (!/[a-zA-Z]/.test(next)) { text += "<"; i = lt + 1; continue; }
            var j = lt + 1, tagName = "";
            while (j < n) {
                var c0 = src.charAt(j);
                if (/[\s/>]/.test(c0)) { break; }
                tagName += c0; j++;
            }
            tagName = tagName.toLowerCase().replace(/[^a-zA-Z0-9:-]/g, "");
            var attribs = {}, selfClose = false;
            while (j < n) {
                while (j < n && /\s/.test(src.charAt(j))) { j++; }
                if (j >= n) { break; }
                var ch = src.charAt(j);
                if (ch === ">") { j++; break; }
                if (ch === "/") { if (src.charAt(j + 1) === ">") { selfClose = true; j += 2; } else { j++; } break; }
                var ns = j;
                while (j < n && !/[\s=/>]/.test(src.charAt(j))) { j++; }
                var an = src.slice(ns, j).toLowerCase();
                if (!an) { j++; continue; }
                while (j < n && /\s/.test(src.charAt(j))) { j++; }
                var val = "";
                if (src.charAt(j) === "=") {
                    j++;
                    while (j < n && /\s/.test(src.charAt(j))) { j++; }
                    var q = src.charAt(j);
                    if (q === "\"" || q === "'") {
                        j++;
                        var ve = src.indexOf(q, j);
                        if (ve < 0) { ve = n; }
                        val = src.slice(j, ve);
                        j = ve + 1;
                    } else {
                        var vs = j;
                        while (j < n && !/[\s>]/.test(src.charAt(j))) { j++; }
                        val = src.slice(vs, j);
                    }
                }
                attribs[an] = mfDecodeEntities(val);
            }
            if (AUTO_CLOSE[tagName]) {
                while (stack.length > 1 && stack[stack.length - 1].name === tagName) { stack.length -= 1; }
            }
            var node = mfNode(tagName, attribs);
            mfAppend(stack[stack.length - 1], node);
            if (RAW_TAGS[tagName]) {
                var rest = src.slice(j);
                var rx = new RegExp("</\\s*" + tagName + "\\s*>", "i");
                var mm = rest.match(rx);
                var content = mm ? rest.slice(0, mm.index) : rest;
                if (content.length) { mfAppend(node, mfTextNode(content)); }
                i = j + content.length + (mm ? mm[0].length : 0);
                continue;
            }
            if (!selfClose && !VOID_TAGS[tagName]) { stack.push(node); }
            i = j;
        }
        flushText();
        return root;
    }

    function mfEscapeText(s) { return String(s).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;"); }
    function mfEscapeAttr(s) { return String(s).replace(/&/g, "&amp;").replace(/"/g, "&quot;"); }

    function mfOuterHTML(node) {
        if (!node) { return ""; }
        if (node.type === "text") { return node.data; }
        if (node.type === "comment") { return "<!--" + (node.data || "") + "-->"; }
        var attrs = "", k;
        for (k in node.attribs) {
            if (Object.prototype.hasOwnProperty.call(node.attribs, k)) { attrs += " " + k + "=\"" + mfEscapeAttr(node.attribs[k]) + "\""; }
        }
        if (VOID_TAGS[node.name]) { return "<" + node.name + attrs + ">"; }
        return "<" + node.name + attrs + ">" + mfInnerHTML(node) + "</" + node.name + ">";
    }
    function mfInnerHTML(node) {
        var s = "", i;
        if (!node) { return ""; }
        for (i = 0; i < node.children.length; i++) { s += mfOuterHTML(node.children[i]); }
        return s;
    }
    function mfTextOf(node) {
        if (!node) { return ""; }
        if (node.type === "text") { return node.data; }
        if (node.type === "comment") { return ""; }
        var s = "", i;
        for (i = 0; i < node.children.length; i++) { s += mfTextOf(node.children[i]); }
        return s;
    }
    function mfAllDescendants(node) {
        var out = [], i;
        for (i = 0; i < node.children.length; i++) {
            out.push(node.children[i]);
            out = out.concat(mfAllDescendants(node.children[i]));
        }
        return out;
    }
    function mfTagChildren(node) {
        var out = [], i;
        for (i = 0; i < node.children.length; i++) { if (node.children[i].type === "tag") { out.push(node.children[i]); } }
        return out;
    }
    function mfSiblings(node, all) {
        var p = node.parent;
        if (!p) { return []; }
        var out = [], i, kids = mfTagChildren(p), idx = kids.indexOf(node);
        if (all) {
            for (i = 0; i < kids.length; i++) { if (i !== idx) { out.push(kids[i]); } }
        } else if (idx >= 0 && idx + 1 < kids.length) {
            out.push(kids[idx + 1]);
        }
        return out;
    }
    function mfPrevSiblings(node, all) {
        var p = node.parent;
        if (!p) { return []; }
        var out = [], i, kids = mfTagChildren(p), idx = kids.indexOf(node);
        if (all) {
            for (i = 0; i < idx; i++) { out.push(kids[i]); }
        } else if (idx > 0) {
            out.push(kids[idx - 1]);
        }
        return out;
    }

    /* ---- 选择器 ---- */
    function mfSplitTop(sel, sep) {
        var out = [], buf = "", depth = 0, i, ch;
        for (i = 0; i < sel.length; i++) {
            ch = sel.charAt(i);
            if (ch === "(") { depth++; buf += ch; continue; }
            if (ch === ")") { depth--; buf += ch; continue; }
            if (ch === sep && depth === 0) { out.push(buf); buf = ""; continue; }
            buf += ch;
        }
        out.push(buf);
        return out;
    }

    function mfParseSimple(sel) {
        var out = { tag: null, id: null, classes: [], attrs: [], pseudos: [] };
        var s = String(sel), i = 0, m, am, pm, name, op, val, quote, end;
        m = /^[a-zA-Z*][a-zA-Z0-9_-]*/.exec(s);
        if (m) { out.tag = m[0].toLowerCase(); i = m[0].length; }
        while (i < s.length) {
            var ch = s.charAt(i);
            if (ch === "#") {
                m = /^([^.#:\[\]\s>+~,]+)/.exec(s.substring(i + 1));
                if (!m) { throw new Error("cheerio 选择器语法错误（# 后缺少名字）：" + sel); }
                out.id = m[1]; i += 1 + m[1].length; continue;
            }
            if (ch === ".") {
                m = /^([^.#:\[\]\s>+~,]+)/.exec(s.substring(i + 1));
                if (!m) { throw new Error("cheerio 选择器语法错误（. 后缺少类名）：" + sel); }
                out.classes.push(m[1]); i += 1 + m[1].length; continue;
            }
            if (ch === "[") {
                end = s.indexOf("]", i);
                if (end < 0) { throw new Error("cheerio 选择器语法错误（[ 没有闭合）：" + sel); }
                am = /^\s*([a-zA-Z0-9_\-:.]+)\s*(?:([~^$*|!]?=)\s*(?:"([^"]*)"|'([^']*)'|([^\]\s]*)))?\s*$/.exec(s.slice(i + 1, end));
                if (!am) { throw new Error("cheerio 选择器暂不支持的属性语法：" + s.slice(i, end + 1)); }
                name = am[1]; op = am[2] || null;
                val = am[3] !== undefined ? am[3] : (am[4] !== undefined ? am[4] : (am[5] !== undefined ? am[5] : null));
                out.attrs.push({ name: name, op: op, value: val });
                i = end + 1; continue;
            }
            if (ch === ":") {
                var rest = s.substring(i + 1);
                pm = /^([a-zA-Z][a-zA-Z0-9_-]*)(\(([^)]*)\))?/.exec(rest);
                if (!pm) { throw new Error("cheerio 选择器语法错误（: 后缺少伪类名）：" + sel); }
                out.pseudos.push({ name: pm[1].toLowerCase(), arg: pm[3] !== undefined ? pm[3] : null });
                i += 1 + pm[0].length; continue;
            }
            throw new Error("cheerio 暂不支持的选择器片段：" + s.substring(i) + "（完整选择器：" + sel + "）");
        }
        return out;
    }

    function mfHasClass(node, cls) {
        if (!node.attribs || !node.attribs["class"]) { return false; }
        var parts = String(node.attribs["class"]).split(/\s+/);
        for (var i = 0; i < parts.length; i++) { if (parts[i] === cls) { return true; } }
        return false;
    }

    function mfNthMatch(arg, idx1) {
        var a = String(arg === null || arg === undefined ? "1" : arg).replace(/\s/g, "");
        if (a === "odd") { return idx1 % 2 === 1; }
        if (a === "even") { return idx1 % 2 === 0; }
        if (/^-?\d+$/.test(a)) { return idx1 === parseInt(a, 10); }
        var m = /^([+-]?\d*)n([+-]\d+)?$/.exec(a);
        if (m) {
            var step = m[1] === "" ? 1 : (m[1] === "+" ? 1 : parseInt(m[1], 10));
            var off = m[2] ? parseInt(m[2], 10) : 0;
            if (step === 0) { return idx1 === off; }
            var k = (idx1 - off) / step;
            return k >= 1 && Math.abs(k - Math.round(k)) < 1e-9;
        }
        throw new Error("cheerio 暂不支持 nth 参数：" + arg);
    }

    function mfIndexOfType(node) {
        var p = node.parent;
        if (!p) { return 1; }
        var kids = mfTagChildren(p), i, n = 0;
        for (i = 0; i < kids.length; i++) {
            if (kids[i].name === node.name) {
                n++;
                if (kids[i] === node) { return n; }
            }
        }
        return n;
    }

    function mfMatchPseudo(node, p, all) {
        var name = p.name, arg = p.arg, kids, idx;
        switch (name) {
            case "first-child": kids = node.parent ? mfTagChildren(node.parent) : []; return kids.length > 0 && kids[0] === node;
            case "last-child": kids = node.parent ? mfTagChildren(node.parent) : []; return kids.length > 0 && kids[kids.length - 1] === node;
            case "only-child": kids = node.parent ? mfTagChildren(node.parent) : []; return kids.length === 1 && kids[0] === node;
            case "nth-child": idx = node.parent ? mfTagChildren(node.parent).indexOf(node) : -1; return idx >= 0 && mfNthMatch(arg === null ? "1" : arg, idx + 1);
            case "nth-last-child": kids = node.parent ? mfTagChildren(node.parent) : []; idx = kids.indexOf(node); return idx >= 0 && mfNthMatch(arg === null ? "1" : arg, kids.length - idx);
            case "nth-of-type": return mfNthMatch(arg === null ? "1" : arg, mfIndexOfType(node));
            case "first-of-type": return mfIndexOfType(node) === 1;
            case "last-of-type": kids = node.parent ? mfTagChildren(node.parent) : []; idx = -1;
                for (var i = kids.length - 1; i >= 0; i--) { if (kids[i].name === node.name) { idx = i; break; } }
                return idx >= 0 && kids[idx] === node;
            case "only-of-type": kids = node.parent ? mfTagChildren(node.parent) : [];
                var cnt = 0; for (var i2 = 0; i2 < kids.length; i2++) { if (kids[i2].name === node.name) { cnt++; } }
                return cnt === 1;
            case "empty": return mfTagChildren(node).length === 0 && (!node.children || node.children.length === 0);
            case "header": return /^h[1-6]$/.test(node.name);
            case "contains": return mfTextOf(node).indexOf(String(arg === null ? "" : arg)) >= 0;
            case "has": return mfSelectIn(node, String(arg === null ? "" : arg)).length > 0;
            case "not": return !mfMatchAny(node, String(arg === null ? "" : arg));
            case "eq": return all.indexOf(node) === parseInt(String(arg === null ? "0" : arg), 10);
            case "first": return all.indexOf(node) === 0;
            case "last": return all.indexOf(node) === all.length - 1;
            case "gt": return all.indexOf(node) > parseInt(String(arg === null ? "0" : arg), 10);
            case "lt": return all.indexOf(node) < parseInt(String(arg === null ? "0" : arg), 10);
            case "even": return all.indexOf(node) % 2 === 0;
            case "odd": return all.indexOf(node) % 2 === 1;
            default:
                throw new Error("cheerio 暂不支持的伪类 :" + name + "（宿主子集实现）");
        }
    }

    function mfMatchSimple(node, p, all) {
        if (!node || node.type !== "tag") { return false; }
        if (p.tag && p.tag !== "*" && node.name !== p.tag) { return false; }
        if (p.id && (!node.attribs || node.attribs.id !== p.id)) { return false; }
        var i;
        for (i = 0; i < p.classes.length; i++) { if (!mfHasClass(node, p.classes[i])) { return false; } }
        for (i = 0; i < p.attrs.length; i++) {
            var a = p.attrs[i];
            var has = !!(node.attribs && Object.prototype.hasOwnProperty.call(node.attribs, a.name));
            if (!a.op) { if (!has) { return false; } continue; }
            var av = has ? String(node.attribs[a.name]) : "";
            var want = a.value === null ? "" : String(a.value);
            switch (a.op) {
                case "=": if (av !== want) { return false; } break;
                case "!=": if (av === want) { return false; } break;
                case "^=": if (av.indexOf(want) !== 0) { return false; } break;
                case "$=": if (av.length < want.length || av.lastIndexOf(want) !== av.length - want.length) { return false; } break;
                case "*=": if (av.indexOf(want) < 0) { return false; } break;
                case "~=": if (av.split(/\s+/).indexOf(want) < 0) { return false; } break;
                case "|=": if (av !== want && av.indexOf(want + "-") !== 0) { return false; } break;
                default: throw new Error("cheerio 暂不支持的属性运算符 " + a.op);
            }
        }
        for (i = 0; i < p.pseudos.length; i++) { if (!mfMatchPseudo(node, p.pseudos[i], all)) { return false; } }
        return true;
    }

    function mfMatchAny(node, selector) {
        var groups = mfSplitTop(String(selector).trim(), ","), g;
        for (g = 0; g < groups.length; g++) {
            if (!groups[g].trim()) { continue; }
            if (mfMatchSimple(node, mfParseSimple(groups[g].trim()), [node])) { return true; }
        }
        return false;
    }

    function mfParseCompound(sel) {
        var s = String(sel).trim().replace(/\s+/g, " ");
        var parts = [], buf = "", comb = null, i = 0, depth;
        function flush() {
            var b = buf.trim();
            if (b.length) { parts.push({ sel: b, comb: comb }); comb = null; }
            buf = "";
        }
        while (i < s.length) {
            var ch = s.charAt(i);
            if (ch === " ") { flush(); if (comb === null) { comb = " "; } i++; continue; }
            if (ch === ">" || ch === "+" || ch === "~") { flush(); comb = ch; i++; continue; }
            if (ch === "(") {
                depth = 1;
                var j = i + 1;
                while (j < s.length && depth > 0) {
                    if (s.charAt(j) === "(") { depth++; }
                    else if (s.charAt(j) === ")") { depth--; }
                    j++;
                }
                buf += s.slice(i, j);
                i = j;
                continue;
            }
            buf += ch;
            i++;
        }
        flush();
        return parts;
    }

    function mfSelectIn(root, selector) {
        var sel = String(selector === undefined || selector === null ? "" : selector).trim();
        if (!sel) { throw new Error("cheerio 选择器为空"); }
        if (!root || !root.children) { return []; }
        var groups = mfSplitTop(sel, ","), out = [], g, gi, seen = {};
        for (g = 0; g < groups.length; g++) {
            if (!groups[g].trim()) { throw new Error("cheerio 选择器语法错误（多余的逗号）：" + selector); }
            var parts = mfParseCompound(groups[g]);
            if (!parts.length) { throw new Error("cheerio 选择器为空：" + selector); }
            if (parts[0].comb !== null && parts[0].comb !== " ") {
                throw new Error("cheerio 选择器不能以 '" + parts[0].comb + "' 开头：" + selector);
            }
            var i, k, matched = [], cand;
            var all = mfAllDescendants(root);
            var parsed0 = mfParseSimple(parts[0].sel);
            for (i = 0; i < all.length; i++) {
                if (all[i].type === "tag" && mfMatchSimple(all[i], parsed0, all)) { matched.push(all[i]); }
            }
            for (i = 1; i < parts.length; i++) {
                var p = parts[i];
                var parsed = mfParseSimple(p.sel);
                var next = [];
                for (k = 0; k < matched.length; k++) {
                    if (p.comb === ">") { cand = mfTagChildren(matched[k]); }
                    else if (p.comb === "+") { cand = mfSiblings(matched[k], false); }
                    else if (p.comb === "~") { cand = mfSiblings(matched[k], true); }
                    else { cand = mfAllDescendants(matched[k]); }
                    for (var c = 0; c < cand.length; c++) {
                        if (cand[c].type === "tag" && mfMatchSimple(cand[c], parsed, cand) && next.indexOf(cand[c]) < 0) { next.push(cand[c]); }
                    }
                }
                matched = next;
            }
            for (gi = 0; gi < matched.length; gi++) {
                var node = matched[gi];
                if (!seen[node.__mfUid || (node.__mfUid = ++mfUidCounter)]) {
                    seen[node.__mfUid] = 1;
                    out.push(node);
                }
            }
        }
        return out;
    }
    var mfUidCounter = 0;

    function mfMakeCheerio(root) {
        function MFC(nodes) {
            this._nodes = nodes || [];
            this.length = this._nodes.length;
            for (var i = 0; i < this._nodes.length; i++) { this[i] = this._nodes[i]; }
        }
        var proto = MFC.prototype;
        proto._wrap = function (arr) { return new MFC(arr || []); };
        proto.each = function (fn) {
            for (var i = 0; i < this._nodes.length; i++) {
                if (fn.call(this._nodes[i], i, this._nodes[i]) === false) { break; }
            }
            return this;
        };
        proto.map = function (fn) {
            var out = [], i, v;
            for (i = 0; i < this._nodes.length; i++) {
                v = fn.call(this._nodes[i], i, this._nodes[i]);
                if (v !== null && v !== undefined) { out.push(v); }
            }
            return this._wrap(out);
        };
        proto.toArray = function () { return this._nodes.slice(); };
        proto.get = function (i) {
            if (i === undefined || i === null) { return this._nodes.slice(); }
            return this._nodes[i < 0 ? this._nodes.length + i : i];
        };
        proto.eq = function (i) {
            var n = this._nodes[i < 0 ? this._nodes.length + i : i];
            return this._wrap(n ? [n] : []);
        };
        proto.first = function () { return this.eq(0); };
        proto.last = function () { return this.eq(this._nodes.length - 1); };
        proto.slice = function (a, b) {
            var arr = this._nodes.slice(a === undefined ? 0 : a, b === undefined ? this._nodes.length : b);
            return this._wrap(arr);
        };
        proto.text = function () {
            var s = "", i;
            for (i = 0; i < this._nodes.length; i++) { s += mfTextOf(this._nodes[i]); }
            return s;
        };
        proto.html = function () { return this._nodes.length ? mfInnerHTML(this._nodes[0]) : null; };
        proto.attr = function (name, value) {
            var i, k;
            if (value === undefined) {
                if (name && typeof name === "object") {
                    for (k in name) { if (Object.prototype.hasOwnProperty.call(name, k)) { this.attr(k, name[k]); } }
                    return this;
                }
                if (!this._nodes.length) { return undefined; }
                if (this._nodes[0].type !== "tag") { return undefined; }
                return this._nodes[0].attribs ? this._nodes[0].attribs[String(name)] : undefined;
            }
            for (i = 0; i < this._nodes.length; i++) {
                if (this._nodes[i].type === "tag") { this._nodes[i].attribs[String(name)] = String(value); }
            }
            return this;
        };
        proto.removeAttr = function (name) {
            for (var i = 0; i < this._nodes.length; i++) {
                if (this._nodes[i].type === "tag" && this._nodes[i].attribs) { delete this._nodes[i].attribs[String(name)]; }
            }
            return this;
        };
        proto.data = function (key) {
            if (!this._nodes.length) { return undefined; }
            var at = this._nodes[0].attribs || {};
            if (key === undefined) { return at; }
            return at["data-" + String(key)];
        };
        proto.hasClass = function (cls) {
            for (var i = 0; i < this._nodes.length; i++) { if (mfHasClass(this._nodes[i], String(cls))) { return true; } }
            return false;
        };
        proto.find = function (selector) {
            var out = [], i, k, found;
            for (i = 0; i < this._nodes.length; i++) {
                found = mfSelectIn(this._nodes[i], selector);
                for (k = 0; k < found.length; k++) { if (out.indexOf(found[k]) < 0) { out.push(found[k]); } }
            }
            return this._wrap(out);
        };
        proto.children = function (selector) {
            var out = [], i, k, kids;
            for (i = 0; i < this._nodes.length; i++) {
                kids = mfTagChildren(this._nodes[i]);
                for (k = 0; k < kids.length; k++) {
                    if ((!selector || mfMatchAny(kids[k], selector)) && out.indexOf(kids[k]) < 0) { out.push(kids[k]); }
                }
            }
            return this._wrap(out);
        };
        proto.contents = function () {
            var out = [], i, k;
            for (i = 0; i < this._nodes.length; i++) {
                for (k = 0; k < this._nodes[i].children.length; k++) { out.push(this._nodes[i].children[k]); }
            }
            return this._wrap(out);
        };
        proto.parent = function (selector) {
            var out = [], i;
            for (i = 0; i < this._nodes.length; i++) {
                var p = this._nodes[i].parent;
                if (p && p.type === "tag" && (!selector || mfMatchAny(p, selector)) && out.indexOf(p) < 0) { out.push(p); }
            }
            return this._wrap(out);
        };
        proto.parents = function (selector) {
            var out = [], i, p;
            for (i = 0; i < this._nodes.length; i++) {
                p = this._nodes[i].parent;
                while (p && p.type === "tag") {
                    if ((!selector || mfMatchAny(p, selector)) && out.indexOf(p) < 0) { out.push(p); }
                    p = p.parent;
                }
            }
            return this._wrap(out);
        };
        proto.closest = function (selector) {
            var out = [], i, p;
            for (i = 0; i < this._nodes.length; i++) {
                p = this._nodes[i];
                while (p && p.type === "tag") {
                    if (mfMatchAny(p, selector) && out.indexOf(p) < 0) { out.push(p); break; }
                    p = p.parent;
                }
            }
            return this._wrap(out);
        };
        proto.next = function (selector) {
            var out = [], i, k, s;
            for (i = 0; i < this._nodes.length; i++) {
                s = mfSiblings(this._nodes[i], false);
                for (k = 0; k < s.length; k++) {
                    if ((!selector || mfMatchAny(s[k], selector)) && out.indexOf(s[k]) < 0) { out.push(s[k]); }
                }
            }
            return this._wrap(out);
        };
        proto.nextAll = function (selector) {
            var out = [], i, k, s;
            for (i = 0; i < this._nodes.length; i++) {
                s = mfSiblings(this._nodes[i], true);
                for (k = 0; k < s.length; k++) {
                    if ((!selector || mfMatchAny(s[k], selector)) && out.indexOf(s[k]) < 0) { out.push(s[k]); }
                }
            }
            return this._wrap(out);
        };
        proto.prev = function (selector) {
            var out = [], i, k, s;
            for (i = 0; i < this._nodes.length; i++) {
                s = mfPrevSiblings(this._nodes[i], false);
                for (k = 0; k < s.length; k++) {
                    if ((!selector || mfMatchAny(s[k], selector)) && out.indexOf(s[k]) < 0) { out.push(s[k]); }
                }
            }
            return this._wrap(out);
        };
        proto.prevAll = function (selector) {
            var out = [], i, k, s;
            for (i = 0; i < this._nodes.length; i++) {
                s = mfPrevSiblings(this._nodes[i], true);
                for (k = 0; k < s.length; k++) {
                    if ((!selector || mfMatchAny(s[k], selector)) && out.indexOf(s[k]) < 0) { out.push(s[k]); }
                }
            }
            return this._wrap(out);
        };
        proto.siblings = function (selector) {
            var out = [], i, k, kids, p;
            for (i = 0; i < this._nodes.length; i++) {
                p = this._nodes[i].parent;
                if (!p) { continue; }
                kids = mfTagChildren(p);
                for (k = 0; k < kids.length; k++) {
                    if (kids[k] !== this._nodes[i] && (!selector || mfMatchAny(kids[k], selector)) && out.indexOf(kids[k]) < 0) { out.push(kids[k]); }
                }
            }
            return this._wrap(out);
        };
        proto.filter = function (arg) {
            var out = [], i;
            if (typeof arg === "function") {
                for (i = 0; i < this._nodes.length; i++) { if (arg.call(this._nodes[i], i, this._nodes[i])) { out.push(this._nodes[i]); } }
            } else if (arg && arg._nodes) {
                return this._wrap(arg._nodes.slice());
            } else {
                for (i = 0; i < this._nodes.length; i++) { if (mfMatchAny(this._nodes[i], arg)) { out.push(this._nodes[i]); } }
            }
            return this._wrap(out);
        };
        proto.not = function (selector) {
            var out = [], i;
            for (i = 0; i < this._nodes.length; i++) { if (!mfMatchAny(this._nodes[i], selector)) { out.push(this._nodes[i]); } }
            return this._wrap(out);
        };
        proto.is = function (selector) {
            for (var i = 0; i < this._nodes.length; i++) { if (mfMatchAny(this._nodes[i], selector)) { return true; } }
            return false;
        };
        proto.index = function () {
            if (!this._nodes.length) { return -1; }
            var p = this._nodes[0].parent;
            if (!p) { return -1; }
            return mfTagChildren(p).indexOf(this._nodes[0]);
        };
        proto.addClass = function (cls) {
            for (var i = 0; i < this._nodes.length; i++) {
                if (this._nodes[i].type !== "tag") { continue; }
                var cur = this._nodes[i].attribs["class"] || "";
                if (cur.split(/\s+/).indexOf(String(cls)) < 0) { this._nodes[i].attribs["class"] = (cur ? cur + " " : "") + String(cls); }
            }
            return this;
        };
        proto.toString = function () { return this._nodes.length ? mfOuterHTML(this._nodes[0]) : ""; };

        function $(selector, context) {
            var base = root, i;
            if (context && context._nodes && context._nodes.length) { base = context._nodes[0]; }
            else if (context && context.type === "tag") { base = context; }
            if (selector === undefined || selector === null || selector === "") { return new MFC([]); }
            if (typeof selector === "string") {
                var s = String(selector).trim();
                if (s.charAt(0) === "<") { return new MFC(mfTagChildren(mfParseHTML(s))); }
                return new MFC(mfSelectIn(base, s));
            }
            if (selector && selector._nodes) { return new MFC(selector._nodes.slice()); }
            if (selector && selector.type === "tag") { return new MFC([selector]); }
            if (selector && typeof selector.length === "number") {
                var arr = [];
                for (i = 0; i < selector.length; i++) { arr.push(selector[i]); }
                return new MFC(arr);
            }
            throw new Error("cheerio: 不支持的参数类型");
        }
        $.root = function () { return new MFC([root]); };
        $.html = function (v) {
            if (v === undefined) { return mfInnerHTML(root); }
            root.children = [];
            mfAppend(root, mfTextNode(String(v)));
            return $;
        };
        $.text = function () { return mfTextOf(root); };
        $._root = root;
        $._make = mfMakeCheerio;
        return $;
    }

    var cheerioModule = {
        load: function (html, options) {
            return mfMakeCheerio(mfParseHTML(html === undefined || html === null ? "" : html));
        },
        version: "1.0.0-mf-subset"
    };
    cheerioModule.default = cheerioModule;

    /* ------------------------------------------------------------------ *
     * crypto-js 子集
     * ------------------------------------------------------------------ */
    function mfCryptoModule() {
        function WA(hex) {
            this.hex = hex || "";
            this.sigBytes = Math.floor((this.hex.length) / 2);
            this.words = [];
        }
        WA.prototype.toString = function (enc) {
            var nm;
            if (enc === undefined || enc === null) { nm = "Hex"; }
            else if (typeof enc === "string") { nm = enc; }
            else { nm = enc.name || "Hex"; }
            if (nm === "Hex") { return this.hex; }
            if (nm === "Base64" || nm === "Base64url") { return global.__mf_conv(this.hex, "hex", "base64"); }
            if (nm === "Utf8" || nm === "Utf16" || nm === "Utf16LE" || nm === "Latin1") { return global.__mf_conv(this.hex, "hex", "utf8"); }
            return this.hex;
        };
        WA.prototype.concat = function (other) { return new WA(this.hex + ((other && other.hex) || "")); };
        WA.prototype.clone = function () { return new WA(this.hex); };
        WA.prototype.toString2 = undefined;

        function toWA(v) {
            if (v === null || v === undefined) { return new WA(""); }
            if (v instanceof WA) { return v; }
            if (typeof v === "string") { return new WA(global.__mf_conv(v, "utf8", "hex")); }
            if (typeof v === "number") { return new WA(global.__mf_conv(String(v), "utf8", "hex")); }
            if (typeof v === "boolean") { return new WA(global.__mf_conv(v ? "true" : "false", "utf8", "hex")); }
            throw new Error("crypto-js: 不支持的数据类型");
        }

        var encoders = {
            Hex: {
                name: "Hex",
                parse: function (s) { return new WA(global.__mf_conv(String(s), "hex", "hex")); },
                stringify: function (wa) { return toWA(wa).hex; }
            },
            Utf8: {
                name: "Utf8",
                parse: function (s) { return new WA(global.__mf_conv(String(s), "utf8", "hex")); },
                stringify: function (wa) { return global.__mf_conv(toWA(wa).hex, "hex", "utf8"); }
            },
            Utf16: {
                name: "Utf16",
                parse: function (s) { return new WA(global.__mf_conv(String(s), "utf8", "hex")); },
                stringify: function (wa) { return global.__mf_conv(toWA(wa).hex, "hex", "utf8"); }
            },
            Latin1: {
                name: "Latin1",
                parse: function (s) { return new WA(global.__mf_conv(String(s), "latin1", "hex")); },
                stringify: function (wa) { return global.__mf_conv(toWA(wa).hex, "hex", "latin1"); }
            },
            Base64: {
                name: "Base64",
                parse: function (s) { return new WA(global.__mf_conv(String(s), "base64", "hex")); },
                stringify: function (wa) { return global.__mf_conv(toWA(wa).hex, "hex", "base64"); }
            }
        };

        function mkHash(algo) {
            return function (message) {
                var wa = toWA(message);
                var hex = global.__mf_hash(algo, wa.hex, true);
                if (!hex) { throw new Error("crypto-js: 摘要计算失败，宿主可能不支持算法 " + algo); }
                return new WA(hex);
            };
        }
        function mkHmac(algo) {
            return function (message, key) {
                var m = toWA(message);
                var k = toWA(key);
                var hex = global.__mf_hmac(algo, m.hex, k.hex, true, true);
                if (!hex) { throw new Error("crypto-js: HMAC 计算失败，宿主可能不支持算法 " + algo); }
                return new WA(hex);
            };
        }

        function CipherParams(ctHex, ivHex, saltHex) {
            this.ciphertext = new WA(ctHex || "");
            this.iv = ivHex ? new WA(ivHex) : undefined;
            this.salt = saltHex ? new WA(saltHex) : undefined;
            this.key = undefined;
            this.algorithm = undefined;
        }
        CipherParams.prototype.toString = function (enc) {
            var nm;
            if (enc === undefined || enc === null) { nm = "Base64"; }
            else if (typeof enc === "string") { nm = enc; }
            else { nm = enc.name || "Base64"; }
            if (nm === "Base64") {
                if (this.salt && this.salt.hex) {
                    return global.__mf_conv(global.__mf_conv("Salted__", "utf8", "hex") + this.salt.hex + this.ciphertext.hex, "hex", "base64");
                }
                return global.__mf_conv(this.ciphertext.hex, "hex", "base64");
            }
            if (nm === "Hex") { return this.ciphertext.hex; }
            throw new Error("crypto-js: 暂不支持的 CipherParams 输出编码 " + nm);
        };

        function aesEncrypt(message, key, cfg) {
            cfg = cfg || {};
            var pt = toWA(message);
            var keyIsHex = (key instanceof WA);
            var keyStr = keyIsHex ? key.hex : String(key === undefined || key === null ? "" : key);
            var ivHex = cfg.iv ? toWA(cfg.iv).hex : "";
            var res = global.__mf_aes_enc(pt.hex, keyStr, keyIsHex, ivHex);
            var obj = null;
            try { obj = JSON.parse(String(res)); } catch (e) { throw new Error("AES 加密失败：宿主返回值异常"); }
            if (!obj || !obj.ok) { throw new Error("AES 加密失败：" + ((obj && obj.error) || "未知原因")); }
            return new CipherParams(obj.ct, obj.iv, obj.salt);
        }
        function aesDecrypt(cipher, key, cfg) {
            cfg = cfg || {};
            var ctHex, saltHex = "", ivHex = "";
            if (cipher && cipher.ciphertext) {
                ctHex = cipher.ciphertext.hex || "";
                saltHex = (cipher.salt && cipher.salt.hex) || "";
                ivHex = (cipher.iv && cipher.iv.hex) || (cfg.iv ? toWA(cfg.iv).hex : "");
            } else if (typeof cipher === "string") {
                var raw = global.__mf_conv(String(cipher), "base64", "hex");
                var head = global.__mf_conv("Salted__", "utf8", "hex");
                if (raw.indexOf(head) === 0) {
                    saltHex = raw.substring(head.length, head.length + 16);
                    ctHex = raw.substring(head.length + 16);
                } else {
                    ctHex = raw;
                }
                ivHex = cfg.iv ? toWA(cfg.iv).hex : "";
            } else if (cipher && typeof cipher === "object" && cipher.hex) {
                ctHex = cipher.hex;
                ivHex = cfg.iv ? toWA(cfg.iv).hex : "";
            } else {
                throw new Error("AES 解密：不支持的密文类型");
            }
            var keyIsHex = (key instanceof WA);
            var keyStr = keyIsHex ? key.hex : String(key === undefined || key === null ? "" : key);
            var res = global.__mf_aes_dec(ctHex, keyStr, keyIsHex, ivHex, saltHex);
            var obj = null;
            try { obj = JSON.parse(String(res)); } catch (e) { throw new Error("AES 解密失败：宿主返回值异常"); }
            if (!obj || !obj.ok) { throw new Error("AES 解密失败：" + ((obj && obj.error) || "密钥或模式不匹配")); }
            return new WA(obj.hex);
        }

        var AES = { encrypt: aesEncrypt, decrypt: aesDecrypt };
        var DES = {
            encrypt: function () { throw new Error("crypto-js: 暂不支持 DES（宿主子集实现）"); },
            decrypt: function () { throw new Error("crypto-js: 暂不支持 DES（宿主子集实现）"); }
        };
        var TripleDES = {
            encrypt: function () { throw new Error("crypto-js: 暂不支持 TripleDES（宿主子集实现）"); },
            decrypt: function () { throw new Error("crypto-js: 暂不支持 TripleDES（宿主子集实现）"); }
        };
        var Rabbit = {
            encrypt: function () { throw new Error("crypto-js: 暂不支持 Rabbit（宿主子集实现）"); },
            decrypt: function () { throw new Error("crypto-js: 暂不支持 Rabbit（宿主子集实现）"); }
        };
        var RC4 = {
            encrypt: function () { throw new Error("crypto-js: 暂不支持 RC4（宿主子集实现）"); },
            decrypt: function () { throw new Error("crypto-js: 暂不支持 RC4（宿主子集实现）"); }
        };

        var lib = {
            WordArray: WA,
            CipherParams: CipherParams,
            Base: { extend: function (o) { return o; } }
        };

        var cryptoJs = {
            lib: lib,
            enc: encoders,
            algo: {},
            mode: { CBC: { name: "CBC" }, ECB: { name: "ECB" }, CFB: { name: "CFB" }, OFB: { name: "OFB" }, CTR: { name: "CTR" } },
            pad: { Pkcs7: { name: "Pkcs7" }, Iso97971: { name: "Iso97971" }, AnsiX923: { name: "AnsiX923" }, Iso10126: { name: "Iso10126" }, ZeroPadding: { name: "ZeroPadding" }, NoPadding: { name: "NoPadding" } },
            format: { OpenSSL: { name: "OpenSSL" }, Hex: { name: "Hex" } },
            MD5: mkHash("md5"),
            SHA1: mkHash("sha1"),
            SHA224: mkHash("sha224"),
            SHA256: mkHash("sha256"),
            SHA384: mkHash("sha384"),
            SHA512: mkHash("sha512"),
            SHA3: function () { throw new Error("crypto-js: 暂不支持 SHA3（宿主子集实现）"); },
            RIPEMD160: function () { throw new Error("crypto-js: 暂不支持 RIPEMD160（宿主子集实现）"); },
            HmacMD5: mkHmac("md5"),
            HmacSHA1: mkHmac("sha1"),
            HmacSHA224: mkHmac("sha224"),
            HmacSHA256: mkHmac("sha256"),
            HmacSHA384: mkHmac("sha384"),
            HmacSHA512: mkHmac("sha512"),
            AES: AES,
            DES: DES,
            TripleDES: TripleDES,
            Rabbit: Rabbit,
            RC4: RC4,
            PBKDF2: function () { throw new Error("crypto-js: 暂不支持 PBKDF2（宿主子集实现）"); },
            EvpKDF: function () { throw new Error("crypto-js: 暂不支持 EvpKDF（宿主子集实现）"); }
        };
        cryptoJs.default = cryptoJs;
        return cryptoJs;
    }
    var cryptoJsModule = mfCryptoModule();

    /* ------------------------------------------------------------------ *
     * node crypto 子集
     * ------------------------------------------------------------------ */
    function mfHashAlgoName(a) {
        var s = String(a || "").toLowerCase().replace(/[^a-z0-9]/g, "");
        if (s === "md5" || s === "sha1" || s === "sha224" || s === "sha256" || s === "sha384" || s === "sha512") { return s; }
        throw new Error("crypto: 暂不支持的摘要算法 " + a + "（宿主只提供 md5/sha1/sha224/sha256/sha384/sha512）");
    }
    var nodeCryptoModule = {
        createHash: function (algo) {
            var algoName = mfHashAlgoName(algo);
            var chunks = [];
            var api = {
                update: function (d) {
                    if (d === null || d === undefined) { return api; }
                    chunks.push(global.__mf_conv(String(d), "utf8", "hex"));
                    return api;
                },
                digest: function (enc) {
                    var hex = global.__mf_hash(algoName, chunks.join(""), true);
                    if (!enc || enc === "hex") { return hex; }
                    if (enc === "base64") { return global.__mf_conv(hex, "hex", "base64"); }
                    if (enc === "base64url") { return global.__mf_conv(hex, "hex", "base64"); }
                    if (enc === "latin1" || enc === "binary") { return global.__mf_conv(hex, "hex", "latin1"); }
                    return hex;
                }
            };
            return api;
        },
        createHmac: function (algo, key) {
            var algoName = mfHashAlgoName(algo);
            var keyHex = global.__mf_conv(String(key === undefined || key === null ? "" : key), "utf8", "hex");
            var chunks = [];
            var api = {
                update: function (d) {
                    if (d === null || d === undefined) { return api; }
                    chunks.push(global.__mf_conv(String(d), "utf8", "hex"));
                    return api;
                },
                digest: function (enc) {
                    var hex = global.__mf_hmac(algoName, chunks.join(""), keyHex, true, true);
                    if (!enc || enc === "hex") { return hex; }
                    if (enc === "base64") { return global.__mf_conv(hex, "hex", "base64"); }
                    if (enc === "latin1" || enc === "binary") { return global.__mf_conv(hex, "hex", "latin1"); }
                    return hex;
                }
            };
            return api;
        },
        randomBytes: function (n) { return new MFBuffer(global.__mf_random_hex(Math.max(0, n | 0))); }
    };
    nodeCryptoModule.default = nodeCryptoModule;

    /* ------------------------------------------------------------------ *
     * querystring / qs 子集
     * ------------------------------------------------------------------ */
    var querystringModule = {
        escape: function (s) { return encodeURIComponent(String(s)); },
        unescape: function (s) { return decodeURIComponent(String(s)); },
        stringify: function (obj, sep, eq) {
            sep = sep === undefined ? "&" : sep;
            eq = eq === undefined ? "=" : eq;
            var parts = [], k;
            if (!obj) { return ""; }
            for (k in obj) {
                if (Object.prototype.hasOwnProperty.call(obj, k)) { parts.push(encodeURIComponent(k) + eq + encodeURIComponent(String(obj[k]))); }
            }
            return parts.join(sep);
        },
        parse: function (s) {
            var out = {}, segs = String(s || "").split("&"), i, kv;
            for (i = 0; i < segs.length; i++) {
                if (!segs[i]) { continue; }
                kv = segs[i].split("=");
                out[decodeURIComponent(kv[0] || "")] = decodeURIComponent(kv[1] || "");
            }
            return out;
        }
    };
    querystringModule.default = querystringModule;

    /* ------------------------------------------------------------------ *
     * dayjs 子集
     * ------------------------------------------------------------------ */
    function mfPad2(n) { return n < 10 ? "0" + n : String(n); }
    var MONTHS_LONG = ["January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"];
    var MONTHS_SHORT = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];
    var DAYS_LONG = ["Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"];
    var DAYS_SHORT = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"];

    function mfParseByFormat(s, fmt) {
        var NAMES = ["YYYY", "YY", "MMMM", "MMM", "MM", "M", "DD", "D", "HH", "H", "mm", "m", "ss", "s", "SSS"];
        var pattern = "", names = [], i = 0, k;
        while (i < fmt.length) {
            var hit = null;
            for (k = 0; k < NAMES.length; k++) {
                if (fmt.substr(i, NAMES[k].length) === NAMES[k]) { hit = NAMES[k]; break; }
            }
            if (hit) {
                pattern += "(\\d{" + ((hit === "M" || hit === "D" || hit === "H" || hit === "m" || hit === "s") ? "1,2" : (hit === "YYYY" ? "4" : (hit === "SSS" ? "3" : "2"))) + "})";
                names.push(hit);
                i += hit.length;
            } else {
                pattern += fmt.charAt(i).replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
                i++;
            }
        }
        var m = new RegExp("^" + pattern + "$").exec(s);
        if (!m) { return new Date(NaN); }
        var y = new Date().getFullYear(), mo = 0, d = 1, h = 0, mi = 0, se = 0, ms = 0;
        for (k = 0; k < names.length; k++) {
            var v = parseInt(m[k + 1], 10);
            if (isNaN(v)) { v = 0; }
            switch (names[k]) {
                case "YYYY": y = v; break;
                case "YY": y = v > 68 ? 1900 + v : 2000 + v; break;
                case "MMMM": case "MMM": case "MM": case "M": mo = v - 1; break;
                case "DD": case "D": d = v; break;
                case "HH": case "H": h = v; break;
                case "mm": case "m": mi = v; break;
                case "ss": case "s": se = v; break;
                case "SSS": ms = v; break;
            }
        }
        return new Date(y, mo, d, h, mi, se, ms);
    }

    function mfParseDate(input, fmt) {
        if (input === undefined || input === null) { return new Date(); }
        if (input instanceof Date) { return new Date(input.getTime()); }
        if (typeof input === "number") { return new Date(input); }
        if (typeof input === "object" && input._isMfDay) { return new Date(input._d.getTime()); }
        if (typeof input === "string") {
            var s = String(input).trim();
            if (!s) { return new Date(NaN); }
            if (fmt && typeof fmt === "string") { return mfParseByFormat(s, fmt); }
            var m = /^(\d{4})[-/.]?(\d{1,2})?[-/.]?(\d{1,2})?(?:[T\s](\d{1,2}))?:?(\d{1,2})?:?(\d{1,2})?[.,]?(\d{1,3})?\s*(Z|[+-]\d{2}:?\d{2})?$/i.exec(s);
            if (m) {
                var y = parseInt(m[1], 10);
                var mo = (m[2] ? parseInt(m[2], 10) : 1) - 1;
                var d = m[3] ? parseInt(m[3], 10) : 1;
                var h = m[4] ? parseInt(m[4], 10) : 0;
                var mi = m[5] ? parseInt(m[5], 10) : 0;
                var se = m[6] ? parseInt(m[6], 10) : 0;
                var msRaw = m[7] ? m[7] : "";
                while (msRaw.length < 3) { msRaw += "0"; }
                var ms = m[7] ? parseInt(msRaw.substring(0, 3), 10) : 0;
                if (!m[8]) { return new Date(y, mo, d, h, mi, se, ms); }
                if (String(m[8]).toUpperCase() === "Z") { return new Date(Date.UTC(y, mo, d, h, mi, se, ms)); }
                var tz = String(m[8]).replace(":", "");
                var sign = tz.charAt(0) === "-" ? -1 : 1;
                var oh = parseInt(tz.substring(1, 3), 10) || 0;
                var om = parseInt(tz.substring(3), 10) || 0;
                return new Date(Date.UTC(y, mo, d, h, mi, se, ms) - sign * (oh * 60 + om) * 60000);
            }
            var t = Date.parse(s);
            if (!isNaN(t)) { return new Date(t); }
            return new Date(NaN);
        }
        if (typeof input === "object") {
            var t2 = Date.parse(String(input));
            return new Date(isNaN(t2) ? NaN : t2);
        }
        return new Date(NaN);
    }

    var UNIT_MS = {
        millisecond: 1, second: 1000, minute: 60000, hour: 3600000,
        day: 86400000, week: 604800000, month: 0, quarter: 0, year: 0
    };
    function mfUnits() {
        return ["year", "month", "day", "hour", "minute", "second", "millisecond", "week", "date", "dates", "months", "years", "hours", "minutes", "seconds"];
    }

    function MFD(input, fmt) {
        this._isMfDay = true;
        this._d = mfParseDate(input, fmt);
    }
    MFD.prototype.isValid = function () { return !isNaN(this._d.getTime()); };
    MFD.prototype.toDate = function () { return new Date(this._d.getTime()); };
    MFD.prototype.valueOf = function () { return this._d.getTime(); };
    MFD.prototype.unix = function () { return Math.floor(this._d.getTime() / 1000); };
    MFD.prototype.toISOString = function () { return this._d.toISOString(); };
    MFD.prototype.toJSON = function () { return this._d.toISOString(); };
    MFD.prototype.toString = function () { return this._d.toString(); };
    MFD.prototype.millisecond = function () { return this._d.getMilliseconds(); };
    MFD.prototype.second = function () { return this._d.getSeconds(); };
    MFD.prototype.minute = function () { return this._d.getMinutes(); };
    MFD.prototype.hour = function () { return this._d.getHours(); };
    MFD.prototype.date = function () { return this._d.getDate(); };
    MFD.prototype.day = function () { return this._d.getDay(); };
    MFD.prototype.month = function () { return this._d.getMonth(); };
    MFD.prototype.year = function () { return this._d.getFullYear(); };
    MFD.prototype.daysInMonth = function () { return new Date(this._d.getFullYear(), this._d.getMonth() + 1, 0).getDate(); };
    MFD.prototype.locale = function () { return "zh-cn"; };
    MFD.prototype.clone = function () { return new MFD(this._d); };
    MFD.prototype.format = function (fmt) {
        var f = fmt || "YYYY-MM-DDTHH:mm:ssZ";
        var d = this._d;
        if (isNaN(d.getTime())) { return "Invalid Date"; }
        var Y = d.getFullYear(), M = d.getMonth() + 1, D = d.getDate(), W = d.getDay();
        var H = d.getHours(), h12 = (H % 12 === 0) ? 12 : (H % 12), mm2 = d.getMinutes(), ss2 = d.getSeconds(), ms = d.getMilliseconds();
        var tzMin = -d.getTimezoneOffset();
        var sign = tzMin >= 0 ? "+" : "-";
        var abs = Math.abs(tzMin);
        var tokens = {
            "YYYY": String(Y), "YY": String(Y).slice(-2),
            "MMMM": MONTHS_LONG[M - 1], "MMM": MONTHS_SHORT[M - 1], "MM": mfPad2(M), "M": String(M),
            "DDDD": DAYS_LONG[W], "DDD": DAYS_SHORT[W], "DD": mfPad2(D), "D": String(D),
            "dddd": DAYS_LONG[W], "ddd": DAYS_SHORT[W], "dd": DAYS_SHORT[W], "d": String(W),
            "HH": mfPad2(H), "H": String(H), "hh": mfPad2(h12), "h": String(h12),
            "mm": mfPad2(mm2), "m": String(mm2), "ss": mfPad2(ss2), "s": String(ss2),
            "SSS": ("00" + ms).slice(-3),
            "A": H < 12 ? "AM" : "PM", "a": H < 12 ? "am" : "pm",
            "ZZ": sign + mfPad2(Math.floor(abs / 60)) + mfPad2(abs % 60),
            "Z": sign + mfPad2(Math.floor(abs / 60)) + ":" + mfPad2(abs % 60),
            "X": String(Math.floor(d.getTime() / 1000)),
            "x": String(d.getTime())
        };
        var ORDER = ["YYYY", "YY", "MMMM", "MMM", "MM", "M", "DDDD", "DDD", "DD", "D", "dddd", "ddd", "dd", "d",
            "HH", "H", "hh", "h", "mm", "m", "ss", "s", "SSS", "A", "a", "ZZ", "Z", "X", "x"];
        var out = "", i = 0, k, hit;
        while (i < f.length) {
            hit = null;
            for (k = 0; k < ORDER.length; k++) {
                if (f.substr(i, ORDER[k].length) === ORDER[k]) { hit = ORDER[k]; break; }
            }
            if (hit) { out += tokens[hit]; i += hit.length; continue; }
            if (f.charAt(i) === "[") {
                var end = f.indexOf("]", i);
                if (end > i) { out += f.slice(i + 1, end); i = end + 1; continue; }
            }
            out += f.charAt(i);
            i++;
        }
        return out;
    };
    MFD.prototype.add = function (n, unit) { return mfAddUnit(this, n, unit, 1); };
    MFD.prototype.subtract = function (n, unit) { return mfAddUnit(this, n, unit, -1); };
    function mfAddUnit(self, n, unit, sign) {
        var u = String(unit || "millisecond").toLowerCase().replace(/s$/, "");
        var d = new Date(self._d.getTime());
        var count = (Number(n) || 0) * sign;
        switch (u) {
            case "millisecond": d.setTime(d.getTime() + count); break;
            case "second": d.setTime(d.getTime() + count * 1000); break;
            case "minute": d.setTime(d.getTime() + count * 60000); break;
            case "hour": d.setTime(d.getTime() + count * 3600000); break;
            case "day": case "date": d.setDate(d.getDate() + count); break;
            case "week": d.setDate(d.getDate() + count * 7); break;
            case "month": case "quarter": case "year": {
                var months = (u === "month") ? count : ((u === "quarter") ? count * 3 : count * 12);
                var day0 = d.getDate();
                var nd = new Date(d.getFullYear(), d.getMonth() + months, 1, d.getHours(), d.getMinutes(), d.getSeconds(), d.getMilliseconds());
                var dim = new Date(nd.getFullYear(), nd.getMonth() + 1, 0).getDate();
                nd.setDate(day0 > dim ? dim : day0);   // 与 dayjs 一致：溢出时取当月最后一天
                return new MFD(nd);
            }
            default: throw new Error("dayjs: 不支持的时间单位 " + unit);
        }
        return new MFD(d);
    }
    MFD.prototype.startOf = function (unit) {
        var u = String(unit || "day").toLowerCase().replace(/s$/, "");
        var d = new Date(this._d.getTime());
        switch (u) {
            case "year": case "quarter":
                if (u === "quarter") { d.setMonth(Math.floor(d.getMonth() / 3) * 3, 1); }
                else { d.setMonth(0, 1); }
                d.setHours(0, 0, 0, 0); break;
            case "month": d.setDate(1); d.setHours(0, 0, 0, 0); break;
            case "week": d.setDate(d.getDate() - d.getDay()); d.setHours(0, 0, 0, 0); break;
            case "day": case "date": d.setHours(0, 0, 0, 0); break;
            case "hour": d.setMinutes(0, 0, 0); break;
            case "minute": d.setSeconds(0, 0); break;
            case "second": d.setMilliseconds(0); break;
            default: throw new Error("dayjs: 不支持的 startOf 单位 " + unit);
        }
        return new MFD(d);
    };
    MFD.prototype.endOf = function (unit) {
        var u = String(unit || "day").toLowerCase().replace(/s$/, "");
        var d = new Date(this._d.getTime());
        switch (u) {
            case "year": d.setMonth(11, 31); d.setHours(23, 59, 59, 999); break;
            case "quarter": d.setMonth(Math.floor(d.getMonth() / 3) * 3 + 2, 1);
                // 落到该季度最后一天
                d.setMonth(Math.floor(d.getMonth() / 3) * 3 + 3, 0);
                d.setHours(23, 59, 59, 999); break;
            case "month": d.setMonth(d.getMonth() + 1, 0); d.setHours(23, 59, 59, 999); break;
            case "week": d.setDate(d.getDate() + (6 - d.getDay())); d.setHours(23, 59, 59, 999); break;
            case "day": case "date": d.setHours(23, 59, 59, 999); break;
            case "hour": d.setMinutes(59, 59, 999); break;
            case "minute": d.setSeconds(59, 999); break;
            case "second": d.setMilliseconds(999); break;
            default: throw new Error("dayjs: 不支持的 endOf 单位 " + unit);
        }
        return new MFD(d);
    };
    MFD.prototype.diff = function (other, unit, asFloat) {
        var u = String(unit || "millisecond").toLowerCase().replace(/s$/, "");
        var o = mfParseDate(other);
        var ms = this._d.getTime() - o.getTime();
        var res;
        switch (u) {
            case "millisecond": res = ms; break;
            case "second": res = ms / 1000; break;
            case "minute": res = ms / 60000; break;
            case "hour": res = ms / 3600000; break;
            case "day": case "date": res = ms / 86400000; break;
            case "week": res = ms / 604800000; break;
            case "month": res = (this._d.getFullYear() - o.getFullYear()) * 12 + (this._d.getMonth() - o.getMonth()); break;
            case "quarter": res = ((this._d.getFullYear() - o.getFullYear()) * 12 + (this._d.getMonth() - o.getMonth())) / 3; break;
            case "year": res = this._d.getFullYear() - o.getFullYear(); break;
            default: throw new Error("dayjs: 不支持的 diff 单位 " + unit);
        }
        return asFloat ? res : (res < 0 ? Math.ceil(res) : Math.floor(res));
    };
    MFD.prototype.isBefore = function (other, unit) {
        var o = mfParseDate(other);
        if (unit) { return this._d.getTime() < (new MFD(mfStartOfDate(o, unit)))._d.getTime() + mfUnitMs(unit) && this._d.getTime() < o.getTime() + mfUnitMs(unit); }
        return this._d.getTime() < o.getTime();
    };
    MFD.prototype.isAfter = function (other, unit) {
        var o = mfParseDate(other);
        if (unit) { return this._d.getTime() > o.getTime() + mfUnitMs(unit); }
        return this._d.getTime() > o.getTime();
    };
    MFD.prototype.isSame = function (other, unit) {
        var o = mfParseDate(other);
        if (!unit) { return this._d.getTime() === o.getTime(); }
        return this.startOf(unit).valueOf() === new MFD(o).startOf(unit).valueOf();
    };
    function mfUnitMs(unit) {
        var u = String(unit || "").toLowerCase().replace(/s$/, "");
        switch (u) {
            case "year": return 31536000000;
            case "month": return 2592000000;
            case "week": return 604800000;
            case "day": case "date": return 86400000;
            case "hour": return 3600000;
            case "minute": return 60000;
            case "second": return 1000;
            default: return 1;
        }
    }
    function mfStartOfDate(d, unit) { return d; }

    function dayjs(input, fmt) { return new MFD(input, fmt); }
    dayjs.unix = function (ts) { return new MFD(new Date((Number(ts) || 0) * 1000)); };
    dayjs.isDayjs = function (o) { return !!(o && o._isMfDay); };
    dayjs.extend = function () { return dayjs; };
    dayjs.locale = function () { return "zh-cn"; };
    dayjs.utc = function (input) { return new MFD(input); };
    dayjs.duration = function () { throw new Error("dayjs.duration 暂不支持（宿主子集实现）"); };
    dayjs.default = dayjs;
    var dayjsModule = dayjs;

    /* ------------------------------------------------------------------ *
     * he 子集（HTML 实体编解码；插件常用依赖）
     * decode 与 2026-11-17 实机验证过的裤佬插件内联版完全一致；
     * encode 为最小子集，只转义 &<>"'，非 ASCII 字符保持原样。
     * ------------------------------------------------------------------ */
    var heModule = {
        decode: function (s) {
            if (s == null) return "";
            s = String(s);
            var named = { amp: "&", lt: "<", gt: ">", quot: '"', apos: "'", nbsp: "\u00a0", copy: "\u00a9", reg: "\u00ae", trade: "\u2122", hellip: "\u2026", mdash: "\u2014", ndash: "\u2013", lsquo: "\u2018", rsquo: "\u2019", ldquo: "\u201c", rdquo: "\u201d", laquo: "\u00ab", raquo: "\u00bb", times: "\u00d7", divide: "\u00f7", plusmn: "\u00b1", deg: "\u00b0", micro: "\u00b5", para: "\u00b6", middot: "\u00b7", bull: "\u2022", prime: "\u2032", Prime: "\u2033", euro: "\u20ac", pound: "\u00a3", yen: "\u00a5", cent: "\u00a2", curren: "\u00a4", brvbar: "\u00a6", sect: "\u00a7", uml: "\u00a8", ordf: "\u00aa", ordm: "\u00ba", iquest: "\u00bf", iexcl: "\u00a1", szlig: "\u00df", agrave: "\u00e0", aacute: "\u00e1", acirc: "\u00e2", atilde: "\u00e3", auml: "\u00e4", aring: "\u00e5", aelig: "\u00e6", ccedil: "\u00e7", egrave: "\u00e8", eacute: "\u00e9", ecirc: "\u00ea", euml: "\u00eb", igrave: "\u00ec", iacute: "\u00ed", icirc: "\u00ee", iuml: "\u00ef", ntilde: "\u00f1", ograve: "\u00f2", oacute: "\u00f3", ocirc: "\u00f4", otilde: "\u00f5", ouml: "\u00f6", oslash: "\u00f8", ugrave: "\u00f9", uacute: "\u00fa", ucirc: "\u00fb", uuml: "\u00fc", yacute: "\u00fd", yuml: "\u00ff" };
            return s.replace(/&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z][a-zA-Z0-9]+);/g, function (m, body) {
                if (body.charAt(0) === "#") {
                    var code = body.charAt(1) === "x" || body.charAt(1) === "X" ? parseInt(body.slice(2), 16) : parseInt(body.slice(1), 10);
                    if (isNaN(code)) return m;
                    try { return String.fromCodePoint(code); } catch (e) { return m; }
                }
                return Object.prototype.hasOwnProperty.call(named, body) ? named[body] : m;
            });
        },
        encode: function (s) {
            if (s == null) return "";
            return String(s).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;").replace(/'/g, "&#x27;");
        }
    };
    heModule.decodeHTML = heModule.decode;
    heModule.encodeHTML = heModule.encode;
    heModule.escape = heModule.encode;
    heModule.unescape = heModule.decode;
    heModule.default = heModule;

    /* ------------------------------------------------------------------ *
     * require
     * ------------------------------------------------------------------ */
    var modules = {
        "axios": axiosModule,
        "cheerio": cheerioModule,
        "crypto-js": cryptoJsModule,
        "crypto": nodeCryptoModule,
        "querystring": querystringModule,
        "qs": querystringModule,
        "dayjs": dayjsModule,
        "he": heModule
    };
    var moduleAliases = {
        "crypto-js/core": cryptoJsModule,
        "crypto-js/md5": cryptoJsModule.MD5,
        "crypto-js/sha1": cryptoJsModule.SHA1,
        "crypto-js/sha256": cryptoJsModule.SHA256,
        "crypto-js/hmac-sha1": cryptoJsModule.HmacSHA1,
        "crypto-js/hmac-md5": cryptoJsModule.HmacMD5,
        "crypto-js/enc-base64": cryptoJsModule.enc.Base64,
        "crypto-js/enc-utf8": cryptoJsModule.enc.Utf8,
        "crypto-js/enc-hex": cryptoJsModule.enc.Hex,
        "crypto-js/lib-typedarrays": {},
        "axios/lib/helpers/isAbsoluteURL": function () { return false; }
    };
    global.__mf_supported_modules = Object.keys(modules);
    global.require = function (name) {
        var key = String(name === undefined || name === null ? "" : name);
        if (Object.prototype.hasOwnProperty.call(modules, key)) { return modules[key]; }
        if (Object.prototype.hasOwnProperty.call(moduleAliases, key)) { return moduleAliases[key]; }
        // dayjs 插件（dayjs/plugin/utc 等）：给个空插件函数，dayjs.extend 不会炸。
        if (key.indexOf("dayjs/plugin/") === 0) { return function () {}; }
        if (key.indexOf("crypto-js/") === 0) { return cryptoJsModule; }
        // 其它没内置的模块：给空对象并记日志，别在加载阶段就整个插件导入失败；
        // 真用到时插件自己会报具体错。
        try { global.__mf_log("warn", "require(\"" + key + "\") 宿主未内置，已给空模块"); } catch (e) {}
        var stub = function () { return stub; };
        stub["default"] = stub;
        return stub;
    };

    /* ------------------------------------------------------------------ *
     * CommonJS 环境
     * ------------------------------------------------------------------ */
    var moduleObj = { exports: {}, id: ".", filename: "plugin.js", loaded: false, parent: null, children: [], paths: [] };
    global.module = moduleObj;
    global.exports = moduleObj.exports;
    global.__mf_module = moduleObj;

    /* ------------------------------------------------------------------ *
     * 宿主调用入口
     * ------------------------------------------------------------------ */
    global.__mf_probe = function () {
        var p = global.__mf_plugin || {};
        function isFn(x) { return typeof x === "function"; }
        function isStr(x) { return typeof x === "string" && x.length > 0; }
        var types = [], i;
        if (Object.prototype.toString.call(p.supportedSearchType) === "[object Array]") {
            for (i = 0; i < p.supportedSearchType.length; i++) { types.push(String(p.supportedSearchType[i])); }
        } else if (Object.prototype.toString.call(p.supportedSearchTypes) === "[object Array]") {
            for (i = 0; i < p.supportedSearchTypes.length; i++) { types.push(String(p.supportedSearchTypes[i])); }
        } else if (isStr(p.defaultSearchType)) {
            types = [String(p.defaultSearchType)];
        }
        var uv = [];
        if (Object.prototype.toString.call(p.userVariables) === "[object Array]") {
            for (i = 0; i < p.userVariables.length; i++) {
                var v = p.userVariables[i] || {};
                var key = (v.key !== undefined && v.key !== null) ? String(v.key) : "";
                if (!key) { continue; }
                var def = "";
                if (v["default"] !== undefined && v["default"] !== null) { def = String(v["default"]); }
                else if (v.defaultValue !== undefined && v.defaultValue !== null) { def = String(v.defaultValue); }
                var hint = "";
                if (v.hint !== undefined && v.hint !== null) { hint = String(v.hint); }
                else if (v.tip !== undefined && v.tip !== null) { hint = String(v.tip); }
                uv.push({
                    key: key,
                    name: isStr(v.name) ? String(v.name) : key,
                    hint: hint,
                    "default": def
                });
            }
        }
        return JSON.stringify({
            platform: isStr(p.platform) ? String(p.platform) : null,
            version: (p.version !== undefined && p.version !== null) ? String(p.version) : null,
            author: isStr(p.author) ? String(p.author) : null,
            supportedSearchTypes: types,
            hasSearch: isFn(p.search),
            hasMediaSource: isFn(p.getMediaSource),
            hasLyric: isFn(p.getLyric),
            hasTopLists: isFn(p.getTopLists),
            hasSheets: isFn(p.getRecommendSheetTags),
            hasSheetInfo: isFn(p.getMusicSheetInfo),
            userVariables: uv
        });
    };

    global.__mf_has_method = function (method) {
        var p = global.__mf_plugin;
        return !!(p && typeof p[String(method)] === "function");
    };

    global.__mf_invoke = function (method, argsJSON, resolve, reject) {
        var plugin = global.__mf_plugin;
        if (!plugin) { reject("插件未加载"); return; }
        var fn = plugin[String(method)];
        if (typeof fn !== "function") { reject("插件没有实现 " + String(method) + " 方法"); return; }
        var args = null;
        try { args = JSON.parse(String(argsJSON)); }
        catch (e) { reject("参数解析失败：" + mfErrorText(e)); return; }
        if (!args || Object.prototype.toString.call(args) !== "[object Array]") { args = []; }
        var r;
        try { r = fn.apply(plugin, args); }
        catch (e) { reject(mfErrorText(e)); return; }
        if (r && typeof r.then === "function") {
            var settled = false;
            var done = function (ok, payload) {
                if (settled) { return; }
                settled = true;
                if (ok) { resolve(payload); } else { reject(payload); }
            };
            try {
                r.then(function (v) {
                    var s;
                    try { s = mfStringify(v); }
                    catch (e) { done(false, "结果序列化失败：" + mfErrorText(e)); return; }
                    done(true, s);
                }, function (e) {
                    done(false, mfErrorText(e));
                });
            } catch (e) {
                done(false, mfErrorText(e));
            }
            return;
        }
        var s2;
        try { s2 = mfStringify(r); }
        catch (e) { reject("结果序列化失败：" + mfErrorText(e)); return; }
        resolve(s2);
    };

    global.__mf_version = "1.0.0";
})(typeof globalThis !== "undefined" ? globalThis : this);
