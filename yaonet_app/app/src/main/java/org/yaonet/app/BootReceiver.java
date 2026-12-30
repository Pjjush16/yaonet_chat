package org.yaonet.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机自启：手机重启之后，没有任何进程会替我们把前台服务拉起来，
 * 连接就一直空着，直到用户自己点开 App。这里接住开机广播补上这一步。
 * 用户关掉「后台保持连接」时不启动——开关是用户的，不能替他改。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context c, Intent intent) {
        String a = intent == null ? "" : String.valueOf(intent.getAction());
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(a)) {
            return;
        }
        if (!MsgService.isEnabled(c)) return;
        MsgService.start(c);
    }
}
