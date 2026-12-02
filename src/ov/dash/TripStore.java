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
 * 行程库，三张表分工：
 *
 *   seg   —— 任何档位变化（P/D/R/N）写一条快照，纯留档不展示。
 *   trip  —— 聚合条目，前端唯一数据源。挂 D 时判断要不要新建，挂 P 时更新最后一条。
 *   point —— D 档期间每秒一个点，画图表用。
 *
 * 电量只依赖 AEC1 和 TRIP1 两个数：wh = aec × trip1 × 10。
 * 这两个是车机自己配对的「同一段小计里程的平均电耗」，和电池容量、车型都无关。
 *
 * 【所有数值列统一 ×1000 存整数】，读出来除以 1000 就是惯用单位：
 *   trip1 / odo  → 米        (÷1000 → km)
 *   soc          → 0.001%    (÷1000 → %)
 *   aec          → Wh/100km  (÷1000 → kWh/100km)
 *   spd          → m/h       (÷1000 → km/h)
 *   cur          → mA        (÷1000 → A)
 *   volt         → mV        (÷1000 → V)
 *   wh           → mWh       (÷1e6  → kWh)
 * 原始信号分辨率只有 0.1，多出来的位都是补零 —— 换来的是「任何一列读出来都是
 * 同一套单位、同一个倍数」，不会再出现「×10 是啥？10mV？」这种问题。
 * 只有 lat/lon 例外，仍用 ×1e7 的整数（1e-7 度 ≈ 1.1cm）。
 */
final class TripStore {

    private static final String TAG = "OVDASH";
    private static final int SCHEMA = 8;

    /** 所有数值列的存储倍数 */
    private static final int F = 1000;

    private SQLiteDatabase db;
    private File file;
    private int flushSec = 30;

    /** 待提交的点：ts, lat, lon, spd, soc, aec, cur, volt（后六项已 ×1000） */
    private final List<Object[]> buf = new ArrayList<>();
    private long lastFlush;

    /* ---- 进行中的 trip（全在内存，不查表） ---- */
    private long openId;
    private long openTs;
    private int socStart;       // 0.001%
    private int lastTrip1;      // 米
    private boolean hasLastTrip1;

    /* ---- 档位 ---- */
    private int gearD = 5;
    private int gearP = 2;
    private int lastGear = -1;

    TripStore() {
    }

    void setGear(int gearD, int gearP) {
        this.gearD = gearD;
        this.gearP = gearP;
    }

    void setFlushSec(int sec) {
        if (sec > 0) {
            flushSec = sec;
        }
    }

    // ---------------- 打开/关闭 ----------------

