package org.yaonet.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.yaonet.core.Crypto;
import org.yaonet.core.ImApi;
import org.yaonet.core.Json;
import org.yaonet.core.Session;

import java.util.List;
import java.util.Map;

/** 会话列表：WebSocket 推来任何动静就刷新（节流 2 秒），点开进聊天页。 */
public class MainActivity extends Activity {

    private Session session;
    private Crypto.Identity identity;
    private ImApi api;

    private LinearLayout listBox;
    private TextView stateText;
    private TextView avatarMe;
    private Ws hubWs;
    private long lastReloadAt = 0;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.statusBar(this, 0xFFFFFFFF, true);
        session = Session.load();
        if (session == null) {
            startActivity(new Intent(this, LoginActivity.class));
            finish();
            return;
        }
        buildUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
        connectHub();
    }

    @Override
    protected void onPause() {
        super.onPause();
        closeHub();
    }

    private void buildUi() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);

        LinearLayout bar = Ui.row(this);
        bar.setBackgroundColor(0xFFFFFFFF);
        bar.setPadding(Ui.dp(this, 18), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 12));

        LinearLayout brandBox = Ui.column(this);
        TextView brand = Ui.text(this, "YAONET", 20, Ui.TEXT, Typeface.BOLD);
        brand.setLetterSpacing(0.12f);
        brandBox.addView(brand);
        TextView sub = Ui.text(this, "端到端加密", 11, Ui.SUB, Typeface.NORMAL);
        sub.setLetterSpacing(0.04f);
        brandBox.addView(sub);
        bar.addView(brandBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        avatarMe = Ui.text(this, initial(session.displayName != null ? session.displayName : session.username),
                15, Ui.ACCENT, Typeface.BOLD);
        avatarMe.setGravity(Gravity.CENTER);
        avatarMe.setBackground(Ui.round(Ui.ACCENT_SOFT, 18, this));
        avatarMe.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle(session.displayName != null ? session.displayName : session.username)
                        .setMessage("@" + session.username + "\n已通过 YAONET ONE 登录")
                        .setPositiveButton("退出登录", new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                Session.clear();
                                startActivity(new Intent(MainActivity.this, LoginActivity.class));
                                finish();
                            }
                        })
                        .setNegativeButton("关闭", null)
                        .show();
            }
        });
        bar.addView(avatarMe, new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36)));
        root.addView(bar);
        root.addView(Ui.hLine(this));

        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        listBox = Ui.column(this);
        listBox.setPadding(Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 24));

        stateText = Ui.text(this, "正在载入会话…", 14, Ui.SUB, Typeface.NORMAL);
        stateText.setGravity(Gravity.CENTER);
        stateText.setPadding(0, Ui.dp(this, 28), 0, 0);
        listBox.addView(stateText);

        sc.addView(listBox);
        root.addView(sc, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    // ---------------- WebSocket：用户级，任何动静都刷新列表 ----------------

    /** 补答连上之前积压的接力请求：不补的话，掉线期间别人的新设备永远拿不到旧密钥。 */
    private void servePendingKeyRequests() {
        try {
            for (Object o : api.pendingKeyRequests()) api.serveHandoff(ImApi.asMap(o));
        } catch (Exception ignored) {
        }
    }

    private void connectHub() {
        if (hubWs != null || session == null) return;
        try {
            String url = ImApi.IM_BASE.replace("https://", "wss://").replace("http://", "ws://")
                    + "/ws/user?device=" + android.net.Uri.encode(deviceId());
            hubWs = new Ws(url, session.accessToken, new Ws.Listener() {
                @Override
                public void onOpen() {
                    Ui.io.execute(new Runnable() {
                        @Override
                        public void run() {
                            servePendingKeyRequests();
                        }
                    });
                }

                @Override
                public void onText(String text) {
                    if (text != null && text.contains("keyreq")) {
                        Ui.io.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    api.serveHandoff(ImApi.asMap(Json.parse(text)));
                                } catch (Exception ignored) {
                                }
                            }
                        });
                        return;
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastReloadAt < 2000) return;
                    lastReloadAt = now;
                    reload();
                }

                @Override
                public void onClosed(String reason) {
                    hubWs = null;
                    if (isFinishing()) return;
                    Ui.ui.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            connectHub();
                        }
                    }, 5000);
                }
            });
            hubWs.connect();
        } catch (Exception e) {
            hubWs = null;
        }
    }

    private void closeHub() {
        if (hubWs != null) {
            hubWs.close();
            hubWs = null;
        }
    }

    private String deviceId() {
        if (identity != null) return identity.id;
        return "android";
    }

    // ---------------- 数据 ----------------

    private void reload() {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (identity == null) {
                        identity = Crypto.loadOrCreateIdentity();
                        api = new ImApi(session.accessToken, identity);
                        try {
                            api.registerDevice();
                        } catch (Exception ignored) {
                        }
                    }
                    final List<Object> convs = api.conversations();
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isFinishing()) render(convs);
                        }
                    });
                } catch (final Exception e) {
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (stateText != null) stateText.setText("读取失败：" + e.getMessage());
                        }
                    });
                }
            }
        });
    }

    private void render(List<Object> convs) {
        if (stateText != null) {
            listBox.removeAllViews();
            stateText = null;
        } else {
            listBox.removeAllViews();
        }
        if (convs.isEmpty()) {
            TextView empty = Ui.text(this, "还没有会话", 14, Ui.SUB, Typeface.NORMAL);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, Ui.dp(this, 40), 0, 0);
            listBox.addView(empty);
            return;
        }
        for (Object o : convs) {
            final Map<String, Object> c = ImApi.asMap(o);
            final String convId = Json.str(c.get("id"), "");
            long lastEpoch = Json.num(c.get("last_epoch"), Json.num(c.get("epoch"), 0));
            long lastSeq = Json.num(c.get("last_seq"), 0);
            long readSeq = Json.num(c.get("last_read_seq"), 0);
            long unread = Math.max(0, lastSeq - readSeq);

            String title = Json.str(c.get("title"), "");
            String peer = peerName(c);
            final String head = !title.isEmpty() ? title : (peer.isEmpty() ? "会话" : peer);

            LinearLayout card = Ui.row(this);
            card.setBackground(Ui.round(Ui.CARD, 16, this));
            card.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));

            final Ui.AvatarView av = new Ui.AvatarView(this, head, Ui.dp(this, 50));
            card.addView(av);

            LinearLayout mid = Ui.column(this);
            mid.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 8), 0);

            final TextView titleView = Ui.text(this, head, 16, Ui.TEXT, Typeface.BOLD);
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            mid.addView(titleView);

            final TextView previewView = Ui.text(this, "端到端加密消息", 13.5f, Ui.SUB, Typeface.NORMAL);
            previewView.setSingleLine(true);
            previewView.setEllipsize(TextUtils.TruncateAt.END);
            previewView.setPadding(0, Ui.dp(this, 4), 0, 0);
            mid.addView(previewView);
            card.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            LinearLayout right = Ui.column(this);
            right.setGravity(Gravity.END);
            long at = Json.num(c.get("last_at"), Json.num(c.get("created_at"), 0));
            TextView time = Ui.text(this, Ui.hhmm(at), 11, Ui.SUB, Typeface.NORMAL);
            right.addView(time);
            if (unread > 0) {
                TextView badge = Ui.text(this, unread > 99 ? "99+" : String.valueOf(unread), 10.5f,
                        0xFFFFFFFF, Typeface.BOLD);
                badge.setGravity(Gravity.CENTER);
                badge.setBackground(Ui.round(Ui.ACCENT, 10, this));
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 19));
                blp.topMargin = Ui.dp(this, 6);
                badge.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
                badge.setMinWidth(Ui.dp(this, 19));
                right.addView(badge, blp);
            }
            card.addView(right);
            card.setClickable(true);
            card.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Intent i = new Intent(MainActivity.this, ChatActivity.class);
                    i.putExtra("conv", convId);
                    i.putExtra("title", titleView.getText().toString());
                    startActivity(i);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = Ui.dp(this, 8);
            listBox.addView(card, lp);

            final long epoch = lastEpoch;
            final String body = Json.str(c.get("last_body"), null);
            final String iv = Json.str(c.get("last_iv"), null);
            final String rawTitle = title;
            Ui.io.execute(new Runnable() {
                @Override
                public void run() {
                    String preview = null;
                    String realHead = rawTitle;
                    try {
                        List<Object> members = api.members(convId);
                        if (realHead.isEmpty()) realHead = "会话";
                        if (body != null && iv != null && epoch > 0) {
                            if (api.ensureConvKeyRo(convId, epoch) != null) {
                                preview = api.decryptText(convId, epoch, body, iv);
                            }
                        }
                    } catch (Exception ignored) {
                    }
                    final String p = preview;
                    final String h = realHead;
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (p != null) previewView.setText(p);
                            if (!h.isEmpty() && !h.equals(titleView.getText().toString())) {
                                titleView.setText(h);
                                av.setName(h);
                            }
                        }
                    });
                }
            });
        }
    }

    /** 会话里除自己以外那个人的显示名：昵称 > 用户名。 */
    private String peerName(Map<String, Object> c) {
        List<Object> ms = Json.arr(c.get("members"));
        for (Object o : ms) {
            Map<String, Object> m = ImApi.asMap(o);
            String uid = Json.str(m.get("id"), Json.str(m.get("user_id"), ""));
            if (uid.isEmpty() || uid.equals(session.userId)) continue;
            String nick = Json.str(m.get("nickname"), "");
            if (!nick.isEmpty()) return nick;
            String un = Json.str(m.get("username"), "");
            if (!un.isEmpty()) return un;
        }
        return "";
    }

    private String initial(String s) {
        if (s == null || s.trim().isEmpty()) return "?";
        return s.trim().substring(0, 1).toUpperCase();
    }
}
