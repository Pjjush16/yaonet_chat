package org.yaonet.app;

import android.app.Activity;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;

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

        void onText(String text);

        void onError(String msg);
    }

    static final String MODEL_NAME = "model.int8.onnx";
    static final String TOKENS_NAME = "tokens.txt";
    static final int RATE = 16000;

    private final Activity act;
    private final Listener listener;
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private volatile OfflineRecognizer rec;
    private volatile String blockerMsg;
    private volatile boolean destroyed;

    public SherpaAsr(Activity a, Listener l) {
        this.act = a;
        this.listener = l;
    }

    static File modelFile(android.content.Context c) {
        return new File(AsrDownload.dir(c), MODEL_NAME);
    }

    static File tokensFile(android.content.Context c) {
        return new File(AsrDownload.dir(c), TOKENS_NAME);
    }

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

    public void run(final File wav) {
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

    /** 同步保证识别器已创建；失败时把原因留在 blockerMsg。 */
    private synchronized boolean ensure() {
        if (destroyed) return false;
        if (rec != null) return true;
        File m = modelFile(act);
        File t = tokensFile(act);
        if (!m.isFile() || m.length() != AsrDownload.SIZES[0] || !t.isFile()) {
            blockerMsg = "语音模型还没下载完整（" + asrFilesState() + "）";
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
                            .setParaformer(OfflineParaformerModelConfig.builder()
                                    .setModel(m.getAbsolutePath())
                                    .build())
                            .setTokens(t.getAbsolutePath())
                            .setNumThreads(Math.max(1, Math.min(4, cores - 1)))
                            .setProvider("cpu")
                            .setDebug(false)
                            .build())
                    .setDecodingMethod("greedy_search")
                    .build();
            rec = new OfflineRecognizer(cfg);
            blockerMsg = null;
            return true;
        } catch (Throwable e) {
            blockerMsg = explain(e);
            return false;
        }
    }

    private String asrFilesState() {
        File m = modelFile(act);
        return "模型 " + AsrDownload.human(m.isFile() ? m.length() : 0)
                + " / " + AsrDownload.human(AsrDownload.SIZES[0]);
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
