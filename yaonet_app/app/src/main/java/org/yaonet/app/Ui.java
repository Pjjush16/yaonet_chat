package org.yaonet.app;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 一套极小的自绘工具：颜色、圆角、头像、排版。不引任何第三方库。 */
final class Ui {

    // 取自 web/index.html 的 :root 变量，逐值对齐（--bg/--panel/--ink/--muted/--accent/--accent-soft/--line）
    static final int BG = 0xFFF7F6F3;          // --bg
    static final int CARD = 0xFFFFFEFC;        // --panel
    static final int ACCENT = 0xFF2D5A4A;      // --accent
    static final int ACCENT_SOFT = 0xFFE6EFE9; // --accent-soft
    static final int TEXT = 0xFF1A1A1A;        // --ink
    static final int SUB = 0xFF8A8781;         // --muted
    static final int LINE = 0x12000000;        // rgba(0,0,0,.07)
    static final int FIELD = 0xFFF1F0EC;       // 网页 .tabs / :hover 的底
    static final int BUBBLE_ME = 0xFF2D5A4A;   // --bubble-me
    static final int BUBBLE_ME_INK = 0xFFF4F8F5; // --bubble-me-ink
    static final int BUBBLE_YOU = 0xFFFFFFFF;  // --bubble-you
    static final int ONLINE = 0xFF31C46A;      // .presence / .ondot
    static final int OFFLINE = 0xFFC9C6C0;     // .offdot

