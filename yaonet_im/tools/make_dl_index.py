#!/usr/bin/env python3
"""生成下载站首页（stdout）。用法：make_dl_index.py <versionName> <builtAt ISO>"""
import sys

ver = sys.argv[1] if len(sys.argv) > 1 else ""
built = sys.argv[2] if len(sys.argv) > 2 else ""

FILES = [
    ("app-arm64-v8a-release.apk", "64 位（arm64-v8a）", "绝大多数手机选这个"),
    ("app-armeabi-v7a-release.apk", "32 位（armeabi-v7a）", "老机型、低端机"),
    ("app-universal-release.apk", "通用包", "不确定就选这个，体积大一些"),
]

rows = "\n".join(
    f'''      <a class="row" href="./{f}">
        <span class="name">{label}</span>
        <span class="hint">{hint}</span>
        <span class="go">下载</span>
      </a>''' for f, label, hint in FILES
)

html = f'''<!doctype html>
<html lang="zh-CN">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<title>YAONET Chat 下载</title>
<style>
  :root {{ color-scheme: light dark; }}
  * {{ box-sizing: border-box; }}
  body {{
    margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center;
    background: #fff; color: #111;
    font: 16px/1.5 -apple-system, "SF Pro SC", "PingFang SC", "Manrope", system-ui, sans-serif;
    padding: 24px;
  }}
  @media (prefers-color-scheme: dark) {{
    body {{ background: #0b0b0c; color: #f2f2f2; }}
    .card {{ background: #151517; border-color: #26262a; }}
    .row:hover {{ background: #1d1d20; }}
  }}
  .card {{
    width: 100%; max-width: 460px; border: 1px solid #ececec; border-radius: 20px;
    padding: 28px 24px; background: #fff;
  }}
  .brand {{ font-weight: 800; letter-spacing: .02em; font-size: 20px; }}
  .brand .net {{ color: #22c55e; }}
  .sub {{ margin: 6px 0 22px; font-size: 13px; opacity: .55; }}
  .row {{
    display: grid; grid-template-columns: 1fr auto; gap: 2px 12px; align-items: center;
    padding: 14px 0; border-top: 1px solid rgba(128,128,128,.18); text-decoration: none; color: inherit;
  }}
  .row:last-of-type {{ border-bottom: 1px solid rgba(128,128,128,.18); }}
  .name {{ font-weight: 600; font-size: 15px; }}
  .hint {{ grid-column: 1; font-size: 12px; opacity: .5; }}
  .go {{ grid-row: 1 / span 2; grid-column: 2; color: #22c55e; font-weight: 700; font-size: 14px; }}
  .ver {{ margin-top: 18px; font-size: 12px; opacity: .45; }}
</style>
  <div class="card">
    <div class="brand">YAONET <span class="net">CHAT</span></div>
    <div class="sub">端到端加密聊天 · 安卓客户端</div>
{rows}
    <div class="ver">版本 {ver}{(" · " + built) if built else ""}</div>
  </div>
</html>
'''
print(html)
