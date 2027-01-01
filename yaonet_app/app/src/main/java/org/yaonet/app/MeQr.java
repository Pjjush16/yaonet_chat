package org.yaonet.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.yaonet.core.Session;

/**
 * 「我的二维码」：一张名片码，别人用扫一扫对着它扫就能加你。
 * 群二维码不属于这里 —— 那是某个群的入口，挂在聊天信息页；名片码是「我」的东西，
 * 从扫一扫页和「我」页进。
 */
final class MeQr {

    private MeQr() {
    }

    /** 本地画码，不联网、不上传：链接里带的是账号 id。 */
    static Bitmap bitmap(String text, int size) throws Exception {
        com.google.zxing.qrcode.QRCodeWriter w = new com.google.zxing.qrcode.QRCodeWriter();
        java.util.Map<com.google.zxing.EncodeHintType, Object> hints = new java.util.HashMap<>();
        hints.put(com.google.zxing.EncodeHintType.MARGIN, 1);
        hints.put(com.google.zxing.EncodeHintType.CHARACTER_SET, "UTF-8");
        com.google.zxing.common.BitMatrix m =
                w.encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size, hints);
        int[] px = new int[size * size];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                px[y * size + x] = m.get(x, y) ? 0xFF111111 : 0xFFFFFFFF;
            }
        }
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        bmp.setPixels(px, 0, size, 0, 0, size, size);
        return bmp;
    }

    static String linkOf(Session s) {
        return "https://chat.yaonet.de5.net/?add=" + (s == null ? "" : s.userId);
    }

    static void show(final Activity a) {
        final Session s = Session.load();
        if (s == null || s.userId == null) {
            Toast.makeText(a, "还没登录", Toast.LENGTH_SHORT).show();
            return;
        }
        final String link = linkOf(s);

        final Ui.Sheet sh = Ui.newSheet(a);
        TextView title = Ui.text(a, "我的二维码", 17.5f, Ui.TEXT, Ui.W800);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tl.bottomMargin = Ui.dp(a, 6);
        sh.body.addView(title, tl);
        sh.body.addView(Ui.text(a, "别人扫这个码就能加你为好友", 12.5f, Ui.SUB, Typeface.NORMAL));

        final ImageView img = new ImageView(a);
        LinearLayout.LayoutParams il = new LinearLayout.LayoutParams(Ui.dp(a, 200), Ui.dp(a, 200));
        il.gravity = Gravity.CENTER_HORIZONTAL;
        il.topMargin = Ui.dp(a, 12);
        sh.body.addView(img, il);

        final TextView url = Ui.text(a, link, 11.5f, Ui.SUB, Typeface.NORMAL);
        url.setGravity(Gravity.CENTER);
        url.setPadding(0, Ui.dp(a, 10), 0, 0);
        sh.body.addView(url);

        TextView copy = Ui.text(a, "复制链接", 13.5f, 0xFFFFFFFF, Ui.W700);
        copy.setGravity(Gravity.CENTER);
        copy.setBackground(Ui.pressable(Ui.ACCENT, 0xFF24493C, 12, a));
        copy.setPadding(Ui.dp(a, 18), Ui.dp(a, 10), Ui.dp(a, 18), Ui.dp(a, 10));
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.topMargin = Ui.dp(a, 14);
        sh.body.addView(copy, bl);
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("me", link));
                    Toast.makeText(a, "链接已复制", Toast.LENGTH_SHORT).show();
                } catch (Exception e) {
                    Toast.makeText(a, "复制失败", Toast.LENGTH_SHORT).show();
                }
            }
        });

        sh.show();
        Ui.io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final Bitmap bm = bitmap(link, Ui.dp(a, 200));
                    a.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            img.setImageBitmap(bm);
                        }
                    });
                } catch (Exception e) {
                    a.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            url.setText("二维码画不出来，复制链接发给对方吧");
                        }
                    });
                }
            }
        });
    }
}
