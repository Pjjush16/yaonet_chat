package org.yaonet.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.yaonet.chat.R;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 全 App 只有一条通知（固定 id），它同时是「后台连接还活着」的凭证。
 *
 * 两种状态：
 * - 空闲：低优先级频道，静音、不亮屏、不建角标，文案「正在后台监听」
 * - 有消息：高优先级频道，响铃震动，文案换成「发送者 + 正文」
 *
 * 两个状态用不同 channel，是因为 Android 的 channel 重要级创建后改不了，
 * 只能在每次 notify 时指定 —— 同一个 id 换 channel 是允许的，所以看起来
 * 就是同一条通知在换内容。
 */
final class Notifier {

    /** 空闲态 / 前台服务：静音，占通知栏最底一行。 */
    static final String CH_BG = "yaonet-bg";
    /** 有消息：响铃震动。 */
    static final String CH_MSG = "yaonet-msg";
    /**
     * 来电：最高优先级 + 全屏意图，锁屏也能看到是谁打来的。
     *
     * 带 -v2 后缀是因为 channel 的重要性、铃声、震动在创建之后改不了：
     * 老用户手机上早就建过 yaonet-call，沿用同一个 id 会让新配置永远不生效。
     */
    static final String CH_CALL = "yaonet-call-v2";
    /** 上一版留下的来电频道，建新的之后要删掉，别在设置里留两条。 */
    static final String CH_CALL_OLD = "yaonet-call";
    /** 来电那条是独立的一条，不能和常驻通知抢同一个 id。 */
    static final int ID_CALL = 1002;

    /** 前台服务那条（「正在后台监听」）。只给它自己用。 */
    static final int ID = 1001;
    /** 消息通知的号段：每个会话一个独立 id，不然会互相顶掉、还顶掉前台服务那条。 */
    static final int ID_MSG_BASE = 2000;
    /** 不属于任何会话的临时通知（群邀请等）。 */
    static final int ID_MISC = 1990;
    /** 新设备请求密钥。以前它也占 1001，会把消息和前台通知一起顶掉。 */
    static final int ID_PAIR = 1991;

    private static int convId(String convId) {
        if (convId == null || convId.isEmpty()) return ID_MISC;
        return ID_MSG_BASE + (Math.abs(convId.hashCode()) % 1000);
    }

    private static final int SMALL_ICON = R.drawable.ic_chat;

    private Notifier() {
    }

