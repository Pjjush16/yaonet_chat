package org.yaonet.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.spec.SecretKeySpec;

/**
 * 主密码备份 / 恢复 —— 和网页端 saveIdentityBackup / restoreFromBackup 同一套格式，
 * 所以网页上传的备份能用手机解开，手机上传的备份也能用网页解开。
 *
 * 明文结构：{ v:2, id, priv, pub, name, keys:[{c,e,k}] }
 * KEK：PBKDF2-HMAC-SHA256(secret + "|" + uid, 16B salt, 600 000 轮) → AES-256-GCM
 * 服务器只见 blob / iv / salt，主密码永远不出本机。
 */
public final class KeyBackup {

    public static final int ITERS = 600000;
    public static final String KIND = "master";

    private KeyBackup() {
    }

    private static SecretKeySpec kek(String secret, String uid, byte[] salt, int iters) throws Exception {
        return new SecretKeySpec(Crypto.pbkdf2(secret + "|" + uid, salt, iters, 32), "AES");
    }

    /** 云端那份打不开（密码不是它当初那个）时抛这个，调用方必须决定要不要覆盖。 */
    public static final class Conflict extends Exception {
        public Conflict(String m) { super(m); }
    }

    /**
     * 上传前的一次「体检」结果：本机掌握多少、云端旧包里有多少、合并后一共多少。
     * 用来在界面上说清「这台机器手里的密钥全不全」，而不是闷头传一份残缺的上去。
     */
    public static final class SaveResult {
        public int local;      // 本机这次拿出来的组数
        public int old;        // 云端旧包里解出来的组数（-1 = 没有旧包）
        public int total;      // 合并去重后实际写上去的组数
        public boolean overwrote;  // 是否把一份打不开的旧包整个覆盖掉了
    }

    /** 只读的探针：云端有没有旧包、能不能用这个主密码解开、里面有几组。不写任何东西。 */
    public static SaveResult probe(ImApi api, String userId, String secret) throws Exception {
        SaveResult r = new SaveResult();
        r.local = api.snapshotKeys().size();
        Map<String, Object> old = status(api);
        if (old == null) { r.old = -1; r.total = r.local; return r; }
        try {
            r.old = openOld(old, userId, secret).size();
            r.total = r.old;
        } catch (Exception e) {
            r.old = -2;   // 有旧包，但这份密码打不开
            r.total = r.local;
        }
        return r;
    }

    /** 解开云端旧包，返回 convId:epoch → b64 密钥。解不开就抛。 */
    private static Map<String, String> openOld(Map<String, Object> old, String userId, String secret) throws Exception {
        Map<String, String> m = new LinkedHashMap<>();
        byte[] osalt = Crypto.unb64(Json.str(old.get("salt"), ""));
        byte[] oiv = Crypto.unb64(Json.str(old.get("iv"), ""));
        byte[] oblob = Crypto.unb64(Json.str(old.get("blob"), ""));
        int oit = (int) Json.num(old.get("iterations"), ITERS);
        if (osalt.length == 0 || oiv.length == 0 || oblob.length == 0) throw new IllegalStateException("旧包字段不全");
        byte[] opt = Crypto.aesGcmDecrypt(kek(secret, userId, osalt, oit), oiv, oblob);
        Map<String, Object> obj = Json.obj(new String(opt, StandardCharsets.UTF_8));
        for (Object o : Json.arr(obj.get("keys"))) {
            Map<String, Object> it = ImApi.asMap(o);
            String c = Json.str(it.get("c"), "");
            String kk = Json.str(it.get("k"), "");
            long ep = Json.num(it.get("e"), 0);
            if (c.isEmpty() || kk.isEmpty() || ep <= 0) continue;
            m.put(c + ":" + ep, kk);
        }
        return m;
    }

    public static SaveResult save(ImApi api, String userId, Crypto.Identity dev, String secret) throws Exception {
        return save(api, userId, dev, secret, false);
    }

