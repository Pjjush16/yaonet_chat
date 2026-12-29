package org.yaonet.app;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

import org.json.JSONObject;

/**
 * 语音模型的下载与校验。
 *
 * 模型清单在 {@link AsrModel}，这里只管三件事：算目录、校验字节数、下载。
 * 文件放下载站（GitHub Pages /asr/<id>/），不占 Worker 的调用额度，
 * 也不受 25MiB 单文件上限约束。
 */
public final class AsrDownload {

    /**
     * 语音模型全在 Cloudflare Pages 上（项目 yaonet-asr）。
     *
     * 为什么分片：CF Pages 单文件上限 25MiB，而 TinyASR 每个语言包 30–38MiB、
     * Whisper 的 decoder 89.9MiB，整块传不上去。所以每个文件切成 20MiB 一片，
     * 旁边放一份 <文件名>.json 说清总长、片数、sha256，客户端按片拉、拼回原文件再校验。
     */
    /**
     * 模型存在 Cloudflare Pages 上（1.5GB，单文件切 20MB 片），
     * 但客户端只认自己域：chat.yaonet.de5.net/asr/* 由 IM Worker 透传到 Pages。
     * 这样换存储后端不用再发一版 App，也不把 pages.dev 暴露在抓包里。
     */
    static final String BASE = "https://chat.yaonet.de5.net";

    /** App 自身的更新（latest.json / apk）还留在 GitHub Pages，跟模型分开。 */
    static final String APP_BASE = "https://download.chat.yaonet.de5.net";

    public interface Progress {
        /** done/total 是本轮总字节；index 是当前第几个文件（0 起），name 是文件名。 */
        void onTick(long done, long total, int index, String name);

        /** 每个文件开始前回调一次，界面可以先把「正在下 xxx」显示出来。 */
        void onFile(int index, String name, long size);
    }

    private AsrDownload() {
    }

    static AsrModel active(Context c) {
        return AsrModel.sel(c);
    }

