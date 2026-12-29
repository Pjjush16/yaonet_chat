// YANET IM —— 身份接 one.yaonet.de5.net（OAuth 2.0 授权码 + PKCE），
// 消息端到端加密（服务端只存密文），每个会话一个 Durable Object 做实时扇出。
//
// 分层：
//   Worker   = 登录、会话成员关系、历史消息读写、静态资源
//   DO       = 每个会话一个，负责序号分配、广播、在线状态（WebSocket Hibernation）
//   D1       = 唯一真相（消息/成员/信封），DO 里不长期存消息
//  客户端   = 生成密钥、加密解密；服务器拿不到明文

const SESSION_COOKIE = 'im_sid';
const OAUTH_COOKIE = 'im_oauth';
const SESSION_TTL = 60 * 60 * 24 * 30;
const COOKIE_SECURE = '; Secure';

let schemaReady = false;

async function ensureSchema(env) {
  if (schemaReady) return;
  const stmts = [
    `CREATE TABLE IF NOT EXISTS users (id TEXT PRIMARY KEY, username TEXT NOT NULL, role TEXT, created_at INTEGER NOT NULL, last_seen INTEGER)`,
    `CREATE TABLE IF NOT EXISTS devices (id TEXT PRIMARY KEY, user_id TEXT NOT NULL, name TEXT, pub TEXT NOT NULL, created_at INTEGER NOT NULL)`,
    `CREATE INDEX IF NOT EXISTS idx_devices_user ON devices(user_id)`,
    `CREATE TABLE IF NOT EXISTS device_pairs (id TEXT PRIMARY KEY, user_id TEXT NOT NULL, device_id TEXT NOT NULL, pub TEXT NOT NULL, name TEXT, blob TEXT, iv TEXT, from_pub TEXT, created_at INTEGER NOT NULL, provided_at INTEGER)`,
    `CREATE INDEX IF NOT EXISTS idx_device_pairs_user ON device_pairs(user_id)`,
    `CREATE INDEX IF NOT EXISTS idx_device_pairs_created ON device_pairs(created_at)`,
    `CREATE TABLE IF NOT EXISTS conversations (id TEXT PRIMARY KEY, kind TEXT NOT NULL, title TEXT, created_by TEXT, created_at INTEGER NOT NULL, epoch INTEGER NOT NULL DEFAULT 1)`,
    `CREATE TABLE IF NOT EXISTS members (conversation_id TEXT NOT NULL, user_id TEXT NOT NULL, role TEXT NOT NULL DEFAULT 'member', joined_at INTEGER, last_read_seq INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (conversation_id, user_id))`,
    `CREATE INDEX IF NOT EXISTS idx_members_user ON members(user_id)`,
    `CREATE TABLE IF NOT EXISTS messages (id TEXT PRIMARY KEY, conversation_id TEXT NOT NULL, seq INTEGER NOT NULL, sender_id TEXT NOT NULL, device_id TEXT, kind TEXT NOT NULL DEFAULT 'text', body TEXT NOT NULL, iv TEXT, epoch INTEGER NOT NULL DEFAULT 1, created_at INTEGER NOT NULL, UNIQUE (conversation_id, seq))`,
    `CREATE INDEX IF NOT EXISTS idx_messages_conv ON messages(conversation_id, seq)`,
    `CREATE TABLE IF NOT EXISTS revocations (sub TEXT PRIMARY KEY, revoked_at INTEGER NOT NULL, jti TEXT)`,
    `CREATE TABLE IF NOT EXISTS envelopes (conversation_id TEXT NOT NULL, epoch INTEGER NOT NULL, device_id TEXT NOT NULL, user_id TEXT NOT NULL, payload TEXT NOT NULL, iv TEXT NOT NULL, from_pub TEXT, created_by TEXT, created_at INTEGER NOT NULL, PRIMARY KEY (conversation_id, epoch, device_id))`,
    // 身份私钥的「密文」备份。密钥由恢复码派生，服务器只存解不开的 blob。
    // 新设备索要会话密钥：老设备看到后把密钥重新包一份给新设备，服务器全程只见密文
    `CREATE TABLE IF NOT EXISTS key_requests (conversation_id TEXT NOT NULL, device_id TEXT NOT NULL, user_id TEXT NOT NULL, epoch INTEGER NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY (conversation_id, device_id))`,
    // 一次性配对码：老设备把「会话密钥包」加密上传，新设备凭二维码里的密钥解开。服务器两样都只有密文
    `CREATE TABLE IF NOT EXISTS device_transfers (id TEXT PRIMARY KEY, user_id TEXT NOT NULL, blob TEXT NOT NULL, iv TEXT NOT NULL, created_at INTEGER NOT NULL, claimed_at INTEGER)`,
    `CREATE TABLE IF NOT EXISTS key_backups (user_id TEXT PRIMARY KEY, blob TEXT NOT NULL, iv TEXT NOT NULL, salt TEXT NOT NULL DEFAULT '', iterations INTEGER NOT NULL DEFAULT 600000, version INTEGER NOT NULL DEFAULT 1, device_id TEXT, updated_at INTEGER NOT NULL)`,
    // 一份私钥可以有多把不同的钥匙来解：6 位便捷码、自设口令、超长恢复码。
    // 每一行都是同一把私钥被不同 KEK 加密后的密文，随便丢哪一行都不影响其它行。
    // 展示资料：昵称/签名/头像。和 ONE 的账户名分开——账户名是身份，这些只是显示
    `CREATE TABLE IF NOT EXISTS profiles (user_id TEXT PRIMARY KEY, nickname TEXT, bio TEXT, avatar TEXT, updated_at INTEGER NOT NULL)`,
    `CREATE TABLE IF NOT EXISTS key_backups2 (user_id TEXT NOT NULL, kind TEXT NOT NULL, blob TEXT NOT NULL, iv TEXT NOT NULL, salt TEXT NOT NULL DEFAULT '', iterations INTEGER NOT NULL DEFAULT 600000, version INTEGER NOT NULL DEFAULT 1, device_id TEXT, updated_at INTEGER NOT NULL, PRIMARY KEY (user_id, kind))`,
    // 好友申请：一条申请就是一行，状态 pending/accepted/rejected。
    // 同一个人对同一个人只保留一条 pending，重复发等于更新留言。
    `CREATE TABLE IF NOT EXISTS friend_requests (id TEXT PRIMARY KEY, from_id TEXT NOT NULL, to_id TEXT NOT NULL, greeting TEXT, remark TEXT, tags TEXT, status TEXT NOT NULL DEFAULT 'pending', created_at INTEGER NOT NULL, handled_at INTEGER)`,
    `CREATE INDEX IF NOT EXISTS idx_fr_to ON friend_requests(to_id, status)`,
    `CREATE INDEX IF NOT EXISTS idx_fr_from ON friend_requests(from_id, status)`,
    // 通讯录：owner 视角的备注和标签。关系是双向各存一行，删一方不影响另一方。
    `CREATE TABLE IF NOT EXISTS contacts (owner_id TEXT NOT NULL, user_id TEXT NOT NULL, remark TEXT, tags TEXT, created_at INTEGER NOT NULL, PRIMARY KEY (owner_id, user_id))`,
    `CREATE INDEX IF NOT EXISTS idx_contacts_owner ON contacts(owner_id)`,
    // 群拉人要不要群主点头：0 拉完直接进，1 先进待审队列。默认 0，和原来行为一致
    `CREATE TABLE IF NOT EXISTS group_invites (id TEXT PRIMARY KEY, conversation_id TEXT NOT NULL, user_id TEXT NOT NULL, invited_by TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'pending', created_at INTEGER NOT NULL, handled_at INTEGER, UNIQUE (conversation_id, user_id))`,
    `CREATE INDEX IF NOT EXISTS idx_ginv_conv ON group_invites(conversation_id, status)`,
    // 群二维码 / 邀请链接背后的令牌：只代表「这个群可加入」，跟群 ID 无关，
    // 泄露了也只能用来申请入群，拿不到任何历史消息（密钥按 epoch 轮换）。
    `CREATE TABLE IF NOT EXISTS group_join_tokens (token TEXT PRIMARY KEY, conversation_id TEXT NOT NULL, created_by TEXT NOT NULL, created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, revoked_at INTEGER NOT NULL DEFAULT 0)`,
    `CREATE INDEX IF NOT EXISTS idx_gjt_conv ON group_join_tokens(conversation_id, revoked_at)`,
  ];
  await env.DB.batch(stmts.map((sql) => env.DB.prepare(sql)));
  // 老库没有这一列，加一次即可；再来一次会抛「duplicate column」，吞掉就行
  try {
    await env.DB.prepare('ALTER TABLE conversations ADD COLUMN join_approval INTEGER NOT NULL DEFAULT 0').run();
  } catch (e) {}
  // 撤回：0 = 正常，非 0 = 撤回时间。撤回时顺手把 body/iv 清空，密文不留在库里，
  // 既省 500MB 配额，也符合「撤回就该没人再能解」。
  try {
    await env.DB.prepare('ALTER TABLE messages ADD COLUMN revoked_at INTEGER NOT NULL DEFAULT 0').run();
  } catch (e) {}
  // 置顶 / 免打扰是「我」对这条会话的偏好，不是会话本身的属性，所以放 members。
  // 两个 INTEGER 每人每会话 2 字节量级——比另开一张表或存 JSON 文本都省得多。
  try {
    await env.DB.prepare('ALTER TABLE members ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0').run();
  } catch (e) {}
  try {
    await env.DB.prepare('ALTER TABLE members ADD COLUMN muted INTEGER NOT NULL DEFAULT 0').run();
  } catch (e) {}
  // 群公告 / 我在群里的昵称：老库补列，重复执行会抛 duplicate column，吞掉
  try {
    await env.DB.prepare('ALTER TABLE conversations ADD COLUMN notice TEXT').run();
  } catch (e) {}
  try {
    await env.DB.prepare('ALTER TABLE members ADD COLUMN alias TEXT').run();
  } catch (e) {}
  // 谁把人拉进来的，用来显示「进群方式：由 X 邀请」
  try {
    await env.DB.prepare('ALTER TABLE members ADD COLUMN invited_by TEXT').run();
  } catch (e) {}
  await env.DB.prepare(
    `INSERT OR IGNORE INTO key_backups2 (user_id, kind, blob, iv, salt, iterations, version, device_id, updated_at)
     SELECT user_id, 'master', blob, iv, salt, iterations, version, device_id, updated_at FROM key_backups`
  ).run();
  // 旧通道收尾：pass 并入 master，6 位 PIN 一律作废（10^6 挡不住离线穷举）
  await env.DB.prepare(`INSERT OR IGNORE INTO key_backups2 (user_id, kind, blob, iv, salt, iterations, version, device_id, updated_at)
     SELECT user_id, 'master', blob, iv, salt, iterations, version, device_id, updated_at FROM key_backups2 WHERE kind = 'pass'`).run();
  await env.DB.prepare(`DELETE FROM key_backups2 WHERE kind = 'pin'`).run();
  await env.DB.prepare(`DELETE FROM key_backups2 WHERE kind = 'pass'`).run();
  schemaReady = true;
}

// ---------------- 基础工具 ----------------

function json(data, status = 200, extra = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store', ...extra },
  });
}

function bad(msg, status = 400) {
  return json({ error: msg }, status);
}

function readCookie(request, name) {
  const raw = request.headers.get('Cookie') || '';
  for (const part of raw.split(';')) {
    const i = part.indexOf('=');
    if (i < 0) continue;
    if (part.slice(0, i).trim() === name) return decodeURIComponent(part.slice(i + 1).trim());
  }
  return '';
}

