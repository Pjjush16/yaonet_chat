package org.yaonet.shell;

import android.net.Uri;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * ONE 的 OAuth 2.0 授权码 + PKCE（S256）流程。
 * 只做「生成授权地址」和「用 code 换 token」两件事，UI 交给 ShellActivity。
 */
public final class OneAuth {

    public static final String ONE_BASE = "https://one.yaonet.de5.net";
    public static final String CLIENT_ID = "app_cb1a732632af29ef";
    public static final String REDIRECT_URI = "yaonet-shell://oauth/callback";
    public static final String SCOPE = "openid profile";

    private OneAuth() {
    }

    public static String newVerifier() {
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        return b64url(raw);
    }

    public static String challenge(String verifier) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return b64url(d);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static String newState() {
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        return b64url(raw);
    }

    public static String authorizeUrl(String state, String verifier) {
        return ONE_BASE + "/oauth/authorize"
                + "?response_type=code"
                + "&client_id=" + enc(CLIENT_ID)
                + "&redirect_uri=" + enc(REDIRECT_URI)
                + "&scope=" + enc(SCOPE)
                + "&state=" + enc(state)
                + "&code_challenge=" + enc(challenge(verifier))
                + "&code_challenge_method=S256";
    }

    /** 用授权码换 access_token（公开客户端，不带 secret）。 */
    public static String exchangeCode(String code, String verifier) throws Exception {
        String form = "grant_type=authorization_code"
                + "&code=" + enc(code)
                + "&redirect_uri=" + enc(REDIRECT_URI)
                + "&client_id=" + enc(CLIENT_ID)
                + "&code_verifier=" + enc(verifier);
        Object[] res = postFormRaw(ONE_BASE + "/oauth/token", form, null);
        int status = (Integer) res[0];
        JSONObject o = new JSONObject((String) res[1]);
        if (status >= 400 || o.has("error")) {
            throw new IllegalStateException("换 token 失败：" + o.optString("error_description", o.optString("error")));
        }
        String token = o.optString("access_token", "");
        if (token.isEmpty()) {
            throw new IllegalStateException("换 token 失败：响应里没有 access_token");
        }
        return token;
    }

    /** 拿 ONE 的 access_token 去 IM 换网页会话（顺带验证 Bearer 通道）。 */
    public static JSONObject nativeSession(String accessToken) throws Exception {
        String body = postForm(ImApi.IM_BASE + "/api/auth/native-session", "", accessToken);
        return new JSONObject(body);
    }

    public static JSONObject userinfo(String accessToken) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(ONE_BASE + "/oauth/userinfo").openConnection();
        c.setRequestMethod("GET");
        c.setRequestProperty("Authorization", "Bearer " + accessToken);
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        return new JSONObject(read(c));
    }

    static String postForm(String url, String form, String bearer) throws Exception {
        Object[] r = postFormRaw(url, form, bearer);
        int code = (Integer) r[0];
        String body = (String) r[1];
        if (code >= 400) {
            throw new IllegalStateException("HTTP " + code + " " + body);
        }
        return body;
    }

    static Object[] postFormRaw(String url, String form, String bearer) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(25000);
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        c.setRequestProperty("Accept", "application/json");
        if (bearer != null) {
            c.setRequestProperty("Authorization", "Bearer " + bearer);
        }
        byte[] payload = form.getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(payload.length);
        if (payload.length > 0) {
            try (OutputStream os = c.getOutputStream()) {
                os.write(payload);
            }
        }
        return raw(c);
    }

    /** 返回 {Integer status, String body}，4xx 不抛异常，方便读 OAuth 的错误说明。 */
    static Object[] raw(HttpURLConnection c) throws Exception {
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String body = in == null ? "" : slurp(in);
        return new Object[]{code, body};
    }

    static String slurp(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        in.close();
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    static String read(HttpURLConnection c) throws Exception {
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            in.close();
        }
        String body = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        if (code >= 400) {
            throw new IllegalStateException("HTTP " + code + " " + body);
        }
        return body;
    }

    private static String b64url(byte[] data) {
        return android.util.Base64.encodeToString(data,
                android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
    }

    private static String enc(String v) {
        try {
            return URLEncoder.encode(v, "UTF-8");
        } catch (Exception e) {
            return Uri.encode(v);
        }
    }
}
