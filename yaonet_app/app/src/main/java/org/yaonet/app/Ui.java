package org.yaonet.app;

import org.yaonet.chat.R;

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

    // ---------------- Manrope：与网页同一份字体 ----------------
    // 网页走 https://yaonet.de5.net/fonts/manrope/manrope.css（400/500/600/700/800 五个 latin 子集）。
    // 安卓这边把那五个 woff2 转成 ttf 放进 assets/fonts，权重逐个对上；中文没有字形，自动回退系统字体，
    // 这正是网页 unicode-range 的行为。
    static final int W400 = 400, W500 = 500, W600 = 600, W700 = 700, W800 = 800;

    private static final java.util.HashMap<Integer, Typeface> FACES = new java.util.HashMap<>();

    static Typeface face(Context c, int weight) {
        int w = weight >= 400 ? weight : (weight == Typeface.BOLD ? 700 : 400);
        w = Math.max(400, Math.min(800, (w / 100) * 100));
        Typeface t = FACES.get(w);
        if (t != null) return t;
        try {
            t = Typeface.createFromAsset(c.getAssets(), "fonts/manrope-" + w + ".ttf");
        } catch (Throwable e) {
            t = null;   // 字体文件没打进包也别让界面挂掉
        }
        if (t == null) t = w >= 700 ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT;
        FACES.put(w, t);
        return t;
    }

    /**
     * 第五个参数既接受旧的 Typeface.NORMAL/BOLD，也接受 400~800 的字重。
     * 这样老调用点不用动，需要 600/800 的地方直接传数字。
     */
    static TextView text(Context c, String s, float sp, int color, int styleOrWeight) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(face(c, styleOrWeight));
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

    /**
     * 顶栏。网页那边所有页面共用同一个 .yn-immersive .site-header：
     * height 68px（index.html 把 --yn-immersive-height 设成 68px）、左右 18px、
     * align-items:center、上下 padding 为 0。高度是**写死的**，所以不管是 36px 的按钮
     * 还是 20.8px 的标题，顶栏都一样高。
     *
     * 之前四个页面各写各的 padding，结果是：列表页 16+36+14=66、聊天页 14+38+14=66、
     * 联系人页和我页 16+文字高+14≈58 —— 一个 App 里三种顶栏高度，切换 tab 时整页会往上跳一下。
     */
    static LinearLayout headerBar(Context c) {
        LinearLayout bar = row(c);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(c, 18), 0, dp(c, 18), 0);
        bar.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 68)));
        return bar;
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

    /**
     * 服务端不同接口给的量级不一样：messages.created_at 是毫秒，会话列表的 last_at 是秒。
     * 以前一律当秒用，毫秒值再乘 1000 就溢出成 11/19、4/13 这种鬼日期。
     * 这里统一归一化：>1e11 视为毫秒（1e11 秒 = 5138 年，1e11 毫秒 = 1973 年，不会误伤）。
     */
    static long secOf(long v) {
        if (v <= 0) return 0;
        return v > 100000000000L ? v / 1000 : v;
    }

    static String hhmm(long sec) {
        sec = secOf(sec);
        if (sec <= 0) return "";
        long now = System.currentTimeMillis() / 1000;
        SimpleDateFormat f = new SimpleDateFormat(
                now - sec < 86400 ? "HH:mm" : "MM-dd", Locale.CHINA);
        return f.format(new Date(sec * 1000));
    }

    /** 毫秒时间戳 → 2026/12/26（设备列表那类「创建日期」用）。 */
    static String date(long ms) {
        long v = secOf(ms);
        if (v <= 0) return "";
        return new SimpleDateFormat("yyyy/MM/dd", Locale.CHINA).format(new Date(v * 1000));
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
            letter.setTypeface(face(c, W800));   // 网页 .avatar 是 800
            letter.setTextAlign(Paint.Align.CENTER);
            setLayoutParams(new LinearLayout.LayoutParams(sizePx, sizePx));
            setName(name);
        }

        /** 当前挂着的头像 data URL，异步解码回来时用来确认这张图还该不该画。 */
        private String url = "";

        /**
         * 传 data:image/...;base64,xxx；传空字符串或非图片则回落到首字母。
         *
         * 解码放到后台：一张 10KB 的头像 base64 在主线程 Base64+BitmapFactory 大约 1–3ms，
         * 一屏十个会话就是几十毫秒，冷启动时这段全压在首帧上。缓存命中仍走同步，
         * 未命中先画首字母、解完再 invalidate 补图，视觉上是「渐变底先出来，头像随后贴上」。
         */
        void setAvatar(String dataUrl) {
            String u = dataUrl == null ? "" : dataUrl;
            if (!u.startsWith("data:image/")) {
                this.url = "";
                this.bmp = null;
                invalidate();
                return;
            }
            android.graphics.Bitmap hit = CACHE.get(u);
            this.url = u;
            if (hit != null) {
                this.bmp = hit;
                invalidate();
                return;
            }
            this.bmp = null;
            invalidate();
            final String key = u;
            final java.lang.ref.WeakReference<AvatarView> ref = new java.lang.ref.WeakReference<>(this);
            io.execute(new Runnable() {
                @Override
                public void run() {
                    android.graphics.Bitmap b = null;
                    int i = key.indexOf("base64,");
                    if (i > 0) {
                        try {
                            byte[] raw = android.util.Base64.decode(key.substring(i + 7), android.util.Base64.DEFAULT);
                            b = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.length);
                        } catch (Throwable ignored) {
                        }
                    }
                    if (b == null) return;
                    CACHE.put(key, b);
                    final android.graphics.Bitmap got = b;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            AvatarView v = ref.get();
                            // 期间可能已被复用成另一个人的头像，只有还是这张图才贴上去
                            if (v != null && key.equals(v.url)) {
                                v.bmp = got;
                                v.invalidate();
                            }
                        }
                    });
                }
            });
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

        TextView t = text(c, title, 17.5f, TEXT, W800);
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

    /**
     * 底部弹层容器：自绘圆角卡片 + 可滚动内容 + 上滑动画。
     * 与 Ui.sheet 的区别是内容完全由调用方拼（表单、列表都行），
     * 但视觉必须是同一套 —— 不要退回 AlertDialog。
     */
    static final class Sheet {
        android.app.Dialog d;
        LinearLayout body;

        void show() {
            d.show();
            if (body != null) {
                Context c = body.getContext();
                body.setTranslationY(dp(c, 20));
                body.setAlpha(0.7f);
                body.animate().translationY(0f).alpha(1f).setDuration(220).start();
            }
        }

        void dismiss() {
            d.dismiss();
        }
    }

    static Sheet newSheet(Context c) {
        Sheet s = new Sheet();
        android.app.Dialog d = new android.app.Dialog(c);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        LinearLayout card = column(c);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        float r = dp(c, 22);
        // 只有上面两个角是圆的：贴底那张纸不该在屏幕边缘露出两个白角
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        card.setBackground(bg);
        card.setPadding(dp(c, 18), dp(c, 18), dp(c, 18), dp(c, 18));

        android.widget.ScrollView sc = new android.widget.ScrollView(c) {
            @Override
            protected void onMeasure(int wSpec, int hSpec) {
                int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.86f);
                super.onMeasure(wSpec, android.view.View.MeasureSpec.makeMeasureSpec(maxH,
                        android.view.View.MeasureSpec.AT_MOST));
            }
        };
        sc.setClipToPadding(false);
        sc.addView(card, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        d.setContentView(sc);

        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics m = c.getResources().getDisplayMetrics();
            w.setLayout((int) (m.widthPixels * 0.98f), ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
        }
        d.setCanceledOnTouchOutside(true);
        s.d = d;
        s.body = card;
        return s;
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

    // 图标几何与线宽逐项照抄网页：dock 22dp/stroke 1.9~2、顶栏 18dp/2.2、我页行内 15dp/1.7、
    // 纸飞机 2.5、转圈 2.4。全部是 res/drawable/ic_*.xml 里的 VectorDrawable，
    // 之前用 Paint 手绘 Path 时云朵、双人、锁的曲线都是估的，细看就不对。
    static final int IC_ADD = 1, IC_CHAT = 2, IC_PEOPLE = 3, IC_ME = 4, IC_BACK = 5, IC_LOCK = 6;
    static final int IC_USER = 7, IC_PHONE = 8, IC_KEY = 9, IC_SAVE = 10, IC_REFRESH = 11;
    static final int IC_QR = 12, IC_CLOUD = 13, IC_SEND = 14, IC_DOWN = 15, IC_CHECK = 16;
    static final int IC_MIC = 17, IC_STOP = 18, IC_TRASH = 19, IC_SPIN = 20, IC_MORE = 21;
    static final int IC_CALL = 22, IC_VIDEO = 23; // 纯文本之后没用了，留着只是占个编号

    private static final int[] IC_RES = {
            0,
            R.drawable.ic_add, R.drawable.ic_chat, R.drawable.ic_people, R.drawable.ic_me,
            R.drawable.ic_back, R.drawable.ic_lock, R.drawable.ic_user, R.drawable.ic_phone,
            R.drawable.ic_key, R.drawable.ic_save, R.drawable.ic_refresh, R.drawable.ic_qr,
            R.drawable.ic_cloud, R.drawable.ic_send, R.drawable.ic_down, R.drawable.ic_check,
            R.drawable.ic_mic, R.drawable.ic_stop, R.drawable.ic_trash, R.drawable.ic_spin,
            R.drawable.ic_more, R.drawable.ic_call, R.drawable.ic_video,
    };

    /** 线性图标：直接渲染 drawable，颜色用 tint 盖掉，形状和粗细都跟网页一致。 */
    static final class Icon extends android.widget.ImageView {
        private int tint = TEXT;

        Icon(Context c, int type, int sizePx, int color) {
            super(c);
            setLayoutParams(new LinearLayout.LayoutParams(sizePx, sizePx));
            setScaleType(ScaleType.FIT_CENTER);
            setImageResource(type > 0 && type < IC_RES.length ? IC_RES[type] : R.drawable.ic_user);
            setIconColor(color);
        }

        void setIconColor(int color) {
            tint = color;
            setColorFilter(color, android.graphics.PorterDuff.Mode.SRC_IN);
        }

        int iconColor() {
            return tint;
        }
    }

    static Icon icon(Context c, int type, float sizeDp, int color) {
        return new Icon(c, type, dp(c, sizeDp), color);
    }

    /** 网页 .site-brand：YAO 用墨色、NET 用品牌绿，字距收到 -0.035em。 */
    static LinearLayout brand(Context c, float sp) {
        LinearLayout l = row(c);
        TextView a = text(c, "YAO", sp, TEXT, W800);
        TextView b = text(c, "NET", sp, ACCENT, W800);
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
        sec = secOf(sec);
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
        sec = secOf(sec);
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
        sec = secOf(sec);
        if (sec <= 0) return "";
        if ("今天".equals(dateCn(sec))) return new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(sec * 1000));
        return listTime(sec) + " " + new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(sec * 1000));
    }

    /** 长按菜单里那条「第 N 条 · 2026/12/26 17:20:31」。 */
    static String fullStamp(long sec) {
        sec = secOf(sec);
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