const enc = new TextEncoder();
const b64url = (buf) => btoa(String.fromCharCode(...new Uint8Array(buf))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
const unb64url = (s) => Uint8Array.from(atob(s.replace(/-/g, '+').replace(/_/g, '/')), (c) => c.charCodeAt(0));

async function hmacKey(secret) {
  return crypto.subtle.importKey('raw', enc.encode(secret), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign', 'verify']);
}

// 调试通道用的密钥比较：长度不等直接否，其余逐字节异或累加，避免按字符提前返回。
async function sameKey(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || !a || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

async function signSession(payload, secret) {
  const body = b64url(enc.encode(JSON.stringify(payload)));
  const sig = await crypto.subtle.sign('HMAC', await hmacKey(secret), enc.encode(body));
  return body + '.' + b64url(sig);
}

async function verifySession(token, secret) {
  const dot = token.indexOf('.');
  if (dot < 0) return null;
  const body = token.slice(0, dot);
  const sig = token.slice(dot + 1);
  const ok = await crypto.subtle.verify('HMAC', await hmacKey(secret), unb64url(sig), enc.encode(body));
  if (!ok) return null;
  let payload;
  try {
    payload = JSON.parse(new TextDecoder().decode(unb64url(body)));
  } catch {
    return null;
  }
  if (!payload || !payload.u || payload.exp < Date.now()) return null;
  return payload;
}


/* ==================== 原生客户端的 Bearer 通道 ==================== */
// 浏览器走 im_sid cookie；安卓 / 桌面客户端没有 cookie 可用，
// 登录完拿 ONE 的 access_token，后续所有 /api/* 和 /ws/* 都带 Authorization: Bearer。
//
// ONE 发的是不透明令牌（不是 JWT），所以这里不自己验签，而是拿它去问 ONE 的
// /oauth/userinfo：令牌过期、被撤销、用户被停用，ONE 那边都会当场返回 401，
// 撤权能立刻生效，不用等 token 自然到期。结果只缓存 60 秒，撤销的感知延迟可控。

const bearerCache = new Map(); // token -> { at, info }
const BEARER_TTL = 60 * 1000;

async function oneUserinfoByToken(env, token) {
  const hit = bearerCache.get(token);
  if (hit && Date.now() - hit.at < BEARER_TTL) return hit.info;
  const base = env.ONE_BASE || 'https://one.yaonet.de5.net';
  // 4 秒太短：ONE 冷启动或跨境抖动时一次超时就被判成「令牌无效」，
  // 客户端看到的是莫名其妙的 401，然后每 5 秒重连一次。给 8 秒，网络层失败再试一次；
  // 401/403 是确定性的拒绝，不重试。
  let info = null;
  for (let attempt = 0; attempt < 2; attempt++) {
    const res = await fetch(base.replace(/\/+$/, '') + '/oauth/userinfo', {
      headers: { authorization: 'Bearer ' + token },
      signal: AbortSignal.timeout(8000),
    }).catch(() => null);
    if (!res) continue;
    if (res.status === 401 || res.status === 403) break;
    if (!res.ok) continue;
    info = await res.json().catch(() => null);
    if (info && info.sub) break;
    info = null;
  }
  if (!info || !info.sub) {
    bearerCache.delete(token);
    return null;
  }
  bearerCache.set(token, { at: Date.now(), info });
  // 简单清理：表太大说明有异常流量，直接丢掉最旧的一半
  if (bearerCache.size > 500) {
    const keys = [...bearerCache.keys()].slice(0, 250);
    for (const k of keys) bearerCache.delete(k);
  }
  return info;
}

async function userByOneInfo(env, info) {
  const now = Date.now();
  const existing = await env.DB.prepare('SELECT * FROM users WHERE id = ?').bind(info.sub).first();
  if (!existing) {
    // 首次用 App 登录：按 ONE 的资料建档，之后 /api/me 就能直接读
    await env.DB.prepare(
      `INSERT INTO users (id, username, role, created_at, last_seen) VALUES (?, ?, ?, ?, ?)
       ON CONFLICT(id) DO UPDATE SET last_seen = excluded.last_seen`
    ).bind(info.sub, info.username || info.sub, info.role || 'user', now, now).run();
  } else {
    await env.DB.prepare('UPDATE users SET last_seen = ? WHERE id = ?').bind(now, info.sub).run();
  }
  return await env.DB.prepare('SELECT * FROM users WHERE id = ?').bind(info.sub).first();
}

async function currentUser(request, env) {
  // 1) 原生客户端：Authorization: Bearer <ONE access_token>
  const authz = request.headers.get('authorization') || '';
  if (/^bearer\s+/i.test(authz)) {
    const token = authz.replace(/^bearer\s+/i, '').trim();
    if (!token) return null;
    // 先认自家签的长期会话票：客户端登录时拿 ONE 的 access_token 换一张 30 天的 sid，
    // 之后一直带 sid 出门。ONE 的 access_token 只活十几分钟，直接拿它当登录态会被反复踢下线。
    if (env.SESSION_SECRET) {
      const p = await verifySession(token, env.SESSION_SECRET);
      if (p && p.u) {
        if (p.iat) {
          const rev = await env.DB.prepare('SELECT revoked_at FROM revocations WHERE sub = ?').bind(p.u).first();
          if (rev && rev.revoked_at >= p.iat) return null;
        }
        const row2 = await env.DB.prepare('SELECT * FROM users WHERE id = ?').bind(p.u).first();
        if (row2) return row2;
      }
    }
    const info = await oneUserinfoByToken(env, token);
    if (!info) return null;
    // 撤销已经由 ONE 那边判定（userinfo 会 401），本地这张表只作补充
    if (info.iat) {
      const rev = await env.DB.prepare('SELECT revoked_at FROM revocations WHERE sub = ?').bind(info.sub).first();
      if (rev && rev.revoked_at >= info.iat) return null;
    }
    return await userByOneInfo(env, info);
  }
  // 2) 浏览器：im_sid cookie
  if (!env.SESSION_SECRET) return null;
  const token = readCookie(request, SESSION_COOKIE);
  if (!token) return null;
  const payload = await verifySession(token, env.SESSION_SECRET);
  if (!payload) return null;
  // 用户在 ONE 撤销授权后，本地这张 30 天的 cookie 必须立刻作废，而不是等它自然过期
  if (payload.iat) {
    const rev = await env.DB.prepare('SELECT revoked_at FROM revocations WHERE sub = ?').bind(payload.u).first();
    if (rev && rev.revoked_at >= payload.iat) return null;
  }
  const row = await env.DB.prepare('SELECT * FROM users WHERE id = ?').bind(payload.u).first();
  return row || null;
}

function sha256hex(str) {
  return crypto.subtle.digest('SHA-256', enc.encode(str)).then((b) => [...new Uint8Array(b)].map((x) => x.toString(16).padStart(2, '0')).join(''));
}

/** 群邀请令牌：22 个 base64url 字符（~128 bit），猜不出来，也不带群 ID。 */
function joinToken() {
  const b = new Uint8Array(16);
  crypto.getRandomValues(b);
  return btoa(String.fromCharCode.apply(null, b)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function newId(prefix) {
  const bytes = crypto.getRandomValues(new Uint8Array(9));
  return prefix + '_' + [...bytes].map((b) => b.toString(16).padStart(2, '0')).join('');
}

// ---------------- OAuth（作为 ONE 的客户端） ----------------

// ---------------- OIDC 后通道注销（Back-Channel Logout） ----------------
//
// ONE 在「用户撤销授权」时向 /api/auth/backchannel-logout POST 一个 RS256 签名的
// logout_token（form-urlencoded）。验签通过后把这个 sub 本地所有会话作废。

const LOGOUT_EVENT = 'http://schemas.openid.net/event/backchannel-logout';

let jwksCache = { at: 0, keys: [] };

async function oneJwks(env) {
  if (jwksCache.keys.length && Date.now() - jwksCache.at < 3600e3) return jwksCache.keys;
  const res = await fetch(env.ONE_BASE + '/oauth/jwks.json', { cf: { cacheTtl: 3600 } });
  if (!res.ok) throw new Error('JWKS 拉取失败 HTTP ' + res.status);
  const data = await res.json();
  jwksCache = { at: Date.now(), keys: data.keys || [] };
  return jwksCache.keys;
}

async function verifyOneJwt(token, env) {
  const parts = String(token || '').split('.');
  if (parts.length !== 3) throw new Error('不是 JWT');
  const head = JSON.parse(new TextDecoder().decode(unb64url(parts[0])));
  if (head.alg !== 'RS256') throw new Error('alg 必须是 RS256');
  let keys;
  try { keys = await oneJwks(env); } catch (e) { return null; }
  const jwk = keys.find((k) => k.kid === head.kid) || keys[0];
  if (!jwk) throw new Error('JWKS 里没有可用公钥');
  const key = await crypto.subtle.importKey('jwk', jwk, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['verify']);
  const ok = await crypto.subtle.verify('RSASSA-PKCS1-v1_5', key, unb64url(parts[2]), enc.encode(parts[0] + '.' + parts[1]));
  if (!ok) throw new Error('签名不匹配');

  const claims = JSON.parse(new TextDecoder().decode(unb64url(parts[1])));
  const now = Math.floor(Date.now() / 1000);
  if (claims.iss !== env.ONE_BASE) throw new Error('iss 不是 ONE');
  const aud = Array.isArray(claims.aud) ? claims.aud : [claims.aud];
  if (!aud.includes(env.ONE_CLIENT_ID)) throw new Error('aud 不是本应用');
  if (!(Number(claims.exp) > now - 120)) throw new Error('token 已过期');
  if (claims.nonce) throw new Error('logout_token 不该带 nonce');
  if (!claims.events || !claims.events[LOGOUT_EVENT]) throw new Error('events 里没有注销事件');
  if (!claims.sub) throw new Error('缺 sub');
  return claims;
}

// 吊销后把这个人已经连着的 WebSocket 踢掉，否则撤权了还能继续收消息
async function kickSockets(env, userId, ctx) {
  const rows = await env.DB.prepare('SELECT conversation_id FROM members WHERE user_id = ?').bind(userId).all();
  const jobs = (rows.results || []).map((r) => {
    const stub = env.CONV.get(env.CONV.idFromName(r.conversation_id));
    return stub.fetch('https://conv/kick', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ user_id: userId }),
      signal: AbortSignal.timeout(1500),
    }).catch(() => null);
  });
  // 有 ctx 就扔后台：踢人不该卡在 DO 冷启动上
  if (ctx && typeof ctx.waitUntil === 'function') ctx.waitUntil(Promise.all(jobs));
  else Promise.all(jobs);
}

async function handleBackchannelLogout(request, env) {
  const notReady = assertOAuthConfigured(env);
  if (notReady) return notReady;
  let form;
  try {
    form = await request.formData();
  } catch {
    return bad('需要 form-urlencoded 请求体', 400);
  }
  const token = form.get('logout_token');
  if (!token) return bad('缺 logout_token', 400);

  let claims;
  try {
    claims = await verifyOneJwt(String(token), env);
  } catch (e) {
    return bad('logout_token 无效：' + String((e && e.message) || e), 400);
  }

  // ONE 投失败会重试。同一个 jti 重投时不能把吊销时间往后推，
  // 否则用户在这个窗口里重新登录也会被立刻踢掉。
  const prev = await env.DB.prepare('SELECT jti FROM revocations WHERE sub = ?').bind(claims.sub).first();
  if (!prev || prev.jti !== claims.jti) {
    await env.DB.prepare(
      `INSERT INTO revocations (sub, revoked_at, jti) VALUES (?, ?, ?)
       ON CONFLICT(sub) DO UPDATE SET revoked_at = excluded.revoked_at, jti = excluded.jti`
    ).bind(claims.sub, Date.now(), claims.jti).run();
  }
  await kickSockets(env, claims.sub);
  return new Response(null, { status: 200 });
}

// 回调失败不要直接吐 JSON：手机上是明文一坨，而且刷新回调页必然触发。
// 有会话就安静地回首页（典型场景：登录成功后又刷新了一次），没会话就带上原因回登录页。
async function authFail(request, env, reason) {
  let session = null;
  try { session = await currentUser(request, env); } catch {}
  const target = session ? '/' : '/?auth=' + encodeURIComponent(reason);
  return cookiesRedirect(target, [`${OAUTH_COOKIE}=; Path=/; HttpOnly; Max-Age=0${COOKIE_SECURE}`]);
}

function cookiesRedirect(location, cookies) {
  const headers = new Headers();
  headers.set('location', location);
  for (const c of cookies) headers.append('set-cookie', c);
  return new Response(null, { status: 302, headers });
}

function assertOAuthConfigured(env) {
  const missing = ['ONE_CLIENT_ID', 'ONE_CLIENT_SECRET'].filter((k) => !env[k]);
  if (missing.length) {
    return bad('OAuth 还没配置：缺少 ' + missing.join(' / ') + '（wrangler secret put 写入，或在 ONE 注册应用后填进来）', 500);
  }
  return null;
}

async function handleLogin(request, env) {
  const notReady = assertOAuthConfigured(env);
  if (notReady) return notReady;
  const url = new URL(request.url);
  const next = url.searchParams.get('next') || '/';
  const verifier = b64url(crypto.getRandomValues(new Uint8Array(32)));
  const digest = await crypto.subtle.digest('SHA-256', enc.encode(verifier));
  const challenge = b64url(digest);
  const state = b64url(crypto.getRandomValues(new Uint8Array(16)));
  const auth = new URL(env.ONE_BASE + '/oauth/authorize');
  auth.searchParams.set('response_type', 'code');
  auth.searchParams.set('client_id', env.ONE_CLIENT_ID);
  auth.searchParams.set('redirect_uri', env.PUBLIC_ORIGIN + '/api/auth/callback');
  auth.searchParams.set('scope', 'openid profile');
  auth.searchParams.set('state', state);
  auth.searchParams.set('code_challenge', challenge);
  auth.searchParams.set('code_challenge_method', 'S256');
  return cookiesRedirect(auth.toString(), [
    `${OAUTH_COOKIE}=${encodeURIComponent(JSON.stringify({ state, verifier, next }))}; Path=/; HttpOnly; SameSite=Lax; Max-Age=600${COOKIE_SECURE}`,
  ]);
}

async function handleCallback(request, env) {
  const notReady = assertOAuthConfigured(env);
  if (notReady) return notReady;
  const url = new URL(request.url);
  const code = url.searchParams.get('code') || '';
  const state = url.searchParams.get('state') || '';
  if (url.searchParams.get('error')) return authFail(request, env, 'denied');

  let saved = null;
  try {
    saved = JSON.parse(readCookie(request, OAUTH_COOKIE) || 'null');
  } catch {}
  if (!saved || !state || saved.state !== state) return authFail(request, env, 'state');
  if (!code) return authFail(request, env, 'nocode');

  const form = new URLSearchParams({
    grant_type: 'authorization_code',
    code,
    redirect_uri: env.PUBLIC_ORIGIN + '/api/auth/callback',
    client_id: env.ONE_CLIENT_ID,
    client_secret: env.ONE_CLIENT_SECRET,
    code_verifier: saved.verifier,
  });
  const tokenRes = await fetch(env.ONE_BASE + '/oauth/token', {
    method: 'POST',
    headers: { 'content-type': 'application/x-www-form-urlencoded' },
    body: form.toString(),
  });
  const tokens = await tokenRes.json().catch(() => ({}));
  if (!tokenRes.ok || !tokens.access_token) {
    return authFail(request, env, 'exchange');
  }

  const infoRes = await fetch(env.ONE_BASE + '/oauth/userinfo', {
    headers: { authorization: 'Bearer ' + tokens.access_token },
  });
  const info = await infoRes.json().catch(() => ({}));
  if (!infoRes.ok || !info.sub) return authFail(request, env, 'userinfo');

  const now = Date.now();
  await env.DB.prepare(
    `INSERT INTO users (id, username, role, created_at, last_seen) VALUES (?, ?, ?, ?, ?)
     ON CONFLICT(id) DO UPDATE SET username = excluded.username, role = excluded.role, last_seen = excluded.last_seen`
  ).bind(info.sub, info.username || info.sub, info.role || 'user', now, now).run();

  const sid = await signSession({ u: info.sub, iat: now, exp: now + SESSION_TTL * 1000 }, env.SESSION_SECRET);
  // 必须用 Headers.append 逐条追加：把数组塞进对象字面量会被拼成一行
  // 「...; Secure,im_oauth=...」，浏览器判定整条非法，整个会话 cookie 直接丢掉。
  return cookiesRedirect(saved.next, [
    `${SESSION_COOKIE}=${encodeURIComponent(sid)}; Path=/; HttpOnly; SameSite=Lax; Max-Age=${SESSION_TTL}${COOKIE_SECURE}`,
    `${OAUTH_COOKIE}=; Path=/; HttpOnly; Max-Age=0${COOKIE_SECURE}`,
  ]);
}

// ---------------- 业务 API ----------------

async function listConversations(env, userId) {
  const rows = await env.DB.prepare(
    `SELECT c.id, c.kind, c.title, c.epoch, c.created_at,
            COALESCE(c.notice, '') AS notice,
            c.join_approval, m.role AS my_role, m.last_read_seq,
            m.pinned, m.muted,
            (SELECT COUNT(*) FROM members mm WHERE mm.conversation_id = c.id) AS member_count,
            (SELECT body FROM messages ms WHERE ms.conversation_id = c.id ORDER BY seq DESC LIMIT 1) AS last_body,
            (SELECT iv FROM messages ms WHERE ms.conversation_id = c.id ORDER BY seq DESC LIMIT 1) AS last_iv,
            (SELECT epoch FROM messages ms WHERE ms.conversation_id = c.id ORDER BY seq DESC LIMIT 1) AS last_epoch,
            (SELECT kind FROM messages ms WHERE ms.conversation_id = c.id ORDER BY seq DESC LIMIT 1) AS last_kind,
            (SELECT created_at FROM messages ms WHERE ms.conversation_id = c.id ORDER BY seq DESC LIMIT 1) AS last_at,
            (SELECT COALESCE(MAX(seq), 0) FROM messages ms WHERE ms.conversation_id = c.id) AS last_seq
       FROM conversations c
       JOIN members m ON m.conversation_id = c.id AND m.user_id = ?
      WHERE c.kind = 'group'
         OR EXISTS (SELECT 1 FROM messages x WHERE x.conversation_id = c.id)
      ORDER BY m.pinned DESC, COALESCE(last_at, c.created_at) DESC`
  ).bind(userId).all();

  const list = rows.results || [];
  // 群聊要显示成员名单（DM 显示对方名字）
  const out = [];
  for (const c of list) {
    const mem = await env.DB.prepare(
      `SELECT u.id, u.username, COALESCE(p.nickname, '') AS nickname, COALESCE(p.avatar, '') AS avatar, m.last_read_seq
         FROM members m JOIN users u ON u.id = m.user_id LEFT JOIN profiles p ON p.user_id = u.id
        WHERE m.conversation_id = ?`
    ).bind(c.id).all();
    const members = mem.results || [];
    // 对方已读位置：单聊就是对方，群聊取成员里最靠前的那个（保守显示）
    const peerRead = members
      .filter((m) => m.id !== userId)
      .reduce((max, m) => Math.max(max, m.last_read_seq || 0), 0);
    out.push({ ...c, members, peer_read: peerRead });
  }
  return out;
}

async function createConversation(env, userId, body) {
  const kind = body.kind === 'group' ? 'group' : 'dm';
  const now = Date.now();
  if (kind === 'dm') {
    const peer = String(body.peer || '').trim();
    if (!peer) return { error: '缺少对方用户' };
    if (peer === userId) return { error: '不能和自己聊天' };
    // 只允许和好友单聊：这样「加好友」才是进私聊的唯一入口，
    // 会话列表里也就不会出现来路不明的陌生会话。
    // 好友必须是双向的：只查「我→对方」的话，对方单方面加我、或者更早的版本没有校验，
    // 都会凭空造出一个「不是好友却有会话」的私聊。两边都得在 contacts 里才算数。
    const fwd = await env.DB.prepare(
      'SELECT 1 AS ok FROM contacts WHERE owner_id = ? AND user_id = ?'
    ).bind(userId, peer).first();
    const back = await env.DB.prepare(
      'SELECT 1 AS ok FROM contacts WHERE owner_id = ? AND user_id = ?'
    ).bind(peer, userId).first();
    if (!fwd || !back) return { error: '还不是好友，先发个好友申请' };
    const exists = await env.DB.prepare(
      `SELECT c.id FROM conversations c
         JOIN members a ON a.conversation_id = c.id AND a.user_id = ?
         JOIN members b ON b.conversation_id = c.id AND b.user_id = ?
        WHERE c.kind = 'dm' LIMIT 1`
    ).bind(userId, peer).first();
    if (exists) return { id: exists.id, reused: true };
    const id = newId('c');
    await env.DB.batch([
      env.DB.prepare('INSERT INTO conversations (id, kind, title, created_by, created_at, epoch) VALUES (?, ?, NULL, ?, ?, 1)').bind(id, kind, userId, now),
      env.DB.prepare("INSERT INTO members (conversation_id, user_id, role, joined_at) VALUES (?, ?, 'member', ?)").bind(id, userId, now),
      env.DB.prepare("INSERT INTO members (conversation_id, user_id, role, joined_at) VALUES (?, ?, 'member', ?)").bind(id, peer, now),
    ]);
    return { id, reused: false };
  }

  const title = String(body.title || '').trim() || '新群聊';
  const members = Array.isArray(body.members) ? body.members.map(String) : [];
  const id = newId('c');
  const stmts = [
    env.DB.prepare('INSERT INTO conversations (id, kind, title, created_by, created_at, epoch) VALUES (?, ?, ?, ?, ?, 1)').bind(id, kind, title, userId, now),
    env.DB.prepare("INSERT INTO members (conversation_id, user_id, role, joined_at) VALUES (?, ?, 'owner', ?)").bind(id, userId, now),
  ];
  for (const m of new Set(members)) {
    if (m === userId) continue;
    stmts.push(env.DB.prepare("INSERT INTO members (conversation_id, user_id, role, joined_at) VALUES (?, ?, 'member', ?)").bind(id, m, now));
  }
  await env.DB.batch(stmts);
  return { id, reused: false };
}

/** 一个人在群里的显示名：昵称 > 用户名。系统消息里要用，别直接甩 username。 */
async function displayName(env, userId) {
  const row = await env.DB.prepare(
    `SELECT u.username, COALESCE(p.nickname, '') AS nickname
       FROM users u LEFT JOIN profiles p ON p.user_id = u.id WHERE u.id = ?`
  ).bind(userId).first();
  if (!row) return '某人';
  return row.nickname || row.username || '某人';
}

/**
 * 往会话里插一条系统消息（「X 加入了群聊」这种）。
 *
 * 走 DO 的 /send，因为会话内的 seq 只有 DO 是权威：绕过它直接写 D1，
 * 早晚会和正常消息撞主键。kind='system' 的消息 body 是明文，
 * 客户端看到这个 kind 就不解密、直接画成居中小字。
 */
async function sysMessage(env, convId, text) {
  try {
    const stub = env.CONV.get(env.CONV.idFromName(convId));
    const res = await stub.fetch('https://do/send', {
      method: 'POST',
      body: JSON.stringify({
        conversation_id: convId, sender_id: 'system', device_id: '',
        kind: 'system', body: text, iv: '', epoch: 0,
      }),
    });
    const out = await res.json();
    if (out && out.message) {
      await notifyConv(env, convId, { type: 'message', conversation_id: convId, seq: out.message.seq, sender_id: 'system' });
    }
    return out && out.message;
  } catch (e) {
    return null;
  }
}

/** 把一条轻信号扇给会话里的每个人（不是设备）。列表页和同账号其它设备靠它刷新。 */
async function notifyConv(env, convId, sig) {
  const rows = await env.DB.prepare('SELECT user_id FROM members WHERE conversation_id = ?').bind(convId).all();
  await Promise.all((rows.results || []).map((r) => notifyHub(env, r.user_id, sig, null)));
}

async function isMember(env, convId, userId) {
  const row = await env.DB.prepare('SELECT 1 AS ok FROM members WHERE conversation_id = ? AND user_id = ?').bind(convId, userId).first();
  return !!row;
}

/**
 * 真正把人放进群：换 epoch、踢掉旧 socket、发系统消息。
 * 群主直接拉人、被邀请人自己点加入、群主审核通过，三条路都走这里，
 * 免得三份逻辑各写一遍、哪天改一处忘两处。
 */
async function addMember(env, ctx, convId, target, invitedBy) {
  if (await isMember(env, convId, target)) return false;
  await env.DB.batch([
    env.DB.prepare("INSERT OR IGNORE INTO members (conversation_id, user_id, role, joined_at, invited_by) VALUES (?, ?, 'member', ?, ?)").bind(convId, target, Date.now(), invitedBy || ''),
    // 新人拿不到旧 epoch 的密钥（WhatsApp 也不给历史），所以直接从下一轮开始
    env.DB.prepare('UPDATE conversations SET epoch = epoch + 1 WHERE id = ?').bind(convId),
    env.DB.prepare('DELETE FROM group_invites WHERE conversation_id = ? AND user_id = ?').bind(convId, target),
  ]);
  const stub = env.CONV.get(env.CONV.idFromName(convId));
  const kick = stub.fetch('https://conv/kick', {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ user_id: target }),
    signal: AbortSignal.timeout(1500),
  }).catch(() => null);
  if (ctx && typeof ctx.waitUntil === 'function') ctx.waitUntil(kick);
  await notifyHub(env, target, { type: 'conv_added', conversation_id: convId });
  await sysMessage(env, convId, `${await displayName(env, target)} 加入了群聊`);
  return true;
}

