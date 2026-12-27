package org.yaonet.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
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
 * 群成员管理（群主 / 管理员）。
 *
 * 规则跟 mini_chat 那套一致，但把它的两个漏洞补上了：
 *   · 群主：能把普通成员设成管理员、取消管理员、移出任何人（自己除外）；
 *   · 管理员：只能移出普通成员，动不了群主和同级管理员——mini_chat 那边是后端只认 admin
 *     不认目标角色，管理员之间可以互踢，很容易把群踢成两半；
 *   · 设/取消管理员只有群主能做，mini_chat 的前端给管理员也画了这个按钮，点了报「仅群主可操作」。
 */
public class MemberAdminActivity extends Activity {

    private String convId;
    private String myRole = "member";
    private ImApi api;
    private final List<Map<String, Object>> members = new ArrayList<>();
    private LinearLayout body;
    private String err;
    private String myUid = "";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.statusBar(this, 0xFFF1F2F0, true);
        convId = getIntent().getStringExtra("conv");
        String r = getIntent().getStringExtra("role");
        if (r != null && !r.isEmpty()) myRole = r;

        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(0xFFF1F2F0);

        LinearLayout bar = Ui.headerBar(this);
        FrameLayout back = new FrameLayout(this);
        back.addView(Ui.icon(this, Ui.IC_BACK, 18, Ui.TEXT), new FrameLayout.LayoutParams(
                Ui.dp(this, 18), Ui.dp(this, 18), Gravity.CENTER));
        back.setBackground(Ui.pressable(0x00000000, 0x14000000, 22, this));
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(back, new LinearLayout.LayoutParams(Ui.dp(this, 40), Ui.dp(this, 40)));

        TextView t = Ui.text(this, "群成员", 16.5f, Ui.TEXT, Typeface.BOLD);
        t.setGravity(Gravity.CENTER);
        bar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(new View(this), new LinearLayout.LayoutParams(Ui.dp(this, 40), 1));
        root.addView(bar);

        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        body = Ui.column(this);
        sc.addView(body, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        load();
    }

    private ImApi apiOf() {
        if (api != null) return api;
        try {
            Crypto.Identity id = Crypto.loadOrCreateIdentity();
            Session s = Session.load();
            if (id == null || s == null || s.accessToken == null) return null;
            api = new ImApi(s.accessToken, id);
            return api;
        } catch (Exception e) {
            return null;
        }
    }

