package org.yaonet.app;

import android.app.Activity;
import android.app.AlertDialog;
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

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 单聊页：WebSocket 实时收消息 + 已读回执 + 在线/正在输入，轮询只做兜底。 */
public class ChatActivity extends Activity {

    private Session session;
    private ImApi api;
    private String convId;
    private String title;

    private LinearLayout feed;
    private ScrollView scroll;
    private EditText input;
    private TextView send;
    private TextView statusLabel;
    private Ui.AvatarView avatarTop;

    private final Set<Long> seen = new HashSet<>();
    private final Map<Long, TextView> mineBubbles = new LinkedHashMap<>();
    private final Map<Long, String> mineText = new LinkedHashMap<>();

    private long lastSeq = 0;
    private long lastDay = -1;
    private long lastTypingSent = 0;
    private long typingUntil = 0;
    private boolean polling = true;
    private boolean loading = false;
    private boolean online = false;

    private Ws ws;
    private String deviceId = "";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.statusBar(this, 0xFFFFFFFF, true);
        session = Session.load();
        convId = getIntent().getStringExtra("conv");
        title = getIntent().getStringExtra("title");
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

    private void buildUi() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);

        // 顶栏照 web 的 .chat-header：返回(36 圆角 12) + 头像 38 + 标题 16/800 + 副标题 12 + 右侧 E2EE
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

        avatarTop = new Ui.AvatarView(this, title, Ui.dp(this, 38));
        avatarTop.setAvatar(getIntent().getStringExtra("avatar"));
        LinearLayout.LayoutParams avlp = new LinearLayout.LayoutParams(Ui.dp(this, 38), Ui.dp(this, 38));
        avlp.leftMargin = Ui.dp(this, 10);
        bar.addView(avatarTop, avlp);

        LinearLayout nameBox = Ui.column(this);
        nameBox.setPadding(Ui.dp(this, 10), 0, 0, 0);
        TextView name = Ui.text(this, title, 16, Ui.TEXT, Typeface.BOLD);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        nameBox.addView(name);
        statusLabel = Ui.text(this, "端到端加密", 12, Ui.SUB, Typeface.NORMAL);
        statusLabel.setSingleLine(true);
        statusLabel.setEllipsize(TextUtils.TruncateAt.END);
        nameBox.addView(statusLabel);
        bar.addView(nameBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 右侧 E2EE pill（网页 .lock：小锁 + 文字）
        LinearLayout lock = Ui.row(this);
        lock.setBackground(Ui.round(Ui.ACCENT_SOFT, 11, this));
        lock.setPadding(Ui.dp(this, 8), Ui.dp(this, 5), Ui.dp(this, 9), Ui.dp(this, 5));
        lock.addView(Ui.icon(this, Ui.IC_LOCK, 12, Ui.ACCENT));
        TextView lockT = Ui.text(this, "E2EE", 11, Ui.ACCENT, Typeface.BOLD);
        lockT.setPadding(Ui.dp(this, 5), 0, 0, 0);
        lockT.setLetterSpacing(0.04f);
        lock.addView(lockT);
        lock.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                new AlertDialog.Builder(ChatActivity.this)
                        .setTitle("端到端加密")
                        .setMessage("这条会话的消息在设备上加密，服务器只存密文。\n"
                                + "参与者的设备各持一份本轮的会话密钥，换轮次后旧密钥仍可解历史。")
                        .setPositiveButton("知道了", null)
                        .show();
            }
        });
        bar.addView(lock);
        root.addView(bar);
        root.addView(Ui.hLine(this));

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        feed = Ui.column(this);
        feed.setPadding(Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 8));
        scroll.addView(feed);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout barBottom = Ui.row(this);
        barBottom.setBackgroundColor(Ui.CARD);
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
                if (s.length() > 0 && now - lastTypingSent > 2500) {
                    lastTypingSent = now;
                    if (ws != null) ws.send("{\"type\":\"typing\"}");
                }
            }
        });
        field.addView(input, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        barBottom.addView(field, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        send = Ui.text(this, "↑", 20, 0xFFFFFFFF, Typeface.BOLD);
        send.setGravity(Gravity.CENTER);
        send.setBackground(Ui.round(Ui.ACCENT, 15, this));
        send.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doSend();
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(Ui.dp(this, 42), Ui.dp(this, 42));
        slp.leftMargin = Ui.dp(this, 8);
        barBottom.addView(send, slp);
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
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            statusLabel.setText(online ? "在线" : "已连接");
                        }
                    });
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
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (statusLabel != null) statusLabel.setText("连接断开，重连中…");
                        }
                    });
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
            boolean me = false;
            boolean other = false;
            for (Object o : list) {
                if (String.valueOf(o).equals(session.userId)) me = true;
                else other = true;
            }
            online = other;
            final boolean o2 = other;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (typeLabelIdle()) statusLabel.setText(o2 ? "在线" : "端到端加密");
                }
            });
        } else if ("read".equals(type)) {
            final String who = Json.str(ev.get("user_id"), "");
            final long seq = Json.num(ev.get("seq"), 0);
            if (!who.equals(session.userId)) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        markReadUpTo(seq);
                    }
                });
            }
        } else if ("typing".equals(type)) {
            final String who = Json.str(ev.get("user_id"), "");
            if (!who.equals(session.userId)) {
                typingUntil = System.currentTimeMillis() + 3500;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        statusLabel.setText("正在输入…");
                        statusLabel.setTextColor(Ui.ACCENT);
                        Ui.ui.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                if (System.currentTimeMillis() > typingUntil && typingLabelActive()) {
                                    statusLabel.setTextColor(Ui.SUB);
                                    statusLabel.setText(online ? "在线" : "端到端加密");
                                }
                            }
                        }, 3600);
                    }
                });
            }
        }
    }

    private boolean typeLabelIdle() {
        return System.currentTimeMillis() > typingUntil;
    }

    private boolean typingLabelActive() {
        return statusLabel != null && "正在输入…".contentEquals(statusLabel.getText());
    }

    private void markReadUpTo(long seq) {
        for (Map.Entry<Long, TextView> e : mineBubbles.entrySet()) {
            if (e.getKey() <= seq) {
                String base = mineText.get(e.getKey());
                if (base == null) continue;
                TextView tv = e.getValue();
                if (String.valueOf(tv.getTag()).endsWith("✓✓")) continue;
                tv.setTag(base + "✓✓");
                tv.setText(withMeta(base, 0, "✓✓"));
            }
        }
    }

    // ---------------- 收发 ----------------

    private void doSend() {
        final String text = input.getText().toString().trim();
        if (text.isEmpty()) return;
        input.setText("");
        send.setAlpha(0.5f);
        send.setEnabled(false);
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    api.sendText(convId, 0, text);
                    if (ws == null || !ws.isOpen()) fetch(false);
                } catch (final Exception e) {
                    toast("发送失败：" + e.getMessage());
                } finally {
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            send.setAlpha(1f);
                            send.setEnabled(true);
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
                api.ensureConvKey(convId, epoch, api.members(convId));
                text = api.decryptText(convId, epoch, body, iv);
            } catch (Exception ignored) {
            }
        }
        if (text == null) text = "（无法解密的消息）";
        if (seq > lastSeq) lastSeq = seq;
        addBubble(text, sender.equals(session.userId), at, seq);
        api.markRead(convId, lastSeq);
    }

    private void fetch(boolean initial) {
        if (loading || api == null) return;
        loading = true;
        try {
            List<Object> msgs = api.messages(convId, initial ? 0 : lastSeq);
            if (!msgs.isEmpty()) {
                List<Object> members = api.members(convId);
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
                    if (text == null) text = "（无法解密的消息）";
                    if (seq > lastSeq) lastSeq = seq;
                    addBubble(text, sender.equals(session.userId), at, seq);
                }
                api.markRead(convId, lastSeq);
            } else if (initial) {
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        TextView empty = Ui.text(ChatActivity.this, "还没有消息，打个招呼吧", 13, Ui.SUB, Typeface.NORMAL);
                        empty.setGravity(Gravity.CENTER);
                        empty.setPadding(0, Ui.dp(ChatActivity.this, 30), 0, 0);
                        feed.addView(empty);
                    }
                });
            }
        } catch (Exception ignored) {
        } finally {
            loading = false;
        }
    }

    private SpannableStringBuilder withMeta(String text, long at, String suffix) {
        return withMeta(text, at, suffix, false);
    }

    private SpannableStringBuilder withMeta(String text, long at, String suffix, boolean mine) {
        SpannableStringBuilder sb = new SpannableStringBuilder(text);
        int start = sb.length();
        sb.append("  ").append(Ui.hhmm(at));
        sb.setSpan(new ForegroundColorSpan(mine ? 0xFFE9F4EE : 0xFFA8A49D), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new RelativeSizeSpan(0.78f), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (suffix != null) {
            int s2 = sb.length();
            sb.append(" ").append(suffix);
            sb.setSpan(new ForegroundColorSpan(Ui.ACCENT), s2, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new RelativeSizeSpan(0.78f), s2, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return sb;
    }

    private void addBubble(final String text, final boolean mine, final long at, final long seq) {
        Ui.ui.post(new Runnable() {
            @Override
            public void run() {
                long day = at / 86400;
                if (day != lastDay) {
                    lastDay = day;
                    TextView chip = Ui.text(ChatActivity.this, Ui.hhmm(at), 11.5f, Ui.SUB, Typeface.NORMAL);
                    chip.setGravity(Gravity.CENTER);
                    chip.setBackground(Ui.round(Ui.FIELD, 99, ChatActivity.this));
                    chip.setPadding(Ui.dp(ChatActivity.this, 10), Ui.dp(ChatActivity.this, 3),
                            Ui.dp(ChatActivity.this, 10), Ui.dp(ChatActivity.this, 3));
                    LinearLayout wrap = Ui.row(ChatActivity.this);
                    wrap.setGravity(Gravity.CENTER);
                    wrap.setPadding(0, Ui.dp(ChatActivity.this, 10), 0, Ui.dp(ChatActivity.this, 8));
                    wrap.addView(chip);
                    feed.addView(wrap);
                }

                TextView bubble = new TextView(ChatActivity.this);
                bubble.setText(withMeta(text, at, null, mine));
                bubble.setTextSize(15);
                bubble.setTextColor(mine ? Ui.BUBBLE_ME_INK : Ui.TEXT);
                bubble.setLineSpacing(Ui.dp(ChatActivity.this, 2), 1f);
                bubble.setPadding(Ui.dp(ChatActivity.this, 13), Ui.dp(ChatActivity.this, 9),
                        Ui.dp(ChatActivity.this, 13), Ui.dp(ChatActivity.this, 9));
                bubble.setBackground(mine
                        ? Ui.round(Ui.BUBBLE_ME, 16, ChatActivity.this)
                        : Ui.roundStroke(Ui.BUBBLE_YOU, 0x08000000, 16, ChatActivity.this));
                bubble.setTag(text);

                LinearLayout rowWrap = Ui.row(ChatActivity.this);
                rowWrap.setGravity(mine ? Gravity.END : Gravity.START);
                bubble.setMaxWidth((int) (getResources().getDisplayMetrics().widthPixels * 0.82f));
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                blp.topMargin = Ui.dp(ChatActivity.this, 2);
                rowWrap.addView(bubble, blp);
                feed.addView(rowWrap);

                if (mine) {
                    mineBubbles.put(seq, bubble);
                    mineText.put(seq, text);
                }

                scroll.post(new Runnable() {
                    @Override
                    public void run() {
                        scroll.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }
        });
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

    private void toast(final String s) {
        Ui.ui.post(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(ChatActivity.this, s, Toast.LENGTH_LONG).show();
            }
        });
    }
}
