package org.yaonet.shell;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * YAONET Chat 的登录 / 会话列表入口。
 * M2：ONE 授权（系统浏览器 + PKCE）→ access_token → 用 Bearer 直接读 IM。
 * 暂时用系统控件搭骨架，后续换成 Telegram 的 Cells / RecyclerListView。
 */
public class ShellActivity extends Activity {

    private static final int REQ_AUTH = 1001;
    private static final String GREEN = "#2F6B4F";

    private LinearLayout root;
    private TextView status;
    private String verifier;
    private String pendingState;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#F5F7F4"));

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(48), dp(24), dp(32));
        scroll.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("YAONET Chat");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.parseColor("#1D2B23"));
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Telegram 外壳 · 自有后端");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        sub.setTextColor(Color.parseColor("#6B7C72"));
        sub.setPadding(0, dp(6), 0, dp(28));
        root.addView(sub);

        status = new TextView(this);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        status.setTextColor(Color.parseColor("#41544A"));
        status.setText("未登录");
        root.addView(status);

        Button login = new Button(this);
        login.setText("用 YAONET ONE 登录");
        login.setAllCaps(false);
        login.setTextColor(Color.WHITE);
        login.setBackgroundColor(Color.parseColor(GREEN));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(50));
        lp.topMargin = dp(18);
        root.addView(login, lp);
        login.setOnClickListener(v -> startAuth());

        // 深链回跳时如果 Activity 已存在不会再走 onCreate
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    private void startAuth() {
        verifier = OneAuth.newVerifier();
        pendingState = OneAuth.newState();
        String url = OneAuth.authorizeUrl(pendingState, verifier);
        status.setText("正在跳转浏览器授权…");
        try {
            startActivityForResult(new Intent(Intent.ACTION_VIEW, Uri.parse(url)), REQ_AUTH);
        } catch (Exception e) {
            status.setText("打不开浏览器：" + e.getMessage());
        }
    }

    private void handleIntent(Intent intent) {
        if (intent == null || intent.getData() == null) {
            return;
        }
        Uri data = intent.getData();
        if (!"yaonet-shell".equals(data.getScheme())) {
            return;
        }
        String code = data.getQueryParameter("code");
        String state = data.getQueryParameter("state");
        String error = data.getQueryParameter("error");
        if (error != null) {
            status.setText("授权被拒绝：" + error);
            return;
        }
        if (TextUtils.isEmpty(code)) {
            return;
        }
        if (pendingState == null || !pendingState.equals(state)) {
            status.setText("state 不匹配，已中止（可能是重放）");
            return;
        }
        finishAuth(code);
    }

    private void finishAuth(String code) {
        final String v = verifier;
        status.setText("正在换取令牌…");
        new Thread(() -> {
            try {
                String token = OneAuth.exchangeCode(code, v);
                ImApi api = new ImApi(token);
                JSONObject me = api.me();
                ui(() -> {
                    status.setText("已登录：" + me.optString("username", "?"));
                    renderConversations(api);
                });
            } catch (Exception e) {
                ui(() -> status.setText("登录失败：" + e.getMessage()));
            }
        }).start();
    }

    private void renderConversations(ImApi api) {
        ProgressBar bar = new ProgressBar(this);
        root.addView(bar);
        new Thread(() -> {
            try {
                JSONArray list = api.conversations();
                ui(() -> {
                    root.removeView(bar);
                    TextView head = new TextView(this);
                    head.setText("会话（" + (list == null ? 0 : list.length()) + "）");
                    head.setTypeface(Typeface.DEFAULT_BOLD);
                    head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                    head.setPadding(0, dp(28), 0, dp(10));
                    root.addView(head);
                    if (list == null || list.length() == 0) {
                        TextView empty = new TextView(this);
                        empty.setText("还没有会话");
                        empty.setTextColor(Color.parseColor("#6B7C72"));
                        root.addView(empty);
                        return;
                    }
                    for (int i = 0; i < list.length(); i++) {
                        JSONObject c = list.optJSONObject(i);
                        if (c == null) {
                            continue;
                        }
                        TextView row = new TextView(this);
                        String title = c.optString("title", "");
                        if (TextUtils.isEmpty(title)) {
                            title = c.optString("kind", "会话");
                        }
                        row.setText(title + "  ·  " + c.optString("id", ""));
                        row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                        row.setPadding(dp(14), dp(14), dp(14), dp(14));
                        row.setBackgroundColor(Color.WHITE);
                        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        rlp.bottomMargin = dp(8);
                        root.addView(row, rlp);
                    }
                });
            } catch (Exception e) {
                ui(() -> {
                    root.removeView(bar);
                    status.setText("拉会话失败：" + e.getMessage());
                });
            }
        }).start();
    }

    private void ui(Runnable r) {
        new Handler(Looper.getMainLooper()).post(r);
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }
}
