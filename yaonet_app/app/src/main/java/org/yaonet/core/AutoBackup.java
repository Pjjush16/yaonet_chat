package org.yaonet.core;

/**
 * 续备份的唯一入口 —— 主密码、节流、上次上传时间都收在这里，
 * 好让界面（MainActivity）和后台服务（MsgService）用同一套规则：
 * 谁先拿到新密钥谁就顺手传一次，不会出现「只有打开 App 才补得上」的窗口。
 *
 * 只有一条原则：没有主密码就什么都不做。这里不做任何猜测、不留任何明文。
 */
public final class AutoBackup {

    /** 两次上传之间至少隔这么久。PBKDF2 60 万轮在手机上约半秒，2 分钟一次不会烫手。 */
    private static final long GAP = 120000L;

    private static volatile String secret = null;
    private static volatile long lastAt = 0L;

    private AutoBackup() {
    }

    public static void setSecret(String s) {
        secret = (s == null || s.isEmpty()) ? null : s;
    }

    public static String secret() {
        return secret;
    }

    public static void clear() {
        secret = null;
    }

    public static boolean ready() {
        return secret != null;
    }

    /** 现在这一下会不会真的上传。调用方先用它挡一下，免得为了一次注定被节流的上传去读一遍磁盘。 */
    public static boolean due() {
        return secret != null && System.currentTimeMillis() - lastAt >= GAP;
    }

    /**
     * 把当前密钥表合并进服务器上的备份。调用方负责放到 IO 线程。
     *
     * @return 包里带了多少组会话密钥；没解锁（或被节流挡下）返回 -1
     */
    public static int flush(ImApi api, String userId, Crypto.Identity dev) throws Exception {
        String s = secret;
        if (s == null) return -1;
        if (api == null || userId == null || dev == null) return -1;
        long now = System.currentTimeMillis();
        if (now - lastAt < GAP) return -1;
        lastAt = now;
        try {
            return KeyBackup.save(api, userId, dev, s).total;
        } catch (KeyBackup.Conflict c) {
            // 云端那份不是用这个密码加密的：自动续备份宁可不上传，也不替用户盖掉它。
            return -1;
        }
    }

    /** 允许强制传一次（例如刚设完主密码），绕过节流。 */
    public static int flushNow(ImApi api, String userId, Crypto.Identity dev) throws Exception {
        lastAt = 0L;
        return flush(api, userId, dev);
    }
}
