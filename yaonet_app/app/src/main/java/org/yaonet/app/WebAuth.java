package org.yaonet.app;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Bundle;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 用「浏览器窗口」而不是「浏览器标签页」打开 ONE 授权页。
 *
 * 先说清楚安卓这边的边界：**没有任何 API 能让 App 命令浏览器「开新窗口，别开标签页」**。
 * startActivity(ACTION_VIEW) 之后，是复用当前标签、新建一个标签、还是另起窗口，完全由浏览器自己决定。
 * 想让授权页像从 App 里弹出来的一层窗口、按返回直接回 App、而且不在浏览器里留下一堆标签，
 * 用的是 Chrome Custom Tabs：它本质还是 ACTION_VIEW，只是多带一组 CustomTabsService 的 extras。
 * 支持这套协议的浏览器（Chrome / Edge / Brave / 三星 / Via…）会用「叠在 App 之上的窗口」来渲染，
 * 不支持的直接忽略 extras，退化成现在的普通标签页 —— 不会更差，所以无脑先试。
 *
 * 另一个原因（比观感更重要）：RFC 8252《OAuth 2.0 for Native Apps》要求原生 App
 * **必须**用外部用户代理（external user-agent），并明确推荐 in-app browser tab，也就是这个东西；
 * 拿 WebView 去装授权页是被禁止的，Google / 微软这类 IdP 会直接返回 disallowed_useragent。
 * 外部用户代理还共享系统浏览器的登录态和密码管理器，用户不用重登一遍。
 */
final class WebAuth {

    /** 浏览器为支持 Custom Tabs 而声明的 Service action。 */
    private static final String ACTION_CUSTOM_TABS = "android.support.customtabs.action.CustomTabsService";

    /** 优先选这几个：它们对 Custom Tabs 的实现最完整。 */
    private static final List<String> PREFERRED = Arrays.asList(
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.microsoft.emmx",
            "org.mozilla.firefox",
            "com.brave.browser",
            "com.sec.android.app.sbrowser",
            "com.android.browser",
            "mark.via.gp");

    private WebAuth() {
    }

    /** 找出一个真的支持 Custom Tabs 的浏览器包名；都没有就返回 null。 */
    static String provider(Context c) {
        PackageManager pm = c.getPackageManager();
        Intent svc = new Intent(ACTION_CUSTOM_TABS);
        List<ResolveInfo> found;
        try {
            // CustomTabsService 是 service，不是 activity
            found = pm.queryIntentServices(svc, 0);
        } catch (Exception e) {
            return null;
        }
        if (found == null || found.isEmpty()) return null;

        List<String> names = new ArrayList<String>();
        for (ResolveInfo ri : found) {
            if (ri != null && ri.serviceInfo != null && ri.serviceInfo.packageName != null) {
                names.add(ri.serviceInfo.packageName);
            }
        }
        for (String want : PREFERRED) {
            if (names.contains(want)) return want;
        }
        return names.isEmpty() ? null : names.get(0);
    }

    /**
     * 在浏览器窗口里打开 uri。返回 true 表示用上了 Custom Tabs（窗口叠层），
     * false 表示退回了普通浏览器（就是标签页）。
     */
    static boolean open(Context c, Uri uri) {
        String pkg = provider(c);

        Intent i = new Intent(Intent.ACTION_VIEW, uri);
        i.addCategory(Intent.CATEGORY_BROWSABLE);

        if (pkg != null) {
            Bundle b = new Bundle();
            // 没有 CustomTabsSession 就传 null binder —— 这是官方示例里的做法，
            // 浏览器据此判断「这是 Custom Tab 请求」并走窗口形态。
            b.putBinder("android.support.customtabs.extra.SESSION", null);
            i.putExtras(b);
            i.putExtra("android.support.customtabs.extra.EXTRA_ENABLE_INSTANT_APPS", true);
            // 顶栏染成 YAONET 的深绿，和 App 里对得上，不像「跳进了别人的浏览器」
            i.putExtra("android.support.customtabs.extra.TOOLBAR_COLOR", 0xFF24493C);
            i.putExtra("android.support.customtabs.extra.TITLE_VISIBILITY", 0);
            // 地址栏一定要留着：授权页得让用户看清确实是 one 那个域名，这是防钓鱼的一环
            i.putExtra("android.support.customtabs.extra.ENABLE_URLBAR_HIDING", false);
            // 1 = 不放分享按钮（登录页没有分享的意义，少一个能误触的东西）
            i.putExtra("androidx.browser.customtabs.extra.SHARE_STATE", 1);
            i.setPackage(pkg);
        }

        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            c.startActivity(i);
            return pkg != null;
        } catch (Exception e) {
            // 选中的浏览器被禁用了之类：退回系统默认浏览器，别让用户卡在登录页
            Intent plain = new Intent(Intent.ACTION_VIEW, uri);
            plain.addCategory(Intent.CATEGORY_BROWSABLE);
            plain.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                c.startActivity(plain);
            } catch (Exception e2) {
                return false;
            }
            return false;
        }
    }
}
