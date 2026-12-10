# -*- coding: utf-8 -*-
"""
本地 base.spider.Spider 垫片（TVBox/drpy 社区 base/spider.py 的兼容实现）。

审查第 15 条修订：
- fetch / post 的签名对齐社区版：
  fetch(url, params=None, cookies=None, headers=None, timeout=15, verify=True,
        stream=False, allow_redirects=True)
  post(url, params=None, data=None, json=None, cookies=None, headers=None, timeout=15,
       verify=True, stream=False, allow_redirects=True)
  多出来的关键字参数一律接住并转发，脚本写 verify=False / cookies=... 不再 TypeError。
- 优先走 requests（build.gradle.kts 里 Chaquopy 已 pip 安装），返回真正的 requests.Response：
  4xx/5xx 不抛异常（.status_code 判断能走到），有 .encoding/.cookies/.url。
  requests 不可用时退回标准库实现，语义尽量一致（HTTPError 也包成响应对象返回）。
- 传了 headers 但没带 User-Agent 时补默认 UA（不再是 Python-urllib/x.y，容易被站点拦）。
- 编码：响应头声明了 charset 就按它；没声明时按 utf-8（社区版同款），
  utf-8 解不动再试 gbk（标准库分支）。
- 补齐常用工具方法：log / getProxyUrl / getDependence / getCache / setCache / delCache /
  removeHtmlTags / e64 / d64 / md5 / html（有 lxml 用 lxml，没有返回 None）。
"""

import base64
import hashlib
import json
import re
import time

try:
    import requests  # type: ignore
except Exception:  # pragma: no cover - Chaquopy 下 requests 已安装
    requests = None

import urllib.error
import urllib.parse
import urllib.request

_DEFAULT_UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
)

_CACHE = {}


def _with_ua(headers):
    hdrs = dict(headers or {})
    if not any(str(k).lower() == "user-agent" for k in hdrs):
        hdrs["User-Agent"] = _DEFAULT_UA
    return hdrs


def _fix_encoding(rsp):
    """requests：响应头没声明 charset 时按 utf-8（requests 默认会退成 ISO-8859-1，中文乱码）。"""
    try:
        ctype = rsp.headers.get("Content-Type", "") or ""
        if "charset=" not in ctype.lower():
            rsp.encoding = "utf-8"
    except Exception:
        pass
    return rsp


