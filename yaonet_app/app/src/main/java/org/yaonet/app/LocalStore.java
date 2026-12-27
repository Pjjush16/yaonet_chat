package org.yaonet.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 消息本地缓存，对应网页端 IndexedDB 里的 msgs 表。
 *
 * 存的是**解密后的明文**：不解密就没法在断网时把上次的聊天记录画出来，
 * 这是微信、Telegram 都在做的事。文件放在应用私有目录，且 manifest 里
 * allowBackup=false，不会被系统备份带到云上。
 */
final class LocalStore {

    private static LocalStore inst;

    private final Helper helper;

    private LocalStore(Context c) {
        helper = new Helper(c.getApplicationContext());
    }

    static synchronized LocalStore get(Context c) {
        if (inst == null) inst = new LocalStore(c);
        return inst;
    }

    /** 一条消息落盘。seq 为主键的一部分，重复写就是覆盖，天然幂等。 */
    void save(String convId, long seq, String sender, long at, boolean mine, String text) {
        if (convId == null || convId.isEmpty() || seq <= 0 || text == null) return;
        synchronized (this) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                ContentValues v = new ContentValues();
                v.put("conv_id", convId);
                v.put("seq", seq);
                v.put("sender", sender == null ? "" : sender);
                v.put("at", at);
                v.put("mine", mine ? 1 : 0);
                v.put("text", text);
                db.insertWithOnConflict("msgs", null, v, SQLiteDatabase.CONFLICT_REPLACE);
            } catch (Exception ignored) {
            }
        }
    }

    /** 最近 limit 条，按 seq 升序返回（画出来就是正常顺序）。 */
    List<Map<String, Object>> recent(String convId, int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (convId == null || convId.isEmpty()) return out;
        synchronized (this) {
            Cursor cur = null;
            try {
                SQLiteDatabase db = helper.getReadableDatabase();
                cur = db.rawQuery(
                        "SELECT seq, sender, at, mine, text FROM msgs WHERE conv_id = ? ORDER BY seq DESC LIMIT ?",
                        new String[]{convId, String.valueOf(limit)});
                while (cur.moveToNext()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("seq", cur.getLong(0));
                    m.put("sender", cur.getString(1));
                    m.put("at", cur.getLong(2));
                    m.put("mine", cur.getInt(3) == 1);
                    m.put("text", cur.getString(4));
                    out.add(0, m);
                }
            } catch (Exception ignored) {
            } finally {
                if (cur != null) cur.close();
            }
        }
        return out;
    }

    /** 某个会话本地存到第几条了；没有就是 0。 */
    long maxSeq(String convId) {
        if (convId == null || convId.isEmpty()) return 0;
        synchronized (this) {
            Cursor cur = null;
            try {
                SQLiteDatabase db = helper.getReadableDatabase();
                cur = db.rawQuery("SELECT MAX(seq) FROM msgs WHERE conv_id = ?", new String[]{convId});
                if (cur.moveToNext()) return cur.getLong(0);
            } catch (Exception ignored) {
            } finally {
                if (cur != null) cur.close();
            }
        }
        return 0;
    }

    private static final class Helper extends SQLiteOpenHelper {

        Helper(Context c) {
            super(c, "msgs.db", null, 1);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE msgs ("
                    + "conv_id TEXT NOT NULL,"
                    + "seq INTEGER NOT NULL,"
                    + "sender TEXT,"
                    + "at INTEGER,"
                    + "mine INTEGER,"
                    + "text TEXT,"
                    + "PRIMARY KEY(conv_id, seq))");
            db.execSQL("CREATE INDEX idx_msgs_conv ON msgs(conv_id, seq)");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
        }
    }
}
