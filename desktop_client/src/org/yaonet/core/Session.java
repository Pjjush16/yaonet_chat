package org.yaonet.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** 本地会话存储：token + 用户信息，桌面存 ~/.yaonet_chat/session.json，安卓可换实现但接口一致。 */
public final class Session {
    public String accessToken;
    public long expiresAt;
    public String userId;
    public String username;
    public String displayName;

    private static File file() {
        File dir = new File(System.getProperty("user.home"), ".yaonet_chat");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "session.json");
    }

    public static Session load() {
        try {
            File f = file();
            if (!f.isFile()) return null;
            byte[] b = new byte[(int) f.length()];
            try (FileInputStream in = new FileInputStream(f)) {
                in.read(b);
            }
            Map<String, Object> m = Json.obj(new String(b, StandardCharsets.UTF_8));
            Session s = new Session();
            s.accessToken = (String) m.get("access_token");
            s.expiresAt = Json.num(m.get("expires_at"), 0);
            s.userId = (String) m.get("user_id");
            s.username = (String) m.get("username");
            s.displayName = (String) m.get("display_name");
            return s.accessToken == null ? null : s;
        } catch (Exception e) {
            return null;
        }
    }

    public void save() {
        try {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("access_token", accessToken);
            m.put("expires_at", expiresAt);
            m.put("user_id", userId);
            m.put("username", username);
            m.put("display_name", displayName);
            File f = file();
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(Json.write(m).getBytes(StandardCharsets.UTF_8));
            }
            try {
                f.setReadable(false, false);
                f.setReadable(true, true);
                f.setWritable(false, false);
                f.setWritable(true, true);
            } catch (Exception ignored) {
            }
        } catch (Exception ignored) {
        }
    }

    public static void clear() {
        File f = file();
        if (f.isFile()) f.delete();
    }

    public boolean expired() {
        return expiresAt > 0 && System.currentTimeMillis() / 1000 > expiresAt - 30;
    }
}
