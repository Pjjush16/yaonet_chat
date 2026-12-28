# YAONET IM

端到端加密的聊天：登录走 `one.yaonet.de5.net`，消息在浏览器里加密，服务器只存密文。

代码已就绪，**只差你自己在 ONE 注册一个应用**（我不代注册）。

---

## 架构

```
浏览器 ── 明文只在本地 ──┐
                         │ AES-256-GCM（会话密钥，浏览器生成）
                         ▼
                    ┌─────────┐
                    │ 密文+信封 │
                    └────┬────┘
                         │ HTTPS
        ┌────────────────┴────────────────┐
        │  Worker: chat.yaonet.de5.net    │
        │  · OAuth 客户端（授权码+PKCE）   │
        │  · 会话/成员/历史消息            │
        │  · HttpOnly 会话 cookie          │
        ├────────────────┬────────────────┤
        │ D1  yaonet_im  │ DO 每会话一个   │
        │ 唯一真相        │ 序号分配 + 扇出 │
        └────────────────┴────────────────┘
```

- **Worker**：登录、成员关系、历史消息读写、静态资源
- **Durable Object**（`Conversation`）：每个会话一个，负责消息序号分配与 WebSocket 广播；用的是 Hibernation API，没人说话时不产生请求
- **D1**：消息、成员、密钥信封的唯一真相。DO 里不长期存消息
- **静态资源**：`run_worker_first` 只放行 `/api/*` 和 `/ws/*`，页面本体由资源层直接返回，不吃 Worker 配额

## 端到端加密怎么做的

| 东西 | 位置 | 说明 |
| --- | --- | --- |
| 身份密钥 | 只在本机 IndexedDB | ECDH P-256 密钥对，公钥上传，私钥不出浏览器 |
| 会话密钥 | 只在本机 + 信封里 | 每个会话一个随机 AES-256-GCM 密钥，按 `epoch` 轮换 |
| 信封 | 服务器（密文） | 会话密钥用 `ECDH(我的私钥, 目标设备公钥) → HKDF-SHA256` 派生的密钥包起来，一台设备一个信封 |
| 消息 | 服务器（密文） | 服务器只拿到 `body` / `iv` / `epoch`，解不开 |

所以：**服务器（包括我自己）看不到任何消息内容**，能看到的是「谁在什么时候给哪个会话发了一条多大的消息」这类元数据。

### 边界（这些是真实取舍，不是待办）

- 私钥只在本机；换设备靠**两种自选凭证**开同一把锁：`PBKDF2-SHA256(凭证|uid, salt, 600000)` → AES-GCM 加密「身份私钥 + 本机全部会话密钥」后上传，服务器只有密文
- 两种凭证：**主密码**（用户自己设，≥12 位且有强度下限，只在脑子里，不落盘）与**恢复码**（本机生成 32 位 Base32/160 bit，可存密码管理器）。**6 位 PIN 通道已删除**，迁移时旧 `pin`/`pass` 行一并清掉
- 主密码通道只能手动重存（我们不替你记密码）；恢复码通道可以静默续备份（它存在本机 IndexedDB 的 `bk_auto`）
- 备份内容 `{v:2, id, priv, pub, name, keys:[{c,e,k}]}`：设备身份 + 每个会话每一轮的 32 字节原始密钥，所以恢复后能看到这台设备原本能解的全部历史
- 群聊的会话密钥是「一个密钥分发给所有成员设备」，成员变更后 `epoch+1` 的 API 与 UI 还没做
- 服务器能拿到会话成员和消息时间，只是拿不到内容

### 群聊

群聊走的是「每一轮一把群密钥 + 按设备逐个包信封」：所有人所有设备都拿到同一把 AES-256-GCM 密钥，服务器只存包好的信封。**成员一变就 `epoch+1`**，下一轮密钥只发给还在群里的人。

| 动作 | 服务端 | 客户端 |
| --- | --- | --- |
| 建群 | `POST /api/conversations` `{kind:'group', title, members}` | 新建面板切到「群聊」，多选 + 群名 |
| 加人 | `POST /api/conversations/:id/members` → `epoch+1` | 群详情里搜人 → 「加入」 |
| 移人 | `DELETE /api/conversations/:id/members/:uid` → 删成员、删其全部信封、`epoch+1`、踢连接 | 群详情里「移出」 |
| 旧密钥继续发 | **409 拒绝**，返回新一代 epoch | 客户端自动换轮后重发一次 |

两条硬规则，都是踩坑后加的：

1. **同一 epoch 同一设备的信封不可变**。第一份写进即是定稿；后来的写入直接 `409 冲突`。否则两个客户端会各造一把钥匙，同 epoch 的消息互相解不开（这是真实发生过的 bug）。
2. **成员名单以服务器为准**。建密钥时的收件人列表现取 `/members`，不用本地缓存的 `CUR.members`——成员刚变动时缓存是旧的，会把新人漏在门外，然后新人自己造第二把钥匙。

