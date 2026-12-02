#!/usr/bin/env python3
"""把采集版新增字段的数据整理成 Markdown 表格。

用法：python3 gen_report.py <db 路径> [输出文件]
"""
import sqlite3
import json
import datetime
import sys

DB = sys.argv[1] if len(sys.argv) > 1 else "ovdash.db"
OUT = sys.argv[2] if len(sys.argv) > 2 else "采集数据整理.md"

# sig 里的 key -> (信号名, 单位, 换算分母, 说明)
SIG = [
    ("aec1", "IPK_AVERAGE_PC_AEC1", "0.01 kWh/100km", 100, "平均电耗 1"),
    ("aec2", "IPK_AVERAGE_PC_AEC2", "0.01 kWh/100km", 100, "平均电耗 2"),
    ("t1", "IPK_TRIPMETER_TRIP1", "米", 1000, "小计里程 1"),
    ("t2", "IPK_TRIPMETER_TRIP2", "米", 1000, "小计里程 2"),
    ("odo", "ODO_DISP", "米", 1000, "总里程"),
    ("soc", "BMS_SOC_PERCENT", "0.1 %", 10, "SOC"),
    ("socK", "BMS_SOC_KWH", "0.01 kWh", 100, "SOC 电量"),
    ("kwhC", "BMS_TOTAL_CONSMP_AFT_CHRG", "0.01 kWh", 100, "自充电以来总电耗"),
    ("kwhS", "BMS_TOTAL_CONSMP_AFT_START", "0.01 kWh", 100, "自启动以来总电耗"),
    ("regC", "BMS_REGEN_AFT_CHRG", "0.01 kWh", 100, "自充电以来回收"),
    ("regS", "BMS_REGEN_AFT_START", "0.01 kWh", 100, "自启动以来回收"),
    ("accC", "BMS_ACC_CONSMP_AFT_CHRG", "0.01 kWh", 100, "自充电以来附件耗电"),
    ("accS", "BMS_ACC_CONSMP_AFT_START", "0.01 kWh", 100, "自启动以来附件耗电"),
    ("hvacC", "BMS_HVAC_CONSMP_AFT_CHRG", "0.01 kWh", 100, "自充电以来空调耗电"),
    ("hvacS", "BMS_HVAC_CONSMP_AFT_START", "0.01 kWh", 100, "自启动以来空调耗电"),
    ("volt", "BMS_DISP_PACK_VOL_ORG", "0.1 V", 10, "电池包电压"),
    ("cur", "BMS_DISP_PACK_CURRENT_ORG", "0.1 A", 10, "电池包电流"),
    ("range", "RANGE", "km", 1, "剩余续航"),
]

db = sqlite3.connect(DB)
out = []
w = out.append

