package org.yaonet.chat.app;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Base64;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * YAONET Chat 安卓客户端（里程碑 M2：正规原生登录）。
 *
 * 登录方式按 RFC 8252 走系统浏览器 + PKCE，不再用内嵌 WebView：
 *   1) 点「用浏览器登录」，用 ACTION_VIEW 打开 ONE 的 /oauth/authorize；
 *      redirect_uri 是 ONE 托管给本 App 的 https App Link（/oauth/native/<client_id>）；
 *   2) 登录完成后系统把 https 链接交给本 App（assetlinks.json 校验通过），
 *      或被 ONE 落地页自动用自定义 scheme 唤起；
 *   3) 用 code + code_verifier 在后台线程换 access_token（公开客户端，不带 secret）；
 *   4) 之后所有 IM 请求都带 Authorization: Bearer，Cookie 彻底不参与。
 *
 * 消息正文是端到端加密的，解密层在 M3 接；本页只负责身份与列表。
 */
public class MainActivity extends Activity {

    private static final String PREFS = "yaonet";
    private static final String K_TOKEN = "access_token";
    private static final String K_REFRESH = "refresh_token";
    private static final String K_EXP = "expires_at";
    private static final String K_VERIFIER = "pkce_verifier";
    private static final String K_STATE = "oauth_state";

    private static final String ONE = BuildConfig.ONE_BASE;
    private static final String IM = BuildConfig.IM_BASE;
    private static final String CLIENT_ID = BuildConfig.ONE_CLIENT_ID;
    private static final String REDIRECT = ONE + "/oauth/native/" + CLIENT_ID;
    private static final String SCOPE = "openid profile";

    private LinearLayout root;
    private TextView status;
    private TextView list;
    private Button loginBtn;
    private Button logoutBtn;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        // 冷启动就是从浏览器跳回来的情况
        handleIntent(getIntent());
        if (token() == null) {
            setStatus("还没登录。点下面的按钮，用系统浏览器登录 YAONET ONE。");
        } else {
            refreshAll();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    // ---------------- 界面 ----------------

    private void buildUi() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(28), dp(20), dp(20));
        root.setBackgroundColor(0xFFF4F5F2);

        TextView title = new TextView(this);
        title.setText("YAONET Chat");
        title.setTextSize(22);
        title.setTextColor(0xFF1D201F);
        title.setPadding(0, 0, 0, dp(6));
        root.addView(title);

        status = new TextView(this);
        status.setTextSize(13);
        status.setTextColor(0xFF5C6360);
        status.setLineSpacing(dp(4), 1f);
        root.addView(status, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(18), 0, dp(14));

