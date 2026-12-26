package org.yaonet.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.yaonet.core.Crypto;
import org.yaonet.core.ImApi;
import org.yaonet.core.Json;
import org.yaonet.core.Session;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 会话列表：白卡 + 圆角头像 + 标题/预览/时间/未读，点击进聊天页。 */
public class MainActivity extends Activity {

    private Session session;
    private Crypto.Identity identity;
    private ImApi api;

    private LinearLayout listBox;
    private TextView stateText;
    private TextView avatarMe;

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
    }

    private void buildUi() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);

        // 顶栏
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
                new android.app.AlertDialog.Builder(MainActivity.this)
                        .setTitle(session.displayName != null ? session.displayName : session.username)
                        .setMessage("@" + session.username + "\n已通过 YAONET ONE 登录")
                        .setPositiveButton("退出登录", new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int w) {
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

    private void reload() {
        if (api == null && identity == null) {
            Ui.io.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        identity = Crypto.loadOrCreateIdentity();
                        api = new ImApi(session.accessToken, identity);
                        try {
                            api.registerDevice();
                        } catch (Exception ignored) {
                        }
                        final List<Object> convs = api.conversations();
                        Ui.ui.post(new Runnable() {
                            @Override
                            public void run() {
                                render(convs);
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
        } else if (api != null) {
            Ui.io.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        final List<Object> convs = api.conversations();
                        Ui.ui.post(new Runnable() {
                            @Override
                            public void run() {
                                render(convs);
                            }
                        });
                    } catch (Exception ignored) {
                    }
                }
            });
        }
    }

    private void render(List<Object> convs) {
        listBox.removeAllViews();
        stateText = null;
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
            final String head = title.isEmpty() ? "会话" : title;

            LinearLayout card = Ui.row(this);
            card.setBackground(Ui.round(Ui.CARD, 16, this));
            card.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));

            card.addView(Ui.avatar(this, head, 50));
            LinearLayout mid = Ui.column(this);
            mid.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 8), 0);

            final TextView titleView = Ui.text(this, head, 16, Ui.TEXT, Typeface.BOLD);
            titleView.setSingleLine(true);
            titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
            mid.addView(titleView);

            final TextView previewView = Ui.text(this, "端到端加密消息", 13.5f, Ui.SUB, Typeface.NORMAL);
            previewView.setSingleLine(true);
            previewView.setEllipsize(android.text.TextUtils.TruncateAt.END);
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

            // 预览与真实标题要解密/查成员才知道，放到后台再补
            final long epoch = lastEpoch;
            final String body = Json.str(c.get("last_body"), null);
            final String iv = Json.str(c.get("last_iv"), null);
            final String kind = Json.str(c.get("kind"), "");
            final String rawTitle = title;
            Ui.io.execute(new Runnable() {
                @Override
                public void run() {
                    String preview = null;
                    String realHead = rawTitle;
                    try {
                        List<Object> members = api.members(convId);
                        if (realHead.isEmpty()) {
                            for (Object mo : members) {
                                Map<String, Object> m = ImApi.asMap(mo);
                                String uid = Json.str(m.get("user_id"), Json.str(m.get("id"), ""));
                                if (!uid.equals(session.userId)) {
                                    realHead = Json.str(m.get("username"), Json.str(m.get("name"), "会话"));
                                    break;
                                }
                            }
                        }
                        if (body != null && iv != null && epoch > 0) {
                            api.ensureConvKey(convId, epoch, members);
                            preview = api.decryptText(convId, epoch, body, iv);
                        }
                    } catch (Exception ignored) {
                    }
                    final String p = preview;
                    final String h = realHead;
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (p != null) previewView.setText(p);
                            else if ("text".equals(kind)) previewView.setText("端到端加密消息");
                            if (!h.isEmpty() && !h.equals(titleView.getText().toString())) {
                                titleView.setText(h);
                            }
                        }
                    });
                }
            });
        }
    }

    private String initial(String s) {
        if (s == null || s.trim().isEmpty()) return "?";
        return s.trim().substring(0, 1).toUpperCase();
    }
}
