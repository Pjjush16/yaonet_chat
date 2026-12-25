package org.telegram.messenger;

/**
 * YAONET 后端接缝（M2 骨架，先只定义形状，不接界面）。
 *
 * 为什么需要它：Telegram 的界面层读的是 MessagesController 的静态表和 TLRPC 对象，
 * 直接删协议层会把界面一起拆掉。这里保留界面，只把「数据从哪来」换掉：
 * 不连 MTProto，改为调 YAONET 的 REST + WebSocket，再把结果映射成 TLRPC.TL_* 塞回去。
 *
 * 后续实现顺序：
 *   1) fetchConversations / fetchMessages / sendMessage 三个读写出入口
 *   2) JSON -> TLRPC 映射器（先只填界面真正读到的字段：id、dialog_id、date、message、from_id）
 *   3) 登录态：系统浏览器拿到 ONE 的 access_token 后，先 POST /api/auth/native-session 换 sid
 */
public final class YaonetBackend {

    // 与 YaonetApp 的 BuildConfig 保持一致；换域名只改这三行
    public static final String ONE_BASE = "https://one.yaonet.de5.net";
    public static final String IM_BASE = "https://chat.yaonet.de5.net";
    // 复用原来的 OAuth 应用（YAONET chat），不另建
    public static final String CLIENT_ID = "app_cb1a732632af29ef";

    private YaonetBackend() {
    }

    /** 授权码 + PKCE 换 token；公开客户端，不带 secret。 */
    public static String exchangeCodeForToken(String code, String verifier) {
        throw new UnsupportedOperationException("M3：接 /oauth/token（已实现于 YaonetApp，搬运即可）");
    }

    /** 用 ONE 的令牌换 IM 的会话 cookie，之后所有请求都带着它。 */
    public static String nativeSession(String accessToken) {
        throw new UnsupportedOperationException("M3：POST /api/auth/native-session");
    }

    /** 会话列表 -> TLRPC.TL_dialog 列表，供 DialogsActivity 使用。 */
    public static Object fetchConversations(String sid) {
        throw new UnsupportedOperationException("M2：GET /api/conversations");
    }

    /** 历史消息（按 seq 增量） -> TLRPC.TL_message 列表，供 ChatActivity 使用。 */
    public static Object fetchMessages(String sid, String conversationId, long afterSeq) {
        throw new UnsupportedOperationException("M2：GET /api/conversations/{id}/messages?after=");
    }

    /** 发送：消息体在调用方已加密，这里只负责送到服务端并返回 seq。 */
    public static long sendMessage(String sid, String conversationId, String cipherBody, String iv) {
        throw new UnsupportedOperationException("M4：WS 发送，回包更新同一气泡");
    }
}
