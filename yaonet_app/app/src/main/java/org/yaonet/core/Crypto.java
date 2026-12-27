package org.yaonet.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 与网页端完全一致的端到端加密：
 * 身份 = ECDH P-256；信封 = ECDH → HKDF-SHA256(salt=convId, info="im-envelope-v1") → AES-256-GCM；
 * 消息 = AES-256-GCM(会话密钥, iv) 套 JSON {"t": 文本}。
 */
public final class Crypto {

    private static final SecureRandom RND = new SecureRandom();

    public static byte[] random(int n) {
        byte[] b = new byte[n];
        RND.nextBytes(b);
        return b;
    }

    private static final char[] STD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final char[] URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".toCharArray();

    /** 自己实现 base64：安卓低版本没有 java.util.Base64，桌面和安卓要共用同一份代码。 */
    public static String b64(byte[] b) {
        return enc(b, STD, true);
    }

    private static String enc(byte[] b, char[] tab, boolean pad) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i + 2 < b.length) {
            int v = ((b[i] & 0xFF) << 16) | ((b[i + 1] & 0xFF) << 8) | (b[i + 2] & 0xFF);
            sb.append(tab[(v >> 18) & 63]).append(tab[(v >> 12) & 63]).append(tab[(v >> 6) & 63]).append(tab[v & 63]);
            i += 3;
        }
        if (b.length - i == 1) {
            int v = (b[i] & 0xFF) << 16;
            sb.append(tab[(v >> 18) & 63]).append(tab[(v >> 12) & 63]);
            if (pad) sb.append("==");
        } else if (b.length - i == 2) {
            int v = ((b[i] & 0xFF) << 16) | ((b[i + 1] & 0xFF) << 8);
            sb.append(tab[(v >> 18) & 63]).append(tab[(v >> 12) & 63]).append(tab[(v >> 6) & 63]);
            if (pad) sb.append('=');
        }
        return sb.toString();
    }

    public static String b64url(byte[] b) {
        return enc(b, URL, false);
    }

    public static byte[] unb64(String s) {
        return dec(s, false);
    }

    private static byte[] dec(String s, boolean url) {
        int[] map = new int[256];
        java.util.Arrays.fill(map, -1);
        char[] tab = url ? URL : STD;
        for (int i = 0; i < tab.length; i++) map[tab[i]] = i;
        if (!url) {
            map['-'] = 62;
            map['_'] = 63;
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int buf = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=' || c > 255) continue;
            int v = map[c];
            if (v < 0) continue;
            buf = (buf << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buf >> bits) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    public static byte[] unb64url(String s) {
        return dec(s, true);
    }

    // ---------- JWK ----------

    public static Map<String, Object> pubJwk(ECPublicKey k) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("crv", "P-256");
        m.put("kty", "EC");
        m.put("x", b64url(fixed(k.getW().getAffineX(), 32)));
        m.put("y", b64url(fixed(k.getW().getAffineY(), 32)));
        return m;
    }

    private static byte[] fixed(BigInteger v, int len) {
        byte[] b = v.toByteArray();
        if (b.length == len) return b;
        if (b.length == len + 1 && b[0] == 0) return Arrays.copyOfRange(b, 1, b.length);
        byte[] out = new byte[len];
        int copy = Math.min(b.length, len);
        System.arraycopy(b, b.length - copy, out, len - copy, copy);
        return out;
    }

    private static ECParameterSpec p256() throws Exception {
        AlgorithmParameters ap = AlgorithmParameters.getInstance("EC");
        ap.init(new ECGenParameterSpec("secp256r1"));
        return ap.getParameterSpec(ECParameterSpec.class);
    }

    public static ECPublicKey pubFromJwk(Map<String, Object> jwk) throws Exception {
        BigInteger x = new BigInteger(1, unb64url(Json.str(jwk.get("x"), "")));
        BigInteger y = new BigInteger(1, unb64url(Json.str(jwk.get("y"), "")));
        return (ECPublicKey) KeyFactory.getInstance("EC")
                .generatePublic(new ECPublicKeySpec(new ECPoint(x, y), p256()));
    }

    // ---------- 本机身份 ----------

    public static final class Identity {
        public String id;
        public PrivateKey priv;
        public String pubJwkJson;
        public String name = "YAONET Chat 桌面端";
    }

    private static File idFile() {
        return Cfg.file("device.json");
    }

    /** 本机有没有设备身份（device.json）。有一条不落盘的检查，用来决定是否需要走主密码。 */
    public static boolean hasIdentity() {
        File f = idFile();
        return f.isFile() && f.length() > 0;
    }

    public static Identity loadOrCreateIdentity() throws Exception {
        File f = idFile();
        if (f.isFile()) {
            byte[] b = new byte[(int) f.length()];
            try (FileInputStream in = new FileInputStream(f)) {
                in.read(b);
            }
            Map<String, Object> m = Json.obj(new String(b, StandardCharsets.UTF_8));
            Map<String, Object> privJwk = Json.obj(Json.str(m.get("priv"), "{}"));
            Identity id = new Identity();
            id.id = Json.str(m.get("id"), null);
            id.name = Json.str(m.get("name"), id.name);
            id.pubJwkJson = Json.str(m.get("pub"), null);
            id.priv = privFromJwk(privJwk);
            return id;
        }
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"), RND);
        KeyPair kp = g.generateKeyPair();
        Identity id = new Identity();
        id.id = "d_" + b64url(random(8)).toLowerCase().replace("-", "").replace("_", "").substring(0, 10);
        id.priv = kp.getPrivate();
        id.pubJwkJson = Json.write(pubJwk((ECPublicKey) kp.getPublic()));

        java.security.interfaces.ECPrivateKey pk = (java.security.interfaces.ECPrivateKey) kp.getPrivate();
        Map<String, Object> privJwk = new LinkedHashMap<>();
        privJwk.put("crv", "P-256");
        privJwk.put("kty", "EC");
        privJwk.put("x", b64url(fixed(((ECPublicKey) kp.getPublic()).getW().getAffineX(), 32)));
        privJwk.put("y", b64url(fixed(((ECPublicKey) kp.getPublic()).getW().getAffineY(), 32)));
        privJwk.put("d", b64url(fixed(pk.getS(), 32)));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id.id);
        out.put("name", id.name);
        out.put("pub", id.pubJwkJson);
        out.put("priv", Json.write(privJwk));
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(Json.write(out).getBytes(StandardCharsets.UTF_8));
        }
        try {
            f.setReadable(false, false);
            f.setReadable(true, true);
        } catch (Exception ignored) {
        }
        return id;
    }

    /** 把本机私钥导回 JWK（备份用；网页端就是靠它把身份装回来的）。 */
    public static Map<String, Object> privJwkOf(Identity id) throws Exception {
        java.security.interfaces.ECPrivateKey pk = (java.security.interfaces.ECPrivateKey) id.priv;
        Map<String, Object> pub = Json.obj(id.pubJwkJson == null ? "{}" : id.pubJwkJson);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("crv", "P-256");
        m.put("kty", "EC");
        m.put("x", Json.str(pub.get("x"), ""));
        m.put("y", Json.str(pub.get("y"), ""));
        m.put("d", b64url(fixed(pk.getS(), 32)));
        return m;
    }

    /** 用备份里的私钥覆盖本机身份（device.json），返回重新载入的 Identity。 */
    public static Identity writeIdentity(String id, String name, Map<String, Object> privJwk, String pubJwkJson)
            throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("name", name == null || name.isEmpty() ? "YAONET Chat 桌面端" : name);
        out.put("pub", pubJwkJson);
        out.put("priv", Json.write(privJwk));
        File f = idFile();
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(Json.write(out).getBytes(StandardCharsets.UTF_8));
        }
        try {
            f.setReadable(false, false);
            f.setReadable(true, true);
        } catch (Exception ignored) {
        }
        return loadOrCreateIdentity();
    }

    /** PBKDF2-HMAC-SHA256，和网页 deriveKek 完全同参（密码里拌进 uid，防跨账号搬 blob）。 */
    public static byte[] pbkdf2(String secret, byte[] salt, int iters, int len) throws Exception {
        javax.crypto.SecretKeyFactory f = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        javax.crypto.spec.PBEKeySpec spec =
                new javax.crypto.spec.PBEKeySpec(secret.toCharArray(), salt, iters, len * 8);
        return f.generateSecret(spec).getEncoded();
    }

    private static PrivateKey privFromJwk(Map<String, Object> jwk) throws Exception {
        BigInteger d = new BigInteger(1, unb64url(Json.str(jwk.get("d"), "")));
        java.security.spec.ECPrivateKeySpec spec = new java.security.spec.ECPrivateKeySpec(d, p256());
        return KeyFactory.getInstance("EC").generatePrivate(spec);
    }

    // ---------- 信封 ----------

    /** ECDH(我, 对方) → HKDF → AES 密钥；convId 作为 salt，绑定会话。 */
    public static SecretKeySpec wrapKey(PrivateKey mine, PublicKey peer, String convId) throws Exception {
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(mine);
        ka.doPhase(peer, true);
        byte[] secret = ka.generateSecret();
        byte[] key = hkdf(secret, convId.getBytes(StandardCharsets.UTF_8),
                "im-envelope-v1".getBytes(StandardCharsets.UTF_8), 32);
        return new SecretKeySpec(key, "AES");
    }

    public static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info, int len) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt.length == 0 ? new byte[32] : salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);

        byte[] out = new byte[len];
        byte[] t = new byte[0];
        int pos = 0;
        for (int i = 1; pos < len; i++) {
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(t);
            mac.update(info);
            mac.update((byte) i);
            t = mac.doFinal();
            int n = Math.min(t.length, len - pos);
            System.arraycopy(t, 0, out, pos, n);
            pos += n;
        }
        return out;
    }

    public static byte[] aesGcmDecrypt(SecretKeySpec key, byte[] iv, byte[] ct) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
        return c.doFinal(ct);
    }

    public static byte[] aesGcmEncrypt(SecretKeySpec key, byte[] iv, byte[] pt) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
        return c.doFinal(pt);
    }

    public static String sha256Hex(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest(s.getBytes(StandardCharsets.UTF_8))) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
