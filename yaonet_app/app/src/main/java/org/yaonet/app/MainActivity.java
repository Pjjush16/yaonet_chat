package org.yaonet.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.yaonet.core.Crypto;
import org.yaonet.core.Http;
import org.yaonet.core.KeyBackup;
import org.yaonet.core.ImApi;
import org.yaonet.core.Json;
import org.yaonet.core.AutoBackup;
import org.yaonet.core.SecretBox;
import org.yaonet.core.Session;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.crypto.spec.SecretKeySpec;

/**
 * 会话列表页：结构照 web/index.html 复刻 ——
 * 顶栏（YAONET 双色字 + 右侧新建）、会话列表、底部 dock（聊天 / 联系人 / 我）。
 */
public class MainActivity extends Activity {

    private static final int TAB_CHAT = 0, TAB_PEOPLE = 1, TAB_ME = 2;

    private Session session;
    private Crypto.Identity identity;
    private ImApi api;

    private FrameLayout content;
    private LinearLayout chatPane, peoplePane, mePane;
    private LinearLayout listBox, resultBox;
    private TextView stateText;
    private EditText query;
    private TextView frBadge;
    /** 好友 id 集合：添加朋友时用来提示「已是好友」，不用再跑一次接口。 */
    private Set<String> friendIds = new LinkedHashSet<>();

    // 添加朋友弹层的状态（弹层每次重建，这些引用跟着换）
    private Ui.Sheet addSheet;
    private LinearLayout addSearchWrap, addForm, addResults, addTagsRow;
    private TextView addSwitch, addPeerName, addPeerUser;
    private EditText addQuery, addGreeting, addRemark, addTagInput;
    private Ui.AvatarView addPeerAvatar;
    private Map<String, Object> addPeer;
    private final List<String> addTags = new ArrayList<>();

    // 联系人设置（备注 / 标签 / 删除）
    private String editUid = "";
    private final List<String> editTags = new ArrayList<>();
    private LinearLayout editTagsRow;
    private LinearLayout dock;
    private LinearLayout meBody;
    private TextView dockBadge;
    private String myAvatar = "";
    /** 只在进程内保存：主密码绝不落盘。有它才能自动续备份。 */
    private static String MASTER_SECRET = null;
    private static long LAST_BACKUP_AT = 0;
    /** 当前前台实例。会话页要续备份时通过它转一手，不用把 api/session 也搬成静态。 */
    private static MainActivity CURRENT = null;
    /** 本机是否已记住主密码的缓存，避免每次渲染都查一次系统密钥库。 */
    private static Boolean KEEP_READY = null;
    /** 新设备第一道门：盖住整个界面，不选完不让用。 */
    private View identityOverlay = null;
    private View[] dockViews = new View[3];
    private Ws hubWs;
    private long lastReloadAt = 0;
    private int tab = TAB_CHAT;

    // 左上角品牌位的「加载中 → YAONET」转场
    private LocalStore store;

    // ---- 自更新：dock 下方那条绿色横条 ----
    private FrameLayout updateBar;
    private TextView updateText;
    private View updateProg;
    /** latest.json 原文：点「下载」时按它挑地址（ABI 单包或分片都在这份里）。 */
    private Map<String, Object> updMeta;
    private String updVer = "";
    private String updUrl = "";
    private long updSize = 0;
    /** 上一次版本请求还没回来：避免连续 onResume 叠着发。 */
    private boolean updChecking = false;

