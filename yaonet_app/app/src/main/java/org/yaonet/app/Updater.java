package org.yaonet.app;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.yaonet.core.Http;
import org.yaonet.core.ImApi;
import org.yaonet.core.Json;

import java.util.Locale;
import java.util.Map;

/**
 * 自更新。
 *
 *   1. 版本信息是静态文件 /dl/latest.json（附带每个 ABI 的地址与体积）；
 *   2. 下载自己来：HttpURLConnection 流式写进 cache/upd，前台就能看见进度条，
 *      不再依赖系统 DownloadManager（它的进度只能轮询、装包还要 content:// 授权）；
 *   3. 安装走 PackageInstaller 会话：缓存目录里的文件不需要任何存储权限，
 *      也不需要 FileProvider，arm64/32 位各装自己那份。
 *
 * 分片（parts）只是兜底：单包一旦又超过 Workers 的 25 MiB 静态资源上限，
 * 就切成几片放自己域名下，客户端下齐拼回整包再校验 sha256。
 */
final class Updater {

    /**
     * 版本信息按顺序试：先自家下载站（GitHub Pages，安装包也在那里），
     * 站点挂了或域名还没解析就退回聊天站的两个入口。
     * 带查询串是为了绕过边缘缓存，否则刚发的版本要等缓存过期才看见。
     */
    /**
     * 更新包和版本信息只走自己的下载站（Cloudflare Pages），一条路，不设 Worker 兜底。
     * 理由：Worker 有每日调用配额，检查更新是全局最高频的请求，且每装一个新软件都要在
     * 一个 Worker 里再抄一遍代理路由——纯属为了兜底而给自己加负担。下载站是静态托管，
     * 请求不经过任何函数，也不吃调用额度，一条路反而更稳。
     */
    static final String DOWNLOAD_BASE = "https://download.chat.yaonet.de5.net";
    static final String[] LATEST_URLS = {DOWNLOAD_BASE + "/latest.json"};

    private Updater() {
    }