async function getMessages(env, convId, after, limit) {
  const rows = await env.DB.prepare(
    `SELECT id, seq, sender_id, device_id, kind, body, iv, epoch, created_at, revoked_at
       FROM messages WHERE conversation_id = ? AND seq > ? ORDER BY seq ASC LIMIT ?`
  ).bind(convId, after, limit).all();
  return rows.results || [];
}

async function publishEnvelopes(env, convId, userId, body) {
  const epoch = Number(body.epoch || 0);
  const items = Array.isArray(body.envelopes) ? body.envelopes : [];
  if (!epoch || !items.length) return { error: '缺少 epoch 或信封' };
  // 轮次只能由服务端推进（加人/踢人/退群/审核通过），客户端不许自己往前跳。
  // 以前这里用 MAX(epoch, ?)，客户端拿不到密钥时自己 epoch+1 兜底，一跳就把所有人甩在
  // 旧轮上，其他人被 409 追着跑、再各自 +1，epoch 单向上涨永远追不上，信封表全是没人用的轮次。
  const conv = await env.DB.prepare('SELECT epoch FROM conversations WHERE id = ?').bind(convId).first();
  if (!conv) return { error: '会话不存在' };
  if (epoch > conv.epoch) return { error: '这一轮还没开始', epoch: conv.epoch, ahead: true };
  if (epoch < conv.epoch) return { error: '这一轮已经过去了', epoch: conv.epoch, stale: true };
  // 只给「现在还在群里」的人写信封。名单过期时会给已经离开的人留一份新轮密钥，
  // 他再被拉回来就能白拿中间那几轮，跟「新人拿不到历史」自相矛盾。
  const memRows = await env.DB.prepare('SELECT user_id FROM members WHERE conversation_id = ?').bind(convId).all();
  const alive = new Set((memRows.results || []).map((r) => r.user_id));
  const keep = items.filter((it) => it.device_id && it.user_id && it.payload && alive.has(it.user_id));
  if (!keep.length) return { error: '没有可投递的成员', epoch: conv.epoch };
  // 同一 epoch、同一设备只能有「一把」密钥的信封：先写者定稿。
  // 否则两个客户端会各造一把钥匙，同 epoch 的消息互相解不开（真实踩过）。
  const claimed = keep.map((i) => i.device_id).filter(Boolean);
  if (claimed.length) {
    const marks = claimed.map(() => '?').join(',');
    const dup = await env.DB.prepare(
      `SELECT device_id FROM envelopes WHERE conversation_id = ? AND epoch = ? AND device_id IN (${marks}) LIMIT 1`
    ).bind(convId, epoch, ...claimed).first();
    if (dup) return { error: '这个 epoch 的密钥已经有人建过了，请用现有那把', conflict: true, epoch };
  }
  const now = Date.now();
  const stmts = [];
  for (const it of keep) {
    stmts.push(env.DB.prepare(
      `INSERT INTO envelopes (conversation_id, epoch, device_id, user_id, payload, iv, from_pub, created_by, created_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(conversation_id, epoch, device_id) DO UPDATE SET payload = excluded.payload, iv = excluded.iv, from_pub = excluded.from_pub`
    ).bind(convId, epoch, it.device_id, it.user_id, it.payload, it.iv || '', it.from_pub || '', userId, now));
  }
  for (const it of keep) {
    stmts.push(env.DB.prepare('DELETE FROM key_requests WHERE conversation_id = ? AND device_id = ?')
      .bind(convId, it.device_id));
  }
  await env.DB.batch(stmts);
  return { ok: true, epoch };
}

async function fetchEnvelopes(env, convId, userId, epoch) {
  const rows = await env.DB.prepare(
    `SELECT epoch, device_id, payload, iv, from_pub FROM envelopes WHERE conversation_id = ? AND user_id = ? AND epoch >= ? ORDER BY epoch ASC`
  ).bind(convId, userId, epoch || 1).all();
  return rows.results || [];
}

// 联系人页：没有关键词时列出所有人（最近活跃优先），有关键词就退化成搜索
async function listUsers(env, q, selfId) {
  const raw = String(q || '').trim();
  if (raw) return searchUsers(env, raw, selfId);
  const rows = await env.DB.prepare(
    `SELECT u.id, u.username, COALESCE(p.nickname, '') AS nickname, COALESCE(p.avatar, '') AS avatar,
            COALESCE(u.last_seen, u.created_at) AS seen
       FROM users u LEFT JOIN profiles p ON p.user_id = u.id
      WHERE u.id != ? ORDER BY seen DESC LIMIT 100`
  ).bind(selfId).all();
  return rows.results || [];
}

async function searchUsers(env, q, selfId) {
  const raw = String(q || '').trim();
  if (!raw) return [];
  // `_` 是 LIKE 的单字符通配符，之前直接把它删掉，导致 chat_b 被搜成 chatb 搜不到。
  // 正确做法是转义后声明 ESCAPE。
  const escaped = raw.replace(/[\\%_]/g, (c) => '\\' + c);
  const rows = await env.DB.prepare(
    `SELECT u.id, u.username, COALESCE(p.nickname, '') AS nickname, COALESCE(p.avatar, '') AS avatar
       FROM users u LEFT JOIN profiles p ON p.user_id = u.id
      WHERE (u.username LIKE ? ESCAPE '\\' OR COALESCE(p.nickname, '') LIKE ? ESCAPE '\\') AND u.id != ?
      ORDER BY u.username LIMIT 20`
  ).bind('%' + escaped + '%', '%' + escaped + '%', selfId).all();
  return rows.results || [];
}

async function userDevices(env, ids) {
  if (!ids.length) return [];
  const marks = ids.map(() => '?').join(',');
  const rows = await env.DB.prepare(`SELECT id, user_id, name, pub, created_at FROM devices WHERE user_id IN (${marks})`).bind(...ids).all();
  return rows.results || [];
}

// ---------------- 用户级 Hub：一个账号一条常连，跨会话推送 ----------------
// 密钥接力的请求方与响应方可能是「同一个人不同设备」，而它们未必打开着同一个会话，
// 所以会话级 WS 推不到。这里按 user_id 分片，专门做这种跨会话的通知。

export class UserHub {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
  }

  async fetch(req) {
    const url = new URL(req.url);
    if (url.pathname === '/ws') {
      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);
      const device = url.searchParams.get('device') || 'anon';
      this.ctx.acceptWebSocket(server, ['d:' + device]);
      return new Response(null, { status: 101, webSocket: client });
    }
    if (url.pathname === '/notify') {
      const msg = await req.text();
      const data = JSON.parse(msg);
      const skip = data.except ? 'd:' + data.except : null;
      for (const ws of this.ctx.getWebSockets()) {
        if (skip && this.ctx.getTags(ws).includes(skip)) continue;
        try { ws.send(msg); } catch {}
      }
      return new Response('ok');
    }
    return new Response('unknown', { status: 404 });
  }

  async webSocketMessage() {}
  async webSocketClose(ws) { try { ws.close(1000, 'bye'); } catch {} }
  async webSocketError(ws) { try { ws.close(1011, 'err'); } catch {} }
}

async function notifyHub(env, userId, payload, exceptDevice) {
  try {
    const stub = env.HUB.get(env.HUB.idFromName(userId));
    await stub.fetch('https://hub/notify', {
      method: 'POST',
      body: JSON.stringify({ ...payload, except: exceptDevice || null }),
    });
  } catch {}
}

// ---------------- 通话：ICE 下发 + 信令转发 ----------------
// 原则和猜猜看那个 worker 一致：STUN 免费且不限量，先让两端打洞；
// 打洞失败才走 TURN。TURN 凭据按需现签（1 小时有效），绝不写死在客户端里。
const STUN_ONLY = [
  {
    urls: [
      'stun:stun.cloudflare.com:3478',
      'stun:stun.l.google.com:19302',
      'stun:stun1.l.google.com:19302',
      'stun:stun2.l.google.com:19302',
      'stun:stun3.l.google.com:19302',
      'stun:stun4.l.google.com:19302',
      'stun:global.stun.twilio.com:3478',
    ],
  },
];
const TURN_TTL = 3600; // 够一通电话用；泄露了也很快过期
let turnCache = { key: '', exp: 0, servers: null };

async function signCloudflareTurn(keyId, keyToken) {
  const now = Date.now();
  if (turnCache.key === keyId && turnCache.servers && turnCache.exp > now) return turnCache.servers;
  const res = await fetch(
    `https://rtc.live.cloudflare.com/v1/turn/keys/${encodeURIComponent(keyId)}/credentials/generate-ice-servers`,
    {
      method: 'POST',
      headers: { Authorization: `Bearer ${keyToken}`, 'Content-Type': 'application/json' },
      body: JSON.stringify({ ttl: TURN_TTL }),
    }
  );
  if (!res.ok) throw new Error('turn ' + res.status);
  const data = await res.json();
  const servers = Array.isArray(data.iceServers) ? data.iceServers : [];
  if (!servers.length) throw new Error('turn empty');
  // 提前 10 分钟换新，避免通话中途凭据过期
  turnCache = { key: keyId, exp: now + (TURN_TTL - 600) * 1000, servers };
  return servers;
}

