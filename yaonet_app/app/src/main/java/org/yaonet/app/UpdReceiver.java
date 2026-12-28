package org.yaonet.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

/**
 * 分片安装的回执：PackageInstaller 把状态塞在广播里。
 * 关键只有一条——STATUS_PENDING_USER_ACTION 时必须替系统把确认界面拉起来，
 * 否则用户会卡在「正在安装」不动（后台启动 Activity 的限制不含这一种，系统给的 Intent 允许）。
 */
public class UpdReceiver extends BroadcastReceiver {
    /** 自己定的动作名：PendingIntent 是我们递给系统的，收回执时不依赖系统常量是否存在。 */
    static final String ACTION = "org.yaonet.app.INSTALL_COMMIT";

    @Override
    public void onReceive(Context c, Intent i) {
        if (i == null || !ACTION.equals(i.getAction())) return;
        int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, Integer.MIN_VALUE);
        if (st != PackageInstaller.STATUS_PENDING_USER_ACTION) return;
        try {
            Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(confirm);
            }
        } catch (Exception ignored) {
        }
    }
}
