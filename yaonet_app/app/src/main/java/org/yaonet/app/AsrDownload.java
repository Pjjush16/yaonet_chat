package org.yaonet.app;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 语音模型下载与校验。
 *
 * 主路径是**流式模型**（streaming zipformer small bilingual zh-en int8，
 * 四个文件约 48MB）：
 * 边走边出字，sherpa-onnx 的 OnlineRecognizer 吃它。文件放在下载站
 * （GitHub Pages），不占 Worker 的调用额度，也不受 25MiB 单文件上限约束。
 *
 * 兜底是老的整段模型（paraformer-zh-small int8，81MB，Worker 上分片拼回来）：
 * 只在「流式模型没下、但老的还在」时用，由 SherpaAsr 的离线分支消费。
 */
public final class AsrDownload {

    /** 下载站：静态资源走 Pages，别让下载烧 Worker 配额。 */
    static final String BASE = "https://download.chat.yaonet.de5.net";

    /**
     * 流式模型的四个文件（sherpa-onnx 官方 streaming zipformer small
     * bilingual zh-en 2023-02-16 mobile int8，Apache-2.0）。中文英文混着说都能认。
     * 文件名在站点上是固定的，官方那串 epoch 名字在打包时已经改成这几个。
     */
    static final String[] PATHS = {
            "/asr/encoder.int8.onnx",
            "/asr/decoder.onnx",
            "/asr/joiner.int8.onnx",
            "/asr/tokens.txt",
    };

    static final long[] SIZES = {
            33028115L, 13877276L, 3228485L, 56317L,
    };

    // ---------------- 兜底：老的整段模型 ----------------

    static final String OFF_BASE = "https://chat.yaonet.de5.net";
    static final String[] OPATHS = {
            "/models/paraformer/model.int8.onnx",
            "/models/paraformer/tokens.txt",
    };
    static final long[] OSIZES = {
            81828675L, 75352L,
    };

    /** 0.9.x 那套 WebView 引擎留下的文件，升级后已经没人读，顺手清掉，别白占 43MB。 */
    static final String[] LEGACY = {
            "config.json", "preprocessor_config.json", "generation_config.json",
            "tokenizer_config.json", "tokenizer.json",
            "encoder_model_int8.onnx", "decoder_model_merged_int8.onnx",
    };

    static void clearLegacy(Context c) {
        for (String n : LEGACY) {
            File f = new File(offDir(c), n);
            if (f.isFile()) f.delete();
            File part = new File(f.getAbsolutePath() + ".part");
            if (part.isFile()) part.delete();
        }
    }

    public interface Progress {
        /** done/total 是本轮总字节；index 是当前第几个文件（0 起），name 是文件名。 */
        void onTick(long done, long total, int index, String name);

        /** 每个文件开始前回调一次，界面可以先把「正在下 xxx」显示出来。 */
        void onFile(int index, String name, long size);
    }

    private AsrDownload() {
    }

