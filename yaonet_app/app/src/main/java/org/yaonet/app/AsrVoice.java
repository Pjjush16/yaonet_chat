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

        void onDone(File wav, long ms);

        void onFail(String msg);
    }

    private AudioRecord rec;
    private Thread thread;
    private volatile boolean running;
    private volatile boolean keep;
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
        t0 = System.currentTimeMillis();

        final int cap = bufBytes / 2;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                short[] s = new short[cap];
                byte[] b = new byte[cap * 2];
                FileOutputStream fos = null;
                long lastTick = 0;
                try {
                    fos = new FileOutputStream(out);
                    fos.write(wavHeader(0));
                    while (running) {
                        int n = rec.read(s, 0, s.length);
                        if (n <= 0) continue;
                        double sum = 0;
                        for (int i = 0; i < n; i++) {
                            short v = s[i];
                            b[i * 2] = (byte) (v & 0xff);
                            b[i * 2 + 1] = (byte) ((v >> 8) & 0xff);
                            double f = v / 32768.0;
                            sum += f * f;
                        }
                        fos.write(b, 0, n * 2);
                        long ms = System.currentTimeMillis() - t0;
                        if (ms - lastTick >= 90) {
                            lastTick = ms;
                            float rms = (float) Math.sqrt(sum / Math.max(1, n));
                            cb.onTick(ms, Math.min(1f, rms * 3.4f));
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
                        rec.stop();
                    } catch (Exception ignored) {
                    }
                    try {
                        rec.release();
                    } catch (Exception ignored) {
                    }
                    rec = null;
                    running = false;
                    long ms = System.currentTimeMillis() - t0;
                    patchHeader(out);
                    if (keep) cb.onDone(out, ms);
                    else cb.onDone(null, ms);
                }
            }
        });
        thread.start();
    }

    /** keep=false 就是网页的「已取消」。 */
    public void stop(boolean keepIt) {
        if (!running) return;
        keep = keepIt;
        running = false;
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
