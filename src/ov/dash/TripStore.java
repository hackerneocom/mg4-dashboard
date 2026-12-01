package ov.dash;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.List;

/**
 * 行程库：trip（行程汇总）+ point（秒级点）。
 *
 * 写入策略：点先进内存缓冲，每 flushSec 秒批量提交一次；挂 P 档立即 flush。
 * point 只 INSERT（外加按天滚动 DELETE）；trip 挂 D 时 INSERT、挂 P 时一次 UPDATE。
 *
 * 所有列都用 INTEGER：坐标 ×1e7、速度/电流/SOC ×10、里程用米、电量用 Wh。
 * 这样一行 30 字节左右，1Hz 记 90 天也就 30MB。
 */
final class TripStore {

    private static final String TAG = "OVDASH";
    private static final int SCHEMA = 1;

    private SQLiteDatabase db;
    private File file;
    private int flushSec = 30;

    /** 待提交的点，每项：ts, lat, lon, alt, spd, cur, soc */
    private final List<long[]> buf = new ArrayList<>();
    private long lastFlush;

    /* 进行中的行程 */
    private long openId;
    private long openTs;
    private int odoStart, kwhStart, socStart;
    private int maxSpd, altGain, lastAlt, pts;
    private boolean hasAlt;

    void setFlushSec(int s) {
        flushSec = s < 5 ? 5 : s;
    }

    File file() {
        return file;
    }

    boolean isOpen() {
        return db != null && db.isOpen();
    }

    /* ---------------- 打开 / 关闭 ---------------- */

