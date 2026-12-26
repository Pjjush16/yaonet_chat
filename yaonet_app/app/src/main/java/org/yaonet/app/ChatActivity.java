package org.yaonet.app;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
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

import java.util.List;
import java.util.Map;

/** 单聊页：气泡 + 时间 + 输入栏，4 秒轮询增量拉取。 */
public class ChatActivity extends Activity {

    private Session session;
    private ImApi api;
    private String convId;
    private String title;

    private LinearLayout feed;
    private ScrollView scroll;
    private EditText input;
    private TextView send;
    private long lastSeq = 0;
    private long lastDay = -1;
    private boolean polling = true;
    private boolean loading = false;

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
        schedulePoll();
    }

    @Override
    protected void onPause() {
        super.onPause();
        polling = false;
    }

    private void buildUi() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);

        LinearLayout bar = Ui.row(this);
        bar.setBackgroundColor(0xFFFFFFFF);
        bar.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));

        TextView back = Ui.text(this, "‹", 30, Ui.ACCENT, Typeface.NORMAL);
        back.setGravity(Gravity.CENTER);
        back.setPadding(0, 0, Ui.dp(this, 6), Ui.dp(this, 2));
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(back, new LinearLayout.LayoutParams(Ui.dp(this, 28), Ui.dp(this, 36)));

        bar.addView(Ui.avatar(this, title, 36));
        LinearLayout nameBox = Ui.column(this);
        nameBox.setPadding(Ui.dp(this, 10), 0, 0, 0);
        TextView name = Ui.text(this, title, 16.5f, Ui.TEXT, Typeface.BOLD);
        nameBox.addView(name);
        TextView meta = Ui.text(this, "端到端加密", 11, Ui.SUB, Typeface.NORMAL);
        nameBox.addView(meta);
        bar.addView(nameBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(bar);
        root.addView(Ui.hLine(this));

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        feed = Ui.column(this);
        feed.setPadding(Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 12));
        scroll.addView(feed);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout barBottom = Ui.row(this);
        barBottom.setBackgroundColor(0xFFFFFFFF);
        barBottom.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8));

        FrameLayout field = new FrameLayout(this);
        field.setBackground(Ui.round(Ui.FIELD, 20, this));
        input = new EditText(this);
        input.setHint("发消息");
        input.setHintTextColor(Ui.SUB);
        input.setTextColor(Ui.TEXT);
        input.setTextSize(15);
        input.setBackgroundColor(0x00000000);
        input.setPadding(Ui.dp(this, 14), Ui.dp(this, 9), Ui.dp(this, 14), Ui.dp(this, 9));
        input.setMaxLines(4);
        field.addView(input, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        barBottom.addView(field, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        send = Ui.text(this, "↑", 20, 0xFFFFFFFF, Typeface.BOLD);
        send.setGravity(Gravity.CENTER);
        send.setBackground(Ui.round(Ui.ACCENT, 20, this));
        send.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doSend();
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(Ui.dp(this, 40), Ui.dp(this, 40));
        slp.leftMargin = Ui.dp(this, 8);
        barBottom.addView(send, slp);
        root.addView(barBottom);

        setContentView(root);
    }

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
                    fetch(false);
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
                    long epoch = Json.num(m.get("epoch"), 0);
                    String body = Json.str(m.get("body"), null);
                    String iv = Json.str(m.get("iv"), null);
                    String sender = Json.str(m.get("sender_id"), "");
                    long at = Json.num(m.get("created_at"), 0);
                    String kind = Json.str(m.get("kind"), "text");
                    String text = null;
                    if ("text".equals(kind) && body != null && iv != null) {
                        api.ensureConvKey(convId, epoch, members);
                        text = api.decryptText(convId, epoch, body, iv);
                    }
                    if (text == null) text = "（无法解密的消息）";
                    if (seq > lastSeq) lastSeq = seq;
                    addBubble(text, sender.equals(session.userId), at);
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

    private void addBubble(final String text, final boolean mine, final long at) {
        Ui.ui.post(new Runnable() {
            @Override
            public void run() {
                long day = at / 86400;
                if (day != lastDay) {
                    lastDay = day;
                    TextView chip = Ui.text(ChatActivity.this, Ui.hhmm(at).equals("") ? "" : Ui.hhmm(at), 11, Ui.SUB, Typeface.NORMAL);
                    chip.setGravity(Gravity.CENTER);
                    LinearLayout wrap = Ui.row(ChatActivity.this);
                    wrap.setGravity(Gravity.CENTER);
                    wrap.setPadding(0, Ui.dp(ChatActivity.this, 10), 0, Ui.dp(ChatActivity.this, 8));
                    wrap.addView(chip);
                    feed.addView(wrap);
                }

                SpannableStringBuilder sb = new SpannableStringBuilder(text);
                if (at > 0) {
                    int start = sb.length();
                    sb.append("  ").append(Ui.hhmm(at));
                    sb.setSpan(new ForegroundColorSpan(mine ? 0xFF6E9C86 : Ui.SUB), start, sb.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    sb.setSpan(new RelativeSizeSpan(0.78f), start, sb.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                TextView bubble = new TextView(ChatActivity.this);
                bubble.setText(sb);
                bubble.setTextSize(15);
                bubble.setTextColor(Ui.TEXT);
                bubble.setLineSpacing(Ui.dp(ChatActivity.this, 2), 1f);
                bubble.setPadding(Ui.dp(ChatActivity.this, 12), Ui.dp(ChatActivity.this, 8),
                        Ui.dp(ChatActivity.this, 12), Ui.dp(ChatActivity.this, 8));
                bubble.setBackground(Ui.round(mine ? Ui.ACCENT_SOFT : Ui.CARD, 16, ChatActivity.this));

                LinearLayout rowWrap = Ui.row(ChatActivity.this);
                rowWrap.setGravity(mine ? Gravity.END : Gravity.START);
                int maxW = (int) (getResources().getDisplayMetrics().widthPixels * 0.78f);
                bubble.setMaxWidth(maxW);
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                blp.topMargin = Ui.dp(ChatActivity.this, 4);
                rowWrap.addView(bubble, blp);
                feed.addView(rowWrap);

                scroll.post(new Runnable() {
                    @Override
                    public void run() {
                        scroll.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }
        });
    }

    private void schedulePoll() {
        Ui.ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!polling) return;
                Ui.io.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (api != null) fetch(false);
                        } catch (Exception ignored) {
                        }
                    }
                });
                schedulePoll();
            }
        }, 4000);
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
