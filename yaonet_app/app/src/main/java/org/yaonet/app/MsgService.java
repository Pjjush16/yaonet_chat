package org.yaonet.app;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.IBinder;

import org.yaonet.core.Crypto;
import org.yaonet.core.ImApi;
import org.yaonet.core.AutoBackup;
import org.yaonet.core.Json;
import org.yaonet.core.SecretBox;
import org.yaonet.core.Session;

import java.util.List;
import java.util.Map;

/**
 * 后台连接：一个前台服务，替 App 守住那条 WebSocket。
 *
 * 为什么非要有它：我们没有 FCM（国内不通），也没有厂商白名单（那是商务合作），
 * 进程一旦被系统回收，hub 的连接就断了，通知也就没了。前台服务是系统认可的
 * 「这个进程有正事在干」，绝大多数 ROM 不会动它。
 *
 * 它和界面共用一条连接，靠时间片错开：界面可见时界面自己连（刷新最快），
 * 界面退到后台 / 被会话页盖住时，服务接管。任何时刻只有一条连接。
 *
 * 常驻通知只有一条（固定 id）：「正在后台监听」，来消息另起一条并累积多条
 * 「发送者 + 正文」，点进会话再变回空闲态。
 */
public class MsgService extends Service {

    static final String ACTION_START = "org.yaonet.app.action.BG_START";
    static final String ACTION_STOP = "org.yaonet.app.action.BG_STOP";

    private static final String PREFS = "yaonet_prefs";
    private static final String KEY_BG = "bg_conn";

    // 后台这段时间到底发生过什么：什么时候连上、什么时候断、最后一次收到 hub 信号是什么时候、
    // 那次通知有没有被系统挡下来。界面停了服务的时候读这几个值，比「猜」有用。
    private static final String K_UP = "bg_up_at";
    private static final String K_DOWN = "bg_down_at";
    private static final String K_WHY = "bg_down_why";
    private static final String K_SIG = "hub_sig_at";
    private static final String K_SIG_NOTE = "hub_sig_note";
    private static final String K_BEAT = "bg_beat";

    /** 界面是否可见：可见就让界面自己连，服务让位。 */
    private static volatile boolean uiVisible = false;
    private static volatile MsgService instance;

    private volatile Session session;
    private volatile ImApi api;
    private Ws ws;
    private volatile boolean stopped = false;
    private long lastNotifyAt = 0;

    /** 连接状态：有没有连上、什么时候连上的、上次为什么断、连续失败几次。界面直接读。 */
    static volatile long upAt = 0;
    static volatile String lastErr = "";
    static volatile int fails = 0;
    private android.net.ConnectivityManager.NetworkCallback netCb;

    // ---------------- 对外入口 ----------------

    static boolean isEnabled(Context c) {
        return prefs(c).getBoolean(KEY_BG, true);
    }

    /** 界面是否在前台（这时连接由界面自己维持，服务不连）。 */
    static boolean isUiVisible() {
        return uiVisible;
    }

    static long lastSignalAt(Context c) {
        return prefs(c).getLong(K_SIG, 0);
    }

    /**
     * 这个会话里最后一条已经弹过通知的 seq。
     * 少这一个水位，补拉就会按「有没有未读」重弹：同一条消息每次重连、每 60 秒再来一遍，
     * 用户听起来就是个定时器。
     */
    static long notifiedSeq(Context c, String cid) {
        return prefs(c).getLong("notified:" + cid, 0);
    }

    /** 这条会话到 seq 为止都算通知过了。进了会话、或刚弹过，都往这里推。 */
    static void markNotified(Context c, String cid, long seq) {
        if (cid == null || cid.isEmpty() || seq <= 0) return;
        prefs(c).edit().putLong("notified:" + cid, seq).apply();
    }

    /** 服务还活着吗（进程里有没有这个实例）。 */
    static boolean isRunning() {
        return instance != null;
    }

    /** 服务最后一次心跳：只要服务活着就每 30 秒写一次，用来判断它是不是被系统提前掐了。 */
    static long lastBeat(Context c) {
        return prefs(c).getLong(K_BEAT, 0);
    }

    static long lastUpAt(Context c) {
        return prefs(c).getLong(K_UP, 0);
    }

