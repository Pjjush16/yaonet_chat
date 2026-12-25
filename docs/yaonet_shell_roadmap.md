# 用 Telegram 的壳接 YAONET 后端：迁移路线

现状：仓库 `master` 保留上游 Telegram-FOSS（2535 个 Java 文件），`yaonet` 分支目前只构建
`YaonetApp`（WebView 壳）。本文说明「怎么把界面壳换到自己的后端」，以及每个里程碑能验收什么。

## 一条原则：换数据源，不删文件

界面层（`DialogsActivity` / `ChatActivity` / `ProfileActivity` …）到处都在读 `MessagesController`
的静态表和 `TLRPC.TL_*` 对象，删协议对象等于把界面一起拆了。务实做法是**保留界面，替换数据源**：

- 不再连 MTProto（`ConnectionsManager` 不发起握手）
- 会话列表、历史消息、发送，全部走 YAONET 的 REST + WebSocket
- 把后端数据**映射成 `TLRPC` 对象**塞进 `MessagesController`，界面代码基本不动
- 加密仍然在既有加密层：本机生成密钥、消息体是密文，映射进去的 `TL_message.message` 是解密后的文本

## 里程碑

### M1 壳与品牌（能跑起来，但仍连 Telegram）
- `settings.gradle` 加回 `:TMessagesProj`，补齐 NDK / API_KEYS 占位符
- 应用名、图标、启动页、`applicationId` 保持 `org.yaonet.chat`，去掉 Telegram 登录页文案
- 验收：装到手机上能进主界面（会话列表是空的），不崩

### M2 数据源接缝（最关键的骨架）
- 新增 `org.telegram.messenger.YaonetBackend`：REST 客户端 + WebSocket 客户端 + JSON→TLRPC 映射
- 断开 `ConnectionsManager` 的真实连接，让 `MessagesController` 的数据来自 `YaonetBackend`
- 验收：会话列表显示的是 YAONET 的会话（先只读，不发送）

### M3 登录
- 复用已经跑通的方案：系统浏览器 + PKCE + ONE 托管 App Link（应用就是原来的 `YAONET chat`）
- 拿到 token 后先换 sid 会话（`/api/auth/native-session`），再喂给 `YaonetBackend`
- 验收：冷启动直接进会话列表，不需要输手机号

### M4 收发与实时
- 发送：`SendMessagesHelper` 的出口改到 `YaonetBackend.sendMessage()`，走 WS
- 收：`/ws/user` 推送 → 映射成 `TL_message` → 复用现有的「正在输入 / 已读 / 未读计数」逻辑
- 验收：两台设备互发消息，勾号与未读数和网页版一致

### M5 加密与瘦身
- 端到端加密：复用网页版那套身份密钥与信封，Android 侧做同样的事（存本机、只上传密文）
- 按需裁掉通话、付费、贴纸市场等模块（每个模块单独一个 PR，可回滚）
- 验收：服务端库里只有密文；包体明显下降

## 已知风险

- `TMessagesProj` 依赖 NDK 与 `API_KEYS`，CI 首次构建耗时很长，且失败点常在 SDK 层
- 映射 `TLRPC` 是「借壳」的关键技巧，但字段多，需要按界面实际读到的字段逐个补
- 不建议改 `applicationId`：改了签名与 App Links 校验都要重来
