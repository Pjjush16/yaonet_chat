package org.yaonet.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/** 网页 #recWave 的画布等价物：柱宽 3、间距 3、圆角 1.5、最小高 3、居中。 */
public final class RecWave extends View {

    private final List<Float> peaks = new ArrayList<>();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();

    RecWave(Context c) {
        super(c);
        paint.setColor(Ui.ACCENT);
    }

    void setData(List<Float> d) {
        peaks.clear();
        for (int i = 0; i < d.size(); i++) peaks.add(d.get(i));
        invalidate();
    }

    void clear() {
        peaks.clear();
        invalidate();
    }

    @Override
    protected void onDraw(Canvas cv) {
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        cv.drawColor(0xFFFFFFFF);
        float bar = Ui.dp(getContext(), 3), gap = Ui.dp(getContext(), 3), step = bar + gap;
        float minH = Ui.dp(getContext(), 3), radius = Ui.dp(getContext(), 1.5f);
        int cap = Math.max(1, (int) (w / step));
        int from = Math.max(0, peaks.size() - cap);
        float max = 0.05f;
        for (int i = from; i < peaks.size(); i++) max = Math.max(max, peaks.get(i));
        for (int i = from; i < peaks.size(); i++) {
            float hh = Math.max(minH, (peaks.get(i) / max) * (h - Ui.dp(getContext(), 6)));
            float x = (i - from) * step, y = (h - hh) / 2f;
            r.set(x, y, x + bar, y + hh);
            cv.drawRoundRect(r, radius, radius, paint);
        }
    }
}
