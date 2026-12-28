package org.yaonet.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LifecycleRegistry;

import org.yaonet.core.Crypto;
import org.yaonet.core.ImApi;
import org.yaonet.core.Json;
import org.yaonet.core.Session;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import java.nio.ByteBuffer;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 扫一扫：扫别人发来的群二维码，扫出 ?join=<token> 就按微信那套走
 * （没开审核直接进群，开了审核变成一条待群主批准的申请）。
 * 相机只做预览取帧，解码是 zxing 纯 Java 本地跑，画面不出设备。
 */
public class ScanActivity extends Activity implements LifecycleOwner {

    private final LifecycleRegistry lifecycle = new LifecycleRegistry(this);
    private PreviewView preview;
    private TextView hint;
    private ImageAnalysis analysis;
    private ExecutorService io = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private final MultiFormatReader reader = new MultiFormatReader();
    private boolean handled = false;
    private ImApi api;
    private Session session;

    @Override
    public Lifecycle getLifecycle() {
        return lifecycle;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        lifecycle.setCurrentState(Lifecycle.State.CREATED);

        session = Session.load(this);
        if (session == null || session.accessToken == null) {
            Toast.makeText(this, "请先登录", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF0E0F0E);

        preview = new PreviewView(this);
        preview.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        root.addView(preview, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 中间的取景框：四个角，跟微信那种一样，中间留空只做视觉引导
        View frame = new View(this) {
            android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

            @Override
            protected void onDraw(android.graphics.Canvas c) {
                p.setColor(0xFFFFFFFF);
                p.setStyle(android.graphics.Paint.Style.STROKE);
                p.setStrokeWidth(Ui.dp(getContext(), 2.5f));
                p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
                int w = getWidth(), h = getHeight(), len = Ui.dp(getContext(), 26);
                float r = Ui.dp(getContext(), 10);
                android.graphics.Path path = new android.graphics.Path();
                // 左上
                path.moveTo(0, len); path.lineTo(0, r); path.quadTo(0, 0, r, 0); path.lineTo(len, 0);
                // 右上
                path.moveTo(w - len, 0); path.lineTo(w - r, 0); path.quadTo(w, 0, w, r); path.lineTo(w, len);
                // 右下
                path.moveTo(w, h - len); path.lineTo(w, h - r); path.quadTo(w, h, w - r, h); path.lineTo(w - len, h);
                // 左下
                path.moveTo(len, h); path.lineTo(r, h); path.quadTo(0, h, 0, h - r); path.lineTo(0, h - len);
                c.drawPath(path, p);
            }
        };
        int side = (int) (getResources().getDisplayMetrics().widthPixels * 0.66f);
        FrameLayout.LayoutParams fl = new FrameLayout.LayoutParams(side, side);
        fl.gravity = Gravity.CENTER;
        root.addView(frame, fl);

        LinearLayout top = Ui.headerBar(this);
        top.setBackgroundColor(0x00000000);
        Ui.Icon back = Ui.icon(this, Ui.IC_BACK, 18, 0xFFFFFFFF);
        FrameLayout backBox = new FrameLayout(this);
        backBox.setBackground(Ui.pressable(0x33FFFFFF, 0x55FFFFFF, 18, this));
        backBox.addView(back, new FrameLayout.LayoutParams(Ui.dp(this, 18), Ui.dp(this, 18), Gravity.CENTER));
        backBox.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        top.addView(backBox, new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36)));
        TextView title = Ui.text(this, "扫一扫", 17.5f, 0xFFFFFFFF, Ui.W700);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl.leftMargin = Ui.dp(this, 12);
        top.addView(title, tl);
        root.addView(top, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 56), Gravity.TOP));

        hint = Ui.text(this, "对准群二维码，自动识别", 13.5f, 0xCCFFFFFF, Typeface.NORMAL);
        hint.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams hl = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hl.gravity = Gravity.BOTTOM;
        hl.bottomMargin = Ui.dp(this, 56);
        root.addView(hint, hl);

        setContentView(root);

        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        reader.setHints(hints);

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (Build.VERSION.SDK_INT >= 23) {
                requestPermissions(new String[]{Manifest.permission.CAMERA}, 7);
            }
        } else {
            startCamera();
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, @NonNull String[] perms, @NonNull int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code != 7) return;
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        } else {
            // 拒绝了就直接说清楚，不装作还在扫
            hint.setText("没有相机权限，扫不了码。可以在系统设置里打开相机权限，或让对方把邀请链接发给你。");
            hint.setTextColor(0xFFFFC9C9);
        }
    }

    private void startCamera() {
        final ListenableFuture<ProcessCameraProvider> fut = ProcessCameraProvider.getInstance(this);
        fut.addListener(new Runnable() {
            @Override
            public void run() {
                try {
                    ProcessCameraProvider provider = fut.get();
                    Preview pv = new Preview.Builder().build();
                    pv.setSurfaceProvider(preview.getSurfaceProvider());

                    analysis = new ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .setTargetResolution(new Size(720, 1280))
                            .build();
                    analysis.setAnalyzer(io, new ImageAnalysis.Analyzer() {
                        @Override
                        public void analyze(@NonNull ImageProxy img) {
                            try {
                                if (handled || !busy.compareAndSet(false, true)) return;
                                Result r = decode(img);
                                if (r != null && r.getText() != null) {
                                    String token = tokenOf(r.getText());
                                    if (token != null) {
                                        handled = true;
                                        final String tk = token;
                                        runOnUiThread(new Runnable() {
                                            @Override
                                            public void run() {
                                                askJoin(tk);
                                            }
                                        });
                                    }
                                }
                            } catch (Exception ignored) {
                            } finally {
                                busy.set(false);
                                img.close();
                            }
                        }
                    });

                    provider.unbindAll();
                    provider.bindToLifecycle(ScanActivity.this, CameraSelector.DEFAULT_BACK_CAMERA, pv, analysis);
                } catch (Exception e) {
                    hint.setText("相机打不开：" + e.getMessage());
                }
            }
        }, androidx.core.content.ContextCompat.getMainExecutor(this));
    }

    /** 帧里找二维码：只取 Y 平面做灰度，够 QR 用，也省一次彩色转换。 */
    private Result decode(ImageProxy img) {
        ImageProxy.PlaneProxy[] planes = img.getPlanes();
        if (planes.length == 0) return null;
        ByteBuffer buf = planes[0].getBuffer();
        int rowStride = planes[0].getRowStride();
        int w = img.getWidth(), h = img.getHeight();
        if (rowStride < w) rowStride = w;
        byte[] data = new byte[buf.remaining()];
        buf.get(data);
        PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(data, rowStride, h, 0, 0, w, h, false);
        BinaryBitmap bmp = new BinaryBitmap(new HybridBinarizer(src));
        try {
            return reader.decodeWithState(bmp);
        } catch (Exception e) {
            return null;
        } finally {
            reader.reset();
        }
    }

    /** 只认自家的东西：邀请链接里的 ?join=，或者是有人直接把令牌发你。 */
    private String tokenOf(String text) {
        if (text == null) return null;
        String t = text.trim();
        int i = t.indexOf("?join=");
        if (i >= 0) {
            String v = t.substring(i + 6);
            int amp = v.indexOf('&');
            if (amp >= 0) v = v.substring(0, amp);
            return v.matches("[A-Za-z0-9_-]{8,64}") ? v : null;
        }
        i = t.indexOf("/join/");
        if (i >= 0) {
            String v = t.substring(i + 6);
            int q = v.indexOf('?');
            if (q >= 0) v = v.substring(0, q);
            return v.matches("[A-Za-z0-9_-]{8,64}") ? v : null;
        }
        return t.matches("[A-Za-z0-9_-]{8,64}") ? t : null;
    }

    private ImApi apiOf() {
        if (api != null) return api;
        try {
            Crypto.Identity id = Crypto.loadOrCreateIdentity();
            api = new ImApi(session.accessToken, id);
        } catch (Exception ignored) {
        }
        return api;
    }

    /** 先问服务器这个码是什么群、要不要审核，再让用户自己点加入。 */
    private void askJoin(final String token) {
        stopCamera();
        hint.setText("识别到了，正在查这个群…");
        hint.setTextColor(0xCCFFFFFF);
        io.execute(new Runnable() {
            @Override
            public void run() {
                Map<String, Object> info = null;
                Exception err = null;
                try {
                    info = apiOf().joinInfo(token);
                } catch (Exception e) {
                    err = e;
                }
                final Map<String, Object> fi = info;
                final Exception fe = err;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (fe != null || fi == null) {
                            showFail(fe == null ? "这个邀请已经失效了" : fe.getMessage());
                            return;
                        }
                        showConfirm(token, fi);
                    }
                });
            }
        });
    }

    private void showFail(String msg) {
        final Ui.Sheet sh = Ui.newSheet(this);
        sh.body.addView(Ui.text(this, "扫不出来", 17.5f, Ui.TEXT, Ui.W800));
        TextView sub = Ui.text(this, msg, 13.5f, Ui.SUB, Typeface.NORMAL);
        sub.setPadding(0, Ui.dp(this, 8), 0, 0);
        sh.body.addView(sub);
        TextView again = actionBtn("再扫一次", true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 16);
        sh.body.addView(again, lp);
        sh.show();
        again.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sh.d.dismiss();
                handled = false;
                hint.setText("对准群二维码，自动识别");
                hint.setTextColor(0xCCFFFFFF);
                startCamera();
            }
        });
    }

    private void showConfirm(final String token, final Map<String, Object> info) {
        String title = Json.str(info.get("title"), "群聊");
        int count = (int) Json.num(info.get("members"), 0);
        boolean need = Json.num(info.get("need_approval"), 0) == 1;
        boolean already = info.get("member") != null && (Boolean) info.get("member");
        boolean asked = info.get("pending") != null && (Boolean) info.get("pending");

        final Ui.Sheet sh = Ui.newSheet(this);
        sh.body.addView(Ui.text(this, "加入「" + title + "」", 17.5f, Ui.TEXT, Ui.W800));
        String sub;
        if (already) sub = "你已经在这个群里了。";
        else if (asked) sub = "已经申请过了，等群主批准就行。";
        else if (need) sub = count + " 人 · 这个群需要群主批准，申请后等对方同意。";
        else sub = count + " 人 · 加入后就能看到群里的消息。";
        TextView s = Ui.text(this, sub, 13.5f, Ui.SUB, Typeface.NORMAL);
        s.setPadding(0, Ui.dp(this, 8), 0, 0);
        s.setLineSpacing(Ui.dp(this, 2), 1f);
        sh.body.addView(s);

        LinearLayout btns = Ui.row(this);
        TextView cancel = actionBtn("取消", false);
        final TextView ok = actionBtn(already || asked ? "知道了" : (need ? "申请加入" : "加入群聊"), true);
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        bl.rightMargin = Ui.dp(this, 8);
        LinearLayout.LayoutParams br = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        btns.addView(cancel, bl);
        btns.addView(ok, br);
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cl.topMargin = Ui.dp(this, 16);
        sh.body.addView(btns, cl);
        sh.show();

        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sh.d.dismiss();
                finish();
            }
        });
        ok.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (already) {
                    sh.d.dismiss();
                    openConv(Json.str(info.get("conversation_id"), ""), title);
                    return;
                }
                if (asked) {
                    sh.d.dismiss();
                    finish();
                    return;
                }
                ok.setText("正在加入…");
                ok.setEnabled(false);
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        final Map<String, Object> r;
                        Exception err = null;
                        try {
                            r = apiOf().joinGroup(token);
                        } catch (Exception e) {
                            err = e;
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    ok.setText("加入群聊");
                                    ok.setEnabled(true);
                                    Toast.makeText(ScanActivity.this,
                                            e.getMessage() == null ? "加入失败" : e.getMessage(),
                                            Toast.LENGTH_SHORT).show();
                                }
                            });
                            return;
                        }
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                sh.d.dismiss();
                                if (r.get("pending") != null && (Boolean) r.get("pending")) {
                                    Toast.makeText(ScanActivity.this, "已申请，等群主批准", Toast.LENGTH_SHORT).show();
                                    finish();
                                } else {
                                    openConv(Json.str(r.get("conversation_id"), ""), title);
                                }
                            }
                        });
                    }
                });
            }
        });
    }

    private void openConv(String convId, String title) {
        if (convId == null || convId.isEmpty()) {
            Toast.makeText(this, "加入成功，去会话列表刷新一下", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        Intent it = new Intent(this, ChatActivity.class);
        it.putExtra("conv", convId);
        it.putExtra("title", title);
        it.putExtra("kind", "group");
        startActivity(it);
        finish();
    }

    private TextView actionBtn(String text, boolean primary) {
        TextView b = Ui.text(this, text, 13.5f, primary ? 0xFFFFFFFF : Ui.TEXT, Ui.W700);
        b.setGravity(Gravity.CENTER);
        b.setBackground(Ui.pressable(primary ? Ui.ACCENT : Ui.FIELD, primary ? 0xFF24493C : 0xFFE4E1DA, 12, this));
        b.setPadding(Ui.dp(this, 18), Ui.dp(this, 10), Ui.dp(this, 18), Ui.dp(this, 10));
        b.setClickable(true);
        return b;
    }

    private void stopCamera() {
        try {
            if (analysis != null) analysis.clearAnalyzer();
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        lifecycle.setCurrentState(Lifecycle.State.STARTED);
    }

    @Override
    protected void onResume() {
        super.onResume();
        lifecycle.setCurrentState(Lifecycle.State.RESUMED);
    }

    @Override
    protected void onPause() {
        lifecycle.setCurrentState(Lifecycle.State.STARTED);
        super.onPause();
    }

    @Override
    protected void onStop() {
        lifecycle.setCurrentState(Lifecycle.State.CREATED);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        stopCamera();
        lifecycle.setCurrentState(Lifecycle.State.DESTROYED);
        io.shutdownNow();
        super.onDestroy();
    }
}
