#!/usr/bin/env python3
"""把下载站里超过单文件上限的产物切成片，并写一份清单。

Cloudflare Pages / Workers 静态资源单文件上限 25 MiB。安卓包总有一天会涨过这条线，
而这个上限是按「单个文件」卡的，不看总量，所以切成 20 MiB 的片就能过，
客户端那边 Updater 本来就会读 parts 数组、逐片下、拼完校验 sha256，不用改。

用法（在站点目录里执行）：
    python3 slice_bin.py <dir> [max_bytes] [slice_bytes] [glob...]

对每个超过 max 的文件：
  - 切成 <name>.p000 / .p001 ...
  - 写 <name>.json：{file, size, slice, parts, sha256}
  - 删掉原文件（留着必然超限，部署会直接失败）
make_latest.py 认这份 json，把 parts 数组写进 latest.json。
"""
import hashlib
import json
import os
import sys

DEFAULT_MAX = 25 * 1024 * 1024 - 1024      # 留 1KiB 余量，别贴着上限
DEFAULT_SLICE = 20 * 1024 * 1024


def one(path, slice_size):
    size = os.path.getsize(path)
    name = os.path.basename(path)
    d = os.path.dirname(path) or "."
    h = hashlib.sha256()
    parts = 0
    with open(path, "rb") as f:
        while True:
            chunk = f.read(slice_size)
            if not chunk:
                break
            with open(os.path.join(d, "%s.p%03d" % (name, parts)), "wb") as o:
                o.write(chunk)
            h.update(chunk)
            parts += 1
    meta = {"file": name, "size": size, "slice": slice_size, "parts": parts, "sha256": h.hexdigest()}
    with open(os.path.join(d, name + ".json"), "w") as o:
        json.dump(meta, o, separators=(",", ":"))
    os.remove(path)
    return meta


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    root = sys.argv[1]
    max_bytes = int(sys.argv[2]) if len(sys.argv) > 2 else DEFAULT_MAX
    slice_size = int(sys.argv[3]) if len(sys.argv) > 3 else DEFAULT_SLICE
    pats = sys.argv[4:] or [".apk"]
    done = 0
    for dirpath, _, files in os.walk(root):
        for fn in sorted(files):
            if not any(fn.endswith(p) for p in pats):
                continue
            full = os.path.join(dirpath, fn)
            if os.path.getsize(full) <= max_bytes:
                continue
            m = one(full, slice_size)
            print("切片 %s：%.1f MB -> %d 片，sha256=%s" %
                  (fn, m["size"] / 1048576.0, m["parts"], m["sha256"][:12]))
            done += 1
    print("共切片 %d 个文件（阈值 %.1f MB，单片 %.1f MB）"
          % (done, max_bytes / 1048576.0, slice_size / 1048576.0))
    return 0


if __name__ == "__main__":
    sys.exit(main())
