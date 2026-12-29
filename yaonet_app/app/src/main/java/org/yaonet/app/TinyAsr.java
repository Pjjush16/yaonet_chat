package org.yaonet.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Telegram 2026-12 开源的 TinyASR（Rust，int4，GPL-3.0）的安卓封装。
 *
 * 跟 sherpa-onnx 那几套不一样的地方：
 * · 模型是自有 .tzf 格式，走我们自己的 JNI 桥（cpp/tinyasr_jni.c → libyaotinyasr.so）；
 * · 真流式：边说边吐 partial，一句话说完（或停顿够长）就 commit；
 * · push/finish 返回的是事件数组：commit 追加、partial 替换上次、eou 只是个停顿标记。
 *
 * 这里只维护「已 commit 的全文 + 当前 partial」这两段字符串，界面拿到的永远是完整句。
 */
final class TinyAsr {

    interface Cb {
        void onPartial(String text);

        void onText(String text);

        void onErr(String msg);
    }

    /** VAD 是跟模型分开下载的（所有语言包共用一份 1.9MB）。 */
    private static final String VAD_NAME = "silero_vad.onnx";
    private static final long VAD_GZ_SIZE = 1936861L;
    private static final long VAD_RAW_SIZE = 2204103L;

    private static Boolean libOk = null;
    private static String libErr = "";

    static boolean available() {
        if (libOk == null) {
            try {
                System.loadLibrary("yaotinyasr");
                version();   // 顺手验一下符号真在
                libOk = Boolean.TRUE;
            } catch (Throwable e) {
                libOk = Boolean.FALSE;
                libErr = e.getClass().getSimpleName() + "：" + String.valueOf(e.getMessage());
            }
        }
        return libOk;
    }

    static String libErr() {
        return libErr;
    }

    private static native String version();

    private static native long open0(String asr, String vad, int threads);

    private static native boolean loaded(long h);

    private static native String lastErr(long h);

    private static native String langs(long h);

    private static native boolean setPara0(long h, String tpar);

    private static native boolean sessionStart0(long h, String lang);

    private static native String push(long h, float[] pcm, int n);

    private static native String finish0(long h);

    private static native void sessionStop0(long h);

    private static native void close0(long h);

    // ---------------- 实例 ----------------

