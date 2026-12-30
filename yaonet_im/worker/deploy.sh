#!/bin/bash
# 唯一正确的部署入口。必须 --config 显式指定，否则 wrangler 会向上找到
# yaonet_im/wrangler.jsonc 之类只含 assets 的配置，把 Worker 脚本整个覆盖成静态站。
#
# 还会先检查 web/asr/：wrangler 上传静态资源是「整目录覆盖」，在一个没有 asr 的
# 干净 clone 里部署，等于把线上 1.5GB 语音模型整个删掉，所有模型立刻 404。
set -e
cd "$(dirname "$0")"

if [ "${FORCE_DEPLOY:-0}" != "1" ]; then
  n=$(find ../web/asr -type f 2>/dev/null | wc -l)
  if [ "$n" -lt 60 ]; then
    cat >&2 <<ERR
拒绝部署：../web/asr 只有 $n 个文件（应有 100+）。
静态资源是整目录覆盖上传，这样部署会抹掉线上语音模型，客户端全部 404。
先跑：python3 ../tools/asr_build.py
确实要只更新 Worker 脚本、不要模型时，用 FORCE_DEPLOY=1 ./deploy.sh
ERR
    exit 3
  fi
fi

exec npx --yes wrangler@4 deploy --config wrangler.toml "$@"
