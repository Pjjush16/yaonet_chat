package org.yaonet.app;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

/**
 * 系统那几道「别把我清掉」的闸门：能不能弹通知、能不能忽略电池优化、能不能自启动。
 * 前两个能查；自启动各家藏得深、也没有统一的可读状态，只能带用户到对应页面。
 */
final class Perms {

    static final int REQ_NOTIFY = 9411;

    private Perms() {
    }

    /** 通知是否真的能弹出来。Android 13 起是运行时权限；更早的系统看用户有没有在设置里关掉整应用通知。 */
    static boolean notifyOk(Context c) {
        if (Build.VERSION.SDK_INT >= 33) {
            return c.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    == PackageManager.PERMISSION_GRANTED;
        }
        android.app.NotificationManager nm =
                (android.app.NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        return nm == null || nm.areNotificationsEnabled();
    }

    /** 是否已被排除在电池优化之外（Doze 只放行白名单里的应用联网）。 */
    static boolean batteryOk(Context c) {
        if (Build.VERSION.SDK_INT < 23) return true;
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName());
    }

    /** 「自动跳过」只看这两项：能查的才算数，自启动查不到就不能拿它卡流程。 */
    static boolean coreOk(Context c) {
        return notifyOk(c) && batteryOk(c);
    }

    /** 厂商名：只在提示文案里用，识别不出返回空串。 */
    static String romName() {
        String b = (Build.BRAND + " " + Build.MANUFACTURER).toLowerCase();
        if (b.contains("xiaomi") || b.contains("redmi") || b.contains("poco")) return "小米";
        if (b.contains("honor")) return "荣耀";
        if (b.contains("huawei")) return "华为";
        if (b.contains("oppo") || b.contains("realme")) return "OPPO";
        if (b.contains("vivo") || b.contains("iqoo")) return "vivo";
        if (b.contains("meizu")) return "魅族";
        if (b.contains("samsung")) return "三星";
        return "";
    }

    /** 各家把「自启动管理」放在不同的 Activity 里，没有统一入口；全都不在就退回应用详情页。 */
    static boolean openAutoStart(Context c) {
        String b = (Build.BRAND + " " + Build.MANUFACTURER).toLowerCase();
        String[][] targets;
        if (b.contains("xiaomi") || b.contains("redmi") || b.contains("poco")) {
            targets = new String[][]{
                    {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"}};
        } else if (b.contains("honor")) {
            targets = new String[][]{
                    {"com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
                    {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"}};
        } else if (b.contains("huawei")) {
            targets = new String[][]{
                    {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
                    {"com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"}};
        } else if (b.contains("oppo") || b.contains("realme")) {
            targets = new String[][]{
                    {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
                    {"com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"},
                    {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"}};
        } else if (b.contains("vivo") || b.contains("iqoo")) {
            targets = new String[][]{
                    {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
                    {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"}};
        } else if (b.contains("meizu")) {
            targets = new String[][]{
                    {"com.meizu.safe", "com.meizu.safe.permission.SmartBGActivity"}};
        } else {
            targets = new String[][]{};
        }
        for (String[] t : targets) {
            try {
                Intent i = new Intent();
                i.setComponent(new ComponentName(t[0], t[1]));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(i);
                return true;
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    static void openAppDetail(Context c) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + c.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Exception ignored) {
        }
    }

    /** 只能由 Activity 调用：系统这个弹窗必须挂在一个前台页面上。 */
    static void askIgnoreBattery(Activity a) {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + a.getPackageName()));
            a.startActivity(i);
        } catch (Exception ignored) {
            a.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    static void openNotifySettings(Context c) {
        try {
            Intent i;
            if (Build.VERSION.SDK_INT >= 26) {
                i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                i.putExtra(Settings.EXTRA_APP_PACKAGE, c.getPackageName());
            } else {
                i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                i.setData(Uri.parse("package:" + c.getPackageName()));
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Exception ignored) {
            openAppDetail(c);
        }
    }

    /** 登录前这一页有没有走完（跳过了也算走完）；设置页里可以随时重开。 */
    static boolean introDone(Context c) {
        try {
            return c.getSharedPreferences("intro", Context.MODE_PRIVATE).getBoolean("done", false);
        } catch (Exception e) {
            return false;
        }
    }

    static void setIntroDone(Context c) {
        try {
            c.getSharedPreferences("intro", Context.MODE_PRIVATE).edit().putBoolean("done", true).apply();
        } catch (Exception ignored) {
        }
    }
}
