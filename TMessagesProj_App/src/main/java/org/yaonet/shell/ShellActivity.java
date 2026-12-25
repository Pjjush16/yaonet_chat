package org.yaonet.shell;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.yaonet.core.Cfg;
import org.yaonet.core.Crypto;
import org.yaonet.core.ImApi;
import org.yaonet.core.Json;
import org.yaonet.core.OneAuth;
import org.yaonet.core.Session;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * YAONET Chat 安卓客户端（M2/M3）。
 *
 * 登录：系统浏览器 + PKCE(S256)，回调走自定义 scheme yaonet-shell://oauth/callback，
 * 全程不用 client_secret（RFC 8252 的原生 App 做法）。
 *
 * 数据：与网页端、桌面端同一套端到端加密协议（ECDH + HKDF-SHA256 + AES-256-GCM），
 * 核心逻辑全在 org.yaonet.core 里，安卓这边只负责界面与生命周期。
 */
public class ShellActivity extends Activity {

    /** ONE 里给这个 OAuth 应用登记的回调。 */
    private static final String REDIRECT = "yaonet-shell://oauth/callback";
    private static final String SP = "yaonet_login";

    private static final int BG = Color.parseColor("#F4F7F5");
    private static final int GREEN = Color.parseColor("#136F4E");
    private static final int GREEN_SOFT = Color.parseColor("#DCF3E8");
    private static final int INK = Color.parseColor("#0F172A");
    private static final int MUTED = Color.parseColor("#6B7A72");

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private Session session;
    private ImApi api;

    private TextView subtitle;
    private TextView action;
    private FrameLayout content;

    private boolean chatOpen;
    private String chatConv;
    private long chatLastSeq;
    private LinearLayout chatList;
    private ScrollView chatScroll;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Cfg.setDir(new File(getFilesDir(), "yaonet"));
        buildShell();
        if (!handleDeepLink(getIntent())) {
            route();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!handleDeepLink(intent)) {
            route();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (chatOpen) {
            ui.postDelayed(pollTask, 1500);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(pollTask);
    }

    // ---------------------------------------------------------------- 骨架

    private void buildShell() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(BG);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(20), dp(18), dp(16), dp(14));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView brand = text("YAONET", 21, GREEN, Typeface.BOLD);
        brand.setLetterSpacing(0.06f);
        subtitle = text("Chat", 12, MUTED, Typeface.NORMAL);
        titles.addView(brand);
        titles.addView(subtitle);
        header.addView(titles, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        action = text("", 13, GREEN, Typeface.BOLD);
        action.setPadding(dp(12), dp(8), dp(12), dp(8));
        action.setOnClickListener(v -> onAction());
        header.addView(action);

        View divider = new View(this);
        divider.setBackgroundColor(Color.parseColor("#E3EAE6"));

        content = new FrameLayout(this);

        page.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        page.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(page);
    }

    private void onAction() {
        if (chatOpen) {
            chatOpen = false;
            ui.removeCallbacks(pollTask);
            showList();
        } else {
            Session.clear();
            session = null;
            api = null;
            showLogin();
        }
    }

    private void route() {
        session = Session.load();
        if (session != null && !session.expired() && !TextUtils.isEmpty(session.accessToken)) {
            showList();
        } else {
            showLogin();
        }
    }

    // ---------------------------------------------------------------- 登录

