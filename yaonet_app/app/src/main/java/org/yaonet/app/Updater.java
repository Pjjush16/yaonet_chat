package org.yaonet.app;

import android.app.DownloadManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;

import org.yaonet.core.Http;
import org.yaonet.core.ImApi;
import org.yaonet.core.Json;

import java.util.Locale;
import java.util.Map;

/**
 * 自更新。
 *
 * 三道工序都没有自己的服务器逻辑：
 *   1. 版本信息就是静态文件 /dl/latest.json，发版时和 apk 一起放进静态目录；
 *   2. 下载交给系统 DownloadManager（通知栏有进度、后台能续传、进程被杀也不断）；
 *   3. 安装拉起系统安装器，Android 8+ 先要「安装未知应用」的授权。
 *
 * 之所以不复用自己那套下载代码：装 apk 是系统沙箱边界上的动作，交给系统下载器
 * 才能保证文件落在公共目录、通知点击能直达安装器，也省掉一堆存储权限的兼容分支。
 */
final class Updater {

    /** 版本信息文件。带查询串是为了绕过 Cloudflare 边缘缓存，否则刚发的版本要等缓存过期才看见。 */
    static final String LATEST_URL = "/dl/latest.json";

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
    static Map<String, Object> latest(Context c) throws Exception {
        // 查询串按分钟取整：既保证最多一分钟就能看见刚发的版本，也不会让每次请求
        // 都变成一个新 URL 把边缘缓存打成筛子。不节流之后这个粒度刚好。
        String url = ImApi.IM_BASE + LATEST_URL + "?t=" + (System.currentTimeMillis() / 60000L);
        Http.Resp r = Http.get(url, null);
        if (!r.ok()) throw new IllegalStateException("HTTP " + r.code);
        Map<String, Object> m = r.json();
        long code = Json.num(m.get("versionCode"), 0);
        long size = Json.num(m.get("size"), 0);
        String name = Json.str(m.get("versionName"), "");
        String pkg = Json.str(m.get("url"), "");
        if (code <= 0 || name.isEmpty() || pkg.isEmpty()) return null;
        if (code <= localCode(c)) return null;
        // 分 ABI 出包：按本机 64/32 位挑对应那份，装完体积少一半。
        // 老客户端不认识 abis，仍用顶层 url（GitHub 上的通用包）兜底。
        Map<String, Object> abis = ImApi.asMap(m.get("abis"));
        if (abis != null) {
            for (String a : Build.SUPPORTED_ABIS) {
                Map<String, Object> one = ImApi.asMap(abis.get(a));
                if (one == null) continue;
                String u = Json.str(one.get("url"), "");
                long sz = Json.num(one.get("size"), 0);
                if (u.isEmpty()) continue;
                m.put("url", u);
                if (sz > 0) m.put("size", sz);
                break;
            }
        }
        // 服务器给的是相对路径，拼成绝对地址，DownloadManager 只认绝对的
        if (pkg.startsWith("/")) m.put("url", ImApi.IM_BASE + pkg);
        if (size <= 0) m.put("size", 0L);
        return m;
    }

    /** 「20.1 MB」：安装包体积给一位小数就够，多了没意义。 */
    static String sizeText(long bytes) {
        if (bytes <= 0) return "";
        return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
    }

