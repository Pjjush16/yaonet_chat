package org.yaonet.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.security.KeyStore;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 把主密码记在本机 —— 记的是「只有这台设备能解开」的密文，明文永不落盘。
 *
 * 两档，按可用性自动选：
 *
 *   1. hw（首选）：AndroidKeyStore 里一把不可导出的 AES-256，密钥字节永远不进应用进程，
 *      签名和解密都在 keystore 服务里做。拿到 App 数据目录也解不开，root 之后才能冒充本 App 调用。
 *   2. sw（兜底）：系统密钥库在这台机器上不可用时（部分 ROM 的 keystore 直接坏掉、
 *      别名被系统作废且重建也失败），退到软件加密：随机 32 字节密钥和密文一起存在应用私有目录。
 *      这一档只防「随手翻到明文」，防不住能读到应用私有数据的 root / 备份提取 —— 设置页会标明。
 *
 * 两档都失败就老实返回 null，用户回到「每次手动输」，绝不阻断主流程。
 * 换机、重装、清数据之后副本自然消失：真正跨设备解密的凭证只有用户脑子里的主密码。
 */
public final class SecretBox {

    private static final String ALIAS = "yaonet.master.v1";
    private static final String SP = "yaonet_secure";
    private static final String KEY = "master";        // iv.密文
    private static final String TIER = "master.tier";  // "hw" | "sw"
    private static final String SW_KEY = "master.swkey";
    private static final String SW_SP = "yaonet_secure_sw";

    /** 最近一次失败的真实原因（给设置页显示；成功一次就清空）。 */
    public static volatile String lastError = null;

    private SecretBox() {
    }

    /** 当前这份副本用的哪一档；没存过返回 null。 */
    public static String tier(Context c) {
        if (sp(c).getString(KEY, null) == null) return null;
        String t = sp(c).getString(TIER, null);
        return t == null ? "hw" : t;
    }

    // ================= 密钥 =================

    /**
     * 硬件档的钥匙。
     *
     * 别名可能已被系统作废（改锁屏方式、指纹重录、从旧版本带过参数不同的别名），
     * 这时 getEntry 会抛 KeyPermanentlyInvalidatedException / UnrecoverableKeyException。
     * 遇到任何异常先删别名重来一次，再不行就交给调用方降级到软件档。
     */
    private static SecretKey hwKey() throws Throwable {
        try {
            return hwKeyOnce();
        } catch (Throwable e) {
            try {
                KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
                ks.load(null);
                if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS);
            } catch (Throwable ignored) {
            }
            return hwKeyOnce();
        }
    }

    private static SecretKey hwKeyOnce() throws Throwable {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) {
            KeyStore.Entry e = ks.getEntry(ALIAS, null);
            if (e instanceof KeyStore.SecretKeyEntry) return ((KeyStore.SecretKeyEntry) e).getSecretKey();
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(false)
                .build());
        return kg.generateKey();
    }

    /** 软件档的钥匙：随机生成一次，和密文一起存在应用私有目录。 */
    private static SecretKey swKey(Context c) {
        SharedPreferences p = c.getSharedPreferences(SW_SP, 0);
        String b = p.getString(SW_KEY, null);
        if (b != null) {
            byte[] raw = Base64.decode(b, Base64.NO_WRAP);
            if (raw.length == 32) return new SecretKeySpec(raw, "AES");
        }
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        p.edit().putString(SW_KEY, Base64.encodeToString(raw, Base64.NO_WRAP)).apply();
        return new SecretKeySpec(raw, "AES");
    }

    /** 异常链拼成一句人话：类名：消息 ← 起因。 */
    private static String why(Throwable e) {
        StringBuilder sb = new StringBuilder();
        Throwable t = e;
        int n = 0;
        while (t != null && n < 3) {
            if (n > 0) sb.append(" ← ");
            sb.append(t.getClass().getSimpleName());
            if (t.getMessage() != null && !t.getMessage().isEmpty()) {
                String m = t.getMessage();
                sb.append("：").append(m.length() > 80 ? m.substring(0, 80) : m);
            }
            t = t.getCause();
            n++;
        }
        return sb.toString();
    }

    // ================= 存 / 取 =================

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(SP, 0);
    }

    /**
     * 记住主密码。先试硬件档，失败就自动降级到软件档；两档都失败只记录原因，不抛。
     * 记不住只是回到「每次手动输」，不该挡住主流程。
     */
    public static void put(Context c, String secret) {
        if (secret == null || secret.isEmpty()) return;
        String hwWhy;
        try {
            write(c, secret, "hw", hwKey());
            lastError = null;
            return;
        } catch (Throwable e) {
            hwWhy = why(e);
        }
        try {
            write(c, secret, "sw", swKey(c));
            lastError = null;
            return;
        } catch (Throwable e) {
            lastError = "硬件档 " + hwWhy + "；软件档 " + why(e);
        }
    }

    private static void write(Context c, String secret, String tier, SecretKey k) throws Exception {
        Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
        ci.init(Cipher.ENCRYPT_MODE, k);
        byte[] iv = ci.getIV();
        byte[] ct = ci.doFinal(secret.getBytes("UTF-8"));
        String v = Base64.encodeToString(iv, Base64.NO_WRAP) + "."
                + Base64.encodeToString(ct, Base64.NO_WRAP);
        sp(c).edit().putString(KEY, v).putString(TIER, tier).apply();
    }

    /** 取回主密码；没存过、或密钥被系统清掉（如改了锁屏方式）都返回 null。 */
    public static String get(Context c) {
        String v = sp(c).getString(KEY, null);
        if (v == null) return null;
        String tier = tier(c);
        int p = v.indexOf('.');
        if (p <= 0) return null;
        byte[] iv = Base64.decode(v.substring(0, p), Base64.NO_WRAP);
        byte[] ct = Base64.decode(v.substring(p + 1), Base64.NO_WRAP);

        if ("sw".equals(tier)) {
            try {
                lastError = null;
                return decrypt(iv, ct, swKey(c));
            } catch (Throwable e) {
                lastError = "软件档解密失败：" + why(e);
                return null;
            }
        }
        try {
            lastError = null;
            return decrypt(iv, ct, hwKey());
        } catch (Throwable e) {
            // 硬件档这一把钥匙没了：本机副本解不开，重存一次就会自动落到软件档
            lastError = "硬件档解密失败：" + why(e);
            return null;
        }
    }

    private static String decrypt(byte[] iv, byte[] ct, SecretKey k) throws Exception {
        Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
        ci.init(Cipher.DECRYPT_MODE, k, new GCMParameterSpec(128, iv));
        return new String(ci.doFinal(ct), "UTF-8");
    }

    public static boolean has(Context c) {
        return sp(c).getString(KEY, null) != null;
    }

    public static void clear(Context c) {
        sp(c).edit().remove(KEY).remove(TIER).apply();
        c.getSharedPreferences(SW_SP, 0).edit().remove(SW_KEY).apply();
        lastError = null;
    }
}
