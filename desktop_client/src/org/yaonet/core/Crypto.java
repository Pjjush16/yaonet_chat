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
import java.util.Base64;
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

    public static String b64(byte[] b) {
        return Base64.getEncoder().encodeToString(b);
    }

    public static String b64url(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    public static byte[] unb64(String s) {
        return Base64.getDecoder().decode(s);
    }

    public static byte[] unb64url(String s) {
        int pad = (4 - s.length() % 4) % 4;
        StringBuilder sb = new StringBuilder(s);
        for (int i = 0; i < pad; i++) sb.append('=');
        return Base64.getUrlDecoder().decode(sb.toString());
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
        File dir = new File(System.getProperty("user.home"), ".yaonet_chat");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "device.json");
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
