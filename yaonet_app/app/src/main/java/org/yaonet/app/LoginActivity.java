package org.yaonet.app;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.yaonet.core.Json;
import org.yaonet.core.OneAuth;
import org.yaonet.core.Session;

import java.util.Map;

/**
 * 首屏：没登录就一张登录卡，点按钮跳系统浏览器做 PKCE 授权；
 * 浏览器回跳 yaonet-shell://oauth/callback 时由同一个 Activity 接住 code。
 */
public class LoginActivity extends Activity {

    static final String REDIRECT = "yaonet-shell://oauth/callback";

    private SharedPreferences prefs;
    private TextView hint;
    private TextView button;
    private boolean busy;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("login", MODE_PRIVATE);
        Ui.statusBar(this, Ui.BG, true);

        Session s = Session.load();
        if (s != null && !s.expired()) {
            startActivity(new Intent(this, MainActivity.class));
            finish();
            return;
        }
        buildUi();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null && intent.getData() != null) handleCallback(intent.getData());
    }

    private void buildUi() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);
        root.setGravity(Gravity.CENTER);
        root.setPadding(Ui.dp(this, 28), 0, Ui.dp(this, 28), 0);

        // 照 web 的 .login .logo：`YAONET <em>CHAT</em>`，30/800、CHAT 用品牌绿
        LinearLayout brandRow = Ui.row(this);
        brandRow.setGravity(Gravity.CENTER);
        TextView y = Ui.text(this, "YAONET", 30, Ui.TEXT, Ui.W800);   // 网页 .login .logo：800 / 30
        y.setLetterSpacing(-0.03f);
        brandRow.addView(y);
        TextView c = Ui.text(this, "CHAT", 30, Ui.ACCENT, Ui.W800);
        c.setLetterSpacing(-0.03f);
        c.setPadding(Ui.dp(this, 7), 0, 0, 0);
        brandRow.addView(c);
        root.addView(brandRow);

        root.addView(Ui.space(this, Ui.dp(this, 10)));

        TextView sub = Ui.text(this, "消息在手机里加密，服务器只存密文。\n用 YAONET 账号登录即可开始。", 14, Ui.SUB, Typeface.NORMAL);
        sub.setGravity(Gravity.CENTER);
        sub.setLineSpacing(Ui.dp(this, 4), 1.1f);
        root.addView(sub);

        root.addView(Ui.space(this, Ui.dp(this, 22)));

        // .cta：padding 13/26、圆角 16、品牌绿底
        button = Ui.text(this, "用 YAONET 账号登录", 16, 0xFFFFFFFF, Typeface.BOLD);
        button.setGravity(Gravity.CENTER);
        button.setBackground(Ui.round(Ui.ACCENT, 16, this));
        button.setPadding(Ui.dp(this, 26), Ui.dp(this, 13), Ui.dp(this, 26), Ui.dp(this, 13));
        button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startLogin();
            }
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = Ui.dp(this, 4);
        root.addView(button, blp);

        root.addView(Ui.space(this, Ui.dp(this, 18)));

        hint = Ui.text(this, "在浏览器里授权，App 不接触你的密码", 12.5f, Ui.SUB, Typeface.NORMAL);
        hint.setGravity(Gravity.CENTER);
        root.addView(hint);

        setContentView(root);
    }

    private void startLogin() {
        if (busy) return;
        try {
            String verifier = OneAuth.newVerifier();
            String state = OneAuth.newState();
            String challenge = OneAuth.challengeOf(verifier);
            prefs.edit().putString("verifier", verifier).putString("state", state)
                    .putLong("at", System.currentTimeMillis()).apply();

            // 走 Custom Tabs：浏览器把授权页当作「叠在 App 上的一层窗口」打开，
            // 按返回就回 App，不在浏览器里留标签页。没有支持的浏览器时自动退回普通打开。
            boolean window = WebAuth.open(this, Uri.parse(
                    OneAuth.buildAuthorizeUrl(REDIRECT, state, challenge)));
            if (hint != null) {
                hint.setText(window ? "浏览器窗口已打开，授权完会自动跳回来"
                        : "已用默认浏览器打开，授权完会自动跳回来");
            }
        } catch (Exception e) {
            Toast.makeText(this, "打不开登录页：" + e, Toast.LENGTH_LONG).show();
        }
    }

    private void handleCallback(Uri uri) {
        final String code = uri.getQueryParameter("code");
        final String state = uri.getQueryParameter("state");
        String err = uri.getQueryParameter("error");
        if (err != null) {
            Toast.makeText(this, "授权被取消：" + err, Toast.LENGTH_LONG).show();
            return;
        }
        String savedState = prefs.getString("state", null);
        String verifier = prefs.getString("verifier", null);
        if (code == null || verifier == null) {
            Toast.makeText(this, "回跳参数不完整", Toast.LENGTH_LONG).show();
            return;
        }
        if (savedState != null && !savedState.equals(state)) {
            Toast.makeText(this, "state 不一致，已中止", Toast.LENGTH_LONG).show();
            return;
        }
        busy = true;
        if (hint != null) hint.setText("正在换取登录状态…");
        if (button != null) button.setEnabled(false);

        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    OneAuth.Result r = OneAuth.exchangeCode(code, verifier, REDIRECT);
                    // ONE 的 access_token 只活十几分钟，拿它当登录态会隔一会儿就被踢回登录页。
                    // 先换成本服务的 30 天会话票；换不到（网络抽风）才退回旧的做法。
                    String bearer = r.accessToken;
                    long expAt = r.expiresAt;
                    try {
                        org.yaonet.core.NativeSession.Result ns =
                                org.yaonet.core.NativeSession.exchange(r.accessToken);
                        bearer = ns.sid;
                        if (ns.expiresAt > 0) expAt = ns.expiresAt;
                    } catch (Exception ignored) {
                    }
                    Session s = new Session();
                    s.accessToken = bearer;
                    s.expiresAt = expAt;
                    Map<String, Object> u = r.user;
                    s.userId = Json.str(u.get("sub"), Json.str(u.get("id"), null));
                    s.username = Json.str(u.get("preferred_username"), Json.str(u.get("username"), null));
                    s.displayName = Json.str(u.get("name"), Json.str(u.get("nickname"), s.username));
                    s.save();
                    prefs.edit().remove("verifier").remove("state").apply();
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            startActivity(new Intent(LoginActivity.this, MainActivity.class));
                            finish();
                        }
                    });
                } catch (final Exception e) {
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            busy = false;
                            if (button != null) button.setEnabled(true);
                            if (hint != null) hint.setText("登录失败，可以再试一次");
                            Toast.makeText(LoginActivity.this, "登录失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        });
    }
}
