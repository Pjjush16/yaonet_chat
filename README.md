# YAONET Chat

自建端到端加密即时通讯：自己的后端（Cloudflare Workers + D1）＋ 自己的安卓客户端，登录走 YAONET ONE（OAuth 2.0 + PKCE）。

## 目录

| 目录 | 说明 |
|---|---|
| `yaonet_app/` | 安卓客户端（纯 Android framework，无第三方依赖、无 NDK，构建约 1 分钟） |
| `desktop_client/` | 桌面客户端（JDK 17 + Swing，共用同一套 `org.yaonet.core`） |
| `docs/` | 截图与设计稿 |

## 架构

- **身份**：`one.yaonet.de5.net` 标准 OAuth 2.0 授权码 + PKCE（S256），公开客户端不带 secret，回跳 `yaonet-shell://oauth/callback`。包名 `org.yaonet.chat` 与签名指纹在 ONE 里登记。
- **消息**：`chat.yaonet.de5.net` Worker + D1 `yaonet_im`；每会话每轮次一把 AES-GCM 密钥，密钥以设备信封形式分发，服务端只存密文。
- **客户端**：`org.yaonet/core`（Json/Http/Crypto/OneAuth/ImApi/Session）桌面与安卓共用；安卓 UI 是自绘 View，无 AppCompat、无 RecyclerView。

## 构建

推送到 `yaonet` 分支后由 `.github/workflows/build_app.yml` 自动编译 release 包并用 YAONET 正式证书签名，产物在该次 Action 的 artifact 与对应 Release 里。

本地：

```bash
cd yaonet_app
./gradlew :app:assembleRelease
```

需要环境变量 `YAONET_KEYSTORE_FILE`、`YAONET_KEYSTORE_PASSWORD`、`YAONET_KEY_ALIAS`（`YAONET_KEY_PASSWORD` 缺省复用 store 口令）。

## 历史

早期曾基于 Telegram for Android 的工程做壳（编译约 20 分钟、包 55 MB），2026-12-26 起改为自写客户端（编译 50 秒、包 85 KB）。旧的 Telegram fork 代码留在 git 标签 `telegram-fork-last` 与历史提交里，不再参与构建。