    static String lastSignalNote(Context c) {
        return prefs(c).getString(K_SIG_NOTE, "");
    }

    static long lastDownAt(Context c) {
        return prefs(c).getLong(K_DOWN, 0);
    }

    static String lastDownWhy(Context c) {
        return prefs(c).getString(K_WHY, "");
    }

    static void setEnabled(Context c, boolean on) {
        prefs(c).edit().putBoolean(KEY_BG, on).apply();
        if (on) {
            start(c);
        } else {
            stop(c);
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static void start(Context c) {
        if (!isEnabled(c)) return;
        Context app = c.getApplicationContext();
        Intent i = new Intent(app, MsgService.class).setAction(ACTION_START);
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                app.startForegroundService(i);
            } else {
                app.startService(i);
            }
        } catch (Exception ignored) {
            // Android 12+ 在后台启动前台服务会抛 ForegroundServiceStartNotAllowedException，
            // 这只可能发生在 App 不可见时；下次进界面会再拉起来。
        }
    }

    static void stop(Context c) {
        Context app = c.getApplicationContext();
        try {
            app.stopService(new Intent(app, MsgService.class));
        } catch (Exception ignored) {
        }
        Notifier.cancel(app);
    }

    static void setUiVisible(Context c, boolean visible) {
        uiVisible = visible;
        MsgService s = instance;
        if (s != null) s.syncNow();
    }

