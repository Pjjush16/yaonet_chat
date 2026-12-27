package org.yaonet.app;

import android.app.DownloadManager;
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
}
