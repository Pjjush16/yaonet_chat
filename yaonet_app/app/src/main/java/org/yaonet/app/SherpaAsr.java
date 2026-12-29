package org.yaonet.app;

import android.app.Activity;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 本地语音转写，**完全不走 WebView**。
 *
 * 之前那套是 asr.html + onnxruntime-web(WASM) + transformers.js 塞在一个 1dp 的隐藏 WebView 里跑。
 * 代价是死钉在系统 WebView 版本上：那套 JS 用了 ??= / class fields / #private，
 * 要 Chrome 100 以上才能解析，而这台机器是 Chrome 83 —— 连 post('ready') 都跑不到，
 * 用户看到的就是 "Unexpected token '='"。
 *
 * 现在换成 sherpa-onnx 的 Java API：onnxruntime 的 .so 直接打进 APK，
 * 模型是 paraformer-zh-small（中文专用、非流式、int8），推理全在 JNI 里。
 * 系统 WebView 是哪个版本都无所谓了，而且不需要 WASM，不占 22MB 的 assets。
 *
 * 录音（AsrVoice）已经是 16k / 单声道 / 16bit，这里读 WAV 自己解 PCM，
 * 不用 sherpa 的 WaveReader —— 那个遇到非 16bit 会直接 abort 进程。
 */
public final class SherpaAsr {

    public interface Listener {
        void onState(String text);

        /** 整段识别的结果（离线模型）：一次性给全句。 */
        void onText(String text);

        /** 流式识别的中间结果：边说边给，可能是半句、还可能被后面的词改写。 */
        default void onPartial(String text) {
        }

        void onError(String msg);
    }

    static final String MODEL_NAME = "model.int8.onnx";
    static final String TOKENS_NAME = "tokens.txt";
    static final int RATE = 16000;

    private final Activity act;
    private final Listener listener;
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private volatile OfflineRecognizer rec;
    private volatile OnlineRecognizer lrec;
    private volatile OnlineStream lstream;
    private volatile String lBlocker;
    private volatile String lLast = "";
    private final java.util.concurrent.atomic.AtomicInteger lPending =
            new java.util.concurrent.atomic.AtomicInteger();
    private volatile String blockerMsg;
    private volatile boolean destroyed;
    /** 选中 TinyASR 那套时，流式全部转给它，sherpa 这边一个引擎都不建。 */
    private TinyAsr tiny;
    private String tinyId;

    /** 活着的实例：切模型后要把它们已经读进内存的旧引擎放掉。 */
    private static final java.util.List<SherpaAsr> LIVE =
            java.util.Collections.synchronizedList(new java.util.ArrayList<SherpaAsr>());

    public SherpaAsr(Activity a, Listener l) {
        this.act = a;
        this.listener = l;
        LIVE.add(this);
    }