    private void showLogin() {
        chatOpen = false;
        ui.removeCallbacks(pollTask);
        subtitle.setText("未登录");
        action.setText("");
        action.setVisibility(View.INVISIBLE);
        content.removeAllViews();

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(20), dp(36), dp(20), dp(20));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(22), dp(24), dp(22), dp(24));
        card.setBackground(round(Color.WHITE, 22));

        TextView logo = text("YAONET", 26, GREEN, Typeface.BOLD);
        logo.setLetterSpacing(0.08f);
        card.addView(logo);

        TextView h = text("登录到 YAONET Chat", 18, INK, Typeface.BOLD);
        h.setPadding(0, dp(14), 0, 0);
        card.addView(h);

        TextView d = text("使用你的 YAONET 账号登录。会在系统浏览器里完成授权，App 不接触密码，也不保存任何密钥。",
                13, MUTED, Typeface.NORMAL);
        d.setPadding(0, dp(8), 0, dp(20));
        d.setLineSpacing(dp(3), 1f);
        card.addView(d);

        Button login = new Button(this);
        login.setText("使用 YAONET 账号登录");
        login.setAllCaps(false);
        login.setTextColor(Color.WHITE);
        login.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        login.setTypeface(Typeface.DEFAULT_BOLD);
        login.setBackground(round(GREEN, 14));
        login.setPadding(0, dp(14), 0, dp(14));
        login.setOnClickListener(v -> startLogin());
        card.addView(login, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView note = text("登录后所有消息在设备上端到端加密，服务器只存密文。", 11, MUTED, Typeface.NORMAL);
        note.setPadding(0, dp(14), 0, 0);
        card.addView(note);

        wrap.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        content.addView(wrap);
    }

    private void startLogin() {
        try {
            String verifier = OneAuth.newVerifier();
            String state = OneAuth.newState();
            String challenge = OneAuth.challengeOf(verifier);
            prefs().edit().putString("verifier", verifier).putString("state", state).apply();
            String url = OneAuth.buildAuthorizeUrl(REDIRECT, state, challenge);
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            toast("无法打开浏览器：" + e.getMessage());
        }
    }

    /** 处理 ONE 回来的 code；返回 true 表示这一跳是授权回调。 */
    private boolean handleDeepLink(Intent intent) {
        if (intent == null || intent.getData() == null) return false;
        Uri u = intent.getData();
        if (!"yaonet-shell".equals(u.getScheme())) return false;
        String err = u.getQueryParameter("error");
        String code = u.getQueryParameter("code");
        String state = u.getQueryParameter("state");
        String want = prefs().getString("state", "");
        if (err != null) {
            toast("登录未完成：" + err);
            showLogin();
            return true;
        }
        if (code == null) return true;
        if (!TextUtils.isEmpty(want) && !want.equals(state)) {
            toast("状态校验失败，请重新登录");
            showLogin();
            return true;
        }
        final String verifier = prefs().getString("verifier", "");
        showBusy("正在换取令牌…");
        io.execute(() -> {
            try {
                OneAuth.Result r = OneAuth.exchangeCode(code, verifier, REDIRECT);
                Session s = new Session();
                s.accessToken = r.accessToken;
                s.expiresAt = r.expiresAt;
                Map<String, Object> uu = r.user;
                if (uu != null) {
                    s.userId = Json.str(uu.get("sub"), null);
                    s.username = Json.str(uu.get("preferred_username"), null);
                    s.displayName = Json.str(uu.get("name"), null);
                }
                s.save();
                session = s;
                prefs().edit().remove("verifier").remove("state").apply();
                ui.post(this::showList);
            } catch (Exception e) {
                ui.post(() -> {
                    toast("登录失败：" + e.getMessage());
                    showLogin();
                });
            }
        });
        return true;
    }

    // ---------------------------------------------------------------- 会话列表

    private void showList() {
        chatOpen = false;
        ui.removeCallbacks(pollTask);
        action.setVisibility(View.VISIBLE);
        action.setText("退出登录");
        subtitle.setText(session == null ? "Chat"
                : ("@" + (session.username == null ? "yaonet" : session.username)));
        content.removeAllViews();
        showBusy("正在加载会话…");

        final Session s = session;
        io.execute(() -> {
            try {
                Crypto.Identity dev = Crypto.loadOrCreateIdentity();
                ImApi a = new ImApi(s.accessToken, dev);
                Map<String, Object> me = a.me();
                Map<String, Object> prof = ImApi.asMap(me.get("profile"));
                String nick = Json.str(prof.get("nickname"), null);
                if (nick != null) {
                    session.displayName = nick;
                    session.save();
                }
                a.registerDevice();
                List<Object> convs = a.conversations();
                api = a;
                ui.post(() -> renderList(convs));
            } catch (Exception e) {
                ui.post(() -> {
                    if (String.valueOf(e.getMessage()).contains("401")) {
                        Session.clear();
                        session = null;
                        showLogin();
                    } else {
                        showError("读取会话失败：" + e.getMessage(), this::showList);
                    }
                });
            }
        });
    }

    private void renderList(List<Object> convs) {
        content.removeAllViews();
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(12), dp(16), dp(24));

        if (convs.isEmpty()) {
            TextView empty = text("还没有会话", 14, MUTED, Typeface.NORMAL);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(60), 0, 0);
            box.addView(empty);
        }

        for (Object o : convs) {
            Map<String, Object> c = ImApi.asMap(o);
            final String id = Json.str(c.get("id"), null);
            if (id == null) continue;
            String title = Json.str(c.get("title"), null);
            if (TextUtils.isEmpty(title)) title = "会话";
            long epoch = Json.num(c.get("epoch"), 0);
            String preview = previewOf(id, epoch, c);
            String time = timeOf(Json.num(c.get("last_at"), 0));

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(14), dp(14), dp(14));
            row.setBackground(round(Color.WHITE, 18));

            TextView avatar = text(title.substring(0, 1).toUpperCase(Locale.ROOT), 16, GREEN, Typeface.BOLD);
            avatar.setGravity(Gravity.CENTER);
            avatar.setBackground(round(GREEN_SOFT, 14));
            row.addView(avatar, new LinearLayout.LayoutParams(dp(42), dp(42)));

            LinearLayout mid = new LinearLayout(this);
            mid.setOrientation(LinearLayout.VERTICAL);
            mid.setPadding(dp(12), 0, dp(8), 0);
            TextView t = text(title, 15, INK, Typeface.BOLD);
            TextView p = text(preview, 12, MUTED, Typeface.NORMAL);
            p.setSingleLine(true);
            p.setEllipsize(TextUtils.TruncateAt.END);
            p.setPadding(0, dp(4), 0, 0);
            mid.addView(t);
            mid.addView(p);
            row.addView(mid, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView tm = text(time, 11, MUTED, Typeface.NORMAL);
            row.addView(tm);

            final String rowTitle = title;
            row.setOnClickListener(v -> openChat(id, rowTitle));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(10);
            box.addView(row, lp);
        }

        sv.addView(box);
        content.addView(sv);
    }

    private String previewOf(String convId, long epoch, Map<String, Object> c) {
        try {
            String body = Json.str(c.get("last_body"), null);
            String iv = Json.str(c.get("last_iv"), null);
            long ep = Json.num(c.get("last_epoch"), epoch);
            if (body == null || iv == null || api == null) return "端到端加密会话";
            api.ensureConvKey(convId, ep, api.members(convId));
            String t = api.decryptText(convId, ep, body, iv);
            return t == null ? "端到端加密会话" : t.replace('\n', ' ');
        } catch (Exception e) {
            return "端到端加密会话";
        }
    }

    // ---------------------------------------------------------------- 聊天

    private void openChat(String convId, String title) {
        chatOpen = true;
        chatConv = convId;
        chatLastSeq = 0;
        subtitle.setText(title);
        action.setVisibility(View.VISIBLE);
        action.setText("返回");
        content.removeAllViews();

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        chatScroll = new ScrollView(this);
        chatList = new LinearLayout(this);
        chatList.setOrientation(LinearLayout.VERTICAL);
        chatList.setPadding(dp(14), dp(14), dp(14), dp(14));
        chatScroll.addView(chatList);
        page.addView(chatScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(12), dp(10), dp(12), dp(12));
        bar.setBackgroundColor(BG);

        final EditText input = new EditText(this);
        input.setHint("发消息…");
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        input.setTextColor(INK);
        input.setHintTextColor(MUTED);
        input.setBackground(round(Color.WHITE, 18));
        input.setPadding(dp(14), dp(10), dp(14), dp(10));
        input.setMaxLines(4);
        bar.addView(input, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button send = new Button(this);
        send.setText("发送");
        send.setAllCaps(false);
        send.setTextColor(Color.WHITE);
        send.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        send.setTypeface(Typeface.DEFAULT_BOLD);
        send.setBackground(round(GREEN, 18));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(42));
        slp.leftMargin = dp(8);
        bar.addView(send, slp);

        send.setOnClickListener(v -> {
            final String txt = input.getText().toString().trim();
            if (txt.isEmpty()) return;
            input.setText("");
            hideKeyboard(input);
            io.execute(() -> {
                try {
                    api.sendText(chatConv, 0, txt);
                    ui.post(() -> loadMessages(true));
                } catch (Exception e) {
                    ui.post(() -> toast("发送失败：" + e.getMessage()));
                }
            });
        });

        page.addView(bar);
        content.addView(page);
        loadMessages(true);
    }

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            if (!chatOpen) return;
            loadMessages(false);
            ui.postDelayed(this, 4000);
        }
    };

    private void loadMessages(final boolean reset) {
        final String convId = chatConv;
        final long after = reset ? 0 : chatLastSeq;
        io.execute(() -> {
            try {
                List<Object> msgs = api.messages(convId, after);
                Set<Long> epochs = new LinkedHashSet<>();
                for (Object o : msgs) {
                    epochs.add(Json.num(ImApi.asMap(o).get("epoch"), 0));
                }
                List<Object> memberList = null;
                for (Long ep : epochs) {
                    if (memberList == null) memberList = api.members(convId);
                    api.ensureConvKey(convId, ep, memberList);
                }
                ui.post(() -> renderMessages(msgs, reset));
            } catch (Exception ignored) {
            }
        });
    }

    private void renderMessages(List<Object> msgs, boolean reset) {
        if (reset) {
            chatList.removeAllViews();
            chatLastSeq = 0;
        }
        if (msgs.isEmpty() && reset) {
            TextView empty = text("这里还没有消息，发一条试试", 13, MUTED, Typeface.NORMAL);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(40), 0, 0);
            chatList.addView(empty);
        }
        String myId = session == null ? null : session.userId;
        for (Object o : msgs) {
            Map<String, Object> m = ImApi.asMap(o);
            long seq = Json.num(m.get("seq"), 0);
            if (!reset && seq <= chatLastSeq) continue;
            chatLastSeq = Math.max(chatLastSeq, seq);
            String sender = Json.str(m.get("sender_id"), "");
            long ep = Json.num(m.get("epoch"), 0);
            String body = Json.str(m.get("body"), null);
            String iv = Json.str(m.get("iv"), null);
            String t = body == null ? null : api.decryptText(chatConv, ep, body, iv);
            if (t == null) t = "（这条消息无法解密）";
            boolean mine = myId != null && myId.equals(sender);
            chatList.addView(bubble(t, mine));
        }
        if (!msgs.isEmpty()) {
            ui.postDelayed(() -> {
                if (chatScroll != null) chatScroll.fullScroll(View.FOCUS_DOWN);
            }, 30);
        }
    }

    private View bubble(String body, boolean mine) {
        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(mine ? Gravity.END : Gravity.START);

        TextView b = text(body, 14, mine ? Color.WHITE : INK, Typeface.NORMAL);
        b.setTextIsSelectable(true);
        b.setLineSpacing(dp(3), 1f);
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        b.setBackground(round(mine ? GREEN : Color.WHITE, 16));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        line.addView(b, lp);
        return line;
    }

    // ---------------------------------------------------------------- 小工具

    private void showBusy(String msg) {
        content.removeAllViews();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        TextView t = text(msg, 13, MUTED, Typeface.NORMAL);
        t.setGravity(Gravity.CENTER);
        box.addView(t);
        content.addView(box);
    }

    private void showError(String msg, Runnable retry) {
        content.removeAllViews();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(24), 0, dp(24), 0);
        TextView t = text(msg, 13, MUTED, Typeface.NORMAL);
        t.setGravity(Gravity.CENTER);
        box.addView(t);
        Button again = new Button(this);
        again.setText("重试");
        again.setAllCaps(false);
        again.setTextColor(Color.WHITE);
        again.setBackground(round(GREEN, 14));
        again.setOnClickListener(v -> retry.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(140), dp(44));
        lp.topMargin = dp(16);
        box.addView(again, lp);
        content.addView(box);
    }

    private void hideKeyboard(View v) {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
        } catch (Exception ignored) {
        }
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private TextView text(String s, int sp, int color, int style) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.DEFAULT, style);
        return t;
    }

    private GradientDrawable round(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private String timeOf(long ms) {
        if (ms <= 0) return "";
        long now = System.currentTimeMillis();
        String p = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(ms));
        if (now - ms < 24L * 3600 * 1000) return p;
        return new SimpleDateFormat("MM-dd", Locale.getDefault()).format(new Date(ms));
    }
}
