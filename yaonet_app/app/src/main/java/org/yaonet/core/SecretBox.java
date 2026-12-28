package org.yaonet.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 把主密码记在本机 —— 但记的是「只有这台设备能解开」的密文。
 *
 * 明文主密码不进 SharedPreferences，改用 AndroidKeyStore 里一把不可导出的 AES-256 密钥加密。
 * 这把密钥的字节永远不会出现在应用进程里（签名和解密都在 keystore 服务内完成），
 * 所以拿到 App 数据目录也解不开。代价是：设备被 root 后，持有者可以冒充本 App 调用它。
 *
 * 因此这个类是「便利」不是「安全边界」：真正能跨设备解密的凭证只有用户脑子里的主密码，
 * 这里存的只是同一台设备上的加速副本。换机、重装、清数据之后它自然就没了，人会回到输密码那一步。
 */
public final class SecretBox {

    private static final String ALIAS = "yaonet.master.v1";
    private static final String SP = "yaonet_secure";
    private static final String KEY = "master";

    /** 最近一次失败的原因（给设置页显示；成功一次就清空）。 */
    public static volatile String lastError = null;

    private SecretBox() {
    }

    /**
     * 拿这把「只有本机能解」的钥匙。
     *
     * 别名可能已经被系统作废（用户改了锁屏方式、指纹重录、应用从旧版本带过来一个参数不同的别名），
     * 这时 getEntry 会抛 KeyPermanentlyInvalidatedException / UnrecoverableKeyException。
     * 旧代码在这里直接失败，用户只看到一句「密钥库不可用」，然后永远是手动输。
     * 现在遇到任何异常都先删掉别名重来一次 —— 丢的只是本机那层加速副本，主密码本身还在用户脑子里。
     */
    private static SecretKey key() throws Exception {
        try {
            return keyOnce();
        } catch (Exception e) {
            try {
                KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
                ks.load(null);
                if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS);
            } catch (Exception ignored) {
            }
            return keyOnce();
        }
    }

    private static SecretKey keyOnce() throws Exception {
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

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(SP, 0);
    }

    /** 记住主密码。任何一步失败都静默放弃 —— 记不住只是回到「每次手动输」，不该挡住主流程。 */
    public static void put(Context c, String secret) {
        if (secret == null || secret.isEmpty()) return;
        try {
            Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
            ci.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = ci.getIV();
            byte[] ct = ci.doFinal(secret.getBytes("UTF-8"));
            String v = Base64.encodeToString(iv, Base64.NO_WRAP) + "."
                    + Base64.encodeToString(ct, Base64.NO_WRAP);
            sp(c).edit().putString(KEY, v).apply();
            lastError = null;
        } catch (Exception e) {
            lastError = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : "：" + e.getMessage());
        }
    }

    /** 取回主密码；没存过、或密钥被系统清掉（如改了锁屏方式）都返回 null。 */
    public static String get(Context c) {
        String v = sp(c).getString(KEY, null);
        if (v == null) return null;
        try {
            int p = v.indexOf('.');
            if (p <= 0) return null;
            byte[] iv = Base64.decode(v.substring(0, p), Base64.NO_WRAP);
            byte[] ct = Base64.decode(v.substring(p + 1), Base64.NO_WRAP);
            Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
            ci.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            lastError = null;
            return new String(ci.doFinal(ct), "UTF-8");
        } catch (Exception e) {
            lastError = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : "：" + e.getMessage());
            return null;
        }
    }

    public static boolean has(Context c) {
        return sp(c).getString(KEY, null) != null;
    }

    public static void clear(Context c) {
        sp(c).edit().remove(KEY).apply();
    }
}
