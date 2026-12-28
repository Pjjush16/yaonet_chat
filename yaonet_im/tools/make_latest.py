#!/usr/bin/env python3
"""生成下载区版本信息 latest.json（产物只放 GitHub Release，Worker 只负责转发）。

用法（在 apk 所在目录执行）：
    python3 make_latest.py <versionName> <versionCode> <tag> <owner/repo> [prefix]

字段沿用老结构 versionCode/versionName/url/size/abis，客户端 Updater 不用改：
url 现在是 Release 的绝对地址，老客户端本来就认绝对地址。
"""
import datetime
import json
import os
import sys

ABIS = {
    "arm64-v8a": "app-arm64-v8a-release.apk",
    "armeabi-v7a": "app-armeabi-v7a-release.apk",
    "universal": "app-universal-release.apk",
}


def main():
    if len(sys.argv) < 5:
        print(__doc__)
        return 2
    ver, code, tag, repo = sys.argv[1], int(sys.argv[2]), sys.argv[3], sys.argv[4]
    prefix = sys.argv[5] if len(sys.argv) > 5 else ""
    # BASE_URL 覆盖：Pages 上那份要指向 dl 域名，Release 上那份指向 Release 本身
    base = os.environ.get("BASE_URL") or ("https://github.com/%s/releases/download/%s/" % (repo, tag))
    if not base.endswith("/"):
        base += "/"

    def one(name):
        f = prefix + name
        return {"url": base + name, "size": os.path.getsize(f) if os.path.exists(f) else 0}

    msg = (os.environ.get("COMMIT_MSG") or "").strip().splitlines()
    doc = {
        "versionCode": code,
        "versionName": ver,
        "tag": tag,
        "publishedAt": datetime.datetime.now(datetime.timezone.utc)
        .isoformat()
        .replace("+00:00", "Z"),
        "source": "github-release",
        "url": one(ABIS["universal"])["url"],
        "size": one(ABIS["universal"])["size"],
        "abis": {k: one(v) for k, v in ABIS.items()},
        "commit": {
            "short": (os.environ.get("SHA") or "")[:7],
            "message": msg[0][:120] if msg else "",
            "author": os.environ.get("COMMIT_AUTHOR") or "",
            "date": os.environ.get("COMMIT_DATE") or "",
        },
        "runUrl": os.environ.get("RUN_URL") or "",
    }
    out = os.path.join(prefix, "latest.json") if prefix else "latest.json"
    with open(out, "w") as f:
        json.dump(doc, f, ensure_ascii=False)
    print("latest.json ->", code, ver, "| arm64", doc["abis"]["arm64-v8a"]["size"])
    return 0


if __name__ == "__main__":
    sys.exit(main())