    /** 本机 versionCode：API 28 起必须用 longVersionCode，versionCode 在那是被截断的旧字段。 */
    static long localCode(Context c) {
        try {
            android.content.pm.PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    static String localName(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 拉最新版本。只有确实比本机新才返回对象，否则返回 null。
     *
     * 网络/解析失败**抛异常**而不是也返回 null：调用方要能区分
     * 「服务器说没有新版」和「这次没问着」。前者应该撤掉提示，
     * 后者必须留着上次的提示，否则一断网绿条就消失了。
     */
    /**
     * 把 abis 里选中的那一条摊到顶层——下载器只认顶层这几个键。
     * 同一条里可能既有整包 url 又有分片清单：新客户端优先分片，老客户端只读 url。
     */
    private static boolean take(Map<String, Object> m, Map<String, Object> one) {
        if (one == null) return false;
        String u = Json.str(one.get("url"), "");
        java.util.List<Object> ps = Json.arr(one.get("parts"));
        boolean hasP = ps != null && ps.size() > 0;
        if (u.isEmpty() && !hasP) return false;
        if (!u.isEmpty()) m.put("url", u);
        long sz = Json.num(one.get("size"), 0);
        if (sz > 0) m.put("size", sz);
        String sh = Json.str(one.get("sha256"), "");
        if (!sh.isEmpty()) m.put("sha256", sh);
        if (hasP) m.put("parts", ps);
        return true;
    }

    static Map<String, Object> latest(Context c) throws Exception {
        // 查询串按分钟取整：既保证最多一分钟就能看见刚发的版本，也不会让每次请求
        // 都变成一个新 URL 把边缘缓存打成筛子。不节流之后这个粒度刚好。
        Map<String, Object> m = null;
        String lastErr = "";
        for (String base : LATEST_URLS) {
            try {
                Http.Resp r = Http.get(base + "?t=" + (System.currentTimeMillis() / 60000L), null);
                if (!r.ok()) { lastErr = "HTTP " + r.code; continue; }
                m = r.json();
                if (m != null) break;
            } catch (Exception e) {
                lastErr = e.getMessage() == null ? e.toString() : e.getMessage();
            }
        }
        // 三条路都走不通才抛：调用方据此保留上一次的提示，不误判成「没有新版本」
        if (m == null) throw new IllegalStateException(lastErr.isEmpty() ? "检查更新失败" : lastErr);
        long code = Json.num(m.get("versionCode"), 0);
        long size = Json.num(m.get("size"), 0);
        String name = Json.str(m.get("versionName"), "");
        String pkg = Json.str(m.get("url"), "");
        if (code <= 0 || name.isEmpty() || pkg.isEmpty()) return null;
        if (code <= localCode(c)) return null;
        // 分 ABI 出包：按本机 64/32 位挑对应那份，装完体积少一半。
        // 老客户端不认识 abis，仍用顶层 url（GitHub 上的通用包）兜底。
        Map<String, Object> abis = ImApi.asMap(m.get("abis"));
        boolean hit = false;
        if (abis != null) {
            for (String a : Build.SUPPORTED_ABIS) {
                if (take(m, ImApi.asMap(abis.get(a)))) { hit = true; break; }
            }
            // 一个 ABI 都没命中（x86 / x86_64 模拟器等）：退到通用包。
            // 通用包含四种 ABI、42 MB，超过静态资源单文件上限，所以它是按 20 MiB 切的，只有 parts。
            if (!hit) take(m, ImApi.asMap(abis.get("universal")));
        }
        // 挑完 ABI 之后要重新读一次：上面这行可能已经把 url 换成了相对路径
        pkg = Json.str(m.get("url"), "");
        // 服务器给的是相对路径，拼成绝对地址，DownloadManager 只认绝对的
        // 相对路径一律拼下载站：拼 IM_BASE 就等于把安装包流量打到 Worker 上，白烧调用额度
        if (pkg.startsWith("/")) m.put("url", DOWNLOAD_BASE + pkg);
        if (size <= 0) m.put("size", 0L);
        return m;
    }

    /** 「20.1 MB」：安装包体积给一位小数就够，多了没意义。 */
    static String sizeText(long bytes) {
        if (bytes <= 0) return "";
        return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
    }

    // ================= 下载 / 拼接 / 安装 =================
    /**
     * 状态机放在静态字段里，界面就轮询这三个值，不需要自己再搭一套回调。
     * pct 的取值是有约定的：-1 = 没开始或失败（看 err），0..99 下载中，100 = 下好了可安装。
     */
    static final class Chunk {
        static volatile int pct = -1;        // -1 没开始或失败；0..99 下载中；100 完成
        static volatile String err = "";
        static volatile java.io.File apk;
        static volatile Thread worker;
    }

    /**
     * 上一轮下载状态作废。
     *
     * pct==100 表示「下好了、等人点安装」。可这个状态活在内存里，一旦用户在系统装包界面点了取消、
     * 或者安装完成后进程没重建、缓存又被系统清掉，pct 会一直停在 100、apk 却已经不在，
     * 于是检查更新那条 `if (pct >= 0) return` 永远提前返回——界面就再也不弹新版本横条了。
     * 只清「文件确实没了」这一种，正在下载的 0..99 一律不动。
     */
    static void dropStaleChunk() {
        if (Chunk.pct != 100) return;
        java.io.File f = Chunk.apk;
        if (f != null && f.exists()) return;
        Chunk.pct = -1;
        Chunk.err = "";
        Chunk.apk = null;
    }

    static boolean hasParts(Map<String, Object> m) {
        java.util.List<Object> ps = Json.arr(m == null ? null : m.get("parts"));
        return ps != null && ps.size() > 0;
    }

    /**
     * 下载（分片或整包）+ 拼接 + 校验，全在后台线程。
     *
     * 每一片先落到自己的临时文件、单片失败只重下这一片（最多三次，间隔递增），
     * 全部到手后再顺序拼成 yaonet.apk —— 手机网络抖一下不该让 16 MB 从头再来。
     */
    static void downloadUpdate(final Context c, final Map<String, Object> m) {
        if (Chunk.worker != null && Chunk.worker.isAlive()) return;
        Chunk.pct = 0;
        Chunk.err = "";
        Chunk.apk = null;
        java.util.List<Object> list = Json.arr(m.get("parts"));
        if (list == null || list.isEmpty()) {
            // 没有分片清单就当整包是一个「分片」，同一条流水线，省一套分支
            list = new java.util.ArrayList<Object>();
            Map<String, Object> one = new java.util.HashMap<String, Object>();
            one.put("url", Json.str(m.get("url"), ""));
            list.add(one);
        }
        final java.util.List<Object> parts = list;
        final long total = Json.num(m.get("size"), 0);
        final String wantSha = Json.str(m.get("sha256"), "");
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                java.io.File dir = new java.io.File(c.getCacheDir(), "upd");
                java.io.File out = new java.io.File(dir, "yaonet.apk");
                try {
                    dir.mkdirs();
                    java.io.File[] oldFiles = dir.listFiles();
                    if (oldFiles != null) for (java.io.File f : oldFiles) f.delete();   // 上一轮残片
                    long gotAll = 0;
                    java.util.List<java.io.File> pieces = new java.util.ArrayList<java.io.File>();
                    for (int i = 0; i < parts.size(); i++) {
                        Map<String, Object> p = ImApi.asMap(parts.get(i));
                        if (p == null) throw new IllegalStateException("更新地址缺失");
                        String u = Json.str(p.get("url"), "");
                        if (u.startsWith("/")) u = ImApi.IM_BASE + u;
                        if (u.isEmpty()) throw new IllegalStateException("更新地址缺失");
                        java.io.File piece = new java.io.File(dir, "part" + i);
                        int tries = 0;
                        while (true) {
                            try {
                                gotAll = fetchPart(u, piece, gotAll, total);
                                break;
                            } catch (Exception e) {
                                if (piece.exists()) piece.delete();
                                if (++tries >= 3) throw e;
                                Thread.sleep(600L * tries);
                            }
                        }
                        pieces.add(piece);
                    }
                    java.io.FileOutputStream fo = new java.io.FileOutputStream(out);
                    try {
                        byte[] buf = new byte[65536];
                        for (java.io.File piece : pieces) {
                            java.io.FileInputStream in = new java.io.FileInputStream(piece);
                            try {
                                int n;
                                while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
                            } finally {
                                in.close();
                            }
                            piece.delete();
                        }
                        fo.flush();
                    } finally {
                        fo.close();
                    }
                    if (!wantSha.isEmpty()) {
                        String gotSha = sha256(out);
                        if (!gotSha.equalsIgnoreCase(wantSha)) throw new IllegalStateException("校验不一致");
                    }
                    Chunk.apk = out;
                    Chunk.pct = 100;
                } catch (Exception e) {
                    Chunk.pct = -1;
                    String msg = e.getMessage();
                    Chunk.err = (msg == null || msg.isEmpty()) ? "下载失败" : msg;
                    if (out.exists()) out.delete();
                }
            }
        });
        Chunk.worker = t;
        t.start();
    }

