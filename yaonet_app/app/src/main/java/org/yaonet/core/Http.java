package org.yaonet.core;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** 极简 HTTP 客户端：只用 JDK 自带 HttpURLConnection，安卓同样可用。 */
public final class Http {

    public static final class Resp {
        public final int code;
        public final String body;

        Resp(int code, String body) {
            this.code = code;
            this.body = body;
        }

        public boolean ok() {
            return code >= 200 && code < 300;
        }

        public Map<String, Object> json() {
            return Json.obj(body);
        }

        @Override
        public String toString() {
            return code + " " + (body == null ? "" : body);
        }
    }

    static {
        // 有些网络出口（公司代理、云网关）会替换证书链，JDK 自带信任库认不出来。
        // 指定 -Dyaonet.ca_bundle=/path/ca.pem 或环境变量 YAONET_CA_BUNDLE 就能补上，只对这一条链路生效。
        try {
            String ca = System.getProperty("yaonet.ca_bundle", System.getenv("YAONET_CA_BUNDLE"));
            if (ca != null && !ca.isEmpty()) installCaBundle(ca);
        } catch (Exception e) {
            System.err.println("[http] CA 包加载失败：" + e);
        }
    }

    public static void installCaBundle(String path) throws Exception {
        java.security.cert.CertificateFactory cf =
                java.security.cert.CertificateFactory.getInstance("X.509");
        java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        int i = 0;
        try (InputStream in = new java.io.FileInputStream(path)) {
            for (java.security.cert.Certificate c : cf.generateCertificates(in)) {
                ks.setCertificateEntry("ca" + (i++), c);
            }
        }
        javax.net.ssl.TrustManagerFactory tmf = javax.net.ssl.TrustManagerFactory
                .getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        javax.net.ssl.SSLContext ctx = javax.net.ssl.SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        javax.net.ssl.HttpsURLConnection.setDefaultSSLSocketFactory(ctx.getSocketFactory());
    }

    private static final String UA = "YaonetChatDesktop/0.1 (Linux)";

    private static HttpURLConnection open(String url, String method, String bearer, String contentType) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "application/json");
        if (contentType != null) c.setRequestProperty("Content-Type", contentType);
        if (bearer != null) c.setRequestProperty("Authorization", "Bearer " + bearer);
        return c;
    }

    private static String slurp(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    private static Resp read(HttpURLConnection c) throws Exception {
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String body = in == null ? "" : slurp(in);
        if (in != null) in.close();
        return new Resp(code, body);
    }

    public static Resp get(String url, String bearer) throws Exception {
        HttpURLConnection c = open(url, "GET", bearer, null);
        return read(c);
    }

    public static Resp postJson(String url, String json, String bearer) throws Exception {
        byte[] data = (json == null ? "{}" : json).getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = open(url, "POST", bearer, "application/json");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(data.length);
        try (OutputStream os = c.getOutputStream()) {
            os.write(data);
        }
        return read(c);
    }

    public static Resp patchJson(String url, String json, String bearer) throws Exception {
        byte[] data = (json == null ? "{}" : json).getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = open(url, "PATCH", bearer, "application/json");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(data.length);
        try (OutputStream os = c.getOutputStream()) {
            os.write(data);
        }
        return read(c);
    }

    public static Resp delete(String url, String bearer) throws Exception {
        return read(open(url, "DELETE", bearer, null));
    }

    public static Resp postForm(String url, Map<String, String> form) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=')
              .append(URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), "UTF-8"));
        }
        byte[] data = sb.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = open(url, "POST", null, "application/x-www-form-urlencoded");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(data.length);
        try (OutputStream os = c.getOutputStream()) {
            os.write(data);
        }
        return read(c);
    }

    public static Map<String, String> form(Object... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1] == null ? "" : String.valueOf(kv[i + 1]));
        }
        return m;
    }
}
