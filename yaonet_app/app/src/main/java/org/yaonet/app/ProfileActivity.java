package org.yaonet.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.yaonet.core.Crypto;
import org.yaonet.core.ImApi;
import org.yaonet.core.Json;
import org.yaonet.core.Session;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Map;

/**
 * 编辑资料：头像 / 昵称 / 签名。对应 web 的 openProfileEdit ——
 * 头像是本机先压成 256 方图再传（服务端只存这一份 base64 小图，一行 D1 装得下）。
 */
public class ProfileActivity extends Activity {

    private static final int PICK = 1001;

    private Session session;
    private ImApi api;
    private Ui.AvatarView av;
    private EditText nick, bio;
    private TextView tip, save;
    private String avatar = "";
    private String name = "";
    private boolean busy;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.statusBar(this, Ui.CARD, true);
        session = Session.load();
        if (session == null) {
            finish();
            return;
        }
        name = session.displayName != null && !session.displayName.isEmpty()
                ? session.displayName : session.username;
        build();
        load();
    }

    private TextView nickCount, bioCount;

    private void build() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.CARD);

        // 顶栏：返回 + 标题 + 保存
        LinearLayout bar = Ui.row(this);
        bar.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 10));
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = Ui.text(this, "‹", 26, Ui.TEXT, Typeface.NORMAL);
        back.setGravity(Gravity.CENTER);
        back.setBackground(Ui.pressable(0x00000000, Ui.ACCENT_SOFT, 12, this));
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(back, new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36)));
        TextView title = Ui.text(this, "编辑资料", 17, Ui.TEXT, Typeface.BOLD);
        title.setPadding(Ui.dp(this, 10), 0, 0, 0);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        save = Ui.text(this, "保存", 14, Ui.ACCENT, Typeface.BOLD);
        save.setGravity(Gravity.CENTER);
        save.setBackground(Ui.pressable(Ui.ACCENT_SOFT, 0xFFD8E5DD, 12, this));
        save.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        save.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doSave();
            }
        });
        bar.addView(save);
        root.addView(bar);
        root.addView(Ui.hLine(this));

        // 头像块
        LinearLayout avWrap = Ui.column(this);
        avWrap.setGravity(Gravity.CENTER);
        avWrap.setPadding(0, Ui.dp(this, 26), 0, Ui.dp(this, 6));
        av = new Ui.AvatarView(this, name, Ui.dp(this, 92));
        avWrap.addView(av);
        av.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickImage();
            }
        });
        TextView change = Ui.text(this, "点头像换一张 · 在本机压到 10KB 以内才上传", 12.5f, Ui.ACCENT, Typeface.BOLD);
        change.setGravity(Gravity.CENTER);
        change.setPadding(0, Ui.dp(this, 10), 0, 0);
        change.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickImage();
            }
        });
        avWrap.addView(change);
        root.addView(avWrap);

        tip = Ui.text(this, "只改显示名，不改 YAONET 统一账号名。保存后，正在和你聊天的人会看到新昵称和头像。",
                12, Ui.SUB, Typeface.NORMAL);
        tip.setGravity(Gravity.CENTER);
        tip.setPadding(Ui.dp(this, 26), Ui.dp(this, 12), Ui.dp(this, 26), Ui.dp(this, 18));
        root.addView(tip);

        // 昵称
        root.addView(label("昵称"));
        nick = field("显示名，最多 24 字", 24);
        nick.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                av.setName(s.toString().trim().isEmpty() ? name : s.toString().trim());
                if (nickCount != null) nickCount.setText(s.length() + "/24");
            }
        });
        root.addView(nick);
        nickCount = Ui.text(this, "0/24", 11.5f, Ui.SUB, Typeface.NORMAL);
        nickCount.setGravity(Gravity.END);
        nickCount.setPadding(0, Ui.dp(this, 4), Ui.dp(this, 20), 0);
        root.addView(nickCount);

        // 签名
        root.addView(label("签名"));
        bio = field("一句话，最多 80 字", 80);
        bio.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (bioCount != null) bioCount.setText(s.length() + "/80");
            }
        });
        root.addView(bio);
        bioCount = Ui.text(this, "0/80", 11.5f, Ui.SUB, Typeface.NORMAL);
        bioCount.setGravity(Gravity.END);
        bioCount.setPadding(0, Ui.dp(this, 4), Ui.dp(this, 20), 0);
        root.addView(bioCount);

        // 网页没有这条说明，压图规则写在头像下面的 pf-tip 上；这里留白给底部按钮呼吸
        root.addView(Ui.space(this, 10));

        setContentView(root);
    }

    private TextView label(String s) {
        TextView t = Ui.text(this, s, 12, Ui.SUB, Typeface.BOLD);
        t.setPadding(Ui.dp(this, 18), Ui.dp(this, 18), 0, Ui.dp(this, 6));
        t.setLetterSpacing(0.05f);
        return t;
    }

    private EditText field(String hint, int max) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(Ui.SUB);
        e.setTextColor(Ui.TEXT);
        e.setTextSize(15);
        e.setBackground(Ui.round(Ui.FIELD, 14, this));
        e.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        e.setFilters(new InputFilter[]{new InputFilter.LengthFilter(max)});
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, 14);
        lp.rightMargin = Ui.dp(this, 14);
        e.setLayoutParams(lp);
        return e;
    }

    private void load() {
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                Map<String, Object> me = null;
                try {
                    api = new ImApi(session.accessToken, Crypto.loadOrCreateIdentity());
                    me = api.me();
                } catch (Exception ignored) {
                }
                final Map<String, Object> got = me;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (got == null) return;
                        Map<String, Object> p = ImApi.asMap(got.get("profile"));
                        String nn = Json.str(p.get("nickname"), "");
                        String bb = Json.str(p.get("bio"), "");
                        avatar = Json.str(p.get("avatar"), "");
                        nick.setText(nn);
                        bio.setText(bb);
                        if (!nn.isEmpty()) {
                            name = nn;
                            av.setName(nn);
                        }
                        av.setAvatar(avatar);
                    }
                });
            }
        });
    }

    private void pickImage() {
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.setType("image/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(Intent.createChooser(i, "选择头像"), PICK);
        } catch (Exception e) {
            Toast("这台机器没有可用的图片选择器");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != PICK || res != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        tip.setText("正在处理图片…");
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String url = null;
                String note = null;
                String err = null;
                try {
                    String[] got = toDataUrl(uri);
                    url = got[0];
                    note = got[1];
                } catch (Throwable t) {
                    err = t.getMessage();
                }
                final String u = url;
                final String n = note;
                final String e = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (u == null) {
                            tip.setText("这张图读不了：" + (e == null ? "未知原因" : e));
                            return;
                        }
                        avatar = u;
                        av.setAvatar(u);
                        tip.setText(n + " · 点右上角保存生效");
                    }
                });
            }
        });
    }

    /** 网页 AV_MAX_BYTES：头像在本机压到 10KB 以内才上传。 */
    private static final int AV_MAX_BYTES = 10 * 1024;

    /**
     * 照网页 compressAvatar()：居中裁方 → 尺寸从 256 逐档降到 96、质量 82→42，
     * 一旦 ≤10KB 立刻收手；WebP 优先，编不了才退 JPEG。返回 {dataUrl, 给界面显示的说明}。
     */
    private String[] toDataUrl(Uri uri) throws Exception {
        BitmapFactory.Options probe = new BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        InputStream in = getContentResolver().openInputStream(uri);
        BitmapFactory.decodeStream(in, null, probe);
        if (in != null) in.close();
        if (probe.outWidth <= 0) throw new IllegalStateException("不是有效的图片");

        int scale = 1;
        while (probe.outWidth / scale > 1024 || probe.outHeight / scale > 1024) scale *= 2;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = scale;
        in = getContentResolver().openInputStream(uri);
        Bitmap src = BitmapFactory.decodeStream(in, null, o);
        if (in != null) in.close();
        if (src == null) throw new IllegalStateException("解码失败");

        int side = Math.min(src.getWidth(), src.getHeight());
        int x = (src.getWidth() - side) / 2;
        int y = (src.getHeight() - side) / 2;
        Bitmap square = Bitmap.createBitmap(src, x, y, side, side);

        Bitmap.CompressFormat webp = Build.VERSION.SDK_INT >= 30
                ? Bitmap.CompressFormat.WEBP_LOSSY : Bitmap.CompressFormat.WEBP;

        byte[] best = null;
        int bestSize = 0;
        String bestMime = "image/webp";
        int[] sizes = {256, 224, 192, 160, 128, 96};
        int[] quals = {82, 70, 60, 50, 42};
        outer:
        for (int size : sizes) {
            Bitmap scaled = Bitmap.createScaledBitmap(square, size, size, true);
            for (int q : quals) {
                byte[] bytes = null;
                String mime = "image/webp";
                try {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    scaled.compress(webp, q, bos);
                    bytes = bos.toByteArray();
                } catch (Throwable ignored) {
                    bytes = null;
                }
                if (bytes == null || bytes.length == 0) {
                    // 个别机型编不了 WebP，退回 JPEG（网页也是这个顺序）
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    scaled.compress(Bitmap.CompressFormat.JPEG, q, bos);
                    bytes = bos.toByteArray();
                    mime = "image/jpeg";
                }
                if (best == null || bytes.length < best.length) {
                    best = bytes;
                    bestSize = size;
                    bestMime = mime;
                }
                if (bytes.length <= AV_MAX_BYTES) {
                    best = bytes;
                    bestSize = size;
                    bestMime = mime;
                    if (scaled != square) scaled.recycle();
                    break outer;
                }
            }
            if (scaled != square) scaled.recycle();
        }
        if (src != square) src.recycle();
        if (best == null) throw new IllegalStateException("压不出可用的图");
        String url = "data:" + bestMime + ";base64,"
                + Base64.encodeToString(best, Base64.NO_WRAP);
        String note = String.format(java.util.Locale.CHINA, "已压到 %.1f KB（%d×%d · %s）",
                best.length / 1024f, bestSize, bestSize, "image/webp".equals(bestMime) ? "WebP" : "JPEG");
        return new String[]{url, note};
    }

    private void doSave() {
        if (busy) return;
        busy = true;
        save.setAlpha(0.5f);
        final String nn = nick.getText().toString().trim();
        final String bb = bio.getText().toString().trim();
        final String av0 = avatar;
        tip.setText("正在保存…");
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try {
                    if (api == null) throw new IllegalStateException("还没连上服务器");
                    Map<String, Object> r = api.updateProfile(nn, bb, av0);
                    Map<String, Object> p = ImApi.asMap(r.get("profile"));
                    session.displayName = Json.str(p.get("nickname"), nn);
                    if (session.displayName == null || session.displayName.isEmpty()) {
                        session.displayName = nn;
                    }
                    session.save();
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final String e2 = err;
                Ui.ui.post(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        save.setAlpha(1f);
                        if (e2 == null) {
                            Toast("已保存");
                            setResult(RESULT_OK);
                            finish();
                        } else {
                            tip.setText("保存失败：" + e2);
                        }
                    }
                });
            }
        });
    }

    private void Toast(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }
}