    synchronized boolean open(File f) {
        close();
        try {
            File dir = f.getParentFile();
            if (dir != null && !dir.exists() && !dir.mkdirs()) {
                Log.e(TAG, "trip db: mkdir fail " + dir);
            }
            db = SQLiteDatabase.openOrCreateDatabase(f, null);
            /* FAT32 上 WAL 不可靠；批量提交已经够快，用 DELETE 模式最稳。
               journal_mode 会返回一行结果，只能走 rawQuery，execSQL 会抛异常 */
            Cursor jm = db.rawQuery("PRAGMA journal_mode=DELETE", null);
            if (jm != null) {
                jm.close();
            }
            db.execSQL("PRAGMA synchronous=NORMAL");
            db.execSQL("CREATE TABLE IF NOT EXISTS trip ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "day INTEGER NOT NULL,"
                    + "start_ts INTEGER NOT NULL,"
                    + "end_ts INTEGER NOT NULL DEFAULT 0,"
                    + "dur_s INTEGER DEFAULT 0,"
                    + "odo_a INTEGER DEFAULT 0, odo_b INTEGER DEFAULT 0,"
                    + "kwh_a INTEGER DEFAULT 0, kwh_b INTEGER DEFAULT 0,"
                    + "soc_a INTEGER DEFAULT 0, soc_b INTEGER DEFAULT 0,"
                    + "max_kmh INTEGER DEFAULT 0,"
                    + "alt_gain INTEGER DEFAULT 0,"
                    + "regen_wh INTEGER DEFAULT 0,"
                    + "pts INTEGER DEFAULT 0)");
            try {
                /* 老库（schema 1）没有这一列，补上；新库会抛「已存在」，忽略 */
                db.execSQL("ALTER TABLE trip ADD COLUMN regen_wh INTEGER DEFAULT 0");
            } catch (Throwable ignore) {
                // 列已存在
            }
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_trip_day ON trip(day)");
            db.execSQL("CREATE TABLE IF NOT EXISTS point ("
                    + "ts INTEGER PRIMARY KEY,"
                    + "lat INTEGER, lon INTEGER, alt INTEGER,"
                    + "spd INTEGER, cur INTEGER, soc INTEGER)");
            db.setVersion(SCHEMA);
            file = f;
            lastFlush = System.currentTimeMillis();
            Log.e(TAG, "trip db open: " + f.getAbsolutePath());
            recover();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "trip db open fail: " + t);
            db = null;
            file = null;
            return false;
        }
    }

    synchronized void close() {
        flush();
        try {
            if (db != null) {
                db.close();
            }
        } catch (Throwable ignore) {
            // 已关
        }
        db = null;
        openId = 0;
    }

    /* ---------------- 写入 ---------------- */

    /** 采集线程每秒调一次。缓冲满一个周期就提交。 */
    synchronized void addPoint(long ts, int lat, int lon, int alt, int spd, int cur, int soc) {
        if (db == null) {
            return;
        }
        buf.add(new long[]{ts, lat, lon, alt, spd, cur, soc});

        if (openId != 0) {
            pts++;
            if (spd > maxSpd) {
                maxSpd = spd;
            }
            if (alt > -1000) {          /* 无效海拔不参与爬升统计 */
                if (hasAlt && alt > lastAlt) {
                    altGain += alt - lastAlt;
                }
                lastAlt = alt;
                hasAlt = true;
            }
        }

        if (ts - lastFlush >= flushSec * 1000L) {
            flushLocked();
        }
    }

    /** 立即提交（挂 P、服务销毁时调）。 */
    synchronized void flush() {
        flushLocked();
    }

    private void flushLocked() {
        lastFlush = System.currentTimeMillis();
        if (db == null || buf.isEmpty()) {
            buf.clear();
            return;
        }
        try {
            db.beginTransaction();
            for (int i = 0; i < buf.size(); i++) {
                long[] p = buf.get(i);
                Object[] args = new Object[]{p[0], p[1], p[2], p[3], p[4], p[5], p[6]};
                db.execSQL("INSERT OR REPLACE INTO point(ts,lat,lon,alt,spd,cur,soc)"
                        + " VALUES(?,?,?,?,?,?,?)", args);
            }
            db.setTransactionSuccessful();
            Log.e(TAG, "trip db flush " + buf.size() + " pts");
        } catch (Throwable t) {
            Log.e(TAG, "trip db flush fail: " + t);
        } finally {
            try {
                db.endTransaction();
            } catch (Throwable ignore) {
                // 事务没开成
            }
            buf.clear();
        }
    }

    /* ---------------- 行程 ---------------- */

    synchronized boolean tripOpen() {
        return openId != 0;
    }

    synchronized long openTripId() {
        return openId;
    }

    synchronized void startTrip(long ts, int odo, int kwh, int soc) {
        if (db == null || openId != 0) {
            return;
        }
        try {
            int day = dayOf(ts);
            db.execSQL("INSERT INTO trip(day,start_ts,odo_a,kwh_a,soc_a) VALUES(?,?,?,?,?)",
                    new Object[]{day, ts, odo, kwh, soc});
            Cursor c = db.rawQuery("SELECT last_insert_rowid()", null);
            openId = c.moveToFirst() ? c.getLong(0) : 0;
            c.close();
        } catch (Throwable t) {
            Log.e(TAG, "trip start fail: " + t);
            openId = 0;
            return;
        }
        openTs = ts;
        odoStart = odo;
        kwhStart = kwh;
        socStart = soc;
        maxSpd = 0;
        altGain = 0;
        lastAlt = 0;
        hasAlt = false;
        pts = 0;
        Log.e(TAG, "trip start id=" + openId + " odo=" + odo + " kwh=" + kwh);
    }

    synchronized void endTrip(long ts, int odo, int kwh, int soc, int regen, int minDur, int minOdo) {
        if (db == null || openId == 0) {
            return;
        }
        long id = openId;
        int dur = (int) Math.max(0, (ts - openTs) / 1000);
        int delta = odo - odoStart;
        if (delta < 0) {
            delta = odo;                     /* 小计里程中途被清零 */
        }
        /* 又短又没跑：挪车、试档，直接丢掉，点和记录一起删 */
        if (dur < minDur && delta < minOdo) {
            flushLocked();
            try {
                db.execSQL("DELETE FROM point WHERE ts>=? AND ts<=?",
                        new Object[]{openTs, ts});
                db.execSQL("DELETE FROM trip WHERE id=?", new Object[]{id});
                Log.e(TAG, "trip dropped id=" + id + " dur=" + dur + "s odo=" + delta + "m");
            } catch (Throwable t) {
                Log.e(TAG, "trip drop fail: " + t);
            }
            openId = 0;
            return;
        }
        try {
            db.execSQL("UPDATE trip SET end_ts=?, dur_s=?, odo_b=?, kwh_b=?, soc_b=?,"
                            + " max_kmh=?, alt_gain=?, regen_wh=?, pts=? WHERE id=?",
                    new Object[]{ts, dur, odo, kwh, soc, maxSpd, altGain, regen, pts, id});
        } catch (Throwable t) {
            Log.e(TAG, "trip end fail: " + t);
        }
        flushLocked();
        Log.e(TAG, "trip end id=" + id + " dur=" + dur + "s odo=" + (odo - odoStart)
                + "m kwh=" + (kwhStart - kwh) + "Wh pts=" + pts);
        openId = 0;
    }

    /** 上次没正常收尾的行程：用最后一条点补结束时间，能算的都补上。 */
    private void recover() {
        try {
            Cursor c = db.rawQuery("SELECT id,start_ts FROM trip WHERE end_ts=0", null);
            while (c.moveToNext()) {
                long id = c.getLong(0), st = c.getLong(1);
                Cursor p = db.rawQuery("SELECT MAX(ts),MAX(spd),COUNT(*),MIN(alt),MAX(alt)"
                        + " FROM point WHERE ts>=?", new String[]{String.valueOf(st)});
                long end = st;
                if (p.moveToFirst() && !p.isNull(0)) {
                    end = p.getLong(0);
                    int mx = p.getInt(1);
                    int n = p.getInt(2);
                    int lo = p.getInt(3), hi = p.getInt(4);
                    int gain = (lo > -1000 && hi > -1000 && hi > lo) ? hi - lo : 0;
                    db.execSQL("UPDATE trip SET end_ts=?, dur_s=?, max_kmh=?, alt_gain=?, pts=?"
                                    + " WHERE id=?",
                            new Object[]{end, Math.max(0, (end - st) / 1000), mx, gain, n, id});
                    Log.e(TAG, "trip recover id=" + id + " end=" + end + " pts=" + n);
                }
                p.close();
            }
            c.close();
        } catch (Throwable t) {
            Log.e(TAG, "trip recover fail: " + t);
        }
    }

    /** 按天滚动删除最老的点；trip 表永不删。 */
    synchronized void trim(int retainDays) {
        if (db == null || retainDays <= 0) {
            return;
        }
        try {
            long cut = System.currentTimeMillis() - retainDays * 86400000L;
            db.execSQL("DELETE FROM point WHERE ts<?", new Object[]{cut});
            Cursor c = db.rawQuery("SELECT COUNT(*) FROM point", null);
            long n = c.moveToFirst() ? c.getLong(0) : 0;
            c.close();
            Log.e(TAG, "trip trim: keep " + retainDays + "d, points=" + n);
        } catch (Throwable t) {
            Log.e(TAG, "trip trim fail: " + t);
        }
    }

    /* ---------------- 查询 ---------------- */

    /** 分页列表。返回 {total,page,size,rows:[...]} */
    synchronized String trips(int page, int size) {
        JSONObject o = new JSONObject();
        if (db == null) {
            return o.toString();
        }
        if (page < 1) {
            page = 1;
        }
        if (size < 1 || size > 200) {
            size = 20;
        }
        try {
            Cursor c = db.rawQuery("SELECT COUNT(*) FROM trip WHERE end_ts>0", null);
            int total = c.moveToFirst() ? c.getInt(0) : 0;
            c.close();
            o.put("total", total);
            o.put("page", page);
            o.put("size", size);

            JSONArray rows = new JSONArray();
            c = db.rawQuery("SELECT id,start_ts,end_ts,dur_s,odo_a,odo_b,kwh_a,kwh_b,"
                            + "max_kmh,alt_gain,soc_a,soc_b,pts,regen_wh FROM trip WHERE end_ts>0"
                            + " ORDER BY start_ts DESC LIMIT ? OFFSET ?",
                    new String[]{String.valueOf(size), String.valueOf((page - 1) * size)});
            while (c.moveToNext()) {
                rows.put(rowJson(c));
            }
            c.close();
            o.put("rows", rows);
        } catch (Throwable t) {
            Log.e(TAG, "trip list fail: " + t);
        }
        return o.toString();
    }

    /** 单段详情：汇总 + 曲线点。step 为降采样秒数。 */
    synchronized String detail(long id, int step) {
        JSONObject o = new JSONObject();
        if (db == null) {
            return o.toString();
        }
        if (step < 1) {
            step = 1;
        }
        try {
            Cursor c = db.rawQuery("SELECT id,start_ts,end_ts,dur_s,odo_a,odo_b,kwh_a,kwh_b,"
                            + "max_kmh,alt_gain,soc_a,soc_b,pts,regen_wh FROM trip WHERE id=?",
                    new String[]{String.valueOf(id)});
            if (!c.moveToFirst()) {
                c.close();
                return o.toString();
            }
            JSONObject row = rowJson(c);
            long st = c.getLong(1), en = c.getLong(2);
            c.close();
            o.put("trip", row);

            JSONArray pts = new JSONArray();
            c = db.rawQuery("SELECT ts,spd,cur,alt FROM point WHERE ts>=? AND ts<=?"
                            + " AND (ts/1000)%?=0 ORDER BY ts",
                    new String[]{String.valueOf(st), String.valueOf(en), String.valueOf(step)});
            while (c.moveToNext()) {
                JSONArray p = new JSONArray();
                p.put(c.getLong(0));
                p.put(c.getInt(1));
                p.put(c.getInt(2));
                p.put(c.getInt(3));
                pts.put(p);
            }
            c.close();
            o.put("points", pts);
        } catch (Throwable t) {
            Log.e(TAG, "trip detail fail: " + t);
        }
        return o.toString();
    }

    /** 某一天的起止毫秒（本地时区）。 */
    private static long[] dayRange(int day) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.clear();
        c.set(day / 10000, (day / 100) % 100 - 1, day % 100, 0, 0, 0);
        long t0 = c.getTimeInMillis();
        c.add(java.util.Calendar.DAY_OF_MONTH, 1);
        return new long[]{t0, c.getTimeInMillis() - 1};
    }

    /** 单日轨迹：等距抽样后的经纬度点，给今日卡片的缩略图用。 */
    synchronized String track(int day, int maxPts) {
        JSONObject o = new JSONObject();
        if (db == null) {
            return o.toString();
        }
        if (maxPts < 20) {
            maxPts = 20;
        }
        try {
            long[] rg = dayRange(day);
            String[] args = new String[]{String.valueOf(rg[0]), String.valueOf(rg[1])};
            Cursor c = db.rawQuery("SELECT COUNT(*) FROM point WHERE ts>=? AND ts<=? AND lat<>0", args);
            int n = c.moveToFirst() ? c.getInt(0) : 0;
            c.close();
            o.put("n", n);
            o.put("day", day);
            if (n == 0) {
                o.put("points", new JSONArray());
                return o.toString();
            }
            int stride = Math.max(1, n / maxPts);
            JSONArray pts = new JSONArray();
            c = db.rawQuery("SELECT lat,lon FROM point WHERE ts>=? AND ts<=? AND lat<>0 ORDER BY ts", args);
            int i = 0;
            while (c.moveToNext()) {
                if (i++ % stride != 0) {
                    continue;
                }
                JSONArray p = new JSONArray();
                p.put(c.getInt(0));
                p.put(c.getInt(1));
                pts.put(p);
            }
            c.close();
            o.put("points", pts);
        } catch (Throwable t) {
            Log.e(TAG, "trip track fail: " + t);
        }
        return o.toString();
    }

    /** 单日汇总 + 全天曲线点。 */
    synchronized String dayDetail(int day, int step) {
        JSONObject o = new JSONObject();
        if (db == null) {
            return o.toString();
        }
        if (step < 1) {
            step = 1;
        }
        try {
            long[] rg = dayRange(day);
            long t0 = rg[0], t1 = rg[1];

            Cursor cur = db.rawQuery("SELECT COUNT(*),SUM(odo_b-odo_a),SUM(dur_s),"
                            + "SUM(kwh_a-kwh_b),MAX(max_kmh),SUM(alt_gain),SUM(regen_wh) FROM trip"
                            + " WHERE day=? AND end_ts>0",
                    new String[]{String.valueOf(day)});
            if (cur.moveToFirst()) {
                o.put("day", day);
                o.put("n", cur.getInt(0));
                o.put("odo", cur.getLong(1));
                o.put("dur", cur.getLong(2));
                o.put("wh", cur.getLong(3));
                o.put("max", cur.getInt(4));
                o.put("gain", cur.getInt(5));
                o.put("regen", cur.getLong(6));
            }
            cur.close();

            JSONArray pts = new JSONArray();
            cur = db.rawQuery("SELECT ts,spd,cur,alt FROM point WHERE ts>=? AND ts<=?"
                            + " AND (ts/1000)%?=0 ORDER BY ts",
                    new String[]{String.valueOf(t0), String.valueOf(t1), String.valueOf(step)});
            while (cur.moveToNext()) {
                JSONArray p = new JSONArray();
                p.put(cur.getLong(0));
                p.put(cur.getInt(1));
                p.put(cur.getInt(2));
                p.put(cur.getInt(3));
                pts.put(p);
            }
            cur.close();
            o.put("points", pts);
        } catch (Throwable t) {
            Log.e(TAG, "trip day detail fail: " + t);
        }
        return o.toString();
    }

    /** 按日聚合，最近 days 天。 */
    synchronized String stats(int days) {
        JSONObject o = new JSONObject();
        if (db == null) {
            return o.toString();
        }
        if (days < 1 || days > 365) {
            days = 30;
        }
        try {
            JSONArray rows = new JSONArray();
            Cursor c = db.rawQuery("SELECT day,COUNT(*),SUM(odo_b-odo_a),SUM(dur_s),"
                            + "SUM(kwh_a-kwh_b),MAX(max_kmh) FROM trip WHERE end_ts>0"
                            + " GROUP BY day ORDER BY day DESC LIMIT ?",
                    new String[]{String.valueOf(days)});
            while (c.moveToNext()) {
                JSONObject d = new JSONObject();
                d.put("day", c.getInt(0));
                d.put("n", c.getInt(1));
                d.put("m", c.getLong(2));
                d.put("s", c.getLong(3));
                d.put("wh", c.getLong(4));
                d.put("mx", c.getInt(5));
                rows.put(d);
            }
            c.close();
            o.put("rows", rows);
        } catch (Throwable t) {
            Log.e(TAG, "trip stats fail: " + t);
        }
        return o.toString();
    }

    private JSONObject rowJson(Cursor c) throws Exception {
        JSONObject r = new JSONObject();
        r.put("id", c.getLong(0));
        r.put("start", c.getLong(1));
        r.put("end", c.getLong(2));
        r.put("dur", c.getLong(3));
        long odo = c.getLong(5) - c.getLong(4);
        if (odo < 0) {
            odo = c.getLong(5);          /* 小计里程中途被清零：用清零后的值 */
        }
        long wh = c.getLong(7) - c.getLong(6);
        if (wh < 0) {
            wh = c.getLong(7);           /* 中途充过电：用充电后的累计 */
        }
        r.put("odo", odo);              /* 米 */
        r.put("wh", wh);                /* 瓦时 */
        r.put("max", c.getInt(8));      /* km/h ×10 */
        r.put("gain", c.getInt(9));     /* 米 */
        r.put("soc_a", c.getInt(10));
        r.put("soc_b", c.getInt(11));
        r.put("pts", c.getInt(12));
        r.put("regen", c.getLong(13));
        return r;
    }

    /* ---------------- 备份 ---------------- */

    /** 生成一份一致性快照（VACUUM INTO），给 HTTP 下载用。 */
    synchronized boolean snapshot(File out) {
        if (db == null || !db.isOpen()) {
            return false;
        }
        try {
            if (out.exists() && !out.delete()) {
                return false;
            }
            /* 路径自己拼，不用 bind：VACUUM INTO 不支持占位符 */
            db.execSQL("VACUUM INTO '" + out.getAbsolutePath().replace("'", "''") + "'");
            return out.length() > 0;
        } catch (Throwable t) {
            Log.e(TAG, "trip snapshot fail: " + t);
            return false;
        }
    }

    /** 把 trip 表导成 JSONL。服务启动时做一次，落到 Download（卸载不丢）。 */
    synchronized boolean backup(File out) {
        if (db == null) {
            return false;
        }
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(out);
            OutputStreamWriter w = new OutputStreamWriter(fos, "UTF-8");
            w.write("{\"schema\":" + SCHEMA + ",\"at\":" + System.currentTimeMillis() + "}\n");
            Cursor c = db.rawQuery("SELECT id,day,start_ts,end_ts,dur_s,odo_a,odo_b,"
                    + "kwh_a,kwh_b,soc_a,soc_b,max_kmh,alt_gain,pts,regen_wh FROM trip ORDER BY id", null);
            while (c.moveToNext()) {
                JSONObject r = new JSONObject();
                r.put("id", c.getLong(0));
                r.put("day", c.getInt(1));
                r.put("start", c.getLong(2));
                r.put("end", c.getLong(3));
                r.put("dur", c.getLong(4));
                r.put("odo_a", c.getLong(5));
                r.put("odo_b", c.getLong(6));
                r.put("kwh_a", c.getLong(7));
                r.put("kwh_b", c.getLong(8));
                r.put("soc_a", c.getInt(9));
                r.put("soc_b", c.getInt(10));
                r.put("max", c.getInt(11));
                r.put("gain", c.getInt(12));
                r.put("pts", c.getInt(13));
                r.put("regen", c.getLong(14));
                w.write(r.toString());
                w.write("\n");
            }
            c.close();
            w.flush();
            w.close();
            Log.e(TAG, "trip backup -> " + out);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "trip backup fail: " + t);
            try {
                if (fos != null) {
                    fos.close();
                }
            } catch (Throwable ignore) {
                // ignore
            }
            return false;
        }
    }

    /** 20261130 */
    static int dayOf(long ts) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ts);
        return c.get(java.util.Calendar.YEAR) * 10000
                + (c.get(java.util.Calendar.MONTH) + 1) * 100
                + c.get(java.util.Calendar.DAY_OF_MONTH);
    }
}
