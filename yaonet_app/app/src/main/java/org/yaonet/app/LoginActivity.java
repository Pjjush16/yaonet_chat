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
        Ui.statusBar(this, 0xFFFFFFFF, true);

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

        // 标识块：深绿圆角方块 + 白色 Y
        LinearLayout mark = Ui.column(this);
        mark.setGravity(Gravity.CENTER);
        mark.setBackground(Ui.round(Ui.ACCENT, 24, this));
        TextView y = Ui.text(this, "Y", 40, 0xFFFFFFFF, Typeface.BOLD);
        y.setGravity(Gravity.CENTER);
        mark.addView(y, new LinearLayout.LayoutParams(Ui.dp(this, 88), Ui.dp(this, 88)));
        root.addView(mark, new LinearLayout.LayoutParams(Ui.dp(this, 88), Ui.dp(this, 88)));

        root.addView(Ui.space(this, Ui.dp(this, 26)));

        TextView brand = Ui.text(this, "YAONET", 30, Ui.TEXT, Typeface.BOLD);
        brand.setLetterSpacing(0.14f);
        brand.setGravity(Gravity.CENTER);
        root.addView(brand);

        root.addView(Ui.space(this, Ui.dp(this, 8)));

        TextView sub = Ui.text(this, "统一账号 · 端到端加密聊天", 14, Ui.SUB, Typeface.NORMAL);
        sub.setGravity(Gravity.CENTER);
        root.addView(sub);

        root.addView(Ui.space(this, Ui.dp(this, 40)));

        button = Ui.text(this, "用 YAONET 账号登录", 16, 0xFFFFFFFF, Typeface.BOLD);
        button.setGravity(Gravity.CENTER);
        button.setBackground(Ui.round(Ui.ACCENT, 26, this));
        button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startLogin();
            }
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 52));
        blp.leftMargin = Ui.dp(this, 4);
        blp.rightMargin = Ui.dp(this, 4);
        root.addView(button, blp);

        root.addView(Ui.space(this, Ui.dp(this, 18)));

        hint = Ui.text(this, "会跳到系统浏览器授权，App 不接触你的密码", 12, Ui.SUB, Typeface.NORMAL);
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

            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(
                    OneAuth.buildAuthorizeUrl(REDIRECT, state, challenge)));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            if (hint != null) hint.setText("已打开浏览器，授权完会自动跳回来");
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
                    Session s = new Session();
                    s.accessToken = r.accessToken;
                    s.expiresAt = r.expiresAt;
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
