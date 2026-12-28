package org.yaonet.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.spec.SecretKeySpec;

/** IM 后端客户端：Bearer 走 ONE 的 token，加解密与网页端同协议。 */
public final class ImApi {

    public static final String IM_BASE = System.getProperty("yaonet.im", "https://chat.yaonet.de5.net");

    public final String token;
    public final Crypto.Identity dev;
    private final Map<String, String> handoffTried = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, SecretKeySpec> convKeys = new LinkedHashMap<>();
    private final File keyFile;

    public ImApi(String token, Crypto.Identity dev) {
        this.token = token;
        this.dev = dev;
        this.keyFile = Cfg.file("keys.json");
        loadKeys();
    }

    private void loadKeys() {
        try {
            if (!keyFile.isFile()) return;
            byte[] b = new byte[(int) keyFile.length()];
            try (FileInputStream in = new FileInputStream(keyFile)) {
                in.read(b);
            }
            Map<String, Object> m = Json.obj(new String(b, StandardCharsets.UTF_8));
            for (Map.Entry<String, Object> e : m.entrySet()) {
                convKeys.put(e.getKey(), new SecretKeySpec(Crypto.unb64(Json.str(e.getValue(), "")), "AES"));
            }
        } catch (Exception ignored) {
        }
    }

    private void saveKeys() {
        try {
            Map<String, Object> m = new LinkedHashMap<>();
            for (Map.Entry<String, SecretKeySpec> e : convKeys.entrySet()) {
                m.put(e.getKey(), Crypto.b64(e.getValue().getEncoded()));
            }
            try (FileOutputStream o = new FileOutputStream(keyFile)) {
                o.write(Json.write(m).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }

    private String key(String convId, long epoch) {
        return convId + ":" + epoch;
    }

    public SecretKeySpec convKey(String convId, long epoch) {
        return convKeys.get(key(convId, epoch));
    }

    // ---------- 基础请求 ----------

    private Http.Resp get(String path) throws Exception {
        return Http.get(IM_BASE + path, token);
    }

    private Http.Resp post(String path, String json) throws Exception {
        return Http.postJson(IM_BASE + path, json, token);
    }

    private Http.Resp delete(String path) throws Exception {
        return Http.delete(IM_BASE + path, token);
    }

    // ---------- 通话 ----------

    /** ICE 服务器：默认只下发 STUN，relay=true 时才去后端要 TURN 凭据（打洞失败后的兜底）。 */
    public Map<String, Object> ice(boolean relay) throws Exception {
        Http.Resp r = get("/api/ice" + (relay ? "?relay=1" : ""));
        if (!r.ok()) throw new IllegalStateException("取 ICE 失败：" + r);
        return r.json();
    }

    /** 通话信令：type ∈ invite/accept/reject/cancel/end/desc/ice，服务端只转发不落库。 */
    public void callSignal(String to, String call, String type, Map<String, Object> extra) throws Exception {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("to", to);
        b.put("call", call);
        b.put("type", type);
        if (extra != null) b.putAll(extra);
        Http.Resp r = post("/api/call/signal", Json.write(b));
        if (!r.ok()) throw new IllegalStateException("信令失败：" + r);
    }

    // ---------- 账号 ----------

    public Map<String, Object> me() throws Exception {
        Http.Resp r = get("/api/me");
        if (!r.ok()) throw new IllegalStateException("读取账号失败：" + r);
        return r.json();
    }

    /** 改展示资料：昵称 / 签名 / 头像（头像为 data:image/...;base64,xxx，服务端限 400 000 字符）。 */
    public Map<String, Object> updateProfile(String nickname, String bio, String avatar) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("nickname", nickname == null ? "" : nickname);
        body.put("bio", bio == null ? "" : bio);
        body.put("avatar", avatar == null ? "" : avatar);
        Http.Resp r = Http.patchJson(IM_BASE + "/api/profile", Json.write(body), token);
        if (!r.ok()) throw new IllegalStateException("保存资料失败：" + r);
        return r.json();
    }

    // ---------------- 设备配对迁移 ----------------

    /** 新设备发起：把自己的公钥挂到服务器，等同账号的老设备来点同意。 */
    public String pairStart(String pubJwk, String name) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("device_id", dev.id);
        body.put("pub", pubJwk);
        body.put("name", name == null ? dev.name : name);
        Http.Resp r = post("/api/pair", Json.write(body));
        if (!r.ok()) throw new IllegalStateException("发起配对失败：" + r);
        return Json.str(r.json().get("id"), "");
    }

    /** 新设备轮询：老设备还没点就是 pending，点完带回密文包。 */
    public Map<String, Object> pairStatus(String id) throws Exception {
        Http.Resp r = get("/api/pair/" + java.net.URLEncoder.encode(id, "UTF-8")
                + "?device=" + java.net.URLEncoder.encode(dev.id, "UTF-8"));
        if (!r.ok()) throw new IllegalStateException("查询配对失败：" + r);
        return r.json();
    }

    /** 老设备同意：把打包好的密文交给服务器。 */
    public void pairProvide(String id, String blob, String iv, String fromPub) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("device_id", dev.id);
        body.put("blob", blob);
        body.put("iv", iv);
        body.put("from_pub", fromPub);
        Http.Resp r = post("/api/pair/" + java.net.URLEncoder.encode(id, "UTF-8") + "/provide", Json.write(body));
        if (!r.ok()) throw new IllegalStateException("交付失败：" + r);
    }

