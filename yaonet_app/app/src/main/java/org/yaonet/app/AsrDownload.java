package org.yaonet.app;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 语音模型的下载与校验。
 *
 * 模型清单在 {@link AsrModel}，这里只管三件事：算目录、校验字节数、下载。
 * 文件放下载站（GitHub Pages /asr/<id>/），不占 Worker 的调用额度，
 * 也不受 25MiB 单文件上限约束。
 */
public final class AsrDownload {

    /** 下载站：静态资源走 Pages，别让下载烧 Worker 配额。 */
    static final String BASE = "https://download.chat.yaonet.de5.net";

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

    static File fileFor(Context c, AsrModel m, int i) {
        return new File(dir(c, m), m.files[i]);
    }

    static File fileFor(Context c, int i) {
        AsrModel m = active(c);
        return fileFor(c, m, i);
    }

    static boolean fileOk(Context c, AsrModel m, int i) {
        File f = fileFor(c, m, i);
        return f.isFile() && f.length() == m.sizes[i];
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

    static long localBytes(Context c) {
        return localBytes(c, active(c));
    }

    static void clear(Context c, AsrModel m) {
        for (int i = 0; i < m.files.length; i++) {
            File f = fileFor(c, m, i);
            if (f.isFile()) f.delete();
            File part = new File(f.getAbsolutePath() + ".part");
            if (part.isFile()) part.delete();
        }
    }

    static void clear(Context c) {
        clear(c, active(c));
    }

    /** 清掉 .part 残留（上次中断留下的半截文件，字节数永远对不上，必须先删）。 */
    static int clearParts(Context c, AsrModel m) {
        int n = 0;
        for (int i = 0; i < m.files.length; i++) {
            File part = new File(fileFor(c, m, i).getAbsolutePath() + ".part");
            if (part.isFile() && part.delete()) n++;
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
        String url = BASE + "/asr/" + m.id + "/" + nm;
        HttpURLConnection cn = (HttpURLConnection) new URL(url).openConnection();
        try {
            cn.setConnectTimeout(20000);
            cn.setReadTimeout(60000);
            cn.setInstanceFollowRedirects(true);
            cn.setRequestProperty("Accept-Encoding", "identity");
            cn.setRequestProperty("User-Agent", "YAONETChat/Android ASR downloader");
            int code = cn.getResponseCode();
            if (code / 100 != 2) {
                throw new IllegalStateException("HTTP " + code);
            }
            InputStream in = cn.getInputStream();
            FileOutputStream out = new FileOutputStream(tmp);
            byte[] buf = new byte[65536];
            long got = 0, last = 0;
            int r;
            long totalSize = m.total();
            try {
                while ((r = in.read(buf)) > 0) {
                    out.write(buf, 0, r);
                    got += r;
                    long now = System.currentTimeMillis();
                    if (now - last > 180) {
                        last = now;
                        p.onTick(base + got, totalSize, i, nm);
                    }
                }
            } finally {
                try {
                    out.close();
                } catch (Exception ignored) {
                }
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
            if (got != m.sizes[i]) {
                tmp.delete();
                throw new IllegalStateException("大小不对（下到 " + got + "，应为 " + m.sizes[i] + "）");
            }
            if (f.isFile() && !f.delete()) throw new IllegalStateException("旧文件删不掉");
            if (!tmp.renameTo(f)) throw new IllegalStateException("写盘失败");
        } finally {
            cn.disconnect();
        }
    }

    /** 给我页「语音识别」下面那段诊断用：逐文件列有没有、多大。 */
    static String diag(Context c, AsrModel m) {
        StringBuilder b = new StringBuilder();
        b.append(m.name).append("  ").append(m.kind).append('\n');
        b.append("目录：").append(dir(c, m).getAbsolutePath()).append('\n');
        for (int i = 0; i < m.files.length; i++) {
            File f = fileFor(c, m, i);
            File part = new File(f.getAbsolutePath() + ".part");
            b.append(i + 1).append(". ").append(m.files[i]).append(' ');
            if (fileOk(c, m, i)) {
                b.append("✓ ").append(human(m.sizes[i]));
            } else if (f.isFile()) {
                b.append("✗ 大小 ").append(f.length()).append("，应为 ").append(m.sizes[i]);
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
