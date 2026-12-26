package org.yaonet.app;

import android.app.Activity;
import android.net.Uri;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;

/**
 * 安卓端的转写引擎：不开一套新的推理实现，而是把网页那套
 * transformers.min.js + onnxruntime-web(int8 whisper-tiny) 塞进一个隐藏 WebView 里跑，
 * 于是两端走的是同一份代码、同一份模型、同一句 prompt。
 *
 * 资源全部走虚拟域 https://asr.local/：/lib/* 来自 APK assets，/models/* 与 /rec.wav
 * 来自 files/asr（就是「下载中心」下到本机的那 7 个文件）。音频不出设备。
 */
public final class AsrEngine {

    private static final String ORIGIN = "https://asr.local";

    public interface Listener {
        void onState(String text);

        void onText(String text);

        void onError(String msg);
    }

    private final Activity act;
    private final Listener listener;
    private WebView web;
    private boolean loaded;
    private String pending;

    public AsrEngine(Activity a, Listener l) {
        this.act = a;
        this.listener = l;
    }

    /** 在聊天页里塞一个 1×1 的 WebView（GONE 会停掉 JS 定时器，所以用透明且 1dp）。 */
    public void attach(FrameLayout host) {
        if (web != null) return;
        web = new WebView(act);
        web.setBackgroundColor(0x00000000);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        web.addJavascriptInterface(new Bridge(), "AndroidASR");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (u == null || !"asr.local".equals(u.getHost())) return null;
                String p = u.getPath() == null ? "/" : u.getPath();
                try {
                    if (p.equals("/") || p.equals("/asr.html")) return asset("asr.html", "text/html");
                    if (p.startsWith("/lib/")) {
                        String f = p.substring(5);
                        String mime = f.endsWith(".wasm") ? "application/wasm"
                                : (f.endsWith(".mjs") || f.endsWith(".js")) ? "application/javascript"
                                : f.endsWith(".json") ? "application/json" : "application/octet-stream";
                        return asset("asrlib/" + f, mime);
                    }
                    if (p.startsWith("/models/")) {
                        String base = p.substring(p.lastIndexOf('/') + 1);
                        return file(new File(AsrDownload.dir(act), base),
                                base.endsWith(".json") ? "application/json" : "application/octet-stream");
                    }
                    if (p.equals("/rec.wav")) return file(new File(AsrDownload.dir(act), "rec.wav"), "audio/wav");
                } catch (Exception ignored) {
                }
                return null;
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                loaded = true;
                if (pending != null) {
                    String p = pending;
                    pending = null;
                    jsRun(p);
                }
            }
        });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Ui.dp(act, 1), Ui.dp(act, 1));
        web.setAlpha(0f);
        host.addView(web, lp);
        web.loadUrl(ORIGIN + "/asr.html");
    }

    /** 预热：页面一加载完就把模型读进内存，用户点话筒时不用再等。 */
    public void warm() {
        if (web == null) return;
        post("__warm()");
    }

    public void run(File wav) {
        if (web == null) {
            listener.onError("语音引擎还没准备好");
            return;
        }
        String url = ORIGIN + "/rec.wav?t=" + wav.length();
        if (!loaded) pending = url;
        else jsRun(url);
    }

    private void jsRun(String url) {
        post("__run('" + url + "')");
    }

    private void post(final String call) {
        Ui.ui.post(new Runnable() {
            @Override
            public void run() {
                if (web == null) return;
                try {
                    web.evaluateJavascript(call, null);
                } catch (Exception e) {
                    listener.onError("调用语音引擎失败：" + e);
                }
            }
        });
    }

    public void destroy() {
        if (web == null) return;
        ViewGroup parent = (ViewGroup) web.getParent();
        if (parent != null) parent.removeView(web);
        try {
            web.destroy();
        } catch (Exception ignored) {
        }
        web = null;
        loaded = false;
    }

    private WebResourceResponse asset(String name, String mime) throws Exception {
        return new WebResourceResponse(mime, null, act.getAssets().open(name));
    }

    private WebResourceResponse file(File f, String mime) throws Exception {
        if (!f.isFile()) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null,
                    new ByteArrayInputStream(new byte[0]));
        }
        InputStream in = new FileInputStream(f);
        return new WebResourceResponse(mime, null, in);
    }

    private final class Bridge {
        @JavascriptInterface
        public void event(final String kind, final String value) {
            Ui.ui.post(new Runnable() {
                @Override
                public void run() {
                    if ("text".equals(kind)) listener.onText(value);
                    else if ("error".equals(kind)) listener.onError(value);
                    else if ("state".equals(kind)) listener.onState(value);
                }
            });
        }
    }
}