    /** 退出某台设备：服务端一并删掉它的信封，它再也解不开新消息。 */
    public void kickDevice(String id) throws Exception {
        Http.Resp r = Http.delete(IM_BASE + "/api/devices/" + id, token);
        if (!r.ok()) throw new IllegalStateException("退出设备失败：" + r);
    }

    /** 本机全部会话密钥（"convId:epoch" → base64 原始 AES key），备份用。 */
    public Map<String, String> snapshotKeys() {
        Map<String, String> m = new LinkedHashMap<>();
        for (Map.Entry<String, SecretKeySpec> e : convKeys.entrySet()) {
            m.put(e.getKey(), Crypto.b64(e.getValue().getEncoded()));
        }
        return m;
    }

    /** 用备份里的密钥整体替换本机的密钥表，并落盘。 */
    public void replaceKeys(Map<String, String> keys) {
        convKeys.clear();
        for (Map.Entry<String, String> e : keys.entrySet()) {
            byte[] raw;
            try {
                raw = Crypto.unb64(e.getValue());
            } catch (Exception ex) {
                continue;
            }
            if (raw == null || raw.length != 32) continue;
            convKeys.put(e.getKey(), new SecretKeySpec(raw, "AES"));
        }
        saveKeys();
    }

    /** 本机已经拿到多少组会话密钥（对应网页「备份覆盖密钥」那一行）。 */
    public int convKeyCount() {
        return convKeys.size();
    }