        loginBtn = new Button(this);
        loginBtn.setText("用浏览器登录");
        loginBtn.setAllCaps(false);
        loginBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { startLogin(); }
        });
        row.addView(loginBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        logoutBtn = new Button(this);
        logoutBtn.setText("退出登录");
        logoutBtn.setAllCaps(false);
        logoutBtn.setVisibility(View.GONE);
        logoutBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { clearSession(); setStatus("已退出，本地令牌已清空。"); loginBtn.setEnabled(true); logoutBtn.setVisibility(View.GONE); list.setText(""); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(10), 0, 0, 0);
        row.addView(logoutBtn, lp);
        root.addView(row);

        ScrollView sv = new ScrollView(this);
        list = new TextView(this);
        list.setTextSize(13);
        list.setTextColor(0xFF1D201F);
        list.setLineSpacing(dp(6), 1f);
        sv.addView(list);
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
    }

    private void setStatus(String text) {
        ui.post(() -> status.setText(text));
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    // ---------------- PKCE 与登录 ----------------

    private void startLogin() {
        try {
            String verifier = randomUrlSafe(48);
            String challenge = b64url(sha256(verifier.getBytes(StandardCharsets.US_ASCII)));
            String state = randomUrlSafe(16);
            prefs().edit().putString(K_VERIFIER, verifier).putString(K_STATE, state).apply();

            String url = ONE + "/oauth/authorize"
                    + "?response_type=code"
                    + "&client_id=" + enc(CLIENT_ID)
                    + "&redirect_uri=" + enc(REDIRECT)
                    + "&scope=" + enc(SCOPE)
                    + "&state=" + enc(state)
                    + "&code_challenge=" + enc(challenge)
                    + "&code_challenge_method=S256";
            setStatus("正在打开浏览器…");
            // 系统浏览器（外部 user-agent），不用内嵌 WebView
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            setStatus("发起登录失败：" + e.getMessage());
        }
    }

    private void handleIntent(Intent intent) {
        if (intent == null || intent.getData() == null) return;
        Uri data = intent.getData();
        String scheme = data.getScheme() == null ? "" : data.getScheme();
        boolean ours = ("https".equals(scheme) && "one.yaonet.de5.net".equals(data.getHost())
                && String.valueOf(data.getPath()).startsWith("/oauth/native/"))
                || "yaonet-chat".equals(scheme);
        if (!ours) return;
        String err = data.getQueryParameter("error");
        if (err != null) {
            setStatus("登录没有完成：" + err + (data.getQueryParameter("error_description") == null
                    ? "" : "（" + data.getQueryParameter("error_description") + "）"));
            return;
        }
        String code = data.getQueryParameter("code");
        String state = data.getQueryParameter("state");
        String savedState = prefs().getString(K_STATE, null);
        if (code == null) return;
        if (savedState != null && state != null && !savedState.equals(state)) {
            setStatus("state 不匹配，已拒绝这次回调（可能不是你自己发起的登录）。");
            return;
        }
        exchange(code);
    }

    private void exchange(final String code) {
        final String verifier = prefs().getString(K_VERIFIER, null);
        if (verifier == null) { setStatus("缺少 code_verifier，请重新点登录。"); return; }
        setStatus("正在换取令牌…");
        new Thread(() -> {
            try {
                Map<String, String> form = new LinkedHashMap<>();
                form.put("grant_type", "authorization_code");
                form.put("code", code);
                form.put("client_id", CLIENT_ID);
                form.put("redirect_uri", REDIRECT);
                form.put("code_verifier", verifier);
                HttpURLConnection c = open(ONE + "/oauth/token", "POST", null);
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                c.setDoOutput(true);
                OutputStream os = c.getOutputStream();
                os.write(formEncode(form).getBytes(StandardCharsets.UTF_8));
                os.close();
                String body = readAll(c);
                int code2 = c.getResponseCode();
                if (code2 != 200) { ui.post(() -> setStatus("换令牌失败（HTTP " + code2 + "）：" + body)); return; }
                JSONObject j = new JSONObject(body);
                long exp = System.currentTimeMillis() + j.optLong("expires_in", 3600) * 1000L;
                prefs().edit()
                        .putString(K_TOKEN, j.getString("access_token"))
                        .putString(K_REFRESH, j.optString("refresh_token", null))
                        .putLong(K_EXP, exp)
                        .remove(K_VERIFIER).remove(K_STATE)
                        .apply();
                ui.post(() -> { loginBtn.setEnabled(true); logoutBtn.setVisibility(View.VISIBLE); });
                loadMe();
                loadConversations();
            } catch (Exception e) {
                ui.post(() -> setStatus("换令牌出错：" + e.getMessage()));
            }
        }).start();
    }

    // ---------------- 业务请求 ----------------

    private void refreshAll() {
        loginBtn.setEnabled(true);
        logoutBtn.setVisibility(View.VISIBLE);
        loadMe();
        loadConversations();
    }

    private void loadMe() {
        final String tk = token();
        if (tk == null) return;
        new Thread(() -> {
            try {
                HttpURLConnection c = open(IM + "/api/me", "GET", tk);
                String body = readAll(c);
                int code = c.getResponseCode();
                if (code == 401) { ui.post(() -> { clearSession(); setStatus("令牌失效了，请重新登录。"); }); return; }
                if (code != 200) { ui.post(() -> setStatus("读取账号失败（HTTP " + code + "）：" + body)); return; }
                JSONObject j = new JSONObject(body);
                JSONObject u = j.optJSONObject("user");
                JSONObject p = j.optJSONObject("profile");
                final String who = u == null ? "?" : (u.optString("username") + "  ·  " + u.optString("id"));
                final String nick = p == null ? "" : p.optString("nickname", "");
                ui.post(() -> setStatus("已登录：" + who + (TextUtils.isEmpty(nick) ? "" : "（" + nick + "）")
                        + "\n令牌方式：Bearer（无 Cookie）"));
            } catch (Exception e) {
                ui.post(() -> setStatus("读取账号出错：" + e.getMessage()));
            }
        }).start();
    }

    private void loadConversations() {
        final String tk = token();
        if (tk == null) return;
        new Thread(() -> {
            try {
                HttpURLConnection c = open(IM + "/api/conversations", "GET", tk);
                String body = readAll(c);
                final int status = c.getResponseCode();
                if (status != 200) {
                    ui.post(() -> list.setText("会话列表读取失败（HTTP " + status + "）\n" + body));
                    return;
                }
                JSONObject j = new JSONObject(body);
                JSONArray arr = j.optJSONArray("conversations");
                StringBuilder sb = new StringBuilder();
                if (arr == null || arr.length() == 0) {
                    sb.append("还没有会话。");
                } else {
                    sb.append("会话（").append(arr.length()).append("）\n\n");
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        String title = o.optString("title", "");
                        if (TextUtils.isEmpty(title)) title = o.optString("kind", "会话");
                        sb.append("· ").append(title)
                          .append("\n  id: ").append(o.optString("id"))
                          .append("\n  seq: ").append(o.optLong("last_seq", 0))
                          .append("\n\n");
                    }
                }
                final String text = sb.toString();
                ui.post(() -> list.setText(text));
            } catch (Exception e) {
                ui.post(() -> list.setText("会话列表出错：" + e.getMessage()));
            }
        }).start();
    }

    // ---------------- 工具 ----------------

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private String token() {
        String t = prefs().getString(K_TOKEN, null);
        return TextUtils.isEmpty(t) ? null : t;
    }

    private void clearSession() {
        prefs().edit().remove(K_TOKEN).remove(K_REFRESH).remove(K_EXP).remove(K_VERIFIER).remove(K_STATE).apply();
    }

    private HttpURLConnection open(String url, String method, String bearer) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("User-Agent", "YaonetChat-Android/" + BuildConfig.VERSION_NAME);
        if (bearer != null) c.setRequestProperty("Authorization", "Bearer " + bearer);
        return c;
    }

    private String readAll(HttpURLConnection c) throws Exception {
        InputStream in = c.getResponseCode() >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in == null) return "";
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) sb.append(line);
        r.close();
        return sb.toString();
    }

    private static String formEncode(Map<String, String> m) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : m.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
        }
        return sb.toString();
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); }
        catch (Exception e) { return ""; }
    }

    private static String randomUrlSafe(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        return b64url(b);
    }

    private static String b64url(byte[] b) {
        return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    private static byte[] sha256(byte[] in) {
        try { return MessageDigest.getInstance("SHA-256").digest(in); }
        catch (Exception e) { throw new RuntimeException(e); }
    }
}