w("# 采集版新增字段数据整理\n")
w("数据来源：`%s`\n" % DB)
w("生成时间：%s\n" % datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"))

# ---------------- 行程概览 ----------------
w("\n## 一、行程概览\n")
w("| id | 开始 | 时长 | TRIP1 | SOC | 里程 | wh | AEC1 | regen_wh | 点数 | 备注 |")
w("|---|---|---|---|---|---|---|---|---|---|---|")
for tid, st, en, dur, oa, ob, sa, sb, wh, aa, ab, rg, pts in db.execute(
        "SELECT id,start_ts,end_ts,dur_s,odo_a,odo_b,soc_a,soc_b,wh,aec_a,aec_b,regen_wh,pts"
        " FROM trip ORDER BY id"):
    t = datetime.datetime.fromtimestamp(st / 1000).strftime("%m-%d %H:%M:%S")
    odo = (ob - oa) if ob >= oa else 0
    note = {2: "升级前", 4: "升级前残留（未正常结束）"}.get(tid, "完整采集")
    w("| %d | %s | %ds | %.1f→%.1f km | %.1f→%.1f%% | %.2f km | %d Wh | %.2f→%.2f | %d Wh | %d | %s |" % (
        tid, t, dur, oa / 1000.0, ob / 1000.0, sa / 10.0, sb / 10.0, odo / 1000.0, wh,
        aa / 100.0, ab / 100.0, rg, pts, note))

# ---------------- 全量信号快照 ----------------
w("\n## 二、行程开始/结束的全量信号快照\n")
for tid, sa, sb in db.execute("SELECT id,sig_a,sig_b FROM trip WHERE sig_a!='' OR sig_b!='' ORDER BY id"):
    a = json.loads(sa) if sa else {}
    b = json.loads(sb) if sb else {}
    w("\n### id=%d\n" % tid)
    w("| key | 信号 | 单位 | 开始 | 结束 | 变化 | 折算 | 说明 |")
    w("|---|---|---|---|---|---|---|---|")
    for k, name, unit, scale, desc in SIG:
        va, vb = a.get(k), b.get(k)
        if va is None and vb is None:
            continue
        d = (vb or 0) - (va or 0)
        flag = " ❌ 未变" if d == 0 else ""
        w("| `%s` | `%s` | %s | %s | %s | %+d | %+.2f | %s%s |" % (
            k, name, unit, va, vb, d, d / float(scale), desc, flag))

# ---------------- point 新列统计 ----------------
w("\n## 三、每秒采集的新列统计\n")
for tid, st, en in db.execute("SELECT id,start_ts,end_ts FROM trip WHERE end_ts>0 ORDER BY id"):
    row = db.execute(
        "SELECT COUNT(*),MIN(volt),MAX(volt),MIN(aec),MAX(aec),MIN(kwhs),MAX(kwhs),"
        "MIN(regs),MAX(regs),MIN(kwhc),MAX(kwhc) FROM point WHERE ts>=? AND ts<=?",
        (st, en)).fetchone()
    n = row[0]
    if not n:
        continue
    siglen = db.execute("SELECT length(sig_a) FROM trip WHERE id=?", (tid,)).fetchone()[0]
    if not siglen:
        w("\n### id=%d（%d 个点）\n" % (tid, n))
        w("> 升级前采集的行程，这 5 列当时还没开始写，**全是 0，不代表信号不可用**。\n")
        continue
    distinct = db.execute("SELECT COUNT(*) FROM (SELECT DISTINCT kwhc FROM point WHERE ts>=? AND ts<=?)",
                          (st, en)).fetchone()[0]
    w("\n### id=%d（%d 个点）\n" % (tid, n))
    w("| 列 | 信号 | 单位 | 最小 | 最大 | 变化幅度 | 结论 |")
    w("|---|---|---|---|---|---|---|")
    cols = [
        ("volt", "BMS_DISP_PACK_VOL_ORG", "0.1 V", row[1], row[2], 10),
        ("aec", "IPK_AVERAGE_PC_AEC1", "0.01 kWh/100km", row[3], row[4], 100),
        ("kwhs", "BMS_TOTAL_CONSMP_AFT_START", "0.01 kWh", row[5], row[6], 100),
        ("regs", "BMS_REGEN_AFT_START", "0.01 kWh", row[7], row[8], 100),
        ("kwhc", "BMS_TOTAL_CONSMP_AFT_CHRG", "0.01 kWh", row[9], row[10], 100),
    ]
    for col, name, unit, mn, mx, scale in cols:
        span = (mx - mn) / float(scale)
        if mn == mx:
            verdict = "❌ 恒定，不可用"
        elif col == "kwhc":
            verdict = "⚠️ 全程只跳变 %d 次" % (distinct - 1)
        else:
            verdict = "✅ 在动"
        w("| `%s` | `%s` | %s | %.2f | %.2f | %.2f | %s |" % (
            col, name, unit, mn / float(scale), mx / float(scale), span, verdict))

# ---------------- AEC1 时间序列 ----------------
w("\n## 四、AEC1 时间序列（每 90 秒）\n")
for tid, st, en in db.execute("SELECT id,start_ts,end_ts FROM trip WHERE end_ts>start_ts ORDER BY id"):
    siglen = db.execute("SELECT length(sig_a) FROM trip WHERE id=?", (tid,)).fetchone()[0]
    if not siglen:
        continue
    first = db.execute("SELECT ts,aec FROM point WHERE ts>=? AND ts<=? AND aec>0 ORDER BY ts LIMIT 1",
                       (st, en)).fetchone()
    if not first:
        continue
    w("\n### id=%d（AEC1 首次非 0：行程开始后 %d 秒）\n" % (tid, (first[0] - st) // 1000))
    w("| 时刻 | 经过秒 | AEC1 | SOC | kwhc | 电压 |")
    w("|---|---|---|---|---|---|")
    for ts, aec, soc, kwhc, volt in db.execute(
            "SELECT ts,aec,soc,kwhc,volt FROM point WHERE ts>=? AND ts<=? AND (ts/1000)%90=0 ORDER BY ts",
            (st, en)):
        w("| %s | %d | %.2f | %.1f%% | %.2f | %.1f V |" % (
            datetime.datetime.fromtimestamp(ts / 1000).strftime("%H:%M:%S"),
            (ts - st) // 1000, aec / 100.0, soc / 10.0, kwhc / 100.0, volt / 10.0))

# ---------------- kwhc 跳变 ----------------
w("\n## 五、累计电耗信号（kwhc）跳变时刻\n")
for tid, st, en in db.execute("SELECT id,start_ts,end_ts FROM trip WHERE end_ts>start_ts ORDER BY id"):
    siglen = db.execute("SELECT length(sig_a) FROM trip WHERE id=?", (tid,)).fetchone()[0]
    if not siglen:
        continue
    rows = list(db.execute("SELECT ts,kwhc FROM point WHERE ts>=? AND ts<=? ORDER BY ts", (st, en)))
    if not rows:
        continue
    changes = []
    prev = rows[0][1]
    for ts, v in rows[1:]:
        if v != prev:
            changes.append((ts, prev, v))
            prev = v
    w("\n### id=%d\n" % tid)
    if not changes:
        w("全程恒定 `%.2f`，**一次都没变**。\n" % (rows[0][1] / 100.0))
    else:
        w("| 时刻 | 经过秒 | 从 | 到 | 增量 |")
        w("|---|---|---|---|---|")
        for ts, a, b in changes:
            w("| %s | %d | %.2f | %.2f | %+.2f kWh |" % (
                datetime.datetime.fromtimestamp(ts / 1000).strftime("%H:%M:%S"),
                (ts - st) // 1000, a / 100.0, b / 100.0, (b - a) / 100.0))

text = "\n".join(out) + "\n"
open(OUT, "w", encoding="utf-8").write(text)
print(text)
