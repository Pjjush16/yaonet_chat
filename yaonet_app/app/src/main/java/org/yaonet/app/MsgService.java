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
 * 通知只有一条（固定 id）：没消息时「当前没有新消息」，来消息就改成
 * 「发送者 + 正文」，点进会话再变回空闲态。
 */
public class MsgService extends Service {

    static final String ACTION_START = "org.yaonet.app.action.BG_START";
    static final String ACTION_STOP = "org.yaonet.app.action.BG_STOP";

    private static final String PREFS = "yaonet_prefs";
    private static final String KEY_BG = "bg_conn";

    /** 界面是否可见：可见就让界面自己连，服务让位。 */
    private static volatile boolean uiVisible = false;
    private static volatile MsgService instance;

    private Session session;
    private ImApi api;
    private Ws ws;
    private volatile boolean stopped = false;
    private long lastNotifyAt = 0;

    // ---------------- 对外入口 ----------------

    static boolean isEnabled(Context c) {
        return prefs(c).getBoolean(KEY_BG, true);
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
        syncNow();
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
        if (ws == null) openWs();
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
                }

                @Override
                public void onText(String text) {
                    handleSignal(text);
                }

                @Override
                public void onClosed(String reason) {
                    ws = null;
                    if (stopped || uiVisible) return;
                    Ui.ui.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            syncNow();
                        }
                    }, 5000);
                }
            });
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
        if (senderId != null && senderId.equals(session.userId)) return;  // 自己在别的设备发的
        if (convId.equals(ChatActivity.VISIBLE_CONV)) return;             // 用户正在看，不打扰
        long now = System.currentTimeMillis();
        if (now - lastNotifyAt < 1200) return;                            // 多路推送去重
        lastNotifyAt = now;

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
                Notifier.message(MsgService.this, convId, pz[0], pz[1]);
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
}
