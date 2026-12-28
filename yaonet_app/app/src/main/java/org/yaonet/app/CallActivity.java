package org.yaonet.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.webrtc.EglBase;
import org.webrtc.SurfaceViewRenderer;
import org.webrtc.VideoTrack;

/**
 * 通话界面：与网页端 #callLayer 三态一致（来电 / 通话中 / 视频），
 * 只是这里用 libwebrtc 的 SurfaceViewRenderer 画画面。
 *
 * 布局照网页：对方占满 stage、自己在右上角小窗；点任意一路画面互换，挂断复位。
 */
public class CallActivity extends Activity implements CallCenter.Listener {

    private static final int REQ_PERM = 0x51;

    // 网页 .call-layer 的深绿渐变（radial 在 GradientDrawable 里没有，用竖向三段近似）
    private static final int BG_TOP = 0xFF2C3A34;
    private static final int BG_MID = 0xFF1B2320;
    private static final int BG_END = 0xFF141A18;
    private static final int INK = 0xFFF4F7F5;
    private static final int DIM = 0xFFA7B6B0;
    private static final int TIP = 0xFF8FA09A;
    private static final int HANG = 0xFFC8452F;
    private static final int ANSWER = 0xFF2F7D5C;

    private CallCenter cc;
    private SurfaceViewRenderer remote, local;
    private FrameLayout stage;
    private FrameLayout avatar;
    private TextView nameTv, stateTv, tipTv;
    private FrameLayout camBtn, muteBtn, answerBtn, hangBtn;

    private String mode = "out";
    private String pendingPeer, pendingName, pendingMedia = "audio";
    private boolean started;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        cc = CallCenter.get(this);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        mode = getIntent().getStringExtra("mode");
        if (mode == null) mode = "in";
        pendingPeer = getIntent().getStringExtra("peer");
        pendingName = getIntent().getStringExtra("peer_name");
        String m = getIntent().getStringExtra("media");
        if (m != null) pendingMedia = m;