    public void registerDevice() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", dev.id);
        body.put("name", dev.name);
        body.put("pub", dev.pubJwkJson);
        Http.Resp r = post("/api/devices", Json.write(body));
        if (!r.ok()) throw new IllegalStateException("注册设备失败：" + r);
    }

    // ---------- 会话 ----------

    public List<Object> conversations() throws Exception {
        Http.Resp r = get("/api/conversations");
        if (!r.ok()) throw new IllegalStateException("读取会话失败：" + r);
        return Json.arr(r.json().get("conversations"));
    }

    public List<Object> messages(String convId, long after) throws Exception {
        Http.Resp r = get("/api/conversations/" + convId + "/messages?after=" + after + "&limit=100");
        if (!r.ok()) throw new IllegalStateException("读取消息失败：" + r);
        return Json.arr(r.json().get("messages"));
    }

    public void markRead(String convId, long seq) {
        try {
            post("/api/conversations/" + convId + "/read", "{\"seq\":" + seq + "}");
        } catch (Exception ignored) {
        }
    }

    public List<Object> members(String convId) throws Exception {
        Http.Resp r = get("/api/conversations/" + convId + "/members");
        return r.ok() ? Json.arr(r.json().get("members")) : java.util.Collections.emptyList();
    }

    // ---------- 会话密钥 ----------

    private List<Object> envelopes(String convId, long epoch) throws Exception {
        // 服务端语义是 epoch >= ?，而且只返回「我这个账号」的信封（含我名下所有设备）。
        // 传 1 就等于「一次拿回全部历史轮次里属于我的信封」——网页端 fetchAllEpochKeys 也是这么干的。
        Http.Resp r = get("/api/conversations/" + convId + "/keys?epoch=" + epoch);
        return r.ok() ? Json.arr(r.json().get("envelopes")) : java.util.Collections.emptyList();
    }

    /**
     * 把这条会话里「所有历史轮次、属于我这台设备的信封」一次性解开并缓存。
     * 纯读取：不接力、不新建轮次。换设备/重装后历史消息能因此解开，
     * 前提是当初建轮次时这台设备已经在成员设备列表里（否则没人给它包信封）。
     */
    public void hydrateConvKeys(String convId) throws Exception {
        for (Object o : envelopes(convId, 1)) {
            Map<String, Object> e = asMap(o);
            if (!dev.id.equals(Json.str(e.get("device_id"), ""))) continue;
            long ep = Json.num(e.get("epoch"), 1);
            if (convKey(convId, ep) != null) continue;
            try {
                SecretKeySpec wrap = Crypto.wrapKey(dev.priv,
                        Crypto.pubFromJwk(Json.obj(Json.str(e.get("from_pub"), "{}"))), convId);
                byte[] raw = Crypto.aesGcmDecrypt(wrap, Crypto.unb64(Json.str(e.get("iv"), "")),
                        Crypto.unb64(Json.str(e.get("payload"), "")));
                convKeys.put(key(convId, ep), new SecretKeySpec(raw, "AES"));
            } catch (Exception ignored) {
            }
        }
        saveKeys();
    }

    /**
     * 网页端 serveOneHandoff 的等价物：别的设备来要某一轮密钥，我手上有就替它重新包一份。
     * 这是「新设备补历史」的唯一通道——没有在线旧设备应答，新设备就永远解不开旧消息。
     */
    public boolean serveHandoff(Map<String, Object> r) {
        if (r == null) return false;
        try {
            String convId = Json.str(r.get("conversation_id"), "");
            String deviceId = Json.str(r.get("device_id"), "");
            if (convId.isEmpty() || deviceId.isEmpty() || deviceId.equals(dev.id)) return false;
            long ep = Json.num(r.get("epoch"), 1);
            SecretKeySpec k = convKey(convId, ep);
            if (k == null) return false; // 我也没这把，留给真正持有的设备
            SecretKeySpec wrap = Crypto.wrapKey(dev.priv,
                    Crypto.pubFromJwk(Json.obj(Json.str(r.get("pub"), "{}"))), convId);
            byte[] iv = Crypto.random(12);
            byte[] payload = Crypto.aesGcmEncrypt(wrap, iv, k.getEncoded());
            Map<String, Object> env = new LinkedHashMap<>();
            env.put("device_id", deviceId);
            env.put("user_id", Json.str(r.get("user_id"), ""));
            env.put("payload", Crypto.b64(payload));
            env.put("iv", Crypto.b64(iv));
            env.put("from_pub", dev.pubJwkJson);
            List<Object> outs = new java.util.ArrayList<>();
            outs.add(env);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("epoch", ep);
            body.put("envelopes", outs);
            Http.Resp wr = post("/api/conversations/" + convId + "/keys", Json.write(body));
            return wr.ok();
        } catch (Exception e) {
            return false;
        }
    }

    /** 还没被应答的接力请求（重连后主动补答，和网页端 WS_USER.onopen 一样）。 */
    public List<Object> pendingKeyRequests() throws Exception {
        Http.Resp r = get("/api/keys/requests?device=" + java.net.URLEncoder.encode(dev.id, "UTF-8"));
        return r.ok() ? Json.arr(r.json().get("requests")) : java.util.Collections.<Object>emptyList();
    }

    /** 只读取密钥：绝不新建轮次、也不长时间等接力。列表预览这种场景用这个。 */
    public SecretKeySpec ensureConvKeyRo(String convId, long epoch) throws Exception {
        if (epoch <= 0) epoch = 1;
        SecretKeySpec have = convKey(convId, epoch);
        if (have != null) return have;
        hydrateConvKeys(convId);
        have = convKey(convId, epoch);
        if (have != null) return have;
        // 还缺：最多问一次接力，等 1.2 秒，失败就返回 null 让界面降级
        String last = handoffTried.get(convId + ":" + epoch);
        long now = System.currentTimeMillis();
        if (last != null && now - Long.parseLong(last) < 60000) return null;
        handoffTried.put(convId + ":" + epoch, String.valueOf(now));
        try {
            post("/api/conversations/" + convId + "/keys/request",
                    "{\"device_id\":\"" + dev.id + "\",\"epoch\":" + epoch + "}");
        } catch (Exception ignored) {
        }
        long deadline = now + 1200;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(400);
            for (Object o : envelopes(convId, epoch)) {
                Map<String, Object> e = asMap(o);
                if (!dev.id.equals(Json.str(e.get("device_id"), ""))) continue;
                if (Json.num(e.get("epoch"), 1) != epoch) continue;
                try {
                    SecretKeySpec wrap = Crypto.wrapKey(dev.priv,
                            Crypto.pubFromJwk(Json.obj(Json.str(e.get("from_pub"), "{}"))), convId);
                    byte[] raw = Crypto.aesGcmDecrypt(wrap, Crypto.unb64(Json.str(e.get("iv"), "")),
                            Crypto.unb64(Json.str(e.get("payload"), "")));
                    SecretKeySpec k = new SecretKeySpec(raw, "AES");
                    convKeys.put(key(convId, epoch), k);
                    saveKeys();
                    return k;
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    /**
     * 拿到某会话某轮的密钥：先看本地，再解自己的信封；没有信封时向自家其它设备要，要不到就换一轮新建。
     * 与网页端 ensureConvKey 一致的顺序，避免把别人的信封覆盖掉。
     */
    public static final class ConvKey {
        public final SecretKeySpec key;
        public final long epoch;

        ConvKey(SecretKeySpec key, long epoch) {
            this.key = key;
            this.epoch = epoch;
        }
    }

    /** 只解自己已有的信封，不建新轮、不打招呼——历史消息用这个，避免乱建 epoch。 */
    public SecretKeySpec envelopeOnly(String convId, long epoch) {
        SecretKeySpec have = convKey(convId, epoch);
        if (have != null) return have;
        try {
            for (Object o : envelopes(convId, epoch)) {
                Map<String, Object> e = asMap(o);
                if (!dev.id.equals(Json.str(e.get("device_id"), ""))) continue;
                SecretKeySpec wrap = Crypto.wrapKey(dev.priv,
                        Crypto.pubFromJwk(Json.obj(Json.str(e.get("from_pub"), "{}"))), convId);
                byte[] raw = Crypto.aesGcmDecrypt(wrap, Crypto.unb64(Json.str(e.get("iv"), "")),
                        Crypto.unb64(Json.str(e.get("payload"), "")));
                SecretKeySpec k = new SecretKeySpec(raw, "AES");
                convKeys.put(key(convId, epoch), k);
                saveKeys();
                return k;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 服务端当前轮次（轮换后必须按它发消息）。 */
    public long serverEpoch(String convId) throws Exception {
        for (Object o : conversations()) {
            Map<String, Object> c = asMap(o);
            if (convId.equals(Json.str(c.get("id"), ""))) return Json.num(c.get("epoch"), 1);
        }
        return 1;
    }

    public SecretKeySpec ensureConvKey(String convId, long epoch, List<?> memberIds) throws Exception {
        ConvKey ck = ensureConvKeyEx(convId, epoch, memberIds);
        // 拿不到（比如所有成员都还没注册设备）时返回 null，让调用方降级成占位文案，不要抛 NPE
        return ck == null ? null : ck.key;
    }

    public ConvKey ensureConvKeyEx(String convId, long epoch, List<?> memberIds) throws Exception {
        if (epoch <= 0) epoch = 1;
        SecretKeySpec have = convKey(convId, epoch);
        if (have != null) return new ConvKey(have, epoch);

        List<Object> envs = envelopes(convId, epoch);
        for (Object o : envs) {
            Map<String, Object> e = asMap(o);
            if (!dev.id.equals(Json.str(e.get("device_id"), ""))) continue;
            try {
                SecretKeySpec wrap = Crypto.wrapKey(dev.priv,
                        Crypto.pubFromJwk(Json.obj(Json.str(e.get("from_pub"), "{}"))), convId);
                byte[] raw = Crypto.aesGcmDecrypt(wrap, Crypto.unb64(Json.str(e.get("iv"), "")),
                        Crypto.unb64(Json.str(e.get("payload"), "")));
                SecretKeySpec k = new SecretKeySpec(raw, "AES");
                convKeys.put(key(convId, epoch), k);
                saveKeys();
                return new ConvKey(k, epoch);
            } catch (Exception ignored) {
            }
        }

        // 有别人的信封、没有我的 → 请其它设备接力，最多等 3 秒
        boolean others = false;
        for (Object o : envs) {
            Map<String, Object> e = asMap(o);
            if (!dev.id.equals(Json.str(e.get("device_id"), ""))) others = true;
        }
        if (others) {
            try {
                post("/api/conversations/" + convId + "/keys/request",
                        "{\"device_id\":\"" + dev.id + "\",\"epoch\":" + epoch + "}");
            } catch (Exception ignored) {
            }
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(700);
                for (Object o : envelopes(convId, epoch)) {
                    Map<String, Object> e = asMap(o);
                    if (!dev.id.equals(Json.str(e.get("device_id"), ""))) continue;
                    try {
                        SecretKeySpec wrap = Crypto.wrapKey(dev.priv,
                                Crypto.pubFromJwk(Json.obj(Json.str(e.get("from_pub"), "{}"))), convId);
                        byte[] raw = Crypto.aesGcmDecrypt(wrap, Crypto.unb64(Json.str(e.get("iv"), "")),
                                Crypto.unb64(Json.str(e.get("payload"), "")));
                        SecretKeySpec k = new SecretKeySpec(raw, "AES");
                        convKeys.put(key(convId, epoch), k);
                        saveKeys();
                        return new ConvKey(k, epoch);
                    } catch (Exception ignored) {
                    }
                }
            }
            // 等不到：轮次只能由服务端（成员变动）推进，不许自己 epoch+1。
            // 以前这里自己跳一轮，服务端也跟着把全局轮次抬高，于是每换一台设备就抬一轮，
            // 其他人的本地轮次永远落后、被 409 追着跑。现在只跟随服务端：它换轮了我跟过去，
            // 没换轮说明这一轮的密钥在别人的设备上，这里只能失败。
            long srv = serverEpoch(convId);
            if (srv > epoch) return ensureConvKeyEx(convId, srv, memberIds);
            return new ConvKey(null, epoch);
        }

        // 新建会话密钥，给每个成员设备各包一份信封
        byte[] raw = Crypto.random(32);
        StringBuilder ids = new StringBuilder();
        for (Object m : memberIds) {
            String id = Json.str(asMap(m).get("id"), "");
            if (!id.isEmpty()) {
                if (ids.length() > 0) ids.append(',');
                ids.append(java.net.URLEncoder.encode(id, "UTF-8"));
            }
        }
        Http.Resp rd = get("/api/keys?ids=" + ids);
        if (!rd.ok()) throw new IllegalStateException("读取成员设备公钥失败：" + rd);
        List<Object> devices = Json.arr(rd.json().get("devices"));
        if (devices.isEmpty()) return new ConvKey(null, epoch);

        java.util.List<Object> outs = new java.util.ArrayList<>();
        for (Object o : devices) {
            Map<String, Object> d = asMap(o);
            try {
                SecretKeySpec wrap = Crypto.wrapKey(dev.priv,
                        Crypto.pubFromJwk(Json.obj(Json.str(d.get("pub"), "{}"))), convId);
                byte[] iv = Crypto.random(12);
                byte[] payload = Crypto.aesGcmEncrypt(wrap, iv, raw);
                Map<String, Object> env = new LinkedHashMap<>();
                env.put("device_id", d.get("id"));
                env.put("user_id", d.get("user_id"));
                env.put("payload", Crypto.b64(payload));
                env.put("iv", Crypto.b64(iv));
                env.put("from_pub", dev.pubJwkJson);
                outs.add(env);
            } catch (Exception ignored) {
            }
        }
        if (outs.isEmpty()) return new ConvKey(null, epoch);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("epoch", epoch);
        body.put("envelopes", outs);
        Http.Resp wr = post("/api/conversations/" + convId + "/keys", Json.write(body));
        if (!wr.ok()) {
            // 服务端说轮次不对（都被它纠正成自己的真实轮次）：按它给的轮次重来一次
            long srvEp = Json.num(wr.json().get("epoch"), 0);
            if (srvEp > 0 && srvEp != epoch) return ensureConvKeyEx(convId, srvEp, memberIds);
            // 别人抢先建了这一轮：回头找自己的信封
            for (Object o : envelopes(convId, epoch)) {
                Map<String, Object> e = asMap(o);
                if (!dev.id.equals(Json.str(e.get("device_id"), ""))) continue;
                SecretKeySpec wrap = Crypto.wrapKey(dev.priv,
                        Crypto.pubFromJwk(Json.obj(Json.str(e.get("from_pub"), "{}"))), convId);
                byte[] k = Crypto.aesGcmDecrypt(wrap, Crypto.unb64(Json.str(e.get("iv"), "")),
                        Crypto.unb64(Json.str(e.get("payload"), "")));
                SecretKeySpec ks = new SecretKeySpec(k, "AES");
                convKeys.put(key(convId, epoch), ks);
                saveKeys();
                return new ConvKey(ks, epoch);
            }
            return null;
        }
        SecretKeySpec ks = new SecretKeySpec(raw, "AES");
        convKeys.put(key(convId, epoch), ks);
        saveKeys();
        return new ConvKey(ks, epoch);
    }

    // ---------- 明文 ----------

    public String decryptText(String convId, long epoch, String body, String iv) {
        SecretKeySpec k = convKey(convId, epoch);
        if (k == null || body == null || iv == null) return null;
        try {
            byte[] pt = Crypto.aesGcmDecrypt(k, Crypto.unb64(iv), Crypto.unb64(body));
            return Json.str(Json.obj(new String(pt, StandardCharsets.UTF_8)).get("t"), null);
        } catch (Exception e) {
            return null;
        }
    }

    /** 按用户名/昵称搜人（网页端「联系人」tab 用的就是这一个接口）。 */
    public List<Object> searchUsers(String q) throws Exception {
        return searchUsers(q, false);
    }

    /** all=true 时连「还没和自己聊过的人」也一起返回 —— 网页「联系人」tab 空查询就是 this。 */
    public List<Object> searchUsers(String q, boolean all) throws Exception {
        String path = "/api/users?all=" + (all ? "1" : "0") + "&q="
                + java.net.URLEncoder.encode(q == null ? "" : q, "UTF-8");
        Http.Resp r = get(path);
        return r.ok() ? Json.arr(r.json().get("users")) : java.util.Collections.<Object>emptyList();
    }

    // ---------------- 好友 ----------------

    /** 通讯录：我已添加的人（各自视角的备注与标签）。 */
    public List<Object> friends(String q) throws Exception {
        String path = "/api/friends";
        if (q != null && !q.isEmpty()) path += "?q=" + java.net.URLEncoder.encode(q, "UTF-8");
        Http.Resp r = get(path);
        return r.ok() ? Json.arr(r.json().get("friends")) : java.util.Collections.<Object>emptyList();
    }

    /** box="in" 收到的申请，box="out" 我发出的。 */
    public List<Object> friendRequests(String box) throws Exception {
        Http.Resp r = get("/api/friends/requests?box=" + ("out".equals(box) ? "out" : "in"));
        return r.ok() ? Json.arr(r.json().get("requests")) : java.util.Collections.<Object>emptyList();
    }

    /** 发好友申请。返回 null 表示成功，否则是给用户看的错误文案。 */
    public String sendFriendRequest(String toId, String greeting, String remark, List<String> tags) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("to_id", toId);
        body.put("greeting", greeting == null ? "" : greeting);
        body.put("remark", remark == null ? "" : remark);
        body.put("tags", tags == null ? new ArrayList<String>() : tags);
        Http.Resp r = post("/api/friends/requests", Json.write(body));
        if (r.ok()) return null;
        if (r.code == 409) return "已经是好友了";
        String msg = "";
        try { msg = Json.str(r.json().get("error"), ""); } catch (Exception ignored) { }
        return msg.isEmpty() ? "发送失败（" + r.code + "）" : msg;
    }

    /** 处理收到的申请。act = accept / reject。返回 null 表示成功。 */
    public String handleFriendRequest(String reqId, String act, String remark, List<String> tags) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("remark", remark == null ? "" : remark);
        body.put("tags", tags == null ? new ArrayList<String>() : tags);
        Http.Resp r = post("/api/friends/requests/" + reqId + "/" + act, Json.write(body));
        if (r.ok()) return null;
        String msg = "";
        try { msg = Json.str(r.json().get("error"), ""); } catch (Exception ignored) { }
        return msg.isEmpty() ? "操作失败（" + r.code + "）" : msg;
    }

    /** 群邀请码：create=false 读现有的，true 生成新的（旧的当场失效）。 */
    public Map<String, Object> joinToken(String convId, boolean create) throws Exception {
        String path = "/api/conversations/" + convId + "/join-token";
        Http.Resp r = create ? post(path, "{}") : get(path);
        if (!r.ok()) {
            String msg = "";
            try { msg = Json.str(r.json().get("error"), ""); } catch (Exception ignored) { }
            throw new Exception(msg.isEmpty() ? "取不到邀请码（" + r.code + "）" : msg);
        }
        return r.json();
    }

    /** 用令牌进群：没审核直接进，开了审核变成待群主批准的申请。 */
    public Map<String, Object> joinGroup(String token) throws Exception {
        Http.Resp r = post("/api/join/" + token, "{}");
        if (!r.ok()) {
            String msg = "";
            try { msg = Json.str(r.json().get("error"), ""); } catch (Exception ignored) { }
            throw new Exception(msg.isEmpty() ? "加入失败（" + r.code + "）" : msg);
        }
        return r.json();
    }

    /** 扫码/链接里的令牌：先看是什么群、要不要审核。 */
    public Map<String, Object> joinInfo(String token) throws Exception {
        Http.Resp r = get("/api/join/" + token);
        if (!r.ok()) {
            String msg = "";
            try { msg = Json.str(r.json().get("error"), ""); } catch (Exception ignored) { }
            throw new Exception(msg.isEmpty() ? "这个邀请已经失效了" : msg);
        }
        return r.json();
    }

    /** 我收到的群邀请：被拉进群得本人点头，别人不能替我做主。 */
    public List<Object> groupInvites() throws Exception {
        Http.Resp r = get("/api/invites");
        return r.ok() ? Json.arr(r.json().get("invites")) : java.util.Collections.<Object>emptyList();
    }

    /** 接受 / 忽略一条群邀请。返回 null 表示成功，否则是给用户看的错误文案。 */
    public String handleGroupInvite(String inviteId, String act) throws Exception {
        Http.Resp r = post("/api/invites/" + inviteId + "/" + act, "{}");
        if (r.ok()) return null;
        String msg = "";
        try { msg = Json.str(r.json().get("error"), ""); } catch (Exception ignored) { }
        return msg.isEmpty() ? "操作失败（" + r.code + "）" : msg;
    }

    /** 改自己视角的备注与标签。 */
    public void updateFriend(String uid, String remark, List<String> tags) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("remark", remark == null ? "" : remark);
        body.put("tags", tags == null ? new ArrayList<String>() : tags);
        post("/api/friends/" + uid, Json.write(body));
    }

    /** 删好友：双向都删，对方那边的备注也一起没了。 */
    public void removeFriend(String uid) throws Exception {
        delete("/api/friends/" + uid);
    }

    /** 和某个人开单聊：服务端已有就复用，返回会话 id。 */
    public String openDm(String peerUserId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kind", "dm");
        body.put("peer", peerUserId);
        Http.Resp r = post("/api/conversations", Json.write(body));
        if (!r.ok()) throw new IllegalStateException("建会话失败：" + r);
        return Json.str(r.json().get("id"), "");
    }

    public Map<String, Object> sendText(String convId, long epoch, String text) throws Exception {
        // 服务端可能已经轮换过密钥，先按它现在的轮次来
        long ep = serverEpoch(convId);
        ConvKey ck = ensureConvKeyEx(convId, ep, members(convId));
        for (int attempt = 0; attempt < 2; attempt++) {
            if (ck.key == null) throw new IllegalStateException("没有这个会话的密钥");
            byte[] iv = Crypto.random(12);
            Map<String, Object> plain = new LinkedHashMap<>();
            plain.put("t", text);
            byte[] body = Crypto.aesGcmEncrypt(ck.key, iv, Json.write(plain).getBytes(StandardCharsets.UTF_8));

            Map<String, Object> req = new LinkedHashMap<>();
            req.put("kind", "text");
            req.put("body", Crypto.b64(body));
            req.put("iv", Crypto.b64(iv));
            req.put("epoch", ck.epoch);
            req.put("device_id", dev.id);
            Http.Resp r = post("/api/conversations/" + convId + "/messages", Json.write(req));
            if (r.ok()) return r.json();
            long fresh = Json.num(r.json().get("epoch"), 0);
            if (attempt == 0 && fresh > 0) {
                ck = ensureConvKeyEx(convId, fresh, members(convId));
                continue;
            }
            throw new IllegalStateException("发送失败：" + r);
        }
        throw new IllegalStateException("发送失败：轮次反复变化");
    }

    /** 会话级安全码素材：所有成员的所有设备公钥（网页 computeSecurityCode 用同一份数据）。 */
    public List<Object> security(String convId) throws Exception {
        Http.Resp r = get("/api/conversations/" + convId + "/security");
        return r.ok() ? Json.arr(r.json().get("devices")) : java.util.Collections.<Object>emptyList();
    }

    /** 当前会话里谁在线（网页 openConv 里那次 /presence）。 */
    public List<Object> presence(String convId) throws Exception {
        Http.Resp r = get("/api/conversations/" + convId + "/presence");
        return r.ok() ? Json.arr(r.json().get("online")) : java.util.Collections.<Object>emptyList();
    }

    /** 配对：把加密后的密钥包传上去，新设备凭 id + 链接里的密钥领一次。 */
    public void createTransfer(String id, String blob, String iv) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("blob", blob);
        body.put("iv", iv);
        Http.Resp r = post("/api/transfers", Json.write(body));
        if (!r.ok()) throw new IllegalStateException("生成配对码失败：" + r);
    }

    /** 建群聊：标题 + 成员 id 列表。 */
    public String openGroup(String title, List<String> members) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kind", "group");
        body.put("title", title == null || title.isEmpty() ? "新群聊" : title);
        body.put("members", members);
        Http.Resp r = post("/api/conversations", Json.write(body));
        if (!r.ok()) throw new IllegalStateException("建群失败：" + r);
        return Json.str(r.json().get("id"), "");
    }

    /**
     * 群加人：服务端会换到新一轮密钥，新成员此后才解得开。
     * 返回 true 表示「进了待审队列」，还没真正入群（群主开了邀请确认）。
     */
    public boolean addMember(String convId, String userId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("user_id", userId);
        Http.Resp r = post("/api/conversations/" + convId + "/members", Json.write(body));
        if (!r.ok()) throw new IllegalStateException("加人失败：" + r);
        return Boolean.TRUE.equals(r.json().get("pending"));
    }

    /** 群移出成员：同样会换一轮密钥，被移出的人以后的消息解不开。 */
    public void removeMember(String convId, String userId) throws Exception {
        Http.Resp r = Http.delete(IM_BASE + "/api/conversations/" + convId + "/members/" + userId, token);
        if (!r.ok()) throw new IllegalStateException("移出失败：" + r);
    }

    /** 退群。群主自己退会让位给最早加入的人；只剩自己时群直接没了。 */
    public void leaveGroup(String convId) throws Exception {
        Http.Resp r = Http.delete(IM_BASE + "/api/conversations/" + convId + "/members/" + dev.id, token);
        if (!r.ok()) throw new IllegalStateException("退群失败：" + r);
    }

    /** 解散群（仅群主）。所有成员都会收到 conv_gone，列表里这条就消失了。 */
    public void disbandGroup(String convId) throws Exception {
        Http.Resp r = Http.delete(IM_BASE + "/api/conversations/" + convId, token);
        if (!r.ok()) throw new IllegalStateException("解散失败：" + r);
    }

    /** 改群名 / 开关「拉人需群主确认」。两个参数都可以只传一个。 */
    public void patchGroup(String convId, String title, Boolean joinApproval) throws Exception {
        patchGroup(convId, title, joinApproval, null);
    }

    public void patchGroup(String convId, String title, Boolean joinApproval, String notice) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        if (title != null) body.put("title", title);
        if (joinApproval != null) body.put("join_approval", joinApproval ? 1 : 0);
        if (notice != null) body.put("notice", notice);
        Http.Resp r = Http.patchJson(IM_BASE + "/api/conversations/" + convId, Json.write(body), token);
        if (!r.ok()) throw new IllegalStateException("保存失败：" + r);
    }

    /** 撤回自己 5 分钟内发的消息。服务端会把密文清空，只留占位。 */
    public void revokeMessage(String convId, String msgId) throws Exception {
        Http.Resp r = Http.postJson(IM_BASE + "/api/conversations/" + convId
                + "/messages/" + msgId + "/revoke", "{}", token);
        if (!r.ok()) {
            String err = "";
            try { err = Json.str(r.json().get("error"), ""); } catch (Exception ignored) {}
            if (err.isEmpty()) err = r.code == 409 ? "超过 5 分钟了，撤不回" : "撤回失败";
            throw new IllegalStateException(err);
        }
    }

    /** 我对这条会话的置顶 / 免打扰。存服务端 members 上，换设备也带得走。 */
    public Map<String, Object> setPrefs(String convId, Boolean pinned, Boolean muted) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        if (pinned != null) body.put("pinned", pinned);
        if (muted != null) body.put("muted", muted);
        Http.Resp r = Http.patchJson(IM_BASE + "/api/conversations/" + convId + "/prefs", Json.write(body), token);
        if (!r.ok()) throw new IllegalStateException("保存失败：" + r);
        return r.json();
    }

    /** 我在群里的昵称：只改自己那一条，不需要群主权限。 */
    public void setMyAlias(String convId, String alias) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("alias", alias == null ? "" : alias);
        Http.Resp r = Http.patchJson(IM_BASE + "/api/conversations/" + convId + "/me", Json.write(body), token);
        if (!r.ok()) throw new IllegalStateException("保存失败：" + r);
    }

    /** 设 / 取消管理员（仅群主）。role 只接受 "admin" 或 "member"。 */
    public void setMemberRole(String convId, String userId, String role) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("role", role);
        Http.Resp r = Http.patchJson(IM_BASE + "/api/conversations/" + convId + "/members/" + userId + "/role",
                Json.write(body), token);
        if (!r.ok()) throw new IllegalStateException("设置失败：" + r);
    }

    /** 待审的进群邀请 + 本群是否开着邀请确认。群主拿到全部，其他人只拿到自己发出的。 */
    public Map<String, Object> groupInvites(String convId) throws Exception {
        Http.Resp r = get("/api/conversations/" + convId + "/invites");
        if (!r.ok()) return new LinkedHashMap<>();
        return r.json();
    }

    /** 群主审核一条进群邀请。 */
    public void reviewInvite(String convId, String invId, boolean accept) throws Exception {
        Http.Resp r = post("/api/conversations/" + convId + "/invites/" + invId + "/" + (accept ? "accept" : "reject"), "{}");
        if (!r.ok()) throw new IllegalStateException("审核失败：" + r);
    }

    /** 服务端当前这一轮的序号（网页 serverEpoch）。 */
    public long serverEpochOf(String convId) {
        try {
            return serverEpoch(convId);
        } catch (Exception e) {
            return 0;
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : new LinkedHashMap<>();
    }
}
