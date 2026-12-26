package org.yaonet.core;


import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ONE 登录的公共部分：PKCE(S256) + 授权地址 + 用 code 换 token，永不使用 client_secret。
 * 桌面端在 LocalCallback 里用 loopback 收 code，安卓端用自定义 scheme 收 code，两边共用这里。
 */
public final class OneAuth {

    public static final String ONE_BASE =
            System.getProperty("yaonet.one", "https://one.yaonet.de5.net");
    public static final String CLIENT_ID =
            System.getProperty("yaonet.client_id", "app_cb1a732632af29ef");
    private static final String SCOPE = "openid profile";

    public static final class Result {
        public String accessToken;
        public String idToken;
        public long expiresAt;
        public Map<String, Object> user;
    }

    private static String b64url(byte[] b) {
        return Crypto.b64url(b);
    }

    private static String random(int bytes) {
        return Crypto.b64url(Crypto.random(bytes));
    }


    /** 授权地址：安卓壳用自定义 scheme 回调，桌面用 loopback，两者只是 redirect_uri 不同。 */
    public static String buildAuthorizeUrl(String redirectUri, String state, String challenge) {
        Map<String, String> q = new LinkedHashMap<>();
        q.put("response_type", "code");
        q.put("client_id", CLIENT_ID);
        q.put("redirect_uri", redirectUri);
        q.put("scope", SCOPE);
        q.put("state", state);
        q.put("code_challenge", challenge);
        q.put("code_challenge_method", "S256");
        StringBuilder url = new StringBuilder(ONE_BASE).append("/oauth/authorize?");
        boolean first = true;
        for (Map.Entry<String, String> e : q.entrySet()) {
            if (!first) url.append('&');
            first = false;
            try {
                url.append(e.getKey()).append('=').append(java.net.URLEncoder.encode(e.getValue(), "UTF-8"));
            } catch (Exception ignored) {
            }
        }
        return url.toString();
    }

    /** PKCE 的 code_verifier / code_challenge(S256)。 */
    public static String newVerifier() {
        return random(32);
    }

    public static String challengeOf(String verifier) throws Exception {
        return b64url(MessageDigest.getInstance("SHA-256")
                .digest(verifier.getBytes(StandardCharsets.US_ASCII)));
    }

    public static String newState() {
        return random(16);
    }

    /** 用 code 换 token（公开客户端：只带 code_verifier，不带 secret）。 */
    public static Result exchangeCode(String code, String verifier, String redirectUri) throws Exception {
        Http.Resp tok = Http.postForm(ONE_BASE + "/oauth/token", Http.form(
                "grant_type", "authorization_code",
                "code", code,
                "redirect_uri", redirectUri,
                "client_id", CLIENT_ID,
                "code_verifier", verifier));
        if (!tok.ok()) throw new IllegalStateException("换取 token 失败：" + tok);
        Map<String, Object> tm = tok.json();
        Result r = new Result();
        r.accessToken = Json.str(tm.get("access_token"), null);
        r.idToken = Json.str(tm.get("id_token"), null);
        long exp = Json.num(tm.get("expires_in"), 3600);
        r.expiresAt = System.currentTimeMillis() / 1000 + exp;
        if (r.accessToken == null) throw new IllegalStateException("token 响应里没有 access_token：" + tok.body);
        r.user = userinfo(r.accessToken);
        return r;
    }

    public static Map<String, Object> userinfo(String token) throws Exception {
        Http.Resp r = Http.get(ONE_BASE + "/oauth/userinfo", token);
        if (!r.ok()) throw new IllegalStateException("userinfo 失败：" + r);
        return r.json();
    }

    static Map<String, String> parseQuery(String raw) {
        Map<String, String> m = new LinkedHashMap<>();
        if (raw == null) return m;
        for (String kv : raw.split("&")) {
            int i = kv.indexOf('=');
            if (i < 0) continue;
            try {
                m.put(URLDecoder.decode(kv.substring(0, i), "UTF-8"),
                        URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
            } catch (Exception ignored) {
            }
        }
        return m;
    }

}
