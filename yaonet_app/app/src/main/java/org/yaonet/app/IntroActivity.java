package org.yaonet.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 登录之前的一页：把系统那几道闸门一次交代清楚，能当场给的当场给。
 * 该给的都给了就自己退场，直接进登录；不想给的也能点右下角跳过，之后在「我 → 通知与后台」里再开。
 */
public class IntroActivity extends Activity {

    private boolean redo;      // 从设置页重开：不自动跳登录，看完自己关
    private boolean leaving;
    private LinearLayout list;
    private TextView goBtn;
    private TextView skipBtn;
    private boolean built;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        redo = getIntent() != null && getIntent().getBooleanExtra("redo", false);
        Ui.statusBar(this, Ui.BG, true);
        // 已经走过这一页、或者系统里本来就都开好了 —— 不出界面，也不闪一下
        if (!redo && (Perms.introDone(this) || Perms.coreOk(this))) {
            Perms.setIntroDone(this);
            goLogin();
            return;
        }
        build();
        built = true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!built || leaving) return;
        refresh();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == Perms.REQ_NOTIFY) refresh();
    }

    private void goLogin() {
        if (leaving) return;
        leaving = true;
        if (redo) {
            finish();
            return;
        }
        startActivity(new Intent(this, LoginActivity.class));
        finish();
        try {
            overridePendingTransition(0, 0);
        } catch (Exception ignored) {
        }
    }

    private int dimen(String name) {
        int id = getResources().getIdentifier(name, "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : 0;
    }

    private void build() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);
        setContentView(root);

        LinearLayout page = Ui.column(this);
        page.setPadding(0, dimen("status_bar_height"), 0, 0);
        root.addView(page, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        ScrollView sc = new ScrollView(this);
        sc.setVerticalScrollBarEnabled(false);
        sc.setFillViewport(true);
        page.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout body = Ui.column(this);
        body.setPadding(Ui.dp(this, 22), Ui.dp(this, 26), Ui.dp(this, 22), Ui.dp(this, 18));
        sc.addView(body, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        body.addView(Ui.brand(this, 21));

        TextView title = Ui.text(this, "让它一直在", 26, Ui.TEXT, Ui.W800);
        title.setLetterSpacing(-0.02f);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl.topMargin = Ui.dp(this, 18);
        body.addView(title, tl);

        TextView note = Ui.text(this, "消息能不能及时到，取决于系统愿不愿意让它留在后台。\n"
                + "下面两项是必须的，第三项看厂商。全部开好会自动进入登录，不想开也可以跳过。",
                12.8f, Ui.SUB, Typeface.NORMAL);
        note.setLineSpacing(Ui.dp(this, 4), 1.12f);
        LinearLayout.LayoutParams nl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nl.topMargin = Ui.dp(this, 9);
        body.addView(note, nl);

        list = Ui.column(this);
        LinearLayout.LayoutParams ll = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ll.topMargin = Ui.dp(this, 20);
        body.addView(list, ll);

        // ---- 底部固定条 ----
        LinearLayout bar = Ui.column(this);
        bar.setPadding(Ui.dp(this, 22), Ui.dp(this, 6), Ui.dp(this, 22), Ui.dp(this, 12));
        page.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView fine = Ui.text(this, "跳过也能用，只是退到后台就可能收不到新消息；之后在「我 → 通知与后台」里还能再开。",
                11.2f, Ui.SUB, Typeface.NORMAL);
        fine.setGravity(Gravity.CENTER);
        fine.setLineSpacing(Ui.dp(this, 3), 1.1f);
        bar.addView(fine, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout btns = Ui.row(this);
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.topMargin = Ui.dp(this, 12);
        bar.addView(btns, bl);

        goBtn = Ui.text(this, redo ? "好了" : "一键开启", 15, 0xFFFFFFFF, Ui.W700);
        goBtn.setGravity(Gravity.CENTER);
        goBtn.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 15, this));
        goBtn.setPadding(0, Ui.dp(this, 13), 0, Ui.dp(this, 13));
        goBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (redo) {
                    finish();
                    return;
                }
                if (Perms.coreOk(IntroActivity.this)) {
                    Perms.setIntroDone(IntroActivity.this);
                    goLogin();
                    return;
                }
                goNext();
            }
        });
        btns.addView(goBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        skipBtn = Ui.text(this, "跳过", 15, Ui.SUB, Ui.W600);
        skipBtn.setGravity(Gravity.CENTER);
        skipBtn.setBackground(Ui.pressable(Ui.FIELD, 0xFFE7E4DE, 15, this));
        skipBtn.setPadding(Ui.dp(this, 20), Ui.dp(this, 13), Ui.dp(this, 20), Ui.dp(this, 13));
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sl.leftMargin = Ui.dp(this, 10);
        btns.addView(skipBtn, sl);
        skipBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Perms.setIntroDone(IntroActivity.this);
                goLogin();
            }
        });
        if (redo) skipBtn.setVisibility(View.GONE);

        root.setPadding(0, 0, 0, dimen("navigation_bar_height"));
    }

    /** 一键开启：按顺序推第一个还没开的那道闸门，推完回到本页看状态。 */
    private void goNext() {
        if (!Perms.notifyOk(this)) {
            askNotify();
            return;
        }
        if (!Perms.batteryOk(this)) {
            Perms.askIgnoreBattery(this);
        }
    }

    private void askNotify() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, Perms.REQ_NOTIFY);
        } else {
            Perms.openNotifySettings(this);
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void refresh() {
        if (list == null) return;
        list.removeAllViews();

        boolean nOk = Perms.notifyOk(this);
        boolean bOk = Perms.batteryOk(this);

        list.addView(item(Ui.IC_PHONE, "允许通知",
                "新消息、来电以外的提醒全靠它。不给通知权限，应用在后台也只能干连着，你什么都看不到。",
                nOk, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        askNotify();
                    }
                }));

        list.addView(item(Ui.IC_SAVE, "忽略电池优化",
                "省电模式和 Doze 会掐断长连接，掐断了就收不到。放行之后系统不再拿省电当理由清掉它。",
                bOk, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        Perms.askIgnoreBattery(IntroActivity.this);
                    }
                }));

        String rom = Perms.romName();
        list.addView(item(Ui.IC_REFRESH, "自启动白名单",
                (rom.isEmpty() ? "有些系统" : rom + " 等系统")
                        + "会在重启后拦下自启动的应用。这一步没法自动检测，进系统设置里把它打开。",
                false, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (!Perms.openAutoStart(IntroActivity.this)) {
                            toast("这个系统没有单独的自启动页，去应用详情里找");
                            Perms.openAppDetail(IntroActivity.this);
                        }
                    }
                }));
        // 自启动查不到状态，不参与「已全开」判断，按钮也就别装作已开
        View third = list.getChildAt(list.getChildCount() - 1);
        if (third != null) markThird(third);

        boolean all = Perms.coreOk(this);
        if (goBtn != null) {
            goBtn.setText(redo ? "好了" : (all ? "进入登录" : "一键开启"));
        }
        if (all && !redo && !leaving) {
            Perms.setIntroDone(this);
            Ui.ui.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (Perms.coreOk(IntroActivity.this)) goLogin();
                }
            }, 700);
        }
    }

    /** 第三行（自启动）没有可读状态，右侧统一写成「去设置」，不要装成已开启。 */
    private void markThird(View row) {
        if (!(row instanceof LinearLayout)) return;
        LinearLayout r = (LinearLayout) row;
        View last = r.getChildAt(r.getChildCount() - 1);
        if (last instanceof TextView) ((TextView) last).setText("去设置");
    }

    /**
     * 一行：图标 + 标题/说明 + 右侧状态。整行都能点，点哪都是去开它。
     * 已开的行右侧是绿色「已开启」，未开是品牌绿「去开启」。
     */
    private View item(int icon, String title, String sub, boolean ok, View.OnClickListener click) {
        LinearLayout row = Ui.row(this);
        row.setBackground(Ui.pressable(0xFFFFFFFF, 0xFFF4F2ED, 16, this));
        row.setPadding(Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14));
        row.setOnClickListener(click);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rl.bottomMargin = Ui.dp(this, 10);
        row.setLayoutParams(rl);

        android.widget.FrameLayout ic = new android.widget.FrameLayout(this);
        ic.setBackground(Ui.round(Ui.ACCENT_SOFT, 12, this));
        ic.addView(Ui.icon(this, icon, 18, Ui.ACCENT),
                new android.widget.FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        LinearLayout.LayoutParams il = new LinearLayout.LayoutParams(Ui.dp(this, 38), Ui.dp(this, 38));
        il.rightMargin = Ui.dp(this, 12);
        row.addView(ic, il);

        LinearLayout col = Ui.column(this);
        TextView t = Ui.text(this, title, 14.5f, Ui.TEXT, Ui.W700);
        col.addView(t, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView s = Ui.text(this, sub, 11.6f, Ui.SUB, Typeface.NORMAL);
        s.setLineSpacing(Ui.dp(this, 2), 1.1f);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sl.topMargin = Ui.dp(this, 3);
        col.addView(s, sl);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView st = Ui.text(this, ok ? "已开启" : "去开启", 12.2f,
                ok ? Ui.ONLINE : Ui.ACCENT, Ui.W700);
        st.setSingleLine(true);
        LinearLayout.LayoutParams stl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stl.leftMargin = Ui.dp(this, 10);
        row.addView(st, stl);
        return row;
    }
}