    static final ExecutorService io = Executors.newFixedThreadPool(3);
    static final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());

    private Ui() {
    }

    static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics()));
    }

    static GradientDrawable round(int color, float radiusDp, Context c) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    static GradientDrawable roundStroke(int fill, int stroke, float radiusDp, Context c) {
        GradientDrawable d = round(fill, radiusDp, c);
        d.setStroke(Math.max(1, dp(c, 0.7f)), stroke);
        return d;
    }

    static TextView text(Context c, String s, float sp, int color, int style) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.DEFAULT, style);
        t.setIncludeFontPadding(false);
        return t;
    }

    static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static View hLine(Context c) {
        View v = new View(c);
        v.setBackgroundColor(LINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(c, 0.6f))));
        return v;
    }

    static View space(Context c, int h) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, h));
        return v;
    }

    /** 圆形头像：首字母 + 由名字散列出的柔和底色。 */
    static View avatar(Context c, String name, int sizeDp) {
        return new AvatarView(c, name, dp(c, sizeDp));
    }

    static void statusBar(Activity a, int color, boolean darkIcons) {
        a.getWindow().setStatusBarColor(color);
        if (Build.VERSION.SDK_INT >= 23) {
            int f = a.getWindow().getDecorView().getSystemUiVisibility();
            if (darkIcons) f |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            else f &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            a.getWindow().getDecorView().setSystemUiVisibility(f);
        }
    }

    static String hhmm(long sec) {
        if (sec <= 0) return "";
        long now = System.currentTimeMillis() / 1000;
        SimpleDateFormat f = new SimpleDateFormat(
                now - sec < 86400 ? "HH:mm" : "MM-dd", Locale.CHINA);
        return f.format(new Date(sec * 1000));
    }

    /** 毫秒时间戳 → 2026/12/26（设备列表那类「创建日期」用）。 */
    static String date(long ms) {
        if (ms <= 0) return "";
        return new SimpleDateFormat("yyyy/MM/dd", Locale.CHINA).format(new Date(ms));
    }

    static int unreadColor() {
        return ACCENT;
    }

    static int colorFor(String name) {
        int h = name == null ? 0 : name.hashCode();
        int[][] palette = {
                {0xFF, 0xE8, 0xF3, 0xEC}, {0xFF, 0xE8, 0xEE, 0xF6},
                {0xFF, 0xF6, 0xEE, 0xE6}, {0xFF, 0xF0, 0xEA, 0xF4},
                {0xFF, 0xE9, 0xF1, 0xF2}, {0xFF, 0xF4, 0xEC, 0xEA}};
        int[] p = palette[Math.abs(h) % palette.length];
        return Color.rgb(p[1], p[2], p[3]);
    }

    /** 圆形头像视图。 */
    static final class AvatarView extends View {
        private String ch;
        private final Paint circle = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint letter = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final android.graphics.Path clip = new android.graphics.Path();
        private final Paint imgPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private android.graphics.Bitmap bmp;
        // 头像 data URL 是 10KB 级别的小图，解码很快，但列表滚动会反复调，留一层缓存省 CPU
        private static final android.util.LruCache<String, android.graphics.Bitmap> CACHE =
                new android.util.LruCache<>(64);

        AvatarView(Context c, String name, int sizePx) {
            super(c);
            letter.setColor(ACCENT);
            letter.setTypeface(Typeface.DEFAULT_BOLD);
            letter.setTextAlign(Paint.Align.CENTER);
            setLayoutParams(new LinearLayout.LayoutParams(sizePx, sizePx));
            setName(name);
        }

        /** 传 data:image/...;base64,xxx；传空字符串或非图片则回落到首字母。 */
        void setAvatar(String dataUrl) {
            android.graphics.Bitmap b = null;
            if (dataUrl != null && dataUrl.startsWith("data:image/")) {
                b = CACHE.get(dataUrl);
                if (b == null) {
                    int i = dataUrl.indexOf("base64,");
                    if (i > 0) {
                        try {
                            byte[] raw = android.util.Base64.decode(dataUrl.substring(i + 7), android.util.Base64.DEFAULT);
                            b = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.length);
                            if (b != null) CACHE.put(dataUrl, b);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            this.bmp = b;
            invalidate();
        }

        void setName(String name) {
            String n = name == null ? "" : name.trim();
            this.ch = n.isEmpty() ? "?" : n.substring(0, 1).toUpperCase();
            circle.setColor(colorFor(n));
            invalidate();
        }

        @Override
        protected void onMeasure(int w, int h) {
            super.onMeasure(w, h);
            int s = getMeasuredWidth();
            setMeasuredDimension(s, s);
        }

        private android.graphics.LinearGradient grad;
        private int gradSize = -1;

        @Override
        protected void onDraw(Canvas canvas) {
            int s = Math.min(getWidth(), getHeight());
            if (grad == null || gradSize != s) {
                // 网页 .avatar 用的是固定渐变，不跟名字走
                grad = new android.graphics.LinearGradient(0, 0, s * 0.3f, s,
                        0xFFE8EEE9, 0xFFD7E4DC, android.graphics.Shader.TileMode.CLAMP);
                gradSize = s;
            }
            float r = s * 13f / 38f;   // 半径严格按 .avatar 的 13px/38px 比例
            rect.set(0, 0, s, s);
            if (bmp != null) {
                // .avatar img{object-fit:cover} 等价：裁成正方形铺满
                int save = canvas.save();
                clip.reset();
                clip.addRoundRect(rect, r, r, android.graphics.Path.Direction.CW);
                canvas.clipPath(clip);
                float bw = bmp.getWidth(), bh = bmp.getHeight();
                float k = Math.max(s / bw, s / bh);
                float dw = bw * k, dh = bh * k;
                android.graphics.RectF dst = new android.graphics.RectF(
                        (s - dw) / 2f, (s - dh) / 2f, (s + dw) / 2f, (s + dh) / 2f);
                canvas.drawBitmap(bmp, null, dst, imgPaint);
                canvas.restoreToCount(save);
                return;
            }
            circle.setShader(grad);
            canvas.drawRoundRect(rect, r, r, circle);
            letter.setTextSize(s * 0.4f);
            Paint.FontMetrics fm = letter.getFontMetrics();
            float baseline = s / 2f - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(ch, s / 2f, baseline, letter);
        }
    }

    /**
     * 统一弹层：自绘圆角卡片，替代系统 AlertDialog。
     * 系统弹层既不是这套视觉，message 与 items 并存时还会把操作项整段吞掉。
     * okText 为 null 时不显示主按钮；ghostText 为 null 时默认「关闭」。
     */
    static android.app.Dialog sheet(final Context c, String title, String body,
                                   final String okText, String ghostText, final Runnable onOk) {
        LinearLayout card = column(c);
        card.setBackground(round(0xFFFFFFFF, 20, c));
        card.setPadding(dp(c, 18), dp(c, 18), dp(c, 18), dp(c, 16));

        TextView t = text(c, title, 17.5f, TEXT, Typeface.BOLD);
        t.setLetterSpacing(-0.01f);
        t.setPadding(0, 0, 0, dp(c, 8));
        card.addView(t, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (body != null && !body.isEmpty()) {
            TextView b = text(c, body, 12.5f, SUB, Typeface.NORMAL);
            b.setLineSpacing(dp(c, 3), 1.12f);
            card.addView(b, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        final android.app.Dialog d = new android.app.Dialog(c);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        if (okText != null) {
            TextView ok = text(c, okText, 15, 0xFFFFFFFF, Typeface.BOLD);
            ok.setGravity(Gravity.CENTER);
            ok.setBackground(pressable(ACCENT, 0xFF24493C, 16, c));
            ok.setPadding(0, dp(c, 13), 0, dp(c, 13));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(c, 14);
            ok.setLayoutParams(lp);
            ok.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    d.dismiss();
                    if (onOk != null) onOk.run();
                }
            });
            card.addView(ok);
        }

        TextView g = text(c, ghostText == null ? "关闭" : ghostText, 14.5f, TEXT, Typeface.NORMAL);
        g.setGravity(Gravity.CENTER);
        g.setBackground(pressable(FIELD, 0xFFE7E4DE, 16, c));
        g.setPadding(0, dp(c, 12), 0, dp(c, 12));
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        glp.topMargin = dp(c, 8);
        g.setLayoutParams(glp);
        g.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        card.addView(g);

        d.setContentView(card);
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics m = c.getResources().getDisplayMetrics();
            w.setLayout((int) (m.widthPixels * 0.92f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.setCanceledOnTouchOutside(true);
        d.show();
        return d;
    }

    /** 简易圆点（未读徽章用不到，聊天里当“在线”指示）。 */
    static View dot(Context c, int color, int sizeDp) {
        View v = new View(c);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        v.setBackground(d);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp)));
        return v;
    }


    // ---------------- 以下为对齐网页端补的基础件 ----------------

    // 与网页 ico() 那 8 个路径一一对应（user/phone/key/save/refresh/qr/lock/cloud），外加发送、回到底部
    static final int IC_ADD = 1, IC_CHAT = 2, IC_PEOPLE = 3, IC_ME = 4, IC_BACK = 5, IC_LOCK = 6;
    static final int IC_USER = 7, IC_PHONE = 8, IC_KEY = 9, IC_SAVE = 10, IC_REFRESH = 11;
    static final int IC_QR = 12, IC_CLOUD = 13, IC_SEND = 14, IC_DOWN = 15, IC_CHECK = 16;
    static final int IC_MIC = 17, IC_STOP = 18, IC_TRASH = 19, IC_SPIN = 20;

    /** 线性图标（对应网页里的 24×24 stroke=1.9~2.2 那批 svg），纯 Path 手绘，不引资源。 */
    static final class Icon extends View {
        private final int type;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path path = new android.graphics.Path();
        private final RectF r = new RectF();

        Icon(Context c, int type, int sizePx, int color) {
            super(c);
            this.type = type;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setColor(color);
            setLayoutParams(new LinearLayout.LayoutParams(sizePx, sizePx));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float s = Math.min(getWidth(), getHeight());
            float w = s / 24f;                       // 24 单位网格
            p.setStrokeWidth(w * 2f);
            path.reset();
            if (type == IC_ADD) {
                p.setStyle(Paint.Style.STROKE);
                canvas.drawLine(s / 2f, 5 * w, s / 2f, 19 * w, p);
                canvas.drawLine(5 * w, s / 2f, 19 * w, s / 2f, p);
                return;
            }
            if (type == IC_CHAT) {
                p.setStyle(Paint.Style.STROKE);
                // 圆角气泡 + 小尾巴
                r.set(3.6f * w, 4.6f * w, 20.4f * w, 16.2f * w);
                canvas.drawRoundRect(r, 6.4f * w, 6.4f * w, p);
                canvas.drawLine(8.4f * w, 16.2f * w, 7.2f * w, 20.4f * w, p);
                canvas.drawLine(7.2f * w, 20.4f * w, 12.2f * w, 16.5f * w, p);
                return;
            }
            if (type == IC_PEOPLE) {
                p.setStyle(Paint.Style.STROKE);
                canvas.drawCircle(9.2f * w, 7.8f * w, 3.5f * w, p);
                r.set(2.6f * w, 14.8f * w, 15.8f * w, 20.2f * w);
                canvas.drawArc(r, 180, 180, false, p);
                r.set(13.4f * w, 12.2f * w, 22.2f * w, 20.2f * w);
                canvas.drawArc(r, 200, 160, false, p);
                return;
            }
            if (type == IC_ME) {
                p.setStyle(Paint.Style.STROKE);
                canvas.drawCircle(12 * w, 7.8f * w, 3.7f * w, p);
                r.set(4.2f * w, 14.2f * w, 19.8f * w, 20.4f * w);
                canvas.drawArc(r, 180, 180, false, p);
                return;
            }
            if (type == IC_BACK) {
                p.setStyle(Paint.Style.STROKE);
                canvas.drawLine(15 * w, 5 * w, 8 * w, 12 * w, p);
                canvas.drawLine(8 * w, 12 * w, 15 * w, 19 * w, p);
                return;
            }
            if (type == IC_LOCK) {
                p.setStyle(Paint.Style.STROKE);
                r.set(4.4f * w, 10.6f * w, 19.6f * w, 20.4f * w);
                canvas.drawRoundRect(r, 2.2f * w, 2.2f * w, p);
                r.set(8 * w, 4.6f * w, 16 * w, 12.6f * w);
                canvas.drawArc(r, 180, 180, false, p);
                return;
            }
            if (type == IC_USER) {                    // web ico('user')
                p.setStyle(Paint.Style.STROKE);
                canvas.drawCircle(12 * w, 8 * w, 3.6f * w, p);
                r.set(4.5f * w, 14.9f * w, 19.5f * w, 20.5f * w);
                canvas.drawArc(r, 180, 180, false, p);
                return;
            }
            if (type == IC_PHONE) {                   // web ico('phone')
                p.setStyle(Paint.Style.STROKE);
                r.set(7 * w, 3 * w, 17 * w, 21 * w);
                canvas.drawRoundRect(r, 2.4f * w, 2.4f * w, p);
                canvas.drawLine(10.5f * w, 18.2f * w, 13.5f * w, 18.2f * w, p);
                return;
            }
            if (type == IC_KEY) {                     // web ico('key')
                p.setStyle(Paint.Style.STROKE);
                canvas.drawCircle(9.6f * w, 9.6f * w, 3.7f * w, p);
                canvas.drawLine(12.2f * w, 12.2f * w, 20.4f * w, 20.4f * w, p);
                canvas.drawLine(16 * w, 16 * w, 14 * w, 18f * w, p);
                canvas.drawLine(18.4f * w, 18.4f * w, 16.4f * w, 20.4f * w, p);
                return;
            }
            if (type == IC_SAVE) {                    // web ico('save')
                p.setStyle(Paint.Style.STROKE);
                r.set(5 * w, 4.5f * w, 19 * w, 20.5f * w);
                canvas.drawRoundRect(r, 1.6f * w, 1.6f * w, p);
                canvas.drawLine(8f * w, 4.5f * w, 8f * w, 9.5f * w, p);
                canvas.drawLine(15f * w, 4.5f * w, 15f * w, 9.5f * w, p);
                canvas.drawLine(8f * w, 9.5f * w, 15f * w, 9.5f * w, p);
                r.set(8.5f * w, 14f * w, 15.5f * w, 20.5f * w);
                canvas.drawRect(r, p);
                return;
            }
            if (type == IC_REFRESH) {                 // web ico('refresh')
                p.setStyle(Paint.Style.STROKE);
                r.set(4 * w, 4f * w, 20f * w, 20f * w);
                canvas.drawArc(r, -55, 305, false, p);
                p.setStyle(Paint.Style.FILL);
                path.reset();
                path.moveTo(19.4f * w, 3.4f * w);
                path.lineTo(20.6f * w, 8.6f * w);
                path.lineTo(15.4f * w, 7.4f * w);
                path.close();
                canvas.drawPath(path, p);
                p.setStyle(Paint.Style.STROKE);
                return;
            }
            if (type == IC_QR) {                      // web ico('qr')
                p.setStyle(Paint.Style.STROKE);
                float s3 = 6 * w;
                r.set(4 * w, 4f * w, 4 * w + s3, 4 * w + s3);
                canvas.drawRoundRect(r, 1.2f * w, 1.2f * w, p);
                r.set(14 * w, 4f * w, 14 * w + s3, 4 * w + s3);
                canvas.drawRoundRect(r, 1.2f * w, 1.2f * w, p);
                r.set(4 * w, 14f * w, 4 * w + s3, 14 * w + s3);
                canvas.drawRoundRect(r, 1.2f * w, 1.2f * w, p);
                p.setStyle(Paint.Style.FILL);
                canvas.drawRect(14 * w, 14 * w, 16 * w, 16 * w, p);
                p.setStyle(Paint.Style.STROKE);
                canvas.drawLine(18 * w, 14 * w, 20 * w, 14 * w, p);
                canvas.drawLine(20 * w, 14 * w, 20 * w, 20 * w, p);
                canvas.drawLine(14 * w, 20 * w, 20 * w, 20 * w, p);
                canvas.drawLine(14 * w, 18 * w, 16 * w, 18 * w, p);
                return;
            }
            if (type == IC_CLOUD) {                   // web ico('cloud')
                p.setStyle(Paint.Style.STROKE);
                path.reset();
                path.moveTo(7 * w, 18.5f * w);
                path.lineTo(17 * w, 18.5f * w);
                path.cubicTo(19.6f * w, 18.5f * w, 20.6f * w, 16.2f * w, 19.3f * w, 14.2f * w);
                path.cubicTo(20.4f * w, 10.6f * w, 16.4f * w, 8.4f * w, 13.4f * w, 9.6f * w);
                path.cubicTo(11 * w, 6.4f * w, 5.8f * w, 7.8f * w, 5.6f * w, 11.2f * w);
                path.cubicTo(3.4f * w, 11.8f * w, 3.6f * w, 15.4f * w, 5.4f * w, 16.2f * w);
                path.cubicTo(5.6f * w, 17.8f * w, 6.2f * w, 18.4f * w, 7 * w, 18.5f * w);
                canvas.drawPath(path, p);
                return;
            }
            if (type == IC_SEND) {                    // web .ic-arrow（纸飞机）
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(w * 2.4f);
                canvas.drawLine(12 * w, 19.5f * w, 12 * w, 5.2f * w, p);
                canvas.drawLine(5.4f * w, 11.6f * w, 12 * w, 5f * w, p);
                canvas.drawLine(18.6f * w, 11.6f * w, 12 * w, 5f * w, p);
                p.setStrokeWidth(w * 2f);
                return;
            }
            if (type == IC_DOWN) {                    // web #btnDown
                p.setStyle(Paint.Style.STROKE);
                canvas.drawLine(12 * w, 5 * w, 12 * w, 19 * w, p);
                canvas.drawLine(6 * w, 13 * w, 12 * w, 19 * w, p);
                canvas.drawLine(18 * w, 13 * w, 12 * w, 19 * w, p);
                return;
            }
            if (type == IC_CHECK) {                   // 选中标记
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(w * 2.6f);
                canvas.drawLine(5 * w, 12.5f * w, 9.8f * w, 17.2f * w, p);
                canvas.drawLine(9.8f * w, 17.2f * w, 19 * w, 7.4f * w, p);
                p.setStrokeWidth(w * 2f);
                return;
            }
            if (type == IC_MIC) {                     // web .ic-mic（18×18 / 线宽 2）
                p.setStyle(Paint.Style.STROKE);
                r.set(8.5f * w, 2.3f * w, 15.5f * w, 13.9f * w);
                canvas.drawRoundRect(r, 3.5f * w, 3.5f * w, p);
                r.set(5.9f * w, 5.3f * w, 18.1f * w, 17.5f * w);
                canvas.drawArc(r, 180, 180, false, p);
                canvas.drawLine(12 * w, 17.2f * w, 12 * w, 20.6f * w, p);
                return;
            }
            if (type == IC_STOP) {                    // web .ic-stop（实心方块 12×12 r2.5）
                p.setStyle(Paint.Style.FILL);
                r.set(6 * w, 6 * w, 18 * w, 18 * w);
                canvas.drawRoundRect(r, 2.5f * w, 2.5f * w, p);
                return;
            }
            if (type == IC_TRASH) {                   // web #recDel 的垃圾桶
                p.setStyle(Paint.Style.STROKE);
                canvas.drawLine(4 * w, 7 * w, 20 * w, 7 * w, p);
                canvas.drawLine(9.5f * w, 7 * w, 9.5f * w, 5.4f * w, p);
                canvas.drawLine(9.5f * w, 5.4f * w, 14.5f * w, 5.4f * w, p);
                canvas.drawLine(14.5f * w, 5.4f * w, 14.5f * w, 7 * w, p);
                path.reset();
                path.moveTo(6.5f * w, 7 * w);
                path.lineTo(7.3f * w, 19.1f * w);
                path.lineTo(16.7f * w, 19.1f * w);
                path.lineTo(17.5f * w, 7 * w);
                canvas.drawPath(path, p);
                canvas.drawLine(10.2f * w, 11 * w, 10.2f * w, 16.6f * w, p);
                canvas.drawLine(13.8f * w, 11 * w, 13.8f * w, 16.6f * w, p);
                return;
            }
            if (type == IC_SPIN) {                    // web .ic-spin（3/4 圆，外层自己转）
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(w * 2.4f);
                r.set(3 * w, 3 * w, 21 * w, 21 * w);
                canvas.drawArc(r, -90, 270, false, p);
                p.setStrokeWidth(w * 2f);
                return;
            }
        }
    }

    static Icon icon(Context c, int type, float sizeDp, int color) {
        return new Icon(c, type, dp(c, sizeDp), color);
    }

    /** 网页 .site-brand：YAO 用墨色、NET 用品牌绿，字距收到 -0.035em。 */
    static LinearLayout brand(Context c, float sp) {
        LinearLayout l = row(c);
        TextView a = text(c, "YAO", sp, TEXT, Typeface.BOLD);
        TextView b = text(c, "NET", sp, ACCENT, Typeface.BOLD);
        a.setLetterSpacing(-0.02f);
        b.setLetterSpacing(-0.02f);
        l.addView(a);
        l.addView(b);
        return l;
    }

    /** 列表头像右下角的在线点：12dp 绿点 + 2dp 描边（描边取底色，视觉上像挖出来的）。 */
    static View onlineDot(Context c, boolean online, int ringColor) {
        View v = new View(c);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(online ? ONLINE : OFFLINE);
        d.setStroke(Math.max(1, dp(c, 2f)), ringColor);
        v.setBackground(d);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(c, 12), dp(c, 12)));
        return v;
    }

    /** 按压变色（网页 .conv:active / :hover 用 --accent-soft）。 */
    static android.graphics.drawable.StateListDrawable pressable(int normal, int pressed, float radiusDp, Context c) {
        android.graphics.drawable.StateListDrawable sl = new android.graphics.drawable.StateListDrawable();
        sl.addState(new int[]{android.R.attr.state_pressed}, round(pressed, radiusDp, c));
        sl.addState(new int[]{}, round(normal, radiusDp, c));
        return sl;
    }

    /** 网页 dayLabel()：今天 / 昨天 / M月D日 —— 日期分隔条用的就是这个，不是时刻。 */
    static String dateCn(long sec) {
        if (sec <= 0) return "";
        java.util.Calendar d = java.util.Calendar.getInstance();
        d.setTimeInMillis(sec * 1000);
        java.util.Calendar now = java.util.Calendar.getInstance();
        long a = dayStart(d), b = dayStart(now);
        long diff = Math.round((b - a) / 86400000.0);
        if (diff == 0) return "今天";
        if (diff == 1) return "昨天";
        return (d.get(java.util.Calendar.MONTH) + 1) + "月" + d.get(java.util.Calendar.DAY_OF_MONTH) + "日";
    }

    private static long dayStart(java.util.Calendar c) {
        java.util.Calendar x = (java.util.Calendar) c.clone();
        x.set(java.util.Calendar.HOUR_OF_DAY, 0);
        x.set(java.util.Calendar.MINUTE, 0);
        x.set(java.util.Calendar.SECOND, 0);
        x.set(java.util.Calendar.MILLISECOND, 0);
        return x.getTimeInMillis();
    }

    /** 网页 fmtListTime()：今天给时刻，昨天给「昨天」，更早给 M/D。 */
    static String listTime(long sec) {
        if (sec <= 0) return "";
        String cn = dateCn(sec);
        if ("今天".equals(cn)) return new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(sec * 1000));
        if ("昨天".equals(cn)) return "昨天";
        java.util.Calendar d = java.util.Calendar.getInstance();
        d.setTimeInMillis(sec * 1000);
        return (d.get(java.util.Calendar.MONTH) + 1) + "/" + d.get(java.util.Calendar.DAY_OF_MONTH);
    }

    /** 网页 fmtTime()：今天 HH:mm，跨天 M/D HH:mm（气泡右下角那个时间）。 */
    static String stamp(long sec) {
        if (sec <= 0) return "";
        if ("今天".equals(dateCn(sec))) return new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(sec * 1000));
        return listTime(sec) + " " + new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(sec * 1000));
    }

    /** 长按菜单里那条「第 N 条 · 2026/12/26 17:20:31」。 */
    static String fullStamp(long sec) {
        if (sec <= 0) return "";
        return new SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.CHINA).format(new Date(sec * 1000));
    }

    /**
     * 网页 .daysep：两侧 1px 细线，中间一枚胶囊日期。
     * 只画一条居中的「今天/昨天/M月D日」，不用实心胶囊顶替时刻。
     */
    static LinearLayout daySep(Context c, String label) {
        LinearLayout row = row(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(c, 4), dp(c, 14), dp(c, 4), dp(c, 10));
        View l1 = new View(c);
        l1.setBackgroundColor(LINE);
        row.addView(l1, new LinearLayout.LayoutParams(0, Math.max(1, dp(c, 0.8f)), 1f));
        TextView chip = text(c, label, 11.5f, SUB, Typeface.NORMAL);
        chip.setPadding(dp(c, 10), dp(c, 3), dp(c, 10), dp(c, 3));
        chip.setBackground(round(CARD, 99, c));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = dp(c, 10);
        clp.rightMargin = dp(c, 10);
        row.addView(chip, clp);
        View l2 = new View(c);
        l2.setBackgroundColor(LINE);
        row.addView(l2, new LinearLayout.LayoutParams(0, Math.max(1, dp(c, 0.8f)), 1f));
        return row;
    }

    /** 网页 .msg.bare：解不开的消息不摆成正经气泡，用虚线框轻轻提示一下。 */
    static GradientDrawable dashed(int stroke, float radiusDp, Context c) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(0x00000000);
        d.setCornerRadius(dp(c, radiusDp));
        d.setStroke(Math.max(1, dp(c, 1f)), stroke, dp(c, 3), dp(c, 2));
        return d;
    }

    /** 同一条会话里连着发的消息：内侧上圆角收到 8（网页 .msg.grouped）。 */
    static GradientDrawable bubble(int fill, int stroke, boolean grouped, boolean mine, Context c) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        float r = dp(c, 16), s = dp(c, 8);
        if (stroke != 0) d.setStroke(Math.max(1, dp(c, 1f)), stroke);
        if (grouped) {
            // 上内侧角收小；外侧角保持 16
            d.setCornerRadii(new float[]{
                    mine ? r : s, mine ? r : s,
                    mine ? s : r, mine ? s : r,
                    r, r, r, r});
        } else {
            d.setCornerRadius(r);
        }
        return d;
    }

    /** 网页 .me-ico：26×26 圆角 8 的浅绿图标块，所有「我」页的行前面都有一枚。 */
    static FrameLayout meIco(Context c, int type) {
        FrameLayout box = new FrameLayout(c);
        box.setBackground(round(ACCENT_SOFT, 8, c));
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(dp(c, 15), dp(c, 15), Gravity.CENTER);
        box.addView(new Icon(c, type, dp(c, 15), ACCENT), ilp);
        return box;
    }

    static FrameLayout.LayoutParams lp(int w, int h) {
        return new FrameLayout.LayoutParams(w, h);
    }
}
