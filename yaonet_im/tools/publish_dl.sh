#!/usr/bin/env bash
# 把编译出来的两个 ABI 包整理成下载区：整包 + 分片 + latest.json。
#
# 下载区不再入库（见 .gitignore）：每次发布都整目录重建，
# Cloudflare 的静态资源是按目录整体部署的，旧版本的文件因此自动消失——
# 只保留最新版不需要额外清理逻辑。
#
# 用法：
#   APK64=.../app-arm64-v8a-release.apk \
#   APK32=.../app-armeabi-v7a-release.apk \
#   ./tools/publish_dl.sh
#
# 可选：
#   APKU        通用包路径（>25 MiB 进不了静态资源，只用来填给老客户端的顶层 url）
#   RELEASE_BASE 通用包的下载前缀，如 https://github.com/<owner>/<repo>/releases/download/app-v0.13.11
#   OUT         输出目录，默认 web/dl
#   PARTS       每个包切几片，默认 3
set -euo pipefail

cd "$(dirname "$0")/.."          # 仓库里的 yaonet_im/
OUT="${OUT:-web/dl}"
PARTS="${PARTS:-3}"
APK64="${APK64:?缺少 arm64 包路径}"
APK32="${APK32:?缺少 v7a 包路径}"
APKU="${APKU:-}"

sha() { sha256sum "$1" | awk '{print $1}'; }
size() { stat -c%s "$1"; }

# 版本号从包里读，不和 build.gradle 里手写的值打架
AAPT="$(ls -d "${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/opt/android-sdk}}"/build-tools/* 2>/dev/null | tail -1)/aapt2"
BADGING="$("$AAPT" dump badging "$APK64" 2>/dev/null | sed -n 1p || true)"
VCODE="$(printf '%s' "$BADGING" | sed -n "s/.*versionCode='\([0-9]*\)'.*/\1/p")"
VNAME="$(printf '%s' "$BADGING" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p")"
[ -n "$VCODE" ] && [ -n "$VNAME" ] || { echo "读不到版本号：$BADGING"; exit 1; }

COMMIT_SHA="${COMMIT_SHA:-$(git rev-parse HEAD 2>/dev/null || echo '')}"
COMMIT_SHORT="${COMMIT_SHA:0:7}"
[ -n "${COMMIT_MSG:-}" ] || COMMIT_MSG="$(git log -1 --format=%s 2>/dev/null || echo '')"
[ -n "${COMMIT_AUTHOR:-}" ] || COMMIT_AUTHOR="$(git log -1 --format=%an 2>/dev/null || echo '')"
COMMIT_DATE="${COMMIT_DATE:-$(git log -1 --format=%cI 2>/dev/null || date -u +%Y-%m-%dT%H:%M:%SZ)}"
RUN_URL="${RUN_URL:-}"
BUILT_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

rm -rf "$OUT"
mkdir -p "$OUT"

# 切片：每片一个文件，客户端按片下、下齐再拼（断网只作废单片）
#   $1 源文件  $2 输出名  $3 片数（0 = 按 20 MiB 上限自动算）
slice() {
  local src="$1" name="$2" want="$3" total chunk n off
  total="$(size "$src")"
  if [ "$want" -le 0 ]; then
    want=$(( (total + MAXCHUNK - 1) / MAXCHUNK ))     # 至少 1 片，每片不超过 20 MiB
    [ "$want" -lt 1 ] && want=1
  fi
  chunk=$(( (total + want - 1) / want ))
  echo "$want" > "$OUT/.n.$name"
  if [ "$total" -le $((25 * 1024 * 1024)) ]; then
    cp "$src" "$OUT/$name.apk"
  fi
  for n in $(seq 1 "$want"); do
    off=$(( (n - 1) * chunk ))
    dd if="$src" of="$OUT/$name.p$n" bs=1M iflag=skip_bytes,count_bytes \
       skip="$off" count="$chunk" status=none
  done
}

MAXCHUNK=$((20 * 1024 * 1024))     # Cloudflare 静态资源单文件上限 25 MiB，留 5 MiB 余量
slice "$APK64" app-arm64 "$PARTS"
slice "$APK32" app-v7a "$PARTS"
[ -n "$APKU" ] && [ -f "$APKU" ] && slice "$APKU" app-universal 0

