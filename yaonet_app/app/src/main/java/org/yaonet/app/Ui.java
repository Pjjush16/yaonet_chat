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

    // 品牌色与灰阶（与 YAONET 其它子站一致）
    static final int BG = 0xFFF6F8F7;
    static final int CARD = 0xFFFFFFFF;
    static final int ACCENT = 0xFF136F4E;
    static final int ACCENT_SOFT = 0xFFDCF3E8;
    static final int TEXT = 0xFF14201B;
    static final int SUB = 0xFF87938E;
    static final int LINE = 0xFFE8ECEA;
    static final int FIELD = 0xFFF1F4F2;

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

        AvatarView(Context c, String name, int sizePx) {
            super(c);
            letter.setColor(ACCENT);
            letter.setTypeface(Typeface.DEFAULT_BOLD);
            letter.setTextAlign(Paint.Align.CENTER);
            setLayoutParams(new LinearLayout.LayoutParams(sizePx, sizePx));
            setName(name);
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

        @Override
        protected void onDraw(Canvas canvas) {
            int s = Math.min(getWidth(), getHeight());
            rect.set(0, 0, s, s);
            canvas.drawOval(rect, circle);
            letter.setTextSize(s * 0.42f);
            Paint.FontMetrics fm = letter.getFontMetrics();
            float baseline = s / 2f - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(ch, s / 2f, baseline, letter);
        }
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

    static FrameLayout.LayoutParams lp(int w, int h) {
        return new FrameLayout.LayoutParams(w, h);
    }
}
