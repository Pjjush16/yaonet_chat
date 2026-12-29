# YAONET Chat

自己的端到端加密聊天：后端是一个 Cloudflare Worker + D1，前端是网页 / 安卓 / 桌面三端，登录走 [YAONET ONE](https://one.yaonet.de5.net)。

线上：<https://chat.yaonet.de5.net>

[![license](https://img.shields.io/badge/license-GPL--3.0-blue)](LICENSE)
![android](https://img.shields.io/badge/Android-7.0%2B-3DDC84)
![runtime](https://img.shields.io/badge/Cloudflare-Workers%20%2B%20D1-F38020)

![界面](docs/screenshots/hero.png)

## 为什么要自己写

聊天后端是这个项目里唯一不能“借”的东西：想让消息真的只有自己和对方能读，服务端就不能有解密能力，也就不能是别人的服务端。所以这一套里没有第三方 IM SDK、没有推送服务、没有云端语音识别，能自己算的全部自己算。

## 功能

| | |
|---|---|
| **加密** | 每个会话、每个密钥轮次一把 AES-256-GCM 密钥；密钥只以「设备信封」形式发给收件方的各台设备，服务器存密文与信封，永远拿不到明文 |
| **多设备** | 换设备输主密码即可恢复全部会话密钥（密钥由主密码派生后加密上传），二维码配对那条路已经下线 |
| **会话** | 好友制：非好友不能私聊；单聊与群聊；群主 + 管理员两级权限，支持公告、踢人、群内昵称 |
| **实时** | WebSocket 双向；每会话一个 Durable Object 负责分配序号与扇出，另一个负责用户路由 |
| **通话** | 1:1 语音 / 视频，WebRTC P2P 直连，只有打洞失败才向 Worker 申请 TURN 凭据 |
| **语音转写** | 本地推理，音频不出设备：网页用 `transformers.js` + `onnxruntime-web`，安卓用 `sherpa-onnx` 原生库 |
| **自更新** | 不用系统 DownloadManager：按 `latest.json` 分片下载、自己拼二进制、校验 sha256，再用 `PackageInstaller` 会话安装 |
| **撤回 / 置顶 / 免打扰** | 进行中，尚未合并 |

## 三端

| 端 | 技术 | 说明 |
|---|---|---|
| 网页 | 单个 `index.html` + 原生 JS | 无框架、无构建步骤；布局、通话界面、转写全在这一个文件里 |
| 安卓 | 纯 Android framework，自绘 View | 唯一第三方依赖是 `io.github.webrtc-sdk:android`（通话）；无 AppCompat、无 RecyclerView、无 NDK 代码 |
| 桌面 | JDK 17 + Swing | 与安卓共用 `org.yaonet.core`（Json / Http / Crypto / OneAuth / ImApi / Session） |

## 架构

```mermaid
flowchart LR
  subgraph 端
    W[网页<br/>index.html]
    A[安卓 App]
    D[桌面 Swing]
  end
  W & A & D -->|HTTPS / WebSocket| K[Worker<br/>chat.example.com]
  K -->|静态资源| S[(ASSETS<br/>网页 · 语音模型)]
  K -->|密文 · 信封 · 成员| DB[(D1)]
  K -->|序号 · 扇出| DO[(Durable Objects<br/>每会话一个)]
  A <-->|WebRTC P2P| A2[对方设备]
```

- **身份**：标准 OAuth 2.0 授权码 + PKCE（S256）。公开客户端不带 secret；安卓回跳 `yaonet-shell://oauth/callback`，网页走同域回调。
- **消息**：明文只在端上出现。轮换密钥时给每台设备各发一份信封，服务端只做转发与存储。
- **静态资源**：网页和语音模型在 Worker 的 `ASSETS` 里（单文件上限 25 MiB，模型按 20 MB 分片）；**安装包不进 Worker**，只放 GitHub Pages 下载站与 Release。

## 目录

| 目录 | 说明 |
|---|---|
| `yaonet_im/web/` | 网页端、`lib/`（onnxruntime + transformers）、`models/`（本地转写模型，分片存放） |
| `yaonet_im/worker/` | `index.js`（接口 + WebSocket + 静态资源）、`wrangler.toml`、`schema.sql`、`deploy.sh` |
| `yaonet_im/tools/` | `make_latest.py`（写 `latest.json`）、`make_dl_index.py`（下载页）；`publish_dl.sh` 是旧的本地分片发布方式，已不再使用 |
| `yaonet_app/` | 安卓客户端 |
| `desktop_client/` | 桌面客户端 |
| `docs/` | 截图与设计稿 |

## 自己部署一套

### 1. 云资源

| 资源 | 做法 |
|---|---|
| Worker | `yaonet_im/worker/wrangler.toml` 里的 `name` 改成你的 |
| D1 | `wrangler d1 create <名字>`，返回的 `database_id` 填进 `wrangler.toml`，再 `wrangler d1 execute <名字> --file=schema.sql` |
| 域名 | `routes` 改成自己的域名（`custom_domain = true`），DNS 由 Cloudflare 自动建 |
| ONE | 在 ONE 里注册一个 OAuth 应用拿 `client_id`；安卓还要登记包名与签名指纹 |

### 2. 变量与机密

明文变量写进 `wrangler.toml` 的 `[vars]`——**不要只在面板里加，`wrangler deploy` 会按配置文件重建绑定，面板里手加的明文会被覆盖**：

| 变量 | 说明 |
|---|---|
| `PUBLIC_ORIGIN` | 站点完整地址，如 `https://chat.example.com` |
| `ONE_BASE` | ONE 的地址，如 `https://one.example.com` |
| `ONE_CLIENT_ID` | ONE 里登记的应用 ID |

机密用 `wrangler secret put` 写入（重新部署不会覆盖）：

| 机密 | 说明 |
|---|---|
| `SESSION_SECRET` | 给会话 cookie 签名，32 字节以上随机串 |
| `ONE_CLIENT_SECRET` | ONE 应用的 secret（原生客户端换 token 时用） |
| `TURN_KEY_ID` / `TURN_KEY_API_TOKEN` | 可选：Cloudflare Calls TURN，缺省只走 STUN |
| `TURN_URL` / `TURN_USERNAME` / `TURN_CREDENTIAL` | 可选：自建 TURN |

### 3. 部署

```bash
cd yaonet_im/worker
./deploy.sh          # 内部就是 wrangler deploy --config wrangler.toml
```

只需要 `CLOUDFLARE_API_TOKEN` 一个 secret —— 账号 ID 由流水线自己从令牌里查（`GET /accounts`）；
只有令牌同时能访问多个账号时，才需要额外提供 `CLOUDFLARE_ACCOUNT_ID` 消除歧义。

令牌按最小权限给：**Workers Scripts:Edit + D1:Read** 就够部署了——部署只把 `wrangler.toml` 里的绑定写进脚本元数据，不往库里写任何东西，不需要 `D1:Edit`（那是给 `wrangler d1 execute` / migrations 用的，建表和迁移请在本地手工跑）。如果 wrangler 报「绑定无权限」，再补一条 `D1:Edit` 即可。

### 4. 让客户端连自己的服务

客户端里服务地址是一个常量：

```java
// yaonet_app/app/src/main/java/org/yaonet/core/ImApi.java
public static final String IM_BASE = System.getProperty("yaonet.im", "https://chat.yaonet.de5.net");
```

改成自己的域名后重新编译；ONE 那头要把包名 `org.yaonet.chat` 和签名指纹一起换掉，否则登录会被拒。

## 下载与自更新

安装包**不经过 Worker**：静态资源单文件 25 MiB、整站也有上限，40 MB 的包塞不进去，
也不该让线上 Worker 天天重传几十兆二进制、以及为每次下载消耗一次请求额度。

产物由 CI 同时发到两处，两处都只保留最新一版：

| 位置 | 用途 |
|---|---|
| **GitHub Pages**：`https://download.chat.yaonet.de5.net/` | 给手机用的下载站：三个 APK + `latest.json` + 下载页 |
| **GitHub Release**：`app-v<版本>` | 归档与人工下载（Pages 挂了也能从这拿） |

下载站的文件：

| 文件 | 说明 |
|---|---|
| `app-arm64-v8a-release.apk` / `app-armeabi-v7a-release.apk` | 两个 ABI 的整包 |
| `app-universal-release.apk` | 通用包（四种 ABI），模拟器 / 不确定机型用 |
| `latest.json` | 版本号、体积、每个 ABI 的**绝对**下载地址 |
| `index.html` | 下载页 |

客户端检查更新按顺序试，任一成功即停：

1. `https://download.chat.yaonet.de5.net/latest.json`（首选，Pages）
2. `https://chat.yaonet.de5.net/api/latest`（旧版回落，现已随下载接口一起下线）
3. `https://chat.yaonet.de5.net/dl/latest.json`（更老的入口，同样已下线）

也就是说 0.13.20 及以后只依赖下载站；更老的客户端会提示「检查更新失败」，需要手动装一次。

## 构建与 CI

推送到 `yaonet` 分支后，`.github/workflows/build_app.yml` 依次做四件事：编译正式签名包 → 生成下载区 → 部署 Worker → 上传 artifact。

| Secret | 说明 |
|---|---|
| `YAONET_KEYSTORE_B64` | 签名库的 base64（`base64 -w0 app.jks`） |
| `YAONET_KEYSTORE_PASSWORD` / `YAONET_KEY_PASSWORD` / `YAONET_KEY_ALIAS` | 签名库口令与别名 |
| `CLOUDFLARE_API_TOKEN` | 没配就只编译、跳过部署；账号 ID 自动从令牌推断 |

本地编译：

```bash
cd yaonet_app
./gradlew :app:assembleRelease
```

需要 `YAONET_KEYSTORE_FILE`、`YAONET_KEYSTORE_PASSWORD`、`YAONET_KEY_ALIAS`（`YAONET_KEY_PASSWORD` 缺省复用 store 口令）；不配就走 debug 签名，装不上正式版。

## 已知取舍

- **包体**：安卓端按 ABI 分包，功能一致。体积大头是本地转写用的 `libonnxruntime.so`（未压缩 21 MB），想再瘦只能换更小的模型或改成按需下载。
- **E2EE 的代价**：忘记主密码就找不回历史消息，谁也没有后门。
- **前端是一个文件**：`index.html` 没有构建步骤，改起来方便，但已经很大；再长下去该拆了。
- **整站一起发**：网页、接口、下载区在同一个 Worker 里，所以改后端也会连带发布网页。

## 历史

早期基于 Telegram for Android 的工程做壳（编译约 20 分钟、包 55 MB），2026-12-26 起改为自写客户端与自写后端（编译 50 秒、包 85 KB 起步）。旧的 fork 代码留在标签 `telegram-fork-last` 与历史提交里，不再参与构建。

## 许可

GPL-3.0，见 [LICENSE](LICENSE)。

2026-12 从 GPL-2.0 升到 GPL-3.0：安卓端的语音识别接入 Telegram 开源的
[TinyASR](https://github.com/dkaraush/tinyasr)（库与模型均为 GPL-3.0），
GPL-2.0-only 与它不兼容，整套项目随之上到 v3。