class Spider(object):
    def getName(self):
        return ""

    def init(self, extend=""):
        pass

    def getDependence(self):
        return []

    def isVideoFormat(self, url):
        return False

    def manualVideoCheck(self):
        return False

    def homeContent(self, filter):
        return {}

    def homeVideoContent(self):
        return {}

    def categoryContent(self, tid, pg, filter, extend):
        return {}

    def detailContent(self, ids):
        return {}

    def searchContent(self, key, quick, pg="1"):
        return {}

    def playerContent(self, flag, id, vipFlags):
        return {}

    def liveContent(self, url):
        return ""

    def localProxy(self, param):
        return []

    def action(self, action):
        return ""

    def destroy(self):
        pass

    # ---------------- 网络 ----------------
    def fetch(self, url, params=None, cookies=None, headers=None, timeout=15, verify=True,
              stream=False, allow_redirects=True, **kwargs):
        hdrs = _with_ua(headers)
        if requests is not None:
            rsp = requests.get(url, params=params, cookies=cookies, headers=hdrs, timeout=timeout,
                               verify=verify, stream=stream, allow_redirects=allow_redirects, **kwargs)
            return _fix_encoding(rsp)
        if params:
            sep = "&" if "?" in url else "?"
            url = url + sep + urllib.parse.urlencode(params)
        return _urllib_request("GET", url, None, hdrs, cookies, timeout)

    def post(self, url, params=None, data=None, json=None, cookies=None, headers=None, timeout=15,
             verify=True, stream=False, allow_redirects=True, **kwargs):
        # 兼容旧垫片的 json_data 关键字。
        if json is None and "json_data" in kwargs:
            json = kwargs.pop("json_data")
        hdrs = _with_ua(headers)
        if requests is not None:
            rsp = requests.post(url, params=params, data=data, json=json, cookies=cookies, headers=hdrs,
                                timeout=timeout, verify=verify, stream=stream,
                                allow_redirects=allow_redirects, **kwargs)
            return _fix_encoding(rsp)
        if params:
            sep = "&" if "?" in url else "?"
            url = url + sep + urllib.parse.urlencode(params)
        body = None
        if json is not None:
            body = _json_dumps(json).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json; charset=utf-8")
        elif isinstance(data, dict):
            body = urllib.parse.urlencode(data).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/x-www-form-urlencoded")
        elif isinstance(data, str):
            body = data.encode("utf-8")
        elif isinstance(data, bytes):
            body = data
        return _urllib_request("POST", url, body, hdrs, cookies, timeout)

    # ---------------- 工具 ----------------
    def regStr(self, reg, src, group=1):
        m = re.search(reg, src or "")
        if not m:
            return ""
        return m.group(group)

    def cleanText(self, src):
        return re.sub(r"[\s\n\r\t]+", " ", src or "").strip()

    def removeHtmlTags(self, src):
        return re.sub(re.compile("<.*?>"), "", src or "")

    def str2json(self, s):
        return _json_loads(s)

    def json2str(self, obj):
        return _json_dumps(obj)

    def html(self, content):
        try:
            from lxml import etree  # type: ignore
            return etree.HTML(content)
        except Exception:
            return None

    def log(self, msg):
        try:
            print(msg)
        except Exception:
            pass

    def getProxyUrl(self, local=True):
        # 本 App 没有 TVBox 那种本地代理服务（127.0.0.1:9978），返回空串。
        return ""

    def getCache(self, key):
        item = _CACHE.get(key)
        if item is None:
            return None
        value, expires = item
        if expires and expires < time.time():
            _CACHE.pop(key, None)
            return None
        return value

    def setCache(self, key, value, expires=0):
        if isinstance(value, dict) and "expiresAt" in value:
            expires = value.get("expiresAt") or 0
        _CACHE[key] = (value, expires)
        return "succeed"

    def delCache(self, key):
        _CACHE.pop(key, None)
        return "succeed"

    def e64(self, text):
        try:
            return base64.b64encode(text.encode("utf-8")).decode("utf-8")
        except Exception:
            return ""

    def d64(self, text):
        try:
            return base64.b64decode(text.encode("utf-8")).decode("utf-8")
        except Exception:
            return ""

    def md5(self, text):
        return hashlib.md5(text.encode("utf-8")).hexdigest()


def _json_dumps(obj):
    import json as _json
    return _json.dumps(obj, ensure_ascii=False)


def _json_loads(s):
    import json as _json
    return _json.loads(s)


def _urllib_request(method, url, body, headers, cookies, timeout):
    hdrs = dict(headers or {})
    if cookies:
        if isinstance(cookies, dict):
            hdrs["Cookie"] = "; ".join("%s=%s" % (k, v) for k, v in cookies.items())
        else:
            hdrs["Cookie"] = str(cookies)
    req = urllib.request.Request(url, data=body, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return _SimpleResponse(resp.status, resp.read(), dict(resp.headers), resp.geturl())
    except urllib.error.HTTPError as e:
        # requests 语义：4xx/5xx 不抛异常，返回响应对象。
        try:
            content = e.read()
        except Exception:
            content = b""
        return _SimpleResponse(e.code, content, dict(e.headers or {}), url)


class _SimpleResponse(object):
    """requests.Response 的最小子集（只在 requests 不可用时使用）。"""

    def __init__(self, status_code, content, headers, url=""):
        self.status_code = status_code
        self.content = content
        self.headers = headers
        self.url = url
        self.cookies = {}
        self.encoding = None
        ctype = ""
        for k, v in (headers or {}).items():
            if str(k).lower() == "content-type":
                ctype = v or ""
        m = re.search(r"charset=([\w-]+)", ctype, re.I)
        if m:
            self.encoding = m.group(1)

    @property
    def ok(self):
        return 200 <= self.status_code < 400

    @property
    def text(self):
        if self.encoding:
            try:
                return self.content.decode(self.encoding, errors="replace")
            except LookupError:
                pass
        try:
            return self.content.decode("utf-8")
        except UnicodeDecodeError:
            try:
                return self.content.decode("gbk")
            except UnicodeDecodeError:
                return self.content.decode("utf-8", errors="replace")

    def json(self):
        return _json_loads(self.text)

    def raise_for_status(self):
        if self.status_code >= 400:
            raise IOError("HTTP %s" % self.status_code)
