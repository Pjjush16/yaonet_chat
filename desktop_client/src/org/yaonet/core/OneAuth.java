package org.yaonet.core;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.awt.Desktop;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * ONE 登录（RFC 8252 原生/桌面做法）：系统浏览器 + PKCE(S256) + loopback 回调，永不使用 client_secret。
 * 与本项目的安卓壳走同一套 ONE 应用，只是回调从自定义 scheme 换成 http://127.0.0.1:<port>/callback。
 */
public final class OneAuth {

    public static final String ONE_BASE =
            System.getProperty("yaonet.one", "https://one.yaonet.de5.net");
    public static final String CLIENT_ID =
            System.getProperty("yaonet.client_id", "app_cb1a732632af29ef");
    private static final String SCOPE = "openid profile";

    public interface Browser {
        void open(String url) throws Exception;
    }

    public static final class Result {
        public String accessToken;
        public String idToken;
        public long expiresAt;
        public Map<String, Object> user;
    }

    private static String b64url(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String random(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        return b64url(b);
    }

    /** 起一个 localhost 回调端口，返回可用端口号。 */
    private static int pickPort() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            return ss.getLocalPort();
        }
    }

    public static Result login(Browser browser, int timeoutSeconds) throws Exception {
        int port = pickPort();
        String redirect = "http://127.0.0.1:" + port + "/callback";
        String verifier = random(32);
        String challenge = b64url(MessageDigest.getInstance("SHA-256")
                .digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        String state = random(16);

        Map<String, String> q = new LinkedHashMap<>();
        q.put("response_type", "code");
        q.put("client_id", CLIENT_ID);
        q.put("redirect_uri", redirect);
        q.put("scope", SCOPE);
        q.put("state", state);
        q.put("code_challenge", challenge);
        q.put("code_challenge_method", "S256");

        StringBuilder url = new StringBuilder(ONE_BASE).append("/oauth/authorize?");
        for (Map.Entry<String, String> e : q.entrySet()) {
            if (url.charAt(url.length() - 1) != '?') url.append('&');
            url.append(e.getKey()).append('=').append(java.net.URLEncoder.encode(e.getValue(), "UTF-8"));
        }

        final CountDownLatch done = new CountDownLatch(1);
        final String[] got = new String[3]; // code, state, error

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
        server.createContext("/callback", (HttpExchange ex) -> {
            Map<String, String> p = parseQuery(ex.getRequestURI().getRawQuery());
            got[0] = p.get("code");
            got[1] = p.get("state");
            got[2] = p.get("error");
            String msg;
            int status;
            if (got[2] != null) {
                msg = "登录未完成：" + got[2];
                status = 400;
            } else if (state.equals(got[1])) {
                msg = "登录成功，可以关闭此页面回到 YAONET Chat。";
                status = 200;
            } else {
                msg = "状态校验失败，请回到应用重试。";
                status = 400;
            }
            byte[] body = ("<!doctype html><meta charset=utf-8><title>YAONET</title>"
                    + "<body style=\"font-family:system-ui;padding:48px;text-align:center;color:#0f172a\">"
                    + "<h2 style=\"font-weight:600\">" + msg + "</h2></body>").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(status, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
            done.countDown();
        });
        server.setExecutor(null);
        server.start();
        try {
            browser.open(url.toString());
            if (!done.await(timeoutSeconds, TimeUnit.SECONDS)) {
                throw new IllegalStateException("登录超时（" + timeoutSeconds + " 秒内没有收到回调）");
            }
            if (got[2] != null) throw new IllegalStateException("授权服务返回错误：" + got[2]);
            if (got[0] == null) throw new IllegalStateException("回调里没有 code");
            if (!state.equals(got[1])) throw new IllegalStateException("state 不匹配，已中止（防 CSRF）");
        } finally {
            server.stop(0);
        }

        Http.Resp tok = Http.postForm(ONE_BASE + "/oauth/token", Http.form(
                "grant_type", "authorization_code",
                "code", got[0],
                "redirect_uri", redirect,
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

    /** 默认浏览器打开；无图形会话时退回 xdg-open，再不行把 URL 打到控制台。 */
    public static Browser systemBrowser() {
        return url -> {
            try {
                if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                    Desktop.getDesktop().browse(new URI(url));
                    return;
                }
            } catch (Exception ignored) {
            }
            try {
                new ProcessBuilder("xdg-open", url).start();
                return;
            } catch (Exception ignored) {
            }
            System.out.println("[登录] 请手动在浏览器打开：" + url);
        };
    }
}