    /**
     * 上传一份新备份（覆盖同 kind 的旧行）。
     *
     * 覆盖之前先把服务器上那份旧包解开、把只有别的设备才有的会话密钥并进来，再整包传上去。
     * 否则两台设备轮流上传会互相抹掉对方的密钥 —— 那是「换机后能登进去、但读不了某段历史」的来源。
     * 合并时本机的值为准（同 convId:epoch 用本机那份）。
     *
     * 旧包**解不开**（换了主密码、或在别的设备上用另一个密码设过）时不再静默覆盖：
     * 除非 allowOverwriteUnreadable=true，否则抛 Conflict 让调用方先问一句 ——
     * 那一份里可能存着这台机器根本没有的历史密钥，盖掉就没了。
     */
    public static SaveResult save(ImApi api, String userId, Crypto.Identity dev, String secret,
                                  boolean allowOverwriteUnreadable) throws Exception {
        SaveResult res = new SaveResult();
        Map<String, String> all = new LinkedHashMap<>();
        Map<String, String> mine = api.snapshotKeys();
        res.local = mine.size();
        Map<String, Object> old = status(api);
        if (old == null) {
            res.old = -1;
        } else {
            try {
                Map<String, String> o = openOld(old, userId, secret);
                res.old = o.size();
                all.putAll(o);
            } catch (Exception e) {
                res.old = -2;
                if (!allowOverwriteUnreadable) {
                    throw new Conflict("云端那份备份不是用这个主密码加密的，直接上传会把它整个覆盖掉");
                }
                res.overwrote = true;
            }
        }
        all.putAll(mine);
        res.total = all.size();
        all.putAll(api.snapshotKeys());

        byte[] salt = Crypto.random(16);
        byte[] iv = Crypto.random(12);
        SecretKeySpec k = kek(secret, userId, salt, ITERS);

        List<Object> keys = new ArrayList<>();
        for (Map.Entry<String, String> e : all.entrySet()) {
            String kk = e.getKey();
            int cut = kk.lastIndexOf(':');
            if (cut <= 0) continue;
            Map<String, Object> it = new LinkedHashMap<>();
            it.put("c", kk.substring(0, cut));
            it.put("e", num(kk.substring(cut + 1)));
            it.put("k", e.getValue());
            keys.add(it);
        }

        Map<String, Object> plain = new LinkedHashMap<>();
        plain.put("v", 2);
        plain.put("id", dev.id);
        plain.put("priv", Crypto.privJwkOf(dev));
        plain.put("pub", Json.obj(dev.pubJwkJson == null ? "{}" : dev.pubJwkJson));
        plain.put("name", dev.name == null ? "设备" : dev.name);
        plain.put("keys", keys);

        byte[] ct = Crypto.aesGcmEncrypt(k, iv, Json.write(plain).getBytes(StandardCharsets.UTF_8));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kind", KIND);
        body.put("blob", Crypto.b64(ct));
        body.put("iv", Crypto.b64(iv));
        body.put("salt", Crypto.b64(salt));
        body.put("iterations", ITERS);
        body.put("version", 2);
        body.put("device_id", dev.id);
        Http.Resp r = Http.postJson(ImApi.IM_BASE + "/api/backup", Json.write(body), api.token);
        if (!r.ok()) throw new IllegalStateException("上传失败：" + r);
        res.total = keys.size();
        return res;
    }

    /** 服务器上那份备份的元信息；没有就返回 null。 */
    public static Map<String, Object> status(ImApi api) throws Exception {
        Http.Resp r = Http.get(ImApi.IM_BASE + "/api/backup?kind=" + KIND, api.token);
        if (!r.ok()) throw new IllegalStateException("读取备份失败：" + r);
        Object b = r.json().get("backup");
        if (!(b instanceof Map)) return null;
        Map<String, Object> m = ImApi.asMap(b);
        return m.isEmpty() ? null : m;
    }

    /**
     * 用主密码把身份装回来：私钥写回 device.json，全部会话密钥写回本机密钥表。
     * 注意它会覆盖本机现有身份 —— 调用方必须先让用户确认。
     */
    public static int restore(ImApi api, String userId, String secret) throws Exception {
        Map<String, Object> backup = status(api);
        if (backup == null) throw new IllegalStateException("这个账号还没有主密码备份");
        byte[] salt = Crypto.unb64(Json.str(backup.get("salt"), ""));
        byte[] iv = Crypto.unb64(Json.str(backup.get("iv"), ""));
        byte[] blob = Crypto.unb64(Json.str(backup.get("blob"), ""));
        int iters = (int) Json.num(backup.get("iterations"), ITERS);
        SecretKeySpec k = kek(secret, userId, salt, iters);

        byte[] pt;
        try {
            pt = Crypto.aesGcmDecrypt(k, iv, blob);
        } catch (Exception e) {
            throw new IllegalStateException("主密码不对");
        }
        Map<String, Object> obj = Json.obj(new String(pt, StandardCharsets.UTF_8));

        String id = Json.str(obj.get("id"), "");
        if (id.isEmpty()) throw new IllegalStateException("备份内容不完整");
        Map<String, Object> priv = ImApi.asMap(obj.get("priv"));
        String pub = Json.write(ImApi.asMap(obj.get("pub")));
        Crypto.writeIdentity(id, Json.str(obj.get("name"), "设备"), priv, pub);

        Map<String, String> keys = new LinkedHashMap<>();
        for (Object o : Json.arr(obj.get("keys"))) {
            Map<String, Object> it = ImApi.asMap(o);
            String c = Json.str(it.get("c"), "");
            String kk = Json.str(it.get("k"), "");
            if (c.isEmpty() || kk.isEmpty()) continue;
            keys.put(c + ":" + Json.num(it.get("e"), 0), kk);
        }
        api.replaceKeys(keys);
        return keys.size();
    }

    private static long num(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }
}
