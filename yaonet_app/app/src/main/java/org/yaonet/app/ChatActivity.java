package org.yaonet.app;

import android.app.Activity;
import android.content.Intent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.SpannableStringBuilder;
import android.text.style.ReplacementSpan;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.yaonet.chat.R;
import org.yaonet.core.Crypto;
import org.yaonet.core.ImApi;
import org.yaonet.core.Json;
import org.yaonet.core.Session;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 单聊页。视觉与交互逐项照 web/index.html：
 * 顶栏（返回/头像/标题/在线副标题/E2EE）、日期分隔、同人分组、解不开的消息收成一条提示、
 * 长按菜单、回到最新、安全码 sheet。
 */
public class ChatActivity extends Activity {

    private Session session;
    private ImApi api;
    private String convId;
    private String title;
    private String avatarUrl;

    private LinearLayout feed;
    private ScrollView scroll;
    private FrameLayout downBtn;
    private EditText input;
    private FrameLayout sendBox;
    private TextView statusLabel;
    private View statusDot;
    private TextView typingRow;
    private TextView nameView;

    private final Set<Long> seen = new HashSet<>();
    /** 还没拿到服务器序号的气泡（key 是负的临时 seq）。 */
    private final Map<Long, TextView> pendingBubbles = new LinkedHashMap<>();
    /** 「清空聊天记录」之后的起点：从此以后只拉新消息，历史不再回来。 */
    private long clearedSeq;
    private final Map<Long, TextView> mineBubbles = new LinkedHashMap<>();
    private final Map<Long, String> mineText = new LinkedHashMap<>();
    private final Map<Long, Long> mineAt = new LinkedHashMap<>();
    private final Set<Long> readSeqs = new HashSet<>();

    private long lastSeq = 0;

    /** 现在前台正在看哪个会话。列表页收到消息信号时靠它决定要不要弹通知。 */
    static volatile String VISIBLE_CONV = null;
    private String lastDay = "";
    private String prevSender = "";
    private long prevAt = 0;
    /** 连续「解不开」的消息收成一条提示，避免整屏错误墙（网页 insertLockNote）。 */
    private LinearLayout lockNote;
    /** seq → 服务端消息 id（撤回要带 id）、那一行 View、发送者。撤回要在原地换掉那一行。 */
    private final java.util.Map<Long, String> msgIds = new java.util.HashMap<>();
    private final java.util.Map<Long, View> msgRows = new java.util.HashMap<>();
    private final java.util.Map<Long, String> msgSenders = new java.util.HashMap<>();
    private int lockCount = 0;
    private boolean emptyShown = false;

    private long lastTypingSent = 0;
    private long typingUntil = 0;
    private boolean polling = true;
    private boolean loading = false;
    private boolean online = false;
    private int onlineCount = 0;
    private int memberCount = 0;
    /** 会话类型：列表页带进来的权威值，比「成员数 > 2」可靠——刚进会话时成员还没拉到，那个判断会一律当成单聊。 */
    private String convKind = "";

    private Ws ws;
    private String deviceId = "";
    private List<Object> cachedMembers = new ArrayList<>();
    private long lastReadSent = 0;

    // ---- 语音输入（网页 composer 的录音条 + whisper 本地转写）----
    private SherpaAsr asr;
    private final AsrVoice voice = new AsrVoice();
    private LinearLayout recBar;
    private TextView langBtn;                 // 输入区左侧：语种选择器（只在录音时出现）
    private boolean forceMic;                 // 切完语种先把键复位成话筒：接着录，不用先清输入框
    private boolean settingText;              // 程序往输入框写字时，别把 forceMic 清掉
    private TextView recTime;
    private RecWave recWave;
    private View recDot;
    private FrameLayout fieldBox;
    private LinearLayout recRow;
    private FrameLayout recTrash, recStop;
    private boolean liveAsr;          // 这一轮录音走流式（边说边出字）
    private String livePrefix = "";   // 开录时输入框里已有的字，实时文本接在它后面
    private TextView asrTip;
    private View micIcon, arrowIcon, stopIcon, spinIcon;
    private static final long REC_WATCHDOG_MS = 6000L;
    private volatile long watchdogTick = 0L;
    private android.animation.ObjectAnimator spin;
    private final List<Float> peaks = new ArrayList<>();
    private boolean recording = false;
    private boolean asrBusy = false;
    private boolean asrTried = false;   // 用户点过话筒，失败才值得弹层
    private android.graphics.drawable.StateListDrawable sendBg;
    private android.graphics.drawable.StateListDrawable sendRed;
    // 按住说话：320ms 之内抬起算「点一下」，之后算「按住」
    private static final long HOLD_MS = 320;
    private boolean recTap = false;      // 点按模式录音中：松开手指不结束，再点一次才结束
    private boolean recHold = false;      // 长按模式录音中：一松手就结束并发送
    private boolean recWillCancel = false;// 手指已经拖到垃圾桶上方
    private Runnable holdTask;
    private boolean lastTrashOn = false;
    private android.animation.ObjectAnimator dotAnim;
    private Runnable tipTask;

    /** 解密前要的成员设备列表，取一次就够，别每条消息都打一次接口。 */
    private List<Object> membersForKeys() {
        if (cachedMembers.isEmpty()) {
            try {
                cachedMembers = api.members(convId);
            } catch (Exception ignored) {
            }
        }
        return cachedMembers;
    }

