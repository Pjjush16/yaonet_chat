#!/bin/bash
# 唯一正确的部署入口。必须 --config 显式指定，否则 wrangler 会向上找到
# yaonet_im/wrangler.jsonc 之类只含 assets 的配置，把 Worker 脚本整个覆盖成静态站。
set -e
cd "$(dirname "$0")"
exec npx --yes wrangler@4 deploy --config wrangler.toml "$@"
