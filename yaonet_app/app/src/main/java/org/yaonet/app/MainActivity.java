package org.yaonet.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.yaonet.core.Crypto;
import org.yaonet.core.ImApi;
import org.yaonet.core.Json;
import org.yaonet.core.Session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 会话列表页：结构照 web/index.html 复刻 ——
 * 顶栏（YAONET 双色字 + 右侧新建）、会话列表、底部 dock（聊天 / 联系人 / 我）。
 */
public class MainActivity extends Activity {

    private static final int TAB_CHAT = 0, TAB_PEOPLE = 1, TAB_ME = 2;

    private Session session;
    private Crypto.Identity identity;
    private ImApi api;

    private FrameLayout content;
    private LinearLayout chatPane, peoplePane, mePane;
    private LinearLayout listBox, resultBox;
    private TextView stateText;
    private EditText query;
    private LinearLayout dock;
    private View[] dockViews = new View[3];
    private Ws hubWs;
    private long lastReloadAt = 0;
    private int tab = TAB_CHAT;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.statusBar(this, Ui.CARD, true);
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

    // ---------------- 骨架 ----------------

    private void buildUi() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.CARD);

        content = new FrameLayout(this);
        chatPane = buildChatPane();
        peoplePane = buildPeoplePane();
        mePane = buildMePane();
        content.addView(chatPane, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        content.addView(peoplePane, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        content.addView(mePane, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        peoplePane.setVisibility(View.GONE);
        mePane.setVisibility(View.GONE);
        root.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(buildDock());
        setContentView(root);
        selectTab(TAB_CHAT);
    }

    private LinearLayout buildChatPane() {
        LinearLayout pane = Ui.column(this);
        pane.setBackgroundColor(Ui.CARD);

        // 顶栏：网页是沉浸式 68px，左品牌、右「+」
        LinearLayout bar = Ui.row(this);
        bar.setBackgroundColor(Ui.CARD);
        bar.setPadding(Ui.dp(this, 18), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 14));
        bar.addView(Ui.brand(this, 20.8f), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        FrameLayout add = new FrameLayout(this);
        add.setBackground(Ui.pressable(Ui.ACCENT_SOFT, 0xFFD8E5DD, 12, this));
        add.addView(Ui.icon(this, Ui.IC_ADD, 18, Ui.ACCENT),
                new FrameLayout.LayoutParams(Ui.dp(this, 18), Ui.dp(this, 18), Gravity.CENTER));
        add.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectTab(TAB_PEOPLE);
                if (query != null) query.requestFocus();
            }
        });
        bar.addView(add, new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36)));
        pane.addView(bar);
        pane.addView(Ui.hLine(this));

        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        listBox = Ui.column(this);
        listBox.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 24));
        stateText = Ui.text(this, "正在载入会话…", 14, Ui.SUB, Typeface.NORMAL);
        stateText.setGravity(Gravity.CENTER);
        stateText.setPadding(0, Ui.dp(this, 48), 0, 0);
        listBox.addView(stateText);
        sc.addView(listBox);
        pane.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return pane;
    }

    private LinearLayout buildPeoplePane() {
        LinearLayout pane = Ui.column(this);
        pane.setBackgroundColor(Ui.CARD);

        LinearLayout bar = Ui.row(this);
        bar.setPadding(Ui.dp(this, 18), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 14));
        TextView t = Ui.text(this, "联系人", 20.8f, Ui.TEXT, Typeface.BOLD);
        t.setLetterSpacing(-0.02f);
        bar.addView(t);
        pane.addView(bar);
        pane.addView(Ui.hLine(this));

        // 搜索框：网页 .pane-search + .field（圆角 13、白底、1px line 描边）
        LinearLayout box = Ui.column(this);
        box.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 4));
        query = new EditText(this);
        query.setSingleLine(true);
        query.setInputType(InputType.TYPE_CLASS_TEXT);
        query.setHint("搜用户名，直接开聊");
        query.setTextSize(15);
        query.setTextColor(Ui.TEXT);
        query.setHintTextColor(Ui.SUB);
        query.setBackground(Ui.roundStroke(0xFFFFFFFF, Ui.LINE, 13, this));
        query.setPadding(Ui.dp(this, 13), Ui.dp(this, 11), Ui.dp(this, 13), Ui.dp(this, 11));
        query.setIncludeFontPadding(false);
        query.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                search(s.toString().trim());
            }
        });
        box.addView(query);
        pane.addView(box);

        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        resultBox = Ui.column(this);
        resultBox.setPadding(Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 8), Ui.dp(this, 24));
        sc.addView(resultBox);
        pane.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return pane;
    }

    private LinearLayout buildMePane() {
        LinearLayout pane = Ui.column(this);
        pane.setBackgroundColor(Ui.CARD);
        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        LinearLayout box = Ui.column(this);

        LinearLayout bar = Ui.row(this);
        bar.setPadding(Ui.dp(this, 18), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 14));
        TextView t = Ui.text(this, "我", 20.8f, Ui.TEXT, Typeface.BOLD);
        t.setLetterSpacing(-0.02f);
        bar.addView(t);
        box.addView(bar);
        box.addView(Ui.hLine(this));

        // me-card：56 圆角头像 + 名字 17/750 + @id
        LinearLayout card = Ui.row(this);
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 22), Ui.dp(this, 16), Ui.dp(this, 12));
        String name = session.displayName != null && !session.displayName.isEmpty()
                ? session.displayName : session.username;
        card.addView(new Ui.AvatarView(this, name, Ui.dp(this, 56)));
        LinearLayout who = Ui.column(this);
        who.setPadding(Ui.dp(this, 14), 0, 0, 0);
        TextView nm = Ui.text(this, name, 17, Ui.TEXT, Typeface.BOLD);
        nm.setLetterSpacing(-0.01f);
        who.addView(nm);
        TextView uid = Ui.text(this, "@" + session.username, 12, Ui.SUB, Typeface.NORMAL);
        uid.setPadding(0, Ui.dp(this, 3), 0, 0);
        who.addView(uid);
        card.addView(who);
        box.addView(card);

        box.addView(sectionLabel("账号"));
        LinearLayout g1 = groupBox();
        g1.addView(meRow("安全码与备份", "端到端加密的钥匙", Ui.TEXT, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("端到端加密")
                        .setMessage("消息在设备上加密后才上传，服务器只存密文。\n"
                                + "换设备时靠同一账号的其它设备接力交付历史密钥。")
                        .setPositiveButton("知道了", null)
                        .show();
            }
        }));
        box.addView(g1);

        box.addView(sectionLabel("登录"));
        LinearLayout g2 = groupBox();
        g2.addView(meRow("退出登录", "@" + session.username, 0xFFB4453C, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("退出登录")
                        .setMessage("退出后需要重新用 YAONET 账号登录。本机密钥保留，重新登录可继续解历史消息。")
                        .setPositiveButton("退出", new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                Session.clear();
                                startActivity(new Intent(MainActivity.this, LoginActivity.class));
                                finish();
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        }));
        box.addView(g2);

        TextView ver = Ui.text(this, "YAONET Chat 0.5.0 · 端到端加密", 12, Ui.SUB, Typeface.NORMAL);
        ver.setGravity(Gravity.CENTER);
        ver.setPadding(0, Ui.dp(this, 24), 0, Ui.dp(this, 24));
        box.addView(ver);

        sc.addView(box);
        pane.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return pane;
    }

    private TextView sectionLabel(String s) {
        TextView t = Ui.text(this, s, 12, Ui.SUB, Typeface.BOLD);
        t.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), 0, Ui.dp(this, 6));
        t.setLetterSpacing(0.06f);
        return t;
    }

    private LinearLayout groupBox() {
        LinearLayout g = Ui.column(this);
        g.setBackground(Ui.round(Ui.FIELD, 14, this));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, 16);
        lp.rightMargin = Ui.dp(this, 16);
        g.setLayoutParams(lp);
        return g;
    }

    private LinearLayout meRow(String label, String sub, int color, View.OnClickListener click) {
        LinearLayout r = Ui.row(this);
        r.setPadding(Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14));
        LinearLayout col = Ui.column(this);
        col.addView(Ui.text(this, label, 15, color, Typeface.NORMAL));
        if (sub != null && !sub.isEmpty()) {
            TextView s = Ui.text(this, sub, 12, Ui.SUB, Typeface.NORMAL);
            s.setPadding(0, Ui.dp(this, 2), 0, 0);
            col.addView(s);
        }
        r.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        r.setClickable(true);
        r.setOnClickListener(click);
        return r;
    }

    private LinearLayout buildDock() {
        LinearLayout wrap = Ui.column(this);
        wrap.addView(Ui.hLine(this));
        dock = Ui.row(this);
        dock.setBackgroundColor(Ui.CARD);
        dock.setPadding(Ui.dp(this, 8), Ui.dp(this, 7), Ui.dp(this, 8), Ui.dp(this, 9));
        String[] labels = {"聊天", "联系人", "我"};
        int[] icons = {Ui.IC_CHAT, Ui.IC_PEOPLE, Ui.IC_ME};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            LinearLayout item = Ui.column(this);
            item.setGravity(Gravity.CENTER_HORIZONTAL);
            item.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 4));
            Ui.Icon ic = Ui.icon(this, icons[i], 22, Ui.SUB);
            ic.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(this, 22), Ui.dp(this, 22)));
            item.addView(ic);
            TextView lb = Ui.text(this, labels[i], 11.5f, Ui.SUB, Typeface.NORMAL);
            lb.setPadding(0, Ui.dp(this, 3), 0, 0);
            item.addView(lb);
            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectTab(idx);
                }
            });
            dock.addView(item, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            dockViews[i] = item;
        }
        wrap.addView(dock);
        return wrap;
    }

    private void selectTab(int t) {
        tab = t;
        chatPane.setVisibility(t == TAB_CHAT ? View.VISIBLE : View.GONE);
        peoplePane.setVisibility(t == TAB_PEOPLE ? View.VISIBLE : View.GONE);
        mePane.setVisibility(t == TAB_ME ? View.VISIBLE : View.GONE);
        for (int i = 0; i < dockViews.length; i++) {
            LinearLayout item = (LinearLayout) dockViews[i];
            boolean on = i == t;
            // 选中态：图标与文字转品牌色，文字加粗（对应 .dock-btn.active）
            Ui.Icon ic = (Ui.Icon) item.getChildAt(0);
            ((TextView) item.getChildAt(1)).setTextColor(on ? Ui.ACCENT : Ui.SUB);
            ((TextView) item.getChildAt(1)).setTypeface(Typeface.DEFAULT, on ? Typeface.BOLD : Typeface.NORMAL);
            item.setAlpha(on ? 1f : 0.92f);
            ic.setAlpha(on ? 1f : 0.8f);
        }
    }

    // ---------------- WebSocket：用户级，任何动静都刷新列表 ----------------

    /** 补答连上之前积压的接力请求：不补的话，掉线期间别人的新设备永远拿不到旧密钥。 */
    private void servePendingKeyRequests() {
        try {
            ensureApi();
            for (Object o : api.pendingKeyRequests()) api.serveHandoff(ImApi.asMap(o));
        } catch (Exception ignored) {
        }
    }

    private void connectHub() {
        if (hubWs != null || session == null) return;
        try {
            ensureApi();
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
        try {
            if (hubWs != null) hubWs.close();
        } catch (Exception ignored) {
        }
        hubWs = null;
    }

    private String deviceId() {
        if (identity != null) return identity.id;
        return "android";
    }

    private synchronized void ensureApi() throws Exception {
        if (api != null) return;
        identity = Crypto.loadOrCreateIdentity();
        api = new ImApi(session.accessToken, identity);
        try {
            api.registerDevice();
        } catch (Exception ignored) {
        }
    }

    // ---------------- 数据 ----------------

    private void reload() {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    ensureApi();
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
        listBox.removeAllViews();
        stateText = null;
        if (convs.isEmpty()) {
            TextView empty = Ui.text(this, "还没有会话\n去「联系人」里搜个用户名，直接开聊", 14, Ui.SUB, Typeface.NORMAL);
            empty.setGravity(Gravity.CENTER);
            empty.setLineSpacing(Ui.dp(this, 4), 1f);
            empty.setPadding(0, Ui.dp(this, 48), 0, 0);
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

            // 行：padding 11/10、圆角 14、按压变 --accent-soft（.conv）
            LinearLayout card = Ui.row(this);
            card.setBackground(Ui.pressable(0x00000000, Ui.ACCENT_SOFT, 14, this));
            card.setPadding(Ui.dp(this, 10), Ui.dp(this, 11), Ui.dp(this, 10), Ui.dp(this, 11));

            final Ui.AvatarView av = new Ui.AvatarView(this, head, Ui.dp(this, 38));
            card.addView(av);

            LinearLayout mid = Ui.column(this);
            mid.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 8), 0);

            final TextView titleView = Ui.text(this, head, 15, Ui.TEXT, Typeface.BOLD);
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            mid.addView(titleView);

            final TextView previewView = Ui.text(this, "端到端加密消息", 13, Ui.SUB, Typeface.NORMAL);
            previewView.setSingleLine(true);
            previewView.setEllipsize(TextUtils.TruncateAt.END);
            previewView.setPadding(0, Ui.dp(this, 2), 0, 0);
            mid.addView(previewView);
            card.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            LinearLayout right = Ui.column(this);
            right.setGravity(Gravity.END);
            long at = Json.num(c.get("last_at"), Json.num(c.get("created_at"), 0));
            TextView time = Ui.text(this, Ui.hhmm(at), 11, Ui.SUB, Typeface.NORMAL);
            right.addView(time);
            if (unread > 0) {
                TextView badge = Ui.text(this, unread > 99 ? "99+" : String.valueOf(unread), 11,
                        0xFFFFFFFF, Typeface.BOLD);
                badge.setGravity(Gravity.CENTER);
                badge.setBackground(Ui.round(Ui.ACCENT, 9, this));
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 18));
                blp.topMargin = Ui.dp(this, 4);
                badge.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
                badge.setMinWidth(Ui.dp(this, 18));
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
            lp.bottomMargin = Ui.dp(this, 2);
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
                        if (realHead.isEmpty()) realHead = head;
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
                            if (h != null && !h.isEmpty() && !h.equals(titleView.getText().toString())) {
                                titleView.setText(h);
                                av.setName(h);
                            }
                        }
                    });
                }
            });
        }
    }

    // ---------------- 联系人 ----------------

    private void search(final String q) {
        if (q.isEmpty()) {
            resultBox.removeAllViews();
            return;
        }
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                final List<Object> users = new ArrayList<>();
                try {
                    ensureApi();
                    users.addAll(api.searchUsers(q));
                } catch (Exception ignored) {
                }
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        renderUsers(users);
                    }
                });
            }
        });
    }

    private void renderUsers(List<Object> users) {
        resultBox.removeAllViews();
        List<Object> real = new ArrayList<>();
        for (Object o : users) {
            Map<String, Object> u = ImApi.asMap(o);
            String id = Json.str(u.get("id"), "");
            if (id.isEmpty() || id.equals(session.userId)) continue;   // 不给自己发消息
            real.add(o);
        }
        if (real.isEmpty()) {
            TextView t = Ui.text(this, "没找到人", 14, Ui.SUB, Typeface.NORMAL);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, Ui.dp(this, 36), 0, 0);
            resultBox.addView(t);
            return;
        }
        for (Object o : real) {
            final Map<String, Object> u = ImApi.asMap(o);
            final String id = Json.str(u.get("id"), "");
            final String un = Json.str(u.get("username"), "");
            String nick = Json.str(u.get("nickname"), "");
            final String show = nick.isEmpty() ? un : nick;

            LinearLayout row = Ui.row(this);
            row.setBackground(Ui.pressable(0x00000000, 0xFFF4F3EF, 12, this));
            row.setPadding(Ui.dp(this, 8), Ui.dp(this, 9), Ui.dp(this, 8), Ui.dp(this, 9));
            row.addView(new Ui.AvatarView(this, show, Ui.dp(this, 38)));
            LinearLayout col = Ui.column(this);
            col.setPadding(Ui.dp(this, 10), 0, 0, 0);
            col.addView(Ui.text(this, show, 15, Ui.TEXT, Typeface.BOLD));
            TextView sub = Ui.text(this, "@" + un, 12, Ui.SUB, Typeface.NORMAL);
            sub.setPadding(0, Ui.dp(this, 2), 0, 0);
            col.addView(sub);
            row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.setClickable(true);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openWith(id, show);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = Ui.dp(this, 2);
            resultBox.addView(row, lp);
        }
    }

    private void openWith(final String userId, final String name) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String convId = null;
                try {
                    ensureApi();
                    convId = api.openDm(userId);
                } catch (Exception ignored) {
                }
                final String cid = convId;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (cid == null || cid.isEmpty()) return;
                        Intent i = new Intent(MainActivity.this, ChatActivity.class);
                        i.putExtra("conv", cid);
                        i.putExtra("title", name);
                        startActivity(i);
                        selectTab(TAB_CHAT);
                        reload();
                    }
                });
            }
        });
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
}
