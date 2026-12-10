# -*- coding: utf-8 -*-
"""
Python 爬虫宿主：服务器 runner.py 的移植（Chaquopy 进程内调用版）。

与 runner.py 的对应关系：
- runner.py 从 stdin 读入参 JSON、调脚本方法、print 单行 JSON；
  本文件改为函数调用：invoke(script_path, action, params_json) -> str，
  返回值就是 runner.py 会 print 的那一行单行 JSON。
- 动作分发表（方法与参数）与 runner.py 完全相同，含 init 的 0 参/1 参分支
  与 search 的 3 参/2 参分支。
- 只用标准库，不引 Chaquopy API，本机 CPython 也能跑通 harness。

注意：脚本里的 sys.path.append('../../') 指向不存在的目录，无害；
`from base.spider import Spider` 走 Chaquopy 的 src/main/python（或 harness
插进 sys.path 的同目录），拿到的是 app 里真正的 base 垫片。
"""
import hashlib
import importlib.util
import inspect
import json
import os
import threading


# _load_spider 缓存：key = (脚本路径, 文件 mtime, ext)；文件没变、ext 没变就复用
# 同一个“已经 init 过”的 Spider 实例（审查第 14 条：之前每次调用都重跑 init，
# 很多脚本在 init 里联网取 token，每个请求都多一次往返；ext 变化时才重新 init）。
# 每个实例配一把锁，同一实例的调用串行（Kotlin 侧 5 线程并发浏览+搜索同一源时，
# 脚本的 self.xxx 状态不再互相踩）；不同源之间仍并行。
# 最多留 8 个实例，再多就清掉重记（省内存）。
_SPIDER_CACHE = {}
_CACHE_LOCK = threading.Lock()


class _Entry(object):
    def __init__(self, spider):
        self.spider = spider
        self.lock = threading.RLock()
        self.inited = False


def _module_name(script_path):
    # 审查第 45 条：每个脚本独立的模块名（之前所有脚本共用 tvbox_dynamic_spider）。
    return "spider_" + hashlib.sha1(script_path.encode("utf-8")).hexdigest()[:16]


def _new_spider(script_path):
    spec = importlib.util.spec_from_file_location(_module_name(script_path), script_path)
    if spec is None or spec.loader is None:
        raise RuntimeError("无法加载 Python 爬虫模块: %s" % script_path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    if not hasattr(module, "Spider"):
        raise RuntimeError("脚本中未定义 Spider 类")
    return module.Spider()


def _get_entry(script_path, ext):
    mtime = os.path.getmtime(script_path)
    key = (script_path, mtime, ext or "")
    with _CACHE_LOCK:
        entry = _SPIDER_CACHE.get(key)
        if entry is not None:
            return entry
    # 模块加载（exec 脚本）放在全局锁外，避免一个慢脚本卡住所有源。
    entry = _Entry(_new_spider(script_path))
    with _CACHE_LOCK:
        existing = _SPIDER_CACHE.get(key)
        if existing is not None:
            return existing
        if len(_SPIDER_CACHE) >= 8:
            _SPIDER_CACHE.clear()
        _SPIDER_CACHE[key] = entry
        return entry


def _load_spider(script_path):
    """兼容旧调用：返回一个（未 init 的）新 Spider 实例。"""
    return _new_spider(script_path)


def _call_init(spider, ext):
    sig = inspect.signature(spider.init)
    if len(sig.parameters) == 0:
        spider.init()
    else:
        spider.init(ext)


def _call_search(spider, key):
    sig = inspect.signature(spider.searchContent)
    if len(sig.parameters) >= 3:
        return spider.searchContent(key, False, "1")
    return spider.searchContent(key, False)


def _dump_result(res):
    if isinstance(res, str):
        parsed = json.loads(res)
        return json.dumps(parsed, ensure_ascii=False)
    if isinstance(res, dict):
        return json.dumps(res, ensure_ascii=False)
    raise RuntimeError("Python 爬虫返回值既非 dict 也非 JSON 字符串")


def invoke(script_path, action, params_json):
    """调一次爬虫脚本的动作，返回单行 JSON 字符串；异常返回 {"__bridge_error__": ...}。"""
    try:
        params = json.loads(params_json) if params_json else {}
        ext = params.get("ext", "")
        tid = params.get("tid", "")
        pg = params.get("pg", "1")
        vid = params.get("id", "")
        key = params.get("key", "")
        flag = params.get("flag", "")

        entry = _get_entry(script_path, ext)
        with entry.lock:
            spider = entry.spider
            if not entry.inited:
                _call_init(spider, ext)
                entry.inited = True

            if action == "home":
                res = spider.homeContent(True)
            elif action == "category":
                res = spider.categoryContent(tid, str(pg), False, {})
            elif action == "detail":
                res = spider.detailContent([vid])
            elif action == "search":
                res = _call_search(spider, key)
            elif action == "play":
                res = spider.playerContent(flag, vid, [])
            else:
                raise RuntimeError("未知动作: %s" % action)

        return _dump_result(res)
    except Exception as exc:
        msg = str(exc) or exc.__class__.__name__
        return json.dumps({"__bridge_error__": msg}, ensure_ascii=False)


def check_base():
    """验 app 里的 base.spider 是不是真垫片（真垫片有 fetch/post 等方法，
    脚本自带的本地桩类只有 init）。"""
    try:
        import base.spider
        methods = [m for m, _ in inspect.getmembers(base.spider.Spider, predicate=inspect.isfunction)]
        ok = "fetch" in methods and "post" in methods
        return json.dumps({"ok": ok, "methods": methods}, ensure_ascii=False)
    except Exception as exc:
        return json.dumps({"__bridge_error__": str(exc)}, ensure_ascii=False)