    private final Context app;
    private final Cb cb;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tinyasr");
        t.setDaemon(true);
        return t;
    });

    private long h = 0;
    private volatile boolean live = false;
    private String langCode = "";
    /** 已经 commit 的整句。 */
    private final StringBuilder done = new StringBuilder();
    /** 正在说的那半句（partial 事件，会被下一帧改写，commit 时清掉）。 */
    private final StringBuilder pend = new StringBuilder();
    private final AtomicInteger pending = new AtomicInteger(0);
    private volatile boolean destroyed = false;

    TinyAsr(Context c, Cb cb) {
        this.app = c.getApplicationContext();
        this.cb = cb;
    }

    /** 参数字符串说清为什么用不了，null = 能用。 */
    static String blocker(Context c) {
        if (!available()) return "TinyASR 引擎没装进这个包（" + libErr + "）";
        AsrModel m = AsrModel.byId("tiny");
        if (!AsrDownload.complete(c, m)) {
            return "TinyASR 中文包还没下完（" + AsrDownload.okCount(c, m) + "/" + m.files.length + "）";
        }
        return null;
    }

    /** VAD 跟语言包同目录，缺了就下 1.9MB 那份，解压成 silero_vad.onnx。 */
    private static File vad(Context c) {
        return new File(AsrDownload.dir(c, AsrModel.byId("tiny")), VAD_NAME);
    }

    private static boolean vadOk(Context c) {
        File f = vad(c);
        return f.isFile() && f.length() == VAD_RAW_SIZE;
    }

    private static void ensureVad(Context c) throws Exception {
        if (vadOk(c)) return;
        File dir = AsrDownload.dir(c, AsrModel.byId("tiny"));
        File gz = new File(dir, VAD_NAME + ".gz");
        File part = new File(dir, VAD_NAME + ".part");
        String url = AsrDownload.BASE + "/asr/tiny/" + VAD_NAME + ".gz";
        java.net.HttpURLConnection cn =
                (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        try {
            cn.setConnectTimeout(20000);
            cn.setReadTimeout(60000);
            cn.setInstanceFollowRedirects(true);
            cn.setRequestProperty("Accept-Encoding", "identity");
            cn.setRequestProperty("User-Agent", "YAONETChat/Android ASR downloader");
            int code = cn.getResponseCode();
            if (code / 100 != 2) throw new IllegalStateException("VAD HTTP " + code);
            java.io.InputStream in = cn.getInputStream();
            java.io.FileOutputStream out = new java.io.FileOutputStream(part);
            try {
                byte[] buf = new byte[65536];
                int r;
                while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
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
        } finally {
            cn.disconnect();
        }
        if (part.length() != VAD_GZ_SIZE) {
            part.delete();
            throw new IllegalStateException("VAD 大小不对（" + part.length() + "）");
        }
        if (gz.isFile()) gz.delete();
        if (!part.renameTo(gz)) throw new IllegalStateException("VAD 写盘失败");
        File raw = new File(dir, VAD_NAME);
        long n = AsrDownload.gunzip(gz, raw);
        gz.delete();
        if (n != VAD_RAW_SIZE) {
            raw.delete();
            throw new IllegalStateException("VAD 解压大小不对（" + n + "）");
        }
    }

    /** 预热：进聊天页就把 50MB 的模型读进内存，点话筒时不用干等。 */
    void preload() {
        io.execute(() -> {
            try {
                load();
            } catch (Throwable ignored) {
            }
        });
    }

    private boolean load() {
        if (h != 0) return true;
        AsrModel m = AsrModel.byId("tiny");
        if (!available()) return false;
        if (!AsrDownload.complete(app, m)) return false;
        try {
            ensureVad(app);
        } catch (Throwable e) {
            err("VAD 准备失败：" + e.getMessage());
            return false;
        }
        int cores = Runtime.getRuntime().availableProcessors();
        h = open0(AsrDownload.fileFor(app, m, 0).getAbsolutePath(),
                vad(app).getAbsolutePath(),
                Math.max(1, Math.min(3, cores - 1)));
        if (h == 0) {
            err("TinyASR 句柄没建起来");
            return false;
        }
        if (!loaded(h)) {
            err("模型读不进来：" + lastErr(h));
            return false;
        }
        String ls = langs(h);
        langCode = ls == null || ls.isEmpty() ? "zh" : ls.split(",")[0].trim();
        return true;
    }

    void start() {
        io.execute(() -> {
            try {
                if (!load()) {
                    err("TinyASR 没起来");
                    return;
                }
                synchronized (done) {
                    done.setLength(0);
                    pend.setLength(0);
                }
                if (!sessionStart0(h, langCode)) {
                    err("开不了识别会话：" + lastErr(h));
                    return;
                }
                live = true;
            } catch (Throwable e) {
                err("TinyASR 启动失败：" + e.getMessage());
            }
        });
    }

    void feed(float[] pcm) {
        if (!live || pcm == null || pcm.length == 0) return;
        final float[] buf = new float[pcm.length];
        System.arraycopy(pcm, 0, buf, 0, pcm.length);
        if (pending.incrementAndGet() > 4) {
            pending.decrementAndGet();
            return;   // 解码跟不上就丢帧，宁可少几十毫秒也别让字落后于嘴
        }
        io.execute(() -> {
            try {
                if (!live || h == 0) return;
                String ev = push(h, buf, buf.length);
                if (ev != null) eat(ev, false);
            } catch (Throwable ignored) {
            } finally {
                pending.decrementAndGet();
            }
        });
    }

    void abort() {
        io.execute(() -> {
            live = false;
            synchronized (done) {
                done.setLength(0);
                pend.setLength(0);
            }
            if (h != 0) sessionStop0(h);
        });
    }

    /** 松手：跑完全上下文，把最终整句交出去。 */
    void finish() {
        io.execute(() -> {
            if (!live || h == 0) {
                err("识别没起来");
                return;
            }
            live = false;
            try {
                String ev = finish0(h);
                if (ev != null) eat(ev, true);
                String full = committed();
                sessionStop0(h);
                ui.post(() -> {
                    if (!destroyed) cb.onText(full);
                });
            } catch (Throwable e) {
                err("收尾失败：" + e.getMessage());
            }
        });
    }

    /** 已定 + 正在说，拼成输入框里看到的那一行。 */
    private String text() {
        synchronized (done) {
            String a = done.toString();
            String b = pend.toString();
            if (a.isEmpty()) return b.trim();
            if (b.isEmpty()) return a.trim();
            boolean latinA = isLatinChar(a.charAt(a.length() - 1));
            boolean latinB = !b.isEmpty() && isLatinChar(b.charAt(0));
            return (a + (latinA && latinB ? " " : "") + b).trim();
        }
    }

    /** 已定的部分（松手之后最终交给输入框的就是它）。 */
    private String committed() {
        synchronized (done) {
            if (pend.length() > 0) {
                appendRaw(done, pend.toString());
                pend.setLength(0);
            }
            return done.toString().trim();
        }
    }

    private static boolean isLatinChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    private void appendRaw(StringBuilder b, String s) {
        if (s == null || s.isEmpty()) return;
        if (b.length() > 0) {
            char pc = b.charAt(b.length() - 1);
            char wc = s.charAt(0);
            boolean punc = pc == ',' || pc == '.' || pc == '!' || pc == '?' || pc == ';' || pc == ':';
            if ((isLatinChar(pc) && isLatinChar(wc)) || (punc && isLatinChar(wc))) b.append(' ');
        }
        b.append(s);
    }

    /**
     * 吃一段事件 JSON。
     * commit 追加到整句；partial 只影响「正在说的这半句」，不写进整句；
     * replace（配了 tinypar 才有）直接用它的全文覆盖。
     */
    private void eat(String json, boolean finalPass) {
        String shown;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String t = o.optString("type", "");
                if ("commit".equals(t)) {
                    synchronized (done) {
                        pend.setLength(0);   // 半句已被正式词取代
                        append(done, o.optJSONArray("words"));
                    }
                } else if ("replace".equals(t)) {
                    synchronized (done) {
                        done.setLength(0);
                        pend.setLength(0);
                        append(done, o.optJSONArray("words"));
                    }
                } else if ("partial".equals(t)) {
                    // partial 是「下一帧会整体替换」的半句，单独存着，显示时接在整句后面
                    synchronized (done) {
                        pend.setLength(0);
                        collect(pend, o.optJSONArray("open"));
                        collect(pend, o.optJSONArray("tail"));
                    }
                }
                // eou：只是个停顿标记，不需要动文字
            }
            shown = text();
        } catch (Throwable e) {
            return;
        }
        if (!finalPass && !shown.isEmpty()) {
            final String s = shown;
            ui.post(() -> {
                if (!destroyed) cb.onPartial(s);
            });
        }
    }

    private void append(StringBuilder b, JSONArray words) {
        collect(b, words);
    }

    private void collect(StringBuilder b, JSONArray words) {
        if (words == null) return;
        for (int i = 0; i < words.length(); i++) {
            JSONObject w = words.optJSONObject(i);
            if (w == null) continue;
            appendRaw(b, w.optString("text", ""));
        }
    }

    private void err(final String m) {
        ui.post(() -> {
            if (!destroyed) cb.onErr(m);
        });
    }

    void destroy() {
        destroyed = true;
        io.execute(() -> {
            live = false;
            if (h != 0) {
                close0(h);
                h = 0;
            }
        });
    }
}
