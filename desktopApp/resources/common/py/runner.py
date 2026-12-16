# -*- coding: utf-8 -*-
"""桌面 py 爬虫子进程入口（Windows 随包带嵌入式 Python，不依赖用户装 Python）。

协议：stdin 每行一个 JSON {"script": 路径, "action": 动作, "params": {...}}，
stdout 每行回 spider_host.invoke 的单行 JSON。stderr 只放日志，Kotlin 侧丢弃。
spider_host.py 与 base/ 垫片和安卓 Chaquopy 版同源（androidApp/src/main/python），改一处同步两处。
"""
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import spider_host  # noqa: E402


def main():
    # Windows 控制台默认代码页会把中文搅乱，强制 UTF-8
    try:
        sys.stdin.reconfigure(encoding="utf-8")
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:
        pass
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            req = json.loads(line)
            out = spider_host.invoke(
                req.get("script", ""),
                req.get("action", ""),
                json.dumps(req.get("params") or {}, ensure_ascii=False),
            )
        except Exception as e:  # 单条失败不退出进程，回 bridge error 给 Kotlin
            out = json.dumps(
                {"__bridge_error__": "%s: %s" % (type(e).__name__, e)},
                ensure_ascii=False,
            )
        sys.stdout.write(out.replace("\n", " ") + "\n")
        sys.stdout.flush()


if __name__ == "__main__":
    main()