实测：群内双向收发、移出后被移出方立刻 403 且信封清零、移出期间的消息对被移出方不可见、加回后新消息可读而缺席期间的消息仍锁着。**新成员看不到入群前的历史**（和 WhatsApp 一致，不是 bug）。

### 扫码配对（换设备拿历史最快的路径）

老设备在「我 → 配对新设备」生成一次性配对码：

1. 客户端把本机所有 `ck:` 会话密钥打包成 JSON，用随机 32 字节 `K` 做 AES-256-GCM，`POST /api/transfers` 只上传密文
2. 二维码/链接的内容是 `https://chat.yaonet.de5.net/#pair=<id>.<K_b64url>`。**`K` 放在 URL 片段里，浏览器不会把片段发给服务器**，所以服务器同时拿到 id 和密文也解不开
3. 新设备扫码（系统相机扫开即可）或打开链接 → 没登录先把 `#pair` 存进 `sessionStorage` → 登录完成后 `boot()` 自动 claim → 解包写进 IndexedDB → 历史直接可读

一次性：`claimed_at` 打标，第二次领取返回 410；超过 1 小时的未领取记录会被顺手清掉。

实测：OpenCV 解码截图里的二维码，结果与页面链接逐字符一致；新设备登录后无需等待即可解出旧消息；配对后双向收发正常；二次领取被拒。

注意：配对只搬「老设备当下持有的那些 epoch 密钥」。比老设备更早的 epoch（老设备自己也没有）仍然解不开，这点和 WhatsApp 换设备需要云端备份是一个道理。

### 多设备：新设备由老设备接纳（对标 WhatsApp 的设备配对）

新增设备时**不重发密钥给服务器保存的明文**，而是走一次设备间接力：

1. 新设备打开会话，发现「这场会话有别人的信封、唯独没有我的」→ `POST /api/conversations/:id/keys/request` 登记需求
2. 老设备每 2 秒 `GET /api/keys/requests`，看到自家新设备在等，就把本机会话密钥用 `ECDH(老设备私钥, 新设备公钥)` 重新包一份，`POST /keys` 塞进新设备的信封，**epoch 保持不变**
3. 新设备轮询到信封 → 解出同一把密钥 → 历史消息、后续消息全部可读

实测：老设备在线时新设备 5–7 秒拿到密钥，双向收发正常，epoch 不跳。

**兜底**：老设备不在线时等约 5 秒，然后 `epoch+1` 新建密钥（绝不能复用同一 epoch，否则会覆盖旧信封把所有人锁在门外）。此时旧消息在这台设备上读不到，界面会明确写出「没等到你的另一台设备，已用新密钥继续」。失败标记 10 分钟后失效，老设备下次上线还有机会补上。

### 资料：昵称 / 签名 / 头像

显示名和身份是两件事：`users.username` 是 ONE 的统一账号名（不可改，改要去 ONE），
`profiles.nickname` 只是「别人看到的名字」。头像和签名同理，存在 `profiles` 一行里。

- 头像**在浏览器里压到 ≤10KB 再上传**：canvas 裁成正方形，先降质量再降边长（256→96），
  优先 WebP 退 JPEG，实测 2400×2400 的照片压到 2.8–5.6KB。服务器只存这一份小图，
  一行 D1 放得下，不需要为此开 R2。
- `PATCH /api/profile` 只收 `nickname`(≤24) / `bio`(≤80) / `avatar`(png|jpeg|webp 的 data URL，≤400KB)。
  超过就拒绝，不做静默截断。
- 会话列表、聊天头部、联系人搜索都走 `profiles` 的 join，所以改了昵称，正在和你聊天的人
  刷新后就能看到；`@username` 仍然显示在资料卡上，避免「昵称变了就找不到人」。

### 安全码（对标 WhatsApp 的 safety number）

`GET /api/conversations/:id/security` 返回会话里**所有成员的所有设备公钥**；客户端把它们排序拼接后 SHA-256，取十进制后 60 位，按 12 组 5 位展示。两边数字一致 = 中间没有人塞进一台假设备。核对结果只存在本机（`sec:<convId>`），服务器不知道你核对过没有。

设备管理在「我」页：列出该账号名下所有设备（设备号后 6 位 + 创建日期），非本机设备可以 `DELETE /api/devices/:id` 退出，退出时连带删掉它的信封。**这是恢复 PIN 之外的第二道口子：设备丢了不用改密码，直接踢掉即可。**

---

## 你要做的事（三步）

### 1. 在 ONE 注册应用

登录 `https://one.yaonet.de5.net` → 账号中心 →「应用与接入」→ 注册应用：

| 字段 | 填什么 |
| --- | --- |
| 名称 | `YAONET IM` |
| 回调地址 | `https://chat.yaonet.de5.net/api/auth/callback` |
| 首页 | `https://chat.yaonet.de5.net` |

拿到 `client_id` 与 `client_secret`（密钥只显示一次）。

### 2. 写三个机密

```bash
cd worker
wrangler secret put ONE_CLIENT_ID       # 上一步的 client_id
wrangler secret put ONE_CLIENT_SECRET   # 上一步的 client_secret
wrangler secret put SESSION_SECRET      # openssl rand -hex 32
```