    static void ensureChannels(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        if (nm.getNotificationChannel(CH_BG) == null) {
            NotificationChannel bg = new NotificationChannel(CH_BG, "后台连接", NotificationManager.IMPORTANCE_LOW);
            bg.setDescription("保持在线，才能及时收到新消息");
            bg.setShowBadge(false);
            bg.enableVibration(false);
            bg.enableLights(false);
            bg.setSound(null, null);
            bg.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
            nm.createNotificationChannel(bg);
        }
        if (nm.getNotificationChannel(CH_CALL) == null) {
            NotificationChannel call = new NotificationChannel(CH_CALL, "来电", NotificationManager.IMPORTANCE_HIGH);
            call.setDescription("有人给你打语音或视频电话");
            call.enableVibration(true);
            call.setVibrationPattern(new long[]{0, 900, 600, 900, 600, 900, 600, 900});
            call.setShowBadge(true);
            call.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            try {
                call.setSound(android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE),
                        new android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build());
            } catch (Throwable ignored) {
            }
            try {
                call.setBypassDnd(true);
            } catch (Throwable ignored) {
            }
            nm.createNotificationChannel(call);
        }
        try {
            if (nm.getNotificationChannel(CH_CALL_OLD) != null) nm.deleteNotificationChannel(CH_CALL_OLD);
        } catch (Throwable ignored) {
        }
        if (nm.getNotificationChannel(CH_MSG) == null) {
            NotificationChannel msg = new NotificationChannel(CH_MSG, "新消息", NotificationManager.IMPORTANCE_HIGH);
            msg.setDescription("有人给你发消息时提醒");
            msg.enableVibration(true);
            msg.setShowBadge(true);
            msg.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
            nm.createNotificationChannel(msg);
        }
    }

    /** 来电：独立一条，点了直接进通话界面。 */
    static void incomingCall(Context c, String name, String media) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        ensureChannels(c);
        boolean video = "video".equals(media);
        Intent i = new Intent(c, CallActivity.class);
        i.putExtra("mode", "in");
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(c, 77, i, flags);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(c, CH_CALL);
        } else {
            b = new Notification.Builder(c);
        }
        String title = (name == null || name.isEmpty() ? "有人" : name) + (video ? " 邀请视频通话" : " 邀请语音通话");
        b.setSmallIcon(SMALL_ICON)
                .setContentTitle(title)
                .setContentText("点一下接听")
                .setCategory(Notification.CATEGORY_CALL)
                .setColor(Ui.ACCENT)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setOngoing(true)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setPriority(Notification.PRIORITY_MAX)
                .setDefaults(Notification.DEFAULT_ALL);
        // 全屏意图：锁屏/熄屏时直接把通话界面顶上来。
        // Android 14 起这个权限可能被系统关掉（用户可在设置里关），关掉时只走横幅，不能白等。
        boolean fsOk = true;
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                Object v = NotificationManager.class.getMethod("canUseFullScreenIntent").invoke(nm);
                fsOk = !(v instanceof Boolean) || (Boolean) v;
            } catch (Throwable ignored) {
                // 反射失败就当可用，让系统自己决定
            }
        }
        if (fsOk) {
            try {
                b.setFullScreenIntent(pi, true);
            } catch (Throwable ignored) {
            }
        }
        try {
            nm.notify(ID_CALL, b.build());
        } catch (Exception ignored) {
        }
    }

    static void cancelCall(Context c) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(ID_CALL);
        } catch (Exception ignored) {
        }
    }

    static Notification idleNotification(Context c) {
        return idleNotification(c, null);
    }

    /**
     * 别写「当前没有新消息」：这条常驻通知是后台服务活着的凭证，它并不知道有没有新消息，
     * 一旦真有消息弹在旁边，就变成「没有新消息 + 三条新消息」自相矛盾。
     * sub 非空时用它（断开时把原因直接写到通知栏，不用开 App 才看得到）。
     */
    static Notification idleNotification(Context c, String sub) {
        String text = (sub == null || sub.isEmpty()) ? "正在后台监听" : sub;
        return build(c, CH_BG, "YAONET", text, null, false, true);
    }

    /** 空闲态：没消息，或者用户已经进会话看了。 */
    static void idle(Context c) {
        idle(c, null);
    }

    /** sub 非空时把它当副标题：长连接断了就把原因摆到通知栏上。 */
    static void idle(Context c, String sub) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        ensureChannels(c);
        try {
            nm.notify(ID, idleNotification(c, sub));
        } catch (Exception ignored) {
        }
    }

    /** 有消息：一个会话一条独立通知（微信也是这么分的）。 */
    static void message(Context c, String convId, String title, String body) {
        // 聊天信息页里给这个会话开了「消息免打扰」就不弹，消息本身照常收发
        String mv = LocalStore.get(c).getKv("mute:" + convId);
        if (mv != null && !mv.isEmpty()) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        ensureChannels(c);
        // 同一个会话连发几条：同一条通知里把它们摞起来，而不是后一条把前一条顶掉。
        // 屏幕上只看到最后一条，前面几条就白响了——这也是「三条只弹一条」的由来。
        String key = (convId == null || convId.isEmpty()) ? "_misc" : convId;
        List<String> lines = RECENT.get(key);
        if (lines == null) {
            lines = new ArrayList<>();
            RECENT.put(key, lines);
        }
        if (body != null && !body.isEmpty()) lines.add(body);
        while (lines.size() > 5) lines.remove(0);
        try {
            nm.notify(convId(convId), buildStyled(c, CH_MSG, title, null, convId, true, false, lines, false));
        } catch (Exception ignored) {
        }
    }

    /**
     * 收到推送先响一声，不等解密。
     * 正文要靠一次额外的拉取 + 解密才能出来，移动网络下这一步可能好几秒；
     * 让用户先知道「有人找你」，比等正文凑齐再一起弹要快得多。
     */
    static void peep(Context c, String convId) {
        String mv = LocalStore.get(c).getKv("mute:" + convId);
        if (mv != null && !mv.isEmpty()) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        ensureChannels(c);
        try {
            nm.notify(convId(convId),
                    buildStyled(c, CH_MSG, null, "新消息", convId, true, false, null, false));
        } catch (Exception ignored) {
        }
    }

    /** 正文解出来了：更新同一条通知，但不再响第二声。 */
    static void update(Context c, String convId, String title, String body) {
        String mv = LocalStore.get(c).getKv("mute:" + convId);
        if (mv != null && !mv.isEmpty()) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        ensureChannels(c);
        String key = (convId == null || convId.isEmpty()) ? "_misc" : convId;
        List<String> lines = RECENT.get(key);
        if (lines == null) {
            lines = new ArrayList<>();
            RECENT.put(key, lines);
        }
        if (body != null && !body.isEmpty()) lines.add(body);
        while (lines.size() > 5) lines.remove(0);
        try {
            nm.notify(convId(convId),
                    buildStyled(c, CH_MSG, title, null, convId, true, false, lines, true));
        } catch (Exception ignored) {
        }
    }

    /** 每个会话最近几条消息，只活在内存里（进程重启就清，不影响已弹出的通知）。 */
    private static final Map<String, List<String>> RECENT = new HashMap<>();

    /** 进了这个会话：它那条通知就该消失（微信划开就清了）。 */
    static void clearConv(Context c, String convId) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        RECENT.remove(convId == null ? "_misc" : convId);
        if (nm == null) return;
        try {
            nm.cancel(convId(convId));
        } catch (Exception ignored) {
        }
    }

    /** 别的设备在请求接收密钥：点开就能确认。 */
    static void pairRequest(Context c, String pairId, String who) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        ensureChannels(c);
        Intent i = new Intent(c, MainActivity.class);
        i.putExtra("pair", pairId);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(c, pairId.hashCode(), i, flags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(c, CH_MSG);
        } else {
            b = new Notification.Builder(c);
        }
        String text = (who == null || who.isEmpty() ? "一台新设备" : who) + " 想接收这台的聊天密钥，点开确认";
        b.setSmallIcon(SMALL_ICON)
                .setContentTitle("新设备请求接收密钥")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setColor(Ui.ACCENT)
                .setContentIntent(pi)
                .setOngoing(true)
                .setAutoCancel(false);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            b.setPriority(Notification.PRIORITY_HIGH);
            b.setDefaults(Notification.DEFAULT_ALL);
        }
        try {
            nm.notify(ID_PAIR, b.build());
        } catch (Exception ignored) {
        }
    }

    /** 用户关掉后台连接：通知整条撤掉。 */
    static void cancel(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        try {
            nm.cancel(ID);
        } catch (Exception ignored) {
        }
    }

    private static Notification build(Context c, String channel, String title, String text,
                                      String convId, boolean alert, boolean ongoing) {
        return buildStyled(c, channel, title, text, convId, alert, ongoing, null, !alert);
    }

    /** lines 不为 null 时折成多行：同一会话连发几条，展开能看到每一条，而不是只剩最后一条。 */
    private static Notification buildStyled(Context c, String channel, String title, String text,
                                            String convId, boolean alert, boolean ongoing,
                                            List<String> lines, boolean onlyOnce) {
        String headline = text;
        if (lines != null && !lines.isEmpty()) {
            headline = lines.size() == 1 ? lines.get(0) : (lines.size() + " 条新消息");
        }
        Notification.Style style;
        if (lines != null && lines.size() > 1) {
            Notification.InboxStyle in = new Notification.InboxStyle();
            in.setBigContentTitle(title == null || title.isEmpty() ? "YAONET" : title);
            for (String s : lines) in.addLine(s);
            in.setSummaryText(lines.size() + " 条新消息");
            style = in;
        } else {
            style = new Notification.BigTextStyle().bigText(headline == null ? "" : headline);
        }
        boolean toChat = convId != null && !convId.isEmpty();
        Intent i = toChat ? new Intent(c, ChatActivity.class) : new Intent(c, MainActivity.class);
        if (toChat) {
            i.putExtra("conv", convId);
            i.putExtra("title", title);
        }
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(c, toChat ? convId.hashCode() : 0, i, flags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(c, channel);
        } else {
            b = new Notification.Builder(c);
        }
        b.setSmallIcon(SMALL_ICON)
                .setContentTitle(title == null || title.isEmpty() ? "YAONET" : title)
                .setContentText(headline == null ? "" : headline)
                .setStyle(style)
                .setColor(Ui.ACCENT)
                .setContentIntent(pi)
                // 前台服务那条必须常驻（它是服务合法性的凭证）；消息通知要能被划掉
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
                .setOnlyAlertOnce(onlyOnce);
        if (!alert) {
            b.setPriority(Notification.PRIORITY_LOW);
            // Notification.Builder 没有 setSilent（那是 Compat 版的方法）：
            // 静音靠关掉声音和震动，channel 本身也已建成无声的
            b.setSound(null);
            b.setVibrate(null);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                b.setVisibility(Notification.VISIBILITY_SECRET);
            }
        } else {
            b.setPriority(Notification.PRIORITY_HIGH);
            // 高优先级频道本身有声，但部分 ROM 只在显式给了 defaults 才震动/亮屏
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                b.setDefaults(Notification.DEFAULT_ALL);
            } else {
                b.setDefaults(Notification.DEFAULT_SOUND | Notification.DEFAULT_VIBRATE);
            }
            b.setCategory(Notification.CATEGORY_MESSAGE);
            b.setGroup("yaonet-msg");
        }
        return b.build();
    }
}