    synchronized boolean open(File f) {
        if (db != null) {
            return true;
        }
        file = f;
        try {
            File dir = f.getParentFile();
            if (dir != null && !dir.exists()) {
                dir.mkdirs();
            }
            db = SQLiteDatabase.openOrCreateDatabase(f, null);

            /* 版本不一致就清空重建。这次是 REAL → INTEGER ×1000 的大改，
             * 旧数据的单位（1.5.1 的 ×10、1.5.3 的原始 float）和现在完全不同，
             * 留着只会让页面显示错误数据，不如从 0 开始。
             * getVersion() 对没写过版本的旧库返回 0，同样走这条路。 */
            int oldVer = db.getVersion();
            if (oldVer != SCHEMA) {
                Log.e(TAG, "trip db schema " + oldVer + " -> " + SCHEMA + "，清空重建");
                db.execSQL("DROP TABLE IF EXISTS trip");
                db.execSQL("DROP TABLE IF EXISTS seg");
                db.execSQL("DROP TABLE IF EXISTS point");
            }

            db.execSQL("CREATE TABLE IF NOT EXISTS trip ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "day INTEGER NOT NULL,"
                    + "start_ts INTEGER NOT NULL,"
                    + "end_ts INTEGER DEFAULT 0,"
                    + "trip1 INTEGER DEFAULT 0,"      /* 米 */
                    + "aec INTEGER DEFAULT 0,"        /* Wh/100km */
                    + "wh INTEGER,"                   /* mWh，算不出为 NULL */
                    + "soc_a INTEGER DEFAULT 0,"      /* 0.001% */
                    + "soc_b INTEGER DEFAULT 0,"      /* 0.001% */
                    + "dur_s INTEGER DEFAULT 0)");    /* 秒 */
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_trip_day ON trip(day)");

            db.execSQL("CREATE TABLE IF NOT EXISTS seg ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "ts INTEGER NOT NULL,"
                    + "gear INTEGER,"
                    + "trip1 INTEGER,"     /* 米 */
                    + "aec INTEGER,"       /* Wh/100km */
                    + "soc INTEGER,"       /* 0.001% */
                    + "odo INTEGER)");     /* 米 */
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_seg_ts ON seg(ts)");

            db.execSQL("CREATE TABLE IF NOT EXISTS point ("
                    + "ts INTEGER PRIMARY KEY,"
                    + "lat INTEGER, lon INTEGER,"        /* 1e-7 度 */
                    + "spd INTEGER,"                     /* m/h */
                    + "soc INTEGER, aec INTEGER,"        /* 0.001%, Wh/100km */
                    + "cur INTEGER, volt INTEGER)");     /* mA, mV */

            db.setVersion(SCHEMA);
            recover();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "trip db open fail: " + t);
            db = null;
            return false;
        }
    }

    /**
     * 开机恢复：接着上次没封账的 trip，并拿它的 trip1 作为清零判定基准。
     * 进程被杀/车机重启后内存状态全没了，只能靠库里最后一行续上。
     */
    private void recover() {
        try {
            Cursor c = db.rawQuery("SELECT id,start_ts,soc_a,trip1 FROM trip"
                    + " ORDER BY id DESC LIMIT 1", null);
            if (c.moveToFirst()) {
                openId = c.getLong(0);
                openTs = c.getLong(1);
                socStart = c.getInt(2);
                lastTrip1 = c.getInt(3);
                hasLastTrip1 = true;
                Log.e(TAG, "trip recover id=" + openId + " trip1=" + lastTrip1);
            }
            c.close();
        } catch (Throwable t) {
            Log.e(TAG, "trip recover fail: " + t);
        }
    }

    synchronized void close() {
        flushLocked();
        if (db != null) {
            try {
                db.close();
            } catch (Throwable ignore) {
                // ignore
            }
            db = null;
        }
    }

    synchronized boolean isOpen() {
        return db != null;
    }

    File file() {
        return file;
    }

    /** 丢掉超过 keepDays 天的数据。 */
    synchronized void trim(int keepDays) {
        if (db == null || keepDays <= 0) {
            return;
        }
        long cut = System.currentTimeMillis() - keepDays * 86400000L;
        try {
            db.execSQL("DELETE FROM point WHERE ts<?", new Object[]{cut});
            db.execSQL("DELETE FROM seg WHERE ts<?", new Object[]{cut});
            db.execSQL("DELETE FROM trip WHERE start_ts<? AND end_ts>0", new Object[]{cut});
        } catch (Throwable t) {
            Log.e(TAG, "trip trim fail: " + t);
        }
    }

    // ---------------- 采集 ----------------

    /** 参数全部是已 ×1000 的整数。采集线程每秒调一次，只入缓冲不算账。 */
    synchronized void addPoint(long ts, int lat, int lon, int spd, int soc,
                               int aec, int cur, int volt) {
        if (db == null) {
            return;
        }
        buf.add(new Object[]{ts, lat, lon, spd, soc, aec, cur, volt});
        if (ts - lastFlush >= flushSec * 1000L) {
            flushLocked();
        }
    }

    synchronized boolean tripOpen() {
        return openId != 0;
    }

    synchronized long openTripId() {
        return openId;
    }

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
                db.execSQL("INSERT OR REPLACE INTO point(ts,lat,lon,spd,soc,aec,cur,volt)"
                        + " VALUES(?,?,?,?,?,?,?,?)", buf.get(i));
            }
            db.setTransactionSuccessful();
            Log.e(TAG, "trip db flush " + buf.size() + " pts");
        } catch (Throwable t) {
            Log.e(TAG, "trip db flush fail: " + t);
        } finally {
            try {
                db.endTransaction();
            } catch (Throwable ignore) {
                // ignore
            }
            buf.clear();
        }
    }

    /**
     * 档位变化时调一次。参数全是已 ×1000 的整数。
     *
     *   1. 任何档位（含 R/N）都写一条 seg 快照，它是完整的档位时间轴
     *   2. 挂 D：只有「首次」或「trip1 比上次小 50 米以上」才新建 trip
     *   3. 挂 P：无条件更新最后一条。R/N 只留在 seg，不碰 trip
     *
     * 判断清零用 50 米（0.05km）的容差，是 TRIP1 半个量化单位，防浮点噪声。
     */
    synchronized void onGear(int gear, long ts, int trip1, int aec, int soc, int odo) {
        if (db == null) {
            return;
        }
        boolean isD = gear == gearD;
        try {
            if (gear != lastGear) {
                db.execSQL("INSERT INTO seg(ts,gear,trip1,aec,soc,odo) VALUES(?,?,?,?,?,?)",
                        new Object[]{ts, gear, trip1, aec, soc, odo});
                lastGear = gear;
                Log.e(TAG, "seg gear=" + gear + " trip1=" + trip1 + " aec=" + aec
                        + " soc=" + soc + " odo=" + odo);
            }

            if (isD) {
                boolean create = !hasLastTrip1 || trip1 < lastTrip1 - F * 5 / 100;
                if (create) {
                    /* 上一段没挂过 P 就重启的话，它的 end_ts 留 0 就代表「不完整」，
                     * 不去编一个假设的终值。 */
                    db.execSQL("INSERT INTO trip(day,start_ts,trip1,soc_a) VALUES(?,?,?,?)",
                            new Object[]{dayOf(ts), ts, trip1, soc});
                    openId = lastId();
                    openTs = ts;
                    socStart = soc;
                    Log.e(TAG, "trip start id=" + openId + " trip1=" + trip1);
                }
                lastTrip1 = trip1;
                hasLastTrip1 = true;
            } else if (gear == gearP) {
                /* TRIP1 清零（停车满 1 小时）后再挂 P，读到的是 0。
                 * 不加这个判断就会拿 0 去覆盖已经封账的终值，
                 * 整条行程变成 0 里程 0 电量（实测 12-02 18:52 那份库就是这样：
                 * seg#5 写入了 trip1=2400/aec=7700，seg#7 又用 0 盖掉了）。 */
                boolean cleared = trip1 < lastTrip1 - 50;      /* 50 米容差 */
                if (openId != 0 && !cleared) {
                    closeTrip(ts, trip1, aec, soc);
                    lastTrip1 = trip1;
                } else if (cleared) {
                    Log.e(TAG, "trip skip close: TRIP1 已清零 (" + trip1 + " < " + lastTrip1 + ")");
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "trip onGear fail: " + t);
        }
    }

    /** 把当前 trip 的终值写进去。aec <= 0 说明读不到，wh 记 NULL。 */
    private void closeTrip(long ts, int trip1, int aec, int soc) {
        /* wh(mWh) = aec(Wh/100km) × trip1(米) / 100 —— 两处都是 ×1000 的整数，
         * 中间值最大 1e5 × 1e7 = 1e12，必须用 long。 */
        Object wh = null;
        if (aec > 0 && trip1 > 0) {
            wh = (long) aec * trip1 / 100;
        }
        long dur = durOf(openTs, ts);
        db.execSQL("UPDATE trip SET end_ts=?, trip1=?, aec=?, wh=?, soc_b=?, dur_s=?"
                        + " WHERE id=?",
                new Object[]{ts, trip1, aec, wh, soc, dur, openId});
        Log.e(TAG, "trip end id=" + openId + " trip1=" + trip1 + " aec=" + aec
                + " wh=" + (wh == null ? "null" : wh.toString()) + " dur=" + dur + "s");
    }

    private long lastId() {
        Cursor c = db.rawQuery("SELECT last_insert_rowid()", null);
        long id = c.moveToFirst() ? c.getLong(0) : 0;
        c.close();
        return id;
    }

    // ---------------- 查询 ----------------

    /** 分页列出已完成的 trip。输出已除回惯用单位。 */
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
            c = db.rawQuery("SELECT id,start_ts,end_ts,trip1,aec,wh,soc_a,soc_b,dur_s"
                            + " FROM trip WHERE end_ts>0 ORDER BY start_ts DESC LIMIT ? OFFSET ?",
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

    /** 单条详情 + 曲线点。 */
    synchronized String detail(long id, int step) {
        JSONObject o = new JSONObject();
        if (db == null) {
            return o.toString();
        }
        if (step < 1) {
            step = 1;
        }
        try {
            Cursor c = db.rawQuery("SELECT id,start_ts,end_ts,trip1,aec,wh,soc_a,soc_b,dur_s"
                    + " FROM trip WHERE id=?", new String[]{String.valueOf(id)});
            if (!c.moveToFirst()) {
                c.close();
                return o.toString();
            }
            JSONObject r = rowJson(c);
            long st = c.getLong(1), en = c.getLong(2);
            c.close();
            o.put("trip", r);

            JSONArray pts = new JSONArray();
            c = db.rawQuery("SELECT ts,spd,cur,aec,lat,lon,volt FROM point WHERE ts>=? AND ts<=?"
                            + " AND (ts/1000)%?=0 ORDER BY ts",
                    new String[]{String.valueOf(st), String.valueOf(en), String.valueOf(step)});
            while (c.moveToNext()) {
                pts.put(pointJson(c, c.getLong(0)));
            }
            c.close();
            o.put("points", pts);
        } catch (Throwable t) {
            Log.e(TAG, "trip detail fail: " + t);
        }
        return o.toString();
    }

    /** 某天的汇总。 */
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

            Cursor cur = db.rawQuery("SELECT COUNT(*),SUM(trip1),SUM(wh),SUM(dur_s)"
                            + " FROM trip WHERE day=? AND end_ts>0",
                    new String[]{String.valueOf(day)});
            if (cur.moveToFirst()) {
                o.put("day", day);
                o.put("n", cur.getInt(0));
                o.put("odo", cur.isNull(1) ? 0 : cur.getLong(1) / (double) F);
                o.put("wh", cur.isNull(2) ? JSONObject.NULL : (Object) (cur.getLong(2) / (double) F));
                o.put("dur", cur.isNull(3) ? 0 : cur.getLong(3));
            }
            cur.close();

            JSONArray pts = new JSONArray();
            cur = db.rawQuery("SELECT ts,spd,cur,aec,lat,lon,volt FROM point WHERE ts>=? AND ts<=?"
                            + " AND (ts/1000)%?=0 ORDER BY ts",
                    new String[]{String.valueOf(t0), String.valueOf(t1), String.valueOf(step)});
            while (cur.moveToNext()) {
                pts.put(pointJson(cur, cur.getLong(0)));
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
            Cursor c = db.rawQuery("SELECT day,COUNT(*),SUM(trip1),SUM(wh),SUM(dur_s)"
                            + " FROM trip WHERE end_ts>0 GROUP BY day ORDER BY day DESC LIMIT ?",
                    new String[]{String.valueOf(days)});
            while (c.moveToNext()) {
                JSONObject d = new JSONObject();
                d.put("day", c.getInt(0));
                d.put("n", c.getInt(1));
                d.put("odo", c.isNull(2) ? 0 : c.getLong(2) / (double) F);
                d.put("wh", c.isNull(3) ? JSONObject.NULL : (Object) (c.getLong(3) / (double) F));
                d.put("dur", c.isNull(4) ? 0 : c.getLong(4));
                rows.put(d);
            }
            c.close();
            o.put("rows", rows);
        } catch (Throwable t) {
            Log.e(TAG, "trip stats fail: " + t);
        }
        return o.toString();
    }

    /** 单日轨迹点（经纬度 ×1e7，已抽样）。 */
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
            Cursor c = db.rawQuery("SELECT COUNT(*) FROM point WHERE ts>=? AND ts<=? AND lat<>0",
                    new String[]{String.valueOf(rg[0]), String.valueOf(rg[1])});
            int n = c.moveToFirst() ? c.getInt(0) : 0;
            c.close();
            if (n == 0) {
                return o.toString();
            }
            int stride = Math.max(1, n / maxPts);
            JSONArray pts = new JSONArray();
            c = db.rawQuery("SELECT lat,lon FROM point WHERE ts>=? AND ts<=? AND lat<>0"
                            + " ORDER BY ts",
                    new String[]{String.valueOf(rg[0]), String.valueOf(rg[1])});
            int i = 0;
            while (c.moveToNext()) {
                if (i++ % stride != 0) {
                    continue;
                }
                JSONArray p = new JSONArray();
                p.put(c.getLong(0));
                p.put(c.getLong(1));
                pts.put(p);
            }
            c.close();
            o.put("day", day);
            o.put("n", n);
            o.put("points", pts);
        } catch (Throwable t) {
            Log.e(TAG, "trip track fail: " + t);
        }
        return o.toString();
    }

    /**
     * 一个点 → [ts, spd(km/h), cur(A), aec(kWh/100km), lat, lon, volt(V)]
     * 前端 drawTripTrack 用 idx 4/5 取经纬度、drawChart 用 1/2 画曲线。
     */
    private JSONArray pointJson(Cursor c, long ts) throws Exception {
        JSONArray p = new JSONArray();
        p.put(ts);
        p.put(c.isNull(1) ? 0 : c.getInt(1) / (double) F);
        p.put(c.isNull(2) ? 0 : c.getInt(2) / (double) F);
        p.put(c.isNull(3) ? 0 : c.getInt(3) / (double) F);
        p.put(c.isNull(4) ? 0 : c.getLong(4));
        p.put(c.isNull(5) ? 0 : c.getLong(5));
        p.put(c.isNull(6) ? 0 : c.getInt(6) / (double) F);
        return p;
    }

    private JSONObject rowJson(Cursor c) throws Exception {
        JSONObject r = new JSONObject();
        r.put("id", c.getLong(0));
        r.put("start", c.getLong(1));
        r.put("end", c.getLong(2));
        r.put("odo", c.isNull(3) ? 0 : c.getInt(3) / (double) F);      /* km */
        r.put("aec", c.isNull(4) ? 0 : c.getInt(4) / (double) F);      /* kWh/100km */
        if (c.isNull(5)) {
            r.put("wh", JSONObject.NULL);                              /* 算不出，不是 0 */
        } else {
            r.put("wh", c.getLong(5) / (double) F);                    /* Wh */
        }
        r.put("soc_a", c.isNull(6) ? 0 : c.getInt(6) / (double) F);    /* % */
        r.put("soc_b", c.isNull(7) ? 0 : c.getInt(7) / (double) F);
        r.put("dur", c.isNull(8) ? 0 : c.getLong(8));                  /* 秒 */
        return r;
    }

    /**
     * 某段时间内的「行驶时长」：seg 按时间排好，相邻两条的间隔里前一条如果是 D 档，
     * 这段就是行驶时间。末尾还没挂 P 的用 end 兜底。只在写 trip 时算一次。
     */
    private long durOf(long t0, long t1) {
        long sum = 0;
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT ts,gear FROM seg WHERE ts>=? AND ts<=? ORDER BY ts",
                    new String[]{String.valueOf(t0), String.valueOf(t1)});
            long prevTs = -1;
            int prevGear = -1;
            while (c.moveToNext()) {
                long ts = c.getLong(0);
                int g = c.getInt(1);
                if (prevTs >= 0 && prevGear == gearD && ts > prevTs) {
                    sum += ts - prevTs;
                }
                prevTs = ts;
                prevGear = g;
            }
            if (prevTs >= 0 && prevGear == gearD && t1 > prevTs) {
                sum += t1 - prevTs;
            }
        } catch (Throwable t) {
            Log.e(TAG, "trip dur fail: " + t);
        } finally {
            if (c != null) {
                c.close();
            }
        }
        return sum / 1000;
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
            db.execSQL("VACUUM INTO '" + out.getAbsolutePath().replace("'", "''") + "'");
            return out.length() > 0;
        } catch (Throwable t) {
            Log.e(TAG, "trip snapshot fail: " + t);
            return false;
        }
    }

    /** 把 trip 表导成 JSONL（除回惯用单位）。服务启动时做一次，落到 Download。 */
    synchronized boolean backup(File out) {
        if (db == null) {
            return false;
        }
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(out);
            OutputStreamWriter w = new OutputStreamWriter(fos, "UTF-8");
            w.write("{\"schema\":" + SCHEMA + ",\"at\":" + System.currentTimeMillis() + "}\n");
            Cursor c = db.rawQuery("SELECT id,day,start_ts,end_ts,trip1,aec,wh,soc_a,soc_b,dur_s"
                    + " FROM trip ORDER BY id", null);
            while (c.moveToNext()) {
                JSONObject r = new JSONObject();
                r.put("id", c.getLong(0));
                r.put("day", c.getInt(1));
                r.put("start", c.getLong(2));
                r.put("end", c.getLong(3));
                r.put("trip1", c.isNull(4) ? 0 : c.getInt(4) / (double) F);
                r.put("aec", c.isNull(5) ? 0 : c.getInt(5) / (double) F);
                r.put("wh", c.isNull(6) ? JSONObject.NULL : (Object) (c.getLong(6) / (double) F));
                r.put("soc_a", c.isNull(7) ? 0 : c.getInt(7) / (double) F);
                r.put("soc_b", c.isNull(8) ? 0 : c.getInt(8) / (double) F);
                r.put("dur", c.isNull(9) ? 0 : c.getLong(9));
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
