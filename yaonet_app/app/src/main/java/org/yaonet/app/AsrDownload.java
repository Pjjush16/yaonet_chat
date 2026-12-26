package org.yaonet.app;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 网页「下载中心」的安卓等价物：把 whisper-tiny 那 7 个文件真下到本机（files/asr/），
 * 逐个校验字节数。转写引擎还没接，但下载、进度、删除、离线校验都是真的。
 */
public final class AsrDownload {

    static final String BASE = "https://chat.yaonet.de5.net";

    /** 与 web/index.html 的 DL_FILES 一一对应，顺序、字节数都照抄。 */
    static final String[] PATHS = {
            "/models/whisper-tiny/config.json",
            "/models/whisper-tiny/preprocessor_config.json",
            "/models/whisper-tiny/generation_config.json",
            "/models/whisper-tiny/tokenizer_config.json",
            "/models/whisper-tiny/tokenizer.json",
            "/models/whisper-tiny/onnx/encoder_model_int8.onnx",
            "/models/whisper-tiny/onnx/decoder_model_merged_int8.onnx",
    };

    static final long[] SIZES = {
            2243L, 339L, 3772L, 282683L, 2480466L, 11726462L, 30719241L,
    };

    public interface Progress {
        void onTick(long done, long total);
    }

    private AsrDownload() {
    }

    static File dir(Context c) {
        File d = new File(c.getFilesDir(), "asr");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    static long total() {
        long s = 0;
        for (long x : SIZES) s += x;
        return s;
    }

    static long localBytes(Context c) {
        long sum = 0;
        for (int i = 0; i < PATHS.length; i++) {
            File f = fileFor(c, PATHS[i]);
            if (f.isFile() && f.length() == SIZES[i]) sum += SIZES[i];
        }
        return sum;
    }

    static boolean complete(Context c) {
        return localBytes(c) >= total();
    }

    static void clear(Context c) {
        for (String p : PATHS) {
            File f = fileFor(c, p);
            if (f.isFile()) f.delete();
            File part = new File(f.getAbsolutePath() + ".part");
            if (part.isFile()) part.delete();
        }
    }

    static String human(long b) {
        if (b <= 0) return "0 B";
        if (b < 1024 * 1024) return String.format(java.util.Locale.CHINA, "%.1f KB", b / 1024f);
        return String.format(java.util.Locale.CHINA, "%.1f MB", b / 1048576f);
    }

    /** 阻塞式下载，调用方自己放到后台线程；进度回调也在后台线程。 */
    static void download(Context c, Progress p) throws Exception {
        long done = 0;
        for (int i = 0; i < PATHS.length; i++) {
            File f = fileFor(c, PATHS[i]);
            if (f.isFile() && f.length() == SIZES[i]) {
                done += SIZES[i];
                p.onTick(done, total());
                continue;
            }
            File tmp = new File(f.getAbsolutePath() + ".part");
            HttpURLConnection cn = (HttpURLConnection) new URL(BASE + PATHS[i]).openConnection();
            cn.setConnectTimeout(20000);
            cn.setReadTimeout(60000);
            cn.setRequestProperty("Accept-Encoding", "identity");
            int code = cn.getResponseCode();
            if (code / 100 != 2) {
                cn.disconnect();
                throw new IllegalStateException("下载失败 HTTP " + code + "：" + name(PATHS[i]));
            }
            InputStream in = cn.getInputStream();
            FileOutputStream out = new FileOutputStream(tmp);
            byte[] buf = new byte[65536];
            long got = 0;
            long last = 0;
            int r;
            try {
                while ((r = in.read(buf)) > 0) {
                    out.write(buf, 0, r);
                    got += r;
                    long now = System.currentTimeMillis();
                    if (now - last > 180) {
                        last = now;
                        p.onTick(done + got, total());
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
                cn.disconnect();
            }
            if (got != SIZES[i]) {
                tmp.delete();
                throw new IllegalStateException("大小不对（" + got + "/" + SIZES[i] + "）：" + name(PATHS[i]));
            }
            if (f.isFile()) f.delete();
            if (!tmp.renameTo(f)) throw new IllegalStateException("写盘失败：" + name(PATHS[i]));
            done += got;
            p.onTick(done, total());
        }
    }

    private static String name(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static File fileFor(Context c, String path) {
        return new File(dir(c), name(path));
    }
}