### 3. 部署

```bash
cd worker
wrangler deploy
```

`wrangler.toml` 里已经写好：worker 名 `im`（内部名），对外的自定义域名是 `chat.yaonet.de5.net`；D1 库 `yaonet_im`（`930dc8c6-e653-4f34-a74e-02425efec61f`）、DO 迁移 `v1`、自定义域名 `chat.yaonet.de5.net`、`run_worker_first`。

表结构不用手动建，Worker 首次处理 `/api/*` 时会自己 `CREATE TABLE IF NOT EXISTS`。

---

## 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/auth/login` | 跳 ONE 授权（PKCE，state 存在 HttpOnly cookie） |
| GET | `/api/auth/callback` | 换 token → 取 userinfo → 写 `users` → 下发会话 cookie |
| POST | `/api/auth/backchannel-logout` | OIDC 后通道注销：验 RS256 签名后作废该 `sub` 的所有本地会话，并踢掉已连接的 WebSocket |
| GET | `/api/auth/logout` | 清 cookie |
| GET | `/api/me` | 当前用户 + 本机已登记设备 |
| POST | `/api/devices` | 上报设备公钥（每台设备一条） |
| GET | `/api/users?q=` | 按用户名搜人（只搜得到登录过 IM 的账号） |
| GET | `/api/keys?ids=a,b` | 取一组用户的设备公钥（做信封用） |
| GET/POST | `/api/conversations` | 列表 / 新建（`dm` 会复用已存在的单聊） |
| GET/POST | `/api/conversations/:id/messages` | 历史（`?after=seq` 增量）/ 发送（密文） |
| GET/POST | `/api/conversations/:id/keys` | 取我的信封 / 发布信封 |
| POST | `/api/conversations/:id/read` | 已读位置 |
| GET | `/api/conversations/:id/members` | 成员 |
| WS | `/ws/:id` | 实时消息、输入中、已读 |

## 后通道注销（Back-Channel Logout）

注册应用时那个「后通道注销地址」填：

```
https://chat.yaonet.de5.net/api/auth/backchannel-logout
```

它解决的是**撤销授权之后本地会话还活着**的问题。IM 的会话是一张 30 天期的签名 cookie，本身无状态；ONE 那边把授权删了，这张 cookie 在到期前照样能用。填了这个地址之后：

1. 用户在 ONE 的「已授权应用」里撤销 IM
2. ONE 用 RS256 签一个 `logout_token`（`iss`/`aud`/`iat`/`exp=+120s`/`jti`/`sub`/注销事件，不带 `nonce`），form-urlencoded POST 过来
3. 本服务拉 `one.yaonet.de5.net/oauth/jwks.json` 验签，校验 `iss`、`aud=本应用`、过期、事件类型
4. 写 `revocations(sub, revoked_at, jti)`，凡是签发时间早于这次吊销的 cookie 全部作废，同时把这个人已经连着的 WebSocket 以 `4401 revoked` 关掉

几点实现取舍：

- **按 `sub` 全端踢**，不是按单设备。ONE 的 logout_token 不带 `sid`，而且「撤销授权」本身就该是这个语义
- **同一 `jti` 重复投递不会把吊销时间往后推**。ONE 投失败会用指数退避重试（30 秒起、封顶 6 小时、12 次后标 `failed`），如果每次重试都刷新 `revoked_at`，用户在这期间重新授权登录也会被立刻踢掉
- 验签失败返回 **400** 并带原因，ONE 会把返回体记进 `last_error`，不会只剩一个状态码没法查
- 不填也能跑：ONE 会把这次投递记成 `skipped`，代价是撤销授权后对方最长还能用 30 天

## 表结构

见 `worker/schema.sql`：`users` `devices` `conversations` `members` `messages` `envelopes` `revocations`。

- `messages.seq` 由 DO 分配，`UNIQUE(conversation_id, seq)` 兜底，客户端按 `seq` 增量补拉，断线重连不丢
- `envelopes` 主键 `(conversation_id, epoch, device_id)`，一台设备一个信封，`from_pub` 让接收方不用回查发送方公钥

## 本地开发

页面是纯静态的，直接开本地服务器就能看 UI（登录态会 302 到 ONE，本地跑接口需要 `wrangler dev` 并把回调地址一并改掉）。

## 还没做的

- 群成员增删 + `epoch` 轮换（结构留好了，缺 API 与 UI）
- 图片/文件（要开 R2，容器层还没接）
- 消息编辑、撤回、转发、搜索
- Web Push 通知
- 服务端 pepper（主密码已是用户自设高熵口令，缺的是服务端侧再加一层）
- 应用内相机扫码（现在靠系统相机扫开链接，不是 App 内摄像头）
- 群主权限（现在任何成员都能加人/移人）、群名修改、退群
- 真正的 Sender Key（现在是「每轮一把群密钥分发到每个设备」，成员多时信封数量线性增长）