    private FrameLayout brandSlot;
    private TextView brandLoading;
    private LinearLayout brandView;
    private android.animation.ObjectAnimator brandBreath;
    private boolean brandReady = false;
    /** 首屏要等两件事：会话列表画出来、自己的资料拿到。任何一个先到都不切。 */
    private int brandPending = 2;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.statusBar(this, Ui.CARD, true);
        session = Session.load();
        if (session == null) {
            startActivity(new Intent(this, LoginActivity.class));
            finish();
            return;
        }
        store = LocalStore.get(this);
        buildUi();
        CURRENT = this;
        primeFromCache();
        // 兜底：网络一直不回也不能永远停在「加载中」
        Ui.ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                revealBrand();
            }
        }, 6000);
        unlockRemembered();
        handlePairIntent(getIntent());
        requireIdentity();
        upgradeSession();
        // 拉起后台连接服务：它的常驻通知就是「当前没有新消息」那条
        MsgService.start(this);
    }

    /**
     * 老版本把 ONE 的短效 access_token 当登录态存着，十几分钟就被踢回登录页。
     * 升级后只要手上那张票还没过期，就静默换一张 30 天的，用户不必再登一次。
     * 已经过期的救不回来——那种情况只能重新登录。
     */
    private void upgradeSession() {
        if (session == null || session.accessToken == null || session.accessToken.isEmpty()) return;
        long left = session.expiresAt - System.currentTimeMillis() / 1000;
        if (left <= 0 || left > 86400) return;   // 已经是长期票，或者早就过期了
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    org.yaonet.core.NativeSession.Result ns =
                            org.yaonet.core.NativeSession.exchange(session.accessToken);
                    if (ns.sid != null && !ns.sid.equals(session.accessToken)) {
                        session.accessToken = ns.sid;
                        if (ns.expiresAt > 0) session.expiresAt = ns.expiresAt;
                        session.save();
                    }
                } catch (Exception ignored) {
                }
            }
        });
    }

    /**
     * 新设备的第一道门。本机没有 device.json 时不给「先跳过」：
     * 跳过就又多生出一个身份，前面做的合并、迁移、推送统一全都白搭。
     * 已有身份的老用户完全不经过这里，行为不变。
     */
    private void requireIdentity() {
        if (Crypto.hasIdentity()) {
            maybeOfferRestore();
            return;
        }
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                Map<String, Object> info = null;
                try {
                    ensureApi();
                    info = KeyBackup.status(api);
                } catch (Exception ignored) {
                }
                final Map<String, Object> b = info;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        showIdentityGate(b);
                    }
                });
            }
        });
    }

    private void closeIdentityGate() {
        View v = identityOverlay;
        identityOverlay = null;
        if (v == null) return;
        if (v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
    }

    private void showIdentityGate(final Map<String, Object> backup) {
        if (identityOverlay != null) return;
        final FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0xFFFFFFFF);
        overlay.setClickable(true);

        LinearLayout card = Ui.column(this);
        card.addView(sheetTitle(backup != null ? "装回你原来的身份" : "先设一个主密码"));

        if (backup != null) {
            card.addView(sheetNote("这个账号在服务器上有一份主密码备份。输一次主密码，这台就变成和你其它设备同一个身份 ——"
                    + "历史消息立刻能读，以后换机、上网页也都是它。\n\n"
                    + "主密码不是登录密码，只在你自己的设备之间用。"));
            final EditText f = backupField("主密码", true);
            card.addView(f);
            card.addView(primaryButton("用主密码装回来", new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    String sec = f.getText().toString();
                    if (sec.length() < 6) {
                        toast("主密码至少 6 位");
                        return;
                    }
                    runRestore(sec);   // 成功后会重启界面，这层门自然消失
                }
            }));
            card.addView(ghostButton("我不记得了，重新开始", new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    confirmForget();
                }
            }));
        } else {
            card.addView(sheetNote("这个账号还没有主密码备份。设一个，这台设备就是账号的身份原点；"
                    + "以后换机、开网页，输同一个主密码就是同一个「你」。\n\n"
                    + "它不是登录密码，我们也不存明文 —— 忘了就真的解不开了。"));
            final EditText f1 = backupField("主密码（至少 6 位）", true);
            final EditText f2 = backupField("再输一次", false);
            card.addView(f1);
            card.addView(f2);
            card.addView(primaryButton("设好并继续", new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    String a = f1.getText().toString();
                    String b = f2.getText().toString();
                    if (a.length() < 6) {
                        toast("主密码至少 6 位");
                        return;
                    }
                    if (!a.equals(b)) {
                        toast("两次输入不一致");
                        return;
                    }
                    gateCreate(a);
                }
            }));
        }

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                (int) (getResources().getDisplayMetrics().widthPixels * 0.9f),
                ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.CENTER;
        overlay.addView(card, clp);

        identityOverlay = overlay;
        ViewGroup root = findViewById(android.R.id.content);
        root.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void confirmForget() {
        Ui.sheet(this, "确认放弃旧消息？",
                "没有主密码就解不开服务器上那份备份。继续的话，这台会变成一个全新的身份，"
                        + "以前的消息永久读不了，也没有任何找回的可能。",
                "我确定，重新开始", "返回", new Runnable() {
                    @Override
                    public void run() {
                        closeIdentityGate();
                        toast("已按新身份继续，建议去「恢复与备份」补设主密码");
                    }
                });
    }

    private void gateCreate(final String secret) {
        gateCreate(secret, false);
    }

    private void gateCreate(final String secret, final boolean overwriteCloud) {
        toast("正在拉伸密钥并上传…");
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                int n = 0;
                KeyBackup.SaveResult r = null;
                boolean conflict = false;
                try {
                    ensureApi();
                    r = KeyBackup.save(api, session.userId, identity, secret, overwriteCloud);
                    MASTER_SECRET = secret;
                    AutoBackup.setSecret(secret);
                    rememberMaster(secret);
                } catch (KeyBackup.Conflict c) {
                    conflict = true;
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String e2 = err;
                final KeyBackup.SaveResult r2 = r;
                final boolean c2 = conflict;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (c2) {
                            showBackupConflictSheet(secret, new Runnable() {
                                @Override
                                public void run() {
                                    gateCreate(secret, true);
                                }
                            });
                            return;
                        }
                        if (e2 != null) {
                            toast("失败：" + e2);
                            return;
                        }
                        closeIdentityGate();
                        toast("主密码已设好，含 " + (r2 == null ? 0 : r2.total) + " 组会话密钥");
                        loadMe();
                    }
                });
            }
        });
    }

    /**
     * 网页 boot() 的等价引导：本地一条会话密钥都没有、服务器上却有主密码备份时，
     * 说明这是台新设备（或刚清过数据），主动问一句「要不要装回来」。
     */
    private void maybeOfferRestore() {
        final SharedPreferences sp = getSharedPreferences("yaonet_prefs", 0);
        final String flag = "restore_offered_" + session.userId;
        if (sp.getBoolean(flag, false)) return;
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                boolean offer = false;
                try {
                    ensureApi();
                    Map<String, Object> info = KeyBackup.status(api);
                    if (info != null && api.convKeyCount() == 0) offer = true;
                } catch (Exception ignored) {
                }
                final boolean o = offer;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!o) return;
                        sp.edit().putBoolean(flag, true).apply();
                        Ui.sheet(MainActivity.this, "把旧密钥装回来",
                                "这台设备还没有任何会话密钥，但服务器上存着一份主密码备份。输入主密码就能读回以前的聊天记录；不装也能继续用，只是旧消息解不开。",
                                "用主密码恢复", "以后再说", new Runnable() {
                                    @Override
                                    public void run() {
                                        askRestoreMaster();
                                    }
                                });
                    }
                });
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
        loadMe();
        connectHub();
        unlockRemembered();
        autoRefreshBackup();
        askNotifyPermission();
        restoreUpdate();  // 上次发现的新版本先摆出来，不用等网络
        checkUpdate();
    }

    @Override
    protected void onStart() {
        super.onStart();
        // 界面回到可见：连接和通知都还给界面，服务让位
        MsgService.start(this);
        MsgService.setUiVisible(this, true);
        if (MsgService.isEnabled(this)) Notifier.idle(this);
    }

    @Override
    protected void onStop() {
        super.onStop();
        // 退到后台 / 被会话页盖住：连接交给前台服务，否则界面一停就收不到了
        closeHub();
        MsgService.setUiVisible(this, false);
    }

    @Override
    protected void onPause() {
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (CURRENT == this) CURRENT = null;
        super.onDestroy();
        closeHub();
    }

    /** Android 13 起通知要用户点同意，第一次进列表页就问一次。 */
    private void askNotifyPermission() {
        if (android.os.Build.VERSION.SDK_INT < 33) return;
        if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        try {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1001);
        } catch (Exception ignored) {
        }
    }

    // ---------------- 骨架 ----------------

    private void buildUi() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.CARD);

        content = new FrameLayout(this);
        chatPane = buildChatPane();
        peoplePane = buildPeoplePane();
        mePane = buildMePane();
        content.addView(chatPane, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        content.addView(peoplePane, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        content.addView(mePane, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        peoplePane.setVisibility(View.GONE);
        mePane.setVisibility(View.GONE);
        root.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(buildDock());
        // 横条放在 dock 之下、屏幕最底：它不是悬浮层，占自己那 34dp，
        // 出现时 content 自动让位，不会盖住列表最后一条。
        root.addView(buildUpdateBar(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 34)));
        setContentView(root);
        selectTab(TAB_CHAT);
    }

    private LinearLayout buildChatPane() {
        LinearLayout pane = Ui.column(this);
        pane.setBackgroundColor(Ui.CARD);

        // 顶栏：网页是沉浸式 68px，左品牌、右「+」
        LinearLayout bar = Ui.headerBar(this);
        bar.setBackgroundColor(Ui.CARD);
        bar.setClipChildren(false);

        // 品牌位：先是一条「加载中」，等首屏真的齐了再向上滑出、YAONET 从下方顶上来。
        // 两段位移都只有 14dp，40dp 的槽足够容纳，所以不会看到文字被裁半截。
        brandSlot = new FrameLayout(this);
        brandSlot.setClipChildren(false);
        // 跟 Telegram 顶部那条「连接中…」同一个路子：主色 + 标题级字号 + 最重字重。
        // 之前写成 13.5sp 小灰字，读起来像副标题，不像「这个界面还没好」。
        brandLoading = Ui.text(this, "加载中…", 20.8f, Ui.ACCENT, Ui.W800);
        brandLoading.setLetterSpacing(-0.02f);
        brandView = Ui.brand(this, 20.8f);
        brandView.setAlpha(0f);
        brandView.setTranslationY(Ui.dp(this, 14));

        FrameLayout.LayoutParams slotLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START | Gravity.CENTER_VERTICAL);
        brandSlot.addView(brandLoading, slotLp);
        brandSlot.addView(brandView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START | Gravity.CENTER_VERTICAL));
        bar.addView(brandSlot, new LinearLayout.LayoutParams(0, Ui.dp(this, 40), 1f));

        // 主色大字呼吸幅度要收着，0.45↔1 在深绿上闪得太扎眼
        brandBreath = android.animation.ObjectAnimator.ofFloat(brandLoading, "alpha", 0.62f, 1f);
        brandBreath.setDuration(900);
        brandBreath.setRepeatMode(android.animation.ValueAnimator.REVERSE);
        brandBreath.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        brandBreath.start();

        // 右上角改成「⋯」：新建会话只是其中一项，扫一扫也得有个正经入口。
        FrameLayout more = new FrameLayout(this);
        more.setBackground(Ui.pressable(Ui.ACCENT_SOFT, 0xFFD8E5DD, 12, this));
        more.addView(Ui.icon(this, Ui.IC_MORE, 18, Ui.ACCENT),
                new FrameLayout.LayoutParams(Ui.dp(this, 18), Ui.dp(this, 18), Gravity.CENTER));
        more.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openHomeMenu();
            }
        });
        bar.addView(more, new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36)));
        pane.addView(bar);
        pane.addView(Ui.hLine(this));

        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        listBox = Ui.column(this);
        listBox.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 24));
        stateText = Ui.text(this, "正在载入会话…", 14, Ui.SUB, Typeface.NORMAL);
        stateText.setGravity(Gravity.CENTER);
        stateText.setPadding(0, Ui.dp(this, 48), 0, 0);
        listBox.addView(stateText);
        sc.addView(listBox);
        pane.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return pane;
    }

    private LinearLayout buildPeoplePane() {
        LinearLayout pane = Ui.column(this);
        pane.setBackgroundColor(Ui.CARD);

        LinearLayout bar = Ui.headerBar(this);
        TextView t = Ui.text(this, "联系人", 20.8f, Ui.TEXT, Typeface.BOLD);
        t.setLetterSpacing(-0.02f);
        bar.addView(t);
        pane.addView(bar);
        pane.addView(Ui.hLine(this));

        // 搜索 + 添加朋友：网页 .pane-search-add —— 输入框占满，右侧一个 42 的加号方块
        LinearLayout box = Ui.row(this);
        box.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 6));
        query = new EditText(this);
        query.setSingleLine(true);
        query.setInputType(InputType.TYPE_CLASS_TEXT);
        query.setHint("搜联系人");
        query.setTextSize(15);
        query.setTextColor(Ui.TEXT);
        query.setHintTextColor(Ui.SUB);
        query.setBackground(Ui.roundStroke(0xFFFFFFFF, Ui.LINE, 13, this));
        query.setPadding(Ui.dp(this, 13), Ui.dp(this, 11), Ui.dp(this, 13), Ui.dp(this, 11));
        query.setIncludeFontPadding(false);
        query.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                loadFriends(s.toString().trim());
            }
        });
        box.addView(query, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout addBtn = new LinearLayout(this);
        addBtn.setGravity(Gravity.CENTER);
        addBtn.setBackground(Ui.pressable(Ui.ACCENT_SOFT, 0xFFD7E5DD, 13, this));
        addBtn.addView(Ui.icon(this, 1, 19, Ui.ACCENT));
        addBtn.setClickable(true);
        addBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openAddFriend();
            }
        });
        LinearLayout.LayoutParams abLp = new LinearLayout.LayoutParams(Ui.dp(this, 42), Ui.dp(this, 42));
        abLp.leftMargin = Ui.dp(this, 8);
        box.addView(addBtn, abLp);
        pane.addView(box);

        // 新的朋友：与联系人同一套行语言，红点只在有待处理申请时出现
        LinearLayout frRow = Ui.row(this);
        frRow.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 10));
        frRow.setBackground(Ui.pressable(0x00000000, 0xFFF4F3EF, 12, this));
        FrameLayout frIco = new FrameLayout(this);
        frIco.setBackground(Ui.round(Ui.ACCENT_SOFT, 13, this));
        frIco.addView(Ui.icon(this, 3, 20, Ui.ACCENT),
                new FrameLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20), Gravity.CENTER));
        frRow.addView(frIco, new LinearLayout.LayoutParams(Ui.dp(this, 38), Ui.dp(this, 38)));

        TextView frLabel = Ui.text(this, "新的朋友", 14.5f, Ui.TEXT, Ui.W600);
        LinearLayout.LayoutParams frLabelLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        frLabelLp.leftMargin = Ui.dp(this, 12);
        frRow.addView(frLabel, frLabelLp);

        frBadge = Ui.text(this, "0", 12, 0xFFFFFFFF, Ui.W700);
        frBadge.setGravity(Gravity.CENTER);
        frBadge.setBackground(Ui.round(0xFFE5484D, 10, this));
        frBadge.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
        frBadge.setMinWidth(Ui.dp(this, 20));
        frBadge.setVisibility(View.GONE);
        frRow.addView(frBadge);

        frRow.setClickable(true);
        frRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openFriendReqs();
            }
        });
        LinearLayout.LayoutParams frLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        frLp.topMargin = Ui.dp(this, 2);
        frLp.bottomMargin = Ui.dp(this, 4);
        pane.addView(frRow, frLp);

        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        resultBox = Ui.column(this);
        resultBox.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 8), Ui.dp(this, 24));
        sc.addView(resultBox);
        pane.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return pane;
    }

    private LinearLayout buildMePane() {
        LinearLayout pane = Ui.column(this);
        pane.setBackgroundColor(Ui.CARD);

        LinearLayout bar = Ui.headerBar(this);
        bar.setBackgroundColor(Ui.CARD);
        TextView t = Ui.text(this, "我", 20.8f, Ui.TEXT, Typeface.BOLD);
        t.setLetterSpacing(-0.02f);
        bar.addView(t);
        pane.addView(bar);
        pane.addView(Ui.hLine(this));

        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        meBody = Ui.column(this);
        meBody.setPadding(0, 0, 0, Ui.dp(this, 28));
        sc.addView(meBody);
        pane.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        renderMe(null);
        return pane;
    }

    /** 拉一次 /api/me，拿到昵称 / 签名 / 头像 / 角色 / 设备列表。 */
    private void loadMe() {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                Map<String, Object> me = null;
                try {
                    ensureApi();
                    me = api.me();
                } catch (Exception ignored) {
                }
                if (me != null && store != null && session != null) store.saveMe(session.userId, me);
                final Map<String, Object> got = me;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (got != null && !isFinishing()) renderMe(got);
                        brandDone();
                    }
                });
            }
        });
    }

    /** 照 web 的 renderMePane：资料卡 + 账号 / 安全与备份 / 登录设备 / 连接 + 退出。 */
    private void renderMe(Map<String, Object> me) {
        if (meBody == null) return;
        meBody.removeAllViews();
        Map<String, Object> profile = me == null ? null : ImApi.asMap(me.get("profile"));
        String nickname = profile == null ? "" : Json.str(profile.get("nickname"), "");
        String bio = profile == null ? "" : Json.str(profile.get("bio"), "");
        String avatar = profile == null ? "" : Json.str(profile.get("avatar"), "");
        myAvatar = avatar;
        String role = "成员";
        if (me != null) {
            Map<String, Object> u = ImApi.asMap(me.get("user"));
            if ("admin".equals(Json.str(u.get("role"), ""))) role = "管理员";
        }
        String display = !nickname.isEmpty() ? nickname
                : (session.displayName != null && !session.displayName.isEmpty()
                        ? session.displayName : session.username);

        // ---- 资料卡（.profile-card）：点一下进编辑 ----
        LinearLayout card = Ui.row(this);
        card.setBackground(Ui.pressable(Ui.FIELD, Ui.ACCENT_SOFT, 18, this));
        card.setPadding(Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14));
        card.setGravity(Gravity.CENTER_VERTICAL);
        Ui.AvatarView av = new Ui.AvatarView(this, display, Ui.dp(this, 58));
        av.setAvatar(avatar);
        card.addView(av);

        LinearLayout who = Ui.column(this);
        who.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 6), 0);
        LinearLayout nameRow = Ui.row(this);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView nm = Ui.text(this, display, 18, Ui.TEXT, Typeface.BOLD);
        nm.setLetterSpacing(-0.01f);
        nm.setSingleLine(true);
        nm.setEllipsize(TextUtils.TruncateAt.END);
        nameRow.addView(nm, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView badge = Ui.text(this, role, 10.5f, Ui.ACCENT, Typeface.BOLD);
        badge.setBackground(Ui.round(Ui.ACCENT_SOFT, 7, this));
        badge.setPadding(Ui.dp(this, 6), Ui.dp(this, 1), Ui.dp(this, 6), Ui.dp(this, 1));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.leftMargin = Ui.dp(this, 7);
        nameRow.addView(badge, blp);
        who.addView(nameRow);
        TextView un = Ui.text(this, "@" + session.username, 12, Ui.SUB, Typeface.NORMAL);
        un.setPadding(0, Ui.dp(this, 3), 0, 0);
        who.addView(un);
        TextView sign = Ui.text(this, bio.isEmpty() ? "点一下写签名、换头像" : bio, 12, Ui.SUB,
                bio.isEmpty() ? Typeface.ITALIC : Typeface.NORMAL);
        sign.setPadding(0, Ui.dp(this, 3), 0, 0);
        sign.setSingleLine(true);
        sign.setEllipsize(TextUtils.TruncateAt.END);
        who.addView(sign);
        card.addView(who, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView chev = Ui.text(this, "›", 20, Ui.SUB, Typeface.NORMAL);
        card.addView(chev);
        card.setClickable(true);
        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent i = new Intent(MainActivity.this, ProfileActivity.class);
                startActivity(i);
            }
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = Ui.dp(this, 14);
        clp.rightMargin = Ui.dp(this, 14);
        clp.topMargin = Ui.dp(this, 14);
        meBody.addView(card, clp);

        // ---- 账号 ----
        meBody.addView(sectionLabel("账号"));
        LinearLayout g1 = groupBox();
        g1.addView(meRow3(Ui.IC_USER, "账号 ID", null, session.userId, Ui.TEXT, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("YAONET ID", session.userId));
                toast("账号 ID 已复制");
            }
        }));
        g1.addView(Ui.hLine(this));
        g1.addView(meRow3(Ui.IC_LOCK, "统一账号", null, "OIDC · 已登录", Ui.TEXT, null));
        g1.addView(Ui.hLine(this));
        String dev = deviceId();
        g1.addView(meRow3(Ui.IC_PHONE, "本机设备", null, dev, Ui.TEXT, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toast("私钥只在本机，丢了就解不开旧消息");
            }
        }));
        meBody.addView(g1);

        // ---- 通知与后台 ----
        meBody.addView(sectionLabel("通知与后台"));
        LinearLayout gNotify = groupBox();
        // 行还没建好就要在点击回调里用到它，用个槽位避开「未初始化」
        final LinearLayout[] bgRowRef = new LinearLayout[1];
        LinearLayout bgRow = meRow3(Ui.IC_CHAT, "后台保持连接",
                "关掉后，系统清理进程时可能收不到新消息", "", Ui.TEXT,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        boolean on = !MsgService.isEnabled(MainActivity.this);
                        MsgService.setEnabled(MainActivity.this, on);
                        refreshBgRow(bgRowRef[0]);
                        toast(on
                                ? "已开启：通知栏会常驻一条「当前没有新消息」"
                                : "已关闭：只有打开这个应用时才收得到");
                    }
                });
        bgRowRef[0] = bgRow;
        refreshBgRow(bgRow);
        gNotify.addView(bgRow);
        gNotify.addView(Ui.hLine(this));
        gNotify.addView(meRow3(Ui.IC_PHONE, "后台运行设置",
                "让系统别把这个应用清掉", romName(), Ui.TEXT,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openBackgroundSheet();
                    }
                }));
        gNotify.addView(Ui.hLine(this));
        LinearLayout pushRow = meRow3(Ui.IC_CLOUD, "系统推送",
                "被系统清掉时由 ntfy 代为提醒", "读取中…", Ui.TEXT,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openPushSheet();
                    }
                });
        // 关闭入口放在长按：跟「点一下就开」区分开，避免误触把订阅删了
        pushRow.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                confirmDropPush();
                return true;
            }
        });
        gNotify.addView(pushRow);
        loadPushState(pushRow);
        meBody.addView(gNotify);

        // ---- 安全与备份 ----
        meBody.addView(sectionLabel("安全与备份"));
        LinearLayout g2 = groupBox();
        int nKeys = 0;
        try {
            ensureApi();
            nKeys = api.convKeyCount();
        } catch (Exception ignored) {
        }
        final int nk = nKeys;
        LinearLayout rkRow = meRow3(Ui.IC_KEY, "恢复与备份", null, "检查中…", Ui.TEXT,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openBackupSheet();
                    }
                });
        final TextView rkVal = rightOf(rkRow);
        g2.addView(rkRow);
        g2.addView(Ui.hLine(this));
        g2.addView(meRow3(Ui.IC_SAVE, "备份覆盖密钥", null, nk + " 组会话密钥", Ui.TEXT, null));
        g2.addView(Ui.hLine(this));
        g2.addView(meRow3(Ui.IC_REFRESH, "自动续备份", null,
                MASTER_SECRET != null ? "已解锁 · 自动" : "未解锁 · 手动", Ui.TEXT,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        toast(MASTER_SECRET != null
                                ? "主密码已在本机解锁，密钥有变动时会自动加密上传"
                                : "还没解锁。设一次主密码、或点下面「记住主密码」，之后就会自动续。");
                    }
                }));
        g2.addView(Ui.hLine(this));
        LinearLayout keepRow = meRow3(Ui.IC_KEY, "记住主密码",
                keepTierText(),
                keepMaster() ? (keepReady() ? keepReadyText() : "未记住") : "已关闭", Ui.TEXT,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (keepMaster()) {
                            Ui.sheet(MainActivity.this, "关闭后每次都要重新输入",
                                    "关闭后主密码不在本机保存：每次重新打开 App 都要再输一次，才能自动续备份。\n\n"
                                            + "已经上传的备份不受影响，换设备照样能用主密码恢复。",
                                    "关闭并清除", "算了", new Runnable() {
                                        @Override
                                        public void run() {
                                            prefs().edit().putBoolean("keep_master", false).apply();
                                            SecretBox.clear(MainActivity.this);
                                            KEEP_READY = false;
                                            MASTER_SECRET = null;
                                            AutoBackup.clear();
                                            toast("已清除本机记住的主密码");
                                            loadMe();
                                        }
                                    });
                        } else {
                            if (!keepMaster()) prefs().edit().putBoolean("keep_master", true).apply();
                            String s2 = MASTER_SECRET;
                            if (s2 == null || s2.isEmpty()) {
                                // 没解锁就直接问密码：输一次就记住并顺手上传，不用绕去「恢复与备份」
                                // （那条路是「恢复」，会用服务器的备份覆盖本机身份；这里只读不改本机）
                                askKeepMaster();
                                return;
                            }
                            SecretBox.put(MainActivity.this, s2);
                            KEEP_READY = SecretBox.has(MainActivity.this);
                            if (keepReady()) {
                                toast("sw".equals(SecretBox.tier(MainActivity.this))
                                        ? "已记住（这台机器的系统密钥库用不了，改用软件加密）"
                                        : "已记住，下次打开不用再输");
                            } else {
                                // 两档都失败：把真实异常摊开说，别让用户只看到「原因未知」
                                Ui.sheet(MainActivity.this, "记不住主密码",
                                        "系统密钥库和软件兜底都没成功，只能每次手动输。\n\n"
                                                + "真实原因：" + (SecretBox.lastError == null ? "未知（没有抛出任何异常）" : SecretBox.lastError),
                                        "知道了", null, null);
                            }
                            loadMe();
                        }
                    }
                });
        g2.addView(keepRow);
        meBody.addView(g2);
        loadBackupState(rkVal);

        // ---- 语音识别：模型清单，点一行就切换/下载 ----
        meBody.addView(sectionLabel("语音识别"));
        LinearLayout gDl = groupBox();

        TextView vh = Ui.text(this,
                "转写全在本机算，音频不出设备。点一行切换模型，没下的会就地下载。",
                11.5f, Ui.SUB, Ui.W400);
        vh.setLineSpacing(Ui.dp(this, 2), 1.1f);
        vh.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 8));
        gDl.addView(vh);
        gDl.addView(Ui.hLine(this));

        voiceRows = Ui.column(this);
        gDl.addView(voiceRows);
        for (int i = 0; i < AsrModel.ALL.length; i++) buildVoiceRow(AsrModel.ALL[i], i);
        // 38 个 TinyASR 语种全在清单里，但一次铺 43 行会把「我」页撑得太长：
        // 默认只留「已下载 + 使用中」的，剩下的收在这一行后面。
        vMore = Ui.text(this, "", 12.5f, Ui.ACCENT, Ui.W600);
        vMore.setGravity(Gravity.CENTER);
        vMore.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        vMore.setBackground(Ui.pressable(0x00000000, 0xFFF5F3EF, 0, this));
        vMore.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                voiceAll = !voiceAll;
                paintVoice();
            }
        });
        voiceRows.addView(vMore);

        // Whisper 那条要选语言：auto 对长句够用，短句容易判歪，指定了更准
        voiceLangRow = meRow3(Ui.IC_MORE, "识别语言", "只对「多语种（Whisper）」生效",
                AsrModel.langNameFor(this, AsrModel.sel(this)), Ui.TEXT, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openLangSheet();
                    }
                });
        voiceLangRow.setBackground(Ui.pressable(0x00000000, 0xFFF5F3EF, 0, this));
        gDl.addView(voiceLangRow);

        // 下载进度（只挂在正在下/没下完的那个模型下面）
        LinearLayout track = Ui.row(this);
        track.setPadding(Ui.dp(this, 14), Ui.dp(this, 2), Ui.dp(this, 14), Ui.dp(this, 8));
        dlMeBar = new android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        dlMeBar.setMax(1000);
        android.graphics.drawable.LayerDrawable ld = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{
                        Ui.round(0xFFECEAEF, 3, this), Ui.round(Ui.ACCENT, 3, this)});
        ld.setId(0, android.R.id.background);
        ld.setId(1, android.R.id.progress);
        dlMeBar.setProgressDrawable(ld);
        track.addView(dlMeBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 6)));
        dlTrackRow = track;
        gDl.addView(track);

        dlProgVal = Ui.text(this, "", 11.5f, Ui.SUB, Ui.W500);
        dlProgVal.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 14), Ui.dp(this, 9));
        dlProgVal.setVisibility(View.GONE);
        gDl.addView(dlProgVal);

        dlErrVal = Ui.text(this, "", 11.5f, 0xFFB4453C, Ui.W600);
        dlErrVal.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 14), Ui.dp(this, 10));
        dlErrVal.setLineSpacing(Ui.dp(this, 2), 1.1f);
        dlErrVal.setVisibility(View.GONE);
        dlErrVal.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openDownloadSheet();
            }
        });
        gDl.addView(dlErrVal);

        gDl.addView(Ui.hLine(this));
        gDl.addView(meRow3(Ui.IC_SAVE, "文件诊断", null, "看每个文件的状态", Ui.SUB,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openDownloadSheet();
                    }
                }));
        meBody.addView(gDl);
        paintVoice();

        // ---- 登录设备 ----
        meBody.addView(sectionLabel("登录设备"));
        LinearLayout g3 = groupBox();
        List<Object> devices = me == null ? new ArrayList<Object>() : Json.arr(me.get("devices"));
        if (devices.isEmpty()) {
            g3.addView(meRow3(Ui.IC_PHONE, "还没有登录记录", null, null, Ui.SUB, null));
        } else {
            for (int i = 0; i < devices.size(); i++) {
                final Map<String, Object> d = ImApi.asMap(devices.get(i));
                final String did = Json.str(d.get("id"), "");
                final boolean self = did.equals(dev);
                final String dname = Json.str(d.get("name"), "设备");
                String tag = did.length() > 6 ? "#" + did.substring(did.length() - 6) : did;
                String when = Ui.date(Json.num(d.get("created_at"), 0));
                if (i > 0) g3.addView(Ui.hLine(this));
                LinearLayout row = meRow3(Ui.IC_PHONE, dname + " " + tag, null, null, Ui.TEXT, null);
                TextView val = Ui.text(this, self ? "本机 · " + when : when, 12.5f, Ui.SUB, Typeface.NORMAL);
                val.setSingleLine(true);
                val.setGravity(Gravity.END);
                if (self) {
                    row.addView(val);
                } else {
                    // 网页这一行右侧是个红色小「退出」，只有它可点，不是整行
                    LinearLayout tail = Ui.row(this);
                    tail.setGravity(Gravity.CENTER_VERTICAL);
                    tail.addView(val);
                    TextView kick = Ui.text(this, "退出", 12.5f, 0xFFB4453C, Typeface.BOLD);
                    kick.setPadding(Ui.dp(this, 9), Ui.dp(this, 3), Ui.dp(this, 9), Ui.dp(this, 3));
                    kick.setBackground(Ui.pressable(0x00000000, 0xFFF6E3DF, 8, this));
                    LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    klp.leftMargin = Ui.dp(this, 8);
                    kick.setLayoutParams(klp);
                    kick.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            confirmKick(did, dname);
                        }
                    });
                    tail.addView(kick);
                    row.addView(tail);
                }
                g3.addView(row);
            }
        }
        meBody.addView(g3);

        // ---- 连接 ----
        meBody.addView(sectionLabel("连接"));
        LinearLayout g4 = groupBox();
        // 后台连接到底通没通，用户以前只能靠「收不到消息」猜。这里直说。
        String bgRight;
        int bgColor;
        if (!MsgService.isEnabled(this)) {
            bgRight = "未开启";
            bgColor = Ui.SUB;
        } else if (MsgService.isUiVisible()) {
            bgRight = "跟随界面";
            bgColor = Ui.ACCENT;
        } else if (MsgService.upAt > 0) {
            bgRight = "在线 · " + new java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA)
                    .format(new java.util.Date(MsgService.upAt));
            bgColor = Ui.ACCENT;
        } else {
            String e = MsgService.lastErr;
            bgRight = (e == null || e.isEmpty()) ? "连接中…" : "已断开";
            bgColor = 0xFFC0392B;
        }
        final long sigAt = MsgService.lastSignalAt(this);
        final String sigNote = MsgService.lastSignalNote(this);
        final long beatAt = MsgService.lastBeat(this);
        String bgSub = (MsgService.isRunning() ? "服务在跑" : "服务没在跑")
                + " · 心跳 " + bgTime(beatAt)
                + " · 连 " + bgTime(MsgService.lastUpAt(this))
                + " · 推送 " + bgTime(sigAt);
        g4.addView(meRow3(Ui.IC_CHAT, "后台连接", bgSub, bgRight, bgColor,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        MsgService.start(MainActivity.this);
                        showBgDiag();
                    }
                }));
        g4.addView(Ui.hLine(this));
        g4.addView(meRow3(Ui.IC_KEY, "身份", null, "账号唯一 · 主密码派生", Ui.TEXT, null));
        g4.addView(Ui.hLine(this));
        g4.addView(meRow3(Ui.IC_LOCK, "加密方式", null, "端到端 · 每会话一把密钥", Ui.TEXT, null));
        g4.addView(Ui.hLine(this));
        g4.addView(meRow3(Ui.IC_CLOUD, "服务器", null, "chat.yaonet.de5.net", Ui.TEXT, null));

        meBody.addView(g4);

        // ---- 退出登录 ----
        TextView out = Ui.text(this, "退出登录", 15, Ui.TEXT, Typeface.BOLD);
        out.setGravity(Gravity.CENTER);
        out.setBackground(Ui.pressable(0xFFF4F2EE, 0xFFE7E4DE, 16, this));
        out.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 14));
        out.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Ui.sheet(MainActivity.this, "退出登录",
                        "退出后需要重新用 YAONET 账号登录。本机密钥保留，重新登录可继续解历史消息。",
                        "退出", "取消", new Runnable() {
                            @Override
                            public void run() {
                                Session.clear();
                                SecretBox.clear(MainActivity.this);   // 退登就把本机记住的主密码一起抹掉
                                KEEP_READY = false;
                                MASTER_SECRET = null;
                                AutoBackup.clear();
                                MsgService.stop(MainActivity.this);   // 登录态没了，别留着后台连接
                                startActivity(new Intent(MainActivity.this, LoginActivity.class));
                                finish();
                            }
                        });
            }
        });
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        olp.leftMargin = Ui.dp(this, 14);
        olp.rightMargin = Ui.dp(this, 14);
        olp.topMargin = Ui.dp(this, 22);
        meBody.addView(out, olp);

        String vname = "";
        try {
            vname = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        TextView ver = Ui.text(this, "YAONET Chat " + vname + " · 端到端加密", 12, Ui.SUB, Typeface.NORMAL);
        ver.setGravity(Gravity.CENTER);
        ver.setPadding(0, Ui.dp(this, 20), 0, Ui.dp(this, 20));
        meBody.addView(ver);
    }

    private TextView rightOf(LinearLayout row) {
        if (row.getChildCount() < 2) return null;
        View v = row.getChildAt(row.getChildCount() - 1);
        return v instanceof TextView ? (TextView) v : null;
    }

    // ---------------- 系统推送（ntfy 外部通道） ----------------
    // 进程被系统清掉以后，App 自己的长连接就没了。这里给账号绑一个 ntfy 地址，
    // 由 ntfy 那个 App 常驻替你收，点它的通知能直接跳回对应会话。
    private static final String PUSH_BASE = "https://push.yaonet.de5.net";

    private static String newPushTopic() {
        byte[] b = new byte[10];
        new java.security.SecureRandom().nextBytes(b);
        StringBuilder s = new StringBuilder("yaonet-");
        for (byte x : b) s.append(String.format("%02x", x));
        return s.toString();
    }

    private void copyText(String s) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("ntfy", s));
            toast("已复制");
        } catch (Exception e) {
            toast("复制失败");
        }
    }

    private void loadPushState(final LinearLayout row) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String sub = "未开启";
                try {
                    Http.Resp r = Http.get(PUSH_BASE + "/sub", session.accessToken);
                    if (r.ok()) {
                        String t = Json.str(r.json().get("topic"), "");
                        if (!t.isEmpty()) sub = "已开启 · ntfy";
                    }
                } catch (Exception ignored) {
                }
                final String s = sub;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        TextView v = rightOf(row);
                        if (v != null) v.setText(s);
                    }
                });
            }
        });
    }

    private void openPushSheet() {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String topic = "";
                String server = "https://ntfy.sh";
                try {
                    Http.Resp r = Http.get(PUSH_BASE + "/sub", session.accessToken);
                    if (r.ok()) {
                        Map<String, Object> j = r.json();
                        topic = Json.str(j.get("topic"), "");
                        String sv = Json.str(j.get("server"), "");
                        if (!sv.isEmpty()) server = sv;
                    }
                } catch (Exception ignored) {
                }
                final String t = topic, sv = server;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (t.isEmpty()) {
                            Ui.sheet(MainActivity.this, "系统推送",
                                    "手机把应用从后台清掉时，长连接就断了，消息进不来。\n"
                                            + "这里给账号绑一个 ntfy 地址：让 ntfy 那个 App 替你在后台守着，"
                                            + "它收到就弹一条「你有新消息」。\n\n"
                                            + "正文仍然是端到端加密的，服务端和 ntfy 都看不到内容。\n"
                                            + "要先在手机上装 ntfy（开源；GitHub 上的 binwiederhier/ntfy-android，F-Droid 也有）。",
                                    "生成订阅地址", "关闭", new Runnable() {
                                @Override
                                public void run() {
                                    enablePush();
                                }
                            });
                        } else {
                            final String url = sv + "/" + t;
                            Ui.sheet(MainActivity.this, "系统推送已开启",
                                    "订阅地址：\n" + url + "\n\n"
                                            + "把这个地址加到 ntfy 的「订阅 topic」里就行。\n"
                                            + "没响的话，先确认 ntfy 在系统的自启动、后台白名单里。\n\n"
                                            + "要关闭：长按「系统推送」这一行。",
                                    "复制地址", "知道了", new Runnable() {
                                @Override
                                public void run() {
                                    copyText(url);
                                }
                            });
                        }
                    }
                });
            }
        });
    }

    private void enablePush() {
        final String topic = newPushTopic();
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    Map<String, Object> b = new LinkedHashMap<>();
                    b.put("topic", topic);
                    Http.Resp r = Http.postJson(PUSH_BASE + "/sub", Json.write(b), session.accessToken);
                    if (!r.ok()) err = "服务端拒绝：" + r.code;
                } catch (Exception e) {
                    err = "网络不通：" + e.getMessage();
                }
                final String e2 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (e2 != null) {
                            toast(e2);
                            return;
                        }
                        final String url = "https://ntfy.sh/" + topic;
                        Ui.sheet(MainActivity.this, "系统推送已开通",
                                "订阅地址：\n" + url + "\n\n"
                                        + "1）装 ntfy（GitHub：binwiederhier/ntfy-android，F-Droid 也有）\n"
                                        + "2）在 ntfy 里选「订阅 topic」，把这个地址粘进去\n"
                                        + "3）这一页右上角会变成「已开启 · ntfy」\n\n"
                                        + "之后 YAONET 被系统清掉也能收到：ntfy 弹一条「你有新消息」，点一下直接进那个会话。",
                                "复制地址", "知道了", new Runnable() {
                            @Override
                            public void run() {
                                copyText(url);
                            }
                        });
                        loadMe();
                    }
                });
            }
        });
    }

    private void confirmDropPush() {
        Ui.sheet(this, "关闭系统推送",
                "会从服务端删掉这个账号的 ntfy 订阅地址，之后只有打开应用时才知道有没有新消息。",
                "确认关闭", "取消", new Runnable() {
                    @Override
                    public void run() {
                        Ui.io.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    Http.delete(PUSH_BASE + "/sub", session.accessToken);
                                } catch (Exception ignored) {
                                }
                                Ui.ui.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        toast("已关闭系统推送");
                                        loadMe();
                                    }
                                });
                            }
                        });
                    }
                });
    }

    private void loadBackupState(final TextView v) {
        if (v == null) return;
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                Map<String, Object> info = null;
                String err = null;
                try {
                    ensureApi();
                    info = KeyBackup.status(api);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final Map<String, Object> i2 = info;
                final String e2 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (v == null) return;
                        if (i2 != null) {
                            // 网页 #rkState：有备份时看的是「能不能自动续」，不是日期
                            v.setText(MASTER_SECRET != null ? "已设置 · 本次会话自动续" : "已设置 · 需手动更新");
                        } else if (e2 != null) {
                            v.setText("读取失败");
                        } else {
                            v.setText("未设置 · 点此设置");
                        }
                    }
                });
            }
        });
    }

    private void openBackupSheet() {
        LinearLayout card = Ui.column(this);
        card.addView(sheetTitle("恢复与备份"));
        card.addView(sheetNote("主密码把设备私钥和全部会话密钥一起加密后传到服务器，服务器只见密文。"
                + "网页端和手机端共用同一份备份，哪边设的，另一边用同一个主密码就能解开。"));

        final TextView state = Ui.text(this, "检查中…", 12.5f, Ui.SUB, Typeface.NORMAL);
        state.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 12));
        card.addView(state);
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                Map<String, Object> info = null;
                String err = null;
                try {
                    ensureApi();
                    info = KeyBackup.status(api);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final Map<String, Object> i2 = info;
                final String e2 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (i2 != null) {
                            state.setText("已设置 · 最近更新 " + Ui.date(Json.num(i2.get("updated_at"), 0))
                                    + " · 来自设备 "
                                    + shortId(Json.str(i2.get("device_id"), "")));
                            state.setTextColor(Ui.ACCENT);
                        } else if (e2 != null) {
                            state.setText("读取失败：" + e2);
                        } else {
                            state.setText("还没有备份。设一个主密码，换机时就不怕丢历史。");
                        }
                    }
                });
            }
        });

        card.addView(actionRow(Ui.IC_LOCK, "设置或更新主密码备份",
                "至少 12 位，本机 PBKDF2 60 万轮后上传", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        curSheet.dismiss();
                        askSetMaster();
                    }
                }));
        card.addView(Ui.space(this, Ui.dp(this, 8)));
        card.addView(actionRow(Ui.IC_BACK, "用主密码恢复",
                "从服务器取回，覆盖本机身份与密钥表", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        curSheet.dismiss();
                        askRestoreMaster();
                    }
                }));

        card.addView(sheetNote("主密码只在内存里：设置或恢复之后，这次运行内会自动续备份，关掉 App 就忘掉。"));
        card.addView(ghostButton("关闭", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                curSheet.dismiss();
            }
        }));
        showSheet(card);
    }

    /** 网页 passScore()：长度两档 + 大小写 + 数字 + 符号，封顶 4。 */
    private static int passScore(String v) {
        String s = v == null ? "" : v;
        int n = 0;
        if (s.length() >= 8) n++;
        if (s.length() >= 12) n++;
        boolean lo = false, up = false, dig = false, sym = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 'a' && c <= 'z') lo = true;
            else if (c >= 'A' && c <= 'Z') up = true;
            else if (c >= '0' && c <= '9') dig = true;
            else sym = true;
        }
        if (lo && up) n++;
        if (dig) n++;
        if (sym) n++;
        return Math.min(4, n);
    }

    private void askSetMaster() {
        LinearLayout card = Ui.column(this);
        card.addView(sheetTitle("设置主密码"));
        card.addView(sheetNote("它只用来加密你的密钥，不是登录密码，服务器拿不到。忘了就再也解不开旧消息。"));

        // 第一格带「显示/隐藏」（网页 #passEye），第二格只做二次确认
        final EditText p1 = new EditText(this);
        p1.setHint("主密码，至少 12 位");
        p1.setHintTextColor(Ui.SUB);
        p1.setTextColor(Ui.TEXT);
        p1.setTextSize(15);
        p1.setSingleLine(true);
        p1.setBackgroundColor(0x00000000);
        p1.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12));
        p1.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final LinearLayout pw = Ui.row(this);
        pw.setBackground(Ui.roundStroke(0xFFFFFFFF, Ui.LINE, 14, this));
        pw.setGravity(Gravity.CENTER_VERTICAL);
        pw.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 6), 0);
        pw.addView(p1, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView eye = Ui.text(this, "显示", 12.5f, Ui.ACCENT, Typeface.BOLD);
        eye.setPadding(Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10));
        eye.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean wasHidden = (p1.getInputType() & InputType.TYPE_TEXT_VARIATION_PASSWORD) != 0;
                p1.setInputType(wasHidden
                        ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
                p1.setSelection(p1.getText().length());
                eye.setText(wasHidden ? "隐藏" : "显示");
            }
        });
        pw.addView(eye);
        card.addView(pw, fieldLp(10));

        final EditText p2 = backupField("再输一次", false);
        p2.setLayoutParams(fieldLp(8));
        card.addView(p2);

        // 强度条（网页 .rkbar：4px，5 档配色）+ 一行强度文案
        final FrameLayout barWrap = new FrameLayout(this);
        barWrap.setBackground(Ui.round(0xFFECEAEF, 2, this));
        final View fillBar = new View(this);
        final FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT);
        fillBar.setBackground(Ui.round(0xFFC94F3D, 2, this));
        barWrap.addView(fillBar, flp);
        final int[] barW = {0};
        barWrap.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                barW[0] = r - l;
            }
        });
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 4));
        barLp.topMargin = Ui.dp(this, 10);
        card.addView(barWrap, barLp);
        final int[] barColor = {0xFFC94F3D, 0xFFC94F3D, 0xFFC98A3D, 0xFF3D8F5C, 0xFF2D5A4A};
        final String[] words = {"太短了", "偏弱", "还行", "不错", "很稳"};
        final TextView meter = Ui.text(this, "", 12, Ui.SUB, Typeface.NORMAL);
        meter.setPadding(0, Ui.dp(this, 6), 0, 0);
        meter.setText("至少 12 位。一句话加数字最好记，比如「大庆冬天很冷2026」。");
        card.addView(meter);

        final Runnable paintMeter = new Runnable() {
            @Override
            public void run() {
                String v = p1.getText().toString();
                int sc = passScore(v);
                float pct = v.isEmpty() ? 0f : (sc + 1) / 5f;
                flp.width = (int) (barW[0] * pct);
                fillBar.setLayoutParams(flp);
                fillBar.setBackground(Ui.round(barColor[Math.max(0, Math.min(4, sc))], 2, MainActivity.this));
                if (v.isEmpty()) {
                    meter.setText("至少 12 位。一句话加数字最好记，比如「大庆冬天很冷2026」。");
                } else {
                    meter.setText("强度：" + words[Math.max(0, Math.min(4, sc))]
                            + (v.length() < 12 ? " · 还差 " + (12 - v.length()) + " 位" : ""));
                }
            }
        };
        p1.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                paintMeter.run();
            }
        });

        final TextView err = Ui.text(this, "", 12, 0xFFB4453C, Typeface.NORMAL);
        err.setPadding(0, Ui.dp(this, 8), 0, 0);
        card.addView(err);

        card.addView(primaryButton("加密并上传", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String a = p1.getText().toString();
                String b = p2.getText().toString();
                if (a.length() < 12) {
                    err.setText("至少 12 位，现在 " + a.length() + " 位");
                    return;
                }
                if (passScore(a) < 2) {
                    err.setText("太简单了，加个数字或符号");
                    return;
                }
                if (!a.equals(b)) {
                    err.setText("两次输入不一样");
                    return;
                }
                curSheet.dismiss();
                runBackupSave(a);
            }
        }));
        card.addView(ghostButton("取消", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                curSheet.dismiss();
            }
        }));
        showSheet(card);
    }

    /**
     * 「记住主密码」时的输入窗口。
     *
     * 刻意不复用「用主密码恢复」：恢复会拿服务器的备份覆盖本机身份和密钥表，
     * 而这里只做两件事 —— 把输入的密码加密存在本机（自动解锁用），
     * 顺手用同一个密码把**当前本机**的密钥加密上传一份。本机身份一个字节都不动，
     * 所以输错也不会把自己本地的 key 弄丢，最坏只是云端那份被新密码覆盖。
     */
    private void askKeepMaster() {
        LinearLayout card = Ui.column(this);
        card.addView(sheetTitle("输入主密码"));
        card.addView(sheetNote("用来加密这台手机的自动解锁副本，并把当前密钥加密上传一份。"
                + "本机的身份和会话密钥不会被改动 —— 这和「用主密码恢复」不是一回事。\n\n"
                + "如果这个账号以前在别的设备设过主密码，务必输同一个；"
                + "输了别的密码，云端那份会被新密码覆盖（其它设备本地的副本仍然可用旧密码解开）。"));

        final EditText p1 = backupField("主密码（至少 12 位，不是登录密码）", true);
        card.addView(p1);

        final TextView err = Ui.text(this, "", 12, 0xFFB4453C, Typeface.NORMAL);
        err.setPadding(0, Ui.dp(this, 8), 0, 0);
        card.addView(err);

        card.addView(primaryButton("记住并上传", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String a = p1.getText().toString().trim();
                if (a.length() < 12) {
                    err.setText("主密码至少 12 位，现在 " + a.length() + " 位");
                    return;
                }
                curSheet.dismiss();
                runBackupSave(a);   // 存本机 + 加密上传，成功后 loadMe() 会刷新「已记住」
            }
        }));
        card.addView(ghostButton("取消", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                curSheet.dismiss();
            }
        }));
        showSheet(card);
    }

    private void askRestoreMaster() {
        LinearLayout card = Ui.column(this);
        card.addView(sheetTitle("用主密码恢复"));
        card.addView(sheetNote("从服务器取回那份备份，把设备身份和全部会话密钥装回这台手机。"));

        final EditText p1 = backupField("主密码（不是登录密码）", true);
        p1.setLayoutParams(fieldLp(10));
        card.addView(p1);

        final TextView err = Ui.text(this, "", 12, 0xFFB4453C, Typeface.NORMAL);
        err.setPadding(0, Ui.dp(this, 8), 0, 0);
        card.addView(err);

        card.addView(primaryButton("解开", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String a = p1.getText().toString().trim();
                if (a.length() < 12) {
                    err.setText("主密码至少 12 位");
                    return;
                }
                curSheet.dismiss();
                confirmRestore(a);
            }
        }));
        card.addView(ghostButton("取消", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                curSheet.dismiss();
            }
        }));
        showSheet(card);
    }

    // ---------------- 自绘 sheet：系统 AlertDialog 撑不起这套视觉 ----------------

    private android.app.Dialog curSheet;

    private android.app.Dialog showSheet(LinearLayout card) {
        final android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 16));
        d.setContentView(card);
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics m = getResources().getDisplayMetrics();
            w.setLayout((int) (m.widthPixels * 0.92f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.setCanceledOnTouchOutside(true);
        curSheet = d;
        d.show();
        return d;
    }

    private TextView sheetTitle(String s) {
        TextView t = Ui.text(this, s, 17.5f, Ui.TEXT, Typeface.BOLD);
        t.setLetterSpacing(-0.01f);
        t.setPadding(0, 0, 0, Ui.dp(this, 8));
        return t;
    }

    private TextView sheetNote(String s) {
        TextView t = Ui.text(this, s, 12.5f, Ui.SUB, Typeface.NORMAL);
        t.setLineSpacing(Ui.dp(this, 3), 1.12f);
        t.setPadding(0, 0, 0, Ui.dp(this, 4));
        return t;
    }

    private LinearLayout.LayoutParams fieldLp(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, topDp);
        return lp;
    }

    private LinearLayout actionRow(int icon, String title, String sub, View.OnClickListener click) {
        LinearLayout row = Ui.row(this);
        row.setBackground(Ui.pressable(Ui.FIELD, Ui.ACCENT_SOFT, 14, this));
        row.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12));

        FrameLayout badge = new FrameLayout(this);
        badge.setBackground(Ui.round(Ui.ACCENT_SOFT, 11, this));
        badge.addView(Ui.icon(this, icon, 16, Ui.ACCENT),
                new FrameLayout.LayoutParams(Ui.dp(this, 16), Ui.dp(this, 16), Gravity.CENTER));
        row.addView(badge, new LinearLayout.LayoutParams(Ui.dp(this, 32), Ui.dp(this, 32)));

        LinearLayout col = Ui.column(this);
        col.setPadding(Ui.dp(this, 11), 0, Ui.dp(this, 6), 0);
        col.addView(Ui.text(this, title, 14.5f, Ui.TEXT, Typeface.BOLD));
        TextView s2 = Ui.text(this, sub, 11.5f, Ui.SUB, Typeface.NORMAL);
        s2.setPadding(0, Ui.dp(this, 2), 0, 0);
        col.addView(s2);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(Ui.text(this, "›", 18, Ui.SUB, Typeface.NORMAL));
        row.setClickable(true);
        row.setOnClickListener(click);
        return row;
    }

    private TextView primaryButton(String label, View.OnClickListener click) {
        TextView b = Ui.text(this, label, 15, 0xFFFFFFFF, Typeface.BOLD);
        b.setGravity(Gravity.CENTER);
        b.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 16, this));
        b.setPadding(0, Ui.dp(this, 13), 0, Ui.dp(this, 13));
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 14);
        b.setLayoutParams(lp);
        return b;
    }

    private TextView ghostButton(String label, View.OnClickListener click) {
        TextView b = Ui.text(this, label, 14.5f, Ui.TEXT, Typeface.NORMAL);
        b.setGravity(Gravity.CENTER);
        b.setBackground(Ui.pressable(Ui.FIELD, 0xFFE7E4DE, 16, this));
        b.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12));
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 8);
        b.setLayoutParams(lp);
        return b;
    }

    private EditText backupField(String hint, boolean first) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(Ui.SUB);
        e.setTextColor(Ui.TEXT);
        e.setTextSize(15);
        e.setSingleLine(true);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        e.setBackground(Ui.round(Ui.FIELD, 12, this));
        e.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        e.setLayoutParams(fieldLp(first ? 10 : 8));
        return e;
    }

    private void runBackupSave(final String secret) {
        runBackupSave(secret, false);
    }

    private void runBackupSave(final String secret, final boolean overwriteCloud) {
        toast("正在拉伸密钥并上传…");
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                KeyBackup.SaveResult r = null;
                boolean conflict = false;
                try {
                    ensureApi();
                    r = KeyBackup.save(api, session.userId, identity, secret, overwriteCloud);
                    MASTER_SECRET = secret;
                    LAST_BACKUP_AT = System.currentTimeMillis();
                    AutoBackup.setSecret(secret);
                    rememberMaster(secret);
                } catch (KeyBackup.Conflict c) {
                    conflict = true;
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String e2 = err;
                final KeyBackup.SaveResult r2 = r;
                final boolean c2 = conflict;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (c2) {
                            showBackupConflictSheet(secret, new Runnable() {
                                @Override
                                public void run() {
                                    runBackupSave(secret, true);
                                }
                            });
                            return;
                        }
                        if (e2 != null) {
                            toast("失败：" + e2);
                            return;
                        }
                        toast(uploadSummary(r2));
                        loadMe();
                    }
                });
            }
        });
    }

    /** 上传成功后的那句提示：把「这台手里有几组、云端旧包里另有几组」讲清楚。 */
    private String uploadSummary(KeyBackup.SaveResult r) {
        if (r == null) return "已上传";
        if (r.overwrote) return "已覆盖上传，含 " + r.total + " 组（旧那份打不开，里面的密钥已随之丢弃）";
        if (r.old > 0 && r.total > r.local) {
            return "已上传，含 " + r.total + " 组（这台 " + r.local + " 组，云端旧包里另有 " + (r.total - r.local) + " 组一并保留）";
        }
        return "已上传，含 " + r.total + " 组（这台就是这些，云端没有额外可并的）";
    }

    /**
     * 冲突窗口：云端那份备份打不开时，不能闷头覆盖 —— 里面可能是别的设备留下的历史密钥。
     *
     * 默认给的最安全选择是「只记住，不上传」：自动解锁照常生效，云端那份一个字节不动。
     */
    private void showBackupConflictSheet(final String secret, final Runnable onOverwrite) {
        int mine = 0;
        try {
            if (api != null) mine = api.convKeyCount();
        } catch (Exception ignored) {
        }
        LinearLayout card = Ui.column(this);
        card.addView(sheetTitle("云端那份打不开"));
        card.addView(sheetNote("服务器上这个账号已经有一份主密码备份，但它不是用你刚输的这个密码加密的"
                + "（可能早先设过别的密码，或在另一台设备上设过）。\n\n"
                + "直接上传会把那一份整个覆盖掉 —— 里面可能存着这台手机自己没有的那几段历史的钥匙，"
                + "盖掉就再也找不回。\n\n"
                + "这台手机目前掌握 " + mine + " 组会话密钥。"));

        card.addView(primaryButton("只记住，不上传", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                curSheet.dismiss();
                MASTER_SECRET = secret;
                AutoBackup.setSecret(secret);
                rememberMaster(secret);
                toast("已记住，自动解锁可用；云端那份备份没动");
                loadMe();
            }
        }));
        card.addView(ghostButton("覆盖云端那份", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                curSheet.dismiss();
                Ui.sheet(MainActivity.this, "确认覆盖？",
                        "云端那份备份会被这份替换，里面的历史密钥无从找回。\n\n"
                                + "如果你只是想自动解锁，选「只记住，不上传」就够了。",
                        "仍然覆盖", "算了", new Runnable() {
                            @Override
                            public void run() {
                                onOverwrite.run();
                            }
                        });
            }
        }));
        card.addView(ghostButton("取消", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                curSheet.dismiss();
            }
        }));
        showSheet(card);
    }

    private void confirmRestore(final String secret) {
        LinearLayout card = Ui.column(this);
        card.addView(sheetTitle("会覆盖本机身份"));
        card.addView(sheetNote("恢复后本机的设备身份和密钥表都会被备份里那份替换。\n\n"
                + "如果这台手机上有网页端还不知道的新密钥，它们会丢掉。"));
        card.addView(primaryButton("继续恢复", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                curSheet.dismiss();
                runRestore(secret);
            }
        }));
        card.addView(ghostButton("取消", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                curSheet.dismiss();
            }
        }));
        showSheet(card);
    }

    private void runRestore(final String secret) {
        toast("正在取回并解密…");
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                int n = 0;
                try {
                    ensureApi();
                    n = KeyBackup.restore(api, session.userId, secret);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String e2 = err;
                final int n2 = n;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (e2 != null) {
                            toast("失败：" + e2);
                            return;
                        }
                        MASTER_SECRET = secret;
                        LAST_BACKUP_AT = System.currentTimeMillis();
                        AutoBackup.setSecret(secret);
                        rememberMaster(secret);
                        api = null;
                        identity = null;
                        toast("已恢复 " + n2 + " 组会话密钥，正在重载");
                        Intent i = new Intent(MainActivity.this, MainActivity.class);
                        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                        finish();
                    }
                });
            }
        });
    }

    /** 主密码只在进程内：这次输过，就顺手把备份续上一份（5 分钟节流）。 */
    private SharedPreferences prefs() {
        return getSharedPreferences("yaonet_prefs", 0);
    }

    /** 本机默认记住主密码（AndroidKeyStore 加密后存本地），换机后自然失效。 */
    private boolean keepMaster() {
        return prefs().getBoolean("keep_master", true);
    }

    /**
     * 冷启动时把上次记住的主密码取回来。
     * 只影响「能不能自动续备份」，拿不到就当没设过，绝不阻断使用。
     */
    private void unlockRemembered() {
        if (MASTER_SECRET != null) return;
        if (!keepMaster()) return;
        String s = SecretBox.get(this);
        if (s != null && !s.isEmpty()) {
            MASTER_SECRET = s;
            AutoBackup.setSecret(s);
        }
    }

    private boolean keepReady() {
        if (KEEP_READY == null) KEEP_READY = SecretBox.has(this);
        return KEEP_READY;
    }

    /** 设置页状态：已记住（硬件密钥库）/ 已记住（软件兜底）。 */
    private String keepReadyText() {
        return "sw".equals(SecretBox.tier(this)) ? "已记住 · 软件" : "已记住 · 硬件";
    }

    /** 设置页副标题：说明这份副本存在哪一档，坏过就写出真实原因。 */
    private String keepTierText() {
        if (!keepMaster()) return "关闭后每次打开 App 都要重新输主密码";
        if (!SecretBox.has(this)) return "点一下输入一次主密码，之后就自动解锁并续备份";
        if (!keepReady()) {
            return SecretBox.lastError == null
                    ? "这台机器的系统密钥库用不了，点一下重试"
                    : "上次失败：" + SecretBox.lastError;
        }
        return "sw".equals(SecretBox.tier(this))
                ? "系统密钥库不可用，已退回软件加密（防不住能读应用数据的 root）"
                : "用系统密钥库把这台的解锁凭证加密存本地，换机后自动失效";
    }

    private void rememberMaster(String secret) {
        AutoBackup.setSecret(secret);
        if (!keepMaster()) return;
        SecretBox.put(this, secret);
        KEEP_READY = SecretBox.has(this);
    }

    /** 会话页新拿到一把密钥时，转到这里续一份备份。 */
    public static void pokeBackup() {
        MainActivity m = CURRENT;
        if (m == null) return;
        m.unlockRemembered();
        m.autoRefreshBackup();
    }

    private void autoRefreshBackup() {
        if (MASTER_SECRET == null && !AutoBackup.ready()) return;
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    ensureApi();
                    AutoBackup.flush(api, session.userId, identity);
                } catch (Exception ignored) {
                }
            }
        });
    }

    private String shortId(String id) {
        if (id == null || id.isEmpty()) return "未知";
        return id.length() > 6 ? "#" + id.substring(id.length() - 6) : id;
    }

    private void toast(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }

    private void confirmKick(final String id, String name) {
        Ui.sheet(this, "退出这台设备？",
                name + " 会立刻收不到新消息，也解不开之后的内容。",
                "退出", "取消", new Runnable() {
                    @Override
                    public void run() {
                        Ui.io.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    ensureApi();
                                    api.kickDevice(id);
                                } catch (Exception ignored) {
                                }
                                Ui.ui.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        loadMe();
                                    }
                                });
                            }
                        });
                    }
                });
    }

    /** 带右侧值的行（网页 .me-row：左右两端对齐，右侧灰字）。 */
    private LinearLayout meRow2(String label, String sub, String right, int color, View.OnClickListener click) {
        LinearLayout r = Ui.row(this);
        r.setPadding(Ui.dp(this, 14), Ui.dp(this, 13), Ui.dp(this, 14), Ui.dp(this, 13));
        r.setMinimumHeight(Ui.dp(this, 50));
        r.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout col = Ui.column(this);
        col.addView(Ui.text(this, label, 14.5f, color, Typeface.NORMAL));
        if (sub != null && !sub.isEmpty()) {
            TextView s = Ui.text(this, sub, 12, Ui.SUB, Typeface.NORMAL);
            s.setPadding(0, Ui.dp(this, 2), 0, 0);
            col.addView(s);
        }
        r.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (right != null && !right.isEmpty()) {
            TextView v = Ui.text(this, right, 12.5f, Ui.SUB, Typeface.NORMAL);
            v.setSingleLine(true);
            v.setEllipsize(TextUtils.TruncateAt.END);
            v.setGravity(Gravity.END);
            v.setMaxWidth(Ui.dp(this, 190));
            r.addView(v);
        }
        if (click != null) {
            r.setClickable(true);
            r.setOnClickListener(click);
        }
        return r;
    }

    /** 网页 .me-row 左边那枚 26dp 圆角 8 的浅绿图标块 + 标签 + 右侧值。 */
    private LinearLayout meRow3(int icon, String label, String sub, String right, int color,
                                View.OnClickListener click) {
        LinearLayout r = Ui.row(this);
        r.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        r.setMinimumHeight(Ui.dp(this, 50));
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.addView(Ui.meIco(this, icon),
                new LinearLayout.LayoutParams(Ui.dp(this, 26), Ui.dp(this, 26)));
        LinearLayout col = Ui.column(this);
        col.setPadding(Ui.dp(this, 11), 0, 0, 0);
        col.addView(Ui.text(this, label, 14, color, Typeface.BOLD));
        if (sub != null && !sub.isEmpty()) {
            TextView s = Ui.text(this, sub, 12, Ui.SUB, Typeface.NORMAL);
            s.setPadding(0, Ui.dp(this, 2), 0, 0);
            col.addView(s);
        }
        r.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (right != null && !right.isEmpty()) {
            TextView v = Ui.text(this, right, 12.5f, Ui.SUB, Typeface.NORMAL);
            v.setSingleLine(true);
            v.setEllipsize(TextUtils.TruncateAt.END);
            v.setGravity(Gravity.END);
            v.setMaxWidth(Ui.dp(this, 190));
            r.addView(v);
        }
        if (click != null) {
            r.setClickable(true);
            r.setOnClickListener(click);
        }
        return r;
    }

    // ---------------- 新建会话（网页 #sheetNew：单聊 / 群聊 两个 tab） ----------------

    private LinearLayout newResults;
    private TextView newCreate, tabDmView, tabGroupView;
    private EditText newQuery, newGroupTitle;
    private LinearLayout newTitleWrap;
    private final Set<String> picked = new LinkedHashSet<>();
    private String newKind = "dm";
    private List<Object> newPeople = new ArrayList<>();
    private android.app.Dialog newDlg;

    /** 首页右上角的「⋯」：扫一扫、新建会话、新的朋友、设置，一屏之内够用了。 */
    private void openHomeMenu() {
        final Ui.Sheet sh = Ui.newSheet(this);
        LinearLayout head = Ui.row(this);
        TextView t = Ui.text(this, "更多", 15.5f, Ui.SUB, Ui.W600);
        head.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sh.body.addView(head);

        LinearLayout g1 = Ui.column(this);
        LinearLayout.LayoutParams gl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gl.topMargin = Ui.dp(this, 10);
        sh.body.addView(g1, gl);

        g1.addView(menuRow(Ui.IC_QR, "扫一扫", "扫群二维码加入群聊", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sh.d.dismiss();
                startActivity(new Intent(MainActivity.this, ScanActivity.class));
            }
        }));
        g1.addView(Ui.hLine(this));
        g1.addView(menuRow(Ui.IC_ADD, "新建会话", "单聊或群聊", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sh.d.dismiss();
                openNewSheet();
            }
        }));
        g1.addView(Ui.hLine(this));
        g1.addView(menuRow(Ui.IC_PEOPLE, "新的朋友", "好友申请与群邀请", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sh.d.dismiss();
                openFriendReqs();
            }
        }));
        g1.addView(Ui.hLine(this));
        g1.addView(menuRow(Ui.IC_ME, "设置", "资料、备份、通话与通知", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sh.d.dismiss();
                selectTab(TAB_ME);
            }
        }));
        sh.show();
    }

    private View menuRow(int icon, String label, String sub, View.OnClickListener click) {
        LinearLayout r = Ui.row(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(Ui.dp(this, 14), Ui.dp(this, 13), Ui.dp(this, 14), Ui.dp(this, 13));
        r.setBackground(Ui.pressable(0x00000000, 0x0D000000, 0, this));
        View ic = Ui.icon(this, icon, 20, Ui.ACCENT);
        r.addView(ic);
        LinearLayout col = Ui.column(this);
        col.setPadding(Ui.dp(this, 12), 0, 0, 0);
        col.addView(Ui.text(this, label, 15.5f, Ui.TEXT, Ui.W600));
        if (sub != null) col.addView(Ui.text(this, sub, 12, Ui.SUB, Typeface.NORMAL));
        r.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        r.setOnClickListener(click);
        return r;
    }

    private void openNewSheet() {
        picked.clear();
        newKind = "dm";
        newPeople = new ArrayList<>();
        android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        newDlg = d;

        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 14));

        TextView title = Ui.text(this, "新建会话", 17.5f, Ui.TEXT, Typeface.BOLD);
        title.setLetterSpacing(-0.01f);
        card.addView(title);

        LinearLayout tabs = Ui.row(this);
        tabs.setBackground(Ui.round(Ui.FIELD, 12, this));
        tabs.setPadding(Ui.dp(this, 3), Ui.dp(this, 3), Ui.dp(this, 3), Ui.dp(this, 3));
        tabDmView = tabChip("单聊");
        tabGroupView = tabChip("群聊");
        tabs.addView(tabDmView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabs.addView(tabGroupView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = Ui.dp(this, 12);
        card.addView(tabs, tlp);
        tabDmView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setKind("dm");
            }
        });
        tabGroupView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setKind("group");
            }
        });

        newTitleWrap = Ui.column(this);
        newGroupTitle = makeField("群名（不填就叫「新群聊」）");
        newTitleWrap.addView(newGroupTitle);
        newTitleWrap.setVisibility(View.GONE);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        glp.topMargin = Ui.dp(this, 10);
        card.addView(newTitleWrap, glp);

        newQuery = makeField("搜用户名或昵称");
        newQuery.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int st, int c, int a) {
            }

            @Override
            public void onTextChanged(CharSequence s, int st, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                loadPeople(s.toString().trim());
            }
        });
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qlp.topMargin = Ui.dp(this, 10);
        card.addView(newQuery, qlp);

        ScrollView sc = new ScrollView(this);
        newResults = Ui.column(this);
        newResults.setPadding(0, Ui.dp(this, 6), 0, 0);
        sc.addView(newResults);
        card.addView(sc, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        newCreate = Ui.text(this, "创建单聊", 15, 0xFFFFFFFF, Typeface.BOLD);
        newCreate.setGravity(Gravity.CENTER);
        newCreate.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 16, this));
        newCreate.setPadding(0, Ui.dp(this, 13), 0, Ui.dp(this, 13));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = Ui.dp(this, 8);
        newCreate.setLayoutParams(clp);
        newCreate.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doCreate();
            }
        });
        card.addView(newCreate);

        TextView hint = Ui.text(this, "只能搜到登录过 IM 的账号。", 11.5f, Ui.SUB, Typeface.NORMAL);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, Ui.dp(this, 8), 0, 0);
        card.addView(hint);

        d.setContentView(card);
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics m = getResources().getDisplayMetrics();
            w.setLayout((int) (m.widthPixels * 0.92f), (int) (m.heightPixels * 0.74f));
        }
        d.setCanceledOnTouchOutside(true);
        d.show();
        setKind("dm");
        loadPeople("");
    }

    private TextView tabChip(String label) {
        TextView t = Ui.text(this, label, 13.5f, Ui.SUB, Typeface.BOLD);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        return t;
    }

    private void setKind(String kind) {
        newKind = kind;
        boolean dm = "dm".equals(kind);
        tabDmView.setTextColor(dm ? Ui.TEXT : Ui.SUB);
        tabDmView.setBackground(dm ? Ui.round(0xFFFFFFFF, 9, this) : null);
        tabGroupView.setTextColor(dm ? Ui.SUB : Ui.TEXT);
        tabGroupView.setBackground(dm ? null : Ui.round(0xFFFFFFFF, 9, this));
        if (newTitleWrap != null) newTitleWrap.setVisibility(dm ? View.GONE : View.VISIBLE);
        if (!dm) {
            // 群聊可以多选，单聊只能选一个
        } else if (picked.size() > 1) {
            String keep = picked.iterator().next();
            picked.clear();
            picked.add(keep);
        }
        if (newResults != null) renderPeople(newPeople);
        refreshCreate();
    }

    private void refreshCreate() {
        if (newCreate == null) return;
        boolean dm = "dm".equals(newKind);
        boolean can = dm ? picked.size() == 1 : picked.size() >= 1;
        newCreate.setText(dm ? "创建单聊" : "创建群聊（" + picked.size() + " 人）");
        newCreate.setAlpha(can ? 1f : 0.45f);
    }

    private void loadPeople(final String q) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                final List<Object> got = new ArrayList<>();
                try {
                    ensureApi();
                    got.addAll(api.searchUsers(q, q.isEmpty()));
                } catch (Exception ignored) {
                }
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        newPeople = got;
                        renderPeople(got);
                    }
                });
            }
        });
    }

    private void renderPeople(List<Object> people) {
        if (newResults == null) return;
        newResults.removeAllViews();
        List<Object> real = new ArrayList<>();
        for (Object o : people) {
            Map<String, Object> u = ImApi.asMap(o);
            String id = Json.str(u.get("id"), "");
            if (id.isEmpty() || id.equals(session.userId)) continue;
            real.add(o);
        }
        if (real.isEmpty()) {
            TextView t = Ui.text(this, "没找到人", 13.5f, Ui.SUB, Typeface.NORMAL);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, Ui.dp(this, 28), 0, 0);
            newResults.addView(t);
            return;
        }
        for (Object o : real) {
            final Map<String, Object> u = ImApi.asMap(o);
            final String id = Json.str(u.get("id"), "");
            final String un = Json.str(u.get("username"), "");
            String nick = Json.str(u.get("nickname"), "");
            final String show = nick.isEmpty() ? un : nick;
            final boolean on = picked.contains(id);

            LinearLayout row = Ui.row(this);
            row.setBackground(Ui.pressable(on ? Ui.ACCENT_SOFT : 0x00000000, 0xFFF1EFE9, 12, this));
            row.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
            row.setGravity(Gravity.CENTER_VERTICAL);
            Ui.AvatarView av = new Ui.AvatarView(this, show, Ui.dp(this, 32));
            av.setAvatar(Json.str(u.get("avatar"), ""));
            row.addView(av);
            LinearLayout col = Ui.column(this);
            col.setPadding(Ui.dp(this, 10), 0, 0, 0);
            col.addView(Ui.text(this, show, 14, Ui.TEXT, Typeface.BOLD));
            TextView sub = Ui.text(this, "@" + un, 11.5f, Ui.SUB, Typeface.NORMAL);
            sub.setPadding(0, Ui.dp(this, 1), 0, 0);
            col.addView(sub);
            row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            FrameLayout mark = new FrameLayout(this);
            if (on) {
                mark.setBackground(Ui.round(Ui.ACCENT, 99, this));
                mark.addView(Ui.icon(this, Ui.IC_CHECK, 12, 0xFFFFFFFF),
                        new FrameLayout.LayoutParams(Ui.dp(this, 12), Ui.dp(this, 12), Gravity.CENTER));
            } else {
                mark.setBackground(Ui.roundStroke(0xFFFFFFFF, 0xFFCFCCC4, 99, this));
            }
            row.addView(mark, new LinearLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20)));

            row.setClickable(true);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    togglePick(id);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = Ui.dp(this, 4);
            newResults.addView(row, lp);
        }
    }

    private void togglePick(String id) {
        if ("dm".equals(newKind)) {
            picked.clear();
            picked.add(id);
        } else if (picked.contains(id)) {
            picked.remove(id);
        } else {
            picked.add(id);
        }
        renderPeople(newPeople);
        refreshCreate();
    }

    private void doCreate() {
        final boolean dm = "dm".equals(newKind);
        if (dm && picked.size() != 1) return;
        if (!dm && picked.isEmpty()) return;
        final List<String> ids = new ArrayList<>(picked);
        final String gtitle = newGroupTitle.getText().toString().trim();
        // 先记下对方名字/头像，建完会话要带给聊天页
        String peerName = "", peerAvatar = "";
        for (Object o : newPeople) {
            Map<String, Object> u = ImApi.asMap(o);
            if (ids.size() == 1 && ids.get(0).equals(Json.str(u.get("id"), ""))) {
                String nick = Json.str(u.get("nickname"), "");
                peerName = nick.isEmpty() ? Json.str(u.get("username"), "") : nick;
                peerAvatar = Json.str(u.get("avatar"), "");
            }
        }
        final String pname = peerName, pavatar = peerAvatar;
        newCreate.setEnabled(false);
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String convId = null, err = null;
                try {
                    ensureApi();
                    convId = dm ? api.openDm(ids.get(0)) : api.openGroup(gtitle, ids);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String cid = convId;
                final String e2 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        newCreate.setEnabled(true);
                        if (e2 != null || cid == null || cid.isEmpty()) {
                            toast("建会话失败：" + e2);
                            return;
                        }
                        if (newDlg != null) newDlg.dismiss();
                        reload();
                        openConv(cid, dm ? pname : (gtitle.isEmpty() ? "新群聊" : gtitle),
                                dm ? pavatar : "", dm ? "dm" : "group");
                    }
                });
            }
        });
    }

    private void openConv(String convId, String title, String avatar, String kind) {
        Intent it = new Intent(this, ChatActivity.class);
        it.putExtra("conv", convId);
        it.putExtra("title", title);
        it.putExtra("avatar", avatar);
        it.putExtra("kind", kind);
        startActivity(it);
    }

    private EditText makeField(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(Ui.SUB);
        e.setTextColor(Ui.TEXT);
        e.setTextSize(14.5f);
        e.setSingleLine(true);
        e.setBackground(Ui.roundStroke(0xFFFFFFFF, Ui.LINE, 14, this));
        e.setPadding(Ui.dp(this, 13), Ui.dp(this, 10), Ui.dp(this, 13), Ui.dp(this, 10));
        e.setIncludeFontPadding(false);
        return e;
    }

    // ---------------- 下载中心（网页 dlInfo / renderDlState 的安卓等价物） ----------------
    //
    // 上一版有三个坑，都是「点了像没反应」的来源：
    //   1) 失败只弹一个 toast，滑走就没了，用户不知道为什么没下下来；
    //   2) 下载结束调用 loadMe() 整个重建我页，滚动位置回顶、进度条瞬间消失；
    //   3) 中断留下的 .part 半截文件没人清，下次校验必然对不上字节数。
    // 现在：进度直接长在页面上、失败原因常驻、开始前先清 .part、每个文件重试 3 次。

    private static final String K_ASR_ERR = "asr_last_error";

    private boolean dlBusy = false;
    private TextView dlErrVal, dlProgVal;
    private View dlTrackRow;
    private android.widget.ProgressBar dlMeBar;
    private long dlLastPaint = 0;
    private String dlCurFile = "";
    /** 正在下载的是哪个模型（null = 没在下）。 */
    private String dlModelId = null;
    private LinearLayout voiceRows;
    private LinearLayout voiceLangRow;
    private final java.util.HashMap<String, TextView> vBtn = new java.util.HashMap<>();
    private final java.util.HashMap<String, TextView> vSub = new java.util.HashMap<>();
    /** 每行的外壳：折叠时把用不上的语种收起来，只留已下载和选中的。 */
    private final java.util.HashMap<String, View> vRow = new java.util.HashMap<>();
    private final java.util.HashMap<String, View> vLine = new java.util.HashMap<>();
    /** 是否展开全部 38 种语种。 */
    private boolean voiceAll = false;
    private TextView vMore;

    private String dlErr() {
        return getSharedPreferences("yaonet_prefs", MODE_PRIVATE).getString(K_ASR_ERR, "");
    }

    private void dlErr(String msg) {
        getSharedPreferences("yaonet_prefs", MODE_PRIVATE).edit()
                .putString(K_ASR_ERR, msg == null ? "" : msg).apply();
    }

    private void buildVoiceRow(final AsrModel m, int idx) {
        if (voiceRows == null) return;
        View sep = null;
        if (idx > 0) {
            sep = Ui.hLine(this);
            voiceRows.addView(sep);
        }

        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(this, 14), Ui.dp(this, 11), Ui.dp(this, 14), Ui.dp(this, 11));
        row.setBackground(Ui.pressable(0x00000000, 0xFFF5F3EF, 0, this));

        LinearLayout col = Ui.column(this);
        TextView nm = Ui.text(this, m.name, 14.5f, Ui.TEXT, Ui.W600);
        nm.setLetterSpacing(-0.01f);
        TextView sub = Ui.text(this, "", 11.5f, Ui.SUB, Ui.W400);
        sub.setPadding(0, Ui.dp(this, 2), 0, 0);
        sub.setSingleLine(true);
        col.addView(nm);
        col.addView(sub);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView btn = Ui.text(this, "下载", 12f, 0xFFFFFFFF, Ui.W600);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.leftMargin = Ui.dp(this, 10);
        row.addView(btn, blp);

        View.OnClickListener tap = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onVoiceTap(m);
            }
        };
        row.setOnClickListener(tap);
        btn.setOnClickListener(tap);

        vBtn.put(m.id, btn);
        vSub.put(m.id, sub);
        vRow.put(m.id, row);
        if (sep != null) vLine.put(m.id, sep);
        voiceRows.addView(row);
    }

    /** 点一行：下好的直接切成它，没下的就地开始下。 */
    private void onVoiceTap(AsrModel m) {
        if (dlBusy) {
            AsrModel cur = AsrModel.byId(dlModelId == null ? AsrModel.DEF : dlModelId);
            toast("正在下「" + cur.name + "」，等这一轮完");
            return;
        }
        if (AsrDownload.complete(this, m)) {
            if (!AsrModel.selId(this).equals(m.id)) {
                AsrModel.select(this, m.id);
                SherpaAsr.dropCache();
                toast("已切到「" + m.name + "」");
                paintVoice();
            } else {
                openDownloadSheet();
            }
            return;
        }
        startDl(m);
    }

    private void dlTap() {
        if (dlBusy) {
            toast("正在下载，进度就在下面");
            return;
        }
        AsrModel m = AsrModel.sel(this);
        if (AsrDownload.complete(this, m)) {
            openDownloadSheet();
            return;
        }
        startDl(m);
    }

    /** 唯一的下进入口：就地下，不重建页面。 */
    private void startDl(final AsrModel m) {
        if (dlBusy) return;
        dlBusy = true;
        dlModelId = m.id;
        dlCurFile = "";
        dlErr("");
        if (dlTrackRow != null) dlTrackRow.setVisibility(View.VISIBLE);
        if (dlErrVal != null) dlErrVal.setVisibility(View.GONE);
        if (dlProgVal != null) dlProgVal.setVisibility(View.VISIBLE);
        paintVoice();
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String fail = null;
                try {
                    AsrDownload.download(MainActivity.this, m, new AsrDownload.Progress() {
                        @Override
                        public void onTick(final long done, final long total, final int index, final String nm) {
                            long now = System.currentTimeMillis();
                            if (now - dlLastPaint < 150 && done < total) return;
                            dlLastPaint = now;
                            final int permille = total <= 0 ? 0 : (int) (done * 1000L / total);
                            Ui.ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (dlMeBar != null) dlMeBar.setProgress(permille);
                                    dlCurFile = nm;
                                    if (dlProgVal != null) {
                                        dlProgVal.setText("正在下 " + nm + "（第 " + (index + 1) + "/"
                                                + m.files.length + " 个）· "
                                                + AsrDownload.human(done) + " / " + AsrDownload.human(total));
                                    }
                                    paintVoice();
                                }
                            });
                        }

                        @Override
                        public void onFile(final int index, final String nm, final long size) {
                            Ui.ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    dlCurFile = nm;
                                    if (dlProgVal != null) {
                                        dlProgVal.setText("正在下 " + nm + "（第 " + (index + 1) + "/"
                                                + m.files.length + " 个 · " + AsrDownload.human(size) + "）");
                                    }
                                    paintVoice();
                                }
                            });
                        }
                    });
                } catch (Exception e) {
                    fail = e.getMessage();
                }
                final String f = fail;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        dlBusy = false;
                        dlModelId = null;
                        if (f == null) {
                            dlErr("");
                            // 下完就切过去：用户点这个模型本来就是要用它
                            AsrModel.select(MainActivity.this, m.id);
                            SherpaAsr.dropCache();
                            toast("「" + m.name + "」下好了，已切过去");
                        } else {
                            dlErr(f);
                            toast("下载没完成：" + f);
                        }
                        paintVoice();
                    }
                });
            }
        });
    }

    /** 模型列表每一行的状态：使用中 / 使用 / 下载 / 下载中。 */
    private void paintVoice() {
        if (voiceRows == null) return;
        String sel = AsrModel.selId(this);
        for (AsrModel m : AsrModel.ALL) {
            TextView btn = vBtn.get(m.id);
            TextView sub = vSub.get(m.id);
            if (btn == null || sub == null) continue;
            boolean done = AsrDownload.complete(this, m);
            int ok = AsrDownload.okCount(this, m);
            boolean mine = m.id.equals(sel);
            boolean busy = dlBusy && m.id.equals(dlModelId);

            String state;
            if (busy) {
                state = AsrDownload.human(AsrDownload.localBytes(this, m)) + " / " + AsrDownload.human(m.total());
            } else if (done) {
                state = AsrDownload.human(m.total()) + (mine ? "" : " · 已下载");
            } else if (ok > 0) {
                state = AsrDownload.human(m.total()) + " · 下了一半 " + ok + "/" + m.files.length;
            } else {
                state = AsrDownload.human(m.total());
            }
            sub.setText(m.kind + " · " + state);
            sub.setTextColor(mine ? Ui.ACCENT : Ui.SUB);

            // 折叠时：只有「用着的」「下好的」「正在下的」留在列表里
            boolean show = voiceAll || mine || done || busy;
            View rowV = vRow.get(m.id);
            if (rowV != null) rowV.setVisibility(show ? View.VISIBLE : View.GONE);

            if (busy) {
                btn.setText("下载中");
                btn.setTextColor(Ui.SUB);
                btn.setBackground(Ui.round(Ui.FIELD, 13, this));
            } else if (mine && done) {
                btn.setText("使用中");
                btn.setTextColor(Ui.ACCENT);
                btn.setBackground(Ui.round(Ui.FIELD, 13, this));
            } else if (done) {
                btn.setText("使用");
                btn.setTextColor(0xFFFFFFFF);
                btn.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 13, this));
            } else if (ok > 0) {
                btn.setText("继续");
                btn.setTextColor(0xFFFFFFFF);
                btn.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 13, this));
            } else {
                btn.setText("下载");
                btn.setTextColor(0xFFFFFFFF);
                btn.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 13, this));
            }
        }

        // 分隔线跟着「上一行是否可见」走，不然收起后会留一条悬空的线
        boolean prevShown = false;
        for (AsrModel m : AsrModel.ALL) {
            View rowV = vRow.get(m.id);
            View lineV = vLine.get(m.id);
            if (rowV == null) continue;
            boolean vis = rowV.getVisibility() == View.VISIBLE;
            if (lineV != null) lineV.setVisibility(vis && prevShown ? View.VISIBLE : View.GONE);
            if (vis) prevShown = true;
        }

        if (vMore != null) {
            int hidden = 0;
            for (AsrModel m : AsrModel.ALL) {
                if (!voiceAll && !m.id.equals(sel) && !AsrDownload.complete(this, m)) hidden++;
            }
            if (voiceAll) {
                vMore.setText("收起没在用的语种");
            } else if (hidden > 0) {
                vMore.setText("展开全部语种（TinyASR 38 种 · Whisper 99 语言）");
            } else {
                vMore.setText("收起 / 展开语种");
            }
        }

        AsrModel cur = AsrModel.sel(this);
        boolean done = AsrDownload.complete(this, cur);
        long have = AsrDownload.localBytes(this, cur);
        if (dlTrackRow != null) {
            dlTrackRow.setVisibility(dlBusy || (have > 0 && !done) ? View.VISIBLE : View.GONE);
        }
        if (dlMeBar != null) {
            dlMeBar.setProgress(cur.total() <= 0 ? 0 : (int) (have * 1000L / cur.total()));
        }
        if (dlProgVal != null) {
            boolean show = dlBusy || (have > 0 && !done);
            dlProgVal.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show && !dlBusy) {
                dlProgVal.setText("「" + cur.name + "」没下完："
                        + AsrDownload.okCount(this, cur) + "/" + cur.files.length
                        + " 个文件 · " + AsrDownload.human(have) + " / " + AsrDownload.human(cur.total())
                        + "，点「继续」接着下");
            }
        }
        if (voiceLangRow != null) {
            AsrModel curM = AsrModel.sel(this);
            String[] ps = AsrModel.packLangs(curM);
            boolean multi = "whisper".equals(sel) || (ps != null && ps.length > 1);
            voiceLangRow.setVisibility(multi ? View.VISIBLE : View.GONE);
            TextView rv = rightOf(voiceLangRow);
            if (rv != null) rv.setText(AsrModel.langNameFor(this, curM));
        }
        if (dlErrVal != null) {
            String err = dlErr();
            boolean show = !err.isEmpty() && !dlBusy;
            dlErrVal.setVisibility(show ? View.VISIBLE : View.GONE);
            dlErrVal.setText(show ? "上次没下完：" + err + "（点这里看是哪个文件）" : "");
        }
    }

    /** 选 Whisper 的识别语言：一列单选，点完立刻生效（引擎下次重建时用新语言）。 */
    private void openLangSheet() {
        final android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 8));

        final AsrModel lm = AsrModel.sel(this);
        TextView t = Ui.text(this, "识别语言", 17f, Ui.TEXT, Ui.W800);
        card.addView(t);
        TextView note = Ui.text(this, lm.tiny
                        ? "这个包里含几种语言，选哪个就按哪个认；换语言会重建引擎，下次按话筒生效。"
                        : "「自动识别」对整句还行，短句容易判错；指定语言会更准。",
                12f, Ui.SUB, Ui.W400);
        note.setPadding(0, Ui.dp(this, 5), 0, Ui.dp(this, 10));
        card.addView(note);

        android.widget.ScrollView sc = new android.widget.ScrollView(this);
        LinearLayout list = Ui.column(this);
        final String[] codes;
        final String[] names;
        String[] ps = AsrModel.packLangs(lm);
        if (ps != null) {
            codes = ps;
            names = new String[ps.length];
            for (int i = 0; i < ps.length; i++) names[i] = AsrModel.cn(ps[i]);
        } else {
            codes = AsrModel.LANG_CODES;
            names = AsrModel.LANG_NAMES;
        }
        final String cur = AsrModel.langFor(this, lm);
        for (int i = 0; i < codes.length; i++) {
            final String code = codes[i];
            final String nm = names[i];
            if (i > 0) list.addView(Ui.hLine(this));
            LinearLayout row = Ui.row(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(Ui.dp(this, 4), Ui.dp(this, 13), Ui.dp(this, 4), Ui.dp(this, 13));
            row.setBackground(Ui.pressable(0x00000000, 0xFFF5F3EF, 0, this));
            row.addView(Ui.text(this, nm, 14.5f,
                    code.equals(cur) ? Ui.ACCENT : Ui.TEXT,
                    code.equals(cur) ? Ui.W700 : Ui.W500),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (code.equals(cur)) {
                row.addView(Ui.text(this, "✓", 14f, Ui.ACCENT, Ui.W700));
            }
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    AsrModel.setLangFor(MainActivity.this, lm, code);
                    SherpaAsr.dropCache();
                    d.dismiss();
                    paintVoice();
                    toast("识别语言：已选「" + nm + "」");
                }
            });
            list.addView(row);
        }
        sc.addView(list);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 360));
        card.addView(sc, slp);

        TextView close = Ui.text(this, "关闭", 14.5f, Ui.SUB, Ui.W600);
        close.setGravity(Gravity.CENTER);
        close.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 6));
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        card.addView(close);

        d.setContentView(card);
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            d.getWindow().setLayout(Ui.dp(this, 320), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
    }

    /** 诊断弹层：逐文件列清有没有、多大，顺带给「清空重来」。 */
    private void openDownloadSheet() {
        final android.app.Dialog d = new android.app.Dialog(this);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(0xFFFFFFFF, 20, this));
        card.setPadding(Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 12));

        TextView t = Ui.text(this, "语音识别资源", 17.5f, Ui.TEXT, Ui.W800);
        t.setLetterSpacing(-0.01f);
        card.addView(t);

        TextView note = Ui.text(this,
                "一共 " + AsrDownload.human(AsrModel.sel(this).total())
                        + "。下完存在本机，说话出字全在本机算，音频不出设备。",
                12.5f, Ui.SUB, Ui.W400);
        note.setLineSpacing(Ui.dp(this, 3), 1.12f);
        note.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 12));
        card.addView(note);

        String err = dlErr();
        if (!err.isEmpty()) {
            TextView eb = Ui.text(this, "上次失败：" + err, 11.5f, 0xFFB4453C, Ui.W600);
            eb.setLineSpacing(Ui.dp(this, 2), 1.1f);
            eb.setPadding(0, 0, 0, Ui.dp(this, 10));
            card.addView(eb);
        }

        TextView list = Ui.text(this, AsrDownload.diag(this), 10.5f, Ui.SUB, Ui.W400);
        list.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        list.setLineSpacing(Ui.dp(this, 2.5f), 1.08f);
        list.setPadding(Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10));
        list.setBackground(Ui.round(Ui.FIELD, 12, this));
        card.addView(list);

        final AsrModel pm = AsrModel.sel(this);
        boolean done = AsrDownload.complete(this, pm);
        TextView main = Ui.text(this, dlBusy ? "正在下载…"
                        : (done ? "重新下载「" + pm.name + "」" : "继续下载「" + pm.name + "」"),
                15, 0xFFFFFFFF, Ui.W700);
        main.setGravity(Gravity.CENTER);
        main.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 16, this));
        main.setPadding(0, Ui.dp(this, 13), 0, Ui.dp(this, 13));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = Ui.dp(this, 12);
        main.setLayoutParams(mlp);
        main.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
                if (dlBusy) {
                    toast("正在下载，看这一行下面的进度");
                    return;
                }
                AsrModel mm = AsrModel.sel(MainActivity.this);
                if (AsrDownload.complete(MainActivity.this, mm)) AsrDownload.clear(MainActivity.this, mm);
                paintVoice();
                startDl(mm);
            }
        });
        card.addView(main);

        TextView wipe = Ui.text(this, "清空本机文件", 14.5f, 0xFFB4453C, Ui.W600);
        wipe.setGravity(Gravity.CENTER);
        wipe.setBackground(Ui.pressable(Ui.FIELD, 0xFFE7E4DE, 16, this));
        wipe.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12));
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wlp.topMargin = Ui.dp(this, 8);
        wipe.setLayoutParams(wlp);
        wipe.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (dlBusy) {
                    toast("先等这一轮结束");
                    return;
                }
                AsrDownload.clear(MainActivity.this, AsrModel.sel(MainActivity.this));
                dlErr("");
                paintVoice();
                d.dismiss();
                toast("本机的语音模型已清空");
            }
        });
        card.addView(wipe);

        TextView close = Ui.text(this, "关闭", 14.5f, Ui.SUB, Ui.W600);
        close.setGravity(Gravity.CENTER);
        close.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 6));
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        card.addView(close);

        d.setContentView(card);
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics m = getResources().getDisplayMetrics();
            w.setLayout((int) (m.widthPixels * 0.92f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.setCanceledOnTouchOutside(true);
        d.show();
    }

    // ---------------- 从旧设备接收（不扫码：请求 + 旧设备一键同意） ----------------

    private void openReceiveSheet() {
        final Ui.Sheet sh = Ui.newSheet(this);
        sh.body.addView(sheetTitle("从旧设备接收"));
        sh.body.addView(sheetNote("在旧手机上打开 YAONET，会弹一条「新设备请求接收密钥」，点同意就会把全部会话密钥发过来。"
                + "\n\n密钥在旧手机上用这台设备的公钥加密后再上传，服务器全程只有密文、打不开。"));
        final TextView state = Ui.text(this, "正在发送请求…", 13.5f, Ui.SUB, Typeface.NORMAL);
        state.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 4));
        sh.body.addView(state);
        sh.body.addView(actionRow(Ui.IC_REFRESH, "重新发一次请求",
                "旧手机没反应时点这个（十分钟内有效）",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        beginPair(sh, state);
                    }
                }));
        sh.show();
        beginPair(sh, state);
    }

    private void beginPair(final Ui.Sheet sh, final TextView state) {
        state.setText("正在发送请求…");
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String id = null, err = null;
                try {
                    ensureApi();
                    id = api.pairStart(identity.pubJwkJson, identity.name);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String pid = id;
                final String e1 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (e1 != null) {
                            state.setText("发起失败：" + e1);
                            return;
                        }
                        state.setText("已发出，等旧手机确认…");
                        pollPair(pid, sh, state, 0);
                    }
                });
            }
        });
    }

    private void pollPair(final String pairId, final Ui.Sheet sh, final TextView state, final int round) {
        if (round > 200) {   // 约 5 分钟
            state.setText("等太久了。确认旧手机在线后，点下面重新发一次。");
            return;
        }
        Ui.ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                Ui.io.execute(new Runnable() {
                    @Override
                    public void run() {
                        Map<String, Object> r = null;
                        String err = null;
                        try {
                            ensureApi();
                            r = api.pairStatus(pairId);
                        } catch (Exception e) {
                            err = e.getMessage();
                        }
                        final Map<String, Object> res = r;
                        final String e2 = err;
                        Ui.ui.post(new Runnable() {
                            @Override
                            public void run() {
                                if (e2 != null) {
                                    state.setText("查询失败：" + e2);
                                    return;
                                }
                                String st = Json.str(res.get("status"), "");
                                if (!"ready".equals(st)) {
                                    pollPair(pairId, sh, state, round + 1);
                                    return;
                                }
                                state.setText("已收到密钥，正在解开…");
                                applyPair(pairId, res, state, sh);
                            }
                        });
                    }
                });
            }
        }, 1500);
    }

    private void applyPair(final String pairId, final Map<String, Object> res,
                           final TextView state, final Ui.Sheet sh) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                int n = 0;
                String err = null;
                try {
                    ensureApi();
                    String fromPub = Json.str(res.get("from_pub"), "");
                    byte[] iv = Crypto.unb64(Json.str(res.get("iv"), ""));
                    byte[] blob = Crypto.unb64(Json.str(res.get("blob"), ""));
                    javax.crypto.spec.SecretKeySpec k = Crypto.wrapKey(identity.priv,
                            Crypto.pubFromJwk(Json.obj(fromPub)), "pair:" + pairId);
                    byte[] plain = Crypto.aesGcmDecrypt(k, iv, blob);
                    Object parsed = Json.parse(new String(plain, "UTF-8"));
                    if (!(parsed instanceof List)) throw new IllegalStateException("包格式不对");
                    Map<String, String> merged = new LinkedHashMap<>(api.snapshotKeys());
                    for (Object o : (List<?>) parsed) {
                        Map<String, Object> it = ImApi.asMap(o);
                        String c = Json.str(it.get("c"), "");
                        String key = Json.str(it.get("k"), "");
                        long e = Json.num(it.get("e"), 0);
                        if (c.isEmpty() || key.isEmpty() || e <= 0) continue;
                        merged.put(c + ":" + e, key);
                        n++;
                    }
                    api.replaceKeys(merged);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final int cnt = n;
                final String e3 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (e3 != null) {
                            state.setText("解不开：" + e3);
                            return;
                        }
                        state.setText("已接收 " + cnt + " 组会话密钥，历史消息可以读了。");
                        toast("接收完成：" + cnt + " 组密钥");
                        reload();
                        sh.dismiss();
                    }
                });
            }
        });
    }

    // ---------------- 旧设备这边：同意把密钥交出去 ----------------

    /** 收到 pairreq（可能是前台推送，也可能是点了通知进来的）。 */
    /** 点「新设备请求」那条通知进来时，通知里带着 pair id。 */
    private void handlePairIntent(Intent i) {
        if (i == null) return;
        String pid = i.getStringExtra("pair");
        if (pid == null || pid.isEmpty()) return;
        i.removeExtra("pair");
        showPairRequest(pid, i.getStringExtra("pair_pub"), i.getStringExtra("pair_name"));
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handlePairIntent(intent);
    }

    void showPairRequest(final String pairId, final String newPub, final String newName) {
        if (pairId == null || pairId.isEmpty() || newPub == null || newPub.isEmpty()) return;
        final String who = newName == null || newName.isEmpty() ? "一台新设备" : newName;
        final Ui.Sheet sh = Ui.newSheet(this);
        sh.body.addView(sheetTitle("新设备请求接收密钥"));
        sh.body.addView(sheetNote("「" + who + "」想接收这台的聊天密钥。同意后，它就能读到你全部历史消息。\n\n"
                + "只有你本人正在换设备时才点同意。"));
        sh.body.addView(actionRow(Ui.IC_SAVE, "同意并发送",
                "把这台的会话密钥用「" + who + "」的公钥加密后交给它",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        sh.dismiss();
                        deliverPair(pairId, newPub);
                    }
                }));
        sh.body.addView(actionRow(Ui.IC_BACK, "不是我操作的，拒绝", null,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        sh.dismiss();
                    }
                }));
        sh.show();
    }

    private void deliverPair(final String pairId, final String newPub) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                int n = 0;
                try {
                    ensureApi();
                    Map<String, String> keys = api.snapshotKeys();
                    if (keys.isEmpty()) throw new IllegalStateException("这台还没有会话密钥");
                    List<Object> bundle = new ArrayList<>();
                    for (Map.Entry<String, String> e : keys.entrySet()) {
                        int p = e.getKey().lastIndexOf(':');
                        if (p <= 0) continue;
                        Map<String, Object> it = new LinkedHashMap<>();
                        it.put("c", e.getKey().substring(0, p));
                        it.put("e", Long.parseLong(e.getKey().substring(p + 1)));
                        it.put("k", e.getValue());
                        bundle.add(it);
                    }
                    javax.crypto.spec.SecretKeySpec k = Crypto.wrapKey(identity.priv,
                            Crypto.pubFromJwk(Json.obj(newPub)), "pair:" + pairId);
                    byte[] iv = Crypto.random(12);
                    byte[] blob = Crypto.aesGcmEncrypt(k, iv,
                            Json.write(bundle).getBytes("UTF-8"));
                    api.pairProvide(pairId, Crypto.b64(blob), Crypto.b64(iv), identity.pubJwkJson);
                    n = bundle.size();
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final int cnt = n;
                final String e4 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        toast(e4 != null ? ("发送失败：" + e4) : ("已把这台的 " + cnt + " 组密钥交给新设备"));
                    }
                });
            }
        });
    }

    private TextView sectionLabel(String s) {
        TextView t = Ui.text(this, s, 11.5f, Ui.SUB, Ui.W800);   // 网页 .me-sec：800 / 11.5 / .08em
        t.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), 0, Ui.dp(this, 6));
        t.setLetterSpacing(0.08f);
        return t;
    }

    private LinearLayout groupBox() {
        LinearLayout g = Ui.column(this);
        g.setBackground(Ui.round(Ui.FIELD, 14, this));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, 16);
        lp.rightMargin = Ui.dp(this, 16);
        g.setLayoutParams(lp);
        return g;
    }

    private LinearLayout meRow(String label, String sub, int color, View.OnClickListener click) {
        LinearLayout r = Ui.row(this);
        r.setPadding(Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14));
        LinearLayout col = Ui.column(this);
        col.addView(Ui.text(this, label, 15, color, Typeface.NORMAL));
        if (sub != null && !sub.isEmpty()) {
            TextView s = Ui.text(this, sub, 12, Ui.SUB, Typeface.NORMAL);
            s.setPadding(0, Ui.dp(this, 2), 0, 0);
            col.addView(s);
        }
        r.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        r.setClickable(true);
        r.setOnClickListener(click);
        return r;
    }

    private LinearLayout buildDock() {
        LinearLayout wrap = Ui.column(this);
        wrap.addView(Ui.hLine(this));
        dock = Ui.row(this);
        dock.setBackgroundColor(Ui.CARD);
        // 徽章悬在图标右上角外侧，不能被容器裁
        dock.setClipChildren(false);
        dock.setPadding(Ui.dp(this, 8), Ui.dp(this, 7), Ui.dp(this, 8), Ui.dp(this, 9));
        String[] labels = {"聊天", "联系人", "我"};
        int[] icons = {Ui.IC_CHAT, Ui.IC_PEOPLE, Ui.IC_ME};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            LinearLayout item = Ui.column(this);
            item.setGravity(Gravity.CENTER_HORIZONTAL);
            // 顶部原来留 6dp 给图标；现在这段空间让给加高的 icoBox（见下），底栏总高不变
            item.setPadding(0, Ui.dp(this, 0), 0, Ui.dp(this, 4));
            item.setClipChildren(false);
            Ui.Icon ic = Ui.icon(this, icons[i], 22, 0xFF7D837F);   // 网页 .dock-btn 未选中色
            ic.setLayoutParams(new FrameLayout.LayoutParams(Ui.dp(this, 22), Ui.dp(this, 22),
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
            // 图标外面套一层，是为了放网页 .dock-badge 那个未读总数小徽章
            FrameLayout icoBox = new FrameLayout(this);
            // 网页 .dock-badge 是 position:absolute 悬在图标右上角外，靠 CSS 溢出可见。
            // FrameLayout 默认 clipChildren=true 会把溢出的部分连同数字一起裁掉，
            // 只剩一块直角碎片——所以这里每一层都要显式关掉裁剪。
            icoBox.setClipChildren(false);
            icoBox.setClipToPadding(false);
            icoBox.addView(ic, new FrameLayout.LayoutParams(Ui.dp(this, 22), Ui.dp(this, 22),
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
            if (i == 0) {
                // 网页 .dock-badge 有 box-shadow:0 0 0 2px var(--panel)，让徽章和图标分开。
                // 之前用「底下垫一块面板色圆角块」模拟，结果那块白圆把徽章下半压掉了，
                // 只剩半个绿饼。改成徽章自己带 2dp 描边——一个 View，没有层级可打架。
                dockBadge = Ui.text(this, "", 10.5f, 0xFFFFFFFF, Typeface.BOLD);
                dockBadge.setGravity(Gravity.CENTER);
                dockBadge.setIncludeFontPadding(false);
                // 外层白圈 + 内层绿圆，inset 2dp 就是网页那圈 box-shadow；
                // 用 LayerDrawable 而不是 stroke，文字排版不受描边挤压
                android.graphics.drawable.GradientDrawable outer = Ui.round(Ui.CARD, 9, this);
                android.graphics.drawable.GradientDrawable inner = Ui.round(Ui.ACCENT, 7, this);
                android.graphics.drawable.LayerDrawable ld =
                        new android.graphics.drawable.LayerDrawable(
                                new android.graphics.drawable.Drawable[]{outer, inner});
                ld.setLayerInset(1, Ui.dp(this, 2), Ui.dp(this, 2), Ui.dp(this, 2), Ui.dp(this, 2));
                dockBadge.setBackground(ld);
                dockBadge.setPadding(Ui.dp(this, 5), 0, Ui.dp(this, 5), 0);
                dockBadge.setMinWidth(Ui.dp(this, 18));
                dockBadge.setVisibility(View.GONE);
                FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 18), Gravity.TOP | Gravity.END);
                // 网页 .dock-badge 是 left:13px / top:-7px（图标 22px 宽），换算成右边距
                // 徽章不再用负 topMargin 悬到容器外：icoBox 自己长高 7dp 容下它。
                // 负 margin 只要撞上任何一层 clipChildren=true（底栏外层容器就是），
                // 上面那截连同数字一起被裁掉，这正是之前「红点只剩半个」的原因。
                blp.topMargin = 0;
                blp.rightMargin = -Ui.dp(this, 8);
                icoBox.addView(dockBadge, blp);
            }
            // 22(图标) + 7(徽章露在图标上方的高度)
            icoBox.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 29)));
            item.addView(icoBox);
            TextView lb = Ui.text(this, labels[i], 11.5f, 0xFF7D837F, Ui.W600);
            lb.setPadding(0, Ui.dp(this, 3), 0, 0);
            lb.setGravity(Gravity.CENTER);
            // 竖向 LinearLayout 默认给子视图 MATCH_PARENT 宽度，文字会贴左和图标错位，这里必须显式 WRAP_CONTENT
            item.addView(lb, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectTab(idx);
                }
            });
            dock.addView(item, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            dockViews[i] = item;
        }
        wrap.addView(dock);
        return wrap;
    }

    private View paneOf(int t) {
        if (t == TAB_CHAT) return chatPane;
        if (t == TAB_PEOPLE) return peoplePane;
        return mePane;
    }

    private void slideTo(final int from, final int to) {
        final View out = paneOf(from);
        final View in = paneOf(to);
        if (out == null || in == null) return;

        int w = content == null ? 0 : content.getWidth();
        if (w <= 0) w = getResources().getDisplayMetrics().widthPixels;
        float travel = Math.min(Ui.dp(this, 28), w * 0.10f);
        final float dir = to > from ? 1f : -1f;   // 往右切：新页自右侧来

        in.setVisibility(View.VISIBLE);
        in.setTranslationX(dir * travel);
        in.setAlpha(0f);
        in.animate().translationX(0f).alpha(1f)
                .setDuration(190)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.7f))
                .start();

        out.setVisibility(View.VISIBLE);
        out.animate().translationX(-dir * travel * 0.45f).alpha(0f)
                .setDuration(150)
                .setInterpolator(new android.view.animation.AccelerateInterpolator())
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        // 动画期间用户可能又切了一次：只在仍然是「该退场的那一页」时才收尾
                        if (tab == to) {
                            out.setVisibility(View.GONE);
                            out.setTranslationX(0f);
                            out.setAlpha(1f);
                        }
                    }
                })
                .start();
    }

    private void selectTab(int t) {
        int from = tab;
        tab = t;

        // 三个页是同尺寸叠在 FrameLayout 里的，切的时候做一次方向感知的横向转场：
        // 往右边的页切，新页从右侧推入、旧页往左退；反过来镜像。位移只用 28dp 左右，
        // 大了会露出底下的空白，小了看不出来。
        for (int i = 0; i <= 2; i++) {
            View v = paneOf(i);
            if (v == null) continue;
            v.animate().cancel();
            v.setTranslationX(0f);
            v.setAlpha(1f);
        }

        if (from == t) {
            chatPane.setVisibility(t == TAB_CHAT ? View.VISIBLE : View.GONE);
            peoplePane.setVisibility(t == TAB_PEOPLE ? View.VISIBLE : View.GONE);
            mePane.setVisibility(t == TAB_ME ? View.VISIBLE : View.GONE);
        } else {
            slideTo(from, t);
        }
        // 联系人页每次切过来都重读：好友、备注、申请角标都可能在这期间变了
        if (t == TAB_PEOPLE && session != null) {
            loadFriends(query == null ? "" : query.getText().toString().trim());
        }
        for (int i = 0; i < dockViews.length; i++) {
            LinearLayout item = (LinearLayout) dockViews[i];
            boolean on = i == t;
            // 选中态：图标与文字转品牌色，文字加粗（对应 .dock-btn.active）
            View first = item.getChildAt(0);
            Ui.Icon ic = first instanceof Ui.Icon ? (Ui.Icon) first
                    : (Ui.Icon) ((FrameLayout) first).getChildAt(0);
            ((TextView) item.getChildAt(1)).setTextColor(on ? Ui.ACCENT : 0xFF7D837F);
            // 网页 .dock-btn 是 600，.dock-btn.active 是 800
            ((TextView) item.getChildAt(1)).setTypeface(Ui.face(this, on ? Ui.W800 : Ui.W600));
            ic.setIconColor(on ? Ui.ACCENT : 0xFF7D837F);
        }
    }

    // ---------------- WebSocket：用户级，任何动静都刷新列表 ----------------

    /** 补答连上之前积压的接力请求：不补的话，掉线期间别人的新设备永远拿不到旧密钥。 */
    private void servePendingKeyRequests() {
        try {
            ensureApi();
            for (Object o : api.pendingKeyRequests()) api.serveHandoff(ImApi.asMap(o));
        } catch (Exception ignored) {
        }
    }

    private void connectHub() {
        if (hubWs != null || session == null) return;
        try {
            ensureApi();
            String url = ImApi.IM_BASE.replace("https://", "wss://").replace("http://", "ws://")
                    + "/ws/user?device=" + android.net.Uri.encode(deviceId());
            hubWs = new Ws(url, session.accessToken, new Ws.Listener() {
                @Override
                public void onOpen() {
                    Ui.io.execute(new Runnable() {
                        @Override
                        public void run() {
                            servePendingKeyRequests();
                        }
                    });
                }

                @Override
                public void onText(String text) {
                    // 通话信令：hub 上只有这几条是给通话的，先摘出来，别混进「有新消息就刷新」
                    if (text != null && text.contains("\"call\"")) {
                        try {
                            final Map<String, Object> ev = Json.obj(text);
                            if (ev != null && "call".equals(Json.str(ev.get("type"), ""))) {
                                Ui.ui.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        CallCenter.get(MainActivity.this).onHubEvent(ev);
                                    }
                                });
                                return;
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    // 别的设备发起配对：问一句要不要把密钥交给它
                    if (text != null && text.contains("pairreq")) {
                        try {
                            final Map<String, Object> ev = Json.obj(text);
                            if (ev != null && "pairreq".equals(Json.str(ev.get("type"), ""))) {
                                Ui.ui.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        showPairRequest(Json.str(ev.get("pair_id"), ""),
                                                Json.str(ev.get("pub"), ""),
                                                Json.str(ev.get("name"), ""));
                                    }
                                });
                                return;
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    if (text != null && text.contains("keyreq")) {
                        Ui.io.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    api.serveHandoff(ImApi.asMap(Json.parse(text)));
                                } catch (Exception ignored) {
                                }
                            }
                        });
                        return;
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastReloadAt < 2000) return;
                    lastReloadAt = now;
                    reload();
                }

                @Override
                public void onClosed(String reason) {
                    hubWs = null;
                    if (isFinishing()) return;
                    Ui.ui.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            connectHub();
                        }
                    }, 5000);
                }
            });
            hubWs.connect();
        } catch (Exception e) {
            hubWs = null;
        }
    }

    private void closeHub() {
        try {
            if (hubWs != null) hubWs.close();
        } catch (Exception ignored) {
        }
        hubWs = null;
    }

    /** 跨天也能看懂的短时间戳。 */
    private String bgTime(long at) {
        if (at <= 0) return "—";
        return new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
                .format(new java.util.Date(at));
    }

    /**
     * 后台到底断在哪一步：服务活到几点、最后一次连上是什么时候、断开的原因是什么、最后一条推送有没有到。
     * 这四件事分开看，才能分清「进程被掐」还是「连接断了」还是「通知被系统吞了」。
     */
    private void showBgDiag() {
        long up = MsgService.lastUpAt(this);
        long down = MsgService.lastDownAt(this);
        String why = MsgService.lastDownWhy(this);
        long sig = MsgService.lastSignalAt(this);
        String note = MsgService.lastSignalNote(this);
        StringBuilder b = new StringBuilder();
        b.append("服务：").append(MsgService.isRunning() ? "正在运行" : "没有运行").append('\n');
        b.append("心跳：").append(bgTime(MsgService.lastBeat(this))).append('\n');
        b.append("上次连上：").append(bgTime(up)).append('\n');
        b.append("上次断开：").append(down > 0 ? bgTime(down) : "—");
        if (down > 0 && why != null && !why.isEmpty()) b.append(" · ").append(why);
        b.append('\n');
        b.append("最后推送：").append(sig > 0 ? bgTime(sig) : "从没收到");
        if (sig > 0 && note != null && !note.isEmpty()) b.append(" · ").append(note);
        Ui.sheet(this, "后台连接诊断", b.toString(), "知道了", null, null);
    }

    private String deviceId() {
        if (identity != null) return identity.id;
        return "android";
    }

    private synchronized void ensureApi() throws Exception {
        if (api != null) return;
        identity = Crypto.loadOrCreateIdentity();
        api = new ImApi(session.accessToken, identity);
        try {
            api.registerDevice();
        } catch (Exception ignored) {
        }
    }

    // ---------------- 数据 ----------------

    /**
     * 冷启动先用手上的东西画一屏：会话列表、自己的资料都是上一次成功拉取的快照。
     * 列表能在一帧内出来，剩下的（未读、预览、真实头像）等网络回来再覆盖。
     */
    private void primeFromCache() {
        if (store == null || session == null) return;
        final String uid = session.userId;
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                final List<Object> convs = store.loadConvs(uid);
                final Map<String, Object> me = store.loadMe(uid);
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        // 两件事各算一次，谁先到谁先减——之前会话从缓存画出来了却没记账，
                        // 结果缓存明明齐全，界面还是卡在「加载中」等网络
                        if (!convs.isEmpty()) {
                            render(convs);
                            brandDone();
                        }
                        if (me != null) {
                            renderMe(me);
                            brandDone();
                        }
                    }
                });
            }
        });
    }

    /** 首屏某一项齐了。两项都到才把「加载中」滑走，只到一项会显得很突兀。 */
    private void brandDone() {
        if (brandPending > 0) brandPending--;
        if (brandPending == 0) revealBrand();
    }

    /** 「加载中」向上滑出、YAONET 从下方 14dp 顶上来。 */
    private void revealBrand() {
        if (brandReady || brandLoading == null || brandView == null) return;
        brandReady = true;
        if (brandBreath != null) brandBreath.cancel();
        brandLoading.animate().translationY(Ui.dp(this, -13)).alpha(0f)
                .setDuration(150)
                .setInterpolator(new android.view.animation.AccelerateInterpolator(1.5f))
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        brandLoading.setVisibility(View.GONE);
                    }
                })
                .start();
        brandView.animate().translationY(0f).alpha(1f)
                .setDuration(230)
                .setStartDelay(45)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.5f))
                .start();
    }

    private void reload() {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    ensureApi();
                    final List<Object> convs = api.conversations();
                    if (store != null) {
                        store.saveConvs(session.userId, convs);
                        // 顺手把这一批成员资料落盘：聊天页、添加朋友页都能少一次请求
                        List<Object> people = new ArrayList<>();
                        for (Object o : convs) {
                            people.addAll(Json.arr(ImApi.asMap(o).get("members")));
                        }
                        store.savePeople(people);
                    }
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isFinishing()) render(convs);
                            brandDone();
                        }
                    });
                } catch (final Exception e) {
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (stateText != null) stateText.setText("读取失败：" + e.getMessage());
                            brandDone();
                        }
                    });
                }
            }
        });
    }

    /** 置顶：服务端 members.pinned 为准，本地 kv 是首屏/离线的兜底。 */
    private boolean pinnedOf(Map<String, Object> c) {
        if (Json.num(c.get("pinned"), 0) == 1) return true;
        String cid = Json.str(c.get("id"), "");
        if (cid.isEmpty() || store == null) return false;
        String pv = store.getKv("pin:" + cid);
        return pv != null && !pv.isEmpty();
    }

    private void render(List<Object> convs) {
        listBox.removeAllViews();
        stateText = null;
        long totalUnread = 0;
        // 本地已有的最后一条明文，一次查全：首帧就有预览，不必等每个会话各自解密
        final Map<String, String> cachedPreviews = store == null ? null : store.lastTexts();
        if (convs.isEmpty()) {
            setDockBadge(0);
            TextView empty = Ui.text(this, "这里还很安静。\n点右上角 + 找个人说说话。", 14, Ui.SUB, Typeface.NORMAL);
            empty.setGravity(Gravity.CENTER);
            empty.setLineSpacing(Ui.dp(this, 4), 1.1f);
            empty.setPadding(0, Ui.dp(this, 48), 0, 0);
            listBox.addView(empty);
            return;
        }
        // 置顶的排到最前面。服务端已按最后一条消息时间倒序回来，这里只做一层稳定分组，
        // 不动组内相对顺序。
        List<Object> ordered = convs;
        {
            List<Object> pin = new ArrayList<>();
            List<Object> rest = new ArrayList<>();
            for (Object o : convs) {
                if (pinnedOf(ImApi.asMap(o))) pin.add(o);
                else rest.add(o);
            }
            if (!pin.isEmpty()) {
                List<Object> merged = new ArrayList<>(pin);
                merged.addAll(rest);
                ordered = merged;
            }
        }
        for (Object o : ordered) {
            final Map<String, Object> c = ImApi.asMap(o);
            final String convId = Json.str(c.get("id"), "");
            long lastEpoch = Json.num(c.get("last_epoch"), Json.num(c.get("epoch"), 0));
            long lastSeq = Json.num(c.get("last_seq"), 0);
            long readSeq = Json.num(c.get("last_read_seq"), 0);
            long unread = Math.max(0, lastSeq - readSeq);
            totalUnread += unread;

            String title = Json.str(c.get("title"), "");
            String peer = peerName(c);
            final String head = !title.isEmpty() ? title : (peer.isEmpty() ? "会话" : peer);
            final boolean isGroup = "group".equals(Json.str(c.get("kind"), "dm"));
            final int memberN = Json.arr(c.get("members")).size();

            // 行：padding 11/10、圆角 14、按压变 --accent-soft（.conv）
            // 置顶的行底色比别的深一档，跟网页 .conv.pinned 一个意思：
            // 不靠位置说话，靠底色让人一眼认出这条是被钉住的
            final boolean pinnedRow = pinnedOf(c);
            LinearLayout card = Ui.row(this);
            card.setBackground(Ui.pressable(pinnedRow ? 0xFFEBEBE4 : 0x00000000,
                    Ui.ACCENT_SOFT, 14, this));
            card.setPadding(Ui.dp(this, 10), Ui.dp(this, 11), Ui.dp(this, 10), Ui.dp(this, 11));

            final Ui.AvatarView av = new Ui.AvatarView(this, head, Ui.dp(this, 38));
            av.setAvatar(peerAvatar(c));
            card.addView(av);

            LinearLayout mid = Ui.column(this);
            mid.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 8), 0);

            final TextView titleView = Ui.text(this, head, 15, Ui.TEXT, Typeface.BOLD);
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            mid.addView(titleView);

            // 网页 convSub()：有明文预览就给预览，只有密文给「🔒 加密消息」，群给人数，空会话给「还没有消息」
            String lastBody = Json.str(c.get("last_body"), null);
            String lastKind = Json.str(c.get("last_kind"), "");
            // 系统消息本身是明文，列表里直接显示「X 加入了群聊」，不必套「加密消息」
            String sub0 = lastBody == null ? (isGroup ? memberN + " 人" : "还没有消息")
                    : ("system".equals(lastKind) ? lastBody : "🔒 加密消息");
            if (cachedPreviews != null) {
                String hit = cachedPreviews.get(convId);
                if (hit != null && !hit.isEmpty()) sub0 = hit;
            }
            final TextView previewView = Ui.text(this, sub0, 13, Ui.SUB, Typeface.NORMAL);
            previewView.setSingleLine(true);
            previewView.setEllipsize(TextUtils.TruncateAt.END);
            previewView.setPadding(0, Ui.dp(this, 2), 0, 0);
            mid.addView(previewView);
            card.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            LinearLayout right = Ui.column(this);
            right.setGravity(Gravity.END);
            long at = Json.num(c.get("last_at"), Json.num(c.get("created_at"), 0));
            TextView time = Ui.text(this, Ui.listTime(at), 11, Ui.SUB, Typeface.NORMAL);
            // 竖直布局里的子 View 默认宽 MATCH_PARENT，会把「17:20」硬裁成「17:」
            right.addView(time, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            if (unread > 0) {
                TextView badge = Ui.text(this, unread > 99 ? "99+" : String.valueOf(unread), 11,
                        0xFFFFFFFF, Typeface.BOLD);
                badge.setGravity(Gravity.CENTER);
                badge.setBackground(Ui.round(Ui.ACCENT, 9, this));
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 18));
                blp.topMargin = Ui.dp(this, 4);
                badge.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
                badge.setMinWidth(Ui.dp(this, 18));
                right.addView(badge, blp);
            }
            card.addView(right, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            card.setClickable(true);
            card.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Intent i = new Intent(MainActivity.this, ChatActivity.class);
                    i.putExtra("conv", convId);
                    i.putExtra("title", titleView.getText().toString());
                    i.putExtra("avatar", peerAvatar(c));
                    i.putExtra("kind", isGroup ? "group" : "dm");
                    startActivity(i);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = Ui.dp(this, 2);
            listBox.addView(card, lp);

            final long epoch = lastEpoch;
            final String body = Json.str(c.get("last_body"), null);
            final String iv = Json.str(c.get("last_iv"), null);
            final String rawTitle = title;
            Ui.io.execute(new Runnable() {
                @Override
                public void run() {
                    String preview = null;
                    String realHead = rawTitle;
                    try {
                        if (realHead.isEmpty()) {
                            List<Object> members = api.members(convId);
                            for (Object mo : members) {
                                Map<String, Object> mm = ImApi.asMap(mo);
                                String mid = Json.str(mm.get("id"), "");
                                if (mid.isEmpty() || mid.equals(session.userId)) continue;
                                String nn = Json.str(mm.get("nickname"), "");
                                realHead = nn.isEmpty() ? Json.str(mm.get("username"), "") : nn;
                                if (!realHead.isEmpty()) break;
                            }
                        }
                        if (body != null && iv != null && epoch > 0) {
                            if (api.ensureConvKeyRo(convId, epoch) != null) {
                                preview = api.decryptText(convId, epoch, body, iv);
                            }
                        }
                    } catch (Exception ignored) {
                    }
                    final String p = preview;
                    final String h = realHead;
                    Ui.ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (p != null) previewView.setText(p);
                            if (h != null && !h.isEmpty() && !h.equals(titleView.getText().toString())) {
                                titleView.setText(h);
                                av.setName(h);
                            }
                        }
                    });
                }
            });
        }
        setDockBadge(totalUnread);
    }

    /** 网页 .dock-badge：dock 上「聊天」那一格右上角的未读总数，超过 99 显示 99+。 */
    private void setDockBadge(long n) {
        if (dockBadge == null) return;
        if (n <= 0) {
            dockBadge.setVisibility(View.GONE);
            return;
        }
        dockBadge.setText(n > 99 ? "99+" : String.valueOf(n));
        dockBadge.setVisibility(View.VISIBLE);
    }

    // ---------------- 自更新 ----------------

    /**
     * dock 下方那条「发现新版本」。绿色取自品牌主色，白字 + 右侧一个下箭头，
     * 括号里是安装包体积——用户点之前得知道要耗多少流量。
     */
    private FrameLayout buildUpdateBar() {
        FrameLayout bar = new FrameLayout(this);
        bar.setBackgroundColor(Ui.ACCENT);
        bar.setVisibility(View.GONE);

        LinearLayout line = Ui.row(this);
        line.setGravity(Gravity.CENTER);
        line.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 14), 0);

        updateText = Ui.text(this, "", 12.5f, 0xFFFFFFFF, Ui.W600);
        updateText.setSingleLine(true);
        updateText.setEllipsize(TextUtils.TruncateAt.END);
        updateText.setGravity(Gravity.CENTER);
        line.addView(updateText);

        Ui.Icon arrow = Ui.icon(this, Ui.IC_DOWN, 14, 0xFFFFFFFF);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(Ui.dp(this, 14), Ui.dp(this, 14));
        alp.leftMargin = Ui.dp(this, 7);
        line.addView(arrow, alp);

        bar.addView(line, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        // 下载进度：贴在横条最下沿的一条亮线，从 0 长到满宽
        updateProg = new View(this);
        updateProg.setBackgroundColor(0xE6FFFFFF);
        bar.addView(updateProg, new FrameLayout.LayoutParams(
                0, Ui.dp(this, 2.5f), Gravity.BOTTOM | Gravity.START));

        bar.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onUpdateTap();
            }
        });
        updateBar = bar;
        return bar;
    }

    /**
     * 冷启动先把上次发现的新版本摆出来。
     *
     * 之前绿条只活在内存里，进程一被杀就得重新「发现」一次，而检查又有十分钟节流，
     * 于是杀掉重开必然看不到——发现过的新版本应该一直提示到真的升上去为止。
     * 所以把 latest.json 原文存进本地，回来先照着它画，网络结果随后再覆盖。
     */
    private void restoreUpdate() {
        if (updateBar == null) return;
        Updater.dropStaleChunk();   // 上一轮的下载状态可能已经作废，别让它挡住提示
        SharedPreferences sp = getSharedPreferences("yaonet_prefs", 0);
        String raw = sp.getString("upd_latest", "");
        if (raw == null || raw.isEmpty()) return;
        Map<String, Object> m;
        try {
            m = Json.obj(raw);
        } catch (Exception e) {
            sp.edit().remove("upd_latest").apply();
            return;
        }
        long code = Json.num(m.get("versionCode"), 0);
        if (code <= 0 || code <= Updater.localCode(this)) {
            // 已经装上了（或这份记录对当前版本已无意义），提醒和下载记录一起清掉
            sp.edit().remove("upd_latest").remove("upd_id").apply();
            hideUpdateBar();
            return;
        }
        if (Updater.Chunk.pct >= 0) return;   // 正在下载/已下好，界面维持当时那态
        showUpdateBar(m);
    }

    /** 撤掉绿条。它占着 34dp，没新版本时不该留在那儿。 */
    private void hideUpdateBar() {
        if (updateBar == null || updateBar.getVisibility() != View.VISIBLE) return;
        updateBar.animate().alpha(0f).translationY(Ui.dp(this, 34))
                .setDuration(160)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        updateBar.setVisibility(View.GONE);
                        updateBar.setAlpha(1f);
                        updateBar.setTranslationY(0f);
                    }
                })
                .start();
    }

    /**
     * 每次回到前台都问一次，不做时间节流。
     *
     * latest.json 是静态资源，由 Cloudflare 的资源层直接返回，不经过 Worker、
     * 不吃 Workers 调用配额，也不产生 D1/DO 费用——为一个 200 字节的 JSON
     * 去做「十分钟一次」纯属自己给自己找 bug（之前正是它让绿条在重开后消失）。
     * 只留两道防止重复请求的闸：正在下载不查、上一次还没回来不叠发。
     */
    private void checkUpdate() {
        Updater.dropStaleChunk();             // pct 卡在 100 但文件没了时先作废，否则永远查不到新版
        if (Updater.Chunk.pct >= 0) return;   // 正在下载/已下好，别把绿条重置成「发现新版本」
        if (updChecking) return;    // 上一次请求还在路上
        updChecking = true;
        final SharedPreferences sp = getSharedPreferences("yaonet_prefs", 0);
        sp.edit().remove("upd_check_at").apply();   // 旧版本留下的节流戳，清掉
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                Map<String, Object> m = null;
                boolean answered = true;
                try {
                    m = Updater.latest(MainActivity.this);
                } catch (Exception e) {
                    answered = false;   // 没问着：什么都不动，保留上次的提示
                }
                final Map<String, Object> got = m;
                final boolean ok = answered;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        updChecking = false;
                        if (isFinishing() || isDestroyed()) return;
                        if (!ok) return;
                        if (got != null) {
                            showUpdateBar(got);
                        } else {
                            // 服务器明确说「不比本机新」：撤提示
                            sp.edit().remove("upd_latest").apply();
                            if (Updater.Chunk.pct < 0) hideUpdateBar();
                        }
                    }
                });
            }
        });
    }

    private void showUpdateBar(Map<String, Object> m) {
        String ver = Json.str(m.get("versionName"), "");
        String url = Json.str(m.get("url"), "");
        if (ver.isEmpty() || url.isEmpty()) return;
        updVer = ver;
        updUrl = url;
        updMeta = m;
        updSize = Json.num(m.get("size"), Json.num(m.get("sizeBytes"), 0));
        // 落盘：下次冷启动不用等网络就能把这条提示画出来。
        // 内容没变就不写——现在每次回前台都会查，稳定态下这一行每几秒会跑一次。
        final String raw = Json.write(m);
        final SharedPreferences sp = getSharedPreferences("yaonet_prefs", 0);
        if (!raw.equals(sp.getString("upd_latest", ""))) {
            sp.edit().putString("upd_latest", raw).apply();
        }
        updateText.setText(updateTip());
        ensureUpdateBarVisible();
    }

    /** 「发现新版本 0.12.4（20.1 MB）」；体积缺失时就别留一对空括号。 */
    private String updateTip() {
        String size = Updater.sizeText(updSize);
        return "发现新版本 " + updVer + (size.isEmpty() ? "" : "（" + size + "）");
    }

    private void ensureUpdateBarVisible() {
        if (updateBar == null || updateBar.getVisibility() == View.VISIBLE) return;
        updateBar.setVisibility(View.VISIBLE);
        updateBar.setAlpha(0f);
        updateBar.setTranslationY(Ui.dp(this, 34));
        updateBar.animate().alpha(1f).translationY(0f)
                .setDuration(240)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f))
                .start();
    }

    private void paintUpdate(String text, int pct) {
        if (updateText != null) updateText.setText(text);
        if (updateProg == null || updateBar == null) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) updateProg.getLayoutParams();
        int w = updateBar.getWidth();
        lp.width = (pct < 0 || w <= 0) ? 0 : (int) (w * Math.min(100, pct) / 100f);
        updateProg.setLayoutParams(lp);
    }

    /**
     * 点绿条：没下就开始下，在下载就报百分比，下好了就装。
     * 全走自己的下载器 —— 系统 DownloadManager 只管「下到公共目录」，
     * 拿回来的文件还是 content://，我们要的是缓存的普通文件 + 会话安装。
     */
    private void onUpdateTap() {
        int pct = Updater.Chunk.pct;
        if (pct >= 100) {
            if (!Updater.installFile(this, Updater.Chunk.apk)) {
                toast("先允许「安装未知应用」，再点一次");
            }
            return;
        }
        if (pct >= 0) {
            toast("正在下载 " + pct + "%");
            return;
        }
        startUpdate();
    }

    private void startUpdate() {
        if (updMeta == null) return;
        String url = Json.str(updMeta.get("url"), "");
        if (url.isEmpty()) return;
        Updater.downloadUpdate(this, updMeta);
        paintUpdate("正在下载 0%", 0);
        Ui.ui.removeCallbacks(updPoll);
        Ui.ui.postDelayed(updPoll, 400);
    }

    /** 轮询自己那个下载线程；400ms 一跳，屏幕上有进度线就不需要更密。 */
    private final Runnable updPoll = new Runnable() {
        @Override
        public void run() {
            int pct = Updater.Chunk.pct;
            if (pct >= 100) {
                paintUpdate("点击安装 " + updVer, -1);
                return;
            }
            if (pct < 0) {
                String e = Updater.Chunk.err;
                paintUpdate(((e == null || e.isEmpty()) ? "下载失败" : e) + "，点击重试", -1);
                return;
            }
            paintUpdate("正在下载 " + pct + "%", pct);
            Ui.ui.postDelayed(this, 400);
        }
    };

    // ---------------- 联系人 ----------------

    /** tags 存的是 JSON 字符串（["同学"]），解析成一串。 */
    private static List<String> splitTags(Object raw) {
        List<String> out = new ArrayList<>();
        String s = String.valueOf(raw == null ? "" : raw).trim();
        if (s.isEmpty() || s.equals("[]")) return out;
        s = s.replace("[", "").replace("]", "").replace("\"", "");
        for (String t : s.split(",")) {
            String v = t.trim();
            if (!v.isEmpty()) out.add(v);
        }
        return out;
    }

    private static String tagsText(Object raw) {
        StringBuilder b = new StringBuilder();
        for (String v : splitTags(raw)) {
            if (b.length() > 0) b.append(" · ");
            b.append(v);
        }
        return b.toString();
    }

    private void loadFriends(final String q) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                List<Object> list = new ArrayList<>();
                List<Object> reqs = new ArrayList<>();
                try {
                    ensureApi();
                    list.addAll(api.friends(q));
                } catch (Exception ignored) {
                }
                // 角标顺手一起刷，省一次切页时的空窗
                List<Object> invs = new ArrayList<>();
                try {
                    reqs.addAll(api.friendRequests("in"));
                } catch (Exception ignored) {
                }
                try {
                    invs.addAll(api.groupInvites());
                } catch (Exception ignored) {
                }
                final List<Object> fl = list, rl = reqs, rv = invs;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        renderFriends(fl, q);
                        applyFrBadge(rl, rv);
                    }
                });
            }
        });
    }

    private void applyFrBadge(List<Object> reqs, List<Object> invites) {
        int n = 0;
        for (Object o : reqs) {
            if ("pending".equals(Json.str(ImApi.asMap(o).get("status"), ""))) n++;
        }
        for (Object o : invites) {
            // 等群主确认的不算我的待办
            if (!"waiting_owner".equals(Json.str(ImApi.asMap(o).get("status"), ""))) n++;
        }
        if (frBadge == null) return;
        if (n <= 0) {
            frBadge.setVisibility(View.GONE);
            return;
        }
        frBadge.setText(n > 99 ? "99+" : String.valueOf(n));
        frBadge.setVisibility(View.VISIBLE);
    }

    private void renderFriends(List<Object> friends, String q) {
        if (resultBox == null) return;
        resultBox.removeAllViews();
        if (q.isEmpty()) {
            friendIds.clear();
            for (Object o : friends) friendIds.add(Json.str(ImApi.asMap(o).get("id"), ""));
        }
        if (friends.isEmpty()) {
            TextView t = Ui.text(this, q.isEmpty()
                            ? "还没有联系人。\n点右上角的加号，搜用户名发个申请。"
                            : "没有匹配的联系人。",
                    14, Ui.SUB, Typeface.NORMAL);
            t.setGravity(Gravity.CENTER);
            t.setLineSpacing(Ui.dp(this, 4), 1.15f);
            t.setPadding(Ui.dp(this, 24), Ui.dp(this, 40), Ui.dp(this, 24), 0);
            resultBox.addView(t);
            return;
        }
        for (Object o : friends) {
            final Map<String, Object> f = ImApi.asMap(o);
            final String id = Json.str(f.get("id"), "");
            final String un = Json.str(f.get("username"), "");
            final String nick = Json.str(f.get("nickname"), "");
            final String remark = Json.str(f.get("remark"), "");
            final String fAv = Json.str(f.get("avatar"), "");
            final String show = remark.isEmpty() ? (nick.isEmpty() ? un : nick) : remark;
            final String tags = tagsText(f.get("tags"));

            LinearLayout row = Ui.row(this);
            row.setBackground(Ui.pressable(0x00000000, 0xFFF4F3EF, 12, this));
            row.setPadding(Ui.dp(this, 8), Ui.dp(this, 9), Ui.dp(this, 8), Ui.dp(this, 9));
            Ui.AvatarView av = new Ui.AvatarView(this, show, Ui.dp(this, 38));
            av.setAvatar(fAv);
            row.addView(av);

            LinearLayout col = Ui.column(this);
            col.setPadding(Ui.dp(this, 10), 0, 0, 0);
            LinearLayout titleRow = Ui.row(this);
            titleRow.addView(Ui.text(this, show, 15, Ui.TEXT, Ui.W700));
            if (!tags.isEmpty()) {
                TextView tg = Ui.text(this, tags, 12, Ui.SUB, Typeface.NORMAL);
                LinearLayout.LayoutParams tgLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                tgLp.leftMargin = Ui.dp(this, 6);
                titleRow.addView(tg, tgLp);
            }
            col.addView(titleRow);
            String subText = remark.isEmpty() ? un : (nick.isEmpty() ? un : nick);
            TextView sub = Ui.text(this, subText, 12, Ui.SUB, Typeface.NORMAL);
            sub.setPadding(0, Ui.dp(this, 2), 0, 0);
            col.addView(sub);
            row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView more = Ui.text(this, "⋯", 18, Ui.SUB, Typeface.NORMAL);
            more.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 6), Ui.dp(this, 4));
            more.setClickable(true);
            more.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openFriendSettings(f, show);
                }
            });
            row.addView(more);

            row.setClickable(true);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openWith(id, show, fAv);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = Ui.dp(this, 2);
            resultBox.addView(row, lp);
        }
    }

    // ---------------- 添加朋友 ----------------

    /** 网页 .field：白底、13 圆角、1px 描边、11/13 内边距。 */
    private EditText styledField(String hint) {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setInputType(InputType.TYPE_CLASS_TEXT);
        e.setHint(hint);
        e.setTextSize(15);
        e.setTextColor(Ui.TEXT);
        e.setHintTextColor(Ui.SUB);
        e.setBackground(Ui.roundStroke(0xFFFFFFFF, Ui.LINE, 13, this));
        e.setPadding(Ui.dp(this, 13), Ui.dp(this, 11), Ui.dp(this, 13), Ui.dp(this, 11));
        e.setIncludeFontPadding(false);
        return e;
    }

    /** 小节标题：网页 .me-sec（11.5sp、800、字距 .08em、muted）。 */
    private TextView secLabel(String s) {
        TextView t = Ui.text(this, s, 11.5f, Ui.SUB, Ui.W800);
        t.setLetterSpacing(0.08f);
        t.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 8));
        return t;
    }

    private void openAddFriend() {
        addPeer = null;
        addTags.clear();
        final Ui.Sheet sh = Ui.newSheet(this);
        addSheet = sh;

        LinearLayout head = Ui.row(this);
        TextView title = Ui.text(this, "添加朋友", 17.5f, Ui.TEXT, Ui.W800);
        title.setLetterSpacing(-0.01f);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        addSwitch = Ui.text(this, "换个人", 13.5f, Ui.ACCENT, Ui.W700);
        addSwitch.setVisibility(View.GONE);
        addSwitch.setClickable(true);
        addSwitch.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sh.dismiss();
                openAddFriend();
            }
        });
        head.addView(addSwitch);
        LinearLayout.LayoutParams headLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headLp.bottomMargin = Ui.dp(this, 12);
        sh.body.addView(head, headLp);

        // ---- 第一步：搜索 ----
        addSearchWrap = Ui.column(this);
        addQuery = styledField("输入用户名或昵称");
        addSearchWrap.addView(addQuery);
        addResults = Ui.column(this);
        addSearchWrap.addView(addResults);
        TextView hint = Ui.text(this, "只能搜到登录过 IM 的账号。", 12, Ui.SUB, Typeface.NORMAL);
        hint.setPadding(0, Ui.dp(this, 8), 0, 0);
        addSearchWrap.addView(hint);
        sh.body.addView(addSearchWrap);
        addQuery.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                searchForAdd(s.toString().trim());
            }
        });

        // ---- 第二步：申请表单 ----
        addForm = Ui.column(this);
        addForm.setVisibility(View.GONE);
        sh.body.addView(addForm);

        LinearLayout peerCard = Ui.row(this);
        peerCard.setBackground(Ui.round(Ui.ACCENT_SOFT, 16, this));
        peerCard.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        addPeerAvatar = new Ui.AvatarView(this, "?", Ui.dp(this, 44));
        peerCard.addView(addPeerAvatar);
        LinearLayout peerCol = Ui.column(this);
        peerCol.setPadding(Ui.dp(this, 12), 0, 0, 0);
        addPeerName = Ui.text(this, "", 15, Ui.TEXT, Ui.W700);
        addPeerUser = Ui.text(this, "", 12, Ui.SUB, Typeface.NORMAL);
        addPeerUser.setPadding(0, Ui.dp(this, 2), 0, 0);
        peerCol.addView(addPeerName);
        peerCol.addView(addPeerUser);
        peerCard.addView(peerCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams peerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        peerLp.bottomMargin = Ui.dp(this, 16);
        addForm.addView(peerCard, peerLp);

        addForm.addView(secLabel("打招呼内容"));
        addGreeting = styledField("");
        addGreeting.setSingleLine(false);
        addGreeting.setMinLines(2);
        addGreeting.setMaxLines(4);
        addGreeting.setGravity(Gravity.TOP);
        addForm.addView(addGreeting);

        // 常用语：点一下填进去，省得手打
        LinearLayout quick = Ui.row(this);
        String[] quickWords = {"你好，我是", "在群里看到你", "想加你聊聊"};
        for (int i = 0; i < quickWords.length; i++) {
            final String word = quickWords[i];
            TextView b = Ui.text(this, word, 12.5f, Ui.TEXT, Typeface.NORMAL);
            b.setBackground(Ui.pressable(0xFFFFFFFF, Ui.ACCENT_SOFT, 10, this));
            b.setPadding(Ui.dp(this, 11), Ui.dp(this, 6), Ui.dp(this, 11), Ui.dp(this, 6));
            b.setClickable(true);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    addGreeting.setText(word);
                    addGreeting.setSelection(addGreeting.getText().length());
                }
            });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.rightMargin = Ui.dp(this, 8);
            quick.addView(b, blp);
        }
        LinearLayout.LayoutParams quickLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        quickLp.topMargin = Ui.dp(this, 2);
        quickLp.bottomMargin = Ui.dp(this, 14);
        addForm.addView(quick, quickLp);

        addForm.addView(secLabel("备注"));
        addRemark = styledField("只你自己看得到");
        addRemark.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(24)});
        addForm.addView(addRemark);

        addForm.addView(secLabel("标签"));
        addTagsRow = Ui.row(this);
        android.widget.HorizontalScrollView tagSc = new android.widget.HorizontalScrollView(this);
        tagSc.setHorizontalScrollBarEnabled(false);
        tagSc.addView(addTagsRow, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams tsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tsLp.bottomMargin = Ui.dp(this, 10);
        addForm.addView(tagSc, tsLp);

        addTagInput = styledField("输入后回车添加，最多 5 个");
        addTagInput.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(12)});
        addTagInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        addTagInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent e) {
                commitTag();
                return true;
            }
        });
        addForm.addView(addTagInput);

        TextView send = Ui.text(this, "发送", 15, 0xFFFFFFFF, Ui.W700);
        send.setGravity(Gravity.CENTER);
        send.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 16, this));
        send.setPadding(0, Ui.dp(this, 13), 0, Ui.dp(this, 13));
        send.setClickable(true);
        send.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendFriendReq();
            }
        });
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sendLp.topMargin = Ui.dp(this, 6);
        addForm.addView(send, sendLp);

        sh.show();
        addQuery.requestFocus();
    }

    private void commitTag() {
        if (addTagInput == null) return;
        String v = addTagInput.getText().toString().trim();
        if (v.isEmpty()) return;
        if (addTags.size() >= 5) {
            Ui.sheet(this, "标签最多 5 个", null, null, "知道了", null);
            return;
        }
        if (!addTags.contains(v)) addTags.add(v);
        addTagInput.setText("");
        renderAddTags();
    }

    private void renderAddTags() {
        if (addTagsRow == null) return;
        addTagsRow.removeAllViews();
        for (int i = 0; i < addTags.size(); i++) {
            final String tag = addTags.get(i);
            LinearLayout chip = Ui.row(this);
            chip.setBackground(Ui.round(Ui.ACCENT_SOFT, 10, this));
            chip.setPadding(Ui.dp(this, 10), Ui.dp(this, 5), Ui.dp(this, 10), Ui.dp(this, 5));
            chip.addView(Ui.text(this, tag, 13, Ui.ACCENT, Ui.W600));
            TextView x = Ui.text(this, "×", 15, Ui.ACCENT, Typeface.NORMAL);
            x.setPadding(Ui.dp(this, 6), 0, 0, 0);
            x.setClickable(true);
            x.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    addTags.remove(tag);
                    renderAddTags();
                }
            });
            chip.addView(x);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.rightMargin = Ui.dp(this, 8);
            addTagsRow.addView(chip, clp);
        }
    }

    private void searchForAdd(final String q) {
        if (addResults == null) return;
        if (q.isEmpty()) {
            addResults.removeAllViews();
            return;
        }
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                List<Object> users = new ArrayList<>();
                try {
                    ensureApi();
                    users.addAll(api.searchUsers(q, false));
                } catch (Exception ignored) {
                }
                final List<Object> us = users;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        renderAddResults(us);
                    }
                });
            }
        });
    }

    private void renderAddResults(List<Object> users) {
        if (addResults == null) return;
        addResults.removeAllViews();
        if (users.isEmpty()) {
            TextView t = Ui.text(this, "没搜到这个人。", 13, Ui.SUB, Typeface.NORMAL);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, Ui.dp(this, 16), 0, Ui.dp(this, 8));
            addResults.addView(t);
            return;
        }
        for (Object o : users) {
            final Map<String, Object> u = ImApi.asMap(o);
            final String id = Json.str(u.get("id"), "");
            if (id.isEmpty() || id.equals(session.userId)) continue;
            final String un = Json.str(u.get("username"), "");
            final String nick = Json.str(u.get("nickname"), "");
            final String show = nick.isEmpty() ? un : nick;
            final boolean isFriend = friendIds.contains(id);

            LinearLayout row = Ui.row(this);
            row.setBackground(Ui.pressable(0x00000000, 0xFFF4F3EF, 12, this));
            row.setPadding(Ui.dp(this, 6), Ui.dp(this, 8), Ui.dp(this, 6), Ui.dp(this, 8));
            Ui.AvatarView av = new Ui.AvatarView(this, show, Ui.dp(this, 38));
            av.setAvatar(Json.str(u.get("avatar"), ""));
            row.addView(av);
            LinearLayout col = Ui.column(this);
            col.setPadding(Ui.dp(this, 10), 0, 0, 0);
            col.addView(Ui.text(this, show, 15, Ui.TEXT, Ui.W700));
            TextView sub = Ui.text(this, un, 12, Ui.SUB, Typeface.NORMAL);
            sub.setPadding(0, Ui.dp(this, 2), 0, 0);
            col.addView(sub);
            row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (isFriend) {
                row.addView(Ui.text(this, "已是好友", 12.5f, Ui.SUB, Typeface.NORMAL));
            }
            row.setClickable(true);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (isFriend) {
                        Ui.sheet(MainActivity.this, "已经是好友了", null, null, "知道了", null);
                        return;
                    }
                    pickAddPeer(u);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = Ui.dp(this, 2);
            addResults.addView(row, lp);
        }
    }

    private void pickAddPeer(Map<String, Object> u) {
        addPeer = u;
        String un = Json.str(u.get("username"), "");
        String nick = Json.str(u.get("nickname"), "");
        String show = nick.isEmpty() ? un : nick;
        addPeerAvatar.setName(show);
        addPeerAvatar.setAvatar(Json.str(u.get("avatar"), ""));
        addPeerName.setText(show);
        addPeerUser.setText("@" + un);
        String me = session.displayName == null || session.displayName.isEmpty()
                ? session.username : session.displayName;
        if (addGreeting.getText().toString().trim().isEmpty()) addGreeting.setText("我是" + me);
        renderAddTags();
        addSearchWrap.setVisibility(View.GONE);
        addForm.setVisibility(View.VISIBLE);
        addSwitch.setVisibility(View.VISIBLE);
        addGreeting.requestFocus();
    }

    private void sendFriendReq() {
        if (addPeer == null) return;
        final String toId = Json.str(addPeer.get("id"), "");
        final String greeting = addGreeting.getText().toString().trim();
        final String remark = addRemark.getText().toString().trim();
        final List<String> tags = new ArrayList<>(addTags);
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    ensureApi();
                    err = api.sendFriendRequest(toId, greeting, remark, tags);
                } catch (Exception e) {
                    err = "发送失败，检查一下网络";
                }
                final String msg = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (msg != null) {
                            Ui.sheet(MainActivity.this, "没能发出去", msg, null, "知道了", null);
                            return;
                        }
                        if (addSheet != null) addSheet.dismiss();
                        loadFriends("");
                    }
                });
            }
        });
    }


    // ---------------- 通知与后台 ----------------

    private void refreshBgRow(LinearLayout row) {
        TextView v = rightOf(row);
        if (v == null) {
            // meRow3 的 right 传空就不会建这个 TextView，开关状态得自己补一个
            v = Ui.text(this, "", 12.5f, Ui.SUB, Typeface.NORMAL);
            v.setSingleLine(true);
            v.setGravity(Gravity.END);
            row.addView(v);
        }
        v.setText(MsgService.isEnabled(this) ? "已开启" : "已关闭");
    }

    /** 厂商名：只用于在设置行上提示「该去哪找」，识别不出就不显示。 */
    private static String romName() {
        String b = (android.os.Build.BRAND + " " + android.os.Build.MANUFACTURER).toLowerCase();
        if (b.contains("xiaomi") || b.contains("redmi") || b.contains("poco")) return "小米";
        if (b.contains("honor")) return "荣耀";
        if (b.contains("huawei")) return "华为";
        if (b.contains("oppo") || b.contains("realme")) return "OPPO";
        if (b.contains("vivo") || b.contains("iqoo")) return "vivo";
        if (b.contains("meizu")) return "魅族";
        if (b.contains("samsung")) return "三星";
        return "";
    }

    /**
     * 各家把「自启动管理」藏在不同的 Activity 里，没有统一入口。
     * 按厂商依次试；全都不在（原生系统、三星等）就退回应用详情页。
     */
    private boolean openAutoStart() {
        String b = (android.os.Build.BRAND + " " + android.os.Build.MANUFACTURER).toLowerCase();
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
                i.setComponent(new android.content.ComponentName(t[0], t[1]));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return true;
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    private void openAppDetail() {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(android.net.Uri.parse("package:" + getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception ignored) {
        }
    }

    private void askIgnoreBattery() {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(android.net.Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception ignored) {
            toast("这个系统没有这个开关，去应用详情页手动关省电限制");
            openAppDetail();
        }
    }

    private void openBackgroundSheet() {
        final Ui.Sheet sh = Ui.newSheet(this);
        sh.body.addView(sheetTitle("后台运行设置"));
        sh.body.addView(sheetNote("Android 会在内存紧张或省电时清掉后台进程，连接一断，新消息就收不到。"
                + "把本应用加进系统的「自启动 / 后台运行」白名单，再允许它忽略电池优化，才能稳定在线。\n\n"
                + "这两步只能你在系统设置里点。应用没有权限替自己做。"));
        sh.body.addView(actionRow(Ui.IC_PHONE,
                "打开自启动管理",
                romName().isEmpty() ? "进系统设置的启动管理" : romName() + " 的自启动管理",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (!openAutoStart()) {
                            toast("这个系统没有单独的自启动页，去应用详情里找");
                            openAppDetail();
                        }
                    }
                }));
        sh.body.addView(actionRow(Ui.IC_SAVE,
                "忽略电池优化",
                "允许后台联网，Doze 不再掐断连接",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        askIgnoreBattery();
                    }
                }));
        sh.body.addView(actionRow(Ui.IC_BACK,
                "打开应用详情页",
                "找不到上面那些入口时，从这里进",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openAppDetail();
                    }
                }));
        sh.show();
    }

    // ---------------- 联系人设置 ----------------

    private void openFriendSettings(final Map<String, Object> f, String show) {
        editUid = Json.str(f.get("id"), "");
        editTags.clear();
        editTags.addAll(splitTags(f.get("tags")));
        final Ui.Sheet sh = Ui.newSheet(this);

        TextView title = Ui.text(this, show, 17.5f, Ui.TEXT, Ui.W800);
        title.setLetterSpacing(-0.01f);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl.bottomMargin = Ui.dp(this, 4);
        sh.body.addView(title, tl);

        TextView uname = Ui.text(this, "设置备注和标签，只有你自己看得到。", 12, Ui.SUB, Typeface.NORMAL);
        LinearLayout.LayoutParams ul = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ul.bottomMargin = Ui.dp(this, 14);
        sh.body.addView(uname, ul);

        sh.body.addView(secLabel("备注"));
        final EditText remark = styledField("只你自己看得到");
        remark.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(24)});
        remark.setText(Json.str(f.get("remark"), ""));
        sh.body.addView(remark);

        sh.body.addView(secLabel("标签"));
        editTagsRow = Ui.row(this);
        android.widget.HorizontalScrollView tagSc = new android.widget.HorizontalScrollView(this);
        tagSc.setHorizontalScrollBarEnabled(false);
        tagSc.addView(editTagsRow, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams tsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tsLp.bottomMargin = Ui.dp(this, 10);
        sh.body.addView(tagSc, tsLp);
        renderEditTags();

        final EditText tagInput = styledField("输入后回车添加，最多 5 个");
        tagInput.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(12)});
        tagInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        tagInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent e) {
                String val = v.getText().toString().trim();
                if (val.isEmpty()) return true;
                if (editTags.size() >= 5) {
                    Ui.sheet(MainActivity.this, "标签最多 5 个", null, null, "知道了", null);
                    return true;
                }
                if (!editTags.contains(val)) editTags.add(val);
                v.setText("");
                renderEditTags();
                return true;
            }
        });
        sh.body.addView(tagInput);

        TextView save = Ui.text(this, "保存", 15, 0xFFFFFFFF, Ui.W700);
        save.setGravity(Gravity.CENTER);
        save.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 16, this));
        save.setPadding(0, Ui.dp(this, 13), 0, Ui.dp(this, 13));
        save.setClickable(true);
        save.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveFriendEdit(remark.getText().toString().trim(), new ArrayList<>(editTags), sh);
            }
        });
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        saveLp.topMargin = Ui.dp(this, 6);
        sh.body.addView(save, saveLp);

        TextView del = Ui.text(this, "删除好友", 15, 0xFFC5292F, Ui.W700);
        del.setGravity(Gravity.CENTER);
        del.setBackground(Ui.pressable(0xFFFDECED, 0xFFF7D8DA, 16, this));
        del.setPadding(0, Ui.dp(this, 13), 0, Ui.dp(this, 13));
        del.setClickable(true);
        del.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Ui.sheet(MainActivity.this, "删除这个联系人？", "对方的通讯录里也会消失。",
                        "删除", "取消", new Runnable() {
                            @Override
                            public void run() {
                                removeFriend(sh);
                            }
                        });
            }
        });
        LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        delLp.topMargin = Ui.dp(this, 8);
        sh.body.addView(del, delLp);

        sh.show();
    }

    private void renderEditTags() {
        if (editTagsRow == null) return;
        editTagsRow.removeAllViews();
        for (int i = 0; i < editTags.size(); i++) {
            final String tag = editTags.get(i);
            LinearLayout chip = Ui.row(this);
            chip.setBackground(Ui.round(Ui.ACCENT_SOFT, 10, this));
            chip.setPadding(Ui.dp(this, 10), Ui.dp(this, 5), Ui.dp(this, 10), Ui.dp(this, 5));
            chip.addView(Ui.text(this, tag, 13, Ui.ACCENT, Ui.W600));
            TextView x = Ui.text(this, "×", 15, Ui.ACCENT, Typeface.NORMAL);
            x.setPadding(Ui.dp(this, 6), 0, 0, 0);
            x.setClickable(true);
            x.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    editTags.remove(tag);
                    renderEditTags();
                }
            });
            chip.addView(x);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.rightMargin = Ui.dp(this, 8);
            editTagsRow.addView(chip, clp);
        }
    }

    private void saveFriendEdit(final String remark, final List<String> tags, final Ui.Sheet sh) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    ensureApi();
                    api.updateFriend(editUid, remark, tags);
                } catch (Exception e) {
                    err = "保存失败，检查一下网络";
                }
                final String msg = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (msg != null) {
                            Ui.sheet(MainActivity.this, "没能保存", msg, null, "知道了", null);
                            return;
                        }
                        sh.dismiss();
                        loadFriends("");
                    }
                });
            }
        });
    }

    private void removeFriend(final Ui.Sheet sh) {
        final String uid = editUid;
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    ensureApi();
                    api.removeFriend(uid);
                } catch (Exception e) {
                    err = "删除失败，检查一下网络";
                }
                final String msg = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (msg != null) {
                            Ui.sheet(MainActivity.this, "没能删除", msg, null, "知道了", null);
                            return;
                        }
                        sh.dismiss();
                        loadFriends("");
                    }
                });
            }
        });
    }

    // ---------------- 新的朋友 ----------------

    private void openFriendReqs() {
        final Ui.Sheet sh = Ui.newSheet(this);
        TextView title = Ui.text(this, "新的朋友", 17.5f, Ui.TEXT, Ui.W800);
        title.setLetterSpacing(-0.01f);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl.bottomMargin = Ui.dp(this, 10);
        sh.body.addView(title, tl);

        final LinearLayout list = Ui.column(this);
        TextView loading = Ui.text(this, "正在加载…", 13, Ui.SUB, Typeface.NORMAL);
        loading.setGravity(Gravity.CENTER);
        loading.setPadding(0, Ui.dp(this, 24), 0, Ui.dp(this, 24));
        list.addView(loading);
        sh.body.addView(list);
        sh.show();
        reloadReqs(list, sh);
    }

    private void reloadReqs(final LinearLayout list, final Ui.Sheet sh) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                List<Object> in = new ArrayList<>();
                List<Object> out = new ArrayList<>();
                List<Object> inv = new ArrayList<>();
                try {
                    ensureApi();
                    in.addAll(api.friendRequests("in"));
                    out.addAll(api.friendRequests("out"));
                    inv.addAll(api.groupInvites());
                } catch (Exception ignored) {
                }
                final List<Object> fi = in, fo = out, fv = inv;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        renderReqs(list, fi, fo, fv, sh);
                        applyFrBadge(fi, fv);
                    }
                });
            }
        });
    }

    private void renderReqs(LinearLayout list, List<Object> in, List<Object> out,
                            List<Object> invites, final Ui.Sheet sh) {
        list.removeAllViews();
        // 群邀请排在最前：被拉进群要本人点头，这条不能藏在好友申请下面
        for (Object o : invites) {
            Map<String, Object> iv = ImApi.asMap(o);
            if (iv == null) continue;
            if (list.getChildCount() == 0) list.addView(secLabel("群邀请"));
            list.addView(inviteRow(iv, list, sh));
        }
        List<Object> pend = new ArrayList<>();
        List<Object> done = new ArrayList<>();
        List<Object> outgoing = new ArrayList<>();
        for (Object o : in) {
            Map<String, Object> r = ImApi.asMap(o);
            if ("pending".equals(Json.str(r.get("status"), ""))) pend.add(o);
            else done.add(o);
        }
        for (Object o : out) {
            Map<String, Object> r = ImApi.asMap(o);
            if ("pending".equals(Json.str(r.get("status"), ""))) outgoing.add(o);
        }
        if (list.getChildCount() == 0 && pend.isEmpty() && done.isEmpty() && outgoing.isEmpty()) {
            TextView t = Ui.text(this, "还没有人申请加你。\n把用户名告诉朋友，让 TA 来搜你。", 13, Ui.SUB, Typeface.NORMAL);
            t.setGravity(Gravity.CENTER);
            t.setLineSpacing(Ui.dp(this, 3), 1.15f);
            t.setPadding(0, Ui.dp(this, 28), 0, Ui.dp(this, 20));
            list.addView(t);
            return;
        }
        if (!pend.isEmpty()) {
            list.addView(secLabel("待处理"));
            for (Object o : pend) list.addView(reqRow(ImApi.asMap(o), true, list, sh));
        }
        if (!outgoing.isEmpty()) {
            list.addView(secLabel("我发出的"));
            for (Object o : outgoing) list.addView(reqRow(ImApi.asMap(o), false, list, sh));
        }
        if (!done.isEmpty()) {
            list.addView(secLabel("已处理"));
            for (Object o : done) list.addView(reqRow(ImApi.asMap(o), false, list, sh));
        }
    }

    private View reqRow(final Map<String, Object> r, final boolean actionable,
                        final LinearLayout list, final Ui.Sheet sh) {
        String un = Json.str(r.get("username"), "");
        String nick = Json.str(r.get("nickname"), "");
        String show = nick.isEmpty() ? un : nick;
        String greeting = Json.str(r.get("greeting"), "");
        String status = Json.str(r.get("status"), "");

        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 9), 0, Ui.dp(this, 9));
        Ui.AvatarView av = new Ui.AvatarView(this, show, Ui.dp(this, 42));
        av.setAvatar(Json.str(r.get("avatar"), ""));
        row.addView(av);

        LinearLayout col = Ui.column(this);
        col.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 8), 0);
        col.addView(Ui.text(this, show, 14.5f, Ui.TEXT, Ui.W700));
        TextView sub = Ui.text(this, greeting.isEmpty() ? "请求加你为好友" : greeting,
                12.5f, Ui.SUB, Typeface.NORMAL);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        sub.setPadding(0, Ui.dp(this, 2), 0, 0);
        col.addView(sub);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (actionable) {
            final String rid = Json.str(r.get("id"), "");
            TextView ok = Ui.text(this, "接受", 13, 0xFFFFFFFF, Ui.W700);
            ok.setGravity(Gravity.CENTER);
            ok.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 10, this));
            ok.setPadding(Ui.dp(this, 13), Ui.dp(this, 7), Ui.dp(this, 13), Ui.dp(this, 7));
            ok.setClickable(true);
            ok.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    handleReq(rid, "accept", list, sh);
                }
            });
            TextView no = Ui.text(this, "拒绝", 13, Ui.TEXT, Ui.W700);
            no.setGravity(Gravity.CENTER);
            no.setBackground(Ui.pressable(Ui.FIELD, 0xFFE4E1DA, 10, this));
            no.setPadding(Ui.dp(this, 13), Ui.dp(this, 7), Ui.dp(this, 13), Ui.dp(this, 7));
            no.setClickable(true);
            no.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    handleReq(rid, "reject", list, sh);
                }
            });
            LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nlp.leftMargin = Ui.dp(this, 8);
            row.addView(ok);
            row.addView(no, nlp);
        } else {
            String tail = "accepted".equals(status) ? "已添加"
                    : ("rejected".equals(status) ? "已拒绝" : "等待验证");
            row.addView(Ui.text(this, tail, 12.5f, Ui.SUB, Typeface.NORMAL));
        }
        return row;
    }

    /** 一条群邀请：群名 + 谁邀请的 + 加入/忽略。等群主确认的只显示状态，不给按钮。 */
    private View inviteRow(final Map<String, Object> iv, final LinearLayout list, final Ui.Sheet sh) {
        String title = Json.str(iv.get("title"), "");
        if (title.isEmpty()) title = "群聊";
        String by = Json.str(iv.get("inviter"), "");
        String status = Json.str(iv.get("status"), "");
        String invId = Json.str(iv.get("id"), "");

        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 9), 0, Ui.dp(this, 9));
        Ui.AvatarView av = new Ui.AvatarView(this, title, Ui.dp(this, 42));
        row.addView(av);

        LinearLayout col = Ui.column(this);
        col.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 8), 0);
        col.addView(Ui.text(this, title, 14.5f, Ui.TEXT, Ui.W700));
        String sub = "waiting_owner".equals(status) ? "已申请，等待群主确认"
                : (by.isEmpty() ? "邀请你加入群聊" : by + " 邀请你加入");
        TextView subTv = Ui.text(this, sub, 12.5f, Ui.SUB, Typeface.NORMAL);
        subTv.setSingleLine(true);
        subTv.setEllipsize(TextUtils.TruncateAt.END);
        subTv.setPadding(0, Ui.dp(this, 2), 0, 0);
        col.addView(subTv);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if ("waiting_owner".equals(status)) {
            row.addView(Ui.text(this, "等待确认", 12.5f, Ui.SUB, Typeface.NORMAL));
            return row;
        }
        TextView ok = Ui.text(this, "加入", 13, 0xFFFFFFFF, Ui.W700);
        ok.setGravity(Gravity.CENTER);
        ok.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 10, this));
        ok.setPadding(Ui.dp(this, 13), Ui.dp(this, 7), Ui.dp(this, 13), Ui.dp(this, 7));
        ok.setClickable(true);
        ok.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                actInvite(invId, "accept", list, sh);
            }
        });
        TextView no = Ui.text(this, "忽略", 13, Ui.TEXT, Ui.W700);
        no.setGravity(Gravity.CENTER);
        no.setBackground(Ui.pressable(Ui.FIELD, 0xFFE4E1DA, 10, this));
        no.setPadding(Ui.dp(this, 13), Ui.dp(this, 7), Ui.dp(this, 13), Ui.dp(this, 7));
        no.setClickable(true);
        no.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                actInvite(invId, "reject", list, sh);
            }
        });
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.leftMargin = Ui.dp(this, 8);
        row.addView(ok);
        row.addView(no, nlp);
        return row;
    }

    private void actInvite(final String invId, final String act,
                           final LinearLayout list, final Ui.Sheet sh) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    ensureApi();
                    err = api.handleGroupInvite(invId, act);
                } catch (Exception e) {
                    err = "操作失败，检查一下网络";
                }
                final String msg = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (msg != null) {
                            Ui.sheet(MainActivity.this, "没能完成", msg, null, "知道了", null);
                            return;
                        }
                        if ("accept".equals(act)) Toast.makeText(MainActivity.this, "已加入群聊", Toast.LENGTH_SHORT).show();
                        reload();
                        reloadReqs(list, sh);
                    }
                });
            }
        });
    }

    private void handleReq(final String rid, final String act,
                           final LinearLayout list, final Ui.Sheet sh) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    err = api.handleFriendRequest(rid, act, "", new ArrayList<String>());
                } catch (Exception e) {
                    err = "操作失败，检查一下网络";
                }
                final String msg = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (msg != null) {
                            Ui.sheet(MainActivity.this, "没能完成", msg, null, "知道了", null);
                            return;
                        }
                        loadFriends("");
                        reloadReqs(list, sh);
                    }
                });
            }
        });
    }

    private void openWith(String userId, String name) {
        openWith(userId, name, "");
    }

    private void openWith(final String userId, final String name, final String avatarUrl) {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String convId = null;
                String err = null;
                try {
                    ensureApi();
                    convId = api.openDm(userId);
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String cid = convId;
                final String e2 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (cid == null || cid.isEmpty()) {
                            // 唯一会失败的正常情况：还不是好友（服务端拦的）
                            if (e2 != null && !e2.isEmpty()) {
                                new android.app.AlertDialog.Builder(MainActivity.this)
                                        .setMessage(e2.contains("好友") ? "还不是好友，先在通讯录发个好友申请。"
                                                : "打不开这个会话：" + e2)
                                        .setPositiveButton("知道了", null)
                                        .show();
                            }
                            return;
                        }
                        Intent i = new Intent(MainActivity.this, ChatActivity.class);
                        i.putExtra("conv", cid);
                        i.putExtra("title", name);
                        i.putExtra("avatar", avatarUrl);
                        i.putExtra("kind", "dm");
                        startActivity(i);
                        selectTab(TAB_CHAT);
                        reload();
                    }
                });
            }
        });
    }

    /** 会话里除自己以外那个人的头像（data URL），没有就返回空走首字母。 */
    private String peerAvatar(Map<String, Object> c) {
        List<Object> ms = Json.arr(c.get("members"));
        for (Object o : ms) {
            Map<String, Object> m = ImApi.asMap(o);
            String uid = Json.str(m.get("id"), Json.str(m.get("user_id"), ""));
            if (uid.isEmpty() || uid.equals(session.userId)) continue;
            String av = Json.str(m.get("avatar"), "");
            if (!av.isEmpty()) return av;
        }
        return "";
    }

    /** 会话里除自己以外那个人的显示名：昵称 > 用户名。 */
    private String peerName(Map<String, Object> c) {
        List<Object> ms = Json.arr(c.get("members"));
        for (Object o : ms) {
            Map<String, Object> m = ImApi.asMap(o);
            String uid = Json.str(m.get("id"), Json.str(m.get("user_id"), ""));
            if (uid.isEmpty() || uid.equals(session.userId)) continue;
            String nick = Json.str(m.get("nickname"), "");
            if (!nick.isEmpty()) return nick;
            String un = Json.str(m.get("username"), "");
            if (!un.isEmpty()) return un;
        }
        return "";
    }
}
