package org.yaonet.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.yaonet.chat.R;

/**
 * 新消息的系统通知。
 *
 * 一个会话固定占一个通知 id（convId 的哈希），后面来的消息就更新那一条，
 * 不会在通知栏堆成一列 —— 微信也是这样。
 */
final class Notifier {

    static final String CHANNEL = "yaonet-msg";
    private static final int SMALL_ICON = R.drawable.ic_chat;

    private Notifier() {
    }

    static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "新消息", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("有人给你发消息时提醒");
        ch.enableVibration(true);
        ch.setShowBadge(true);
        ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        nm.createNotificationChannel(ch);
    }

    static void show(Context c, String convId, String title, String body) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || convId == null || convId.isEmpty()) return;
        ensureChannel(c);

        Intent i = new Intent(c, ChatActivity.class);
        i.putExtra("conv", convId);
        i.putExtra("title", title);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(c, convId.hashCode(), i, flags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(c, CHANNEL);
        } else {
            b = new Notification.Builder(c);
        }
        b.setSmallIcon(SMALL_ICON)
                .setContentTitle(title == null || title.isEmpty() ? "新消息" : title)
                .setContentText(body == null ? "" : body)
                .setStyle(new Notification.BigTextStyle().bigText(body == null ? "" : body))
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setColor(Ui.ACCENT);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            b.setPriority(Notification.PRIORITY_HIGH);
            b.setDefaults(Notification.DEFAULT_ALL);
        }
        try {
            nm.notify(convId.hashCode(), b.build());
        } catch (Exception ignored) {
        }
    }

    /** 进入那个会话、或者用户把会话读掉之后，把它的通知收回去。 */
    static void clear(Context c, String convId) {
        if (convId == null || convId.isEmpty()) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        try {
            nm.cancel(convId.hashCode());
        } catch (Exception ignored) {
        }
    }
}