        Notifier.cancelCall(this);   // 已经进到界面了，横幅该收了
        buildUi();
        cc.setListener(this);
        repaint();
        if (CallCenter.IDLE.equals(cc.state()) && "out".equals(mode)) {
            // 拨号：先要权限，拿到再真正发 invite
            if (hasPerm()) startOutgoing();
            else requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA}, REQ_PERM);
        }
    }

    // ---------------- 界面 ----------------

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG_MID, BG_END});
        root.setBackground(bg);
        int pad = Ui.dp(this, 18);
        root.setPadding(pad, pad + statusTop(), pad, pad + navBottom());
        setContentView(root);

        nameTv = Ui.text(this, "", 20, INK, android.graphics.Typeface.BOLD);
        nameTv.setGravity(Gravity.CENTER);
        nameTv.setSingleLine(true);
        root.addView(nameTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        stateTv = Ui.text(this, "", 13, DIM, android.graphics.Typeface.NORMAL);
        stateTv.setGravity(Gravity.CENTER);
        stateTv.setPadding(0, Ui.dp(this, 6), 0, 0);
        root.addView(stateTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        stage = new FrameLayout(this);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        slp.topMargin = Ui.dp(this, 14);
        slp.bottomMargin = Ui.dp(this, 14);
        root.addView(stage, slp);

        remote = new SurfaceViewRenderer(this);
        stage.addView(remote, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        local = new SurfaceViewRenderer(this);
        stage.addView(local, localLp(false));

        avatar = new FrameLayout(this);
        GradientDrawable av = new GradientDrawable();
        av.setShape(GradientDrawable.RECTANGLE);
        av.setCornerRadius(Ui.dp(this, 38));
        av.setColor(Ui.ACCENT);
        avatar.setBackground(av);
        TextView initial = Ui.text(this, "·", 38, 0xFFFFFFFF, android.graphics.Typeface.BOLD);
        initial.setGravity(Gravity.CENTER);
        avatar.addView(initial, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        FrameLayout.LayoutParams alp = new FrameLayout.LayoutParams(Ui.dp(this, 112), Ui.dp(this, 112), Gravity.CENTER);
        stage.addView(avatar, alp);

        // 点任意一路画面 → 互换谁占满屏（跟网页同一个手势）
        View.OnClickListener swap = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cc.toggleSwap();
            }
        };
        remote.setOnClickListener(swap);
        local.setOnClickListener(swap);

        LinearLayout actions = Ui.row(this);
        actions.setGravity(Gravity.CENTER);
        root.addView(actions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        camBtn = callBtn(Ui.IC_VIDEO, 0x1AFFFFFF, 0xFFFFFFFF);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(Ui.dp(this, 58), Ui.dp(this, 58));
        bp.rightMargin = Ui.dp(this, 18);
        actions.addView(camBtn, bp);
        camBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cc.toggleCam();
            }
        });

        muteBtn = callBtn(Ui.IC_MIC, 0x1AFFFFFF, 0xFFFFFFFF);
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(Ui.dp(this, 58), Ui.dp(this, 58));
        mp.rightMargin = Ui.dp(this, 18);
        actions.addView(muteBtn, mp);
        muteBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cc.toggleMute();
            }
        });

        answerBtn = callBtn(Ui.IC_CALL, ANSWER, 0xFFFFFFFF);
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(Ui.dp(this, 58), Ui.dp(this, 58));
        ap.rightMargin = Ui.dp(this, 18);
        actions.addView(answerBtn, ap);
        answerBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (hasPerm()) cc.accept();
                else if ("video".equals(cc.media())) {
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA}, REQ_PERM);
                } else {
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_PERM);
                }
            }
        });

        hangBtn = callBtn(Ui.IC_CALL, HANG, 0xFFFFFFFF);
        FrameLayout icon = (FrameLayout) hangBtn;
        for (int i = 0; i < icon.getChildCount(); i++) icon.getChildAt(i).setRotation(135f);
        actions.addView(hangBtn, new LinearLayout.LayoutParams(Ui.dp(this, 58), Ui.dp(this, 58)));
        hangBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cc.hangup();
                finish();
            }
        });

        tipTv = Ui.text(this, "", 12.5f, TIP, android.graphics.Typeface.NORMAL);
        tipTv.setGravity(Gravity.CENTER);
        tipTv.setPadding(0, Ui.dp(this, 10), 0, 0);
        root.addView(tipTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private FrameLayout.LayoutParams localLp(boolean big) {
        if (big) {
            return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Ui.dp(this, 104), Ui.dp(this, 140), Gravity.TOP | Gravity.END);
        lp.topMargin = Ui.dp(this, 10);
        lp.rightMargin = Ui.dp(this, 10);
        return lp;
    }

    private FrameLayout callBtn(int icon, int bgColor, int iconColor) {
        FrameLayout box = new FrameLayout(this);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(Ui.dp(this, 20));
        d.setColor(bgColor);
        box.setBackground(d);
        box.addView(Ui.icon(this, icon, 24, iconColor),
                new FrameLayout.LayoutParams(Ui.dp(this, 24), Ui.dp(this, 24), Gravity.CENTER));
        return box;
    }

    private void setBtnColor(FrameLayout box, int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(Ui.dp(this, 20));
        d.setColor(color);
        box.setBackground(d);
    }

    private int statusTop() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : Ui.dp(this, 24);
    }

    private int navBottom() {
        int id = getResources().getIdentifier("navigation_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) / 2 : 0;
    }

    // ---------------- 状态 ----------------

    private void startOutgoing() {
        if (started) return;
        started = true;
        cc.placeCall(pendingPeer, pendingName, pendingMedia);
        repaint();
    }

    private boolean hasPerm() {
        String m = "in".equals(mode) ? cc.media() : pendingMedia;
        boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        if (!"video".equals(m)) return mic;
        return mic && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        boolean ok = res.length > 0;
        for (int r : res) if (r != PackageManager.PERMISSION_GRANTED) ok = false;
        if (!ok) {
            tipTv.setText("没有麦克风/摄像头权限，通话用不了；去系统设置里给「YAONET」打开");
            if ("in".equals(mode) && !cc.busy()) {
                // 拒了权限就等于拒接，别让对方一直响
                cc.hangup();
            }
            return;
        }
        if ("out".equals(mode)) {
            startOutgoing();
        } else if ("in".equals(mode) && CallCenter.IN.equals(cc.state())) {
            cc.accept();
        }
    }

    @Override
    public void onCall() {
        repaint();
    }

    @Override
    public void onRemoteVideo(VideoTrack t) {
        if (t != null && remote != null) {
            t.addSink(remote);
            remote.setMirror(false);
        }
    }

    private void repaint() {
        if (cc == null || isFinishing()) return;
        String st = cc.state();

        // 引擎就绪后才能 init 渲染器（要 EglBase.Context）
        EglBase.Context egl = cc.eglContext();
        if (egl != null && remote != null && !remoteInited) {
            remote.init(egl, null);
            local.init(egl, null);
            local.setMirror(true);
            remoteInited = true;
            cc.bindRenderers(remote, local);
        }

        if (CallCenter.IDLE.equals(st)) {
            String why = cc.takeHangReason();
            if (why != null && !why.isEmpty()) {
                tipTv.setText(why);
            }
            if (!"out".equals(mode) || started) {
                // 通话已经结束：停 1.2 秒让人看清原因再退
                finishSoon();
            }
            return;
        }

        nameTv.setText(cc.peerName());
        ((TextView) avatar.getChildAt(0)).setText(initialOf(cc.peerName()));

        boolean video = "video".equals(cc.media());
        boolean live = CallCenter.LIVE.equals(st);
        String sub = cc.sub();
        if (live && cc.startedAt() > 0) sub = CallCenter.fmtDur(System.currentTimeMillis() - cc.startedAt());
        stateTv.setText(sub);

        // 视频帧只有真视频通话才显示；语音时用头像
        boolean showVideo = video && !CallCenter.IN.equals(st);
        remote.setVisibility(showVideo ? View.VISIBLE : View.GONE);
        local.setVisibility(showVideo && live ? View.VISIBLE : View.GONE);
        avatar.setVisibility(showVideo ? View.GONE : View.VISIBLE);
        stage.setBackgroundColor(video ? 0xFF0E1211 : 0x00000000);

        boolean incoming = CallCenter.IN.equals(st);
        answerBtn.setVisibility(incoming ? View.VISIBLE : View.GONE);
        muteBtn.setVisibility(live ? View.VISIBLE : View.GONE);
        camBtn.setVisibility(live && video ? View.VISIBLE : View.GONE);
        setBtnColor(muteBtn, cc.muted() ? 0x0FFFFFFF : 0x1AFFFFFF);
        setBtnColor(camBtn, cc.camOff() ? 0x0FFFFFFF : 0x1AFFFFFF);

        // 互换：谁占满屏就谁的 LayoutParams 变大
        if (video && live) {
            boolean sw = cc.swapped();
            local.setLayoutParams(localLp(sw));
            remote.setLayoutParams(sw ? localLp(false) : localLp(true));
            local.bringToFront();
            if (!sw) remote.bringToFront();
        }

        String t = cc.tip();
        tipTv.setText(t == null ? "" : t);
    }

    private boolean remoteInited;

    private void finishSoon() {
        if (finishing) return;
        finishing = true;
        Ui.ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                finish();
            }
        }, 1200);
    }

    private boolean finishing;

    private static String initialOf(String name) {
        if (name == null || name.isEmpty()) return "·";
        return name.substring(0, 1).toUpperCase(java.util.Locale.CHINA);
    }

    @Override
    public void onBackPressed() {
        if (cc.busy()) cc.hangup();
        finish();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // 划掉任务卡片、系统回收页面时不会走返回键；通话若还在，就会一直占着麦克风和摄像头
        if (cc.busy()) cc.hangup();
        cc.setListener(null);
        cc.unbindRenderers();
        if (remote != null) {
            try {
                remote.release();
            } catch (Exception ignored) {
            }
        }
        if (local != null) {
            try {
                local.release();
            } catch (Exception ignored) {
            }
        }
    }
}
