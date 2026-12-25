package org.yaonet.shell;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * IM 后端的最小 REST 客户端。所有 /api/* 都支持 Authorization: Bearer <ONE access_token>，
 * 所以客户端不用自己维护 cookie 会话，登录态就是 ONE 的 token。
 */
public final class ImApi {

    public static final String IM_BASE = "https://chat.yaonet.de5.net";

    private final String token;

    public ImApi(String accessToken) {
        this.token = accessToken;
    }

    public String token() {
        return token;
    }

    public JSONObject me() throws Exception {
        return new JSONObject(get("/api/me"));
    }

    public JSONArray conversations() throws Exception {
        return new JSONObject(get("/api/conversations")).optJSONArray("conversations");
    }

    public JSONArray messages(String conversationId, long after, int limit) throws Exception {
        return new JSONObject(get("/api/conversations/" + conversationId
                + "/messages?after=" + after + "&limit=" + limit)).optJSONArray("messages");
    }

    public JSONObject sendText(String conversationId, String text, int epoch) throws Exception {
        JSONObject body = new JSONObject();
        body.put("body", text);
        body.put("kind", "text");
        body.put("epoch", epoch);
        return new JSONObject(post("/api/conversations/" + conversationId + "/messages", body.toString()));
    }

    public JSONObject createConversation(String peerUserId) throws Exception {
        JSONObject body = new JSONObject();
        body.put("kind", "direct");
        body.put("user_id", peerUserId);
        return new JSONObject(post("/api/conversations", body.toString()));
    }

    private String get(String path) throws Exception {
        HttpURLConnection c = open(path, "GET");
        return OneAuth.read(c);
    }

    private String post(String path, String json) throws Exception {
        HttpURLConnection c = open(path, "POST");
        c.setRequestProperty("Content-Type", "application/json");
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(payload.length);
        try (OutputStream os = c.getOutputStream()) {
            os.write(payload);
        }
        return OneAuth.read(c);
    }

    private HttpURLConnection open(String path, String method) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(IM_BASE + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(15000);
        c.setReadTimeout(25000);
        c.setRequestProperty("Accept", "application/json");
        if (token != null && !token.isEmpty()) {
            c.setRequestProperty("Authorization", "Bearer " + token);
        }
        if ("POST".equals(method)) {
            c.setDoOutput(true);
        }
        return c;
    }

}
