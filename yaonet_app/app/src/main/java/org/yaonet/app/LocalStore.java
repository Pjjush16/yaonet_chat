package org.yaonet.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.yaonet.core.Json;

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
        save(convId, seq, sender, at, mine, text, false);
    }

    void save(String convId, long seq, String sender, long at, boolean mine, String text, boolean rev) {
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
                v.put("text", text == null ? "" : text);
                v.put("rev", rev ? 1 : 0);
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
                        "SELECT seq, sender, at, mine, text, rev FROM msgs WHERE conv_id = ? ORDER BY seq DESC LIMIT ?",
                        new String[]{convId, String.valueOf(limit)});
                while (cur.moveToNext()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("seq", cur.getLong(0));
                    m.put("sender", cur.getString(1));
                    m.put("at", cur.getLong(2));
                    m.put("mine", cur.getInt(3) == 1);
                    m.put("text", cur.getString(4));
                    m.put("rev", cur.getInt(5) == 1);
                    out.add(0, m);
                }
            } catch (Exception ignored) {
            } finally {
                if (cur != null) cur.close();
            }
        }
        return out;
    }

    /** 某条被撤回了：正文清掉，只留一个标记，重进会话时画成占位而不是空白气泡。 */
    void revoke(String convId, long seq) {
        if (convId == null || seq <= 0) return;
        synchronized (this) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                ContentValues v = new ContentValues();
                v.put("text", "");
                v.put("rev", 1);
                db.update("msgs", v, "conv_id = ? AND seq = ?",
                        new String[]{convId, String.valueOf(seq)});
            } catch (Exception ignored) {
            }
        }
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

    // ---------------- 元信息缓存 ----------------
    //
    // 只缓存「服务器给过、重开 App 还能照原样画出来」的东西：会话列表快照、
    // 自己的资料、成员昵称与头像。都是明文，和 msgs 表同样放在应用私有目录里。
    // 头像 data URL 是 10KB 级别，SQLite 存得住，用法见 people 表。

    /** 通用的一个字符串格子：convs:<uid>、me:<uid> 之类。 */
    void putKv(String k, String v) {
        if (k == null || k.isEmpty()) return;
        synchronized (this) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                ContentValues cv = new ContentValues();
                cv.put("k", k);
                cv.put("v", v == null ? "" : v);
                db.insertWithOnConflict("kv", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            } catch (Exception ignored) {
            }
        }
    }

    String getKv(String k) {
        if (k == null || k.isEmpty()) return null;
        synchronized (this) {
            Cursor cur = null;
            try {
                SQLiteDatabase db = helper.getReadableDatabase();
                cur = db.rawQuery("SELECT v FROM kv WHERE k = ?", new String[]{k});
                if (cur.moveToNext()) return cur.getString(0);
            } catch (Exception ignored) {
            } finally {
                if (cur != null) cur.close();
            }
        }
        return null;
    }

    /** 会话列表快照。下次冷启动直接拿它先画一屏，网络回来再覆盖。 */
    void saveConvs(String uid, java.util.List<Object> convs) {
        if (uid == null || uid.isEmpty() || convs == null) return;
        putKv("convs:" + uid, Json.write(convs));
    }

    java.util.List<Object> loadConvs(String uid) {
        String raw = getKv("convs:" + (uid == null ? "" : uid));
        if (raw == null || raw.trim().isEmpty()) return new ArrayList<>();
        try {
            return Json.arr(Json.parse(raw));
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    void saveMe(String uid, java.util.Map<String, Object> me) {
        if (uid == null || uid.isEmpty() || me == null) return;
        putKv("me:" + uid, Json.write(me));
    }

    java.util.Map<String, Object> loadMe(String uid) {
        String raw = getKv("me:" + (uid == null ? "" : uid));
        if (raw == null || raw.trim().isEmpty()) return null;
        try {
            return Json.obj(raw);
        } catch (Exception e) {
            return null;
        }
    }

    /** 人员资料（昵称 / 用户名 / 签名 / 头像），按 id 覆盖写。 */
    void savePeople(java.util.List<Object> rows) {
        if (rows == null || rows.isEmpty()) return;
        synchronized (this) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                db.beginTransaction();
                for (Object o : rows) {
                    java.util.Map<String, Object> m = Json.obj(Json.write(o));
                    String id = Json.str(m.get("id"), Json.str(m.get("user_id"), ""));
                    if (id.isEmpty()) continue;
                    ContentValues v = new ContentValues();
                    v.put("id", id);
                    v.put("name", Json.str(m.get("nickname"), ""));
                    v.put("username", Json.str(m.get("username"), ""));
                    v.put("sig", Json.str(m.get("bio"), Json.str(m.get("sig"), "")));
                    v.put("avatar", Json.str(m.get("avatar"), ""));
                    v.put("at", System.currentTimeMillis());
                    db.insertWithOnConflict("people", null, v, SQLiteDatabase.CONFLICT_REPLACE);
                }
                db.setTransactionSuccessful();
                db.endTransaction();
            } catch (Exception ignored) {
            }
        }
    }

    /** 一个人：{id,name,username,sig,avatar}，没有就返回 null。 */
    java.util.Map<String, Object> person(String id) {
        if (id == null || id.isEmpty()) return null;
        synchronized (this) {
            Cursor cur = null;
            try {
                SQLiteDatabase db = helper.getReadableDatabase();
                cur = db.rawQuery("SELECT id, name, username, sig, avatar FROM people WHERE id = ?",
                        new String[]{id});
                if (cur.moveToNext()) {
                    java.util.Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", cur.getString(0));
                    m.put("name", cur.getString(1));
                    m.put("username", cur.getString(2));
                    m.put("sig", cur.getString(3));
                    m.put("avatar", cur.getString(4));
                    return m;
                }
            } catch (Exception ignored) {
            } finally {
                if (cur != null) cur.close();
            }
        }
        return null;
    }

    /**
     * 所有会话的最后一条明文，一次查询拿全。
     *
     * SQLite 的 bare column 语义：查询里只有一个 MAX/MIN 聚合时，同组的其它裸列
     * 取自产生该极值的那一行，所以这里 GROUP BY 出来就是每个会话的最新一条，不必开窗。
     */
    /** 清空某个会话的本地缓存。列表预览是直接从 msgs 查的，删完自动变空。 */
    void clearConv(String convId) {
        if (convId == null || convId.isEmpty()) return;
        synchronized (this) {
            try {
                helper.getWritableDatabase().delete("msgs", "conv_id = ?", new String[]{convId});
            } catch (Exception ignored) {
            }
        }
    }

    java.util.Map<String, String> lastTexts() {
        java.util.Map<String, String> out = new LinkedHashMap<>();
        synchronized (this) {
            Cursor cur = null;
            try {
                SQLiteDatabase db = helper.getReadableDatabase();
                cur = db.rawQuery("SELECT conv_id, text, MAX(seq) FROM msgs GROUP BY conv_id", null);
                while (cur.moveToNext()) {
                    String t = cur.getString(1);
                    if (t != null && !t.isEmpty()) out.put(cur.getString(0), t);
                }
            } catch (Exception ignored) {
            } finally {
                if (cur != null) cur.close();
            }
        }
        return out;
    }

    /** 会话里最后一条明文。列表预览用它，省掉启动时逐条解密。 */
    String lastText(String convId) {
        if (convId == null || convId.isEmpty()) return null;
        synchronized (this) {
            Cursor cur = null;
            try {
                SQLiteDatabase db = helper.getReadableDatabase();
                cur = db.rawQuery("SELECT text FROM msgs WHERE conv_id = ? ORDER BY seq DESC LIMIT 1",
                        new String[]{convId});
                if (cur.moveToNext()) return cur.getString(0);
            } catch (Exception ignored) {
            } finally {
                if (cur != null) cur.close();
            }
        }
        return null;
    }

    private static final class Helper extends SQLiteOpenHelper {

        Helper(Context c) {
            super(c, "msgs.db", null, 3);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            createMsgs(db);
            createMeta(db);
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
            // 1 → 2：只多两张元信息表，msgs 原样不动，已有聊天记录不受影响。
            if (oldV < 2) createMeta(db);
            // 2 → 3：消息多了「被撤回」这一位。老库只加一列，聊天记录不动。
            if (oldV < 3) {
                try { db.execSQL("ALTER TABLE msgs ADD COLUMN rev INTEGER NOT NULL DEFAULT 0"); } catch (Exception ignored) {}
            }
        }

        private void createMeta(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT)");
            db.execSQL("CREATE TABLE IF NOT EXISTS people ("
                    + "id TEXT PRIMARY KEY,"
                    + "name TEXT,"
                    + "username TEXT,"
                    + "sig TEXT,"
                    + "avatar TEXT,"
                    + "at INTEGER)");
        }

        private void createMsgs(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE msgs ("
                    + "conv_id TEXT NOT NULL,"
                    + "seq INTEGER NOT NULL,"
                    + "sender TEXT,"
                    + "at INTEGER,"
                    + "mine INTEGER,"
                    + "text TEXT,"
                    + "rev INTEGER NOT NULL DEFAULT 0,"
                    + "PRIMARY KEY(conv_id, seq))");
            db.execSQL("CREATE INDEX idx_msgs_conv ON msgs(conv_id, seq)");
        }
    }
}