    /** 某个模型的落地目录：files/asr/<id>/。 */
    static File dir(Context c, AsrModel m) {
        File d = new File(c.getFilesDir(), "asr/" + m.id);
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    static File dir(Context c) {
        return dir(c, active(c));
    }

    /** 落地文件：gz 包解压后的名字（zh.tzf.gz → zh.tzf）。 */
    static File fileFor(Context c, AsrModel m, int i) {
        return new File(dir(c, m), m.landName(i));
    }

    static File fileFor(Context c, int i) {
        AsrModel m = active(c);
        return fileFor(c, m, i);
    }

    static boolean fileOk(Context c, AsrModel m, int i) {
        File f = fileFor(c, m, i);
        return f.isFile() && f.length() == m.landSize(i);
    }

    static boolean fileOk(Context c, int i) {
        return fileOk(c, active(c), i);
    }

    static int okCount(Context c, AsrModel m) {
        int n = 0;
        for (int i = 0; i < m.files.length; i++) if (fileOk(c, m, i)) n++;
        return n;
    }

    static int okCount(Context c) {
        return okCount(c, active(c));
    }

    static boolean complete(Context c, AsrModel m) {
        return okCount(c, m) == m.files.length;
    }

    static boolean complete(Context c) {
        return complete(c, active(c));
    }

    static long localBytes(Context c, AsrModel m) {
        long sum = 0;
        for (int i = 0; i < m.files.length; i++) if (fileOk(c, m, i)) sum += m.sizes[i];
        return sum;
    }

    /** 磁盘上实际占的字节（gz 包落地是展开后的，比下载的大）。 */
    static long diskBytes(Context c, AsrModel m) {
        long sum = 0;
        for (int i = 0; i < m.files.length; i++) {
            File f = fileFor(c, m, i);
            if (f.isFile()) sum += f.length();
        }
        return sum;
    }

    static long localBytes(Context c) {
        return localBytes(c, active(c));
    }

    static void clear(Context c, AsrModel m) {
        for (int i = 0; i < m.files.length; i++) {
            File f = fileFor(c, m, i);
            if (f.isFile()) f.delete();
            File part = new File(f.getAbsolutePath() + ".part");
            if (part.isFile()) part.delete();
            File unz = new File(f.getAbsolutePath() + ".unz");
            if (unz.isFile()) unz.delete();
        }
    }

    static void clear(Context c) {
        clear(c, active(c));
    }

    /** 清掉 .part 残留（上次中断留下的半截文件，字节数永远对不上，必须先删）。 */
    static int clearParts(Context c, AsrModel m) {
        int n = 0;
        for (int i = 0; i < m.files.length; i++) {
            String base = fileFor(c, m, i).getAbsolutePath();
            File part = new File(base + ".part");
            if (part.isFile() && part.delete()) n++;
            File unz = new File(base + ".unz");
            if (unz.isFile() && unz.delete()) n++;
        }
        return n;
    }

    static int clearParts(Context c) {
        return clearParts(c, active(c));
    }

    /**
     * 老版本把四个文件平铺在 files/asr/ 下（没有按模型分目录），
     * 现在每个模型一个子目录，平铺的那批已经没人读了，顺手清掉省 25MB。
     */
    static void clearFlatLegacy(Context c) {
        String[] names = {
                "encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt",
                "encoder.int8.onnx.part", "decoder.onnx.part",
                "joiner.int8.onnx.part", "tokens.txt.part",
                "model.int8.onnx", "model.int8.onnx.part",
                // 0.9.x 那套 WebView 引擎留下的文件，升级后已经没人读，别白占 43MB
                "config.json", "preprocessor_config.json", "generation_config.json",
                "tokenizer_config.json", "tokenizer.json",
                "encoder_model_int8.onnx", "decoder_model_merged_int8.onnx",
        };
        File d = new File(c.getFilesDir(), "asr");
        for (String n : names) {
            File f = new File(d, n);
            if (f.isFile()) f.delete();
        }
    }

    static String human(long b) {
        if (b <= 0) return "0 B";
        if (b < 1024 * 1024) return String.format(java.util.Locale.CHINA, "%.1f KB", b / 1024f);
        return String.format(java.util.Locale.CHINA, "%.1f MB", b / 1048576f);
    }

    /**
     * 阻塞式下载，调用方自己放到后台线程；进度回调也在后台线程。
     * 每个文件最多尝试 3 次（网络抖动不必让整轮重来），失败的原因原样抛出。
     */
    static void download(Context c, AsrModel m, Progress p) throws Exception {
        clearParts(c, m);
        long total = m.total();
        long done = 0;
        for (int i = 0; i < m.files.length; i++) {
            String nm = m.files[i];
            if (fileOk(c, m, i)) {
                done += m.sizes[i];
                p.onTick(done, total, i, nm);
                continue;
            }
            p.onFile(i, nm, m.sizes[i]);
            Exception last = null;
            boolean ok = false;
            for (int attempt = 1; attempt <= 3 && !ok; attempt++) {
                try {
                    one(c, m, i, done, p);
                    ok = true;
                } catch (Exception e) {
                    last = e;
                    clearParts(c, m);
                    if (attempt < 3) Thread.sleep(900L * attempt);
                }
            }
            if (!ok) {
                throw new IllegalStateException(
                        "第 " + (i + 1) + "/" + m.files.length + " 个文件失败（" + nm + "）："
                                + (last == null ? "未知原因" : last.getMessage()), last);
            }
            done += m.sizes[i];
            p.onTick(done, total, i, nm);
        }
    }

    private static void one(Context c, AsrModel m, int i, long base, Progress p) throws Exception {
        String nm = m.files[i];
        File f = fileFor(c, m, i);
        File tmp = new File(f.getAbsolutePath() + ".part");
        long got = fetch(m.id, nm, f, p, base, m.total(), i);
        if (got != m.sizes[i]) {
            tmp.delete();
            throw new IllegalStateException("大小不对（下到 " + got + "，应为 " + m.sizes[i] + "）");
        }
        // TinyASR 的语言包是 .tzf.gz：下完先解压，校验展开后的字节数再落地
        if (m.gz && nm.endsWith(".gz")) {
            File unz = new File(f.getAbsolutePath() + ".unz");
            long outLen = gunzip(tmp, unz);
            tmp.delete();
            if (outLen != m.landSize(i)) {
                unz.delete();
                throw new IllegalStateException("解压后大小不对（" + outLen + "，应为 " + m.landSize(i) + "）");
            }
            if (f.isFile() && !f.delete()) throw new IllegalStateException("旧文件删不掉");
            if (!unz.renameTo(f)) throw new IllegalStateException("写盘失败");
            return;
        }
        if (f.isFile() && !f.delete()) throw new IllegalStateException("旧文件删不掉");
        if (!tmp.renameTo(f)) throw new IllegalStateException("写盘失败");
    }

    /**
     * 把一个文件（可能是分片的）拉到 dest。
     *
     * 先要 <name>.json：有就按片拉，没有就退回单文件（老下载站上那些没切片的小文件）。
     * 分片一次一片写进同一个 .part，拼完再统一校验总长 —— 中途断了就是一个 .part，
     * 下次重来时会被 clearParts 清掉重下，不会把半截当完整文件用。
     */
    static long fetch(String dirId, String name, File dest, Progress p,
                      long base, long total, int index) throws Exception {
        // 手机网络一句话断三次是常态，一断就废掉整个 40MB 太亏：整文件重试三次。
        // Cloudflare 边缘偶尔会把上一版部署的旧响应缓存几分钟，重试时带个参数换 key。
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return fetchOnce(dirId, name, dest, p, base, total, index, attempt);
            } catch (Exception e) {
                last = e;
                new File(dest.getAbsolutePath() + ".part").delete();
                if (attempt < 2) Thread.sleep(600L * (attempt + 1));
            }
        }
        throw last != null ? last : new IllegalStateException("下载失败");
    }

    private static long fetchOnce(String dirId, String name, File dest, Progress p,
                                  long base, long total, int index, int attempt) throws Exception {
        File part = new File(dest.getAbsolutePath() + ".part");
        String q = attempt == 0 ? "" : "?t=" + attempt;
        JSONObject meta = manifest(dirId, name);
        long wrote = 0;
        long expected = -1;
        int parts = 1;
        if (meta != null) {
            expected = meta.optLong("size", -1);
            parts = Math.max(1, meta.optInt("parts", 1));
        }
        FileOutputStream out = new FileOutputStream(part, false);
        try {
            if (meta != null) {
                for (int k = 0; k < parts; k++) {
                    String url = BASE + "/asr/" + dirId + "/" + name + String.format(java.util.Locale.US, ".p%03d", k) + q;
                    wrote += copy(url, out, p, base, total, index, wrote);
                }
            } else {
                wrote += copy(BASE + "/asr/" + dirId + "/" + name + q, out, p, base, total, index, 0);
            }
        } finally {
            try {
                out.close();
            } catch (Exception ignored) {
            }
        }
        if (expected > 0 && wrote != expected) {
            part.delete();
            throw new IllegalStateException("分片拼完大小不对（" + wrote + "，应为 " + expected + "）");
        }
        return wrote;
    }

    /** 读 <file>.json 清单；404 表示这个文件没切片，返回 null 让调用方走整文件。 */
    static JSONObject manifest(String dirId, String name) {
        for (int i = 0; i < 2; i++) {
            JSONObject j = manifestOnce(dirId, name, i);
            if (j != null) return j;
        }
        return null;
    }

    private static JSONObject manifestOnce(String dirId, String name, int attempt) {
        HttpURLConnection cn = null;
        try {
            cn = (HttpURLConnection) new URL(BASE + "/asr/" + dirId + "/" + name + ".json"
                    + (attempt == 0 ? "" : "?t=" + attempt)).openConnection();
            cn.setConnectTimeout(15000);
            cn.setReadTimeout(20000);
            cn.setInstanceFollowRedirects(true);
            cn.setRequestProperty("User-Agent", "YAONETChat/Android ASR downloader");
            if (cn.getResponseCode() != 200) return null;
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            InputStream in = cn.getInputStream();
            byte[] b = new byte[4096];
            int r;
            while ((r = in.read(b)) > 0) bo.write(b, 0, r);
            in.close();
            return new JSONObject(bo.toString("UTF-8"));
        } catch (Throwable e) {
            return null;
        } finally {
            if (cn != null) cn.disconnect();
        }
    }

    /** 拉一个 URL 追加写进 out，边写边报进度，返回这段的字节数。 */
    private static long copy(String url, FileOutputStream out, Progress p,
                             long base, long total, int index, long already) throws Exception {
        HttpURLConnection cn = (HttpURLConnection) new URL(url).openConnection();
        try {
            cn.setConnectTimeout(20000);
            cn.setReadTimeout(90000);
            cn.setInstanceFollowRedirects(true);
            cn.setRequestProperty("Accept-Encoding", "identity");
            cn.setRequestProperty("User-Agent", "YAONETChat/Android ASR downloader");
            int code = cn.getResponseCode();
            if (code / 100 != 2) throw new IllegalStateException("HTTP " + code + "：" + url);
            InputStream in = cn.getInputStream();
            byte[] buf = new byte[131072];
            long got = 0, last = 0;
            int r;
            try {
                while ((r = in.read(buf)) > 0) {
                    out.write(buf, 0, r);
                    got += r;
                    long now = System.currentTimeMillis();
                    if (now - last > 180) {
                        last = now;
                        p.onTick(base + already + got, total, index, url.substring(url.lastIndexOf('/') + 1));
                    }
                }
            } finally {
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
            return got;
        } finally {
            cn.disconnect();
        }
    }

    /** 解压工具：返回解出来的字节数。 */
    static long gunzip(File in, File out) throws Exception {
        java.util.zip.GZIPInputStream gz = new java.util.zip.GZIPInputStream(
                new java.io.FileInputStream(in), 65536);
        FileOutputStream fo = new FileOutputStream(out);
        long n = 0;
        try {
            byte[] buf = new byte[65536];
            int r;
            while ((r = gz.read(buf)) > 0) {
                fo.write(buf, 0, r);
                n += r;
            }
        } finally {
            try {
                fo.close();
            } catch (Exception ignored) {
            }
            try {
                gz.close();
            } catch (Exception ignored) {
            }
        }
        return n;
    }

    /** 给我页「语音识别」下面那段诊断用：逐文件列有没有、多大。 */
    static String diag(Context c, AsrModel m) {
        StringBuilder b = new StringBuilder();
        b.append(m.name).append("  ").append(m.kind).append('\n');
        b.append("目录：").append(dir(c, m).getAbsolutePath()).append('\n');
        for (int i = 0; i < m.files.length; i++) {
            File f = fileFor(c, m, i);
            File part = new File(f.getAbsolutePath() + ".part");
            b.append(i + 1).append(". ").append(m.landName(i)).append(' ');
            if (fileOk(c, m, i)) {
                b.append("✓ ").append(human(m.landSize(i)));
            } else if (f.isFile()) {
                b.append("✗ 大小 ").append(f.length()).append("，应为 ").append(m.landSize(i));
            } else {
                b.append("✗ 缺");
                if (part.isFile()) b.append("（有半截 ").append(human(part.length())).append("）");
            }
            b.append('\n');
        }
        return b.toString();
    }

    static String diag(Context c) {
        return diag(c, active(c));
    }
}
