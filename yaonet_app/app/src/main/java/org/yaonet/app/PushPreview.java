package org.yaonet.app;

import org.yaonet.core.ImApi;
import org.yaonet.core.Json;
import org.yaonet.core.Session;

import java.util.List;
import java.util.Map;

/**
 * 通知里那句「谁说了什么」。
 *
 * 服务端 hub 只推轻信号（会话 id + 发送者 + 序号），不带密文正文；所以不管
 * 是哪个进程要弹通知，都得先拉一次消息、解出明文，才知道该显示什么。
 * 这段逻辑原来长在 MainActivity 里，前台服务也要用，就抽出来一份，
 * 免得两边各写一套、以后改出不一致。
 */
final class PushPreview {

    private PushPreview() {
    }

    /**
     * @return {标题, 正文}。标题是对方昵称（群聊则「群聊」），正文是解密后的文本。
     * 任何一步失败都退回「新消息 / 发来一条消息」，不抛异常 —— 通知不该因为
     * 拉不到内容就不出现。
     */
    static String[] resolve(ImApi api, Session session, String convId, long seq) {
        String title = "新消息";
        String body = "发来一条消息";
        if (api == null || session == null || convId == null || convId.isEmpty()) {
            return new String[]{title, body};
        }
        try {
            List<Object> members = api.members(convId);
            if (members != null && members.size() == 2) {
                for (Object o : members) {
                    Map<String, Object> m = ImApi.asMap(o);
                    String uid = Json.str(m.get("id"), Json.str(m.get("user_id"), ""));
                    if (uid.isEmpty() || uid.equals(session.userId)) continue;
                    String nick = Json.str(m.get("nickname"), "");
                    String un = Json.str(m.get("username"), "");
                    title = !nick.isEmpty() ? nick : (!un.isEmpty() ? un : title);
                    break;
                }
            } else if (members != null && members.size() > 2) {
                title = "群聊";
            }
            if (seq > 0) {
                List<Object> msgs = api.messages(convId, seq - 1);
                if (msgs != null) {
                    for (Object o : msgs) {
                        Map<String, Object> m = ImApi.asMap(o);
                        if (Json.num(m.get("seq"), 0) != seq) continue;
                        String kind = Json.str(m.get("kind"), "text");
                        if (!"text".equals(kind)) {
                            body = "[非文字消息]";
                            break;
                        }
                        String raw = Json.str(m.get("body"), null);
                        String iv = Json.str(m.get("iv"), null);
                        if (raw != null && iv != null) {
                            long epoch = Json.num(m.get("epoch"), 0);
                            api.ensureConvKey(convId, epoch, members);
                            String plain = api.decryptText(convId, epoch, raw, iv);
                            if (plain != null && !plain.isEmpty()) body = plain;
                        }
                        break;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return new String[]{title, body};
    }
}
