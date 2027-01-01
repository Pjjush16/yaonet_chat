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
import com.google.zxing.LuminanceSource;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.GlobalHistogramBinarizer;
import androidx.camera.core.FocusMeteringAction;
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
    private androidx.camera.core.Camera cam;      // 对焦、手电都要碰它
    private boolean torch;
    private int missFrames;
    private final android.os.Handler focusTick = new android.os.Handler(android.os.Looper.getMainLooper());
    private TextView albumBtn;
    private TextView torchBtn;
    private static final int REQ_PICK = 77;

    @Override
    public Lifecycle getLifecycle() {
        return lifecycle;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        lifecycle.setCurrentState(Lifecycle.State.CREATED);

        session = Session.load();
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
        hl.bottomMargin = Ui.dp(this, 78);
        root.addView(hint, hl);

        // 底部两颗兜底：拍不到就选相册里的图；暗光二维码要补光
        LinearLayout tools = Ui.row(this);
        tools.setGravity(Gravity.CENTER);
        albumBtn = pill("从相册选图");
        albumBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickAlbum();
            }
        });
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        al.rightMargin = Ui.dp(this, 10);
        tools.addView(albumBtn, al);

        torchBtn = pill("打开手电");
        torchBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleTorch();
            }
        });
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.rightMargin = Ui.dp(this, 10);
        tools.addView(torchBtn, tlp);

        TextView myQrBtn = pill("我的二维码");
        myQrBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                MeQr.show(ScanActivity.this);
            }
        });
        tools.addView(myQrBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams tl2 = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl2.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        tl2.bottomMargin = Ui.dp(this, 20);
        root.addView(tools, tl2);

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
                            boolean tookCode = false;
                            try {
                                if (handled) return;
                                Result r = decode(img);
                                if (r != null && r.getText() != null) {
                                    String[] hit = parseCode(r.getText());
                                    if (hit != null) {
                                        handled = true;
                                        tookCode = true;
                                        final String kind = hit[0], val = hit[1];
                                        runOnUiThread(new Runnable() {
                                            @Override
                                            public void run() {
                                                if ("add".equals(kind)) askAdd(val);
                                                else askJoin(val);
                                            }
                                        });
                                        return;
                                    }
                                }
                                // 一直扫不到就换个说法，别让人死盯着一个不动的提示
                                if (!handled && ++missFrames == 40) {
                                    runOnUiThread(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (!handled) {
                                                hint.setText("还没扫到：靠近一点，或者调亮对方屏幕");
                                                hint.setTextColor(0xFFFFE0A3);
                                            }
                                        }
                                    });
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                // 以前这里在 busy 竞争失败时直接 return，帧不还回去，几次之后相机就卡死了
                                img.close();
                                if (tookCode) missFrames = 0;
                            }
                        }
                    });

                    provider.unbindAll();
                    cam = provider.bindToLifecycle(
                            ScanActivity.this, CameraSelector.DEFAULT_BACK_CAMERA, pv, analysis);
                    focusTick.removeCallbacks(focusLoop);
                    focusTick.post(focusLoop);      // 近距扫码靠的就是不停重新对焦
                } catch (Exception e) {
                    hint.setText("相机打不开：" + e.getMessage());
                }
            }
        }, androidx.core.content.ContextCompat.getMainExecutor(this));
    }

    /** 帧里找二维码：只取 Y 平面做灰度，够 QR 用，也省一次彩色转换。 */
    private Result decode(ImageProxy img) {
        if (img.getFormat() == android.graphics.ImageFormat.YUV_420_888) {
            ImageProxy.PlaneProxy[] planes = img.getPlanes();
            if (planes.length > 0) {
                ByteBuffer buf = planes[0].getBuffer();
                int rowStride = planes[0].getRowStride();
                int w = img.getWidth(), h = img.getHeight();
                if (rowStride < w) rowStride = w;
                byte[] data = new byte[buf.remaining()];
                buf.get(data);
                int rows = data.length / Math.max(1, rowStride);
                if (rows < h) h = rows;                       // 缓冲比声明的高度短时，别越界
                PlanarYUVLuminanceSource src =
                        new PlanarYUVLuminanceSource(data, rowStride, h, 0, 0, w, h, false);
                Result r = tryDecode(src);
                if (r != null) return r;
                // 少数设备把帧给成横的，转一次再试
                try {
                    r = tryDecode(src.rotateCounterClockwise());
                } catch (Throwable ignored) {
                }
                return r;
            }
        }
        // 万一是 RGBA 输出（预览共用 surface 时会发生）：直接按像素转灰度
        try {
            int w = img.getWidth(), h = img.getHeight();
            ByteBuffer b = img.getPlanes()[0].getBuffer();
            int rowStride = img.getPlanes()[0].getRowStride();
            byte[] row = new byte[rowStride];
            int[] px = new int[w * h];
            for (int y = 0; y < h; y++) {
                b.position(y * rowStride);
                b.get(row, 0, Math.min(rowStride, b.remaining()));
                for (int x = 0; x < w; x++) {
                    int i = x * 4;
                    if (i + 2 < row.length) {
                        int r0 = row[i] & 0xFF, g0 = row[i + 1] & 0xFF, b0 = row[i + 2] & 0xFF;
                        px[y * w + x] = 0xFF000000 | ((r0 * 77 + g0 * 150 + b0 * 29) >> 8) * 0x010101;
                    }
                }
            }
            return tryDecode(new RGBLuminanceSource(w, h, px));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 两种二值化都试一遍：印刷/屏幕码对它们的敏感度不一样，单靠 Hybrid 会漏。 */
    private Result tryDecode(LuminanceSource src) {
        try {
            return reader.decodeWithState(new BinaryBitmap(new HybridBinarizer(src)));
        } catch (Throwable ignored) {
        } finally {
            reader.reset();
        }
        try {
            return reader.decodeWithState(new BinaryBitmap(new GlobalHistogramBinarizer(src)));
        } catch (Throwable ignored) {
        } finally {
            reader.reset();
        }
        return null;
    }

    /**
     * 一张码可能是两种东西：群邀请（?join=）或者个人名片（?add=）。
     * 返回 {类型, 值}，认不出就 null。
     */
    private String[] parseCode(String text) {
        if (text == null) return null;
        String t = text.trim();
        int ji = t.indexOf("?join=");
        int ai = t.indexOf("?add=");
        if (ji < 0) ji = t.indexOf("&join=");
        if (ai < 0) ai = t.indexOf("&add=");
        if (ai >= 0 && (ji < 0 || ai < ji)) {
            String v = cutField(t, ai + 5);
            return v == null ? null : new String[]{"add", v};
        }
        if (ji >= 0) {
            String v = cutField(t, ji + 6);
            return v == null ? null : new String[]{"join", v};
        }
        if (t.contains("/join/")) {
            String v = cutField(t, t.indexOf("/join/") + 6);
            return v == null ? null : new String[]{"join", v};
        }
        // 有人直接把 id 发过来
        return t.matches("[A-Za-z0-9_-]{8,64}") ? new String[]{"join", t} : null;
    }

    private String cutField(String t, int from) {
        if (from >= t.length()) return null;
        String v = t.substring(from);
        int amp = v.indexOf('&');
        if (amp >= 0) v = v.substring(0, amp);
        int q = v.indexOf('?');
        if (q >= 0) v = v.substring(0, q);
        v = v.trim();
        return v.matches("[A-Za-z0-9_-]{4,64}") ? v : null;
    }

    /** 扫到的是个人名片：先查出昵称，再让用户自己点发送。 */
    private void askAdd(final String uid) {
        if (session != null && uid.equals(session.userId)) {
            hint.setText("这是你自己的二维码");
            hint.setTextColor(0xFFFFE0A3);
            handled = false;
            return;
        }
        stopCamera();
        hint.setText("识别到了，正在查这个人…");
        hint.setTextColor(0xCCFFFFFF);
        io.execute(new Runnable() {
            @Override
            public void run() {
                String name = uid;
                String avatar = "";
                try {
                    java.util.List<Object> r = apiOf().searchUsers(uid);
                    if (r != null && !r.isEmpty()) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> u = (Map<String, Object>) r.get(0);
                        String n = Json.str(u.get("nickname"), "");
                        if (n.isEmpty()) n = Json.str(u.get("name"), "");
                        if (!n.isEmpty()) name = n;
                        avatar = Json.str(u.get("avatar"), "");
                    }
                } catch (Exception ignored) {
                }
                final String fn = name, fa = avatar;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        showAdd(fn, uid, fa);
                    }
                });
            }
        });
    }

    private void showAdd(String name, final String uid, String avatar) {
        final Ui.Sheet sh = Ui.newSheet(this);
        sh.body.addView(Ui.text(this, "加「" + name + "」为好友", 17.5f, Ui.TEXT, Ui.W800));
        TextView sub = Ui.text(this, "扫码添加。对方同意后就能开始聊天。", 13.5f, Ui.SUB, Typeface.NORMAL);
        sub.setPadding(0, Ui.dp(this, 8), 0, 0);
        sub.setLineSpacing(Ui.dp(this, 2), 1f);
        sh.body.addView(sub);

        LinearLayout btns = Ui.row(this);
        TextView cancel = actionBtn("取消", false);
        final TextView ok = actionBtn("发送申请", true);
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
                ok.setText("正在发送…");
                ok.setEnabled(false);
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        String err;
                        try {
                            err = apiOf().sendFriendRequest(uid, "扫二维码添加", "", null);
                        } catch (Exception e) {
                            err = e.getMessage() == null ? "发送失败" : e.getMessage();
                        }
                        final String fe = err;
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                sh.d.dismiss();
                                if (fe == null) {
                                    Toast.makeText(ScanActivity.this, "申请已发出，等对方同意", Toast.LENGTH_SHORT).show();
                                } else {
                                    Toast.makeText(ScanActivity.this, fe, Toast.LENGTH_SHORT).show();
                                }
                                finish();
                            }
                        });
                    }
                });
            }
        });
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

    /** 取景页底部那颗胶囊按钮。 */
    private TextView pill(String text) {
        TextView t = Ui.text(this, text, 13, 0xFFFFFFFF, Ui.W600);
        t.setGravity(Gravity.CENTER);
        t.setBackground(Ui.pressable(0x33FFFFFF, 0x66FFFFFF, 20, this));
        t.setPadding(Ui.dp(this, 13), Ui.dp(this, 10), Ui.dp(this, 13), Ui.dp(this, 10));
        return t;
    }

    /**
     * 手机对着另一台手机的屏幕扫，距离通常在 10–25cm，正是最容易失焦的区间。
     * 每 1.5 秒重新触发一次中心对焦（AF+AE），比指望连续对焦自己认准更靠谱。
     */
    private final Runnable focusLoop = new Runnable() {
        @Override
        public void run() {
            try {
                if (cam != null && preview != null) {
                    FocusMeteringAction act = new FocusMeteringAction.Builder(
                            preview.getMeteringPointFactory().createPoint(0.5f, 0.5f),
                            FocusMeteringAction.FLAG_AF | FocusMeteringAction.FLAG_AE)
                            .setAutoCancelDuration(2, java.util.concurrent.TimeUnit.SECONDS)
                            .build();
                    cam.getCameraControl().startFocusAndMetering(act);
                }
            } catch (Throwable ignored) {
            }
            focusTick.postDelayed(this, 1500);
        }
    };

    private void toggleTorch() {
        try {
            if (cam == null) {
                toast("相机还没准备好");
                return;
            }
            torch = !torch;
            cam.getCameraControl().enableTorch(torch);
            if (torchBtn != null) torchBtn.setText(torch ? "关闭手电" : "打开手电");
        } catch (Throwable t) {
            torch = false;
            toast("这台设备的相机不支持手电");
        }
    }

    private void pickAlbum() {
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            i.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(i, REQ_PICK);
        } catch (Throwable t) {
            toast("打不开相册");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK || res != RESULT_OK || data == null || data.getData() == null) return;
        try {
            android.graphics.Bitmap bmp = android.provider.MediaStore.Images.Media
                    .getBitmap(getContentResolver(), data.getData());
            if (bmp == null) {
                toast("这张图读不出来");
                return;
            }
            int w = bmp.getWidth(), h = bmp.getHeight();
            if (w > 1400 || h > 1400) {
                float f = 1400f / Math.max(w, h);
                bmp = android.graphics.Bitmap.createScaledBitmap(bmp,
                        Math.max(1, (int) (w * f)), Math.max(1, (int) (h * f)), true);
                w = bmp.getWidth();
                h = bmp.getHeight();
            }
            int[] px = new int[w * h];
            bmp.getPixels(px, 0, w, 0, 0, w, h);
            Result r = tryDecode(new RGBLuminanceSource(w, h, px));
            String[] hit = r == null || r.getText() == null ? null : parseCode(r.getText());
            if (hit == null) {
                toast("图里没找到邀请码，也没有名片码");
                return;
            }
            handled = true;
            if ("add".equals(hit[0])) askAdd(hit[1]);
            else askJoin(hit[1]);
        } catch (Throwable t) {
            toast("这张图读不出来");
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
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
        focusTick.removeCallbacksAndMessages(null);
        stopCamera();
        lifecycle.setCurrentState(Lifecycle.State.DESTROYED);
        io.shutdownNow();
        super.onDestroy();
    }
}