async function buildIceServers(env, wantRelay) {
  const ice = STUN_ONLY.map((s) => ({ ...s, urls: [...s.urls] }));
  // 第一层：默认只给 STUN，能打洞就一分钱不花
  if (!wantRelay) return { ice, turn: 'skipped' };

  const hasCf = !!(env.TURN_KEY_ID && env.TURN_KEY_API_TOKEN);
  const hasStatic = !!env.TURN_URL;
  if (!hasCf && !hasStatic) return { ice, turn: 'none' };

  const now = Date.now();
  if (turnCache.servers && turnCache.exp > now) {
    for (const s of turnCache.servers) ice.push(s);
    return { ice, turn: 'on', cached: true };
  }

  try {
    let servers = null;
    if (hasCf) servers = await signCloudflareTurn(env.TURN_KEY_ID, env.TURN_KEY_API_TOKEN);
    else {
      // 自建 coturn 之类：TURN_URL 可逗号分隔多个地址
      servers = [{
        urls: String(env.TURN_URL).split(',').map((s) => s.trim()).filter(Boolean),
        username: env.TURN_USERNAME || '',
        credential: env.TURN_CREDENTIAL || '',
      }];
      turnCache = { key: 'static', exp: now + 10 * 60 * 1000, servers };
    }
    if (!servers || !servers.length) throw new Error('empty');
    for (const s of servers) ice.push(s);
    return { ice, turn: 'on' };
  } catch (e) {
    console.warn('turn 签发失败，本次只下发 STUN', e && e.message);
    return { ice, turn: 'failed' };
  }
}

// 只允许好友之间通话：两人得在同一个 dm 会话里，避免拿 id 乱拨
async function shareDirectConv(env, a, b) {
  const row = await env.DB.prepare(
    `SELECT 1 AS ok FROM members ma
       JOIN members mb ON mb.conversation_id = ma.conversation_id
       JOIN conversations c ON c.id = ma.conversation_id
      WHERE ma.user_id = ? AND mb.user_id = ? AND c.kind = 'dm' LIMIT 1`
  ).bind(a, b).first();
  return !!row;
}

// ---------------- Durable Object：每会话一个 ----------------