    /**
     * 换了模型之后调一下：所有还活着的实例都把旧 recognizer 释放掉，
     * 下一次用的时候按新模型重建。不这么做的话，切到中文模型却还在用英文的引擎。
     */
    public static void dropCache() {
        java.util.List<SherpaAsr> all;
        synchronized (LIVE) {
            all = new java.util.ArrayList<SherpaAsr>(LIVE);
        }
        for (SherpaAsr a : all) {
            if (a == null) continue;
            try {
                a.resetEngines();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 当前选中的模型；切模型后引擎要整个重建。 */
    private volatile String loadedId;

    /** 返回 null 表示能用，否则是给用户看的原因。 */
    public String blocker() {
        return blockerMsg;
    }

    /** 预热：进聊天页就把模型读进内存，点话筒时不用等两秒。 */
    public void warm() {
        io.execute(new Runnable() {
            @Override
            public void run() {
                ensure();
            }
        });
    }

    // ---------------- 流式（边说边出字） ----------------

    /** 流式模型（四个文件）是否齐全。缺任何一个就退回整段识别。 */
    static boolean liveReady(android.content.Context c) {
        AsrModel m = AsrModel.sel(c);
        return m.streaming && AsrDownload.complete(c, m);
    }

    /** 进聊天页就先把这个流式引擎读进内存，省得点话筒之后还要干等一两秒。 */
    public void warmLive() {
        if (AsrModel.sel(act).tiny) {
            tiny(AsrModel.sel(act)).preload();
            return;
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                ensureLive();
            }
        });
    }

    private TinyAsr tiny(AsrModel m) {
        if (tiny != null && !m.id.equals(tinyId)) {
            // 换了语言包就得整个换引擎：模型是绑在 models 句柄上的
            try {
                tiny.destroy();
            } catch (Throwable ignored) {
            }
            tiny = null;
        }
        if (tiny == null) {
            tinyId = m.id;
            tiny = new TinyAsr(act, m, new TinyAsr.Cb() {
                @Override
                public void onPartial(String text) {
                    partial(text);
                }

                @Override
                public void onText(String text) {
                    ui(new Runnable() {
                        @Override
                        public void run() {
                            if (!destroyed) listener.onText(text);
                        }
                    });
                }

                @Override
                public void onErr(String msg) {
                    error(msg);
                }
            });
        }
        return tiny;
    }

    /**
     * 开一路流式识别：录音时把 100ms 的 PCM 喂进来，边喂边 decode，
     * 中间结果通过 onPartial 回传。引擎第一次建的时候要读 15MB 的 encoder，慢一点。
     */
    public void liveStart() {
        if (AsrModel.sel(act).tiny) {
            AsrModel m = AsrModel.sel(act);
            String why = TinyAsr.blocker(act, m);
            if (why != null) {
                error(why);
                return;
            }
            tiny(m).start();
            return;
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                if (!ensureLive()) {
                    error("流式语音引擎没启动：" + (lBlocker == null ? "未知原因" : lBlocker));
                    return;
                }
                try {
                    OnlineStream old = lstream;
                    lstream = null;
                    if (old != null) {
                        try {
                            old.release();
                        } catch (Throwable ignored) {
                        }
                    }
                    lstream = lrec.createStream();
                    lLast = "";
                    lPending.set(0);
                } catch (Throwable e) {
                    error("流式识别启动失败：" + explain(e));
                }
            }
        });
    }

    /**
     * 喂一段 PCM（已经按 16k/mono 采好）。解码跟不上时直接丢帧 ——
     * 宁可少算几十毫秒，也别让文字越来越落后于嘴。
     */
    public void liveFeed(float[] pcm) {
        if (AsrModel.sel(act).tiny) {
            tiny(AsrModel.sel(act)).feed(pcm);
            return;
        }
        // 录音那边是复用同一个数组的，这里必须拷一份再排进队列，否则后台读到的是下一块
        final float[] buf = new float[pcm.length];
        System.arraycopy(pcm, 0, buf, 0, pcm.length);
        if (lPending.incrementAndGet() > 4) {
            lPending.decrementAndGet();
            return;
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    OnlineStream st = lstream;
                    OnlineRecognizer r = lrec;
                    if (st == null || r == null) return;
                    st.acceptWaveform(buf, RATE);
                    while (r.isReady(st)) r.decode(st);
                    String t = r.getResult(st).getText().trim();
                    if (!t.equals(lLast)) {
                        lLast = t;
                        partial(t);
                    }
                } catch (Throwable ignored) {
                    // 单帧失败不打断整句：下一帧接着喂
                } finally {
                    lPending.decrementAndGet();
                }
            }
        });
    }

    /** 取消这一轮：把流丢掉，不算尾巴、不出字。 */
    public void liveAbort() {
        if (AsrModel.sel(act).tiny) {
            tiny(AsrModel.sel(act)).abort();
            return;
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                OnlineStream st = lstream;
                lstream = null;
                lLast = "";
                if (st != null) {
                    try {
                        st.release();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    /** 收尾：把尾巴算完，出最终这句，然后释放这条流。 */
    public void liveFinish() {
        if (AsrModel.sel(act).tiny) {
            tiny(AsrModel.sel(act)).finish();
            return;
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                final OnlineStream st = lstream;
                final OnlineRecognizer r = lrec;
                lstream = null;
                if (st == null || r == null) {
                    error("流式识别没起来");
                    return;
                }
                try {
                    st.inputFinished();
                    while (r.isReady(st)) r.decode(st);
                    final String t = r.getResult(st).getText().trim();
                    try {
                        st.release();
                    } catch (Throwable ignored) {
                    }
                    ui(new Runnable() {
                        @Override
                        public void run() {
                            if (!destroyed) listener.onText(t);
                        }
                    });
                } catch (Throwable e) {
                    error("识别失败：" + explain(e));
                }
            }
        });
    }

    private synchronized boolean ensureLive() {
        if (destroyed) return false;
        final AsrModel m = AsrModel.sel(act);
        if (!m.streaming) {
            lBlocker = "当前选的是整段模型（" + m.name + "），不走流式";
            return false;
        }
        if (lrec != null && m.id.equals(loadedId)) return true;
        releaseAll();
        if (!AsrDownload.complete(act, m)) {
            lBlocker = "模型还没下载完整（" + AsrDownload.okCount(act, m) + "/" + m.files.length + "）";
            return false;
        }
        try {
            int cores = Runtime.getRuntime().availableProcessors();
            OnlineRecognizerConfig cfg = OnlineRecognizerConfig.builder()
                    .setFeatureConfig(FeatureConfig.builder()
                            .setSampleRate(RATE)
                            .setFeatureDim(80)
                            .build())
                    .setOnlineModelConfig(OnlineModelConfig.builder()
                            .setTransducer(OnlineTransducerModelConfig.builder()
                                    .setEncoder(AsrDownload.fileFor(act, m, 0).getAbsolutePath())
                                    .setDecoder(AsrDownload.fileFor(act, m, 1).getAbsolutePath())
                                    .setJoiner(AsrDownload.fileFor(act, m, 2).getAbsolutePath())
                                    .build())
                            .setTokens(AsrDownload.fileFor(act, m, 3).getAbsolutePath())
                            .setNumThreads(Math.max(1, Math.min(2, cores - 1)))
                            .setProvider("cpu")
                            // 建模单元跟着模型走：中文=cjkchar，中英混合=cjkchar+bpe，英文=bpe
                            .setModelingUnit(m.unit)
                            .setDebug(false)
                            .build())
                    .setDecodingMethod("greedy_search")
                    // 一句到底，不用自动断句：断句会把半句清掉，输入框里的字就跳没了
                    .setEnableEndpoint(false)
                    .build();
            lrec = new OnlineRecognizer(cfg);
            loadedId = m.id;
            lBlocker = null;
            return true;
        } catch (Throwable e) {
            lBlocker = explain(e);
            return false;
        }
    }

    private void partial(final String t) {
        ui(new Runnable() {
            @Override
            public void run() {
                if (!destroyed) listener.onPartial(t);
            }
        });
    }

    public void run(final File wav) {
        if (AsrModel.sel(act).tiny) {
            // TinyASR 只有流式一条路：它没下全/没起来的时候，不能再拿 ONNX 那套去读 .tzf
            String why = TinyAsr.blocker(act, AsrModel.sel(act));
            error(why != null ? why : "TinyASR 是流式模型，这次没起来，重按一次话筒");
            return;
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                if (!ensure()) {
                    error("语音引擎没启动：" + (blockerMsg == null ? "未知原因" : blockerMsg));
                    return;
                }
                state("正在识别…");
                try {
                    float[] pcm = readWav(wav);
                    if (pcm.length < RATE / 5) {   // 不到 0.2 秒，喂进去只会出幻觉
                        ui(new Runnable() {
                            @Override
                            public void run() {
                                listener.onText("");
                            }
                        });
                        return;
                    }
                    OfflineStream s = rec.createStream();
                    try {
                        s.acceptWaveform(pcm, RATE);
                        rec.decode(s);
                        final String text = rec.getResult(s).getText().trim();
                        ui(new Runnable() {
                            @Override
                            public void run() {
                                if (!destroyed) listener.onText(text);
                            }
                        });
                    } finally {
                        s.release();
                    }
                } catch (Throwable e) {
                    error("识别失败：" + explain(e));
                }
            }
        });
    }

    /** 同步保证整段识别器已创建（Whisper）；失败时把原因留在 blockerMsg。 */
    private synchronized boolean ensure() {
        if (destroyed) return false;
        final AsrModel m = AsrModel.sel(act);
        if (m.streaming) {
            blockerMsg = "当前选的是流式模型（" + m.name + "），应该走流式通道";
            return false;
        }
        if (rec != null && m.id.equals(loadedId)) return true;
        releaseAll();
        if (!AsrDownload.complete(act, m)) {
            blockerMsg = "模型还没下载完整（" + AsrDownload.okCount(act, m) + "/" + m.files.length + "）";
            return false;
        }
        try {
            int cores = Runtime.getRuntime().availableProcessors();
            OfflineRecognizerConfig cfg = OfflineRecognizerConfig.builder()
                    .setFeatureConfig(FeatureConfig.builder()
                            .setSampleRate(RATE)
                            .setFeatureDim(80)
                            .build())
                    .setOfflineModelConfig(OfflineModelConfig.builder()
                            .setWhisper(OfflineWhisperModelConfig.builder()
                                    .setEncoder(AsrDownload.fileFor(act, m, 0).getAbsolutePath())
                                    .setDecoder(AsrDownload.fileFor(act, m, 1).getAbsolutePath())
                                    // 语言跟着设置走：auto 让模型自己判，指定了就更准
                                    .setLanguage(AsrModel.lang(act))
                                    .setTask("transcribe")
                                    .setTailPaddings(-1)
                                    .build())
                            .setTokens(AsrDownload.fileFor(act, m, 2).getAbsolutePath())
                            .setNumThreads(Math.max(1, Math.min(4, cores - 1)))
                            .setProvider("cpu")
                            .setModelType("whisper")
                            .setDebug(false)
                            .build())
                    .setDecodingMethod("greedy_search")
                    .build();
            rec = new OfflineRecognizer(cfg);
            loadedId = m.id;
            blockerMsg = null;
            return true;
        } catch (Throwable e) {
            blockerMsg = explain(e);
            return false;
        }
    }

    /** 切模型 / 退出页面时把两个引擎都放掉，内存和文件句柄都还回去。 */
    private synchronized void releaseAll() {
        OnlineStream st = lstream;
        lstream = null;
        lLast = "";
        if (st != null) {
            try {
                st.release();
            } catch (Throwable ignored) {
            }
        }
        OnlineRecognizer lr = lrec;
        lrec = null;
        if (lr != null) {
            try {
                lr.release();
            } catch (Throwable ignored) {
            }
        }
        OfflineRecognizer r = rec;
        rec = null;
        if (r != null) {
            try {
                r.release();
            } catch (Throwable ignored) {
            }
        }
        loadedId = null;
    }

    /** 外部（切换模型后）调一下，下一次用新模型重新建引擎。 */
    public void resetEngines() {
        io.execute(new Runnable() {
            @Override
            public void run() {
                releaseAll();
            }
        });
    }

    private static String explain(Throwable e) {
        if (e instanceof UnsatisfiedLinkError || e instanceof NoClassDefFoundError) {
            return "这台设备的 CPU 架构没有对应的原生库（" + e.getMessage() + "）。"
                    + "APK 里带了 arm64-v8a 和 armeabi-v7a，如果你是 x86 平板/模拟器，"
                    + "这一版跑不了本地转写。";
        }
        if (e instanceof OutOfMemoryError) {
            return "内存不够，模型加载不进来。关掉些后台应用再试。";
        }
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    private void state(final String s) {
        ui(new Runnable() {
            @Override
            public void run() {
                if (!destroyed) listener.onState(s);
            }
        });
    }

    private void error(final String s) {
        ui(new Runnable() {
            @Override
            public void run() {
                if (!destroyed) listener.onError(s);
            }
        });
    }

    private void ui(Runnable r) {
        try {
            Ui.ui.post(r);
        } catch (Exception ignored) {
        }
    }

    /**
     * 读 16bit PCM 的 WAV。录音端固定 16k/单声道/16bit，所以这里不做重采样，
     * 遇到别的格式直接报清楚，别把脏数据喂进模型换一段幻觉出来。
     */
    static float[] readWav(File f) throws IOException {
        long len = f.length();
        if (len <= 44 || len > 64L * 1024 * 1024) throw new IOException("录音文件大小异常（" + len + " 字节）");
        byte[] b = new byte[(int) len];
        DataInputStream in = new DataInputStream(new FileInputStream(f));
        try {
            in.readFully(b);
        } finally {
            in.close();
        }
        if (b[0] != 'R' || b[1] != 'I' || b[2] != 'F' || b[3] != 'F') throw new IOException("不是 WAV 文件");

        int p = 12, rate = 0, ch = 1, bits = 16, dataOff = -1, dataLen = 0;
        while (p + 8 <= b.length) {
            String id = new String(b, p, 4, "ASCII");
            int sz = le32(b, p + 4);
            int body = p + 8;
            if ("fmt ".equals(id) && body + 16 <= b.length) {
                ch = le16(b, body + 2);
                rate = le32(b, body + 4);
                bits = le16(b, body + 14);
            } else if ("data".equals(id)) {
                dataOff = body;
                dataLen = Math.min(sz, b.length - body);
                break;
            }
            p = body + sz + (sz & 1);
        }
        if (dataOff < 0 || dataLen <= 0) throw new IOException("WAV 里没有 data 段");
        if (bits != 16) throw new IOException("录音是 " + bits + "bit，只支持 16bit");
        if (rate != RATE) throw new IOException("录音采样率 " + rate + "Hz，只支持 " + RATE + "Hz");

        int frames = dataLen / 2 / Math.max(1, ch);
        float[] out = new float[frames];
        for (int i = 0; i < frames; i++) {
            int lo = b[dataOff + i * 2 * ch] & 0xFF;
            int hi = b[dataOff + i * 2 * ch + 1];
            out[i] = ((short) ((hi << 8) | lo)) / 32768f;
        }
        return out;
    }

    private static int le16(byte[] b, int i) {
        return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8);
    }

    private static int le32(byte[] b, int i) {
        return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8) | ((b[i + 2] & 0xFF) << 16) | ((b[i + 3] & 0xFF) << 24);
    }

    public void destroy() {
        try {
            if (tiny != null) tiny.destroy();
        } catch (Throwable ignored) {
        }
        destroyed = true;
        io.execute(new Runnable() {
            @Override
            public void run() {
                if (rec != null) {
                    try {
                        rec.release();
                    } catch (Throwable ignored) {
                    }
                    rec = null;
                }
            }
        });
        io.shutdown();
    }
}