    private void markReadSoft() {
        if (api == null || lastSeq <= 0) return;
        long now = System.currentTimeMillis();
        if (now - lastReadSent < 1500) return;
        lastReadSent = now;
        api.markRead(convId, lastSeq);
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.statusBar(this, Ui.CARD, true);
        session = Session.load();
        if (session == null) {
            finish();
            return;
        }
        convId = getIntent().getStringExtra("conv");
        title = getIntent().getStringExtra("title");
        avatarUrl = getIntent().getStringExtra("avatar");
        String ck = getIntent().getStringExtra("kind");
        if (ck != null && !ck.isEmpty()) convKind = ck;
        // 从通知点进来时 intent 里没有 kind：用上次进这个会话记下来的
        if (convKind.isEmpty()) {
            String cached = LocalStore.get(this).getKv("kind:" + convId);
            if (cached != null && !cached.isEmpty()) convKind = cached;
        }
        if (title == null || title.isEmpty()) title = "会话";
        clearedSeq = readCleared();
        buildUi();
        syncSide();
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Crypto.Identity id = Crypto.loadOrCreateIdentity();
                    deviceId = id.id;
                    api = new ImApi(session.accessToken, id);
                    try {
                        api.registerDevice();
                    } catch (Exception ignored) {
                    }
                    askPresence();
                    // 先把上次缓存的画出来（离线也有内容），再去拉新的；有缓存就只拉增量
                    restoreLocal();
                    fetch(lastSeq == 0);
                } catch (Exception e) {
                    toast("打开会话失败：" + e.getMessage());
                }
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        polling = true;
        VISIBLE_CONV = convId;
        // 从权限弹窗、锁屏、别的页面回来：底栏按当前状态重算一次，不留半截
        applyComposer();
        // 进来看了：这个会话那条通知必须撤掉，别留在通知栏里；
        // 同时把「已经通知到哪」推上去，否则退出去以后补拉还会把它重弹一次
        Notifier.clearConv(this, convId);
        if (lastSeq > 0) MsgService.markNotified(this, convId, lastSeq);
        // 常驻通知退回「正在后台监听」（关了后台连接就没这条通知）
        if (MsgService.isEnabled(this)) Notifier.idle(this);
        connectWs();
        scheduleFallback();
        // 流式语音引擎提前读进内存：第一次点话筒就不用再等那一两秒
        if (SherpaAsr.liveReady(this)) {
            if (asr == null) asr = new SherpaAsr(this, asrListener);
            asr.warmLive();
        } else if (AsrDownload.complete(this)) {
            // 选的是整段模型（Whisper）：也提前把引擎读起来，松手后一秒内就出字
            if (asr == null) asr = new SherpaAsr(this, asrListener);
            asr.warm();
        }
        // 会话里随时可能落下新 epoch 的密钥，顺手触发一次续备份（内部有 5 分钟节流）
        MainActivity.pokeBackup();
    }

    @Override
    protected void onStop() {
        super.onStop();
        // 页面不在前台了，麦克风不该再被这个页面握着
        voice.abortIfHolding();
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 录音时切后台（按 Home、来电、跳授权页）：ACTION_UP / ACTION_CANCEL 都不会再来，
        // 麦克风就一直被这一个页面占着。这里直接按「取消」处理，并立刻释放录音器。
        if (holdTask != null) {
            Ui.ui.removeCallbacks(holdTask);
            holdTask = null;
        }
        if (recording) {
            recording = false;
            voice.abort();
            leaveRecUi();
            tip("已取消", 1200);
        }
        polling = false;
        if (convId != null && convId.equals(VISIBLE_CONV)) VISIBLE_CONV = null;
        closeWs();
    }

    // ---------------- 骨架 ----------------

    private void buildUi() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);

        // 顶栏：.chat-header。高度和其它页面一样是 68（网页 .chat-header 只是覆盖了
        // --yn-header-padding，而沉浸式变体根本不读这个变量，所以仍然是 68 / 左右 18），
        // 元素间距按 .header-inner 的 gap:16px。
        LinearLayout bar = Ui.headerBar(this);
        bar.setBackgroundColor(Ui.CARD);

        FrameLayout backBox = new FrameLayout(this);
        backBox.setBackground(Ui.pressable(Ui.ACCENT_SOFT, 0xFFD8E5DD, 12, this));
        backBox.addView(Ui.icon(this, Ui.IC_BACK, 18, Ui.ACCENT),
                new FrameLayout.LayoutParams(Ui.dp(this, 18), Ui.dp(this, 18), Gravity.CENTER));
        backBox.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(backBox, new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36)));

        Ui.AvatarView avatarTop = new Ui.AvatarView(this, title, Ui.dp(this, 38));
        avatarTop.setAvatar(avatarUrl);
        LinearLayout.LayoutParams avlp = new LinearLayout.LayoutParams(Ui.dp(this, 38), Ui.dp(this, 38));
        avlp.leftMargin = Ui.dp(this, 16);
        bar.addView(avatarTop, avlp);

        LinearLayout nameBox = Ui.column(this);
        nameBox.setPadding(0, 0, Ui.dp(this, 6), 0);
        nameView = Ui.text(this, title, 16, Ui.TEXT, Ui.W800);   // 网页 .chat-title：800
        nameView.setSingleLine(true);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        nameBox.addView(nameView);
        // 副标题：在线/离线小圆点 + 文字（网页 .chat-sub .ondot/.offdot）
        LinearLayout subRow = Ui.row(this);
        subRow.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = Ui.dot(this, Ui.OFFLINE, 7);
        statusDot.setVisibility(View.GONE);
        subRow.addView(statusDot);
        statusLabel = Ui.text(this, "端到端加密", 12, Ui.SUB, Typeface.NORMAL);
        statusLabel.setSingleLine(true);
        statusLabel.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams slp0 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp0.leftMargin = Ui.dp(this, 5);
        subRow.addView(statusLabel, slp0);
        nameBox.addView(subRow);
        bar.addView(nameBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        // 网页点顶栏标题会打开群详情（成员 / 移出 / 加人），单聊点了没反应
        View.OnClickListener openGroup = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isGroup()) openGroupSheet();
            }
        };
        nameBox.setOnClickListener(openGroup);
        avatarTop.setOnClickListener(openGroup);


        // 右上角三个点 → 聊天信息（微信同位置）。群聊单聊都进同一个页面。
        FrameLayout more = new FrameLayout(this);
        more.setBackground(Ui.pressable(0x00000000, Ui.ACCENT_SOFT, 10, this));
        more.addView(Ui.icon(this, Ui.IC_MORE, 17, Ui.SUB),
                new FrameLayout.LayoutParams(Ui.dp(this, 17), Ui.dp(this, 17), Gravity.CENTER));
        more.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent i = new Intent(ChatActivity.this, ChatInfoActivity.class);
                i.putExtra("conv", convId);
                i.putExtra("title", title);
                i.putExtra("avatar", avatarUrl);
                i.putExtra("kind", isGroup() ? "group" : "dm");
                startActivityForResult(i, 1002);
            }
        });
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(Ui.dp(this, 30), Ui.dp(this, 30));
        mlp.leftMargin = Ui.dp(this, 4);
        bar.addView(more, mlp);
        root.addView(bar);
        root.addView(Ui.hLine(this));

        // 消息区：滚动区 + 右下「回到最新」
        FrameLayout area = new FrameLayout(this);
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        feed = Ui.column(this);
        feed.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        scroll.addView(feed);
        area.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        downBtn = new FrameLayout(this);
        android.graphics.drawable.GradientDrawable circle = Ui.round(Ui.CARD, 20, this);
        circle.setStroke(Math.max(1, Ui.dp(this, 0.7f)), Ui.LINE);
        downBtn.setBackground(circle);
        downBtn.setElevation(Ui.dp(this, 4));
        downBtn.addView(Ui.icon(this, Ui.IC_DOWN, 18, Ui.TEXT),
                new FrameLayout.LayoutParams(Ui.dp(this, 18), Ui.dp(this, 18), Gravity.CENTER));
        downBtn.setVisibility(View.GONE);
        downBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                scroll.fullScroll(View.FOCUS_DOWN);
            }
        });
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(Ui.dp(this, 40), Ui.dp(this, 40),
                Gravity.END | Gravity.BOTTOM);
        dlp.rightMargin = Ui.dp(this, 18);
        dlp.bottomMargin = Ui.dp(this, 14);
        area.addView(downBtn, dlp);
        root.addView(area, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        scroll.setOnScrollChangeListener(new View.OnScrollChangeListener() {
            @Override
            public void onScrollChange(View v, int sx, int sy, int osx, int osy) {
                if (downBtn == null) return;
                downBtn.setVisibility(nearBottom() ? View.GONE : View.VISIBLE);
            }
        });

        // 正在输入：网页是 comser 上方独立一行（.typing，高 18px）
        typingRow = Ui.text(this, "", 12.5f, Ui.SUB, Typeface.NORMAL);
        typingRow.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), 0);
        typingRow.setSingleLine(true);
        root.addView(typingRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 18)));

        root.addView(Ui.hLine(this));
        LinearLayout barBottom = Ui.row(this);
        barBottom.setBackgroundColor(Ui.CARD);
        barBottom.setGravity(Gravity.BOTTOM);
        barBottom.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 12));

        // 输入框左侧：语种选择器。录音时想换语言，点一下就地切，不用跑设置页。
        langBtn = Ui.text(this, shortName(AsrModel.sel(this)) + " ▾", 13f, Ui.ACCENT, Typeface.BOLD);
        langBtn.setGravity(Gravity.CENTER);
        langBtn.setPadding(Ui.dp(this, 13), 0, Ui.dp(this, 13), 0);
        langBtn.setBackground(Ui.pressable(Ui.ACCENT_SOFT, 0xFFD5E6DB, 15, this));
        langBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openLangPop();
            }
        });
        LinearLayout.LayoutParams lglp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 42));
        lglp.rightMargin = Ui.dp(this, 8);
        barBottom.addView(langBtn, lglp);

        FrameLayout field = new FrameLayout(this);
        fieldBox = field;
        field.setBackground(Ui.roundStroke(0xFFFFFFFF, Ui.LINE, 18, this));
        input = new EditText(this);
        input.setHint("写点什么…");
        input.setHintTextColor(Ui.SUB);
        input.setTextColor(Ui.TEXT);
        input.setTextSize(15);
        input.setBackgroundColor(0x00000000);
        input.setPadding(Ui.dp(this, 14), Ui.dp(this, 9), Ui.dp(this, 14), Ui.dp(this, 9));
        input.setMaxLines(4);
        input.setMinHeight(Ui.dp(this, 42));
        input.setIncludeFontPadding(false);
        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int st, int c, int a) {
            }

            @Override
            public void onTextChanged(CharSequence s, int st, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (!settingText) forceMic = false;
                sendState();
                long now = System.currentTimeMillis();
                if (s.length() > 0 && now - lastTypingSent > 1500) {
                    lastTypingSent = now;
                    if (ws != null) ws.send("{\"type\":\"typing\"}");
                }
            }
        });
        field.addView(input, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        final LinearLayout.LayoutParams fieldLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        barBottom.addView(field, fieldLp);

        // 录音条（网页 #recBar：高 42 / 圆角 999 / 白底 / 描边 / 红点 + 波形 + 0:00,0）
        recBar = Ui.row(this);
        recBar.setGravity(Gravity.CENTER_VERTICAL);
        recBar.setBackground(Ui.roundStroke(0xFFFFFFFF, Ui.LINE, 21, this));
        recBar.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), 0);
        recDot = new View(this);
        recDot.setBackground(Ui.round(0xFFE0483D, 4, this));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(Ui.dp(this, 8), Ui.dp(this, 8));
        dotLp.rightMargin = Ui.dp(this, 10);
        recBar.addView(recDot, dotLp);
        recWave = new RecWave(this);
        recBar.addView(recWave, new LinearLayout.LayoutParams(0, Ui.dp(this, 36), 1f));
        recTime = Ui.text(this, "0:00,0", 12.5f, Ui.SUB, Typeface.NORMAL);
        recTime.setSingleLine(true);
        // 网页 .rec-time 带 font-variant-numeric:tabular-nums，数字等宽，秒数跳动时不会左右抖
        recTime.setFontFeatureSettings("tnum");
        recTime.setPadding(Ui.dp(this, 10), 0, 0, 0);
        recBar.addView(recTime);
        recBar.setVisibility(View.GONE);

        // 发送键：网页一个按钮装四个图标（mic / arrow / stop / spin），靠透明度与缩放切换
        sendBox = new FrameLayout(this);
        sendBg = Ui.pressable(Ui.ACCENT, 0xFF24493C, 15, this);
        sendRed = Ui.pressable(0xFFC0453C, 0xFFA83A32, 15, this);
        sendBox.setBackground(sendBg);
        micIcon = Ui.icon(this, Ui.IC_MIC, 18, 0xFFFFFFFF);
        arrowIcon = Ui.icon(this, Ui.IC_SEND, 20, 0xFFFFFFFF);
        stopIcon = Ui.icon(this, Ui.IC_STOP, 16, 0xFFFFFFFF);
        spinIcon = Ui.icon(this, Ui.IC_SPIN, 18, 0xFFFFFFFF);
        FrameLayout.LayoutParams ic = new FrameLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20), Gravity.CENTER);
        sendBox.addView(micIcon, ic);
        sendBox.addView(arrowIcon, new FrameLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20), Gravity.CENTER));
        sendBox.addView(stopIcon, new FrameLayout.LayoutParams(Ui.dp(this, 16), Ui.dp(this, 16), Gravity.CENTER));
        sendBox.addView(spinIcon, new FrameLayout.LayoutParams(Ui.dp(this, 18), Ui.dp(this, 18), Gravity.CENTER));
        micIcon.setAlpha(0.85f);
        arrowIcon.setAlpha(0f);
        arrowIcon.setScaleX(0.5f);
        arrowIcon.setScaleY(0.5f);
        stopIcon.setAlpha(0f);
        stopIcon.setScaleX(0.5f);
        stopIcon.setScaleY(0.5f);
        spinIcon.setAlpha(0f);
        spinIcon.setScaleX(0.5f);
        spinIcon.setScaleY(0.5f);
        /*
         * 一个按钮两套用法，跟微信对齐：
         *   点一下  → 进录音态（波形条 + 左边垃圾桶出现），再点一次结束并自动发出；
         *              录音态里点垃圾桶 = 丢掉这段，不识别。
         *   按住    → 立刻开录，松手就结束并自动发出；
         *              按住时手指拖到底部左边垃圾桶上、垃圾桶变红，松手 = 丢掉。
         *   输入框里有字 → 按钮变纸飞机，点它就是发送（跟网页一致）。
         */
        sendBox.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                // 已经靠「点一下」开着录音时，这颗键不再接收新的按下（结束走第二行方块）；
                // 但长按序列本身必须继续收 MOVE / UP，否则松手停不下来。
                if (recording && !recHold) return true;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN: {
                        if (asrBusy) return true;
                        v.animate().cancel();
                        v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start();
                        // 有草稿 = 发送键；正在点按录音 = 再点一次结束。两者都不参与长按计时
                        if (hasDraft() || recording) return true;
                        recWillCancel = false;
                        if (holdTask != null) Ui.ui.removeCallbacks(holdTask);
                        holdTask = new Runnable() {
                            @Override
                            public void run() {
                                holdTask = null;
                                if (recording || asrBusy) return;
                                if (startRec()) {
                                    recHold = true;
                                    buzz(HapticFeedbackConstants.LONG_PRESS);
                                    tip("松手发送", 0);
                                }
                            }
                        };
                        Ui.ui.postDelayed(holdTask, HOLD_MS);
                        return true;
                    }
                    case MotionEvent.ACTION_MOVE: {
                        if (!recHold || !recording) return true;
                        boolean over = overTrash(e);
                        if (over != recWillCancel) {
                            recWillCancel = over;
                            markTrash(over);
                            tip(over ? "松手取消" : "松手发送", 0);
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL: {
                        if (holdTask != null) {
                            Ui.ui.removeCallbacks(holdTask);
                            holdTask = null;
                        }
                        boolean aborted = e.getActionMasked() == MotionEvent.ACTION_CANCEL;
                        v.animate().cancel();
                        v.animate().scaleX(1f).scaleY(1f).setDuration(110).start();
                        if (recHold) {                       // 长按：抬手即结束
                            recHold = false;
                            boolean cancel = aborted || recWillCancel;
                            recWillCancel = false;
                            markTrash(false);
                            if (recording) stopRec(cancel);
                            return true;
                        }
                        if (aborted) return true;
                        if (recording) {                     // 点按：再点一次 = 说完了
                            stopRec(overTrash(e));
                            return true;
                        }
                        if (hasDraft()) {
                            doSend();
                        } else if (startRec()) {
                            recTap = true;
                            buzz(HapticFeedbackConstants.VIRTUAL_KEY);
                            tip("再点一下结束", 1800);
                        }
                        return true;
                    }
                }
                return false;
            }
        });
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(Ui.dp(this, 42), Ui.dp(this, 42));
        sendLp.leftMargin = Ui.dp(this, 8);
        barBottom.addView(sendBox, sendLp);
        root.addView(barBottom);

        /*
         * 录音时的第二行（手绘草图那张）：[垃圾桶] [频谱波形] [方块=结束]
         *
         * 上面第一行始终是「输入框 + 右边一个键」：没字时是话筒，有字时是发送箭头。
         * 录音中途那个键按不下去 —— 结束要用下面这个方块，免得一紧张把半句话发出去。
         */
        recRow = Ui.row(this);
        recRow.setBackgroundColor(Ui.CARD);
        recRow.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 10));

        recTrash = new FrameLayout(this);
        recTrash.setBackground(Ui.pressable(0xFFFBE9E7, 0xFFF3D6D2, 15, this));
        recTrash.addView(Ui.icon(this, Ui.IC_TRASH, 18, 0xFFC0453C),
                new FrameLayout.LayoutParams(Ui.dp(this, 18), Ui.dp(this, 18), Gravity.CENTER));
        recTrash.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (recording) stopRec(true);
            }
        });
        LinearLayout.LayoutParams rtlp = new LinearLayout.LayoutParams(Ui.dp(this, 42), Ui.dp(this, 42));
        rtlp.rightMargin = Ui.dp(this, 8);
        recRow.addView(recTrash, rtlp);

        recRow.addView(recBar, new LinearLayout.LayoutParams(
                0, Ui.dp(this, 42), 1f));

        recStop = new FrameLayout(this);
        recStop.setBackground(Ui.pressable(0xFFC0453C, 0xFFA83A32, 15, this));
        recStop.addView(Ui.icon(this, Ui.IC_STOP, 16, 0xFFFFFFFF),
                new FrameLayout.LayoutParams(Ui.dp(this, 16), Ui.dp(this, 16), Gravity.CENTER));
        recStop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (recording) stopRec(false);
            }
        });
        LinearLayout.LayoutParams rslp = new LinearLayout.LayoutParams(Ui.dp(this, 42), Ui.dp(this, 42));
        rslp.leftMargin = Ui.dp(this, 8);
        recRow.addView(recStop, rslp);

        recRow.setVisibility(View.GONE);
        root.addView(recRow);

        // 顶部浮提示（网页 .asr-tip：深色胶囊，贴顶 14px，2s 后淡出）
        asrTip = Ui.text(this, "", 12.5f, 0xFFFFFFFF, Typeface.NORMAL);
        asrTip.setGravity(Gravity.CENTER);
        asrTip.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        asrTip.setBackground(Ui.round(0xF2182622, 21, this));
        asrTip.setAlpha(0f);
        asrTip.setVisibility(View.GONE);
        FrameLayout.LayoutParams tipLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        tipLp.topMargin = Ui.dp(this, 14);
        area.addView(asrTip, tipLp);


        spin = android.animation.ObjectAnimator.ofFloat(spinIcon, "rotation", 0f, 360f);
        spin.setDuration(900);
        spin.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        spin.setInterpolator(new android.view.animation.LinearInterpolator());

        sendState();
        setContentView(root);
    }

    // ---------------- 语音输入（录音 → 本地 whisper 转写）----------------

    private void buzz(int kind) {
        if (sendBox == null) return;
        sendBox.performHapticFeedback(kind, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
    }

    private boolean hasDraft() {
        return input != null && input.getText().toString().trim().length() > 0;
    }

    /**
     * 一个按钮四个状态：没字说话筒、有字说纸飞机、录音说停止方块、识别中转圈。
     *
     * 以前是四个图标都挂在同一个 FrameLayout 里靠 alpha 交叉淡入淡出，两个动画
     * 一交叠就会出现「半截话筒 + 一条竖线」的鬼影，而且一旦某个动画被 cancel
     * 卡在中途，按钮会永久停在那张错位的图上。现在改成互斥：不是当前状态的那几个
     * 直接 GONE，只有该出现的那个才做动画。
     */
    private void sendState() {
        if (sendBox == null) return;
        View show;
        float target;
        if (asrBusy) {
            show = spinIcon;
            target = 1f;
        } else if (hasDraft() && !forceMic) {
            show = arrowIcon;
            target = 1f;
        } else {
            show = micIcon;
            target = 0.85f;
        }
        View[] all = {micIcon, arrowIcon, stopIcon, spinIcon};
        for (View v : all) {
            if (v == null) continue;
            if (v == show) {
                v.animate().cancel();
                v.setVisibility(View.VISIBLE);
                if (Math.abs(v.getAlpha() - target) > 0.01f
                        || v.getScaleX() < 0.99f) {
                    v.animate().alpha(target).scaleX(1f).scaleY(1f)
                            .setDuration(170)
                            .setInterpolator(new android.view.animation.DecelerateInterpolator())
                            .start();
                }
            } else {
                v.animate().cancel();
                v.setAlpha(0f);
                v.setScaleX(0.5f);
                v.setScaleY(0.5f);
                v.setVisibility(View.GONE);
            }
        }
        sendBox.setBackground(asrBusy ? sendRed : sendBg);
        if (spin != null) {
            if (asrBusy) {
                if (!spin.isStarted()) spin.start();
            } else {
                spin.cancel();
                spinIcon.setRotation(0f);
            }
        }
    }

    /** 长按录音时手指是否落在左边垃圾桶上（外扩 14dp，手指比图标粗）。 */
    private boolean overTrash(MotionEvent e) {
        /*
         * 垃圾桶在第二行那颗 recTrash 上（第一行左边现在是语种按钮，不再放垃圾桶）。
         * 旧版这里量的是第一行的槽，而那个槽一录音就 GONE、getWidth() 是 0，
         * 坐标也早过期 —— 于是拖到底下垃圾桶永远判不到。
         */
        View box = recTrash;
        if (box == null || !recording) return false;
        if (box.getVisibility() != View.VISIBLE) return false;
        int[] loc = new int[2];
        box.getLocationOnScreen(loc);
        int pad = Ui.dp(this, 18);        // 手指不是像素点，留一指宽的容差
        float x = e.getRawX(), y = e.getRawY();
        return x >= loc[0] - pad && x <= loc[0] + box.getWidth() + pad
                && y >= loc[1] - pad && y <= loc[1] + box.getHeight() + pad;
    }

    /** 拖到垃圾桶上方时把它点亮，给一个「松手就丢」的确认。 */
    private void markTrash(boolean on) {
        if (recTrash == null || !recording) return;
        boolean wasOn = lastTrashOn;
        lastTrashOn = on;
        recTrash.setBackground(on
                ? Ui.pressable(0xFFF7CFC9, 0xFFEFB3AC, 15, this)
                : Ui.pressable(0xFFFBE9E7, 0xFFF3D6D2, 15, this));
        recTrash.animate().cancel();
        recTrash.animate().scaleX(on ? 1.1f : 1f).scaleY(on ? 1.1f : 1f)
                .setDuration(120).start();
        if (on && !wasOn) buzz(HapticFeedbackConstants.VIRTUAL_KEY);
    }

    /**
     * 网页的红点是一句 CSS：animation:recordBlink 1.4s infinite，
     * 0% opacity 1 → 50% opacity .2 → 100% opacity 1，也就是「1.4 秒往返一次」。
     * 以前这里用 animate().withEndAction 递归重排，每 700ms 靠 Handler 再发一次，
     * 节奏会被消息队列拖，跟网页对不上；改成一条 REVERSE 的无限动画，
     * 时长 700ms × 去回 = 1.4s，插值器也照 CSS 的 ease 选加速-减速。
     */
    private void startDot() {
        if (recDot == null) return;
        if (dotAnim != null) dotAnim.cancel();
        recDot.setAlpha(1f);
        dotAnim = android.animation.ObjectAnimator.ofFloat(recDot, "alpha", 1f, 0.2f);
        dotAnim.setDuration(700);
        dotAnim.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        dotAnim.setRepeatMode(android.animation.ValueAnimator.REVERSE);
        dotAnim.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
        dotAnim.start();
    }

    private void stopDot() {
        if (dotAnim != null) {
            dotAnim.cancel();
            dotAnim = null;
        }
        if (recDot != null) recDot.setAlpha(1f);
    }

    private void tip(final String text, final int ms) {
        if (asrTip == null) return;
        asrTip.setText(text);
        asrTip.setVisibility(View.VISIBLE);
        asrTip.animate().cancel();
        asrTip.animate().alpha(1f).setDuration(200).start();
        if (tipTask != null) Ui.ui.removeCallbacks(tipTask);
        tipTask = null;
        if (ms > 0) {
            tipTask = new Runnable() {
                @Override
                public void run() {
                    asrTip.animate().alpha(0f).setDuration(200).withEndAction(new Runnable() {
                        @Override
                        public void run() {
                            if (asrTip.getAlpha() < 0.05f) asrTip.setVisibility(View.GONE);
                        }
                    }).start();
                }
            };
            Ui.ui.postDelayed(tipTask, ms);
        }
    }

    /**
     * 底栏的唯一状态源：输入框 / 录音条 / 左侧槽 / 发送键，每次都由这一个函数一起定。
     *
     * 以前是 enterRec 逐条改、leaveRecUi 再逐条改回来，中间任何一步没跑到（异常、
     * 切后台、群成员信息刷新的重入），底栏就会停在「输入框没了、录音条也没出来」
     * 的半截状态 —— 只剩一个红色发送键。现在无论从哪条路来，重算一遍都能自愈。
     */
    private void applyComposer() {
        if (fieldBox != null) {
            /*
             * 输入框永远在：第一行就是「输入框 + 右边一颗键」。
             * 之前这里是 !recording || liveAsr —— 流式模型没下好时 liveAsr 是 false，
             * 一按录音输入框就连同左槽一起消失，第一行只剩那颗键甩到最左边，
             * 看着就是「底栏崩了」。没字的时候给个提示就够，不必把框藏起来。
             */
            boolean wantVisible = true;
            boolean wasVisible = fieldBox.getVisibility() == View.VISIBLE;
            fieldBox.setVisibility(wantVisible ? View.VISIBLE : View.GONE);
            // 录音结束 → 输入框从下面弹上来一行（微信的语音转文字就是这么收场的）
            if (wantVisible && !wasVisible) popFieldUp();
            // 权重每次都钉一遍：横向 weight=1 丢了就会变成 0 宽（看不见的输入框）
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            fieldBox.setLayoutParams(lp);
        }
        if (langBtn != null) {
            // 平时不占视线，录音时才在垃圾桶正上方露出来（INVISIBLE 占位，输入框宽度不跳）
            langBtn.setVisibility(recording ? View.VISIBLE : View.INVISIBLE);
        }
        showRecRow(recording);
        // recBar 建的时候是 GONE（当时它还挂在输入栏里），挪进第二行后必须跟着放出来，
        // 否则第二行就只剩垃圾桶和红方块、中间一条空的 —— 上一版正是这个 bug。
        if (recBar != null) {
            recBar.setVisibility(recording ? View.VISIBLE : View.GONE);
        }
        // 录音时第一行右侧那颗键让位：结束只剩第二行那颗红方块，一个动作一个位置
        if (sendBox != null) {
            sendBox.setVisibility(recording ? View.INVISIBLE : View.VISIBLE);
        }
        if (input != null) {
            String h = input.getHint() == null ? "" : input.getHint().toString();
            boolean has = !input.getText().toString().trim().isEmpty();
            if (recording && !has && !"正在听…说完点下面方块".equals(h)) {
                input.setHint("正在听…说完点下面方块");
            } else if (!recording && ("正在听…说完点下面方块".equals(h) || "正在识别…".equals(h))
                    && !asrBusy) {
                input.setHint("写点什么…");
            }
        }
        if (sendBox != null) {
            /*
             * 只淡出，绝不能 setEnabled(false)：那颗键正被手指按着的时候把它关掉，
             * Android 会立刻取消这条触摸序列，后面的 MOVE / UP 就都收不到了 ——
             * 长按开启后松手不停、拖到垃圾桶不取消，全是这么来的。
             */
            sendBox.setAlpha(recording ? 0.45f : 1f);
        }
        sendState();
    }

    /** 输入框从底栏位置轻推上来：位移 16dp + 淡入，220ms，和页面的其他过渡一个节奏。 */
    private void popFieldUp() {
        if (fieldBox == null) return;
        fieldBox.animate().cancel();
        fieldBox.setAlpha(0f);
        fieldBox.setTranslationY(Ui.dp(this, 16));
        fieldBox.animate().alpha(1f).translationY(0f).setDuration(220)
                .setInterpolator(new android.view.animation.DecelerateInterpolator())
                .start();
    }

    /** 会话类型定下来之后再同步一次（进来时 kind 可能要靠接口才知道）。 */
    private void syncSide() {
        applyComposer();
    }

    /** 语种按钮上的字：短到不挤，又能一眼认出是哪种语言。 */
    private static String shortName(AsrModel m) {
        String n = m == null ? "" : m.name;
        if (n.startsWith("中文")) return "中文";
        if (n.startsWith("英文")) return "英文";
        if (n.startsWith("中英")) return "中英";
        if (n.startsWith("多语种")) return "多语种";
        return n.length() > 4 ? n.substring(0, 4) : n;
    }

    private void syncLangBtn() {
        if (langBtn == null) return;
        langBtn.setText(shortName(AsrModel.sel(this)) + " ▾");
    }

    /** 底栏点语种：常说的几种列出来，已下载的点了立刻生效，没下的就地开始下。 */
    private void openLangPop() {
        if (langBtn == null) return;
        final String[] ids = {"tiny-zh", "tiny-yue", "tiny-ja", "tiny-ko",
                "bien", "en", "tiny-en-es-it-pt", "whisper"};
        final LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 16, this));
        card.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
        final String cur = AsrModel.selId(this);
        final int w = Ui.dp(this, 236);
        final android.widget.PopupWindow pop = new android.widget.PopupWindow(
                card, w, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        pop.setBackgroundDrawable(Ui.round(0xFFFFFFFF, 16, this));
        pop.setOutsideTouchable(true);
        pop.setElevation(Ui.dp(this, 12));
        for (int i = 0; i < ids.length; i++) {
            final AsrModel m = AsrModel.byId(ids[i]);
            final boolean on = m.id.equals(cur);
            final boolean has = AsrDownload.complete(this, m);
            LinearLayout r = Ui.row(this);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(Ui.dp(this, 14), Ui.dp(this, 11), Ui.dp(this, 14), Ui.dp(this, 11));
            if (on) r.setBackground(Ui.round(0xFFF1F7F4, 12, this));
            TextView n = Ui.text(this, m.name, 14.5f, on ? Ui.ACCENT : Ui.TEXT,
                    on ? Typeface.BOLD : Typeface.NORMAL);
            r.addView(n, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            String tag = has ? (on ? "使用中" : "") : AsrDownload.human(m.total());
            if (!tag.isEmpty()) {
                TextView st = Ui.text(this, tag, 11.5f, Ui.SUB, Typeface.NORMAL);
                st.setPadding(Ui.dp(this, 8), 0, 0, 0);
                r.addView(st);
            }
            r.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    pop.dismiss();
                    if (has) {
                        switchAsrModel(m);
                    } else {
                        confirmDownload(m);
                    }
                }
            });
            card.addView(r);
        }
        card.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        pop.showAsDropDown(langBtn, 0, -(langBtn.getHeight() + card.getMeasuredHeight()));
    }

    /** 录音条进出：淡入 + 从下往上 10dp，别让它硬生生蹦出来。 */
    private void showRecRow(boolean on) {
        if (recRow == null) return;
        if (on) {
            if (recRow.getVisibility() == View.VISIBLE) return;
            recRow.setVisibility(View.VISIBLE);
            recRow.setAlpha(0f);
            recRow.setTranslationY(Ui.dp(this, 10));
            recRow.animate().alpha(1f).translationY(0f).setDuration(190)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
        } else {
            if (recRow.getVisibility() != View.VISIBLE) return;
            recRow.animate().alpha(0f).translationY(Ui.dp(this, 10)).setDuration(140)
                    .setInterpolator(new android.view.animation.AccelerateInterpolator())
                    .withEndAction(new Runnable() {
                        @Override
                        public void run() {
                            if (!recording) recRow.setVisibility(View.GONE);
                        }
                    }).start();
        }
    }

    /**
     * 换语种。录音中点它就等于「这段到这里」：先把这一段收掉，再换引擎，
     * 然后把右下角那颗键复位成话筒 —— 想接着说，直接按它。
     */
    private void switchAsrModel(final AsrModel m) {
        if (m == null) return;
        if (!AsrDownload.complete(this, m)) {
            confirmDownload(m);
            return;
        }
        if (recording) {
            stopRec(false);
            Ui.ui.postDelayed(new Runnable() {
                @Override
                public void run() {
                    applyModel(m);
                }
            }, 320);
            return;
        }
        applyModel(m);
    }

    private void applyModel(AsrModel m) {
        boolean changed = !m.id.equals(AsrModel.selId(this));
        if (changed) {
            AsrModel.select(this, m.id);
            SherpaAsr.dropCache();
            if (asr != null) {
                try {
                    asr.liveAbort();
                } catch (Throwable ignored) {
                }
            }
            asr = null;
        }
        syncLangBtn();
        forceMic = true;
        applyComposer();
        sendState();
        tip(changed ? ("已切到" + m.name + "，按话筒接着说") : ("还是" + m.name), 1800);
    }

    private void confirmDownload(final AsrModel m) {
        final android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 10));
        card.addView(Ui.text(this, "切换到「" + m.name + "」？", 16.5f, Ui.TEXT, Typeface.BOLD));
        TextView body = Ui.text(this, "这个语种还没下载，要先下 " + AsrDownload.human(m.total())
                + "。下完自动切过去，识别全在本机跑，音频不出设备。", 13.5f, Ui.SUB, Typeface.NORMAL);
        body.setLineSpacing(Ui.dp(this, 5), 1f);
        body.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 14));
        card.addView(body);
        TextView go = Ui.text(this, "下载并切换（" + AsrDownload.human(m.total()) + "）",
                14.5f, 0xFFFFFFFF, Typeface.BOLD);
        go.setGravity(Gravity.CENTER);
        go.setPadding(0, Ui.dp(this, 13), 0, Ui.dp(this, 13));
        go.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 14, this));
        go.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
                downloadModel(m);
            }
        });
        card.addView(go);
        TextView later = Ui.text(this, "再说", 13.5f, Ui.SUB, Typeface.NORMAL);
        later.setGravity(Gravity.CENTER);
        later.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12));
        later.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        card.addView(later);
        d.setContentView(card);
        d.show();
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            d.getWindow().setLayout(Ui.dp(this, 320), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    /** 真进到录音态才返回 true；权限没给、模型没下全都返回 false（弹层自己弹）。 */
    private boolean startRec() {
        if (recording || asrBusy) return false;
        if (!AsrVoice.granted(this)) {
            AsrVoice.ask(this, 771);
            return false;
        }
        if (!AsrDownload.complete(this)) {
            openModelSheet();
            return false;
        }
        enterRec();
        return true;
    }

    private void enterRec() {
        recording = true;
        peaks.clear();
        if (recWave != null) recWave.clear();
        if (recTime != null) recTime.setText("0:00,0");
        if (input != null) {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
        }
        liveAsr = SherpaAsr.liveReady(this);
        livePrefix = input == null ? "" : input.getText().toString().trim();
        if (liveAsr && asr == null) asr = new SherpaAsr(this, asrListener);
        if (liveAsr && asr != null) asr.liveStart();
        applyComposer();      // 输入框、录音条、按钮，一次到位
        startDot();
        watchdogTick = System.currentTimeMillis();
        Ui.ui.removeCallbacks(watchdog);
        Ui.ui.postDelayed(watchdog, REC_WATCHDOG_MS);
        // 录音的同时把引擎拉起来，两边并行，省掉录完再等模型的那几秒
        if (asr == null) {
            asr = new SherpaAsr(this, asrListener);
        }
        voice.start(this, new AsrVoice.Callback() {
            @Override
            public void onTick(final long ms, final float peak) {
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        watchdogTick = System.currentTimeMillis();
                        if (recTime != null) recTime.setText(fmtRec(ms));
                        peaks.add(peak);
                        while (peaks.size() > 800) peaks.remove(0);
                        if (recWave != null) recWave.setData(peaks);
                    }
                });
            }

            @Override
            public void onPcm(float[] pcm) {
                if (liveAsr && asr != null) asr.liveFeed(pcm);
            }

            @Override
            public void onDone(final java.io.File wav, final long ms) {
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        leaveRecUi();
                        if (wav == null) {
                            tip("已取消", 1000);
                            if (liveAsr) {
                                liveAsr = false;
                                if (asr != null) asr.liveAbort();
                            }
                            return;
                        }
                        if (liveAsr) {
                            // 流式：录音线程 finally 已经把最后一块交出来了，这里才收尾，
                            // 不能在 stopRec 里提前 finish —— 那样最后 100ms 会被丢掉。
                            if (ms < 400) {
                                liveAsr = false;
                                if (asr != null) asr.liveAbort();
                                tip("太短了，再说一次", 1400);
                                return;
                            }
                            if (asr != null) asr.liveFinish();
                            return;
                        }
                        if (ms < 900 || wav.length() < 3600) {
                            tip("太短了，再说一次", 1400);
                            return;
                        }
                        asrBusy = true;
                        sendState();
                        if (input != null && input.getText().toString().trim().isEmpty()) {
                            input.setHint("正在识别…");
                        }
                        tip("正在识别…", 0);
                        if (asr == null) {
                            asr = new SherpaAsr(ChatActivity.this, asrListener);
                        }
                        asrTried = true;
                        asr.run(wav);
                    }
                });
            }

            @Override
            public void onFail(final String msg) {
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        recording = false;
                        leaveRecUi();
                        tip(msg, 2000);
                    }
                });
            }
        });
    }

    private void stopRec(boolean cancel) {
        if (!recording) return;
        recording = false;
        voice.stop(!cancel);
        /*
         * 兜底：正常路径是工作线程自己在 finally 里 stop+release。万一它卡在
         * read() 或已经异常死掉，这里 350ms 后强制把麦克风还回去——识别用的是
         * 已经落盘的 wav，不受影响。
         */
        Ui.ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                voice.abortIfHolding();
            }
        }, 350);
        leaveRecUi();
        tip(cancel ? "已取消" : "正在识别…", cancel ? 1000 : 0);
    }

    /**
     * 录音看门狗：进录音态后如果麦克风一直没吐数据（被别的应用占着、系统把录音掐了、
     * 工作线程卡在 read() 里），就自己退出来，别把底栏留在「录音中」那一格上。
     */
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (!recording) return;
            if (System.currentTimeMillis() - watchdogTick < REC_WATCHDOG_MS - 1200) {
                Ui.ui.postDelayed(this, REC_WATCHDOG_MS - 1200);   // 还有数据进来，继续看着
                return;
            }
            recording = false;
            voice.abort();
            leaveRecUi();
            tip("麦克风没起来（可能被别的应用占着）", 2400);
        }
    };

    private void leaveRecUi() {
        recTap = false;
        recHold = false;
        recWillCancel = false;
        markTrash(false);
        stopDot();
        Ui.ui.removeCallbacks(watchdog);
        if (recWave != null) recWave.clear();
        applyComposer();
    }

    private String fmtRec(long ms) {
        long t = ms / 100;
        long m = t / 600, sec = (t / 10) % 60, d = t % 10;
        return m + ":" + (sec < 10 ? "0" + sec : String.valueOf(sec)) + "," + d;
    }

    private final SherpaAsr.Listener asrListener = new SherpaAsr.Listener() {
        @Override
        public void onState(String text) {
            if (text != null && text.length() > 0 && !"语音已就绪".equals(text)) tip(text, 0);
        }

        @Override
        public void onText(String text) {
            asrBusy = false;
            final boolean wasLive = liveAsr;
            liveAsr = false;
            if (text == null || text.trim().isEmpty()) {
                if (wasLive && input != null) {
                    settingText = true;
                    input.setText(livePrefix);
                    settingText = false;
                }
                sendState();
                tip("没听清，再说一次？", 1600);
                return;
            }
            // 流式时输入框里已经写着半句了，这里的前缀要用开录前那份，不能拿半句去拼整句
            String old = wasLive ? livePrefix : input.getText().toString();
            String merged = (old.trim().isEmpty() ? "" : old + " ") + text.trim();
            input.setHint("写点什么…");
            settingText = true;
            input.setText(merged);
            input.setSelection(merged.length());
            settingText = false;
            // setText 会触发 TextWatcher 里的 sendState，这里再显式调一次更稳
            sendState();
            // 出字之后停在输入框里，让人自己看一眼、改一改，再按发送键发出去。
            // 以前这里 180ms 后自动 doSend()，识别错一个字就直接发出去了，改都没机会改。
            tip("改好点发送", 1600);
        }

        @Override
        public void onPartial(String text) {
            if (!liveAsr || input == null) return;
            String t = text == null ? "" : text.trim();
            String merged;
            if (livePrefix.isEmpty()) merged = t;
            else merged = t.isEmpty() ? livePrefix : livePrefix + " " + t;
            settingText = true;
            input.setText(merged);
            input.setSelection(merged.length());
            settingText = false;
        }

        @Override
        public void onError(String msg) {
            asrBusy = false;
            liveAsr = false;
            if (input != null && input.getText().toString().trim().isEmpty()) {
                input.setHint("写点什么…");
            }
            sendState();
            final String m = msg == null ? "未知错误" : msg;
            boolean engine = m.contains("Unexpected token") || m.contains("SyntaxError")
                    || m.contains("语法") || m.contains("is not a function")
                    || m.contains("Failed to fetch") || m.contains("import")
                    || m.contains("WebView");
            if (engine && asrTried) {
                tip("语音引擎没跑起来", 1500);
                showAsrErrorSheet(m);
            } else if (engine) {
                // 只是后台预热失败，别在用户没打算说话时弹层
                tip("本地语音暂不可用，点话筒看原因", 2200);
            } else {
                tip("识别失败：" + (m.length() > 46 ? m.substring(0, 46) + "…" : m), 3000);
            }
        }
    };

    /**
     * 本地语音起不来时，把真正原因摆出来：一句 "Unexpected token '='" 谁都看不懂，
     * 0.10 起转写走原生 sherpa-onnx，这条弹层只兜「模型没下全 / 原生库加载失败」。
     */
    private void showAsrErrorSheet(String raw) {
        final android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 14));

        TextView h = Ui.text(this, "本地语音引擎没能启动", 17.5f, Ui.TEXT, Ui.W800);
        card.addView(h);

        String why = asr == null ? "" : asr.blocker();
        String body;
        if (why != null) {
            body = why;
        } else {
            body = "转写是在这台手机上跑的（paraformer-zh-small · int8），音频不出设备。"
                    + "启动失败最常见的原因是模型文件没下全 —— 到「我 · 下载中心 · 语音识别资源」"
                    + "看一眼两个文件的状态，缺的补下。";
        }
        TextView b = Ui.text(this, body, 13, Ui.SUB, Ui.W400);
        b.setLineSpacing(Ui.dp(this, 4), 1.12f);
        b.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 10));
        card.addView(b);

        TextView rawTv = Ui.text(this, raw, 10.5f, Ui.SUB, Ui.W400);
        rawTv.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        rawTv.setLineSpacing(Ui.dp(this, 2), 1.08f);
        rawTv.setPadding(Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10));
        rawTv.setBackground(Ui.round(Ui.FIELD, 12, this));
        card.addView(rawTv);

        TextView ok = Ui.text(this, "知道了", 15, 0xFFFFFFFF, Ui.W700);
        ok.setGravity(Gravity.CENTER);
        ok.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 16, this));
        ok.setPadding(0, Ui.dp(this, 13), 0, Ui.dp(this, 13));
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        olp.topMargin = Ui.dp(this, 12);
        ok.setLayoutParams(olp);
        ok.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        card.addView(ok);

        d.setContentView(card);
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics m = getResources().getDisplayMetrics();
            w.setLayout((int) (m.widthPixels * 0.92f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.setCanceledOnTouchOutside(true);
        d.show();
    }

    /** 模型还没下到本机时的引导（网页是首次点话筒就边下边转，这里先问一句再下）。 */
    private void openModelSheet() {
        final android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 12));

        final AsrModel am = AsrModel.sel(this);
        TextView h = Ui.text(this, "语音模型还没下载", 17.5f, Ui.TEXT, Typeface.BOLD);
        card.addView(h);
        TextView body = Ui.text(this,
                "转写是在这台手机上跑的（" + am.name + " · " + am.kind + "），音频不出设备。"
                        + "一共 " + AsrDownload.human(am.total())
                        + (am.streaming
                        ? "，下完就是「边说边出字」：话还没说完，字已经一行一行往上走了。"
                        : "，下完松手再出字，一句话一次给全。"),
                13.5f, Ui.SUB, Typeface.NORMAL);
        body.setLineSpacing(Ui.dp(this, 5), 1f);
        body.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 14));
        card.addView(body);

        TextView go = Ui.text(this, "下载模型（" + AsrDownload.human(am.total()) + "）",
                14.5f, 0xFFFFFFFF, Typeface.BOLD);
        go.setGravity(Gravity.CENTER);
        go.setPadding(0, Ui.dp(this, 13), 0, Ui.dp(this, 13));
        go.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 14, this));
        go.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
                downloadModel(AsrModel.sel(ChatActivity.this));
            }
        });
        card.addView(go);
        TextView later = Ui.text(this, "以后再说", 13.5f, Ui.SUB, Typeface.NORMAL);
        later.setGravity(Gravity.CENTER);
        later.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12));
        later.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        card.addView(later);
        d.setContentView(card);
        d.show();
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            d.getWindow().setLayout(Ui.dp(this, 320), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void downloadModel(final AsrModel m) {
        tip("开始下载 " + m.name + "…", 0);
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                final int[] lastPct = {-1};
                try {
                    AsrDownload.download(ChatActivity.this, m, new AsrDownload.Progress() {
                        @Override
                        public void onTick(long done, long total, int index, String name) {
                            final int pct = (int) (done * 100 / Math.max(1, total));
                            if (pct == lastPct[0]) return;
                            lastPct[0] = pct;
                            final int idx = index;
                            Ui.ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    tip("下载语音模型 " + (idx + 1) + "/" + m.files.length
                                            + " · " + pct + "%", 0);
                                }
                            });
                        }

                        @Override
                        public void onFile(int index, String name, long size) {
                            Ui.ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    tip("正在下 " + name, 0);
                                }
                            });
                        }
                    });
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            switchAsrModel(m);
                        }
                    });
                } catch (final Exception e) {
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            tip("下载失败：" + e.getMessage(), 3000);
                        }
                    });
                }
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] granted) {
        super.onRequestPermissionsResult(req, perms, granted);
        if (req == 771) {
            if (granted.length > 0 && granted[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) startRec();
            else tip("没有麦克风权限，说不了话", 1800);
        }
    }

    @Override
    protected void onDestroy() {
        voice.stop(false);
        if (asr != null) {
            asr.destroy();
            asr = null;
        }
        super.onDestroy();
    }

    // ---------------- WebSocket ----------------

    private void connectWs() {
        if (ws != null) return;
        if (session == null || convId == null) return;
        try {
            String url = ImApi.IM_BASE.replace("https://", "wss://").replace("http://", "ws://")
                    + "/ws/" + convId;
            Ws.Listener l = new Ws.Listener() {
                @Override
                public void onOpen() {
                    Ui.io.execute(new Runnable() {
                        @Override
                        public void run() {
                            fetch(false);
                        }
                    });
                }

                @Override
                public void onText(String text) {
                    handleEvent(text);
                }

                @Override
                public void onClosed(final String reason) {
                    if (!polling) return;
                    Ui.ui.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (polling) {
                                closeWs();
                                connectWs();
                            }
                        }
                    }, 3000);
                }
            };
            ws = new Ws(url, session.accessToken, l);
            ws.connect();
        } catch (Exception e) {
            ws = null;
        }
    }

    private void closeWs() {
        if (ws != null) {
            ws.close();
            ws = null;
        }
    }

    private void handleEvent(String raw) {
        Map<String, Object> ev;
        try {
            ev = Json.obj(raw);
        } catch (Exception e) {
            return;
        }
        String type = Json.str(ev.get("type"), "");
        if ("message".equals(type)) {
            final Map<String, Object> msg = ImApi.asMap(ev.get("message"));
            Ui.io.execute(new Runnable() {
                @Override
                public void run() {
                    renderServerMessage(msg);
                }
            });
        } else if ("revoked".equals(type)) {
            final long seq = Json.num(ev.get("seq"), 0);
            final String who = Json.str(ev.get("sender_id"), "");
            Ui.ui.post(new Runnable() {
                @Override
                public void run() {
                    applyRevoked(seq, who, false);
                }
            });
        } else if ("presence".equals(type)) {
            List<Object> list = Json.arr(ev.get("online"));
            onlineCount = list.size();
            boolean other = false;
            for (Object o : list) {
                if (!String.valueOf(o).equals(session.userId)) other = true;
            }
            online = other;
            Ui.ui.post(new Runnable() {
                @Override
                public void run() {
                    paintSub();
                }
            });
        } else if ("read".equals(type)) {
            final String who = Json.str(ev.get("user_id"), "");
            final long seq = Json.num(ev.get("seq"), 0);
            if (!who.equals(session.userId)) {
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        markReadUpTo(seq);
                    }
                });
            }
        } else if ("typing".equals(type)) {
            final String who = Json.str(ev.get("user_id"), "");
            if (!who.equals(session.userId)) {
                typingUntil = System.currentTimeMillis() + 2500;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        showTyping();
                    }
                });
            }
        }
    }

    private void showTyping() {
        if (typingRow == null) return;
        typingRow.setText("正在输入…");
        Ui.ui.removeCallbacks(hideTypingTask);
        Ui.ui.postDelayed(hideTypingTask, 2600);
    }

    private final Runnable hideTypingTask = new Runnable() {
        @Override
        public void run() {
            if (typingRow != null && System.currentTimeMillis() >= typingUntil) typingRow.setText("");
        }
    };

    private void askPresence() {
        try {
            List<Object> on = api.presence(convId);
            boolean other = false;
            for (Object o : on) {
                if (!String.valueOf(o).equals(session.userId)) other = true;
            }
            online = other;
            onlineCount = on.size();
            if (api != null) {
                try {
                    memberCount = api.members(convId).size();
                } catch (Exception ignored) {
                }
            }
            Ui.ui.post(new Runnable() {
                @Override
                public void run() {
                    paintSub();
                }
            });
        } catch (Exception ignored) {
        }
    }

    /** 群聊判定：先信 intent 带的 kind，成员数只作为没带 kind 时的兜底。 */
    private boolean isGroup() {
        if ("group".equals(convKind)) return true;
        if ("dm".equals(convKind)) return false;
        return memberCount > 2;
    }

    /** 副标题：单聊「在线/离线 · 端到端加密」，群聊「N 人 · X 人在线 · 端到端加密」。 */
    private void paintSub() {
        syncSide();
        if (statusLabel == null) return;
        if (isGroup()) {
            // 网页：`N 人 · M 人在线 · 端到端加密`，只有真的有人在线才带绿点
            statusDot.setVisibility(onlineCount > 0 ? View.VISIBLE : View.GONE);
            statusDot.setBackground(dotDrawable(Ui.ONLINE));
            statusLabel.setText(memberCount + " 人 · " + onlineCount + " 人在线 · 端到端加密");
        } else {
            statusDot.setVisibility(View.VISIBLE);
            statusDot.setBackground(dotDrawable(online ? Ui.ONLINE : Ui.OFFLINE));
            statusLabel.setText(online ? "在线 · 端到端加密" : "离线 · 端到端加密");
        }
        statusLabel.setTextColor(Ui.SUB);
    }

    private android.graphics.drawable.GradientDrawable dotDrawable(int color) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    // ---------------- 安全码（网页 computeSecurityCode） ----------------

    // ---------------- 收发 ----------------

    /**
     * 乐观发送：先把气泡挂上去（右侧小表盘表示「正在发」），服务器回序号后再升级成单勾。
     * 以前是发完什么都不显示，等 WS 推回来才有消息——网差的时候会以为没发出去。
     */
    private void doSend() {
        final String text = input.getText().toString().trim();
        if (text.isEmpty()) return;
        input.setText("");
        final long tmp = -Math.abs(System.nanoTime());
        addBubble(text, true, System.currentTimeMillis(), tmp, session.userId);
        sendBox.setAlpha(0.55f);
        sendBox.setEnabled(false);
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                long seq = 0;
                long at = 0;
                try {
                    Map<String, Object> out = api.sendText(convId, 0, text);
                    Map<String, Object> msg = ImApi.asMap(out.get("message"));
                    seq = Json.num(msg.get("seq"), 0);
                    at = Json.num(msg.get("created_at"), System.currentTimeMillis());
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final long fs = seq;
                final long fa = at;
                final String fe = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        sendBox.setAlpha(1f);
                        sendBox.setEnabled(true);
                        if (fe != null) {
                            dropPending(tmp);
                            if (input.getText().toString().trim().isEmpty()) input.setText(text);
                            toast("发送失败：" + fe);
                            return;
                        }
                        settlePending(tmp, fs, fa, text);
                        // WS 没连上时没有推送会把这条带回来，主动补拉一次。
                        // fetch 是同步阻塞的（直接发 HTTP），不能在主线程调。
                        if (ws == null || !ws.isOpen()) {
                            Ui.io.execute(new Runnable() {
                                @Override
                                public void run() {
                                    fetch(false);
                                }
                            });
                        }
                    }
                });
            }
        });
    }

    /** 服务器给了真实序号：把临时气泡就地升级，不重新插一条（否则会闪一下）。 */
    private void settlePending(long tmp, long seq, long at, String text) {
        TextView tv = pendingBubbles.remove(tmp);
        if (tv == null || seq <= 0) return;   // 已被 WS 抢先认领
        seen.add(seq);
        if (seq > lastSeq) lastSeq = seq;
        mineBubbles.put(seq, tv);
        mineText.put(seq, text);
        mineAt.put(seq, at);
        tv.setText(metaText(text, at, true, readSeqs.contains(seq), false));
        LocalStore.get(this).save(convId, seq, session.userId, at, true, text);
    }

    /** 发失败：把那条表盘气泡摘掉，输入框内容还回去。 */
    private void dropPending(long tmp) {
        TextView tv = pendingBubbles.remove(tmp);
        if (tv == null) return;
        android.view.ViewParent p = tv.getParent();
        if (p instanceof android.view.View) feed.removeView((android.view.View) p);
    }

    /**
     * WS 先把这条推回来了：找到还在转表盘的同一个气泡直接升级成单勾，
     * 不再插第二条（网页 appendMessage 的「认领」同一套逻辑）。
     */
    private boolean claimPending(long seq, String text, long at) {
        for (Long k : new ArrayList<>(pendingBubbles.keySet())) {
            TextView tv = pendingBubbles.get(k);
            if (tv == null) continue;
            Object tag = tv.getTag();
            if (tag == null || !tag.equals(text)) continue;
            pendingBubbles.remove(k);
            seen.add(seq);
            if (seq > lastSeq) lastSeq = seq;
            mineBubbles.put(seq, tv);
            mineText.put(seq, text);
            mineAt.put(seq, at);
            // 这里可能跑在 WS 回调或 fetch 的后台线程，View 只能回主线程改
            final TextView target = tv;
            final long fs = seq;
            final long fa = at;
            final String ft = text;
            Ui.ui.post(new Runnable() {
                @Override
                public void run() {
                    target.setText(metaText(ft, fa, true, readSeqs.contains(fs), false));
                }
            });
            LocalStore.get(this).save(convId, seq, session.userId, at, true, text);
            return true;
        }
        return false;
    }

    /** 把本地缓存的消息先铺到屏幕上，网络回来再补增量。 */
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != 1002 || res != RESULT_OK) return;
        if (data != null) {
            String t = data.getStringExtra("title");
            if (t != null && !t.isEmpty()) {
                title = t;
                if (nameView != null) nameView.setText(t);
            }
        }
        // 清空过记录就按新的起点重来，否则只是刷一次缓存
        clearedSeq = readCleared();
        restartFeed();
    }

    private long readCleared() {
        String v = LocalStore.get(this).getKv("cleared:" + convId);
        if (v == null || v.isEmpty()) return 0;
        try {
            return Long.parseLong(v);
        } catch (Exception e) {
            return 0;
        }
    }

    /** 把当前会话的消息区清空重铺：内存状态、分隔线、空态都要一起复位。 */
    private void restartFeed() {
        seen.clear();
        mineBubbles.clear();
        mineText.clear();
        mineAt.clear();
        pendingBubbles.clear();
        readSeqs.clear();
        lastSeq = 0;
        lastDay = "";
        prevSender = "";
        prevAt = 0;
        emptyShown = false;
        lockNote = null;
        lockCount = 0;
        if (feed != null) feed.removeAllViews();
        restoreLocal();
        final ImApi a = api;
        if (a == null) return;
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                fetch(true);
            }
        });
    }

    private void restoreLocal() {
        List<Map<String, Object>> local = LocalStore.get(this).recent(convId, 300);
        if (local.isEmpty()) return;
        for (Map<String, Object> m : local) {
            long seq = Json.num(m.get("seq"), 0);
            if (seq <= 0 || seen.contains(seq)) continue;
            String text = Json.str(m.get("text"), null);
            if (Boolean.TRUE.equals(m.get("rev"))) {
                seen.add(seq);
                if (seq > lastSeq) lastSeq = seq;
                addRevokeLine(whoName(Json.str(m.get("sender"), "")), seq, -1);
                continue;
            }
            if (text == null || text.isEmpty()) continue;
            seen.add(seq);
            if (seq > lastSeq) lastSeq = seq;
            addBubble(text, Boolean.TRUE.equals(m.get("mine")),
                    Json.num(m.get("at"), 0), seq, Json.str(m.get("sender"), ""));
        }
        scrollToBottom();
    }

    /** 系统消息：居中的灰胶囊小字。它不属于任何人，所以不画气泡。 */
    private void addSystemLine(String text) {
        if (text == null || text.isEmpty() || feed == null) return;
        TextView t = Ui.text(this, text, 11.5f, Ui.SUB, Typeface.NORMAL);
        t.setGravity(Gravity.CENTER);
        t.setPadding(Ui.dp(this, 10), Ui.dp(this, 3), Ui.dp(this, 10), Ui.dp(this, 3));
        t.setBackground(Ui.round(0xFFF1F3F1, 9, this));
        LinearLayout wrap = Ui.row(this);
        wrap.setGravity(Gravity.CENTER);
        wrap.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
        wrap.addView(t);
        feed.addView(wrap);
        scrollToBottom();
    }

    /** uid → 显示名。撤回占位要写「谁撤回了」，群里有昵称就用昵称。 */
    private String whoName(String uid) {
        if (uid == null || uid.isEmpty()) return "对方";
        if (session != null && uid.equals(session.userId)) return "你";
        for (Object o : cachedMembers) {
            Map<String, Object> mm = ImApi.asMap(o);
            if (uid.equals(Json.str(mm.get("id"), ""))) {
                String nick = Json.str(mm.get("nickname"), "");
                if (!nick.isEmpty()) return nick;
                String un = Json.str(mm.get("username"), "");
                if (!un.isEmpty()) return un;
            }
        }
        return "对方";
    }

    /**
     * 撤回后的占位：居中一行灰字，带删除线，和系统消息同一档重量但更淡。
     * atIndex >= 0 时插回原位（撤回中段消息不能让它跳到最底）。
     */
    private void addRevokeLine(String who, long seq, int atIndex) {
        if (feed == null) return;
        TextView t = Ui.text(this, who + "撤回了一条消息", 11.5f, Ui.SUB, Typeface.NORMAL);
        t.setGravity(Gravity.CENTER);
        t.setPadding(Ui.dp(this, 10), Ui.dp(this, 3), Ui.dp(this, 10), Ui.dp(this, 3));
        t.getPaint().setFlags(t.getPaint().getFlags()
                | android.graphics.Paint.STRIKE_THRU_TEXT_FLAG);
        t.setBackground(Ui.round(0xFFF4F5F3, 9, this));
        LinearLayout wrap = Ui.row(this);
        wrap.setGravity(Gravity.CENTER);
        wrap.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
        wrap.addView(t);
        wrap.setTag("rev");
        if (atIndex >= 0 && atIndex <= feed.getChildCount()) feed.addView(wrap, atIndex);
        else feed.addView(wrap);
    }

    /** 本机撤回成功、或 WS 收到别人撤回：把那一行就地换成占位。 */
    private void applyRevoked(long seq, String sender, boolean scroll) {
        if (feed == null || seq <= 0) return;
        View row = msgRows.remove(seq);
        int idx = row == null ? -1 : feed.indexOfChild(row);
        if (row != null) feed.removeView(row);
        addRevokeLine(whoName(sender), seq, idx);
        LocalStore.get(this).revoke(convId, seq);
        mineBubbles.remove(seq);
        mineText.remove(seq);
        mineAt.remove(seq);
        pendingBubbles.remove(seq);
        seen.add(seq);
        if (scroll) scrollToBottom();
    }

    /** 撤回：先问服务端（5 分钟窗口由它判），成功才动界面。 */
    private void doRevoke(final long seq) {
        final String mid = msgIds.get(seq);
        if (api == null) return;
        if (mid == null || mid.isEmpty()) {
            toast("这条还没和服务端对上号，稍等一下再试");
            return;
        }
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    api.revokeMessage(convId, mid);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String e2 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (e2 != null) {
                            toast(e2);
                            return;
                        }
                        applyRevoked(seq, session.userId, true);
                    }
                });
            }
        });
    }

    private void renderServerMessage(Map<String, Object> m) {
        long seq = Json.num(m.get("seq"), 0);
        if (seq > 0 && seen.contains(seq)) return;
        if (seq > 0) seen.add(seq);
        long epoch = Json.num(m.get("epoch"), 0);
        String body = Json.str(m.get("body"), null);
        String iv = Json.str(m.get("iv"), null);
        String sender = Json.str(m.get("sender_id"), "");
        long at = Json.num(m.get("created_at"), 0);
        String kind = Json.str(m.get("kind"), "text");
        String mid = Json.str(m.get("id"), "");
        if (seq > 0 && !mid.isEmpty()) msgIds.put(seq, mid);
        // 系统消息是明文（只有「谁进谁出」这种），不参与解密，也不落盘
        if ("system".equals(kind)) {
            if (seq > lastSeq) lastSeq = seq;
            addSystemLine(body == null ? "" : body);
            return;
        }
        String text = null;
        if ("text".equals(kind) && body != null && iv != null) {
            try {
                api.ensureConvKey(convId, epoch, membersForKeys());
                text = api.decryptText(convId, epoch, body, iv);
            } catch (Exception ignored) {
            }
        }
        if (seq > lastSeq) lastSeq = seq;
        if (text != null) {
            LocalStore.get(this).save(convId, seq, sender, at, sender.equals(session.userId), text);
        }
        if (text != null && sender.equals(session.userId) && claimPending(seq, text, at)) {
            markReadSoft();
            return;
        }
        addBubble(text, sender.equals(session.userId), at, seq, sender);
        if (text != null) markReadSoft();
        if (!sender.equals(session.userId)) {
            Ui.ui.post(new Runnable() {
                @Override
                public void run() {
                    if (typingRow != null) typingRow.setText("");
                }
            });
        }
    }

    private void fetch(boolean initial) {
        if (loading || api == null) return;
        loading = true;
        try {
            long since = initial ? Math.max(clearedSeq, 0) : lastSeq;
            List<Object> msgs = api.messages(convId, since);
            List<Object> members = api.members(convId);
            cachedMembers = members;
            memberCount = members.size();
            // 记下来给没有 kind 的入口（通知）兜底用
            LocalStore.get(this).putKv("kind:" + convId,
                    convKind.isEmpty() ? (members.size() > 2 ? "group" : "dm") : convKind);
            for (Object o : msgs) {
                Map<String, Object> m = ImApi.asMap(o);
                long seq = Json.num(m.get("seq"), 0);
                if (seq > 0 && seen.contains(seq)) {
                    if (seq > lastSeq) lastSeq = seq;
                    continue;
                }
                if (seq > 0) seen.add(seq);
                long epoch = Json.num(m.get("epoch"), 0);
                String body = Json.str(m.get("body"), null);
                String iv = Json.str(m.get("iv"), null);
                String sender = Json.str(m.get("sender_id"), "");
                long at = Json.num(m.get("created_at"), 0);
                String kind = Json.str(m.get("kind"), "text");
                String mid = Json.str(m.get("id"), "");
                if (seq > 0 && !mid.isEmpty()) msgIds.put(seq, mid);
                if (Json.num(m.get("revoked_at"), 0) > 0) {
                    // 拉回来时这条已经撤回了：直接画占位，别去解密（密文已被清空）
                    if (seq > lastSeq) lastSeq = seq;
                    LocalStore.get(this).revoke(convId, seq);
                    addRevokeLine(whoName(sender), seq, -1);
                    continue;
                }
                if ("system".equals(kind)) {
                    if (seq > lastSeq) lastSeq = seq;
                    addSystemLine(body == null ? "" : body);
                    continue;
                }
                String text = null;
                if ("text".equals(kind) && body != null && iv != null) {
                    try {
                        api.ensureConvKey(convId, epoch, members);
                        text = api.decryptText(convId, epoch, body, iv);
                    } catch (Exception ignored) {
                    }
                }
                if (seq > lastSeq) lastSeq = seq;
                if (text != null) {
                    LocalStore.get(this).save(convId, seq, sender, at, sender.equals(session.userId), text);
                }
                // 补拉时撞上「还在转表盘」的自己：就地升级，别插第二条
                if (text != null && sender.equals(session.userId) && claimPending(seq, text, at)) continue;
                addBubble(text, sender.equals(session.userId), at, seq, sender);
            }
            api.markRead(convId, lastSeq);
            MsgService.markNotified(this, convId, lastSeq);
            if (initial) {
                final boolean none = msgs.isEmpty();
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        paintSub();
                        if (none) showEmptyChat();
                    }
                });
            }
        } catch (Exception ignored) {
        } finally {
            loading = false;
        }
    }

    /** 网页 renderEmptyChat：大色块 + 名字 + 两句说明。 */
    private void showEmptyChat() {
        if (emptyShown || feed.getChildCount() > 0) return;
        emptyShown = true;
        LinearLayout box = Ui.column(this);
        box.setGravity(Gravity.CENTER);
        box.setPadding(0, Ui.dp(this, 60), 0, 0);
        Ui.AvatarView big = new Ui.AvatarView(this, title, Ui.dp(this, 64));
        box.addView(big);
        TextView n = Ui.text(this, title, 15, Ui.TEXT, Typeface.BOLD);
        n.setGravity(Gravity.CENTER);
        n.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 4));
        box.addView(n);
        TextView s = Ui.text(this, "还没有消息，说句话开个头吧。\n内容在发送前就加密好了。", 13.5f, Ui.SUB, Typeface.NORMAL);
        s.setGravity(Gravity.CENTER);
        s.setLineSpacing(Ui.dp(this, 4), 1.12f);
        box.addView(s);
        feed.addView(box);
    }

    private void markReadUpTo(long seq) {
        for (Map.Entry<Long, TextView> e : mineBubbles.entrySet()) {
            if (e.getKey() <= seq && !readSeqs.contains(e.getKey())) {
                readSeqs.add(e.getKey());
                String base = mineText.get(e.getKey());
                Long at = mineAt.get(e.getKey());
                if (base == null) continue;
                e.getValue().setText(metaText(base, at == null ? 0 : at, true, true, false));
            }
        }
    }

    /**
     * 气泡内文字 + 右下时间（+自己的勾）。网页 meta 是 11px、透明度 .62。
     * 三态，形状全部沿用网页 SVG：表盘（发送中）/ 单勾（已送达）/ 双勾（已读）。
     * 以前是文本字符「✓」，字形随字体变、单勾双勾瞬间闪换，和网页对不上。
     */
    private SpannableStringBuilder metaText(String text, long at, boolean mine, boolean read, boolean sending) {
        SpannableStringBuilder sb = new SpannableStringBuilder(text);
        int start = sb.length();
        sb.append("   ");
        int tickStart = sb.length();
        if (mine) sb.append("  ");   // 占位，下面用 ImageSpan 盖掉
        int tickEnd = sb.length();
        sb.append(" ").append(Ui.stamp(at));
        sb.setSpan(new ForegroundColorSpan(mine ? 0x99E9F4EE : 0xFFA8A49D), start, sb.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new RelativeSizeSpan(0.74f), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (mine && tickEnd > tickStart) {
            int res = sending ? R.drawable.ic_tick_sending
                    : (read ? R.drawable.ic_tick2 : R.drawable.ic_tick);
            android.graphics.drawable.Drawable d = getResources().getDrawable(res, null).mutate();
            // 已读用网页 .ticks.read 那种淡绿，其余保持气泡内浅色
            d.setTint(read && !sending ? 0xFFA7E8C4 : 0x99E9F4EE);
            sb.setSpan(new TickSpan(d, Ui.dp(this, sending ? 9.5f : 15f),
                            Ui.dp(this, sending ? 9.5f : 8.2f)),
                    tickStart, tickEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return sb;
    }

    /**
     * 勾/表盘在文字行里的占位。用 ReplacementSpan 而不是 ImageSpan：ImageSpan 的图片
     * 不参与排版，会直接压在后面的时间上；这里由 getSize 给出真实宽度。
     */
    private static final class TickSpan extends ReplacementSpan {
        private final android.graphics.drawable.Drawable d;
        private final int w;
        private final int h;

        TickSpan(android.graphics.drawable.Drawable d, int w, int h) {
            this.d = d;
            this.w = w;
            this.h = h;
        }

        @Override
        public int getSize(Paint p, CharSequence t, int start, int end, Paint.FontMetricsInt fm) {
            if (fm != null) {
                int half = h / 2;
                if (fm.ascent > -half) fm.ascent = -half;
                if (fm.descent < half) fm.descent = half;
            }
            return w + Math.round(p.getTextSize() * 0.18f);
        }

        @Override
        public void draw(Canvas c, CharSequence t, int start, int end, float x,
                         int top, int y, int bottom, Paint p) {
            int cy = (top + bottom) / 2;
            d.setBounds((int) x, cy - h / 2, (int) x + w, cy + h / 2 + 1);
            d.draw(c);
        }
    }

    private boolean nearBottom() {
        View child = scroll.getChildAt(0);
        if (child == null) return true;
        return child.getBottom() - (scroll.getHeight() + scroll.getScrollY()) < Ui.dp(this, 120);
    }

    private void addBubble(final String text, final boolean mine, final long at, final long seq,
                           final String sender) {
        Ui.ui.post(new Runnable() {
            @Override
            public void run() {
                String day = Ui.dateCn(at);
                boolean newDay = !day.equals(lastDay);
                if (newDay) {
                    lastDay = day;
                    feed.addView(Ui.daySep(ChatActivity.this, day),
                            new LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                }
                boolean grouped = !newDay && !prevSender.isEmpty() && prevSender.equals(sender)
                        && prevAt > 0 && at - prevAt < 180 && at >= prevAt;
                prevSender = sender;
                prevAt = at;

                if (text == null) {
                    // 解不开：不摆正经气泡，连续几条收成一句提示（网页 insertLockNote）
                    lockCount++;
                    String msg = lockCount + " 条旧消息只有原设备能解开";
                    if (lockNote == null) {
                        LinearLayout wrap = Ui.row(ChatActivity.this);
                        wrap.setGravity(Gravity.CENTER);
                        wrap.setPadding(0, Ui.dp(ChatActivity.this, 6), 0, Ui.dp(ChatActivity.this, 6));
                        TextView chip = Ui.text(ChatActivity.this, msg, 12, Ui.SUB, Typeface.NORMAL);
                        chip.setPadding(Ui.dp(ChatActivity.this, 12), Ui.dp(ChatActivity.this, 5),
                                Ui.dp(ChatActivity.this, 12), Ui.dp(ChatActivity.this, 5));
                        chip.setBackground(Ui.dashed(Ui.LINE, 99, ChatActivity.this));
                        chip.setTag("locknote");
                        wrap.addView(chip);
                        feed.addView(wrap);
                        lockNote = wrap;
                        lockNote.setTag("locknote");
                    } else {
                        View chip = lockNote.getChildAt(0);
                        if (chip instanceof TextView) ((TextView) chip).setText(msg);
                    }
                    scrollToBottom();
                    return;
                }
                lockNote = null;
                lockCount = 0;

                // seq < 0 = 本机刚发出、服务器还没回序号：右侧先挂表盘
                boolean sending = mine && seq < 0;
                TextView bubble = new TextView(ChatActivity.this);
                bubble.setText(metaText(text, at, mine, mine && !sending && readSeqs.contains(seq), sending));
                bubble.setTextSize(15);
                bubble.setTextColor(mine ? Ui.BUBBLE_ME_INK : Ui.TEXT);
                bubble.setLineSpacing(Ui.dp(ChatActivity.this, 2), 1f);
                bubble.setPadding(Ui.dp(ChatActivity.this, 13), Ui.dp(ChatActivity.this, 9),
                        Ui.dp(ChatActivity.this, 13), Ui.dp(ChatActivity.this, 9));
                bubble.setBackground(Ui.bubble(mine ? Ui.BUBBLE_ME : Ui.BUBBLE_YOU,
                        mine ? 0 : 0x08000000, grouped, mine, ChatActivity.this));
                bubble.setMaxWidth((int) (getResources().getDisplayMetrics().widthPixels * 0.82f));
                bubble.setTag(text);
                final String plain = text;
                bubble.setOnLongClickListener(new View.OnLongClickListener() {
                    @Override
                    public boolean onLongClick(View v) {
                        openMsgMenu(plain, seq, at);
                        return true;
                    }
                });

                LinearLayout rowWrap = Ui.row(ChatActivity.this);
                rowWrap.setGravity(mine ? Gravity.END : Gravity.START);
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                // 网页 .msg.grouped 是 margin-top:-4px —— 同人连发时把间距收紧
                blp.topMargin = Ui.dp(ChatActivity.this, grouped ? -2 : 3);
                rowWrap.addView(bubble, blp);
                feed.addView(rowWrap);
                if (seq > 0) {
                    msgRows.put(seq, rowWrap);
                    msgSenders.put(seq, sender == null ? "" : sender);
                }

                if (mine && seq > 0) {
                    mineBubbles.put(seq, bubble);
                    mineText.put(seq, text);
                    mineAt.put(seq, at);
                } else if (mine && seq < 0) {
                    pendingBubbles.put(seq, bubble);
                }
                scrollToBottom();
            }
        });
    }

    private void scrollToBottom() {
        scroll.post(new Runnable() {
            @Override
            public void run() {
                scroll.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    /** 长按菜单：复制文字 / 这条的时间与序号 / 取消（网页 .msg-menu）。 */
    private void openMsgMenu(final String text, final long seq, final long at) {
        final android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 14, this));
        card.setPadding(Ui.dp(this, 6), Ui.dp(this, 6), Ui.dp(this, 6), Ui.dp(this, 6));

        TextView copy = menuItem("复制文字", Ui.TEXT, false);
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("YAONET", text));
                d.dismiss();
                toast("已复制");
            }
        });
        card.addView(copy);
        boolean mine = session != null && session.userId.equals(msgSenders.get(seq));
        boolean within = at > 0 && (System.currentTimeMillis() - at) <= 5 * 60 * 1000L;
        if (mine && seq > 0 && within && msgIds.containsKey(seq)) {
            TextView revoke = menuItem("撤回", 0xFFB4453C, true);
            revoke.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    d.dismiss();
                    doRevoke(seq);
                }
            });
            card.addView(revoke);
        }
        TextView tip = menuItem(seq > 0 ? "第 " + seq + " 条 · " + Ui.fullStamp(at) : Ui.fullStamp(at),
                Ui.SUB, false);
        tip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        card.addView(tip);
        TextView cancel = menuItem("取消", 0xFFB4453C, true);
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        card.addView(cancel);

        d.setContentView(card);
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics m = getResources().getDisplayMetrics();
            w.setLayout((int) (m.widthPixels * 0.46f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.setCanceledOnTouchOutside(true);
        d.show();
    }

    private TextView menuItem(String label, int color, boolean bold) {
        TextView t = Ui.text(this, label, 14, color, bold ? Typeface.BOLD : Typeface.NORMAL);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        t.setBackground(Ui.pressable(0x00000000, Ui.ACCENT_SOFT, 10, this));
        t.setSingleLine(true);
        return t;
    }

    private void scheduleFallback() {
        Ui.ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!polling) return;
                if (ws == null || !ws.isOpen()) {
                    Ui.io.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                if (api != null) fetch(false);
                            } catch (Exception ignored) {
                            }
                        }
                    });
                }
                scheduleFallback();
            }
        }, 15000);
    }

    // ---------------- 群详情（网页 #sheetGroup：成员 / 移出 / 加人） ----------------

    private void openGroupSheet() {
        if (api == null) return;
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                List<Object> ms = new ArrayList<>();
                long epoch = 0;
                String err = null;
                try {
                    ms = api.members(convId);
                    epoch = api.serverEpochOf(convId);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final List<Object> members = ms;
                final long ep = epoch;
                final String e2 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (e2 != null) {
                            Ui.sheet(ChatActivity.this, "群详情", "成员取不到：" + e2, null, "关闭", null);
                            return;
                        }
                        showGroupSheet(members, ep);
                    }
                });
            }
        });
    }

    private void showGroupSheet(final List<Object> members, final long epoch) {
        final String myId = session.userId;
        boolean owner = false;
        for (Object o : members) {
            Map<String, Object> m = ImApi.asMap(o);
            if (myId.equals(Json.str(m.get("id"), "")) && "owner".equals(Json.str(m.get("role"), ""))) {
                owner = true;
                break;
            }
        }
        final boolean iAmOwner = owner;

        final android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 12));

        LinearLayout headRow = Ui.row(this);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        final TextView h = Ui.text(this, title == null || title.isEmpty() ? "群聊" : title,
                17.5f, Ui.TEXT, Typeface.BOLD);
        h.setLetterSpacing(-0.01f);
        h.setSingleLine(true);
        h.setEllipsize(TextUtils.TruncateAt.END);
        headRow.addView(h, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (iAmOwner) {
            TextView ren = Ui.text(this, "改名", 12.5f, Ui.ACCENT, Ui.W700);
            ren.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
            ren.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    askRename(h.getText().toString(), d);
                }
            });
            headRow.addView(ren);
        }
        card.addView(headRow);

        final TextView meta = Ui.text(this, "第 " + (epoch > 0 ? epoch : 1) + " 轮密钥 · " + members.size() + " 人",
                12, Ui.SUB, Typeface.NORMAL);
        meta.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 8));
        card.addView(meta);

        ScrollView sc = new ScrollView(this);
        final LinearLayout body = Ui.column(this);
        body.setPadding(0, 0, 0, Ui.dp(this, 6));
        sc.addView(body);
        card.addView(sc, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 群主的两个开关与待审队列；非群主这块整体不出现
        final LinearLayout settingSlot = Ui.column(this);
        final LinearLayout inviteSlot = Ui.column(this);
        if (iAmOwner) {
            body.addView(settingSlot);
            body.addView(inviteSlot);
        }

        body.addView(groupHead("成员"));
        for (Object o : members) {
            Map<String, Object> m = ImApi.asMap(o);
            final String uid = Json.str(m.get("id"), "");
            String un = Json.str(m.get("username"), "");
            String nick = Json.str(m.get("nickname"), "");
            String show = nick.isEmpty() ? un : nick;
            String avatar = Json.str(m.get("avatar"), "");
            boolean me = uid.equals(myId);
            boolean isOwnerRow = "owner".equals(Json.str(m.get("role"), ""));
            String tag = (me ? "我" : null);
            if (isOwnerRow) tag = tag == null ? "群主" : tag + " · 群主";

            LinearLayout row = memberRow(show, avatar, tag);
            if (!me && iAmOwner) {
                TextView kick = Ui.text(this, "移出", 12.5f, 0xFFB4453C, Ui.W700);
                kick.setPadding(Ui.dp(this, 9), Ui.dp(this, 3), Ui.dp(this, 9), Ui.dp(this, 3));
                kick.setBackground(Ui.pressable(0x00000000, 0xFFF6E3DF, 8, this));
                kick.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        d.dismiss();
                        Ui.sheet(ChatActivity.this, "移出这个成员？",
                                "系统会换到新一轮密钥，他以后的消息就解不开了。",
                                "移出", "取消", new Runnable() {
                                    @Override
                                    public void run() {
                                        changeMember(false, uid, show);
                                    }
                                });
                    }
                });
                row.addView(kick);
            }
            body.addView(row);
        }

        body.addView(groupHead("邀请成员"));
        final EditText q = new EditText(this);
        q.setHint("搜昵称或用户名");
        q.setHintTextColor(Ui.SUB);
        q.setTextColor(Ui.TEXT);
        q.setTextSize(14);
        q.setSingleLine(true);
        q.setBackground(Ui.roundStroke(0xFFFFFFFF, Ui.LINE, 12, this));
        q.setPadding(Ui.dp(this, 12), Ui.dp(this, 9), Ui.dp(this, 12), Ui.dp(this, 9));
        body.addView(q);
        final LinearLayout addBox = Ui.column(this);
        body.addView(addBox);
        final List<Object> memRef = members;
        q.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int st, int c, int a) {
            }

            @Override
            public void onTextChanged(CharSequence s, int st, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                final String kw = s.toString().trim();
                Ui.io.execute(new Runnable() {
                    @Override
                    public void run() {
                        final List<Object> got = new ArrayList<>();
                        try {
                            got.addAll(api.searchUsers(kw, true));
                        } catch (Exception ignored) {
                        }
                        Ui.ui.post(new Runnable() {
                            @Override
                            public void run() {
                                addBox.removeAllViews();
                                java.util.Set<String> have = new HashSet<>();
                                for (Object o : memRef) have.add(Json.str(ImApi.asMap(o).get("id"), ""));
                                int n = 0;
                                for (Object o : got) {
                                    Map<String, Object> u = ImApi.asMap(o);
                                    final String uid = Json.str(u.get("id"), "");
                                    if (have.contains(uid)) continue;
                                    String un = Json.str(u.get("username"), "");
                                    String nick = Json.str(u.get("nickname"), "");
                                    final String show = nick.isEmpty() ? un : nick;
                                    LinearLayout row = memberRow(show, Json.str(u.get("avatar"), ""), null);
                                    TextView add = Ui.text(ChatActivity.this, "加入", 12.5f, Ui.ACCENT, Ui.W700);
                                    add.setPadding(Ui.dp(ChatActivity.this, 9), Ui.dp(ChatActivity.this, 3),
                                            Ui.dp(ChatActivity.this, 9), Ui.dp(ChatActivity.this, 3));
                                    add.setBackground(Ui.pressable(0x00000000, Ui.ACCENT_SOFT, 8, ChatActivity.this));
                                    add.setOnClickListener(new View.OnClickListener() {
                                        @Override
                                        public void onClick(View v) {
                                            d.dismiss();
                                            changeMember(true, uid, show);
                                        }
                                    });
                                    row.addView(add);
                                    addBox.addView(row);
                                    n++;
                                }
                                if (n == 0) {
                                    TextView none = Ui.text(ChatActivity.this, "没有可加的人", 13, Ui.SUB,
                                            Typeface.NORMAL);
                                    none.setPadding(Ui.dp(ChatActivity.this, 4), Ui.dp(ChatActivity.this, 10), 0, 0);
                                    addBox.addView(none);
                                }
                            }
                        });
                    }
                });
            }
        });

        // 底部的两个破坏性动作：退出人人都能，解散只有群主
        View line = Ui.hLine(this);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
        llp.topMargin = Ui.dp(this, 12);
        card.addView(line, llp);

        TextView leave = Ui.text(this, "退出群聊", 14f, 0xFFB4453C, Ui.W700);
        leave.setGravity(Gravity.CENTER);
        leave.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 5));
        leave.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
                Ui.sheet(ChatActivity.this, "退出这个群？",
                        iAmOwner ? "你是群主，退出后群主会交给最早加入的成员；只剩你一个人时群直接解散。"
                                : "退出后这个群不再出现在你的列表里，历史记录也读不到了。",
                        "退出", "取消", new Runnable() {
                            @Override
                            public void run() {
                                leaveGroupNow();
                            }
                        });
            }
        });
        card.addView(leave);

        if (iAmOwner) {
            TextView gone = Ui.text(this, "解散群聊", 14f, 0xFFB4453C, Ui.W700);
            gone.setGravity(Gravity.CENTER);
            gone.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 5));
            gone.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    d.dismiss();
                    Ui.sheet(ChatActivity.this, "解散这个群？",
                            "所有人都不能再发消息，群从每个人的列表里消失。这一步不可撤销。",
                            "解散", "取消", new Runnable() {
                                @Override
                                public void run() {
                                    disbandGroupNow();
                                }
                            });
                }
            });
            card.addView(gone);
        }

        TextView close = Ui.text(this, "关闭", 14.5f, Ui.SUB, Typeface.BOLD);
        close.setGravity(Gravity.CENTER);
        close.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 6));
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        card.addView(close);

        d.setContentView(card);
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            w.setLayout((int) (dm.widthPixels * 0.92f), (int) (dm.heightPixels * 0.84f));
        }
        d.setCanceledOnTouchOutside(true);
        d.show();

        if (iAmOwner) loadGroupSettings(settingSlot, inviteSlot, meta, members.size(), epoch, d);
    }

    /** 群主那一块：邀请确认开关 + 待审的进群申请。单独拉一次，进群后不重开会话也要看到。 */
    private void loadGroupSettings(final LinearLayout settingSlot, final LinearLayout inviteSlot,
                                   final TextView meta, final int count, final long epoch,
                                   final android.app.Dialog sheet) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                Map<String, Object> info = new LinkedHashMap<>();
                try {
                    info = api.groupInvites(convId);
                } catch (Exception ignored) {
                }
                final Map<String, Object> got = info;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (sheet == null || !sheet.isShowing()) return;
                        final boolean approval = Json.num(got.get("join_approval"), 0) == 1;
                        meta.setText("第 " + (epoch > 0 ? epoch : 1) + " 轮密钥 · " + count + " 人"
                                + (approval ? " · 进群需群主确认" : ""));

                        settingSlot.removeAllViews();
                        LinearLayout row = Ui.row(ChatActivity.this);
                        row.setGravity(Gravity.CENTER_VERTICAL);
                        row.setPadding(Ui.dp(ChatActivity.this, 4), Ui.dp(ChatActivity.this, 10),
                                Ui.dp(ChatActivity.this, 4), Ui.dp(ChatActivity.this, 10));
                        TextView label = Ui.text(ChatActivity.this, "进群需我确认", 14f, Ui.TEXT, Ui.W600);
                        row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                        final TextView state = Ui.text(ChatActivity.this, approval ? "开" : "关", 13f,
                                approval ? Ui.ACCENT : Ui.SUB, Ui.W700);
                        state.setPadding(Ui.dp(ChatActivity.this, 10), Ui.dp(ChatActivity.this, 3),
                                Ui.dp(ChatActivity.this, 10), Ui.dp(ChatActivity.this, 3));
                        state.setBackground(Ui.round(approval ? Ui.ACCENT_SOFT : 0xFFF1F3F1, 8, ChatActivity.this));
                        row.addView(state);
                        row.setOnClickListener(new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                Ui.io.execute(new Runnable() {
                                    @Override
                                    public void run() {
                                        String err = null;
                                        try {
                                            api.patchGroup(convId, null, !approval);
                                        } catch (Exception e) {
                                            err = e.getMessage();
                                        }
                                        final String e2 = err;
                                        Ui.ui.post(new Runnable() {
                                            @Override
                                            public void run() {
                                                if (e2 != null) {
                                                    toast("保存失败：" + e2);
                                                    return;
                                                }
                                                toast(!approval ? "已开启：成员拉人要经你同意" : "已关闭：成员拉人直接进群");
                                                sheet.dismiss();
                                                openGroupSheet();
                                            }
                                        });
                                    }
                                });
                            }
                        });
                        settingSlot.addView(row);

                        inviteSlot.removeAllViews();
                        List<Object> invites = Json.arr(got.get("invites"));
                        if (invites.isEmpty()) return;
                        inviteSlot.addView(groupHead("待确认的进群申请"));
                        for (Object o : invites) {
                            Map<String, Object> inv = ImApi.asMap(o);
                            final String invId = Json.str(inv.get("id"), "");
                            String un = Json.str(inv.get("username"), "");
                            String nick = Json.str(inv.get("nickname"), "");
                            String show = nick.isEmpty() ? un : nick;
                            LinearLayout r = memberRow(show, Json.str(inv.get("avatar"), ""), "待确认");
                            TextView yes = Ui.text(ChatActivity.this, "同意", 12.5f, Ui.ACCENT, Ui.W700);
                            yes.setPadding(Ui.dp(ChatActivity.this, 9), Ui.dp(ChatActivity.this, 3),
                                    Ui.dp(ChatActivity.this, 9), Ui.dp(ChatActivity.this, 3));
                            yes.setOnClickListener(new View.OnClickListener() {
                                @Override
                                public void onClick(View v) {
                                    review(invId, true, show, sheet);
                                }
                            });
                            TextView no = Ui.text(ChatActivity.this, "拒绝", 12.5f, Ui.SUB, Ui.W600);
                            no.setPadding(Ui.dp(ChatActivity.this, 8), Ui.dp(ChatActivity.this, 3),
                                    Ui.dp(ChatActivity.this, 4), Ui.dp(ChatActivity.this, 3));
                            no.setOnClickListener(new View.OnClickListener() {
                                @Override
                                public void onClick(View v) {
                                    review(invId, false, show, sheet);
                                }
                            });
                            r.addView(no);
                            r.addView(yes);
                            inviteSlot.addView(r);
                        }
                    }
                });
            }
        });
    }

    private void review(final String invId, final boolean accept, final String name,
                        final android.app.Dialog sheet) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    api.reviewInvite(convId, invId, accept);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String e2 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (e2 != null) {
                            toast("失败：" + e2);
                            return;
                        }
                        toast(accept ? name + " 已进群" : "已拒绝 " + name);
                        if (sheet != null) sheet.dismiss();
                        openGroupSheet();
                        Ui.io.execute(new Runnable() {
                            @Override
                            public void run() {
                                cachedMembers = new ArrayList<>();
                                fetch(false);
                            }
                        });
                    }
                });
            }
        });
    }

    /** 改群名：一个小输入框，不走系统 AlertDialog（那套在深色模式和圆角上跟我们不搭）。 */
    private void askRename(final String old, final android.app.Dialog parent) {
        final android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 12));

        card.addView(Ui.text(this, "修改群名", 17f, Ui.TEXT, Typeface.BOLD));
        final EditText t = new EditText(this);
        t.setText(old);
        t.setSingleLine(true);
        t.setTextSize(15);
        t.setTextColor(Ui.TEXT);
        t.setBackground(Ui.roundStroke(0xFFFFFFFF, Ui.LINE, 12, this));
        t.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = Ui.dp(this, 12);
        card.addView(t, tlp);

        TextView save = Ui.text(this, "保存", 14.5f, 0xFFFFFFFF, Ui.W700);
        save.setGravity(Gravity.CENTER);
        save.setBackground(Ui.round(Ui.ACCENT, 12, this));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 42));
        slp.topMargin = Ui.dp(this, 14);
        card.addView(save, slp);
        TextView cancel = Ui.text(this, "取消", 14f, Ui.SUB, Ui.W600);
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 4));
        card.addView(cancel);

        save.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final String name = t.getText().toString().trim();
                if (name.isEmpty()) {
                    toast("群名不能为空");
                    return;
                }
                d.dismiss();
                Ui.io.execute(new Runnable() {
                    @Override
                    public void run() {
                        String err = null;
                        try {
                            api.patchGroup(convId, name, null);
                        } catch (Exception e) {
                            err = e.getMessage();
                        }
                        final String e2 = err;
                        Ui.ui.post(new Runnable() {
                            @Override
                            public void run() {
                                if (e2 != null) {
                                    toast("改名失败：" + e2);
                                    return;
                                }
                                title = name;
                                if (nameView != null) nameView.setText(name);
                                toast("群名已改");
                                if (parent != null) parent.dismiss();
                                openGroupSheet();
                            }
                        });
                    }
                });
            }
        });
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        d.setContentView(card);
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            w.setLayout((int) (dm.widthPixels * 0.9f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
    }

    private void leaveGroupNow() {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    api.leaveGroup(convId);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String e2 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (e2 != null) {
                            toast("退群失败：" + e2);
                            return;
                        }
                        setResult(RESULT_OK);
                        finish();
                    }
                });
            }
        });
    }

    private void disbandGroupNow() {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    api.disbandGroup(convId);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String e2 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (e2 != null) {
                            toast("解散失败：" + e2);
                            return;
                        }
                        toast("群已解散");
                        setResult(RESULT_OK);
                        finish();
                    }
                });
            }
        });
    }

    /** 成员行：头像 + 名字 + 角色，右侧留给调用方塞按钮。 */
    private LinearLayout memberRow(String name, String avatar, String tag) {
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(this, 4), Ui.dp(this, 7), Ui.dp(this, 4), Ui.dp(this, 7));
        Ui.AvatarView av = new Ui.AvatarView(this, name, Ui.dp(this, 32));
        av.setAvatar(avatar);
        row.addView(av);
        TextView n = Ui.text(this, name, 14.5f, Ui.TEXT, Typeface.BOLD);
        n.setSingleLine(true);
        n.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nlp.leftMargin = Ui.dp(this, 10);
        row.addView(n, nlp);
        if (tag != null && !tag.isEmpty()) {
            TextView t = Ui.text(this, tag, 11.5f, Ui.SUB, Typeface.NORMAL);
            t.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
            row.addView(t);
        }
        return row;
    }

    private TextView groupHead(String s) {
        TextView t = Ui.text(this, s, 12, Ui.SUB, Typeface.BOLD);
        t.setPadding(Ui.dp(this, 4), Ui.dp(this, 10), 0, Ui.dp(this, 4));
        t.setLetterSpacing(0.05f);
        return t;
    }

    private LinearLayout groupRow(String name, String tag) {
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10));
        TextView n = Ui.text(this, name, 14.5f, Ui.TEXT, Typeface.BOLD);
        n.setSingleLine(true);
        n.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(n, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (tag != null && !tag.isEmpty()) {
            TextView t = Ui.text(this, tag, 11.5f, Ui.SUB, Typeface.NORMAL);
            t.setPadding(Ui.dp(this, 8), 0, 0, 0);
            row.addView(t);
        }
        return row;
    }

    /** 改成员后服务端会换密钥：回到列表再进来，让新一轮密钥重新协商。 */
    private void changeMember(final boolean add, final String uid, final String name) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                boolean pending = false;
                try {
                    if (add) pending = api.addMember(convId, uid);
                    else api.removeMember(convId, uid);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String e2 = err;
                final boolean pend = pending;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (e2 != null) {
                            toast("失败：" + e2);
                            return;
                        }
                        // 群主开了邀请确认：人还没进群，只是排到了群主那边
                        toast(pend ? "已发出邀请，" + name + " 等群主确认后才进群"
                                : (add ? "已加入 " : "已移出 ") + name + "，密钥已换新一轮");
                        // 回来后重新拉成员与密钥，别拿旧轮次继续发
                        Ui.io.execute(new Runnable() {
                            @Override
                            public void run() {
                                cachedMembers = new ArrayList<>();
                                askPresence();
                                fetch(false);
                            }
                        });
                    }
                });
            }
        });
    }

    private void toast(final String s) {
        Ui.ui.post(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(ChatActivity.this, s, Toast.LENGTH_LONG).show();
            }
        });
    }
}
