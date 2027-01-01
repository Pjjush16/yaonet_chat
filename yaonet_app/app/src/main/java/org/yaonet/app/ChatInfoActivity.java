package org.yaonet.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.yaonet.core.ImApi;
import org.yaonet.core.Json;
import org.yaonet.core.Session;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 聊天信息（微信「聊天信息」页的对应物）：从聊天页右上角三个点进来。
 *
 * 群聊和单聊共用这一个页面，差别只在群才有的那几组：
 * 成员网格 / 群聊名称 / 群公告 / 我在群里的昵称 / 显示群成员昵称 / 进群方式与时间 / 退群解散。
 *
 * 只放真实生效的东西：
 *  - 消息免打扰真的会让这个会话不再弹通知（Notifier 里查 kv）
 *  - 置顶真的会把这条排到会话列表最前面（MainActivity 渲染时查 kv）
 *  - 群名 / 公告 / 群内昵称走后端（群主才能改前两个）
 *  - 清空聊天记录删的是本机 msgs 表，不动服务端
 */
public class ChatInfoActivity extends Activity {

    private Session session;
    private ImApi api;

    private String convId = "";
    private String title = "";
    private String avatarUrl = "";
    private boolean group;

    private LinearLayout body;
    private TextView headTitle;

    private final List<Object> members = new ArrayList<>();
    private boolean iAmOwner;
    private boolean iAmAdmin;
    private String myRole = "member";
    private String notice = "";
    private String myAlias = "";
    private long myJoined;
    private String invitedName = "";
    private boolean loaded;
    private boolean changed;
    /** 服务端记着的置顶 / 免打扰。本地 kv 只当缓存，权威值以这里为准。 */
    private boolean srvPinned;
    private boolean srvMuted;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.statusBar(this, 0xFFF1F2F0, true);
        session = Session.load();
        if (session == null) {
            finish();
            return;
        }
        convId = getIntent().getStringExtra("conv");
        title = getIntent().getStringExtra("title");
        avatarUrl = getIntent().getStringExtra("avatar");
        group = "group".equals(getIntent().getStringExtra("kind"));
        if (convId == null || convId.isEmpty()) {
            finish();
            return;
        }
        if (title == null) title = "";
        build();
        load();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 昵称头像可能刚在资料页改过
        if (loaded) load();
    }

    // ---------------- 骨架 ----------------

    private void build() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(0xFFF1F2F0);

        LinearLayout bar = Ui.headerBar(this);
        bar.setBackgroundColor(0xFFF1F2F0);
        FrameLayout backBox = new FrameLayout(this);
        backBox.setBackground(Ui.pressable(0x00000000, 0x1A2D5A4A, 12, this));
        backBox.addView(Ui.icon(this, Ui.IC_BACK, 18, Ui.TEXT),
                new FrameLayout.LayoutParams(Ui.dp(this, 18), Ui.dp(this, 18), Gravity.CENTER));
        backBox.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(backBox, new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36)));

        headTitle = Ui.text(this, group ? "聊天信息" : "聊天信息", 17, Ui.TEXT, Typeface.BOLD);
        headTitle.setGravity(Gravity.CENTER);
        bar.addView(headTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        // 右侧留出和返回键等宽的空位，标题才真正居中
        bar.addView(new View(this), new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36)));
        root.addView(bar);

        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        body = Ui.column(this);
        body.setPadding(0, 0, 0, Ui.dp(this, 28));
        sc.addView(body);
        root.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        render();
    }

    // ---------------- 数据 ----------------

    private void load() {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    List<Object> ms = apiOf().members(convId);
                    members.clear();
                    members.addAll(ms);
                    // 列表接口顺带把群公告带回来了，省一个专用接口
                    List<Object> convs = apiOf().conversations();
                    for (Object o : convs) {
                        Map<String, Object> c = ImApi.asMap(o);
                        if (convId.equals(Json.str(c.get("id"), ""))) {
                            String t = Json.str(c.get("title"), "");
                            if (t != null && !t.isEmpty()) title = t;
                            notice = Json.str(c.get("notice"), "");
                            srvPinned = Json.num(c.get("pinned"), 0) == 1;
                            srvMuted = Json.num(c.get("muted"), 0) == 1;
                            break;
                        }
                    }
                    // 置顶/免打扰以前只存本机。第一次升级上来要把老设置迁到服务端，
                    // 之后一律以服务端为准——否则两边各自记一份，谁改都不生效。
                    LocalStore ls = LocalStore.get(ChatInfoActivity.this);
                    String flag = ls.getKv("prefsSync:" + convId);
                    if (flag == null || flag.isEmpty()) {
                        ls.putKv("prefsSync:" + convId, "1");
                        String op = ls.getKv("pin:" + convId);
                        String om = ls.getKv("mute:" + convId);
                        try {
                            if (!srvPinned && op != null && !op.isEmpty()) {
                                apiOf().setPrefs(convId, true, null);
                                srvPinned = true;
                            }
                            if (!srvMuted && om != null && !om.isEmpty()) {
                                apiOf().setPrefs(convId, null, true);
                                srvMuted = true;
                            }
                        } catch (Exception ignored) {
                        }
                    } else {
                        ls.putKv("pin:" + convId, srvPinned ? "1" : "");
                        ls.putKv("mute:" + convId, srvMuted ? "1" : "");
                    }
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String fe = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (fe != null) {
                            toast("读取失败：" + fe);
                            return;
                        }
                        // 传进来的 kind 可能是猜的（刚进会话时成员还没拉到），成员一回来就以它为准
                        if (!group && members.size() > 2) group = true;
                        parseMe();
                        loaded = true;
                        render();
                    }
                });
            }
        });
    }

    /** 和聊天页同一套：读本机身份，建一个带 token 的客户端。 */
    private ImApi apiOf() {
        if (api != null) return api;
        try {
            org.yaonet.core.Crypto.Identity id = org.yaonet.core.Crypto.loadOrCreateIdentity();
            api = new ImApi(session.accessToken, id);
        } catch (Exception ignored) {
        }
        return api;
    }

    /** 从成员表里挑出自己那一条：角色、群内昵称、进群时间、谁拉进来的。 */
    private void parseMe() {
        iAmOwner = false;
        iAmAdmin = false;
        myRole = "member";
        myAlias = "";
        myJoined = 0;
        invitedName = "";
        for (Object o : members) {
            Map<String, Object> m = ImApi.asMap(o);
            if (!session.userId.equals(Json.str(m.get("id"), ""))) continue;
            myRole = Json.str(m.get("role"), "member");
            iAmOwner = "owner".equals(myRole);
            iAmAdmin = iAmOwner || "admin".equals(myRole);
            myAlias = Json.str(m.get("alias"), "");
            myJoined = Json.num(m.get("joined_at"), 0);
            invitedName = Json.str(m.get("invited_name"), "");
            break;
        }
    }

    // ---------------- 渲染 ----------------

    private void render() {
        if (body == null) return;
        body.removeAllViews();
        headTitle.setText(group && members.size() > 0
                ? "聊天信息(" + members.size() + ")" : "聊天信息");

        if (group) {
            body.addView(membersCard());
            if (loaded && (iAmOwner || "admin".equals(myRole))) body.addView(adminCard());
            // 加密那行原来挂在聊天页顶栏的锁按钮上，现在挪到这儿：
            // 人员区（成员网格 + 成员管理）下、群资料与免打扰这些设置上
            body.addView(encryptionCard());
            if (loaded) renderGroupRows();
        } else {
            body.addView(dmHeadCard());
            body.addView(encryptionCard());
        }
        body.addView(notifyCard());
        if (group && loaded) body.addView(groupInfoCard());
        body.addView(clearCard());
        if (group && loaded) body.addView(dangerCard());
    }

    /**
     * 端到端加密：群聊和单聊都有，位置固定在人员区下面、其它设置上面。
     * 点进去是安全码（原来聊天页顶栏那个锁按钮干的事），副标题顺带告诉你核对过没有。
     */
    private View encryptionCard() {
        LinearLayout card = card();
        LinearLayout r = Ui.row(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(Ui.dp(this, 15), Ui.dp(this, 12), Ui.dp(this, 13), Ui.dp(this, 12));
        r.setBackground(Ui.pressable(0x00000000, 0x0D000000, 0, this));

        FrameLayout ico = new FrameLayout(this);
        ico.setBackground(Ui.round(Ui.ACCENT_SOFT, 9, this));
        ico.addView(Ui.icon(this, Ui.IC_LOCK, 15, Ui.ACCENT),
                new FrameLayout.LayoutParams(Ui.dp(this, 15), Ui.dp(this, 15), Gravity.CENTER));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                Ui.dp(this, 30), Ui.dp(this, 30));
        ilp.rightMargin = Ui.dp(this, 11);
        r.addView(ico, ilp);

        LinearLayout mid = Ui.column(this);
        mid.addView(Ui.text(this, "端到端加密", 15.5f, Ui.TEXT, Typeface.NORMAL));
        TextView sub = Ui.text(this, SecuritySheet.marked(this, convId)
                        ? "消息只有收发两端能解 · 安全码已核对"
                        : "消息只有收发两端能解 · 点开核对安全码",
                11.5f, Ui.SUB, Typeface.NORMAL);
        sub.setPadding(0, Ui.dp(this, 3), 0, 0);
        mid.addView(sub);
        r.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        r.addView(chevron());

        r.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                SecuritySheet.open(ChatInfoActivity.this, apiOf(), convId);
            }
        });
        card.addView(r);
        return card;
    }

    /** 群管理入口：只有群主和管理员看得到，普通成员连这一行都不出现。 */
    private View adminCard() {
        LinearLayout card = card();
        LinearLayout r = Ui.row(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(Ui.dp(this, 15), Ui.dp(this, 13), Ui.dp(this, 13), Ui.dp(this, 13));
        r.setBackground(Ui.pressable(0x00000000, 0x0D000000, 0, this));

        LinearLayout mid = Ui.column(this);
        mid.addView(Ui.text(this, "成员管理", 15.5f, Ui.TEXT, Typeface.NORMAL));
        TextView sub = Ui.text(this,
                iAmOwner ? "设管理员、取消管理员、移出成员" : "把普通成员移出群聊",
                11.5f, Ui.SUB, Typeface.NORMAL);
        sub.setPadding(0, Ui.dp(this, 3), 0, 0);
        mid.addView(sub);
        r.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        r.addView(chevron());

        r.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent i = new Intent(ChatInfoActivity.this, MemberAdminActivity.class);
                i.putExtra("conv", convId);
                i.putExtra("role", myRole);
                startActivityForResult(i, 1003);
            }
        });
        card.addView(r);
        return card;
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        // 成员可能被踢掉或改了角色，回来重拉一次
        if (req == 1003) load();
    }

    /** 成员还没回来时先把格子占住：一屏骨头总好过整页从「群」跳成空白再跳回来。 */
    private View skeletonGrid() {
        LinearLayout grid = Ui.column(this);
        grid.setPadding(Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 12));
        LinearLayout line = Ui.row(this);
        for (int i = 0; i < 5; i++) {
            LinearLayout c = Ui.column(this);
            c.setGravity(Gravity.CENTER_HORIZONTAL);
            c.setPadding(0, 0, 0, Ui.dp(this, 12));
            View dot = new View(this);
            dot.setBackground(Ui.round(0xFFE9EBE7, 22, this));
            c.addView(dot, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
            View bar = new View(this);
            bar.setBackground(Ui.round(0xFFE9EBE7, 3, this));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 26), Ui.dp(this, 8));
            blp.topMargin = Ui.dp(this, 7);
            c.addView(bar, blp);
            line.addView(c, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        grid.addView(line);
        return grid;
    }

    /** 群成员网格：一行 5 个，最后一个是虚线加号。 */
    private View membersCard() {
        LinearLayout card = card();
        if (members.isEmpty()) {
            card.addView(skeletonGrid());
            return card;
        }
        LinearLayout grid = Ui.column(this);
        grid.setPadding(Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 6));

        int per = 5;
        int maxCells = 15;
        int show = Math.min(members.size(), maxCells - 1);
        int rows = (show + 1 + per - 1) / per;   // 多留一格给加号
        int idx = 0;
        for (int r = 0; r < rows; r++) {
            LinearLayout line = Ui.row(this);
            for (int c = 0; c < per; c++) {
                View cell;
                if (idx < show) {
                    cell = memberCell(ImApi.asMap(members.get(idx)));
                } else if (idx == show) {
                    cell = addCell();
                } else {
                    cell = new View(this);
                }
                line.addView(cell, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                idx++;
            }
            grid.addView(line);
        }
        card.addView(grid);

        if (members.size() > maxCells - 1) {
            LinearLayout more = Ui.row(this);
            more.setGravity(Gravity.CENTER);
            more.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 12));
            TextView t = Ui.text(this, "查看全部 " + members.size() + " 名群成员", 13.5f, Ui.SUB, Typeface.NORMAL);
            more.addView(t);
            more.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openAllMembers();
                }
            });
            card.addView(more);
        } else {
            card.addView(pad(Ui.dp(this, 8)));
        }
        return card;
    }

    private View memberCell(Map<String, Object> m) {
        LinearLayout c = Ui.column(this);
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        c.setPadding(0, 0, 0, Ui.dp(this, 12));

        String alias = Json.str(m.get("alias"), "");
        String nick = Json.str(m.get("nickname"), "");
        String user = Json.str(m.get("username"), "");
        String show = !alias.isEmpty() ? alias : (!nick.isEmpty() ? nick : user);
        String av = Json.str(m.get("avatar"), "");

        Ui.AvatarView a = new Ui.AvatarView(this, show, Ui.dp(this, 44));
        a.setAvatar(av);
        String role = Json.str(m.get("role"), "member");
        if ("owner".equals(role) || "admin".equals(role)) {
            // 群主 / 管理员在头像右上角挂一个小角标，不占名字那一行
            FrameLayout wrap = new FrameLayout(this);
            wrap.addView(a, new FrameLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
            TextView tag = Ui.text(this, "owner".equals(role) ? "主" : "管", 9.5f, 0xFF6B5210, Ui.W700);
            tag.setGravity(Gravity.CENTER);
            tag.setBackground(Ui.round(0xFFF6E1A8, 8, this));
            FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                    Ui.dp(this, 16), Ui.dp(this, 16), Gravity.END | Gravity.TOP);
            wrap.addView(tag, tlp);
            c.addView(wrap, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
        } else {
            c.addView(a);
        }

        TextView n = Ui.text(this, show, 11, Ui.SUB, Typeface.NORMAL);
        n.setSingleLine(true);
        n.setEllipsize(TextUtils.TruncateAt.END);
        n.setGravity(Gravity.CENTER);
        n.setMaxWidth(Ui.dp(this, 56));
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = Ui.dp(this, 5);
        c.addView(n, nlp);
        return c;
    }

    private View addCell() {
        LinearLayout c = Ui.column(this);
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        c.setPadding(0, 0, 0, Ui.dp(this, 12));
        FrameLayout box = new FrameLayout(this);
        box.setBackground(Ui.dashed(0x3D000000, 14, this));
        box.addView(Ui.icon(this, Ui.IC_ADD, 20, Ui.SUB),
                new FrameLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20), Gravity.CENTER));
        c.addView(box, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
        TextView n = Ui.text(this, "加人", 11, Ui.SUB, Typeface.NORMAL);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = Ui.dp(this, 5);
        c.addView(n, nlp);
        c.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openAddMember();
            }
        });
        return c;
    }

    /** 单聊头部：对方头像 + 名字，点开是资料页。 */
    private View dmHeadCard() {
        LinearLayout card = card();
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16));
        Ui.AvatarView a = new Ui.AvatarView(this, title, Ui.dp(this, 52));
        a.setAvatar(avatarUrl);
        row.addView(a);
        LinearLayout col = Ui.column(this);
        col.setPadding(Ui.dp(this, 13), 0, 0, 0);
        TextView n = Ui.text(this, title, 16, Ui.TEXT, Ui.W700);
        col.addView(n);
        TextView s = Ui.text(this, "端到端加密 · 消息只有你们两端能解", 12, Ui.SUB, Typeface.NORMAL);
        s.setPadding(0, Ui.dp(this, 3), 0, 0);
        col.addView(s);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(chevron());
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toast("资料页从通讯录进入");
            }
        });
        card.addView(row);
        return card;
    }

    private void renderGroupRows() {
        LinearLayout card = card();
        card.addView(row("群聊名称", title, iAmOwner, false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!iAmOwner) {
                    toast("只有群主能改群名");
                    return;
                }
                input("修改群聊名称", title, false, new InputCb() {
                    @Override
                    public void onInput(String text) {
                        saveTitle(text);
                    }
                });
            }
        }));
        card.addView(divider());
        card.addView(row("群公告", notice.isEmpty() ? "未设置" : oneLine(notice),
                iAmOwner, false, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (!iAmOwner) {
                            toast("只有群主能改群公告");
                            return;
                        }
                        inputNotice();
                    }
                }));
        body.addView(card);

        // 两个入口并排：左边群码、右边我的码。竖着堆会让右下角空出一大块。
        LinearLayout qrBtns = Ui.row(this);
        LinearLayout.LayoutParams ql = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ql.topMargin = Ui.dp(this, 14);
        body.addView(qrBtns, ql);

        TextView gQr = actionBtn("群二维码", true);
        LinearLayout.LayoutParams gl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        gl.rightMargin = Ui.dp(this, 5);
        qrBtns.addView(gQr, gl);
        gQr.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!iAmAdmin) {
                    toast("只有群主和管理员能生成群二维码");
                    return;
                }
                openGroupQr();
            }
        });

        // 页面底色本身是浅灰，次要按钮再用灰底就看不见了：改成白底绿字
        TextView mQr = Ui.text(this, "我的二维码", 13.5f, Ui.ACCENT, Ui.W700);
        mQr.setGravity(Gravity.CENTER);
        mQr.setBackground(Ui.pressable(0xFFFFFFFF, 0xFFEDEAE3, 12, this));
        mQr.setPadding(Ui.dp(this, 18), Ui.dp(this, 9), Ui.dp(this, 18), Ui.dp(this, 9));
        mQr.setClickable(true);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ml.leftMargin = Ui.dp(this, 5);
        qrBtns.addView(mQr, ml);
        mQr.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openMyQr();
            }
        });
    }

    /** 我的名片码：扫了就能加我好友。跟群码一样本地画，链接里带的是我的账号 id。 */
    private void openMyQr() {
        final Ui.Sheet sh = Ui.newSheet(this);
        TextView title = Ui.text(this, "我的二维码", 17.5f, Ui.TEXT, Ui.W800);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl.bottomMargin = Ui.dp(this, 6);
        sh.body.addView(title, tl);
        sh.body.addView(Ui.text(this, "别人扫这个码就能加你为好友",
                12.5f, Ui.SUB, Typeface.NORMAL));

        final String link = "https://chat.yaonet.de5.net/?add=" + session.userId;
        final ImageView img = new ImageView(this);
        LinearLayout.LayoutParams il = new LinearLayout.LayoutParams(Ui.dp(this, 200), Ui.dp(this, 200));
        il.gravity = Gravity.CENTER_HORIZONTAL;
        il.topMargin = Ui.dp(this, 12);
        sh.body.addView(img, il);

        final TextView url = Ui.text(this, link, 11.5f, Ui.SUB, Typeface.NORMAL);
        url.setGravity(Gravity.CENTER);
        url.setPadding(0, Ui.dp(this, 10), 0, 0);
        sh.body.addView(url);

        TextView copy = actionBtn("复制链接", true);
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.topMargin = Ui.dp(this, 14);
        sh.body.addView(copy, bl);
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager)
                            getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("me", link));
                    toast("链接已复制");
                } catch (Exception e) {
                    toast("复制失败");
                }
            }
        });

        sh.show();
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final Bitmap bm = qrBitmap(link, Ui.dp(ChatInfoActivity.this, 200));
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            img.setImageBitmap(bm);
                        }
                    });
                } catch (Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            url.setText("二维码画不出来，复制链接发给对方吧");
                        }
                    });
                }
            }
        });
    }

    /** 群二维码：微信那套——管理员生成、7 天有效、重新生成就换一张，扫的人自己点加入。 */
    private void openGroupQr() {
        final Ui.Sheet sh = Ui.newSheet(this);
        TextView title = Ui.text(this, "群二维码", 17.5f, Ui.TEXT, Ui.W800);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl.bottomMargin = Ui.dp(this, 6);
        sh.body.addView(title, tl);
        TextView hint = Ui.text(this, "扫码或点链接就能申请进群，7 天后自动失效", 12.5f, Ui.SUB, Typeface.NORMAL);
        sh.body.addView(hint);

        final ImageView img = new ImageView(this);
        LinearLayout.LayoutParams il = new LinearLayout.LayoutParams(Ui.dp(this, 200), Ui.dp(this, 200));
        il.gravity = Gravity.CENTER_HORIZONTAL;
        il.topMargin = Ui.dp(this, 12);
        sh.body.addView(img, il);

        final TextView url = Ui.text(this, "正在生成…", 11.5f, Ui.SUB, Typeface.NORMAL);
        url.setGravity(Gravity.CENTER);
        url.setPadding(0, Ui.dp(this, 10), 0, 0);
        sh.body.addView(url);

        final TextView copy = actionBtn("复制链接", true);
        final TextView regen = actionBtn("重新生成", false);
        // 左右各一半：两个竖着摞的话右下角会空出一大块
        LinearLayout btns = Ui.row(this);
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.topMargin = Ui.dp(this, 14);
        sh.body.addView(btns, bl);
        LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        l1.rightMargin = Ui.dp(this, 5);
        LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        l2.leftMargin = Ui.dp(this, 5);
        btns.addView(copy, l1);
        btns.addView(regen, l2);

        sh.show();
        fetchQr(img, url);
        regen.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                regen.setEnabled(false);
                fetchQr(img, url, true);
                Ui.ui.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        regen.setEnabled(true);
                    }
                }, 800);
            }
        });
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String u = Json.str(qrUrlField, "");
                if (u.isEmpty()) return;
                try {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager)
                            getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("invite", u));
                    toast("链接已复制");
                } catch (Exception e) {
                    toast("复制失败");
                }
            }
        });
    }

    private TextView actionBtn(String text, boolean primary) {
        TextView b = Ui.text(this, text, 13.5f, primary ? 0xFFFFFFFF : Ui.TEXT, Ui.W700);
        b.setGravity(Gravity.CENTER);
        b.setBackground(Ui.pressable(primary ? Ui.ACCENT : Ui.FIELD, primary ? 0xFF24493C : 0xFFE4E1DA, 12, this));
        b.setPadding(Ui.dp(this, 18), Ui.dp(this, 9), Ui.dp(this, 18), Ui.dp(this, 9));
        b.setClickable(true);
        return b;
    }

    private String qrUrlField = "";

    private void fetchQr(final ImageView img, final TextView url) {
        fetchQr(img, url, false);
    }

    private void fetchQr(final ImageView img, final TextView url, final boolean forceNew) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String link = "";
                Exception err = null;
                try {
                    Map<String, Object> r = apiOf().joinToken(convId, false);
                    if (forceNew || Json.str(r.get("token"), "").isEmpty()) r = apiOf().joinToken(convId, true);
                    link = Json.str(r.get("url"), "");
                } catch (Exception e) {
                    err = e;
                }
                final String lk = link;
                final Exception e2 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (e2 != null || lk.isEmpty()) {
                            url.setText(e2 == null ? "生成失败" : e2.getMessage());
                            return;
                        }
                        qrUrlField = lk;
                        url.setText(lk);
                        try {
                            img.setImageBitmap(qrBitmap(lk, Ui.dp(ChatInfoActivity.this, 200)));
                        } catch (Exception e) {
                            url.setText("二维码画不出来，复制链接发给他吧");
                        }
                    }
                });
            }
        });
    }

    /** 本地画二维码：纯 Java 编码，不联网、不装扫码库的拍照权限。 */
    private Bitmap qrBitmap(String text, int size) throws Exception {
        com.google.zxing.qrcode.QRCodeWriter w = new com.google.zxing.qrcode.QRCodeWriter();
        java.util.Map<com.google.zxing.EncodeHintType, Object> hints = new java.util.HashMap<>();
        hints.put(com.google.zxing.EncodeHintType.MARGIN, 1);
        hints.put(com.google.zxing.EncodeHintType.CHARACTER_SET, "UTF-8");
        com.google.zxing.common.BitMatrix m = w.encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size, hints);
        int[] px = new int[size * size];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                px[y * size + x] = m.get(x, y) ? 0xFF111111 : 0xFFFFFFFF;
            }
        }
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        bmp.setPixels(px, 0, size, 0, 0, size, size);
        return bmp;
    }

    private View notifyCard() {
        LinearLayout card = card();
        final LocalStore ls = LocalStore.get(ChatInfoActivity.this);

        // 这两个开关现在存服务端（members.pinned / members.muted），换设备也带得走；
        // 本地 kv 保留一份，只为出首屏和断网时还能显示上次的状态
        final String mk = "mute:" + convId;
        final String pk = "pin:" + convId;
        String mv = ls.getKv(mk);
        String pv = ls.getKv(pk);
        final boolean muted = srvMuted || (mv != null && !mv.isEmpty());
        final boolean pinned = srvPinned || (pv != null && !pv.isEmpty());

        card.addView(switchRow("消息免打扰", muted, new SwitchCb() {
            @Override
            public void onSwitch(boolean on) {
                final boolean before = srvMuted;
                srvMuted = on;
                ls.putKv(mk, on ? "1" : "");
                pushPrefs(null, on, before, mk);
            }
        }));
        card.addView(divider());
        card.addView(switchRow("置顶聊天", pinned, new SwitchCb() {
            @Override
            public void onSwitch(boolean on) {
                final boolean before = srvPinned;
                srvPinned = on;
                ls.putKv(pk, on ? "1" : "");
                changed = true;
                pushPrefs(on, null, before, pk);
            }
        }));
        return card;
    }

    /**
     * 把一个开关推到服务端。失败就把本地状态退回去——宁可显示「没改成」，
     * 也不要出现「界面开着、其实服务器没存」这种假状态。
     */
    private void pushPrefs(final Boolean pinned, final Boolean muted, final boolean before, final String kvKey) {
        final LocalStore ls = LocalStore.get(ChatInfoActivity.this);
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    apiOf().setPrefs(convId, pinned, muted);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String fe = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (fe == null) return;
                        if (pinned != null) srvPinned = before; else srvMuted = before;
                        ls.putKv(kvKey, before ? "1" : "");
                        toast("保存失败：" + fe);
                        render();
                    }
                });
            }
        });
    }

    private View groupInfoCard() {
        LinearLayout card = card();
        card.addView(row("我在群里的昵称", myAlias.isEmpty() ? "未设置" : myAlias, false, false,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        input("我在群里的昵称", myAlias, false, new InputCb() {
                            @Override
                            public void onInput(String text) {
                                saveAlias(text);
                            }
                        });
                    }
                }));
        card.addView(divider());

        card.addView(row("进群方式", invitedName.isEmpty() ? "自行加入" : "由 " + invitedName + " 邀请",
                false, false, null));
        card.addView(divider());
        card.addView(row("进群时间", myJoined > 0 ? monthCn(myJoined) : "—", false, false, null));
        return card;
    }

    private View clearCard() {
        LinearLayout card = card();
        card.addView(row("清空聊天记录", null, false, false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirm("清空聊天记录", "只清掉这台设备上的缓存，服务端和你账号下的其它设备不受影响。", "清空",
                        new Runnable() {
                            @Override
                            public void run() {
                                LocalStore ls = LocalStore.get(ChatInfoActivity.this);
                                long upTo = ls.maxSeq(convId);
                                // 记下清到哪一条：以后只拉新消息，历史不会被重新拉回来
                                ls.putKv("cleared:" + convId, String.valueOf(upTo));
                                ls.clearConv(convId);
                                toast("已清空");
                                setResult(RESULT_OK);
                                finish();
                            }
                        });
            }
        }));
        return card;
    }

    private View dangerCard() {
        LinearLayout card = card();
        card.addView(row(iAmOwner ? "解散群聊" : "退出群聊", null, false, true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (iAmOwner) {
                            confirm("解散群聊", "所有成员的会话列表里这条都会消失，且无法恢复。", "解散",
                                    new Runnable() {
                                        @Override
                                        public void run() {
                                            disband();
                                        }
                                    });
                        } else {
                            confirm("退出群聊", "退出后就收不到这个群的消息了，历史记录会保留在本机。", "退出",
                                    new Runnable() {
                                        @Override
                                        public void run() {
                                            leave();
                                        }
                                    });
                        }
                    }
                }));
        return card;
    }

    // ---------------- 动作 ----------------

    private void saveTitle(final String text) {
        final String t = text == null ? "" : text.trim();
        if (t.isEmpty()) {
            toast("群名不能为空");
            return;
        }
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    apiOf().patchGroup(convId, t, null, null);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String fe = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (fe != null) {
                            toast("保存失败：" + fe);
                            return;
                        }
                        title = t;
                        changed = true;
                        render();
                    }
                });
            }
        });
    }

    private void inputNotice() {
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 13));

        card.addView(Ui.text(this, "群公告", 16, Ui.TEXT, Typeface.BOLD));
        final EditText e = new EditText(this);
        e.setText(notice);
        e.setHint("写点什么让群里的人看到");
        e.setTextSize(14.5f);
        e.setTextColor(Ui.TEXT);
        e.setHintTextColor(Ui.SUB);
        e.setGravity(Gravity.TOP | Gravity.START);
        e.setMinLines(4);
        e.setMaxLines(8);
        e.setBackground(Ui.round(0xFFF4F5F3, 12, this));
        e.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        e.setFilters(new InputFilter[]{new InputFilter.LengthFilter(500)});
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.topMargin = Ui.dp(this, 12);
        card.addView(e, elp);

        final TextView counter = Ui.text(this, notice.length() + " / 500", 11.5f, Ui.SUB, Typeface.NORMAL);
        counter.setGravity(Gravity.END);
        counter.setPadding(0, Ui.dp(this, 5), 0, 0);
        card.addView(counter);
        e.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
                counter.setText(s.length() + " / 500");
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });

        LinearLayout btns = Ui.row(this);
        btns.setGravity(Gravity.END);
        btns.setPadding(0, Ui.dp(this, 12), 0, 0);
        TextView cancel = Ui.text(this, "取消", 14, Ui.SUB, Typeface.NORMAL);
        cancel.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        btns.addView(cancel);
        TextView ok = Ui.text(this, "保存", 14, 0xFFFFFFFF, Typeface.BOLD);
        ok.setGravity(Gravity.CENTER);
        ok.setBackground(Ui.round(Ui.ACCENT, 12, this));
        ok.setPadding(Ui.dp(this, 18), Ui.dp(this, 8), Ui.dp(this, 18), Ui.dp(this, 8));
        ok.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String t = e.getText().toString().trim();
                d.dismiss();
                saveNotice(t);
            }
        });
        btns.addView(ok);
        card.addView(btns);

        d.setContentView(card);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics m = getResources().getDisplayMetrics();
            w.setLayout((int) (m.widthPixels * 0.92f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
    }

    private void saveNotice(final String text) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    apiOf().patchGroup(convId, null, null, text);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String fe = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (fe != null) {
                            toast("保存失败：" + fe);
                            return;
                        }
                        notice = text;
                        changed = true;
                        render();
                    }
                });
            }
        });
    }

    private void saveAlias(final String text) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    apiOf().setMyAlias(convId, text);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String fe = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (fe != null) {
                            toast("保存失败：" + fe);
                            return;
                        }
                        myAlias = text;
                        changed = true;
                        render();
                    }
                });
            }
        });
    }

    private void leave() {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    apiOf().leaveGroup(convId);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String fe = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (fe != null) {
                            toast("退群失败：" + fe);
                            return;
                        }
                        toast("已退出群聊");
                        setResult(RESULT_OK);
                        finish();
                    }
                });
            }
        });
    }

    private void disband() {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    apiOf().disbandGroup(convId);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String fe = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (fe != null) {
                            toast("解散失败：" + fe);
                            return;
                        }
                        toast("群聊已解散");
                        setResult(RESULT_OK);
                        finish();
                    }
                });
            }
        });
    }

    /** 加人：列出好友，点谁拉谁。已在群里的置灰。 */
    private void openAddMember() {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                List<Object> fs;
                try {
                    fs = apiOf().friends("");
                } catch (Exception e) {
                    fs = new ArrayList<>();
                }
                final List<Object> list = fs;
                final List<String> inGroup = new ArrayList<>();
                for (Object o : members) inGroup.add(Json.str(ImApi.asMap(o).get("id"), ""));
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        showPickFriends(list, inGroup);
                    }
                });
            }
        });
    }

    private void showPickFriends(List<Object> list, List<String> inGroup) {
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 18), Ui.dp(this, 16), Ui.dp(this, 18), Ui.dp(this, 10));

        card.addView(Ui.text(this, "邀请好友进群", 16, Ui.TEXT, Typeface.BOLD));
        TextView tip = Ui.text(this, "群里开着「拉人需群主确认」时，你的邀请会先进待审队列。",
                11.5f, Ui.SUB, Typeface.NORMAL);
        tip.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 6));
        card.addView(tip);

        ScrollView sc = new ScrollView(this);
        LinearLayout box = Ui.column(this);
        boolean empty = true;
        for (Object o : list) {
            final Map<String, Object> f = ImApi.asMap(o);
            final String uid = Json.str(f.get("id"), "");
            if (uid.isEmpty()) continue;
            empty = false;
            String nick = Json.str(f.get("nickname"), "");
            if (nick.isEmpty()) nick = Json.str(f.get("username"), "");
            final String fnick = nick;
            final boolean already = inGroup.contains(uid);
            LinearLayout r = Ui.row(this);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
            Ui.AvatarView a = new Ui.AvatarView(this, nick, Ui.dp(this, 36));
            a.setAvatar(Json.str(f.get("avatar"), ""));
            r.addView(a);
            TextView n = Ui.text(this, nick, 14.5f, already ? Ui.SUB : Ui.TEXT, Typeface.NORMAL);
            n.setPadding(Ui.dp(this, 11), 0, 0, 0);
            r.addView(n, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView act = Ui.text(this, already ? "已在群里" : "邀请", 13, already ? Ui.SUB : Ui.ACCENT, Ui.W700);
            act.setPadding(Ui.dp(this, 10), Ui.dp(this, 5), Ui.dp(this, 4), Ui.dp(this, 5));
            r.addView(act);
            if (!already) {
                r.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        d.dismiss();
                        addOne(uid, fnick);
                    }
                });
            }
            box.addView(r);
        }
        if (empty) {
            TextView e = Ui.text(this, "还没有好友，先去通讯录加人", 13, Ui.SUB, Typeface.NORMAL);
            e.setGravity(Gravity.CENTER);
            e.setPadding(0, Ui.dp(this, 26), 0, Ui.dp(this, 26));
            box.addView(e);
        }
        sc.addView(box);
        card.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 300)));

        TextView cancel = Ui.text(this, "关闭", 14, Ui.SUB, Typeface.NORMAL);
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 6));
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
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics m = getResources().getDisplayMetrics();
            w.setLayout((int) (m.widthPixels * 0.9f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
    }

    private void addOne(final String uid, final String nick) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String msg = null;
                String err = null;
                try {
                    boolean pending = apiOf().addMember(convId, uid);
                    msg = pending ? "已发出邀请，等对方同意后进群" : ("已把 " + nick + " 拉进群");
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String fm = msg;
                final String fe = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (fe != null) {
                            toast("加人失败：" + fe);
                            return;
                        }
                        toast(fm);
                        load();
                    }
                });
            }
        });
    }

    private void openAllMembers() {
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 18), Ui.dp(this, 16), Ui.dp(this, 18), Ui.dp(this, 10));
        card.addView(Ui.text(this, "群成员 " + members.size() + " 人", 16, Ui.TEXT, Typeface.BOLD));

        ScrollView sc = new ScrollView(this);
        LinearLayout box = Ui.column(this);
        for (Object o : members) {
            Map<String, Object> m = ImApi.asMap(o);
            String alias = Json.str(m.get("alias"), "");
            String nick = Json.str(m.get("nickname"), "");
            String user = Json.str(m.get("username"), "");
            String show = !alias.isEmpty() ? alias : (!nick.isEmpty() ? nick : user);
            String role = Json.str(m.get("role"), "member");
            LinearLayout r = Ui.row(this);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(0, Ui.dp(this, 7), 0, Ui.dp(this, 7));
            Ui.AvatarView a = new Ui.AvatarView(this, show, Ui.dp(this, 34));
            a.setAvatar(Json.str(m.get("avatar"), ""));
            r.addView(a);
            TextView n = Ui.text(this, show, 14, Ui.TEXT, Typeface.NORMAL);
            n.setPadding(Ui.dp(this, 11), 0, 0, 0);
            r.addView(n, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if ("owner".equals(role)) {
                TextView tag = Ui.text(this, "群主", 10.5f, Ui.ACCENT, Typeface.BOLD);
                tag.setBackground(Ui.round(Ui.ACCENT_SOFT, 7, this));
                tag.setPadding(Ui.dp(this, 6), Ui.dp(this, 1), Ui.dp(this, 6), Ui.dp(this, 1));
                r.addView(tag);
            }
            box.addView(r);
        }
        sc.addView(box);
        card.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 340)));

        TextView cancel = Ui.text(this, "关闭", 14, Ui.SUB, Typeface.NORMAL);
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 6));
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
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics m = getResources().getDisplayMetrics();
            w.setLayout((int) (m.widthPixels * 0.9f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
    }

    // ---------------- 通用小件 ----------------

    private LinearLayout card() {
        LinearLayout c = Ui.column(this);
        c.setBackground(Ui.round(0xFFFFFFFF, 14, this));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, 10);
        lp.rightMargin = Ui.dp(this, 10);
        lp.topMargin = Ui.dp(this, 10);
        c.setLayoutParams(lp);
        c.setClipChildren(false);
        return c;
    }

    private View pad(int h) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, h));
        return v;
    }

    private View divider() {
        LinearLayout wrap = Ui.column(this);
        wrap.setPadding(Ui.dp(this, 15), 0, 0, 0);
        View line = new View(this);
        line.setBackgroundColor(0x0F000000);
        wrap.addView(line, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1));
        return wrap;
    }

    private View chevron() {
        FrameLayout f = new FrameLayout(this);
        Ui.Icon i = Ui.icon(this, Ui.IC_BACK, 15, 0xFFC6C9C5);
        i.setRotation(180f);
        f.addView(i, new FrameLayout.LayoutParams(Ui.dp(this, 15), Ui.dp(this, 15), Gravity.CENTER));
        return f;
    }

    private View row(String label, String value, boolean arrow, boolean danger,
                     View.OnClickListener click) {
        LinearLayout r = Ui.row(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setMinimumHeight(Ui.dp(this, 54));
        r.setPadding(Ui.dp(this, 15), Ui.dp(this, 14), Ui.dp(this, 13), Ui.dp(this, 14));
        if (click != null) r.setBackground(Ui.pressable(0x00000000, 0x0D000000, 0, this));
        TextView l = Ui.text(this, label, 15.5f, danger ? 0xFFD93A3A : Ui.TEXT, Typeface.NORMAL);
        r.addView(l, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (value != null) {
            TextView v = Ui.text(this, value, 14, Ui.SUB, Typeface.NORMAL);
            v.setSingleLine(true);
            v.setEllipsize(TextUtils.TruncateAt.END);
            v.setMaxWidth(Ui.dp(this, 190));
            v.setGravity(Gravity.END);
            r.addView(v);
        }
        if (arrow) {
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 19), Ui.dp(this, 15));
            r.addView(chevron(), clp);
        }
        if (click != null) r.setOnClickListener(click);
        return r;
    }

    private View switchRow(String label, boolean on, final SwitchCb cb) {
        LinearLayout r = Ui.row(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setMinimumHeight(Ui.dp(this, 54));
        r.setPadding(Ui.dp(this, 15), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        TextView l = Ui.text(this, label, 15.5f, Ui.TEXT, Typeface.NORMAL);
        r.addView(l, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        PillSwitch sw = new PillSwitch(this);
        sw.setOn(on, false);
        sw.cb = new PillSwitch.Cb() {
            @Override
            public void onChanged(boolean v) {
                cb.onSwitch(v);
            }
        };
        r.addView(sw);
        return r;
    }

    private void input(String heading, String init, boolean multi, final InputCb cb) {
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 13));
        card.addView(Ui.text(this, heading, 16, Ui.TEXT, Typeface.BOLD));

        final EditText e = new EditText(this);
        e.setText(init == null ? "" : init);
        e.setSelection(e.getText().length());
        e.setTextSize(14.5f);
        e.setTextColor(Ui.TEXT);
        e.setBackground(Ui.round(0xFFF4F5F3, 12, this));
        e.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        e.setFilters(new InputFilter[]{new InputFilter.LengthFilter(group ? 20 : 40)});
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.topMargin = Ui.dp(this, 12);
        card.addView(e, elp);

        LinearLayout btns = Ui.row(this);
        btns.setGravity(Gravity.END);
        btns.setPadding(0, Ui.dp(this, 12), 0, 0);
        TextView cancel = Ui.text(this, "取消", 14, Ui.SUB, Typeface.NORMAL);
        cancel.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        btns.addView(cancel);
        TextView ok = Ui.text(this, "保存", 14, 0xFFFFFFFF, Typeface.BOLD);
        ok.setGravity(Gravity.CENTER);
        ok.setBackground(Ui.round(Ui.ACCENT, 12, this));
        ok.setPadding(Ui.dp(this, 18), Ui.dp(this, 8), Ui.dp(this, 18), Ui.dp(this, 8));
        ok.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String t = e.getText().toString().trim();
                d.dismiss();
                cb.onInput(t);
            }
        });
        btns.addView(ok);
        card.addView(btns);

        d.setContentView(card);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics m = getResources().getDisplayMetrics();
            w.setLayout((int) (m.widthPixels * 0.9f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
    }

    private void confirm(String heading, String text, String okText, final Runnable yes) {
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 14));
        card.addView(Ui.text(this, heading, 16, Ui.TEXT, Typeface.BOLD));
        TextView b = Ui.text(this, text, 13.5f, Ui.SUB, Typeface.NORMAL);
        b.setLineSpacing(Ui.dp(this, 3), 1.1f);
        b.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 16));
        card.addView(b);

        LinearLayout btns = Ui.row(this);
        btns.setGravity(Gravity.END);
        TextView cancel = Ui.text(this, "取消", 14, Ui.SUB, Typeface.NORMAL);
        cancel.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        btns.addView(cancel);
        TextView ok = Ui.text(this, okText, 14, 0xFFFFFFFF, Typeface.BOLD);
        ok.setGravity(Gravity.CENTER);
        ok.setBackground(Ui.round(0xFFD93A3A, 12, this));
        ok.setPadding(Ui.dp(this, 18), Ui.dp(this, 8), Ui.dp(this, 18), Ui.dp(this, 8));
        ok.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
                yes.run();
            }
        });
        btns.addView(ok);
        card.addView(btns);

        d.setContentView(card);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics m = getResources().getDisplayMetrics();
            w.setLayout((int) (m.widthPixels * 0.86f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
    }

    private static String monthCn(long ms) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ms);
        return c.get(java.util.Calendar.YEAR) + " 年 " + (c.get(java.util.Calendar.MONTH) + 1) + " 月";
    }

    private static String oneLine(String s) {
        String t = s.replace('\n', ' ').trim();
        return t.length() > 18 ? t.substring(0, 18) + "…" : t;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @Override
    public void finish() {
        // 顶栏标题可能改过、置顶可能动过，让聊天页和会话列表各自刷新一次
        if (changed) {
            Intent out = new Intent();
            out.putExtra("title", title);
            setResult(RESULT_OK, out);
        }
        super.finish();
    }

    private interface InputCb {
        void onInput(String text);
    }

    private interface SwitchCb {
        void onSwitch(boolean on);
    }

    // ---------------- 开关 ----------------

    /**
     * 自绘开关：系统 Switch 在各家 ROM 上外观差异太大，和网页 toggle 对不上。
     * 46×27dp 胶囊 + 白色圆点，开是品牌绿，关是浅灰。
     */
    static class PillSwitch extends View {

        interface Cb {
            void onChanged(boolean v);
        }

        private boolean on;
        private float p;                 // 0 = 关，1 = 开
        private Cb cb;
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint knob = new Paint(Paint.ANTI_ALIAS_FLAG);
        private android.animation.ValueAnimator anim;

        PillSwitch(Context c) {
            super(c);
            knob.setColor(0xFFFFFFFF);
            setClickable(true);
            setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    on = !on;
                    glide(on ? 1f : 0f);
                    if (cb != null) cb.onChanged(on);
                }
            });
        }

        void setOn(boolean v, boolean animated) {
            on = v;
            if (animated) glide(v ? 1f : 0f);
            else {
                p = v ? 1f : 0f;
                invalidate();
            }
        }

        private void glide(float to) {
            if (anim != null) anim.cancel();
            anim = android.animation.ValueAnimator.ofFloat(p, to);
            anim.setDuration(150);
            anim.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(android.animation.ValueAnimator a) {
                    p = (float) a.getAnimatedValue();
                    invalidate();
                }
            });
            anim.start();
        }

        @Override
        protected void onMeasure(int w, int h) {
            setMeasuredDimension(Ui.dp(getContext(), 46), Ui.dp(getContext(), 27));
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            float r = h / 2f;
            bg.setColor(blend(0xFFE2E5E1, Ui.ACCENT, p));
            c.drawRoundRect(0, 0, w, h, r, r, bg);
            float inset = Ui.dp(getContext(), 3);
            float kr = r - inset;
            float kx = inset + kr + p * (w - 2 * inset - 2 * kr);
            c.drawCircle(kx, r, kr, knob);
        }

        private static int blend(int a, int b, float t) {
            int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
            int br = (b >> 16) & 0xFF, bgc = (b >> 8) & 0xFF, bb = b & 0xFF;
            int rr = (int) (ar + (br - ar) * t);
            int rg = (int) (ag + (bgc - ag) * t);
            int rb = (int) (ab + (bb - ab) * t);
            return 0xFF000000 | (rr << 16) | (rg << 8) | rb;
        }
    }
}
