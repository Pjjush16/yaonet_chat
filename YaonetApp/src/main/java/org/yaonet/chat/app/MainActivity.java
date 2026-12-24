package org.yaonet.chat.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * YAONET Chat 的最小可行入口：
 * 1) 用内置 WebView 走 YAONET ONE 的 OAuth（PKCE 由服务端负责），拿到 host-only 的 sid Cookie；
 * 2) 用该 Cookie 调 /api/me 与 /api/conversations，把「自己是谁、有哪些会话」先渲染出来。
 * 消息正文是端到端加密的，解密层后续单独接（里程碑 M3）。
 */
public class MainActivity extends Activity {

    private static final String BASE = "https://chat.yaonet.de5.net";
    private static final String COOKIE_HOST = "chat.yaonet.de5.net";

    private LinearLayout root;
    private TextView statusView;
    private TextView listView;
    private WebView web;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CookieManager.getInstance().setAcceptCookie(true);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFF7F6F2);

        statusView = new TextView(this);
        statusView.setTextSize(15f);
        statusView.setPadding(dp(16), dp(18), dp(16), dp(8));
        statusView.setTextColor(0xFF2F6B56);
        root.addView(statusView, lp());

        ScrollView scroll = new ScrollView(this);
        listView = new TextView(this);
        listView.setTextSize(15f);
        listView.setPadding(dp(16), dp(8), dp(16), dp(24));
        listView.setTextColor(0xFF23262B);
        scroll.addView(listView, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        Button again = new Button(this);
        again.setText("重新登录");
        again.setOnClickListener(v -> startLogin());
        root.addView(again, lp());

        setContentView(root);

        if (hasSession()) {
            showHome();
        } else {
            startLogin();
        }
    }

    private LinearLayout.LayoutParams lp() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private String cookie() {
        String c = CookieManager.getInstance().getCookie(BASE);
        return c == null ? "" : c;
    }

    private boolean hasSession() {
        String c = cookie();
        for (String part : c.split(";")) {
            String p = part.trim();
            if (p.startsWith("sid=") && p.length() > 8) return true;
        }
        return false;
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void startLogin() {
        statusView.setText("正在打开 YAONET 统一登录…");
        listView.setText("");

        if (web != null) {
            root.removeView(web);
            web.destroy();
            web = null;
        }

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setSupportMultipleWindows(false);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                if (url != null && url.startsWith(BASE) && hasSession()) {
                    ui.post(() -> showHome());
                } else if (url != null && url.startsWith(BASE)) {
                    statusView.setText("等待授权…");
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return false;
            }
        });
        web.loadUrl(BASE + "/api/auth/login");

        root.addView(web, 2, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        statusView.setGravity(Gravity.START);
    }

    private void showHome() {
        if (web != null) {
            root.removeView(web);
            web.destroy();
            web = null;
        }
        statusView.setText("已登录，正在读取会话…");
        listView.setText("");

        new Thread(() -> {
            String meText;
            StringBuilder list = new StringBuilder();
            try {
                JSONObject me = new JSONObject(get("/api/me"));
                JSONObject user = me.optJSONObject("user");
                String name = user != null ? user.optString("username", "?") : "?";
                String id = user != null ? user.optString("id", "?") : "?";
                meText = "已登录 " + name + "\n账号 " + id;

                // 后端返回 {"conversations":[{id,kind,title,members:[{id,username,nickname,avatar}],peer_read,...}]}
                JSONObject convs = new JSONObject(get("/api/conversations"));
                JSONArray arr = convs.optJSONArray("conversations");
                if (arr == null) arr = new JSONArray();
                list.append("会话 ").append(arr.length()).append(" 个\n\n");
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject c = arr.optJSONObject(i);
                    if (c == null) continue;
                    String kind = c.optString("kind", "");
                    String cid = c.optString("id", "");
                    String title = c.optString("title", "");
                    if (TextUtils.isEmpty(title)) title = peerName(c, id, kind);
                    list.append("· ").append(title);
                    if (!TextUtils.isEmpty(kind)) list.append("  [").append(kind).append("]");
                    String last = c.optString("last_at", "");
                    if (!TextUtils.isEmpty(last)) list.append("  ").append(fmtTime(c.optLong("last_at", 0)));
                    list.append("\n   ").append(cid).append("\n\n");
                }
            } catch (Exception e) {
                meText = "读取失败：" + e.getClass().getSimpleName() + " " + e.getMessage();
            }
            final String head = meText;
            final String body = list.length() == 0 ? "（暂无会话，或接口结构待对齐）" : list.toString();
            ui.post(() -> {
                statusView.setText(head);
                listView.setText(body);
            });
        }).start();
    }

    /** 单聊没有 title，取对方昵称（没有昵称就用用户名）。 */
    private String peerName(JSONObject conv, String selfId, String kind) {
        if ("group".equals(kind)) return "群聊";
        JSONArray members = conv.optJSONArray("members");
        if (members == null) return "未命名会话";
        for (int i = 0; i < members.length(); i++) {
            JSONObject m = members.optJSONObject(i);
            if (m == null) continue;
            if (!TextUtils.equals(m.optString("id", ""), selfId)) {
                String nick = m.optString("nickname", "");
                return TextUtils.isEmpty(nick) ? m.optString("username", "未命名会话") : nick;
            }
        }
        return "未命名会话";
    }

    /** 时间戳 → 今天显示 HH:mm，其他显示 M月d日。 */
    private String fmtTime(long ts) {
        if (ts <= 0) return "";
        java.util.Calendar c = java.util.Calendar.getInstance();
        java.util.Calendar now = java.util.Calendar.getInstance();
        c.setTimeInMillis(ts);
        if (c.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR)
                && c.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR)) {
            return String.format(java.util.Locale.CHINA, "%02d:%02d",
                    c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE));
        }
        return (c.get(java.util.Calendar.MONTH) + 1) + "月" + c.get(java.util.Calendar.DAY_OF_MONTH) + "日";
    }

    private String get(String path) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(BASE + path).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("Cookie", cookie());
        conn.setRequestProperty("Accept", "application/json");
        int code = conn.getResponseCode();
        BufferedReader br = new BufferedReader(new InputStreamReader(
                code >= 400 ? conn.getErrorStream() : conn.getInputStream(), "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        br.close();
        conn.disconnect();
        if (code >= 400) throw new IllegalStateException("HTTP " + code + " " + sb);
        return sb.toString();
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
            return;
        }
        super.onBackPressed();
    }
}