    /** 流式模型的落地目录（主路径）。 */
    static File dir(Context c) {
        File d = new File(c.getFilesDir(), "asr-stream");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    /** 老的整段模型的目录（兜底）。 */
    static File offDir(Context c) {
        File d = new File(c.getFilesDir(), "asr");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    static File offFile(Context c, int i) {
        return new File(offDir(c), name(OPATHS[i]));
    }

    static boolean offlineComplete(Context c) {
        for (int i = 0; i < OPATHS.length; i++) {
            File f = offFile(c, i);
            if (!f.isFile() || f.length() != OSIZES[i]) return false;
        }
        return true;
    }

    static long total() {
        long s = 0;
        for (long x : SIZES) s += x;
        return s;
    }

    static String name(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    static File fileFor(Context c, String path) {
        return new File(dir(c), name(path));
    }

    /** 某个文件是否已完整（严格按字节数）。 */
    static boolean fileOk(Context c, int i) {
        File f = fileFor(c, PATHS[i]);
        return f.isFile() && f.length() == SIZES[i];
    }

    static long localBytes(Context c) {
        long sum = 0;
        for (int i = 0; i < PATHS.length; i++) if (fileOk(c, i)) sum += SIZES[i];
        return sum;
    }

    /** 已完整下载的文件个数。 */
    static int okCount(Context c) {
        int n = 0;
        for (int i = 0; i < PATHS.length; i++) if (fileOk(c, i)) n++;
        return n;
    }

    static boolean complete(Context c) {
        return okCount(c) == PATHS.length;
    }

    static void clear(Context c) {
        for (String p : PATHS) {
            File f = fileFor(c, p);
            if (f.isFile()) f.delete();
            File part = new File(f.getAbsolutePath() + ".part");
            if (part.isFile()) part.delete();
        }
    }

    /** 清掉所有 .part 残留（上次中断留下的半截文件，字节数永远对不上，必须先删）。 */
    static int clearParts(Context c) {
        int n = 0;
        for (String p : PATHS) {
            File part = new File(fileFor(c, p).getAbsolutePath() + ".part");
            if (part.isFile() && part.delete()) n++;
        }
        return n;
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
    static void download(Context c, Progress p) throws Exception {
        clearParts(c);           // 半截文件先清掉，否则大小校验必然失败
        long done = 0;
        for (int i = 0; i < PATHS.length; i++) {
            String nm = name(PATHS[i]);
            if (fileOk(c, i)) {
                done += SIZES[i];
                p.onTick(done, total(), i, nm);
                continue;
            }
            p.onFile(i, nm, SIZES[i]);
            Exception last = null;
            boolean ok = false;
            for (int attempt = 1; attempt <= 3 && !ok; attempt++) {
                try {
                    one(c, i, nm, done, p);
                    ok = true;
                } catch (Exception e) {
                    last = e;
                    clearParts(c);
                    if (attempt < 3) Thread.sleep(900L * attempt);
                }
            }
            if (!ok) {
                throw new IllegalStateException(
                        "第 " + (i + 1) + "/" + PATHS.length + " 个文件失败（" + nm + "）："
                                + (last == null ? "未知原因" : last.getMessage()), last);
            }
            done += SIZES[i];
            p.onTick(done, total(), i, nm);
        }
    }

    private static void one(Context c, int i, String nm, long base, Progress p) throws Exception {
        oneAt(BASE, PATHS[i], fileFor(c, PATHS[i]), base, total(), i, nm, p);
    }

    private static void oneAt(String urlBase, String path, File f, long base, long totalSize,
                              int index, String nm, Progress p) throws Exception {
        File tmp = new File(f.getAbsolutePath() + ".part");
        HttpURLConnection cn = (HttpURLConnection) new URL(urlBase + path).openConnection();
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
            try {
                while ((r = in.read(buf)) > 0) {
                    out.write(buf, 0, r);
                    got += r;
                    long now = System.currentTimeMillis();
                    if (now - last > 180) {
                        last = now;
                        p.onTick(base + got, totalSize, index, nm);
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
            long expect = -1;
            for (int k = 0; k < PATHS.length; k++) if (PATHS[k].equals(path)) expect = SIZES[k];
            if (expect > 0 && got != expect) {
                tmp.delete();
                throw new IllegalStateException("大小不对（下到 " + got + "，应为 " + expect + "）");
            }
            if (f.isFile() && !f.delete()) throw new IllegalStateException("旧文件删不掉");
            if (!tmp.renameTo(f)) throw new IllegalStateException("写盘失败");
        } finally {
            cn.disconnect();
        }
    }

    /** 给我页「语音识别资源」下面那行诊断用：逐文件列有没有、多大。 */
    static String diag(Context c) {
        StringBuilder b = new StringBuilder();
        b.append("目录：").append(dir(c).getAbsolutePath()).append('\n');
        for (int i = 0; i < PATHS.length; i++) {
            File f = fileFor(c, PATHS[i]);
            File part = new File(f.getAbsolutePath() + ".part");
            b.append(i + 1).append(". ").append(name(PATHS[i])).append(' ');
            if (fileOk(c, i)) {
                b.append("✓ ").append(human(SIZES[i]));
            } else if (f.isFile()) {
                b.append("✗ 大小 ").append(f.length()).append("，应为 ").append(SIZES[i]);
            } else {
                b.append("✗ 缺");
                if (part.isFile()) b.append("（有半截 ").append(human(part.length())).append("）");
            }
            b.append('\n');
        }
        return b.toString();
    }
}
