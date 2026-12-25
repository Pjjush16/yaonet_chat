package org.yaonet.chat.app;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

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
 * YAONET Chat 安卓壳（0.3.x）。
 *
 * 思路：不重写客户端界面。网页版 chat.yaonet.de5.net 已经包含端到端加密、群聊、语音等
 * 全部功能，App 只负责它网站做不到的三件事：
 *   1) 登录用系统浏览器 + PKCE（RFC 8252 要求，WebView 不能当 OAuth 入口）；
 *   2) 拿 ONE 的 access_token 向 IM 换一张 sid 会话；
 *   3) 把 sid 塞进 WebView 的 Cookie，然后整屏加载网页客户端 —— UI、加密、业务逻辑全部复用。
 */
public class MainActivity extends Activity {

    private static final String PREFS = "yaonet";
    private static final String K_TOKEN = "access_token";
    private static final String K_REFRESH = "refresh_token";
    private static final String K_VERIFIER = "pkce_verifier";
    private static final String K_STATE = "oauth_state";

    private static final String ONE = BuildConfig.ONE_BASE;
    private static final String IM = BuildConfig.IM_BASE;
    private static final String CLIENT_ID = BuildConfig.ONE_CLIENT_ID;
    private static final String REDIRECT = ONE + "/oauth/native/" + CLIENT_ID;
    private static final String SCOPE = "openid profile";

    private FrameLayout root;
    private LinearLayout loginView;
    private TextView status;
    private ProgressBar spinner;
    private WebView web;
    private boolean webReady = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CookieManager.getInstance().setAcceptCookie(true);
        buildUi();
        handleIntent(getIntent());
        if (token() != null) {
            enterWeb();
        } else {
            setStatus("还没登录。点下面的按钮，用系统浏览器登录 YAONET ONE。");
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && web != null && web.getVisibility() == View.VISIBLE && web.canGoBack()) {
            web.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ---------------- 界面 ----------------

    private void buildUi() {
        root = new FrameLayout(this);

        loginView = new LinearLayout(this);
        loginView.setOrientation(LinearLayout.VERTICAL);
        loginView.setPadding(dp(22), dp(40), dp(22), dp(22));
        loginView.setBackgroundColor(0xFFF4F5F2);

        TextView title = new TextView(this);
        title.setText("YAONET Chat");
        title.setTextSize(23);
        title.setTextColor(0xFF1D201F);
        loginView.addView(title);

        TextView sub = new TextView(this);
        sub.setText("登录会跳到系统浏览器完成，回来后直接进入聊天。");
        sub.setTextSize(13);
        sub.setTextColor(0xFF5C6360);
        sub.setPadding(0, dp(8), 0, dp(22));
        loginView.addView(sub);

        status = new TextView(this);
        status.setTextSize(13);
        status.setTextColor(0xFF1D201F);
        status.setLineSpacing(dp(5), 1f);
        loginView.addView(status);

        spinner = new ProgressBar(this);
        spinner.setVisibility(View.GONE);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.topMargin = dp(18);
        loginView.addView(spinner, sp);

        Button loginBtn = new Button(this);
        loginBtn.setText("用浏览器登录");
        loginBtn.setAllCaps(false);
        loginBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { startLogin(); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(20);
        loginView.addView(loginBtn, lp);

        Button clearBtn = new Button(this);
        clearBtn.setText("清除本地登录状态");
        clearBtn.setAllCaps(false);
        clearBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                prefs().edit().clear().apply();
                CookieManager.getInstance().removeAllCookies(null);
                CookieManager.getInstance().flush();
                setStatus("已清除。下次进入需要重新登录。");
            }
        });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = dp(10);
        loginView.addView(clearBtn, lp2);

        root.addView(loginView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        ws.setUserAgentString(ws.getUserAgentString() + " YaonetApp/" + BuildConfig.VERSION_NAME);
        web.setWebViewClient(new WebViewClient());
        web.setVisibility(View.GONE);
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
    }

    private void setStatus(final String text) {
        runOnUiThread(() -> { status.setText(text); spinner.setVisibility(View.GONE); });
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    // ---------------- 登录 ----------------

    private void startLogin() {
        try {
            String verifier = randomUrlSafe(48);
            String challenge = b64url(sha256(verifier.getBytes(StandardCharsets.US_ASCII)));
            String state = randomUrlSafe(16);
            prefs().edit().putString(K_VERIFIER, verifier).putString(K_STATE, state).apply();
            String url = ONE + "/oauth/authorize"
                    + "?response_type=code&client_id=" + enc(CLIENT_ID)
                    + "&redirect_uri=" + enc(REDIRECT)
                    + "&scope=" + enc(SCOPE)
                    + "&state=" + enc(state)
                    + "&code_challenge=" + enc(challenge)
                    + "&code_challenge_method=S256";
            setStatus("正在打开浏览器…");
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
            setStatus("state 不匹配，已拒绝这次回调。");
            return;
        }
        spinner.setVisibility(View.VISIBLE);
        exchange(code);
    }

    private void exchange(final String code) {
        final String verifier = prefs().getString(K_VERIFIER, null);
        if (verifier == null) { setStatus("缺少 code_verifier，请重新登录。"); return; }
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
                int status = c.getResponseCode();
                if (status != 200) { setStatus("换令牌失败（HTTP " + status + "）：" + body); return; }
                JSONObject j = new JSONObject(body);
                prefs().edit()
                        .putString(K_TOKEN, j.getString("access_token"))
                        .putString(K_REFRESH, j.optString("refresh_token", null))
                        .remove(K_VERIFIER).remove(K_STATE)
                        .apply();
                enterWeb();
            } catch (Exception e) {
                setStatus("换令牌出错：" + e.getMessage());
            }
        }).start();
    }

    // ---------------- 换取网页会话并进入 WebView ----------------

    private void enterWeb() {
        final String tk = token();
        if (tk == null) return;
        setStatus("正在建立会话…");
        new Thread(() -> {
            try {
                HttpURLConnection c = open(IM + "/api/auth/native-session", "POST", tk);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                OutputStream os = c.getOutputStream();
                os.write("{}".getBytes(StandardCharsets.UTF_8));
                os.close();
                String body = readAll(c);
                int status = c.getResponseCode();
                if (status == 401) {
                    prefs().edit().remove(K_TOKEN).apply();
                    setStatus("令牌已失效，请重新登录。");
                    return;
                }
                if (status != 200) { setStatus("建立会话失败（HTTP " + status + "）：" + body); return; }
                String sid = new JSONObject(body).optString("sid", "");
                if (TextUtils.isEmpty(sid)) { setStatus("建立会话失败：没有拿到会话标识。"); return; }
                CookieManager cm = CookieManager.getInstance();
                cm.setCookie(IM, "im_sid=" + sid + "; Path=/; Secure; SameSite=Lax");
                cm.flush();
                runOnUiThread(() -> {
                    loginView.setVisibility(View.GONE);
                    web.setVisibility(View.VISIBLE);
                    spinner.setVisibility(View.GONE);
                    web.loadUrl(IM + "/");
                    webReady = true;
                });
            } catch (Exception e) {
                setStatus("建立会话出错：" + e.getMessage());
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

    private static String formEncode(Map<String, String> m) {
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