export class Conversation {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
  }

  async fetch(request) {
    const url = new URL(request.url);
    const upgrade = request.headers.get('Upgrade');

    if (upgrade === 'websocket') {
      const userId = request.headers.get('x-im-user') || '';
      if (!userId) return new Response('unauthorized', { status: 401 });
      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);
      this.ctx.acceptWebSocket(server);
      server.serializeAttachment({ user_id: userId });
      // 有人连上就让全场刷新在线名单——这是「活着」的最直接信号
      this.broadcast({ type: 'presence', online: this.onlineUsers() });
      return new Response(null, { status: 101, webSocket: client });
    }

    if (url.pathname.endsWith('/send')) {
      const body = await request.json();
      const seq = ((await this.ctx.storage.get('seq')) || 0) + 1;
      await this.ctx.storage.put('seq', seq);
      const msg = {
        id: body.id || crypto.randomUUID(),
        conversation_id: body.conversation_id,
        seq,
        sender_id: body.sender_id,
        device_id: body.device_id || '',
        kind: body.kind || 'text',
        body: body.body,
        iv: body.iv || '',
        epoch: body.epoch || 1,
        created_at: Date.now(),
      };
      await this.env.DB.prepare(
        `INSERT INTO messages (id, conversation_id, seq, sender_id, device_id, kind, body, iv, epoch, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
      ).bind(msg.id, msg.conversation_id, msg.seq, msg.sender_id, msg.device_id, msg.kind, msg.body, msg.iv, msg.epoch, msg.created_at).run();
      this.broadcast({ type: 'message', message: msg });
      return json({ message: msg });
    }

    if (url.pathname.endsWith('/revoke')) {
      // 会话内广播：正开着这个会话的人当场把气泡换成「已撤回」
      const body = await request.json();
      this.broadcast({
        type: 'revoked',
        conversation_id: body.conversation_id,
        id: body.id,
        seq: body.seq,
        sender_id: body.sender_id,
      });
      return json({ ok: true });
    }

    if (url.pathname.endsWith('/read')) {
      const body = await request.json();
      this.broadcast({ type: 'read', user_id: body.user_id, seq: body.seq });
      return json({ ok: true });
    }

    if (url.pathname.endsWith('/kick')) {
      const body = await request.json().catch(() => ({}));
      let closed = 0;
      for (const ws of this.ctx.getWebSockets()) {
        const att = ws.deserializeAttachment() || {};
        if (att.user_id === body.user_id) {
          try { ws.close(4401, 'revoked'); closed++; } catch (e) {}
        }
      }
      return json({ closed });
    }

    if (url.pathname.endsWith('/state')) {
      return json({ online: this.onlineUsers(), seq: (await this.ctx.storage.get('seq')) || 0 });
    }

    return new Response('not found', { status: 404 });
  }

  onlineUsers() {
    const ids = this.ctx.getWebSockets().map((s) => (s.deserializeAttachment() || {}).user_id).filter(Boolean);
    return [...new Set(ids)];
  }

  broadcast(data) {
    const payload = JSON.stringify(data);
    for (const ws of this.ctx.getWebSockets()) {
      try {
        ws.send(payload);
      } catch {}
    }
  }

  async webSocketMessage(ws, raw) {
    let data;
    try {
      data = JSON.parse(raw);
    } catch {
      return;
    }
    const me = (ws.deserializeAttachment() || {}).user_id;
    if (data.type === 'typing') {
      this.broadcast({ type: 'typing', user_id: me });
    } else if (data.type === 'ping') {
      ws.send(JSON.stringify({ type: 'pong' }));
    }
  }

  async webSocketClose(ws) {
    try {
      ws.close(1000, 'bye');
    } catch {}
    this.broadcast({ type: 'presence', online: this.onlineUsers() });
  }
}

// ---------------- 路由 ----------------

// 模型文件被切成 <25MiB 的分片（Workers 单文件上限），这里把 decoder 拼回一个完整文件，
// 让 onnxruntime 按正常路径请求即可，前端不用懂分片。
const DECODER_PATH = '/models/whisper-tiny/onnx/decoder_model_merged_int8.onnx';

const PARA_MODEL_PATH = '/models/paraformer/model.int8.onnx';

// 语音模型（TinyASR 38 语种 / Whisper / sherpa）存在 Cloudflare Pages 项目 yaonet-asr 上：
// 一共 1.5GB，塞进 Worker 静态资源会让每次 deploy 都传 1.5GB。
// 这里只做一层同域透传：chat.yaonet.de5.net/asr/* → yaonet-asr.pages.dev/asr/*，
// 客户端只认 chat 这个域，Pages 那边是纯私有的存储后端（也支持 Range，断点续传能过）。
const ASR_UPSTREAM = 'https://yaonet-asr.pages.dev';
const PARA_MODEL_BYTES = 81828675;

/**
 * 把 /asr/* 透传到 Pages。
 *
 * 只搬必要的头（range / if-none-match），别把 cookie、referer 带上去：
 * 上游是静态站，认这些没用。
 * 响应体直接转流，不落内存 —— 单片 20MB，转发时基本不烧 CPU（I/O 等待不计费）。
 *
 * Pages 那边有个老毛病：刚部署完、或者某个文件第一次被访问时，CF 边缘会先回一个
 * 404 / 522（几分钟后自己好）。客户端一看到 404 就当「这文件没切片」，会退错分支。
 * 所以这里非 2xx 就带时间戳参数绕缓存重试两次，仍不行才认栽。
 */
async function asrProxy(request) {
  const url = new URL(request.url);
  const init = { method: request.method, headers: new Headers() };
  for (const k of ['range', 'if-none-match', 'if-modified-since']) {
    const v = request.headers.get(k);
    if (v) init.headers.set(k, v);
  }
  init.headers.set('user-agent', 'YAONET-IM-Worker/1.0 asr-proxy');
  // Cloudflare 默认把 query 从缓存 key 里剔掉，所以 ?t= 只能绕过「不同 key」，绕不过同一 key 里的旧内容：
  // 上一版部署留下的 15 字节占位文件能被缓存好几天。这里在子请求上直接关缓存，每次都回 Pages 源站取。
  init.cf = { cacheEverything: false, cacheTtl: 0 };
  let r = null;
  for (let i = 0; i < 3; i++) {
    const q = i === 0 ? url.search : `?t=${Date.now().toString(36)}${i}`;
    try {
      r = await fetch(ASR_UPSTREAM + url.pathname + q, init);
    } catch (e) {
      r = null;
    }
    if (r && (r.ok || r.status === 304)) break;
    r = null;
    if (i < 2) await new Promise((res) => setTimeout(res, 250));
  }
  if (!r) return new Response('模型文件不存在', { status: 404, headers: { 'content-type': 'text/plain; charset=utf-8' } });
  const out = new Headers(r.headers);
  // 分片和清单都是按内容发布的，内容变了就换名字，所以可以长期缓存
  out.set('cache-control', 'public, max-age=31536000, immutable');
  out.set('access-control-allow-origin', '*');
  return new Response(r.body, { status: r.status, headers: out });
}

async function serveStitched(env, origin, name, parts, total) {
  // 先只 HEAD 一遍确认分片都在，别一边流一边才发现缺片
  for (const p of parts) {
    const r = await env.ASSETS.fetch(new Request(origin + p, { method: 'HEAD' }));
    if (!r.ok) return new Response('模型分片缺失', { status: 404 });
  }
  // 串行拉取：同一时刻只有一片在流里。四片一起 Promise.all 会同时占住
  // 4 × 20MB，逼近 Worker 128MB 内存上限，手机端一并发就整个 502。
  let i = 0;
  let reader = null;
  const stream = new ReadableStream({
    async pull(c) {
      for (;;) {
        if (!reader) {
          if (i >= parts.length) {
            c.close();
            return;
          }
          const r = await env.ASSETS.fetch(new Request(origin + parts[i++]));
          if (!r.ok) {
            c.error(new Error('模型分片读取失败'));
            return;
          }
          reader = r.body.getReader();
        }
        const { done, value } = await reader.read();
        if (done) {
          reader = null;
          continue;
        }
        c.enqueue(value);
        return;
      }
    },
  });
  const headers = {
    'content-type': 'application/octet-stream',
    'cache-control': 'public, max-age=31536000, immutable',
    'content-disposition': 'inline; filename="' + name + '"',
  };
  if (total) headers['content-length'] = String(total);
  return new Response(stream, {
    headers,
  });
}

/**
 * 原生客户端的授权落地页。
 * 三种情况：拿到 code → 交给 App；带 error → 显示原因；什么都没有 → 说明用途。
 * 页面故意不缓存、不带任何外部资源，code 只在本页停留一次。
 */
function appHandoffPage(url) {
  const code = url.searchParams.get('code') || '';
  const state = url.searchParams.get('state') || '';
  const error = url.searchParams.get('error') || '';
  const desc = url.searchParams.get('error_description') || '';
  const deep = 'yaonet-chat://oauth/callback';
  const qs = new URLSearchParams();
  if (code) qs.set('code', code);
  if (state) qs.set('state', state);
  if (error) qs.set('error', error);
  if (desc) qs.set('error_description', desc);
  const handoff = qs.toString() ? deep + '?' + qs.toString() : '';

  const title = error ? '登录没有完成' : (code ? '正在回到 YAONET Chat' : 'YAONET Chat 授权');
  const body = error
    ? `<p class="msg">授权被拒绝：<b>${esc0(desc || error)}</b></p>
       <p class="sub">回到 App 重新发起登录即可。如果反复失败，把这段错误告诉维护者。</p>`
    : code
      ? `<p class="msg">已收到授权码，正在打开 App…</p>
         <p class="sub">如果没有自动跳转，点下面的按钮。这个页面在电脑上打开是正常的——请回到手机上的 App。</p>
         <a class="btn" href="${esc0(handoff)}">打开 YAONET Chat</a>
         <p class="tiny">授权码只在本页出现一次，不会写入日志。</p>`
      : `<p class="msg">这里是 YAONET Chat 的登录回调页</p>
         <p class="sub">它只负责把 ONE 的授权结果交回手机上的 App，单独打开没有内容。</p>`;

  const html = `<!doctype html><html lang="zh-CN"><head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<meta name="robots" content="noindex, nofollow"><title>YAONET · 登录</title>
<style>
  :root { color-scheme: light dark; }
  * { box-sizing: border-box; }
  body { margin:0; min-height:100dvh; display:grid; place-items:center; padding:24px;
    background:#F7F6F2; color:#23262B;
    font:15px/1.6 -apple-system, "Segoe UI", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif; }
  .card { width:100%; max-width:380px; background:#fff; border:1px solid #E7E3DA; border-radius:18px;
    padding:28px 22px; text-align:center; box-shadow:0 2px 10px rgba(35,38,43,.04); }
  .brand { font:600 13px/1 ui-sans-serif, system-ui; letter-spacing:.18em; color:#2F6B56; margin-bottom:18px; }
  .msg { margin:0 0 8px; font-size:16px; font-weight:600; }
  .sub { margin:0 0 18px; color:#6B7280; font-size:13px; }
  .btn { display:inline-block; padding:11px 20px; border-radius:999px; background:#2F6B56; color:#fff;
    text-decoration:none; font-weight:600; font-size:14px; }
  .tiny { margin:16px 0 0; color:#9AA1AB; font-size:11px; }
  @media (prefers-color-scheme: dark) {
    body { background:#141614; color:#E8EAE6; }
    .card { background:#1B1E1B; border-color:#2A2E2A; }
    .sub { color:#9AA1AB; }
  }
</style></head><body>
  <div class="card">
    <div class="brand">YAO<span style="opacity:.55">NET</span></div>
    <p class="msg">${title}</p>
    ${body.replace(/^<p class="msg">.*?<\/p>/, '')}
  </div>
  ${handoff ? `<script>setTimeout(function(){ location.href = ${JSON.stringify(handoff)}; }, 250);</script>` : ''}
</body></html>`;
  return new Response(html, {
    status: 200,
    headers: {
      'content-type': 'text/html; charset=utf-8',
      'cache-control': 'no-store',
      'referrer-policy': 'no-referrer',
      'x-robots-tag': 'noindex',
    },
  });
}

function esc0(s) {
  return String(s == null ? '' : s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

// 发布签名证书指纹（与 CI 里的 YAONET_KEYSTORE 对应的那一枚）。换签名密钥时必须同步改这里。
const ANDROID_PACKAGE = 'org.yaonet.chat';
const ANDROID_CERT_SHA256 = '54:15:AF:2E:E2:F5:5B:19:D6:58:79:92:0A:C8:80:4F:84:4A:C7:1E:B0:84:BF:D1:F1:AE:C3:36:E7:90:5C:A1';

function assetLinks() {
  return new Response(JSON.stringify([{
    relation: ['delegate_permission/common.handle_all_urls'],
    target: {
      namespace: 'android_app',
      package_name: ANDROID_PACKAGE,
      sha256_cert_fingerprints: [ANDROID_CERT_SHA256],
    },
  }], null, 2), {
    status: 200,
    headers: {
      'content-type': 'application/json',
      'cache-control': 'public, max-age=300',
      'access-control-allow-origin': '*',
    },
  });
}

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    const path = url.pathname;

    // 语音模型：同域透传到 Pages，客户端不用知道 pages.dev 的存在
    if (path.startsWith('/asr/')) return asrProxy(request);

    if (path === DECODER_PATH) {
      return serveStitched(env, url.origin, 'decoder_model_merged_int8.onnx', [
        '/models/whisper-tiny/onnx/decoder_model_merged_int8.onnx.part0',
        '/models/whisper-tiny/onnx/decoder_model_merged_int8.onnx.part1',
      ]);
    }

    // 安卓端的原生模型（sherpa-onnx / paraformer-zh-small int8）。
    // 81.8MB 超过 assets 单文件 25MiB 上限，切成四片存放，这里拼回一个完整文件。
    if (path === PARA_MODEL_PATH) {
      return serveStitched(env, url.origin, 'model.int8.onnx', [
        '/models/paraformer/model.int8.onnx.part0',
        '/models/paraformer/model.int8.onnx.part1',
        '/models/paraformer/model.int8.onnx.part2',
        '/models/paraformer/model.int8.onnx.part3',
      ], PARA_MODEL_BYTES);
    }

    // Android App Links 校验文件：必须由 Worker 返回，
    // 静态资源层默认不发布 .well-known 这种点开头目录，会被 SPA 兜底成 index.html
    if (path === '/.well-known/assetlinks.json') return assetLinks();

    // 原生客户端的 OAuth 中转页：ONE 授权完把 code 送到这里，
    // 这一页再把它交给 App（App Links / 自定义 scheme），浏览器里不用装任何东西。
    if (path === '/oauth/app') return appHandoffPage(url);

    if (path.startsWith('/api/') || path.startsWith('/ws/')) {
      await ensureSchema(env);

      // 调试登录：Turnstile 在自动化/无痕环境里过不去时的唯一通道。
      // key 只存在 Worker secret（DEBUG_KEY）里，没配或对不上就当作没有这个接口（404），
      // 对外不暴露任何"这里需要密钥"的提示；不打印 key，不写入数据库。
      if (path === '/api/debug/session' && request.method === 'GET') {
        const given = url.searchParams.get('dk') || request.headers.get('x-yaonet-debug') || '';
        const want = env.DEBUG_KEY || '';
        if (!want || !(await sameKey(given, want))) return bad('没有这个接口', 404);
        const name = (url.searchParams.get('u') || '').trim();
        const u = name
          ? await env.DB.prepare('SELECT id, username FROM users WHERE username = ?').bind(name).first()
          : null;
        if (!u) return bad('没有这个用户', 404);
        const now = Date.now();
        const sid = await signSession({ u: u.id, iat: now, exp: now + SESSION_TTL * 1000 }, env.SESSION_SECRET);
        const next = url.searchParams.get('next') || '/';
        return new Response(null, {
          status: 302,
          headers: {
            location: next.startsWith('/') ? next : '/',
            'set-cookie': `${SESSION_COOKIE}=${encodeURIComponent(sid)}; Path=/; HttpOnly; SameSite=Lax; Max-Age=${SESSION_TTL}${COOKIE_SECURE}`,
            'cache-control': 'no-store',
          },
        });
      }

      if (path === '/api/auth/login') return handleLogin(request, env);
      if (path === '/api/auth/callback') return handleCallback(request, env);
      if (path === '/api/auth/backchannel-logout' && request.method === 'POST') {
        return handleBackchannelLogout(request, env);
      }
      // 原生客户端用 Bearer 换来一张浏览器会话 cookie：
      // App 在系统浏览器里登录完拿到 ONE 的 token，再用 token 换 im_sid，
      // 然后把这张 cookie 塞进 WebView，直接复用现成的整套网页客户端。
      if (path === '/api/auth/native-session' && request.method === 'POST') {
        const authz = request.headers.get('authorization') || '';
        if (!/^bearer\s+/i.test(authz)) return bad('需要 Bearer 令牌', 401);
        const info = await oneUserinfoByToken(env, authz.replace(/^bearer\s+/i, '').trim().replace(/\s+$/, ''));
        if (!info) return bad('令牌无效或已过期', 401);
        const userRow = await userByOneInfo(env, info);
        if (!userRow) return bad('账号不可用', 403);
        const now = Date.now();
        const sid = await signSession({ u: userRow.id, iat: now, exp: now + SESSION_TTL * 1000 }, env.SESSION_SECRET);
        return new Response(JSON.stringify({ ok: true, sid, user_id: userRow.id, username: userRow.username,
          expires_at: now + SESSION_TTL * 1000 }), {
          headers: {
            'content-type': 'application/json; charset=utf-8',
            'cache-control': 'no-store',
            'set-cookie': `${SESSION_COOKIE}=${encodeURIComponent(sid)}; Path=/; HttpOnly; SameSite=Lax; Max-Age=${SESSION_TTL}${COOKIE_SECURE}`,
          },
        });
      }

      if (path === '/api/auth/logout') {
        return new Response(null, {
          status: 302,
          headers: {
            location: '/',
            'set-cookie': `${SESSION_COOKIE}=; Path=/; HttpOnly; Max-Age=0${COOKIE_SECURE}`,
          },
        });
      }

      const user = await currentUser(request, env);
      if (!user) return bad('未登录', 401);

      if (path === '/api/me') {
        await env.DB.prepare('UPDATE users SET last_seen = ? WHERE id = ?').bind(Date.now(), user.id).run();
        const devices = await env.DB.prepare('SELECT id, name, created_at FROM devices WHERE user_id = ? ORDER BY created_at').bind(user.id).all();
        const prof = await env.DB.prepare('SELECT nickname, bio, avatar FROM profiles WHERE user_id = ?').bind(user.id).first();
        return json({
          user: { id: user.id, username: user.username, role: user.role },
          profile: { nickname: (prof && prof.nickname) || '', bio: (prof && prof.bio) || '', avatar: (prof && prof.avatar) || '' },
          devices: devices.results || [],
        });
      }

      if (path === '/api/devices' && request.method === 'POST') {
        const body = await request.json();
        if (!body.id || !body.pub) return bad('缺少 id 或公钥');
        await env.DB.prepare(
          `INSERT INTO devices (id, user_id, name, pub, created_at) VALUES (?, ?, ?, ?, ?)
           ON CONFLICT(id) DO UPDATE SET pub = excluded.pub, name = excluded.name`
        ).bind(body.id, user.id, body.name || '浏览器', body.pub, Date.now()).run();
        return json({ ok: true });
      }

      if (path === '/api/profile' && (request.method === 'PATCH' || request.method === 'POST')) {
        const b = await request.json().catch(() => ({}));
        const nickname = String(b.nickname == null ? '' : b.nickname).trim().slice(0, 24);
        const bio = String(b.bio == null ? '' : b.bio).trim().slice(0, 80);
        let avatar = b.avatar == null ? '' : String(b.avatar);
        if (avatar) {
          if (!/^data:image\/(png|jpeg|webp);base64,[A-Za-z0-9+/=]+$/.test(avatar)) return bad('头像只收 png/jpeg/webp');
          if (avatar.length > 400000) return bad('头像太大了，压一下再传');
        }
        if (nickname && nickname.length < 1) return bad('昵称不能为空');
        await env.DB.prepare(
          `INSERT INTO profiles (user_id, nickname, bio, avatar, updated_at) VALUES (?, ?, ?, ?, ?)
           ON CONFLICT(user_id) DO UPDATE SET nickname = excluded.nickname, bio = excluded.bio,
             avatar = excluded.avatar, updated_at = excluded.updated_at`
        ).bind(user.id, nickname, bio, avatar, Date.now()).run();
        return json({ ok: true, profile: { nickname, bio, avatar } });
      }

      if (path === '/api/users') {
        const all = url.searchParams.get('all') === '1';
        const q = url.searchParams.get('q') || '';
        return json({ users: all ? await listUsers(env, q, user.id) : await searchUsers(env, q, user.id) });
      }

      // ---------------- 好友：申请 / 通讯录 ----------------
      // 关系存两行（各自视角的备注和标签），删一方不影响另一方。

      if (path === '/api/friends' && request.method === 'GET') {
        const q = String(url.searchParams.get('q') || '').trim().toLowerCase();
        const rows = await env.DB.prepare(
          `SELECT c.user_id AS id, c.remark, c.tags, c.created_at, u.username,
                  COALESCE(p.nickname, '') AS nickname, COALESCE(p.avatar, '') AS avatar
             FROM contacts c JOIN users u ON u.id = c.user_id
             LEFT JOIN profiles p ON p.user_id = c.user_id
            WHERE c.owner_id = ?
            ORDER BY LOWER(COALESCE(NULLIF(c.remark, ''), NULLIF(p.nickname, ''), u.username))`
        ).bind(user.id).all();
        let list = rows.results || [];
        if (q) {
          list = list.filter((f) => (f.remark || '').toLowerCase().includes(q)
            || (f.nickname || '').toLowerCase().includes(q) || f.username.toLowerCase().includes(q));
        }
        return json({ friends: list });
      }

      // ICE 配置：默认只给 STUN；?relay=1 是直连失败后现签 TURN
      if (path === '/api/ice') {
        const r = await buildIceServers(env, url.searchParams.get('relay') === '1');
        return json(r, 200, { 'Cache-Control': 'no-store' });
      }

      // 通话信令：纯转发，不落库。消息可以补投，通话错过就是错过。
      if (path === '/api/call/signal' && request.method === 'POST') {
        const b = await request.json().catch(() => ({}));
        const to = String(b.to || '').trim();
        const type = String(b.type || '').trim();
        const callId = String(b.call || '').trim().slice(0, 40);
        if (!to || to === user.id) return bad('对方不对');
        if (!callId) return bad('缺少通话标识');
        if (!['invite', 'accept', 'reject', 'cancel', 'end', 'desc', 'ice'].includes(type)) return bad('不支持的信令');
        if (!(await shareDirectConv(env, user.id, to))) return bad('只能和好友通话', 403);

        const payload = { type: 'call', from: user.id, from_name: user.username, call: callId, t: type };
        if (type === 'invite') payload.media = b.media === 'video' ? 'video' : 'audio';
        if (type === 'desc') {
          const sdp = b.sdp && typeof b.sdp === 'object' ? b.sdp : null;
          if (!sdp || (sdp.type !== 'offer' && sdp.type !== 'answer') || typeof sdp.sdp !== 'string') return bad('SDP 不对');
          if (sdp.sdp.length > 20000) return bad('SDP 太大');
          payload.sdp = { type: sdp.type, sdp: sdp.sdp };
          payload.polite = !!b.polite;
        }
        if (type === 'ice') {
          if (!b.candidate || typeof b.candidate.candidate !== 'string') return bad('候选不对');
          payload.candidate = {
            candidate: b.candidate.candidate.slice(0, 800),
            sdpMid: b.candidate.sdpMid ?? null,
            sdpMLineIndex: b.candidate.sdpMLineIndex ?? null,
            usernameFragment: b.candidate.usernameFragment ?? null,
          };
        }
        await notifyHub(env, to, payload);
        return json({ ok: true });
      }

      if (path === '/api/friends/requests' && request.method === 'GET') {
        const box = url.searchParams.get('box') === 'out' ? 'out' : 'in';
        const mine = box === 'out' ? 'from_id' : 'to_id';
        const other = box === 'out' ? 'to_id' : 'from_id';
        const rows = await env.DB.prepare(
          `SELECT r.id, r.greeting, r.remark, r.tags, r.status, r.created_at, r.handled_at,
                  u.id AS peer_id, u.username, COALESCE(p.nickname, '') AS nickname, COALESCE(p.avatar, '') AS avatar
             FROM friend_requests r JOIN users u ON u.id = r.${other}
             LEFT JOIN profiles p ON p.user_id = u.id
            WHERE r.${mine} = ?
            ORDER BY CASE r.status WHEN 'pending' THEN 0 ELSE 1 END, r.created_at DESC LIMIT 100`
        ).bind(user.id).all();
        return json({ requests: rows.results || [] });
      }

      if (path === '/api/friends/requests' && request.method === 'POST') {
        const b = await request.json().catch(() => ({}));
        const toId = String(b.to_id || '').trim();
        if (!toId) return bad('缺少对方');
        if (toId === user.id) return bad('不能加自己');
        const target = await env.DB.prepare('SELECT id FROM users WHERE id = ?').bind(toId).first();
        if (!target) return bad('没有这个人', 404);
        const already = await env.DB.prepare('SELECT 1 FROM contacts WHERE owner_id = ? AND user_id = ?').bind(user.id, toId).first();
        if (already) return bad('已经是好友了', 409);
        const greeting = String(b.greeting == null ? '' : b.greeting).slice(0, 120);
        const remark = String(b.remark == null ? '' : b.remark).slice(0, 24);
        const tags = JSON.stringify(Array.isArray(b.tags) ? b.tags.slice(0, 5).map((t) => String(t).slice(0, 12)).filter(Boolean) : []);
        const now = Date.now();
        const exist = await env.DB.prepare(
          "SELECT id FROM friend_requests WHERE from_id = ? AND to_id = ? AND status = 'pending'"
        ).bind(user.id, toId).first();
        if (exist) {
          await env.DB.prepare('UPDATE friend_requests SET greeting = ?, remark = ?, tags = ?, created_at = ? WHERE id = ?')
            .bind(greeting, remark, tags, now, exist.id).run();
          return json({ ok: true, id: exist.id, updated: true });
        }
        const id = 'fr_' + crypto.randomUUID().replace(/-/g, '').slice(0, 20);
        await env.DB.prepare(
          'INSERT INTO friend_requests (id, from_id, to_id, greeting, remark, tags, status, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)'
        ).bind(id, user.id, toId, greeting, remark, tags, 'pending', now).run();
        await notifyHub(env, toId, { type: 'friend_request', from: user.id, name: user.username });
        return json({ ok: true, id });
      }

      const frAct = path.match(/^\/api\/friends\/requests\/([^/]+)\/(accept|reject)$/);
      if (frAct && request.method === 'POST') {
        const [, rid, act] = frAct;
        const row = await env.DB.prepare('SELECT * FROM friend_requests WHERE id = ?').bind(rid).first();
        if (!row) return bad('申请不存在', 404);
        if (row.to_id !== user.id) return bad('不是发给你的申请', 403);
        if (row.status !== 'pending') return bad('这条申请已经处理过了', 409);
        const now = Date.now();
        if (act === 'reject') {
          await env.DB.prepare("UPDATE friend_requests SET status = 'rejected', handled_at = ? WHERE id = ?").bind(now, rid).run();
          await notifyHub(env, row.from_id, { type: 'friend_rejected', by: user.id });
          return json({ ok: true, status: 'rejected' });
        }
        const b = await request.json().catch(() => ({}));
        const myRemark = String(b.remark == null ? '' : b.remark).slice(0, 24);
        const myTags = JSON.stringify(Array.isArray(b.tags) ? b.tags.slice(0, 5).map((t) => String(t).slice(0, 12)).filter(Boolean) : []);
        await env.DB.batch([
          env.DB.prepare(
            `INSERT INTO contacts (owner_id, user_id, remark, tags, created_at) VALUES (?, ?, ?, ?, ?)
             ON CONFLICT(owner_id, user_id) DO UPDATE SET remark = excluded.remark, tags = excluded.tags`
          ).bind(user.id, row.from_id, myRemark, myTags, now),
          env.DB.prepare(
            `INSERT INTO contacts (owner_id, user_id, remark, tags, created_at) VALUES (?, ?, ?, ?, ?)
             ON CONFLICT(owner_id, user_id) DO UPDATE SET remark = excluded.remark, tags = excluded.tags`
          ).bind(row.from_id, user.id, String(row.remark || ''), String(row.tags || '[]'), now),
          env.DB.prepare("UPDATE friend_requests SET status = 'accepted', handled_at = ? WHERE id = ?").bind(now, rid),
        ]);
        await notifyHub(env, row.from_id, { type: 'friend_accepted', by: user.id, name: user.username });
        return json({ ok: true, status: 'accepted' });
      }

      const frOne = path.match(/^\/api\/friends\/([^/]+)$/);
      if (frOne && (request.method === 'PATCH' || request.method === 'POST')) {
        const peer = frOne[1];
        const b = await request.json().catch(() => ({}));
        const remark = String(b.remark == null ? '' : b.remark).slice(0, 24);
        const tags = JSON.stringify(Array.isArray(b.tags) ? b.tags.slice(0, 5).map((t) => String(t).slice(0, 12)).filter(Boolean) : []);
        const row = await env.DB.prepare('SELECT 1 FROM contacts WHERE owner_id = ? AND user_id = ?').bind(user.id, peer).first();
        if (!row) return bad('还不是好友', 404);
        await env.DB.prepare('UPDATE contacts SET remark = ?, tags = ? WHERE owner_id = ? AND user_id = ?')
          .bind(remark, tags, user.id, peer).run();
        return json({ ok: true, remark, tags });
      }

      if (frOne && request.method === 'DELETE') {
        await env.DB.prepare('DELETE FROM contacts WHERE owner_id = ? AND user_id = ?').bind(user.id, frOne[1]).run();
        await env.DB.prepare('DELETE FROM contacts WHERE owner_id = ? AND user_id = ?').bind(frOne[1], user.id).run();
        return json({ ok: true });
      }

      if (path === '/api/backup' && request.method === 'GET') {
        const kind = url.searchParams.get('kind') || '';
        if (kind) {
          const row = await env.DB.prepare(
            'SELECT blob, iv, salt, iterations, version, device_id, updated_at FROM key_backups2 WHERE user_id = ? AND kind = ?'
          ).bind(user.id, kind).first();
          return json({ backup: row || null });
        }
        const rows = await env.DB.prepare(
          'SELECT kind, updated_at, device_id FROM key_backups2 WHERE user_id = ?'
        ).bind(user.id).all();
        return json({ backups: rows.results || [] });
      }

      if (path === '/api/backup' && request.method === 'POST') {
        const b = await request.json();
        const kind = String(b.kind || 'pin');
        // 只剩一个凭证：主密码。恢复码通道已下线（越多的"后路"越容易让人忘记真正那把钥匙）
        if (kind !== 'master') return bad('未知的备份类型');
        if (!b.blob || !b.iv || !b.salt) return bad('缺少备份内容');
        await env.DB.prepare(
          `INSERT INTO key_backups2 (user_id, kind, blob, iv, salt, iterations, version, device_id, updated_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT(user_id, kind) DO UPDATE SET blob = excluded.blob, iv = excluded.iv, salt = excluded.salt,
             iterations = excluded.iterations, version = excluded.version,
             device_id = excluded.device_id, updated_at = excluded.updated_at`
        ).bind(user.id, kind, b.blob, b.iv, String(b.salt), Number(b.iterations || 600000),
               Number(b.version || 1), String(b.device_id || ''), Date.now()).run();
        return json({ ok: true, kind });
      }

      // 会话级安全码素材：这个会话里所有成员的所有设备公钥
      const secMatch = path.match(/^\/api\/conversations\/([^/]+)\/security$/);
      if (secMatch) {
        const convId = secMatch[1];
        if (!(await isMember(env, convId, user.id))) return bad('不在这个会话里', 403);
        const rows = await env.DB.prepare(
          `SELECT d.id, d.user_id, d.name, d.pub, u.username
             FROM devices d
             JOIN members m ON m.user_id = d.user_id AND m.conversation_id = ?
             JOIN users u ON u.id = d.user_id
            ORDER BY d.user_id, d.created_at`
        ).bind(convId).all();
        return json({ devices: rows.results || [], conv: convId });
      }

      // 退出某台设备（只允许踢自己名下的）
      const devMatch = path.match(/^\/api\/devices\/([^/]+)$/);
      if (devMatch && request.method === 'DELETE') {
        const did = devMatch[1];
        const row = await env.DB.prepare('SELECT id, user_id FROM devices WHERE id = ?').bind(did).first();
        if (!row || row.user_id !== user.id) return bad('没有这台设备', 404);
        await env.DB.batch([
          env.DB.prepare('DELETE FROM devices WHERE id = ?').bind(did),
          env.DB.prepare('DELETE FROM envelopes WHERE device_id = ?').bind(did),
        ]);
        return json({ ok: true, kicked: did });
      }

      // 配对：老设备上传一次性密文包
      if (path === '/api/transfers' && request.method === 'POST') {
        const body = await request.json();
        const id = String(body.id || '');
        if (!/^[A-Za-z0-9_-]{12,64}$/.test(id) || !body.blob || !body.iv) return bad('参数不对');
        await env.DB.prepare(
          'INSERT OR REPLACE INTO device_transfers (id, user_id, blob, iv, created_at, claimed_at) VALUES (?, ?, ?, ?, ?, NULL)'
        ).bind(id, user.id, body.blob, body.iv, Date.now()).run();
        await env.DB.prepare('DELETE FROM device_transfers WHERE created_at < ?').bind(Date.now() - 3600 * 1000).run();
        return json({ ok: true, id });
      }

      // 配对：新设备凭 id 领一次，只能领一次
      const trMatch = path.match(/^\/api\/transfers\/([A-Za-z0-9_-]{12,64})\/claim$/);
      if (trMatch && request.method === 'POST') {
        const row = await env.DB.prepare('SELECT id, user_id, blob, iv, claimed_at FROM device_transfers WHERE id = ?')
          .bind(trMatch[1]).first();
        if (!row || row.user_id !== user.id) return bad('配对码不存在', 404);
        if (row.claimed_at) return bad('这个配对码已经用过了', 410);
        await env.DB.prepare('UPDATE device_transfers SET claimed_at = ? WHERE id = ?').bind(Date.now(), row.id).run();
        return json({ blob: row.blob, iv: row.iv });
      }

      // 新设备发起配对：把自己的公钥挂上去，等同账号的老设备点同意
      if (path === '/api/pair' && request.method === 'POST') {
        const body = await request.json();
        const dev = await env.DB.prepare('SELECT id, user_id FROM devices WHERE id = ?').bind(String(body.device_id || '')).first();
        if (!dev || dev.user_id !== user.id) return bad('设备不属于你', 403);
        if (!body.pub) return bad('缺少公钥');
        const id = crypto.randomUUID().replace(/-/g, '');
        const name = String(body.name || '').slice(0, 64);
        await env.DB.prepare(
          'INSERT INTO device_pairs (id, user_id, device_id, pub, name, created_at) VALUES (?, ?, ?, ?, ?, ?)'
        ).bind(id, user.id, dev.id, String(body.pub), name, Date.now()).run();
        // 过期清理：配对请求十分钟没人理就作废
        await env.DB.prepare('DELETE FROM device_pairs WHERE created_at < ?').bind(Date.now() - 600000).run();
        // 推到同账号的其它设备，让它在界面上问一句「要不要把密钥交给这台新设备」
        await notifyHub(env, user.id, {
          type: 'pairreq', pair_id: id, device_id: dev.id, pub: String(body.pub), name, user_id: user.id,
        }, dev.id);
        return json({ ok: true, id });
      }

      // 新设备查结果：老设备还没点同意就是 pending
      const pairGet = path.match(/^\/api\/pair\/([A-Za-z0-9]{12,64})$/);
      if (pairGet && request.method === 'GET') {
        const row = await env.DB.prepare('SELECT * FROM device_pairs WHERE id = ?').bind(pairGet[1]).first();
        if (!row || row.user_id !== user.id) return bad('配对请求不存在', 404);
        const asker = new URL(request.url).searchParams.get('device') || '';
        if (asker && asker !== row.device_id) return bad('不是这台设备发起的', 403);
        if (!row.provided_at) return json({ status: 'pending' });
        return json({ status: 'ready', blob: row.blob, iv: row.iv, from_pub: row.from_pub });
      }

      // 老设备同意：用它给的公钥加密过的包上传
      const pairProvide = path.match(/^\/api\/pair\/([A-Za-z0-9]{12,64})\/provide$/);
      if (pairProvide && request.method === 'POST') {
        const body = await request.json();
        const row = await env.DB.prepare('SELECT * FROM device_pairs WHERE id = ?').bind(pairProvide[1]).first();
        if (!row || row.user_id !== user.id) return bad('配对请求不存在', 404);
        if (row.provided_at) return bad('已经交付过了', 410);
        if (!body.blob || !body.iv || !body.from_pub) return bad('参数不对');
        const dev = await env.DB.prepare('SELECT id FROM devices WHERE id = ?').bind(String(body.device_id || '')).first();
        if (!dev) return bad('设备不属于你', 403);
        if (dev.id === row.device_id) return bad('不能用发起方自己交付', 400);
        await env.DB.prepare(
          'UPDATE device_pairs SET blob = ?, iv = ?, from_pub = ?, provided_at = ? WHERE id = ?'
        ).bind(String(body.blob), String(body.iv), String(body.from_pub), Date.now(), row.id).run();
        return json({ ok: true });
      }

      // 新设备：向「同一账号的其他设备」索要某个会话某个 epoch 的密钥
      const reqMatch = path.match(/^\/api\/conversations\/([^/]+)\/keys\/request$/);
      if (reqMatch && request.method === 'POST') {
        const convId = reqMatch[1];
        if (!(await isMember(env, convId, user.id))) return bad('不在这个会话里', 403);
        const body = await request.json();
        const dev = await env.DB.prepare('SELECT id, user_id, pub FROM devices WHERE id = ?').bind(body.device_id || '')
          .first();
        if (!dev || dev.user_id !== user.id) return bad('设备不属于你', 403);
        const epoch = Number(body.epoch || 1);
        await env.DB.prepare(
          `INSERT INTO key_requests (conversation_id, device_id, user_id, epoch, created_at) VALUES (?, ?, ?, ?, ?)
           ON CONFLICT(conversation_id, device_id) DO UPDATE SET epoch = excluded.epoch, created_at = excluded.created_at`
        ).bind(convId, dev.id, user.id, epoch, Date.now()).run();
        // 直接推到同账号的另一台设备，它不用再轮询
        await notifyHub(env, user.id, {
          type: 'keyreq', conversation_id: convId, device_id: dev.id, user_id: user.id, epoch, pub: dev.pub,
        }, dev.id);
        return json({ ok: true });
      }

      // 老设备：看看有没有自家新设备在等密钥（只回我自己账号的，且跳过当前设备）
      if (path === '/api/keys/requests') {
        const self = url.searchParams.get('device') || '';
        const rows = await env.DB.prepare(
          `SELECT r.conversation_id, r.device_id, r.user_id, r.epoch, d.pub
             FROM key_requests r JOIN devices d ON d.id = r.device_id
            WHERE r.user_id = ? AND r.device_id != ? AND r.created_at > ?`
        ).bind(user.id, self, Date.now() - 10 * 60 * 1000).all();
        return json({ requests: rows.results || [] });
      }

      if (path === '/api/keys') {
        const ids = (url.searchParams.get('ids') || '').split(',').filter(Boolean);
        return json({ devices: await userDevices(env, ids) });
      }

      if (path === '/api/conversations' && request.method === 'GET') {
        return json({ conversations: await listConversations(env, user.id) });
      }

      if (path === '/api/conversations' && request.method === 'POST') {
        const body = await request.json();
        const res = await createConversation(env, user.id, body);
        if (res.error) return bad(res.error);
        return json(res);
      }

      // 设 / 取消管理员：只有群主能改，目标只能是普通成员或管理员
      const roleMatch = path.match(/^\/api\/conversations\/([^/]+)\/members\/([^/]+)\/role$/);
      if (roleMatch && request.method === 'PATCH') {
        const convId = roleMatch[1];
        const target = roleMatch[2];
        if (!(await isMember(env, convId, user.id))) return bad('不在这个会话里', 403);
        const conv = await env.DB.prepare('SELECT kind FROM conversations WHERE id = ?').bind(convId).first();
        if (!conv || conv.kind !== 'group') return bad('只有群聊能这么做', 400);
        const mine = await env.DB.prepare('SELECT role FROM members WHERE conversation_id = ? AND user_id = ?')
          .bind(convId, user.id).first();
        if (!mine || mine.role !== 'owner') return bad('只有群主能设置管理员', 403);
        if (target === user.id) return bad('不能改自己', 400);
        const b = await request.json().catch(() => ({}));
        const role = String(b.role || '');
        if (role !== 'admin' && role !== 'member') return bad('角色只能是 admin 或 member');
        const tr = await env.DB.prepare('SELECT role FROM members WHERE conversation_id = ? AND user_id = ?')
          .bind(convId, target).first();
        if (!tr) return bad('这个人不在群里', 404);
        if (tr.role === 'owner') return bad('不能改群主', 403);
        if (tr.role === role) return json({ ok: true, role });
        await env.DB.prepare('UPDATE members SET role = ? WHERE conversation_id = ? AND user_id = ?')
          .bind(role, convId, target).run();
        await notifyConv(env, convId, { type: 'members_changed', conversation_id: convId });
        await sysMessage(env, convId, `${await displayName(env, target)} ${role === 'admin' ? '成为管理员' : '不再是管理员'}`);
        return json({ ok: true, role });
      }

      // 移出成员 / 自己退群，两个动作共用一条路由：
      //   target === 自己  → 退群（谁都可以）
      //   target !== 自己  → 踢人（只有群主）
      const memMatch = path.match(/^\/api\/conversations\/([^/]+)\/members\/([^/]+)$/);
      if (memMatch && request.method === 'DELETE') {
        const convId = memMatch[1];
        const target = memMatch[2];
        if (!(await isMember(env, convId, user.id))) return bad('不在这个会话里', 403);
        const conv = await env.DB.prepare('SELECT kind, epoch, created_by FROM conversations WHERE id = ?').bind(convId).first();
        if (!conv || conv.kind !== 'group') return bad('只有群聊能这么做', 400);
        const mine = await env.DB.prepare('SELECT role FROM members WHERE conversation_id = ? AND user_id = ?')
          .bind(convId, user.id).first();
        const isOwner = mine && mine.role === 'owner';
        const isAdmin = mine && mine.role === 'admin';
        const self = target === user.id;

        if (!self && !isOwner && !isAdmin) return bad('只有群主或管理员能移出成员', 403);
        const targetRow = await env.DB.prepare('SELECT role FROM members WHERE conversation_id = ? AND user_id = ?')
          .bind(convId, target).first();
        if (!targetRow) return json({ ok: true, already: true });
        // 管理员动不了群主和同级：给谁当管理员是群主的事，同级互踢只会打成两半
        if (!self && !isOwner && targetRow.role !== 'member') {
          return bad('只有群主能移出管理员', 403);
        }

        // 群主自己走人：还有别人就把群主交给最早加入的那位，走空了就把群一并收掉。
        // 「群主退出但群还挂着、没人能管」是最难受的状态，不给它留活口。
        let promoted = null;
        let disbanded = false;
        const left = await env.DB.prepare('SELECT COUNT(*) AS n FROM members WHERE conversation_id = ?').bind(convId).first();
        const remain = (left ? left.n : 0) - 1;
        if (self && isOwner) {
          if (remain <= 0) {
            await env.DB.batch([
              env.DB.prepare('DELETE FROM members WHERE conversation_id = ?').bind(convId),
              env.DB.prepare('DELETE FROM envelopes WHERE conversation_id = ?').bind(convId),
              env.DB.prepare('DELETE FROM group_invites WHERE conversation_id = ?').bind(convId),
              env.DB.prepare('DELETE FROM conversations WHERE id = ?').bind(convId),
            ]);
            await notifyConv(env, convId, { type: 'conv_gone', conversation_id: convId });
            return json({ ok: true, disbanded: true });
          }
          const next = await env.DB.prepare(
            "SELECT user_id FROM members WHERE conversation_id = ? AND user_id != ? ORDER BY joined_at ASC LIMIT 1"
          ).bind(convId, user.id).first();
          if (next) {
            promoted = next.user_id;
            await env.DB.prepare("UPDATE members SET role = 'owner' WHERE conversation_id = ? AND user_id = ?")
              .bind(convId, promoted).run();
          }
        }

        await env.DB.batch([
          env.DB.prepare('DELETE FROM members WHERE conversation_id = ? AND user_id = ?').bind(convId, target),
          env.DB.prepare('DELETE FROM envelopes WHERE conversation_id = ? AND user_id = ?').bind(convId, target),
          env.DB.prepare('UPDATE conversations SET epoch = epoch + 1 WHERE id = ?').bind(convId),
        ]);
        await kickSockets(env, target, ctx);

        const name = await displayName(env, target);
        if (self) {
          await sysMessage(env, convId, `${name} 退出了群聊`);
          if (promoted) await sysMessage(env, convId, `${await displayName(env, promoted)} 成为新群主`);
        } else {
          await sysMessage(env, convId, `${name} 被移出群聊`);
        }
        return json({ ok: true, epoch: conv.epoch + 1, promoted, disbanded });
      }

      // 解散群 / 改群名 / 开关「拉人需群主确认」
      // 我在群里的昵称：任何人都能改自己那一条，不需要群主
      const convMe = path.match(/^\/api\/conversations\/([^/]+)\/me$/);
      if (convMe && request.method === 'PATCH') {
        const convId = convMe[1];
        if (!(await isMember(env, convId, user.id))) return bad('不在这个会话里', 403);
        const b = await request.json().catch(() => ({}));
        const alias = String(b.alias == null ? '' : b.alias).trim().slice(0, 20);
        await env.DB.prepare('UPDATE members SET alias = ? WHERE conversation_id = ? AND user_id = ?')
          .bind(alias, convId, user.id).run();
        await notifyConv(env, convId, { type: 'members_changed', conversation_id: convId });
        return json({ ok: true, alias });
      }

      const convOne = path.match(/^\/api\/conversations\/([^/]+)$/);
      if (convOne && request.method === 'PATCH') {
        const convId = convOne[1];
        if (!(await isMember(env, convId, user.id))) return bad('不在这个会话里', 403);
        const conv = await env.DB.prepare('SELECT kind, title, notice FROM conversations WHERE id = ?').bind(convId).first();
        if (!conv) return bad('会话不存在', 404);
        if (conv.kind !== 'group') return bad('只有群聊能改设置', 400);
        const mine = await env.DB.prepare('SELECT role FROM members WHERE conversation_id = ? AND user_id = ?')
          .bind(convId, user.id).first();
        if (!mine || (mine.role !== 'owner' && mine.role !== 'admin')) return bad('只有群主或管理员能改群设置', 403);
        const ownerOnly = mine.role === 'owner';
        const b = await request.json().catch(() => ({}));
        if (!ownerOnly && (b.title != null || b.join_approval != null)) return bad('只有群主能改这项', 403);
        const sets = [];
        const vals = [];
        if (b.title != null) {
          const t = String(b.title).trim().slice(0, 40) || '群聊';
          sets.push('title = ?');
          vals.push(t);
          if (t !== conv.title) await sysMessage(env, convId, `群名改为「${t}」`);
        }
        if (b.join_approval != null) {
          sets.push('join_approval = ?');
          vals.push(b.join_approval ? 1 : 0);
        }
        if (b.notice != null) {
          const n = String(b.notice).slice(0, 500);
          sets.push('notice = ?');
          vals.push(n);
          if (n !== (conv.notice || '')) await sysMessage(env, convId, n ? '群公告已更新' : '群公告已清空');
        }
        if (!sets.length) return bad('没有要改的');
        await env.DB.prepare(`UPDATE conversations SET ${sets.join(', ')} WHERE id = ?`).bind(...vals, convId).run();
        return json({ ok: true });
      }

      if (convOne && request.method === 'DELETE') {
        const convId = convOne[1];
        if (!(await isMember(env, convId, user.id))) return bad('不在这个会话里', 403);
        const conv = await env.DB.prepare('SELECT kind FROM conversations WHERE id = ?').bind(convId).first();
        if (!conv) return json({ ok: true, already: true });
        if (conv.kind !== 'group') return bad('单聊不能解散', 400);
        const mine = await env.DB.prepare('SELECT role FROM members WHERE conversation_id = ? AND user_id = ?')
          .bind(convId, user.id).first();
        if (!mine || mine.role !== 'owner') return bad('只有群主能解散群', 403);
        await notifyConv(env, convId, { type: 'conv_gone', conversation_id: convId });
        await env.DB.batch([
          env.DB.prepare('DELETE FROM members WHERE conversation_id = ?').bind(convId),
          env.DB.prepare('DELETE FROM envelopes WHERE conversation_id = ?').bind(convId),
          env.DB.prepare('DELETE FROM group_invites WHERE conversation_id = ?').bind(convId),
          env.DB.prepare('DELETE FROM conversations WHERE id = ?').bind(convId),
        ]);
        return json({ ok: true, disbanded: true });
      }
      // 群二维码 / 邀请链接：群主和管理员才能发。旧令牌一并作废，
      // 「重新生成」就是让上一张二维码当场失效——和微信一样。
      const jtMatch = path.match(/^\/api\/conversations\/([^/]+)\/join-token$/);
      if (jtMatch) {
        const convId = jtMatch[1];
        const conv = await env.DB.prepare('SELECT kind FROM conversations WHERE id = ?').bind(convId).first();
        if (!conv || conv.kind !== 'group') return bad('只有群聊能生成邀请', 400);
        const mine = await env.DB.prepare('SELECT role FROM members WHERE conversation_id = ? AND user_id = ?')
          .bind(convId, user.id).first();
        if (!mine || (mine.role !== 'owner' && mine.role !== 'admin')) return bad('只有群主或管理员能生成邀请', 403);
        const origin = env.PUBLIC_ORIGIN || 'https://chat.yaonet.de5.net';
        if (request.method === 'GET') {
          const cur = await env.DB.prepare(
            'SELECT token, expires_at FROM group_join_tokens WHERE conversation_id = ? AND revoked_at = 0 AND expires_at > ? ORDER BY created_at DESC LIMIT 1'
          ).bind(convId, Date.now()).first();
          return json(cur
            ? { token: cur.token, expires_at: cur.expires_at, url: `${origin}/?join=${cur.token}` }
            : { token: null });
        }
        if (request.method === 'DELETE') {
          await env.DB.prepare('UPDATE group_join_tokens SET revoked_at = ? WHERE conversation_id = ? AND revoked_at = 0')
            .bind(Date.now(), convId).run();
          return json({ ok: true, token: null });
        }
        if (request.method === 'POST') {
          const expires = Date.now() + 7 * 24 * 3600 * 1000;   // 微信也是 7 天
          const token = joinToken();
          await env.DB.batch([
            env.DB.prepare('UPDATE group_join_tokens SET revoked_at = ? WHERE conversation_id = ? AND revoked_at = 0')
              .bind(Date.now(), convId),
            env.DB.prepare('INSERT INTO group_join_tokens (token, conversation_id, created_by, created_at, expires_at, revoked_at) VALUES (?, ?, ?, ?, ?, 0)')
              .bind(token, convId, user.id, Date.now(), expires),
          ]);
          return json({ token, expires_at: expires, url: `${origin}/?join=${token}` });
        }
        return bad('不支持的方法', 405);
      }

      // 扫码/点链接的人看这里：只回群名、人数、要不要审核，不回群 ID 之外的任何东西
      const joinMatch = path.match(/^\/api\/join\/([A-Za-z0-9_-]{8,64})$/);
      if (joinMatch) {
        const token = joinMatch[1];
        const row = await env.DB.prepare(
          `SELECT t.conversation_id, t.expires_at, t.revoked_at, c.title, c.join_approval
             FROM group_join_tokens t JOIN conversations c ON c.id = t.conversation_id
            WHERE t.token = ?`
        ).bind(token).first();
        if (!row || row.revoked_at || Number(row.expires_at) < Date.now()) return bad('这个邀请已经失效了', 410);
        const members = await env.DB.prepare('SELECT COUNT(*) AS n FROM members WHERE conversation_id = ?')
          .bind(row.conversation_id).first();
        const isM = await isMember(env, row.conversation_id, user.id);
        const pending = await env.DB.prepare(
          "SELECT status FROM group_invites WHERE conversation_id = ? AND user_id = ? AND status IN ('pending', 'waiting_owner')"
        ).bind(row.conversation_id, user.id).first();
        if (request.method === 'GET') {
          return json({
            title: row.title || '群聊', members: members ? members.n : 0,
            need_approval: Number(row.join_approval || 0), member: isM,
            pending: !!pending, expires_at: row.expires_at,
            // 已经是成员时回一个会话 ID，客户端直接进去；不是成员就不给
            conversation_id: isM ? row.conversation_id : undefined,
          });
        }
        if (request.method === 'POST') {
          if (isM) return json({ ok: true, joined: true, conversation_id: row.conversation_id });
          if (pending) return json({ ok: true, pending: true, conversation_id: row.conversation_id });
          if (Number(row.join_approval) === 1) {
            // 扫码进一个有审核的群：等同他自己发了一条入群申请，等群主点头
            const now = Date.now();
            await env.DB.prepare(
              `INSERT INTO group_invites (id, conversation_id, user_id, invited_by, status, created_at)
               VALUES (?, ?, ?, ?, 'waiting_owner', ?)
               ON CONFLICT(conversation_id, user_id) DO UPDATE SET
                 invited_by = excluded.invited_by, status = 'waiting_owner',
                 created_at = excluded.created_at, handled_at = NULL`
            ).bind(newId('gi'), row.conversation_id, user.id, user.id, now).run();
            const owner = await env.DB.prepare(
              "SELECT user_id FROM members WHERE conversation_id = ? AND role = 'owner' LIMIT 1"
            ).bind(row.conversation_id).first();
            if (owner) {
              await notifyHub(env, owner.user_id, {
                type: 'group_invite_pending', conversation_id: row.conversation_id, user_id: user.id,
              });
            }
            return json({ ok: true, pending: true, conversation_id: row.conversation_id });
          }
          await addMember(env, ctx, row.conversation_id, user.id, '');
          return json({ ok: true, joined: true, conversation_id: row.conversation_id });
        }
        return bad('不支持的方法', 405);
      }

      // 我收到的群邀请：被拉的人自己看、自己点加入。别人不能再替我做主把我塞进群。
      if (path === '/api/invites' && request.method === 'GET') {
        const rows = await env.DB.prepare(
          `SELECT g.id, g.conversation_id, g.invited_by, g.status, g.created_at,
                  c.title, c.join_approval,
                  COALESCE(b.nickname, bu.username, '') AS inviter
             FROM group_invites g
             JOIN conversations c ON c.id = g.conversation_id
             LEFT JOIN users bu ON bu.id = g.invited_by
             LEFT JOIN profiles b ON b.user_id = g.invited_by
            WHERE g.user_id = ? AND g.status IN ('pending', 'approved', 'waiting_owner')
            ORDER BY g.created_at DESC LIMIT 50`
        ).bind(user.id).all();
        const list = (rows.results || []).map((r) => ({
          ...r,
          join_approval: Number(r.join_approval || 0),
          title: r.title || '群聊',
        }));
        return json({ invites: list });
      }

      // 被邀请人自己的处理：接受（可能还要等群主）/ 拒绝
      const myInv = path.match(/^\/api\/invites\/([^/]+)\/(accept|reject)$/);
      if (myInv && request.method === 'POST') {
        const [, invId, act] = myInv;
        const inv = await env.DB.prepare(
          "SELECT * FROM group_invites WHERE id = ? AND user_id = ? AND status IN ('pending', 'approved', 'waiting_owner')"
        ).bind(invId, user.id).first();
        if (!inv) return bad('这条邀请已经处理过了', 409);
        const conv = await env.DB.prepare('SELECT kind, epoch, join_approval, title FROM conversations WHERE id = ?')
          .bind(inv.conversation_id).first();
        if (!conv || conv.kind !== 'group') return bad('群已经不存在了', 404);
        if (await isMember(env, inv.conversation_id, user.id)) {
          await env.DB.prepare("UPDATE group_invites SET status = 'accepted', handled_at = ? WHERE id = ?").bind(Date.now(), invId).run();
          return json({ ok: true, joined: true, epoch: conv.epoch });
        }
        const now = Date.now();
        if (act === 'reject') {
          await env.DB.prepare("UPDATE group_invites SET status = 'rejected', handled_at = ? WHERE id = ?").bind(now, invId).run();
          return json({ ok: true, status: 'rejected' });
        }
        // 群主开了「进群需我确认」：我点加入只是把申请递上去，还得等他点头
        if (Number(conv.join_approval) === 1 && inv.status !== 'approved') {
          await env.DB.prepare("UPDATE group_invites SET status = 'waiting_owner', handled_at = ? WHERE id = ?").bind(now, invId).run();
          const owner = await env.DB.prepare(
            "SELECT user_id FROM members WHERE conversation_id = ? AND role = 'owner' LIMIT 1"
          ).bind(inv.conversation_id).first();
          if (owner) {
            await notifyHub(env, owner.user_id, {
              type: 'group_invite_pending', conversation_id: inv.conversation_id, user_id: user.id,
            });
          }
          return json({ ok: true, pending: true, need_owner: true });
        }
        await addMember(env, ctx, inv.conversation_id, user.id, inv.invited_by);
        await env.DB.prepare("UPDATE group_invites SET status = 'accepted', handled_at = ? WHERE id = ?").bind(now, invId).run();
        return json({ ok: true, joined: true, epoch: conv.epoch + 1 });
      }

      // 群主审核：被邀请人已经同意（waiting_owner）→ 直接放人；
      // 还没同意（pending）→ 记成 approved 并通知他「群主同意了，你来点加入」。
      const invMatch = path.match(/^\/api\/conversations\/([^/]+)\/invites\/([^/]+)\/(accept|reject)$/);
      if (invMatch && request.method === 'POST') {
        const [, convId2, invId, act] = invMatch;
        if (!(await isMember(env, convId2, user.id))) return bad('不在这个会话里', 403);
        const mine = await env.DB.prepare('SELECT role FROM members WHERE conversation_id = ? AND user_id = ?')
          .bind(convId2, user.id).first();
        if (!mine || mine.role !== 'owner') return bad('只有群主能审核邀请', 403);
        const inv = await env.DB.prepare(
          "SELECT * FROM group_invites WHERE id = ? AND status IN ('pending', 'waiting_owner')"
        ).bind(invId).first();
        if (!inv) return bad('这条邀请已经处理过了', 409);
        const now = Date.now();
        if (act === 'reject') {
          await env.DB.prepare("UPDATE group_invites SET status = 'rejected', handled_at = ? WHERE id = ?").bind(now, invId).run();
          await notifyHub(env, inv.user_id, { type: 'group_invite_rejected', conversation_id: convId2 });
          return json({ ok: true, status: 'rejected' });
        }
        if (inv.status === 'waiting_owner') {
          await addMember(env, ctx, convId2, inv.user_id, inv.invited_by);
          await env.DB.prepare("UPDATE group_invites SET status = 'accepted', handled_at = ? WHERE id = ?").bind(now, invId).run();
          const conv = await env.DB.prepare('SELECT epoch FROM conversations WHERE id = ?').bind(convId2).first();
          return json({ ok: true, status: 'accepted', epoch: (conv ? conv.epoch : 1) + 1 });
        }
        const convT = await env.DB.prepare('SELECT title FROM conversations WHERE id = ?').bind(convId2).first();
        await env.DB.prepare("UPDATE group_invites SET status = 'approved', handled_at = ? WHERE id = ?").bind(now, invId).run();
        await notifyHub(env, inv.user_id, {
          type: 'group_invite', conversation_id: convId2,
          inviter: '群主', title: convT ? (convT.title || '') : '',
        });
        return json({ ok: true, status: 'approved' });
      }

        // 撤回自己 5 分钟内发的消息。清空密文，只留一条「已撤回」的占位给两端渲染。
        const rk = path.match(/^\/api\/conversations\/([^/]+)\/messages\/([^/]+)\/revoke$/);
        if (rk && request.method === 'POST') {
          const convId = rk[1];
          if (!(await isMember(env, convId, user.id))) return bad('不在这个会话里', 403);
          const msg = await env.DB.prepare(
            'SELECT id, seq, sender_id, kind, created_at, revoked_at FROM messages WHERE id = ? AND conversation_id = ?'
          ).bind(rk[2], convId).first();
          if (!msg) return bad('消息不存在', 404);
          if (msg.sender_id !== user.id) return bad('只能撤回自己发的消息', 403);
          if (msg.revoked_at) return json({ ok: true, already: true });
          if (msg.kind !== 'text') return bad('这种消息不能撤回', 400);
          if (Date.now() - Number(msg.created_at) > 5 * 60 * 1000) return bad('超过 5 分钟了，撤不回', 409);
          await env.DB.prepare("UPDATE messages SET body = '', iv = '', revoked_at = ? WHERE id = ?")
            .bind(Date.now(), msg.id).run();
          const stub = env.CONV.get(env.CONV.idFromName(convId));
          try {
            await stub.fetch('https://do/revoke', {
              method: 'POST',
              body: JSON.stringify({ conversation_id: convId, id: msg.id, seq: msg.seq, sender_id: msg.sender_id }),
            });
          } catch (e) {}
          // 会话列表的最后一条预览也得跟着变，不然列表里还挂着撤回前那句话
          await notifyConv(env, convId, { type: 'revoked', conversation_id: convId, id: msg.id, seq: msg.seq });
          return json({ ok: true });
        }

        // 我自己的置顶 / 免打扰：写入 members，换设备换系统都能带过去
        const pfm = path.match(/^\/api\/conversations\/([^/]+)\/prefs$/);
        if (pfm && (request.method === 'PATCH' || request.method === 'POST')) {
          const convId = pfm[1];
          if (!(await isMember(env, convId, user.id))) return bad('不在这个会话里', 403);
          const b = await request.json().catch(() => ({}));
          const sets = [];
          const args = [];
          if (typeof b.pinned === 'boolean') { sets.push('pinned = ?'); args.push(b.pinned ? 1 : 0); }
          if (typeof b.muted === 'boolean') { sets.push('muted = ?'); args.push(b.muted ? 1 : 0); }
          if (!sets.length) return bad('没有要改的设置', 400);
          args.push(convId, user.id);
          await env.DB.prepare(
            `UPDATE members SET ${sets.join(', ')} WHERE conversation_id = ? AND user_id = ?`
          ).bind(...args).run();
          const row = await env.DB.prepare(
            'SELECT pinned, muted FROM members WHERE conversation_id = ? AND user_id = ?'
          ).bind(convId, user.id).first();
          return json({ ok: true, pinned: !!(row && row.pinned), muted: !!(row && row.muted) });
        }

        const m = path.match(/^\/api\/conversations\/([^/]+)\/(messages|keys|read|members|presence|invites)$/);
      if (m) {
        const convId = m[1];
        const action = m[2];
        if (!(await isMember(env, convId, user.id))) return bad('不在这个会话里', 403);

        if (action === 'messages' && request.method === 'GET') {
          const after = Number(url.searchParams.get('after') || 0);
          const limit = Math.min(Number(url.searchParams.get('limit') || 50), 200);
          return json({ messages: await getMessages(env, convId, after, limit) });
        }
        if (action === 'messages' && request.method === 'POST') {
          const body = await request.json();
          if (!body.body) return bad('空消息');
          // 私聊的准入在「建会话」那儿校验一次是不够的：删好友只删 contacts，
          // 旧会话还留在列表里，不在这儿再拦一次就等于删好友不生效。
          const dmRow = await env.DB.prepare('SELECT kind FROM conversations WHERE id = ?').bind(convId).first();
          if (dmRow && dmRow.kind === 'dm') {
            const peerRow = await env.DB.prepare(
              'SELECT user_id FROM members WHERE conversation_id = ? AND user_id != ? LIMIT 1'
            ).bind(convId, user.id).first();
            if (peerRow) {
              const still = await env.DB.prepare(
                'SELECT 1 FROM contacts WHERE owner_id = ? AND user_id = ?'
              ).bind(user.id, peerRow.user_id).first();
              if (!still) {
                return json({ error: '你们已经不是好友了，重新加好友才能继续聊', not_friend: true }, 403);
              }
            }
          }
          // 成员变动会让 epoch+1；拿旧 epoch 的密钥继续发，等于让被移出的人还能读，必须拦住
          const cur = await env.DB.prepare('SELECT epoch FROM conversations WHERE id = ?').bind(convId).first();
          const want = Number(body.epoch || 1);
          // 不只是拦旧轮：客户端若飘到「未来轮次」，消息会以没人有密钥的 epoch 落库，永远解不开。
          // 两种情况都统一回服务端真实轮次，让客户端对齐后重发。
          if (cur && want !== cur.epoch) {
            return json({
              error: want < cur.epoch
                ? `会话密钥已轮换到第 ${cur.epoch} 轮，正在重发`
                : `第 ${want} 轮还没生效，正在按第 ${cur.epoch} 轮重发`,
              epoch: cur.epoch,
              stale: want < cur.epoch,
            }, 409);
          }
          const stub = env.CONV.get(env.CONV.idFromName(convId));
          const res = await stub.fetch('https://do/send', {
            method: 'POST',
            body: JSON.stringify({ ...body, conversation_id: convId, sender_id: user.id }),
          });
          const out = await res.json();
          // 扇出「有新消息」到每个成员的 UserHub：会话内那条 WS 只有打开着这个会话的客户端在听，
          // 列表页和同账号其它设备都得靠这条轻信号才会刷新（以前漏了这一步，列表永远是旧的）。
          if (out && out.message) {
            const rows = await env.DB.prepare('SELECT user_id FROM members WHERE conversation_id = ?')
              .bind(convId).all();
            // 不再按 device 排除：身份统一后同账号的每台设备 id 都一样，一排除就把「另一台」也排掉了。
            // 推给所有连接，客户端按 convId+seq 去重；顺带把多端同步做出来（手机发、电脑立刻看到）。
            const sig = { type: 'message', conversation_id: convId, seq: out.message.seq, sender_id: user.id };
            await Promise.all((rows.results || []).map((r) => notifyHub(env, r.user_id, sig, null)));
          }
          return json(out);
        }
        if (action === 'keys' && request.method === 'GET') {
          return json({ envelopes: await fetchEnvelopes(env, convId, user.id, Number(url.searchParams.get('epoch') || 1)) });
        }
        if (action === 'keys' && request.method === 'POST') {
          const body = await request.json();
          const res = await publishEnvelopes(env, convId, user.id, body);
          if (res.error) return bad(res.error);
          const targets = [...new Set((body.envelopes || []).map((e) => e.user_id).filter(Boolean))];
          for (const uid of targets) {
            await notifyHub(env, uid, { type: 'keyready', conversation_id: convId, epoch: Number(body.epoch || res.epoch) });
          }
          return json(res);
        }
        if (action === 'read' && request.method === 'POST') {
          const body = await request.json();
          const seq = Number(body.seq || 0);
          await env.DB.prepare('UPDATE members SET last_read_seq = MAX(last_read_seq, ?) WHERE conversation_id = ? AND user_id = ?')
            .bind(seq, convId, user.id).run();
          const stub = env.CONV.get(env.CONV.idFromName(convId));
          await stub.fetch('https://do/read', { method: 'POST', body: JSON.stringify({ user_id: user.id, seq }) });
          return json({ ok: true });
        }
        if (action === 'presence') {
          const stub = env.CONV.get(env.CONV.idFromName(convId));
          const r = await stub.fetch('https://do/state');
          return json(await r.json());
        }
      if (action === 'members' && request.method === 'POST') {
        const body = await request.json();
        const target = String(body.user_id || '');
        if (!target) return bad('缺少成员');
        if (target === user.id) return bad('你已经在群里了', 400);
        const conv = await env.DB.prepare('SELECT kind, epoch, join_approval, title FROM conversations WHERE id = ?').bind(convId).first();
        if (!conv || conv.kind !== 'group') return bad('只有群聊能加成员', 400);
        const u = await env.DB.prepare('SELECT id FROM users WHERE id = ?').bind(target).first();
        if (!u) return bad('没有这个用户', 404);
        if (await isMember(env, convId, target)) return json({ ok: true, already: true, epoch: conv.epoch });
        const mine = await env.DB.prepare('SELECT role FROM members WHERE conversation_id = ? AND user_id = ?')
          .bind(convId, user.id).first();
        const mineRole = mine ? mine.role : '';

        // 群主和管理员有直接拉人的权力，人立刻进群；普通成员不行——
        // 别人没点头就把他塞进群，等于替他做主，微信也是这个规矩。
        if (mineRole === 'owner' || mineRole === 'admin') {
          await addMember(env, ctx, convId, target, user.id);
          return json({ ok: true, epoch: conv.epoch + 1 });
        }

        // 普通成员拉人：只发一条邀请，等他自己在「新的朋友」里点加入。
        // 群主开了「进群需我确认」时，他点完加入还要再过群主这一道。
        const now = Date.now();
        await env.DB.prepare(
          `INSERT INTO group_invites (id, conversation_id, user_id, invited_by, status, created_at)
           VALUES (?, ?, ?, ?, 'pending', ?)
           ON CONFLICT(conversation_id, user_id) DO UPDATE SET
             invited_by = excluded.invited_by, status = 'pending',
             created_at = excluded.created_at, handled_at = NULL`
        ).bind(newId('gi'), convId, target, user.id, now).run();
        await notifyHub(env, target, {
          type: 'group_invite', conversation_id: convId,
          inviter: await displayName(env, user.id), title: conv.title || '',
        });
        if (conv.join_approval) {
          const owner = await env.DB.prepare(
            "SELECT user_id FROM members WHERE conversation_id = ? AND role = 'owner' LIMIT 1"
          ).bind(convId).first();
          if (owner) {
            await notifyHub(env, owner.user_id, {
              type: 'group_invite_pending', conversation_id: convId, user_id: target,
            });
          }
        }
        return json({ ok: true, pending: true });
      }

      // 待审的进群邀请：群主看全部，别人只看得到自己发出的（用来解释「为什么人还没进来」）
      if (action === 'invites' && request.method === 'GET') {
        const conv = await env.DB.prepare('SELECT join_approval FROM conversations WHERE id = ?').bind(convId).first();
        const mine = await env.DB.prepare('SELECT role FROM members WHERE conversation_id = ? AND user_id = ?')
          .bind(convId, user.id).first();
        const isOwner = mine && mine.role === 'owner';
        const rows = await env.DB.prepare(
          `SELECT g.id, g.user_id, g.invited_by, g.created_at, g.status,
                  u.username, COALESCE(p.nickname, '') AS nickname, COALESCE(p.avatar, '') AS avatar,
                  COALESCE(b.nickname, bu.username, '') AS invited_name
             FROM group_invites g JOIN users u ON u.id = g.user_id
             LEFT JOIN profiles p ON p.user_id = u.id
             LEFT JOIN users bu ON bu.id = g.invited_by
             LEFT JOIN profiles b ON b.user_id = g.invited_by
            WHERE g.conversation_id = ?
              AND g.status IN ('pending', 'waiting_owner', 'approved')
              ${isOwner ? '' : 'AND g.invited_by = ?'}
            ORDER BY g.created_at ASC`
        ).bind(...(isOwner ? [convId] : [convId, user.id])).all();
        return json({ invites: rows.results || [], join_approval: conv ? conv.join_approval : 0 });
      }

      if (action === 'members' && request.method === 'GET') {
          // 带上展示资料：群里该显示昵称和头像，只给 username 的话同一群的人看起来都像账号
          const rows = await env.DB.prepare(
            `SELECT u.id, u.username, COALESCE(p.nickname, '') AS nickname, COALESCE(p.avatar, '') AS avatar,
                    m.role, m.joined_at, m.last_read_seq, COALESCE(m.alias, '') AS alias,
                    COALESCE(m.invited_by, '') AS invited_by,
                    COALESCE(ip.nickname, iu.username, '') AS invited_name
               FROM members m JOIN users u ON u.id = m.user_id
               LEFT JOIN profiles p ON p.user_id = u.id
               LEFT JOIN users iu ON iu.id = m.invited_by
               LEFT JOIN profiles ip ON ip.user_id = m.invited_by
              WHERE m.conversation_id = ?
              ORDER BY CASE m.role WHEN 'owner' THEN 0 WHEN 'admin' THEN 1 ELSE 2 END, m.joined_at ASC`
          ).bind(convId).all();
          return json({ members: rows.results || [] });
        }
      }

      if (path === '/ws/user') {
        if (request.headers.get('Upgrade') !== 'websocket') return bad('需要 websocket', 426);
        const device = url.searchParams.get('device') || '';
        const stub = env.HUB.get(env.HUB.idFromName(user.id));
        return stub.fetch('https://hub/ws?device=' + encodeURIComponent(device), {
          headers: { Upgrade: 'websocket' },
        });
      }

      const wsMatch = path.match(/^\/ws\/([^/]+)$/);
      if (wsMatch) {
        const convId = wsMatch[1];
        if (!(await isMember(env, convId, user.id))) return bad('不在这个会话里', 403);
        if (request.headers.get('Upgrade') !== 'websocket') return bad('需要 websocket', 426);
        const stub = env.CONV.get(env.CONV.idFromName(convId));
        return stub.fetch('https://do/ws', {
          headers: { Upgrade: 'websocket', 'x-im-user': user.id },
        });
      }

      return bad('未知接口', 404);
    }

    return env.ASSETS.fetch(request);
  },
};
