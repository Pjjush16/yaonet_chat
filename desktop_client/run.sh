#!/usr/bin/env bash
# YAONET Chat 桌面端启动脚本。需要 JDK 17+（只用到 JDK 自带库，无第三方依赖）。
cd "$(dirname "$0")"
JAVA=${JAVA:-java}
# 公司代理/网关替换证书时，指向系统 CA 包即可
if [ -z "$YAONET_CA_BUNDLE" ] && [ -f /etc/ssl/certs/ca-certificates.crt ]; then
  YAONET_CA_BUNDLE=/etc/ssl/certs/ca-certificates.crt
fi
exec "$JAVA" ${YAONET_CA_BUNDLE:+-Dyaonet.ca_bundle="$YAONET_CA_BUNDLE"} -jar yaonet_chat_desktop.jar "$@"