UNIV_URL=""
UNIV_SHA=""
UNIV_SIZE=0
if [ -n "$APKU" ] && [ -f "$APKU" ]; then
  UNIV_SHA="$(sha "$APKU")"
  UNIV_SIZE="$(size "$APKU")"
  [ -n "${RELEASE_BASE:-}" ] && UNIV_URL="$RELEASE_BASE/yaonet_chat_${VNAME}-universal.apk"
fi

export OUT PARTS APK64 APK32 VCODE VNAME UNIV_URL UNIV_SHA UNIV_SIZE
export COMMIT_SHA COMMIT_SHORT COMMIT_MSG COMMIT_AUTHOR COMMIT_DATE RUN_URL BUILT_AT
python3 - <<'PY'
import hashlib, json, os

out = os.environ["OUT"]
parts = int(os.environ.get("PARTS", "3"))

def meta(path):
    size = os.path.getsize(path)
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return size, h.hexdigest()

def abi(path, name, n):
    size, sha = meta(path)
    chunk = -(-size // n)
    items = []
    for i in range(n):
        got = min(chunk, size - i * chunk)
        if got <= 0:
            break
        items.append({"url": "/dl/%s.p%d" % (name, i + 1), "size": got})
    return {"url": "/dl/%s.apk" % name, "size": size, "sha256": sha, "parts": items}

if os.environ.get("UNIV_URL"):
    top_url, top_size, top_sha = os.environ["UNIV_URL"], int(os.environ["UNIV_SIZE"]), os.environ["UNIV_SHA"]
else:
    # 没有通用包时，顶层就用 arm64 整包（老客户端只要 64 位机上能装即可）
    top_size, top_sha = meta(os.environ["APK64"])
    top_url = "/dl/app-arm64.apk"

doc = {
    "versionCode": int(os.environ["VCODE"]),
    "versionName": os.environ["VNAME"],
    # 顶层 url/size/sha 只服务不认识 abis 的老客户端：指向通用包（在 GitHub Release），
    # 通用包 42 MB 超出静态资源 25 MiB 单文件上限，放不进这里。
    "url": top_url,
    "size": top_size,
    "sha256": top_sha,
    "builtAt": os.environ["BUILT_AT"],
    "commit": {
        "sha": os.environ.get("COMMIT_SHA", ""),
        "short": os.environ.get("COMMIT_SHORT", ""),
        "message": (os.environ.get("COMMIT_MSG", "").splitlines() or [""])[0],
        "author": os.environ.get("COMMIT_AUTHOR", ""),
        "date": os.environ.get("COMMIT_DATE", ""),
        "run": os.environ.get("RUN_URL", ""),
    },
    "abis": {
        "arm64-v8a": abi(os.environ["APK64"], "app-arm64", parts),
        "armeabi-v7a": abi(os.environ["APK32"], "app-v7a", parts),
    },
}
# 通用包：4 个 ABI，42 MB，按 20 MiB 切开放自己域名。
# 键名 universal 不是 ABI 名，客户端的 SUPPORTED_ABIS 循环不会误命中它，
# 只有「一个 ABI 都没匹配上」时才走这条（模拟器、x86 设备）。
univ = os.environ.get("APKU")
if univ and os.path.exists(univ):
    n = 0
    try:
        with open(os.path.join(out, ".n.app-universal")) as f:
            n = int(f.read().strip())
    except Exception:
        n = 3
    entry = abi(univ, "app-universal", n)
    if not os.path.exists(os.path.join(out, "app-universal.apk")):
        entry.pop("url", None)          # 42 MB 超上限，只留分片
    doc["abis"]["universal"] = entry

with open(os.path.join(out, "latest.json"), "w") as f:
    json.dump(doc, f, ensure_ascii=False, indent=2)
print("latest.json →", doc["versionCode"], doc["versionName"], doc["commit"]["short"])
PY

rm -f "$OUT"/.n.*
echo "== $OUT =="
ls -l "$OUT"