    private void load() {
        err = null;
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                List<Object> raw = null;
                String e = null;
                try {
                    ImApi a = apiOf();
                    if (a != null && myUid.isEmpty()) myUid = a.dev.id;
                    if (a == null) {
                        e = "本机身份没准备好";
                    } else {
                        raw = a.members(convId);
                    }
                } catch (Exception ex) {
                    e = ex.getMessage();
                }
                final List<Object> fr = raw;
                final String fe = e;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        members.clear();
                        if (fr != null) {
                            for (Object o : fr) members.add(ImApi.asMap(o));
                        }
                        err = fe;
                        render();
                    }
                });
            }
        });
    }

    private void render() {
        body.removeAllViews();
        body.addView(tipCard());
        body.addView(listCard());
    }

    private View tipCard() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(Ui.round(Ui.ACCENT_SOFT, 14, this));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, 10);
        lp.rightMargin = Ui.dp(this, 10);
        lp.topMargin = Ui.dp(this, 10);
        c.setLayoutParams(lp);
        c.setPadding(Ui.dp(this, 15), Ui.dp(this, 13), Ui.dp(this, 15), Ui.dp(this, 13));

        boolean owner = "owner".equals(myRole);
        TextView h = Ui.text(this, owner ? "你是群主" : "你是管理员", 14, Ui.ACCENT, Ui.W700);
        c.addView(h);
        TextView p = Ui.text(this,
                owner ? "可以设管理员、取消管理员，也能把任何成员移出群聊。"
                        : "可以把普通成员移出群聊；群主和同级管理员你动不了。",
                12, Ui.SUB, Typeface.NORMAL);
        p.setPadding(0, Ui.dp(this, 4), 0, 0);
        p.setLineSpacing(Ui.dp(this, 2), 1f);
        c.addView(p);
        return c;
    }

    private View listCard() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(Ui.round(Ui.CARD, 14, this));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, 10);
        lp.rightMargin = Ui.dp(this, 10);
        lp.topMargin = Ui.dp(this, 10);
        lp.bottomMargin = Ui.dp(this, 24);
        c.setLayoutParams(lp);

        TextView head = Ui.text(this, "共 " + members.size() + " 人", 12.5f, Ui.SUB, Typeface.NORMAL);
        head.setPadding(Ui.dp(this, 15), Ui.dp(this, 13), Ui.dp(this, 15), Ui.dp(this, 9));
        c.addView(head);

        if (err != null) {
            TextView e = Ui.text(this, "读取失败：" + err, 13, 0xFFD93A3A, Typeface.NORMAL);
            e.setPadding(Ui.dp(this, 15), Ui.dp(this, 12), Ui.dp(this, 15), Ui.dp(this, 20));
            c.addView(e);
            return c;
        }
        for (int i = 0; i < members.size(); i++) {
            c.addView(memberRow(members.get(i)));
            if (i != members.size() - 1) c.addView(divider());
        }
        return c;
    }

    private View memberRow(final Map<String, Object> m) {
        final String uid = Json.str(m.get("id"), "");
        final String role = Json.str(m.get("role"), "member");
        String nick = Json.str(m.get("nickname"), "");
        if (nick.isEmpty()) nick = Json.str(m.get("username"), "");
        final String fnick = nick;
        String alias = Json.str(m.get("alias"), "");

        LinearLayout r = Ui.row(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(Ui.dp(this, 15), Ui.dp(this, 10), Ui.dp(this, 13), Ui.dp(this, 10));
        r.setMinimumHeight(Ui.dp(this, 58));

        Ui.AvatarView a = new Ui.AvatarView(this, nick, Ui.dp(this, 38));
        a.setAvatar(Json.str(m.get("avatar"), ""));
        r.addView(a);

        LinearLayout mid = Ui.column(this);
        mid.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 8), 0);
        LinearLayout nameLine = Ui.row(this);
        nameLine.setGravity(Gravity.CENTER_VERTICAL);
        TextView n = Ui.text(this, nick, 14.5f, Ui.TEXT, Ui.W600);
        nameLine.addView(n);
        if ("owner".equals(role)) {
            nameLine.addView(badge("群主", 0xFFF1EAD8, 0xFF8A6A17));
        } else if ("admin".equals(role)) {
            nameLine.addView(badge("管理员", 0xFFFFF2CC, 0xFF8A6A17));
        }
        mid.addView(nameLine);
        String sub = alias.isEmpty() ? "" : "群昵称 " + alias;
        if (!sub.isEmpty()) {
            TextView s = Ui.text(this, sub, 11.5f, Ui.SUB, Typeface.NORMAL);
            s.setPadding(0, Ui.dp(this, 2), 0, 0);
            s.setSingleLine(true);
            s.setEllipsize(TextUtils.TruncateAt.END);
            mid.addView(s);
        }
        r.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        boolean owner = "owner".equals(myRole);
        // 群主能管所有人（自己除外）；管理员只能管普通成员
        boolean canKick = !uid.equals(myUid) && (owner || "member".equals(role));
        boolean canGrant = owner && !uid.equals(myUid) && !"owner".equals(role);

        LinearLayout acts = Ui.row(this);
        acts.setGravity(Gravity.CENTER_VERTICAL);
        if (canGrant) {
            acts.addView(actBtn("admin".equals(role) ? "取消管理" : "设为管理", Ui.ACCENT, 0xFFE6EFE9,
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            setRole(uid, "admin".equals(role) ? "member" : "admin");
                        }
                    }));
        }
        if (canKick) {
            acts.addView(actBtn("移出", 0xFFD93A3A, 0xFFFBECEC, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    confirmKick(uid, fnick);
                }
            }));
        }
        if (acts.getChildCount() > 0) r.addView(acts);
        return r;
    }

    private View badge(String label, int bg, int ink) {
        TextView b = Ui.text(this, label, 10.5f, ink, Ui.W700);
        b.setGravity(Gravity.CENTER);
        b.setBackground(Ui.round(bg, 7, this));
        b.setPadding(Ui.dp(this, 6), Ui.dp(this, 1.5f), Ui.dp(this, 6), Ui.dp(this, 1.5f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, 6);
        b.setLayoutParams(lp);
        return b;
    }

    private View actBtn(String label, int ink, int bg, View.OnClickListener click) {
        TextView t = Ui.text(this, label, 12.5f, ink, Ui.W600);
        t.setGravity(Gravity.CENTER);
        t.setBackground(Ui.pressable(bg, 0x22000000, 9, this));
        t.setPadding(Ui.dp(this, 10), Ui.dp(this, 5.5f), Ui.dp(this, 10), Ui.dp(this, 5.5f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, 6);
        t.setLayoutParams(lp);
        t.setOnClickListener(click);
        return t;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(0x0F000000);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 0.8f)));
        lp.leftMargin = Ui.dp(this, 65);
        v.setLayoutParams(lp);
        return v;
    }

    private void setRole(final String uid, final String role) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String e = null;
                try {
                    ImApi a = apiOf();
                    if (a == null) e = "本机身份没准备好";
                    else a.setMemberRole(convId, uid, role);
                } catch (Exception ex) {
                    e = ex.getMessage();
                }
                final String fe = e;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (fe != null) {
                            toast(fe);
                        } else {
                            toast("admin".equals(role) ? "已设为管理员" : "已取消管理员");
                            load();
                        }
                    }
                });
            }
        });
    }

    private void confirmKick(final String uid, String nick) {
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 12));
        card.addView(Ui.text(this, "移出群聊", 16.5f, Ui.TEXT, Typeface.BOLD));
        TextView msg = Ui.text(this, "把「" + nick + "」移出群聊？他会看不到后面的消息，需要重新被邀请才能回来。",
                13, Ui.SUB, Typeface.NORMAL);
        msg.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 16));
        msg.setLineSpacing(Ui.dp(this, 3), 1f);
        card.addView(msg);

        TextView ok = Ui.text(this, "移出", 15, 0xFFD93A3A, Typeface.BOLD);
        ok.setGravity(Gravity.CENTER);
        ok.setPadding(0, Ui.dp(this, 13), 0, Ui.dp(this, 13));
        ok.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
                doKick(uid);
            }
        });
        card.addView(ok);
        TextView cancel = Ui.text(this, "取消", 15, Ui.SUB, Typeface.NORMAL);
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(0, Ui.dp(this, 13), 0, Ui.dp(this, 13));
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        card.addView(cancel);

        d.setContentView(card);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            android.util.DisplayMetrics m = getResources().getDisplayMetrics();
            w.setLayout((int) (m.widthPixels * 0.86f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
    }

    private void doKick(final String uid) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String e = null;
                try {
                    ImApi a = apiOf();
                    if (a == null) e = "本机身份没准备好";
                    else a.removeMember(convId, uid);
                } catch (Exception ex) {
                    e = ex.getMessage();
                }
                final String fe = e;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (fe != null) {
                            toast(fe);
                        } else {
                            toast("已移出");
                            load();
                        }
                    }
                });
            }
        });
    }

    private void toast(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }
}
