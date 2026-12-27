package org.yaonet.core;

import java.util.Map;

/**
 * 用 ONE 的短效 access_token 换一张本服务的长期会话票。
 *
 * 之前客户端直接把 ONE 的 access_token 当登录态存着，而它只活十几分钟——时间一到，
 * 每次冷启动都会被 LoginActivity 判成「没登录」，于是反复要人重新登录。
 * 这里换成服务端签的 30 天会话票（/api/auth/native-session 的 sid），
 * 服务端同时认 Bearer 里的 sid 和 ONE 的 token，所以换不出来时退回旧行为也能用。
 */
public final class NativeSession {

    public static final class Result {
        public String sid;
        /** 秒。和服务端 expires_at（毫秒）换算后保持和 Session.expiresAt 同单位。 */
        public long expiresAt;
    }

    public static Result exchange(String oneToken) throws Exception {
        Http.Resp r = Http.postJson(ImApi.IM_BASE + "/api/auth/native-session", "{}", oneToken);
        if (!r.ok()) throw new IllegalStateException("换取会话失败：" + r);
        Map<String, Object> m = r.json();
        Result out = new Result();
        out.sid = Json.str(m.get("sid"), null);
        long ms = Json.num(m.get("expires_at"), 0);
        out.expiresAt = ms > 0 ? ms / 1000 : 0;
        if (out.sid == null || out.sid.isEmpty()) throw new IllegalStateException("响应里没有 sid");
        return out;
    }
}
