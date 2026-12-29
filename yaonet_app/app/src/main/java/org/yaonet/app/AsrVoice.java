package org.yaonet.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;

/**
 * 录音：16 kHz / 单声道 / PCM16，直接落成 WAV（页面的 whisper 就吃这个）。
 * 音源用 VOICE_RECOGNITION（系统自带降噪与自动增益），对应网页 getUserMedia 里的
 * echoCancellation + noiseSuppression。
 */
public final class AsrVoice {

    public static final int RATE = 16000;

    public interface Callback {
        void onTick(long ms, float peak);

        /** 每 100ms 一块 PCM（-1..1 的 float）。流式识别直接吃这个，不用等录音结束。 */
        default void onPcm(float[] pcm) {
        }

        void onDone(File wav, long ms);

        void onFail(String msg);
    }

    private AudioRecord rec;
    private Thread thread;
    private volatile boolean running;
    private volatile boolean keep;
    private volatile boolean holding;   // rec 一定还没 release 的标记（外部据此兜底释放）
    private File out;
    private long t0;

    public static boolean granted(Context c) {
        return c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    public static void ask(Activity a, int code) {
        a.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, code);
    }

    public boolean isRecording() {
        return running;
    }

    public void start(final Context c, final Callback cb) {
        if (running) return;
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) {
            cb.onFail("这个设备不支持 16k 单声道录音");
            return;
        }
        int bufBytes = Math.max(min * 2, RATE * 2);
        try {
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes);
        } catch (Exception e) {
            cb.onFail("录音器创建失败：" + e);
            return;
        }
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
            rec.release();
            rec = null;
            cb.onFail("麦克风被占用，稍后再试");
            return;
        }
        out = new File(AsrDownload.dir(c), "rec.wav");
        try {
            rec.startRecording();
        } catch (Exception e) {
            rec.release();
            rec = null;
            cb.onFail("录音启动失败：" + e);
            return;
        }
        running = true;
        keep = false;
        holding = true;
        t0 = System.currentTimeMillis();
        final AudioRecord r = rec;

        /*
         * 每次只读 100ms 的数据，跟网页 setInterval(...,100) 的节奏对齐。
         * 以前 read 的长度是整块缓冲区（1 秒），于是：
         *   · 计时和波形大概一秒才跳一次，看着像卡住不动，跟网页的 100ms 差一截；
         *   · 每根柱子的高度是「最近 1 秒」的平均值，波形不跟着说话的起伏走。
         * 时间基准也改成按采集到的样本数算，不再看 System.currentTimeMillis()，
         * 线程被调度拖延时计时不会突然蹦一下。
         */
        final int chunk = RATE / 10;      // 1600 samples = 100ms
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                short[] s = new short[chunk];
                byte[] b = new byte[chunk * 2];
                float[] pcm = new float[chunk];
                FileOutputStream fos = null;
                long samples = 0;
                long lastTick = -1;
                try {
                    fos = new FileOutputStream(out);
                    fos.write(wavHeader(0));
                    while (running) {
                        int n = r.read(s, 0, s.length);
                        if (n <= 0) continue;
                        for (int i = 0; i < n; i++) {
                            short v = s[i];
                            b[i * 2] = (byte) (v & 0xff);
                            b[i * 2 + 1] = (byte) ((v >> 8) & 0xff);
                        }
                        fos.write(b, 0, n * 2);
                        samples += n;
                        long ms = samples * 1000L / RATE;
                        if (lastTick < 0 || ms - lastTick >= 90) {
                            lastTick = ms;
                            cb.onTick(ms, peakOf(s, n));
                        }
                        // 同一块数据顺手交给流式识别：录音和转写并行，说完就已经有一整句了
                        if (pcm != null) {
                            for (int i = 0; i < n; i++) pcm[i] = s[i] / 32768f;
                            cb.onPcm(pcm);
                        }
                    }
                } catch (Exception e) {
                    // 中途写盘失败也把已录的部分交出去，跟网页 blob 逻辑一致
                } finally {
                    try {
                        if (fos != null) fos.close();
                    } catch (Exception ignored) {
                    }
                    try {
                        r.stop();
                    } catch (Exception ignored) {
                    }
                    try {
                        r.release();
                    } catch (Exception ignored) {
                    }
                    if (rec == r) rec = null;
                    holding = false;
                    running = false;
                    long ms = samples * 1000L / RATE;
                    if (ms <= 0) ms = System.currentTimeMillis() - t0;
                    patchHeader(out);
                    if (keep) cb.onDone(out, ms);
                    else cb.onDone(null, ms);
                }
            }
        });
        thread.start();
    }

    /**
     * 网页那边的 peak = 一个 21ms 窗（AnalyserNode fftSize 1024 @48kHz）的 rms × 3.4。
     * 这里把 100ms 的块切成 20ms 小窗，取其中最大的一个，幅度和"说话才鼓起来"的手感
     * 才对得上；用整块平均会把气口抹平，柱子看起来一直在半高不动。
     */
    private static float peakOf(short[] s, int n) {
        final int win = Math.max(64, RATE / 50);   // 20ms
        double best = 0;
        for (int st = 0; st < n; st += win) {
            int end = Math.min(n, st + win);
            double sum = 0;
            for (int i = st; i < end; i++) {
                double f = s[i] / 32768.0;
                sum += f * f;
            }
            double r = Math.sqrt(sum / (end - st));
            if (r > best) best = r;
        }
        return (float) Math.min(1.0, best * 3.4);
    }

    /** keep=false 就是网页的「已取消」。 */
    public void stop(boolean keepIt) {
        if (!running) return;
        keep = keepIt;
        running = false;
        // 线程卡在 read() 里最多等 100ms；但如果它已经被异常打死，标志位就没人清了。
        if (thread != null && !thread.isAlive()) abort();
    }

    /**
     * 立刻把麦克风还回去，不等工作线程。
     *
     * 切后台、被杀、用户长按后手指没抬起来（ACTION_UP 再也不会来）这些情况下，
     * 光把 running 置 false 是不够的：AudioRecord 还开着，系统就一直认为
     * 这个应用在录音，别的应用拿不到麦克风。
     */
    public void abort() {
        running = false;
        keep = false;
        holding = false;
        AudioRecord r = rec;
        rec = null;
        if (r != null) {
            try {
                r.stop();
            } catch (Exception ignored) {
            }
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
    }

    /** 交给页面做定时兜底：松手后 X 毫秒还没放开，就强制放。 */
    public boolean holding() {
        return holding;
    }

    public void abortIfHolding() {
        if (holding) abort();
    }

    private static byte[] wavHeader(long dataBytes) {
        byte[] h = new byte[44];
        long riff = 36 + dataBytes;
        h[0] = 'R'; h[1] = 'I'; h[2] = 'F'; h[3] = 'F';
        h[4] = (byte) (riff & 0xff); h[5] = (byte) ((riff >> 8) & 0xff);
        h[6] = (byte) ((riff >> 16) & 0xff); h[7] = (byte) ((riff >> 24) & 0xff);
        h[8] = 'W'; h[9] = 'A'; h[10] = 'V'; h[11] = 'E';
        h[12] = 'f'; h[13] = 'm'; h[14] = 't'; h[15] = ' ';
        h[16] = 16; h[20] = 1; h[22] = 1;                 // PCM, mono
        h[24] = (byte) (RATE & 0xff); h[25] = (byte) ((RATE >> 8) & 0xff);
        h[26] = (byte) ((RATE >> 16) & 0xff); h[27] = (byte) ((RATE >> 24) & 0xff);
        long byteRate = RATE * 2L;
        h[28] = (byte) (byteRate & 0xff); h[29] = (byte) ((byteRate >> 8) & 0xff);
        h[30] = (byte) ((byteRate >> 16) & 0xff); h[31] = (byte) ((byteRate >> 24) & 0xff);
        h[32] = 2; h[34] = 16;
        h[36] = 'd'; h[37] = 'a'; h[38] = 't'; h[39] = 'a';
        h[40] = (byte) (dataBytes & 0xff); h[41] = (byte) ((dataBytes >> 8) & 0xff);
        h[42] = (byte) ((dataBytes >> 16) & 0xff); h[43] = (byte) ((dataBytes >> 24) & 0xff);
        return h;
    }

    private static void patchHeader(File f) {
        if (f == null || !f.isFile()) return;
        long data = f.length() - 44;
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "rw");
            byte[] h = wavHeader(Math.max(0, data));
            raf.seek(0);
            raf.write(h);
        } catch (Exception ignored) {
        } finally {
            try {
                if (raf != null) raf.close();
            } catch (Exception ignored) {
            }
        }
    }
}
