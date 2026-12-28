# YAONET Chat

自建端到端加密即时通讯：自己的后端（Cloudflare Workers + D1）＋ 自己的网页端和安卓客户端，登录走 [YAONET ONE](https://one.yaonet.de5.net)（标准 OAuth 2.0 + PKCE）。

线上：<https://chat.yaonet.de5.net>

## 目录

| 目录 | 说明 |
|---|---|
| `yaonet_im/web/` | 网页端：单文件 `index.html` + 本地语音转写模型（ONNX，分片存放） |
| `yaonet_im/worker/` | 后端：一个 Worker 同时提供接口、WebSocket 和静态资源；D1 存消息、邮件式加密信封 |
| `yaonet_im/tools/` | 发布工具：把编译出的 APK 整理成 `/dl` 下载区（整包 + 分片 + `latest.json`） |
| `yaonet_app/` | 安卓客户端（纯 Android framework，无第三方 UI 依赖、无 NDK，构建约 1 分钟） |
| `desktop_client/` | 桌面客户端（JDK 17 + Swing，共用同一套 `org.yaonet.core`） |
| `docs/` | 截图与设计稿 |

## 架构

- **身份**：标准 OAuth 2.0 授权码 + PKCE（S256）。公开客户端不带 secret，安卓回跳 `yaonet-shell://oauth/callback`，网页走同域回调。包名 `org.yaonet.chat` 与签名指纹在 ONE 里登记。
- **消息**：每个会话、每个密钥轮次一把 AES-GCM 密钥；密钥以「设备信封」形式发给收件方的各台设备，服务端只存密文和信封，解不开也删不掉你的历史（只能删你自己的库）。
- **实时**：每会话一个 Durable Object 负责分配序号与 WebSocket 扇出，另一个 DO 负责用户路由。
- **语音转写**：全部在本地跑。网页用 `transformers.js` + `onnxruntime-web`（模型在 `web/models`，按 20 MB 分片存放，因为静态资源单文件上限 25 MiB），安卓用 `sherpa-onnx` 原生库，都不上传音频。
- **通话**：1:1 音视频走 WebRTC P2P，信令复用同一个 WebSocket；只有 NAT 打洞失败时才向 Worker 申请 Cloudflare TURN 凭据。

## 部署

### 1. 云资源

| 资源 | 需要什么 |
|---|---|
| Cloudflare Worker | 名字随意，`yaonet_im/worker/wrangler.toml` 里的 `name` 改成你的 |
| D1 | `wrangler d1 create <名字>`，把返回的 `database_id` 填进 `wrangler.toml`，再 `wrangler d1 execute <名字> --file=schema.sql` |
| 域名 | `wrangler.toml` 里 `routes` 改成你自己的域名（`custom_domain = true`） |
| ONE 应用 | 在 ONE 里注册一个 OAuth 应用，拿 `client_id`；网页端不填 secret |

### 2. Worker 变量与机密

明文变量写进 `wrangler.toml` 的 `[vars]`（**不要只在面板里加，`wrangler deploy` 会按配置重建绑定，面板里手加的明文会被覆盖**）：

| 变量 | 说明 |
|---|---|
| `PUBLIC_ORIGIN` | 站点完整地址，如 `https://chat.example.com` |
| `ONE_BASE` | ONE 的地址，如 `https://one.example.com` |
| `ONE_CLIENT_ID` | ONE 里登记的应用 ID |

机密用 `wrangler secret put` 写入（重新部署不会覆盖）：

| 机密 | 说明 |
|---|---|
| `SESSION_SECRET` | 给会话 cookie 签名，32 字节以上随机串 |
| `ONE_CLIENT_SECRET` | ONE 应用的 secret（网页端不用，原生客户端换 token 时用） |
| `TURN_KEY_ID` / `TURN_KEY_API_TOKEN` | 可选：Cloudflare Calls TURN，缺省时只走 STUN |
| `TURN_URL` / `TURN_USERNAME` / `TURN_CREDENTIAL` | 可选：自建 TURN |

### 3. 首次部署

```bash
cd yaonet_im/worker
./deploy.sh                       # 内部就是 wrangler deploy --config wrangler.toml
```

需要 `CLOUDFLARE_API_TOKEN` 和 `CLOUDFLARE_ACCOUNT_ID`。

令牌按最小权限给：**Workers Scripts:Edit + D1:Read** 就够部署了——部署只把 `wrangler.toml` 里的绑定写进脚本元数据，不往库里写任何东西，不需要 `D1:Edit`（那是给 `wrangler d1 execute` / migrations 用的，建表和迁移请在本地手工跑）。如果 wrangler 报「绑定无权限」，再补一条 `D1:Edit` 即可。

### 4. 下载区（`/dl`）

`yaonet_im/web/dl/` **不入库**，是发布时现场生成的：`tools/publish_dl.sh` 读编译出来的两个 ABI 包，切成分片、算 sha256、写 `latest.json`（带版本号、体积、提交信息）。

Cloudflare 的静态资源是按目录整体部署的，所以每次部署都会把 `dl/` 换成这一版的 8 个文件，**旧版本自动消失，只保留最新版**。`latest.json` 用 `web/_headers` 强制 `no-store`，否则刚发的版本要等边缘缓存过期才可见。

## 构建

推送到 `yaonet` 分支后由 `.github/workflows/build_app.yml` 做完整的四件事：编译正式签名包 → 生成下载区 → 部署 Worker → 上传 artifact。仓库 Secrets 需要：

| Secret | 说明 |
|---|---|
| `YAONET_KEYSTORE_B64` | 签名库的 base64（`base64 -w0 app.jks`） |
| `YAONET_KEYSTORE_PASSWORD` / `YAONET_KEY_PASSWORD` / `YAONET_KEY_ALIAS` | 签名库口令与别名 |
| `CLOUDFLARE_API_TOKEN` / `CLOUDFLARE_ACCOUNT_ID` | 没配就只编译、跳过部署 |

本地编译：

```bash
cd yaonet_app
./gradlew :app:assembleRelease
```

需要 `YAONET_KEYSTORE_FILE`、`YAONET_KEYSTORE_PASSWORD`、`YAONET_KEY_ALIAS`（`YAONET_KEY_PASSWORD` 缺省复用 store 口令）；不配就走 debug 签名，装不上正式版。

## 已知取舍

- **包体**：Android 端按 ABI 分包（`splits.abi`），64 位 ~16.6 MB、32 位 ~14.1 MB，功能一致。体积大头是本地语音转写的 `libonnxruntime.so`（未压缩 21 MB）。
- **自更新**：不用系统的 DownloadManager。客户端按 `latest.json` 里的 `parts` 分片下载、自己拼二进制、校验 sha256，再用 `PackageInstaller` 会话安装；单片失败只重下那一片。
- **E2EE 代价**：换设备必须输主密码（密钥由主密码派生并加密上传），服务端无法替你解密任何一条历史消息。

## 历史

早期基于 Telegram for Android 的工程做壳（编译约 20 分钟、包 55 MB），2026-12-26 起改为自写客户端与自写后端（编译 50 秒、包 85 KB 起步）。旧的 fork 代码留在标签 `telegram-fork-last` 与历史提交里，不再参与构建。

## 许可

见 `LICENSE`。
