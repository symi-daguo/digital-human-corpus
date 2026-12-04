"""从 80 天日报里提取「术语密集」段落，导出 raw.jsonl

判定：一段话里行业术语覆盖的字数占比 >= 阈值，且长度 >= 最小字数
"""
import os, sys, json, re, sqlite3

APP = "/Applications/数字人服务.app/Contents/Resources"
os.environ["DH_DATA_DIR"] = os.path.expanduser("~/Library/Application Support/DigitalHuman/data")
os.environ["DH_ENV_FILE"] = os.path.expanduser("~/Library/Application Support/DigitalHuman/env.local")
HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, os.environ.get("DH_SERVER", os.path.join(os.path.dirname(ROOT), "server")))

TERMS_JSON = os.environ.get("TERMS", os.path.join(ROOT, "terms", "smarthome_terms.json"))
DB = os.path.expanduser("~/Library/Application Support/DigitalHuman/data/tenants/default/digitalhuman.db")
OUT = os.environ.get("OUT", os.path.join(ROOT, "data", "raw", "raw.jsonl"))

T = json.load(open(TERMS_JSON, encoding="utf-8"))
ALL = []
for k in ("brands_cn","brands_intl","protocols","platforms","tech_terms"):
    ALL += T.get(k, [])
ALL = sorted(set(ALL), key=len, reverse=True)   # 长词优先匹配

TS = re.compile(r'^\[(\d{2}:\d{2})\]')

def split_segments(text):
    """按时间戳切段，每段保留自己的标签"""
    segs, cur, ts = [], [], None
    for line in text.split("\n"):
        m = TS.match(line)
        if m:
            if cur and ts: segs.append((ts, "\n".join(cur)))
            ts = m.group(1); cur = [line]
        elif line.strip():
            cur.append(line)
    if cur and ts: segs.append((ts, "\n".join(cur)))
    return segs

def density(seg):
    """术语覆盖字数 / 段总字数"""
    hit = 0
    covered = [False] * len(seg)
    found = []
    for t in ALL:
        start = 0
        while True:
            i = seg.find(t, start)
            if i < 0: break
            if not any(covered[i:i+len(t)]):
                for j in range(i, i+len(t)): covered[j] = True
                found.append(t)
            start = i + len(t)
    hit = sum(covered)
    return hit / max(len(seg), 1), found

def main(min_len=120, min_dens=0.018, min_terms=2, target=400):
    conn = sqlite3.connect(DB); cur = conn.cursor()
    cur.execute("SELECT date, raw FROM report WHERE raw IS NOT NULL AND length(raw) > 200 ORDER BY date")
    rows = cur.fetchall(); conn.close()
    print(f"  日报 {len(rows)} 天", flush=True)

    cands = []
    for date, raw in rows:
        for ts, seg in split_segments(raw):
            # 去掉标签只算正文
            body = re.sub(r'^\[[^\]]+\]\s*', '', seg, flags=re.M)
            if len(body) < min_len: continue
            d, found = density(body)
            if d >= min_dens and len(found) >= min_terms:
                cands.append(dict(date=date, ts=ts, text=seg.strip(),
                                  n_terms=len(found), terms=sorted(set(found))[:12],
                                  density=round(d, 4), chars=len(body)))
    cands.sort(key=lambda x: (-x["density"], -x["n_terms"]))
    keep = cands[:target]
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "w", encoding="utf-8") as f:
        for c in keep: f.write(json.dumps(c, ensure_ascii=False) + "\n")

    print(f"  候选 {len(cands)} 段 → 保留 {len(keep)} 段", flush=True)
    if keep:
        import statistics
        print(f"  密度中位 {statistics.median([c['density'] for c in keep])*100:.1f}% | 术语数中位 {statistics.median([c['n_terms'] for c in keep]):.0f}", flush=True)
        print(f"  字数中位 {statistics.median([c['chars'] for c in keep]):.0f} | 总计 {sum(c['chars'] for c in keep)} 字", flush=True)
    return keep

if __name__ == "__main__":
    keep = main()
    print("\n  样例 3 条：", flush=True)
    for c in keep[:3]:
        print(f"    {c['date']} [{c['ts']}] 密度 {c['density']*100:.1f}% 术语 {c['n_terms']}: {', '.join(c['terms'][:5])}")
        print(f"      {c['text'][:100]}…")
