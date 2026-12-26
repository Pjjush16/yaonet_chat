package org.yaonet.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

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
    private final Map<Long, TextView> mineBubbles = new LinkedHashMap<>();
    private final Map<Long, String> mineText = new LinkedHashMap<>();
    private final Map<Long, Long> mineAt = new LinkedHashMap<>();
    private final Set<Long> readSeqs = new HashSet<>();

    private long lastSeq = 0;
    private String lastDay = "";
    private String prevSender = "";
    private long prevAt = 0;
    /** 连续「解不开」的消息收成一条提示，避免整屏错误墙（网页 insertLockNote）。 */
    private LinearLayout lockNote;
    private int lockCount = 0;
    private boolean emptyShown = false;

    private long lastTypingSent = 0;
    private long typingUntil = 0;
    private boolean polling = true;
    private boolean loading = false;
    private boolean online = false;
    private int memberCount = 0;

    private Ws ws;
    private String deviceId = "";
    private List<Object> cachedMembers = new ArrayList<>();
    private long lastReadSent = 0;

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
        if (title == null || title.isEmpty()) title = "会话";
        buildUi();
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
                    fetch(true);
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
        connectWs();
        scheduleFallback();
    }

    @Override
    protected void onPause() {
        super.onPause();
        polling = false;
        closeWs();
    }

    // ---------------- 骨架 ----------------

    private void buildUi() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);

        // 顶栏：.chat-header（padding 14、返回 36 圆角 12、头像 38、标题 16/800、副标题 12）
        LinearLayout bar = Ui.row(this);
        bar.setBackgroundColor(Ui.CARD);
        bar.setPadding(Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14));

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
        avlp.leftMargin = Ui.dp(this, 10);
        bar.addView(avatarTop, avlp);

        LinearLayout nameBox = Ui.column(this);
        nameBox.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 6), 0);
        nameView = Ui.text(this, title, 16, Ui.TEXT, Typeface.BOLD);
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
                if (memberCount > 2) openGroupSheet();
            }
        };
        nameBox.setOnClickListener(openGroup);
        avatarTop.setOnClickListener(openGroup);

        // 右侧 E2EE（网页 .lock 是个按钮，点开是安全码，不是说明文字）
        LinearLayout lock = Ui.row(this);
        lock.setBackground(Ui.pressable(0x00000000, Ui.ACCENT_SOFT, 8, this));
        lock.setPadding(Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 7), Ui.dp(this, 4));
        lock.addView(Ui.icon(this, Ui.IC_LOCK, 13, Ui.SUB));
        TextView lockT = Ui.text(this, "E2EE", 11, Ui.SUB, Typeface.BOLD);
        lockT.setPadding(Ui.dp(this, 4), 0, 0, 0);
        lock.addView(lockT);
        lock.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openSecuritySheet();
            }
        });
        bar.addView(lock);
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

        FrameLayout field = new FrameLayout(this);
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
                long now = System.currentTimeMillis();
                if (s.length() > 0 && now - lastTypingSent > 1500) {
                    lastTypingSent = now;
                    if (ws != null) ws.send("{\"type\":\"typing\"}");
                }
            }
        });
        field.addView(input, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        barBottom.addView(field, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 发送键：42×42 圆角 15 品牌绿，图标是网页 .ic-arrow 那个上箭头
        sendBox = new FrameLayout(this);
        sendBox.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 15, this));
        sendBox.addView(Ui.icon(this, Ui.IC_SEND, 20, 0xFFFFFFFF),
                new FrameLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20), Gravity.CENTER));
        sendBox.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doSend();
            }
        });
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(Ui.dp(this, 42), Ui.dp(this, 42));
        sendLp.leftMargin = Ui.dp(this, 8);
        barBottom.addView(sendBox, sendLp);
        root.addView(barBottom);

        setContentView(root);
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
        } else if ("presence".equals(type)) {
            List<Object> list = Json.arr(ev.get("online"));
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

    /** 副标题：单聊「在线/离线 · 端到端加密」，群聊「N 人 · X 人在线 · 端到端加密」。 */
    private void paintSub() {
        if (statusLabel == null) return;
        if (memberCount > 2) {
            statusDot.setVisibility(online ? View.VISIBLE : View.GONE);
            statusLabel.setText(memberCount + " 人 · " + (online ? "有人在线" : "无人在线") + " · 端到端加密");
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

    private void openSecuritySheet() {
        if (api == null || convId == null) return;
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                List<Object> devices = new ArrayList<>();
                String err = null;
                try {
                    devices = api.security(convId);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final List<Object> got = devices;
                final String e2 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (e2 != null) {
                            Ui.sheet(ChatActivity.this, "安全码", "取不到设备列表：" + e2, null, "关闭", null);
                            return;
                        }
                        showSecurity(got);
                    }
                });
            }
        });
    }

    private void showSecurity(List<Object> devices) {
        List<String> lines = new ArrayList<>();
        for (Object o : devices) {
            Map<String, Object> d = ImApi.asMap(o);
            lines.add(Json.str(d.get("user_id"), "") + "|" + Json.str(d.get("id"), "")
                    + "|" + Json.str(d.get("pub"), ""));
        }
        Collections.sort(lines);
        String joined = TextUtils.join("\n", lines);
        String code;
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(joined.getBytes("UTF-8"));
            String dec = new BigInteger(1, h).toString();
            while (dec.length() < 60) dec = "0" + dec;
            code = dec.substring(dec.length() - 60);
        } catch (Exception e) {
            code = null;
        }

        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 16));
        TextView t = Ui.text(this, "安全码", 17.5f, Ui.TEXT, Typeface.BOLD);
        t.setLetterSpacing(-0.01f);
        card.addView(t);
        TextView note = Ui.text(this, "和对方当面核对这串数字。两边完全一致，说明中间没有人替换过公钥。",
                12.5f, Ui.SUB, Typeface.NORMAL);
        note.setLineSpacing(Ui.dp(this, 3), 1.12f);
        note.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 12));
        card.addView(note);

        // 60 位 → 12 组 × 5 位，排成 4 列（网页 .sec-code 是 4 列 grid）
        final String finalCode = code == null ? "" : code;
        LinearLayout grid = Ui.column(this);
        grid.setBackground(Ui.round(Ui.ACCENT_SOFT, 14, this));
        grid.setPadding(Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16));
        if (finalCode.isEmpty()) {
            grid.addView(Ui.text(this, "算不出安全码", 14, Ui.TEXT, Typeface.NORMAL));
        } else {
            for (int r0 = 0; r0 < 3; r0++) {
                LinearLayout line = Ui.row(this);
                line.setGravity(Gravity.CENTER_VERTICAL);
                if (r0 > 0) {
                    LinearLayout.LayoutParams lp0 = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp0.topMargin = Ui.dp(this, 10);
                    line.setLayoutParams(lp0);
                }
                for (int c0 = 0; c0 < 4; c0++) {
                    int idx = (r0 * 4 + c0) * 5;
                    String g = finalCode.substring(idx, idx + 5);
                    TextView cell = Ui.text(this, g, 14, Ui.TEXT, Typeface.NORMAL);
                    cell.setGravity(Gravity.CENTER);
                    cell.setTypeface(Typeface.MONOSPACE);
                    cell.setLetterSpacing(0.04f);
                    cell.setSingleLine(true);
                    line.addView(cell, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                }
                grid.addView(line);
            }
        }
        card.addView(grid);

        final SharedPreferences sp = getSharedPreferences("sec", MODE_PRIVATE);
        final String saved = sp.getString(convId, "");
        final boolean marked = !finalCode.isEmpty() && saved.equals(finalCode);
        TextView state = Ui.text(this, "覆盖双方共 " + devices.size() + " 台设备，"
                        + (marked ? "已核对过" : "尚未核对"),
                12, marked ? Ui.ACCENT : Ui.SUB, Typeface.NORMAL);
        state.setPadding(0, Ui.dp(this, 12), 0, 0);
        card.addView(state);

        final android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        TextView primary = Ui.text(this, marked ? "取消核对标记" : "我核对过了", 15,
                0xFFFFFFFF, Typeface.BOLD);
        primary.setGravity(Gravity.CENTER);
        primary.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 16, this));
        primary.setPadding(0, Ui.dp(this, 13), 0, Ui.dp(this, 13));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = Ui.dp(this, 14);
        primary.setLayoutParams(plp);
        primary.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sp.edit().putString(convId, marked ? "" : finalCode).apply();
                d.dismiss();
                toast(marked ? "已取消核对标记" : "已记下：核对通过");
            }
        });
        card.addView(primary);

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

    // ---------------- 收发 ----------------

    private void doSend() {
        final String text = input.getText().toString().trim();
        if (text.isEmpty()) return;
        input.setText("");
        sendBox.setAlpha(0.55f);
        sendBox.setEnabled(false);
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    api.sendText(convId, 0, text);
                    if (ws == null || !ws.isOpen()) fetch(false);
                } catch (final Exception e) {
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (input.getText().toString().trim().isEmpty()) input.setText(text);
                            toast("发送失败：" + e.getMessage());
                        }
                    });
                } finally {
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            sendBox.setAlpha(1f);
                            sendBox.setEnabled(true);
                        }
                    });
                }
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
        String text = null;
        if ("text".equals(kind) && body != null && iv != null) {
            try {
                api.ensureConvKey(convId, epoch, membersForKeys());
                text = api.decryptText(convId, epoch, body, iv);
            } catch (Exception ignored) {
            }
        }
        if (seq > lastSeq) lastSeq = seq;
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
            List<Object> msgs = api.messages(convId, initial ? 0 : lastSeq);
            List<Object> members = api.members(convId);
            cachedMembers = members;
            memberCount = members.size();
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
                String text = null;
                if ("text".equals(kind) && body != null && iv != null) {
                    try {
                        api.ensureConvKey(convId, epoch, members);
                        text = api.decryptText(convId, epoch, body, iv);
                    } catch (Exception ignored) {
                    }
                }
                if (seq > lastSeq) lastSeq = seq;
                addBubble(text, sender.equals(session.userId), at, seq, sender);
            }
            api.markRead(convId, lastSeq);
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
                e.getValue().setText(metaText(base, at == null ? 0 : at, true, true));
            }
        }
    }

    /** 气泡内文字 + 右下时间（+自己的勾）。网页 meta 是 11px、透明度 .62。 */
    private SpannableStringBuilder metaText(String text, long at, boolean mine, boolean read) {
        SpannableStringBuilder sb = new SpannableStringBuilder(text);
        int start = sb.length();
        sb.append("   ");
        int tickStart = sb.length();
        if (mine) sb.append(read ? "✓✓" : "✓");
        int tickEnd = sb.length();
        sb.append(" ").append(Ui.stamp(at));
        sb.setSpan(new ForegroundColorSpan(mine ? 0x99E9F4EE : 0xFFA8A49D), start, sb.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new RelativeSizeSpan(0.74f), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (mine && tickEnd > tickStart) {
            // 已读用网页 .ticks.read 那种淡绿，未读保持气泡内的浅色
            sb.setSpan(new ForegroundColorSpan(read ? 0xFFA7E8C4 : 0x99E9F4EE),
                    tickStart, tickEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return sb;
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

                TextView bubble = new TextView(ChatActivity.this);
                bubble.setText(metaText(text, at, mine, mine && (seq <= 0 || readSeqs.contains(seq))));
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

                if (mine && seq > 0) {
                    mineBubbles.put(seq, bubble);
                    mineText.put(seq, text);
                    mineAt.put(seq, at);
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

    private void showGroupSheet(final List<Object> members, long epoch) {
        final android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 12));

        TextView h = Ui.text(this, title == null ? "群详情" : title.getText().toString(), 17.5f, Ui.TEXT, Typeface.BOLD);
        h.setLetterSpacing(-0.01f);
        h.setSingleLine(true);
        h.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(h);

        final TextView meta = Ui.text(this, "第 " + (epoch > 0 ? epoch : 1) + " 轮密钥 · " + members.size() + " 人",
                12, Ui.SUB, Typeface.NORMAL);
        meta.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 10));
        card.addView(meta);

        ScrollView sc = new ScrollView(this);
        final LinearLayout body = Ui.column(this);
        body.setPadding(0, 0, 0, Ui.dp(this, 6));
        sc.addView(body);
        card.addView(sc, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 成员
        body.addView(groupHead("成员"));
        for (Object o : members) {
            Map<String, Object> m = ImApi.asMap(o);
            final String uid = Json.str(m.get("id"), "");
            String un = Json.str(m.get("username"), "");
            String nick = Json.str(m.get("nickname"), "");
            String show = nick.isEmpty() ? un : nick;
            boolean me = uid.equals(session.userId);
            boolean owner = "owner".equals(Json.str(m.get("role"), ""));
            String tag = (me ? "我" : null);
            if (owner) tag = tag == null ? "群主" : tag + " · 群主";

            LinearLayout row = groupRow(show, tag);
            if (!me) {
                TextView kick = new TextView(this);
                kick.setText("移出");
                kick.setTextSize(12.5f);
                kick.setTextColor(0xFFB4453C);
                kick.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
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

        // 加人
        body.addView(groupHead("加人"));
        final EditText q = new EditText(this);
        q.setHint("搜用户名或昵称");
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
                                    LinearLayout row = groupRow(show, null);
                                    TextView add = new TextView(ChatActivity.this);
                                    add.setText("加入");
                                    add.setTextSize(12.5f);
                                    add.setTextColor(Ui.ACCENT);
                                    add.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                                    add.setPadding(Ui.dp(ChatActivity.this, 9), Ui.dp(ChatActivity.this, 3),
                                            Ui.dp(ChatActivity.this, 9), Ui.dp(ChatActivity.this, 3));
                                    add.setBackground(Ui.pressable(0x00000000, Ui.ACCENT_SOFT, 8,
                                            ChatActivity.this));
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

        TextView close = Ui.text(this, "关闭", 14.5f, Ui.SUB, Typeface.BOLD);
        close.setGravity(Gravity.CENTER);
        close.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 6));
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
            android.util.DisplayMetrics m = getResources().getDisplayMetrics();
            w.setLayout((int) (m.widthPixels * 0.92f), (int) (m.heightPixels * 0.8f));
        }
        d.setCanceledOnTouchOutside(true);
        d.show();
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
                try {
                    if (add) api.addMember(convId, uid);
                    else api.removeMember(convId, uid);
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
                        toast((add ? "已加入 " : "已移出 ") + name + "，密钥已换新一轮");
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