    /** 拉一片写进自己的临时文件；返回累计字节数（跨片算总进度）。 */
    private static long fetchPart(String url, java.io.File dest, long gotAll, long total)
            throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "YaonetChat");
        int code = c.getResponseCode();
        if (code < 200 || code >= 300) throw new IllegalStateException("HTTP " + code);
        java.io.InputStream in = c.getInputStream();
        java.io.FileOutputStream fo = new java.io.FileOutputStream(dest);
        byte[] buf = new byte[65536];
        long got = gotAll;
        int n;
        try {
            while ((n = in.read(buf)) > 0) {
                fo.write(buf, 0, n);
                got += n;
                if (total > 0) {
                    int pct = (int) (got * 100 / total);
                    Chunk.pct = Math.max(0, Math.min(99, pct));
                }
            }
        } finally {
            fo.close();
            in.close();
            c.disconnect();
        }
        return got;
    }

    private static String sha256(java.io.File f) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        byte[] buf = new byte[65536];
        int n;
        try {
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        } finally {
            in.close();
        }
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest()) sb.append(String.format(Locale.US, "%02x", x));
        return sb.toString();
    }

    /** 把拼好的 apk 交给系统安装器（PackageInstaller 会话，不需要存储权限）。 */
    static boolean installFile(Context c, java.io.File apk) {
        if (apk == null || !apk.exists()) return false;
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                if (!c.getPackageManager().canRequestPackageInstalls()) {
                    Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + c.getPackageName()));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    c.startActivity(i);
                    return false;
                }
            } catch (Exception ignored) {
            }
        }
        android.content.pm.PackageInstaller.Session session = null;
        try {
            android.content.pm.PackageInstaller pi = c.getPackageManager().getPackageInstaller();
            android.content.pm.PackageInstaller.SessionParams sp =
                    new android.content.pm.PackageInstaller.SessionParams(
                            android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            sp.setAppPackageName(c.getPackageName());
            int sid = pi.createSession(sp);
            session = pi.openSession(sid);
            java.io.OutputStream os = session.openWrite("base.apk", 0, apk.length());
            java.io.FileInputStream in = new java.io.FileInputStream(apk);
            byte[] buf = new byte[65536];
            int n;
            try {
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                session.fsync(os);
            } finally {
                in.close();
                os.close();
            }
            Intent back = new Intent(c, UpdReceiver.class);
            back.setAction(UpdReceiver.ACTION);
            int fl = PendingIntent.FLAG_UPDATE_CURRENT;
            // 系统要在回执里塞 EXTRA_STATUS / EXTRA_INTENT，不可变的 PendingIntent 收不到
            if (Build.VERSION.SDK_INT >= 31) fl |= PendingIntent.FLAG_MUTABLE;
            PendingIntent done = PendingIntent.getBroadcast(c, 79, back, fl);
            session.commit(done.getIntentSender());
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                if (session != null) session.close();
            } catch (Exception ignored) {
            }
        }
    }
}
