package org.yaonet.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.yaonet.core.ImApi;
import org.yaonet.core.Json;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 安全码（E2EE 指纹）弹层。
 *
 * 以前这套代码长在聊天页里，只挂顶栏那个「锁 + E2EE」小按钮。现在锁挪进了「聊天信息」页
 * 的那一行设置，聊天页自己不再有入口，所以整段抽出来给两边共用——不然同一个弹层会出现两份，
 * 改一处忘另一处。
 *
 * 逻辑没动：拿会话里所有设备的公钥，排序后 SHA-256，取十进制后 60 位当安全码；
 * 两边当面比对一致，就说明中间没人替换过公钥。
 */
class SecuritySheet {

    static void open(final Activity a, final ImApi api, final String convId) {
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
                            Ui.sheet(a, "安全码", "取不到设备列表：" + e2, null, "关闭", null);
                            return;
                        }
                        show(a, convId, got);
                    }
                });
            }
        });
    }

    private static void show(final Activity a, final String convId, List<Object> devices) {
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

        LinearLayout card = Ui.column(a);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, a));
        card.setPadding(Ui.dp(a, 18), Ui.dp(a, 18), Ui.dp(a, 18), Ui.dp(a, 16));
        TextView t = Ui.text(a, "安全码", 17.5f, Ui.TEXT, Typeface.BOLD);
        t.setLetterSpacing(-0.01f);
        card.addView(t);
        TextView note = Ui.text(a, "和对方当面核对这串数字。两边完全一致，说明中间没有人替换过公钥。",
                12.5f, Ui.SUB, Typeface.NORMAL);
        note.setLineSpacing(Ui.dp(a, 3), 1.12f);
        note.setPadding(0, Ui.dp(a, 6), 0, Ui.dp(a, 12));
        card.addView(note);

        // 60 位 → 12 组 × 5 位，排成 4 列（网页 .sec-code 是 4 列 grid）
        final String finalCode = code == null ? "" : code;
        LinearLayout grid = Ui.column(a);
        grid.setBackground(Ui.round(Ui.ACCENT_SOFT, 14, a));
        grid.setPadding(Ui.dp(a, 12), Ui.dp(a, 16), Ui.dp(a, 12), Ui.dp(a, 16));
        if (finalCode.isEmpty()) {
            grid.addView(Ui.text(a, "算不出安全码", 14, Ui.TEXT, Typeface.NORMAL));
        } else {
            for (int r0 = 0; r0 < 3; r0++) {
                LinearLayout line = Ui.row(a);
                line.setGravity(Gravity.CENTER_VERTICAL);
                if (r0 > 0) {
                    LinearLayout.LayoutParams lp0 = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp0.topMargin = Ui.dp(a, 10);
                    line.setLayoutParams(lp0);
                }
                for (int c0 = 0; c0 < 4; c0++) {
                    int idx = (r0 * 4 + c0) * 5;
                    String g = finalCode.substring(idx, idx + 5);
                    TextView cell = Ui.text(a, g, 14, Ui.TEXT, Typeface.NORMAL);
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

        final SharedPreferences sp = a.getSharedPreferences("sec", Context.MODE_PRIVATE);
        final String saved = sp.getString(convId, "");
        final boolean marked = !finalCode.isEmpty() && saved.equals(finalCode);
        TextView state = Ui.text(a, "覆盖双方共 " + devices.size() + " 台设备，"
                        + (marked ? "已核对过" : "尚未核对"),
                12, marked ? Ui.ACCENT : Ui.SUB, Typeface.NORMAL);
        state.setPadding(0, Ui.dp(a, 12), 0, 0);
        card.addView(state);

        final Dialog d = new Dialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);

        TextView primary = Ui.text(a, marked ? "取消核对标记" : "我核对过了", 15,
                0xFFFFFFFF, Typeface.BOLD);
        primary.setGravity(Gravity.CENTER);
        primary.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 16, a));
        primary.setPadding(0, Ui.dp(a, 13), 0, Ui.dp(a, 13));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = Ui.dp(a, 14);
        primary.setLayoutParams(plp);
        primary.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sp.edit().putString(convId, marked ? "" : finalCode).apply();
                d.dismiss();
                Toast.makeText(a, marked ? "已取消核对标记" : "已记下：核对通过",
                        Toast.LENGTH_SHORT).show();
            }
        });
        card.addView(primary);

        d.setContentView(card);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics m = a.getResources().getDisplayMetrics();
            w.setLayout((int) (m.widthPixels * 0.92f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.setCanceledOnTouchOutside(true);
        d.show();
    }

    /** 会话的安全码是否已被本机标记为「当面核对过」。聊天信息页那行副标题要用。 */
    static boolean marked(Activity a, String convId) {
        if (a == null || convId == null) return false;
        return !a.getSharedPreferences("sec", Context.MODE_PRIVATE)
                .getString(convId, "").isEmpty();
    }
}