    // ---------------- 生命周期 ----------------

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        Notifier.ensureChannels(this);
        try {
            startForeground(Notifier.ID, Notifier.idleNotification(this));
        } catch (Exception ignored) {
        }
        session = Session.load();
        unlockQuietly();
        watchNetwork();
        startBeat();
        syncNow();
    }

    private int beats = 0;

    /** 每 30 秒留一个时间戳：回到界面时能看出服务在后台到底活到了几点。 */
    private void startBeat() {
        Ui.ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                prefs(MsgService.this).edit()
                        .putLong(K_BEAT, System.currentTimeMillis())
                        .apply();
                beats++;
                // 长连接要是建不起来（国内网络干扰 wss 很常见），每 60 秒用普通 HTTP 补一次。
                // 通知必须到，不能等用户自己回到界面才发现有人找过他。
                if (beats % 2 == 0 && !uiVisible && !stopped && isEnabled(MsgService.this)
                        && (ws == null || !ws.isOpen())) {
                    if (session == null) session = Session.load();
                    if (session != null) {
                        syncNow();                                  // 先把长连接重新建起来
                        if (ws == null || !ws.isOpen()) catchUp();  // 还是不成，这一轮才用 HTTP 兜底
                    }
                }
                Ui.ui.postDelayed(this, 30000);
            }
        }, 1000);
    }

    /**
     * 跟着系统的网络开关走：换网之后旧 socket 一定是死的，等 75 秒读超时太慢，
     * 直接重建连接；断网时先把死连接掐掉，免得它假装还连着。
     */
    private void watchNetwork() {
        try {
            final android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            netCb = new android.net.ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(android.net.Network network) {
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (stopped || !isEnabled(MsgService.this)) return;
                            fails = 0;
                            if (uiVisible) return;      // 界面自己在连
                            closeWs();
                            syncNow();
                        }
                    });
                }

                @Override
                public void onLost(android.net.Network network) {
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            lastErr = "网络断开";
                            closeWs();
                        }
                    });
                }
            };
            cm.registerDefaultNetworkCallback(netCb);
        } catch (Exception ignored) {
        }
    }

    /** 服务可能是被系统单独拉起来的（界面没开过），这里自己把主密码取回来。 */
    private void unlockQuietly() {
        if (AutoBackup.ready()) return;
        try {
            if (!prefs(this).getBoolean("keep_master", true)) return;
            String s = SecretBox.get(this);
            if (s != null && !s.isEmpty()) AutoBackup.setSecret(s);
        } catch (Exception ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!isEnabled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startForeground(Notifier.ID, Notifier.idleNotification(this));
        } catch (Exception ignored) {
        }
        syncNow();
        // 被杀之后系统重启服务：接着守，别放弃
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 用户从最近任务里划掉 App：服务还活着，通话状态也就还活着，
        // 于是麦克风一直被占着。这里直接把通话拆干净。
        try {
            CallCenter.get(this).forceRelease();
        } catch (Exception ignored) {
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        stopped = true;
        instance = null;
        upAt = 0;
        try {
            if (netCb != null) {
                android.net.ConnectivityManager cm =
                        (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(netCb);
            }
        } catch (Exception ignored) {
        }
        netCb = null;
        try {
            CallCenter.get(this).forceRelease();
        } catch (Exception ignored) {
        }
        closeWs();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------- 连接 ----------------

    private void syncNow() {
        if (stopped) return;
        if (!isEnabled(this)) {
            closeWs();
            return;
        }
        if (uiVisible) {
            // 界面自己在连，服务让位；通知退回空闲态（消息已经由界面显示出来了）
            closeWs();
            Notifier.idle(this);
            return;
        }
        if (session == null) session = Session.load();
        if (session == null) return;
        // 手上的票可能是登录时那张短效票，界面后来换成了 30 天的 sid 并写盘。
        // 服务是长活的，不重新读一次就会一直拿着一把作废的钥匙去握手，每次都 401。
        Session fresh = Session.load();
        if (fresh != null && fresh.accessToken != null
                && !fresh.accessToken.equals(session.accessToken)) {
            closeWs();
            session = fresh;
            synchronized (this) {
                api = null;
            }
        }
        if (ws == null || !ws.isOpen()) {
            closeWs();
            openWs();
        }
    }

    /**
     * 连上（或重连）时补一次：断线这段时间漏掉的消息得补弹通知，
     * 不能等用户自己点进来才发现有人找过他。
     */
    private void catchUp() {
        if (session == null) return;
        runIo(new Runnable() {
            @Override
            public void run() {
                try {
                    ensureApi();
                    long now = System.currentTimeMillis();
                    for (Object o : api.conversations()) {
                        Map<String, Object> c = ImApi.asMap(o);
                        String cid = Json.str(c.get("id"), "");
                        long lastSeq = Json.num(c.get("last_seq"), 0);
                        long read = Json.num(c.get("last_read_seq"), 0);
                        if (cid.isEmpty()) continue;
                        if (lastSeq <= read) {                                      // 已经全部看过：水位跟上，别留旧账
                            markNotified(MsgService.this, cid, lastSeq);
                            continue;
                        }
                        if (Json.num(c.get("muted"), 0) == 1) continue;            // 免打扰不弹
                        if (cid.equals(ChatActivity.VISIBLE_CONV)) {                // 用户正看着
                            markNotified(MsgService.this, cid, lastSeq);
                            continue;
                        }
                        if (now - Json.num(c.get("last_at"), 0) > 6 * 3600 * 1000L) {
                            markNotified(MsgService.this, cid, lastSeq);            // 太旧的陈账不再弹
                            continue;
                        }
                        long notified = notifiedSeq(MsgService.this, cid);
                        if (lastSeq <= notified) continue;                          // 这一批早就响过，别再来一遍
                        List<Object> ms = api.messages(cid, Math.max(0, lastSeq - 1));
                        for (int i = ms.size() - 1; i >= 0; i--) {
                            Map<String, Object> m = ImApi.asMap(ms.get(i));
                            if (Json.num(m.get("revoked_at"), 0) != 0) continue;
                            long sq = Json.num(m.get("seq"), lastSeq);
                            if (sq <= notified) continue;                           // 弹过的不再弹
                            String sender = Json.str(m.get("sender_id"), "");
                            if (sender.equals(session.userId)) continue;            // 自己在别的设备发的
                            String[] p = PushPreview.resolve(api, session, cid, sq, sender);
                            // 一次补拉只响一声：水位直接推到该会话最新，避免连弹一串
                            markNotified(MsgService.this, cid, lastSeq);
                            prefs(MsgService.this).edit()
                                    .putLong(K_SIG, System.currentTimeMillis())
                                    .putString(K_SIG_NOTE, "后台轮询补到")
                                    .apply();
                            Notifier.message(MsgService.this, cid, p[0], p[1]);
                            break;
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        });
    }

    private synchronized void ensureApi() throws Exception {
        if (api != null) return;
        Crypto.Identity identity = Crypto.loadOrCreateIdentity();
        api = new ImApi(session.accessToken, identity);
        try {
            api.registerDevice();
        } catch (Exception ignored) {
        }
    }

    private void openWs() {
        try {
            ensureApi();
            String url = ImApi.IM_BASE.replace("https://", "wss://").replace("http://", "ws://")
                    + "/ws/user?device=" + android.net.Uri.encode(deviceId());
            ws = new Ws(url, session.accessToken, new Ws.Listener() {
                @Override
                public void onOpen() {
                    upAt = System.currentTimeMillis();
                    fails = 0;
                    lastErr = "";
                    prefs(MsgService.this).edit()
                            .putLong(K_UP, upAt)
                            .remove(K_WHY)
                            .apply();
                    idleText(null);
                    // 重新接上就可能漏了消息：立刻拉一次，别等用户点进来
                    catchUp();
                }

                @Override
                public void onText(String text) {
                    handleSignal(text);
                }

                @Override
                public void onClosed(String reason) {
                    ws = null;
                    upAt = 0;
                    lastErr = reason == null ? "" : reason;
                    prefs(MsgService.this).edit()
                            .putLong(K_DOWN, System.currentTimeMillis())
                            .putString(K_WHY, lastErr)
                            .apply();
                    retryLater();
                }
            });
        } catch (Exception e) {
            // 这里是过去最要命的一段静默：建连本身抛异常时既不记原因、也不重连，
            // 从此就只剩心跳里那 60 秒一次的 HTTP 补拉——用户看到的就是「服务器推不到，只能轮询」。
            lastErr = "连接失败：" + e;
            prefs(this).edit()
                    .putLong(K_DOWN, System.currentTimeMillis())
                    .putString(K_WHY, lastErr)
                    .apply();
            idleText("未连接 · " + e.getClass().getSimpleName());
            retryLater();
        }
    }

    /** 退避重连：5s → 10s → 20s → 40s → 60s 封顶（固定 5 秒会在弱网下把系统限流招来）。 */
    private void retryLater() {
        if (stopped || uiVisible) return;
        int n = Math.min(fails, 4);
        fails++;
        long delay = Math.min(60000L, 5000L << n);
        Ui.ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                syncNow();
            }
        }, delay);
    }

    /** 常驻通知的副标题：连上了就说监听中，断了就把原因直接写出来。 */
    private void idleText(String sub) {
        try {
            Notifier.idle(this, sub);
        } catch (Exception ignored) {
        }
    }

    private void closeWs() {
        Ws w = ws;
        ws = null;
        if (w != null) {
            try {
                w.close();
            } catch (Exception ignored) {
            }
        }
    }

    private String deviceId() {
        try {
            return Crypto.loadOrCreateIdentity().id;
        } catch (Exception e) {
            return "android";
        }
    }

    // ---------------- 收到信号 ----------------

    private void handleSignal(String text) {
        if (text == null || session == null) return;
        // 通话信令：界面不在前台时，这条连接才是唯一入口，来电要能响出来
        if (text.contains("\"call\"")) {
            try {
                final Map<String, Object> cev = Json.obj(text);
                if (cev != null && "call".equals(Json.str(cev.get("type"), ""))) {
                    final String t = Json.str(cev.get("t"), "");
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            CallCenter cc = CallCenter.get(MsgService.this);
                            cc.onHubEvent(cev);
                            if (!"invite".equals(t)) Notifier.cancelCall(MsgService.this);
                        }
                    });
                    return;
                }
            } catch (Exception ignored) {
            }
        }
        if (text.contains("keyreq")) {
            runIo(new Runnable() {
                @Override
                public void run() {
                    try {
                        ensureApi();
                        api.serveHandoff(ImApi.asMap(Json.parse(text)));
                    } catch (Exception ignored) {
                    }
                }
            });
            return;
        }
        if (text.contains("pairreq")) {
            Map<String, Object> ev2;
            try {
                ev2 = Json.obj(text);
            } catch (Exception e) {
                return;
            }
            if (ev2 != null && "pairreq".equals(Json.str(ev2.get("type"), ""))) {
                Notifier.pairRequest(this, Json.str(ev2.get("pair_id"), ""), Json.str(ev2.get("name"), ""));
                return;
            }
        }
        // 群邀请：别人拉我进群，得我自己点头。这里先弹一条，点开进 App 去「新的朋友」处理。
        if (text.contains("group_invite")) {
            try {
                Map<String, Object> ge = Json.obj(text);
                if (ge != null && "group_invite".equals(Json.str(ge.get("type"), ""))) {
                    String who = Json.str(ge.get("inviter"), "");
                    String title = Json.str(ge.get("title"), "群聊");
                    if (who.isEmpty()) who = "有人";
                    Notifier.message(this, "", "群邀请 · " + title, who + " 邀请你加入群聊，点开确认加入");
                    return;
                }
            } catch (Exception ignored) {
            }
        }
        if (!text.contains("message")) return;
        Map<String, Object> ev;
        try {
            ev = Json.obj(text);
        } catch (Exception e) {
            return;
        }
        if (ev == null || !"message".equals(Json.str(ev.get("type"), ""))) return;
        final String convId = Json.str(ev.get("conversation_id"), "");
        final String senderId = Json.str(ev.get("sender_id"), "");
        final long seq = Json.num(ev.get("seq"), 0);
        if (convId.isEmpty()) return;
        // 先记一笔「信号到了」，再谈要不要弹——这是判断「没收到」还是「收到了没弹」的唯一依据
        prefs(this).edit().putLong(K_SIG, System.currentTimeMillis()).apply();
        // 同一个 seq 之前已经弹过（服务端多路广播、或刚重连补拉过）：不要再响第二遍
        if (seq > 0 && seq <= notifiedSeq(this, convId)) {
            prefs(this).edit().putString(K_SIG_NOTE, "seq=" + seq + " 已弹过，不重复响").apply();
            return;
        }
        if (senderId != null && senderId.equals(session.userId)) {
            markNotified(this, convId, seq);
            prefs(this).edit().putString(K_SIG_NOTE, "自己设备发的，不弹").apply();
            return;
        }
        if (convId.equals(ChatActivity.VISIBLE_CONV)) {             // 用户正在看，不打扰
            markNotified(this, convId, seq);
            prefs(this).edit().putString(K_SIG_NOTE, "正看着这个会话，不弹").apply();
            return;
        }
        long now = System.currentTimeMillis();
        markNotified(this, convId, seq);                                  // 先记下水位，再弹
        if (now - lastNotifyAt < 1200) return;                            // 多路推送去重
        lastNotifyAt = now;

        // 先响一声：正文还要额外拉一次、解一次密，移动网络下这几秒不该让用户干等。
        Notifier.peep(this, convId);
        runIo(new Runnable() {
            @Override
            public void run() {
                // 不能给局部变量赋值（匿名类里要求 effectively final），用数组兜
                final String[] pz = {"新消息", "发来一条消息"};
                try {
                    ensureApi();
                    String[] p = PushPreview.resolve(api, session, convId, seq, senderId);
                    pz[0] = p[0];
                    pz[1] = p[1];
                } catch (Exception ignored) {
                }
                Notifier.update(MsgService.this, convId, pz[0], pz[1]);
                prefs(MsgService.this).edit()
                        .putString(K_SIG_NOTE, notifyBlockedReason(MsgService.this))
                        .apply();
                // 刚解出来的这条消息可能带着本机第一次见到的新 epoch 密钥，
                // 边界就在这里：不解锁不上传，解锁了就在后台补一份，别等下次打开 App
                try {
                    unlockQuietly();
                    if (AutoBackup.due()) {
                        AutoBackup.flush(api, session.userId, Crypto.loadOrCreateIdentity());
                    }
                } catch (Exception ignored) {
                }
            }
        });
    }

    private void runIo(Runnable r) {
        Ui.io.execute(r);
    }

    /** 弹完通知回头看一眼系统到底放不放行——不放行的话，App 里啥都正常，就是没声音。 */
    static String notifyBlockedReason(Context c) {
        try {
            android.app.NotificationManager nm = (android.app.NotificationManager)
                    c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return "没有通知服务";
            if (!nm.areNotificationsEnabled()) return "系统通知被关闭，已弹但被拦";
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                android.app.NotificationChannel ch = nm.getNotificationChannel(Notifier.CH_MSG);
                if (ch != null && ch.getImportance() == android.app.NotificationManager.IMPORTANCE_NONE) {
                    return "「新消息」渠道被静音";
                }
            }
            return "已弹";
        } catch (Exception e) {
            return "检查失败：" + e;
        }
    }
}
