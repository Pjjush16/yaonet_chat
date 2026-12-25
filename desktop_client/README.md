# YAONET Chat · 桌面端（Linux / 任意有 JDK 的系统）

纯 Java（JDK 17+）实现，**没有任何第三方依赖**，`javac` 一条命令就能编。
核心层 `org/yaonet/core` 与安卓壳共用同一套逻辑：ONE 登录、IM 接口、端到端加解密、会话存储。

## 跑起来

```bash
# 需要 JDK 17 及以上
./run.sh            # 图形界面
./run.sh --demo     # 假数据看界面，不连网
```

或者自己编：

```bash
javac -encoding UTF-8 -d out $(find src -name '*.java')
java -cp out org.yaonet.desktop.Main
```

## 登录方式（RFC 8252，和主流手机 App 一致）

1. 应用起一个 `http://127.0.0.1:<随机端口>/callback` 的本地回调；
2. 拉起系统浏览器，带 `code_challenge`（S256）去 ONE 授权；
3. 浏览器回跳本地端口，应用拿到 `code`；
4. 用 `code + code_verifier` 换 token，**全程不需要 client_secret**。

ONE 侧已经支持 loopback 回调（端口任意、忽略端口匹配），并且这类回调按公开客户端处理。

## 端到端加密

与网页端完全同一套协议，服务端只存密文：

- 身份：ECDH P-256，私钥只在本机 `~/.yaonet_chat/device.json`；
- 会话密钥：AES-256-GCM，按 epoch 轮换；
- 信封：`ECDH(我, 对方设备) → HKDF-SHA256(salt=会话 id, info="im-envelope-v1") → AES-256-GCM` 包住会话密钥；
- 消息：`AES-256-GCM(会话密钥, iv)` 套 `{"t": 文本}`。

只读自己手上的信封；历史轮次解不开就显示「已加密」，绝不会为了看历史而擅自建新轮
（建新轮会覆盖别人的信封，网页端踩过这个坑）。

## 证书 / 代理

部分网络出口会替换证书链（公司代理、云网关），JDK 自带信任库认不出来时会报
`PKIX path building failed`。指定系统 CA 包即可：

```bash
YAONET_CA_BUNDLE=/etc/ssl/certs/ca-certificates.crt ./run.sh
```

## 目录

```
src/org/yaonet/core/    Json  Http  Crypto  OneAuth  ImApi  Session   ← 安卓可原样复用
src/org/yaonet/desktop/ Main.java（Swing 界面）
tools/                  CoreSelfTest / ConvTest（命令行自检，不进 UI）
```