    static long start(Context c, String url, String verName) {
        DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
        r.setTitle("YAONET Chat " + verName);
        r.setDescription("正在下载更新包");
        r.setMimeType("application/vnd.android.package-archive");
        r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE);
        try {
            r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
                    "yaonet-chat-" + verName + ".apk");
        } catch (Exception ignored) {
            // 落到默认目录也能装，只是文件名不好看；不让它把更新整个打断
        }
        DownloadManager dm = (DownloadManager) c.getSystemService(Context.DOWNLOAD_SERVICE);
        if (dm == null) return -1;
        try {
            return dm.enqueue(r);
        } catch (Exception e) {
            return -1;
        }
    }

    /** {状态, 百分比, 已下载, 总大小}。查不到时按失败处理，让界面能提示重试。 */
    static long[] progress(Context c, long id) {
        DownloadManager dm = (DownloadManager) c.getSystemService(Context.DOWNLOAD_SERVICE);
        Cursor cur = null;
        try {
            cur = dm.query(new DownloadManager.Query().setFilterById(id));
            if (cur != null && cur.moveToNext()) {
                long st = cur.getLong(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                long got = cur.getLong(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                long total = cur.getLong(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                int pct = total > 0 ? (int) (got * 100 / total) : 0;
                return new long[]{st, pct, got, total};
            }
        } catch (Exception ignored) {
        } finally {
            if (cur != null) cur.close();
        }
        return new long[]{DownloadManager.STATUS_FAILED, 0, 0, 0};
    }

    static boolean done(long[] p) {
        return p[0] == DownloadManager.STATUS_SUCCESSFUL;
    }

    static boolean failed(long[] p) {
        return p[0] == DownloadManager.STATUS_FAILED;
    }

    /**
     * 拉起安装器。Android 8+ 没给「安装未知应用」就直接跳设置页，
     * 不抛 ActivityNotFoundException 给用户看。
     */
    static boolean install(Context c, long id) {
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
        try {
            DownloadManager dm = (DownloadManager) c.getSystemService(Context.DOWNLOAD_SERVICE);
            Uri uri = dm.getUriForDownloadedFile(id);
            if (uri == null) return false;
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            c.startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ================= 分片下载 =================
    /**
     * 为什么要有这一套：Workers 静态资源单文件上限 25 MiB，带 libwebrtc 的包 30 MB 根本塞不进
     * 自己的域名，只能挂在 GitHub Release 上下——国内拉 GitHub 又慢又不稳。
     * 所以把同一个 apk 切几片放回 /dl/ 下，客户端下齐了再拼回一个整包。
     *
     * 拼接后的文件在应用缓存目录里，没有 content:// 授权，DownloadManager 那套
     * ACTION_VIEW 用不上，改走 PackageInstaller 会话安装（顺带能校验包名）。
     */
    static final class Chunk {
        static volatile int pct = -1;        // -1 没开始或失败；0..99 下载中；100 完成
        static volatile String err = "";
        static volatile java.io.File apk;
        static volatile Thread worker;
    }

    static boolean hasParts(Map<String, Object> m) {
        java.util.List<Object> ps = Json.arr(m == null ? null : m.get("parts"));
        return ps != null && ps.size() > 0;
    }

    /** 逐片下载 + 拼接 + 校验，全在后台线程；进度塞进 Chunk 让界面轮询。 */
    static void downloadParts(final Context c, final Map<String, Object> m) {
        if (Chunk.worker != null && Chunk.worker.isAlive()) return;
        Chunk.pct = 0;
        Chunk.err = "";
        Chunk.apk = null;
        final java.util.List<Object> parts = Json.arr(m.get("parts"));
        final long total = Json.num(m.get("size"), 0);
        final String wantSha = Json.str(m.get("sha256"), "");
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                java.io.File dir = new java.io.File(c.getCacheDir(), "upd");
                java.io.File out = new java.io.File(dir, "yaonet.apk");
                java.io.FileOutputStream fo = null;
                try {
                    dir.mkdirs();
                    java.io.File[] old = dir.listFiles();
                    if (old != null) for (java.io.File f : old) f.delete();   // 上一轮残片
                    fo = new java.io.FileOutputStream(out);
                    long gotAll = 0;
                    for (int i = 0; i < parts.size(); i++) {
                        Map<String, Object> p = ImApi.asMap(parts.get(i));
                        if (p == null) throw new IllegalStateException("分片信息不完整");
                        String u = Json.str(p.get("url"), "");
                        if (u.startsWith("/")) u = ImApi.IM_BASE + u;
                        if (u.isEmpty()) throw new IllegalStateException("分片缺地址");
                        gotAll = fetchPart(u, fo, gotAll, total);
                    }
                    fo.flush();
                    fo.close();
                    fo = null;
                    if (!wantSha.isEmpty()) {
                        String got = sha256(out);
                        if (!got.equalsIgnoreCase(wantSha)) throw new IllegalStateException("校验不一致");
                    }
                    Chunk.apk = out;
                    Chunk.pct = 100;
                } catch (Exception e) {
                    Chunk.pct = -1;
                    String msg = e.getMessage();
                    Chunk.err = (msg == null || msg.isEmpty()) ? "下载失败" : msg;
                    try {
                        if (fo != null) fo.close();
                    } catch (Exception ignored) {
                    }
                    if (out.exists()) out.delete();
                }
            }
        });
        Chunk.worker = t;
        t.start();
    }

    /** 拉一片并接着往同一个输出流写；返回累计字节数（用来算总进度）。 */
    private static long fetchPart(String url, java.io.FileOutputStream fo, long gotAll, long total)
            throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "YaonetChat");
        int code = c.getResponseCode();
        if (code < 200 || code >= 300) throw new IllegalStateException("HTTP " + code);
        java.io.InputStream in = c.getInputStream();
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
