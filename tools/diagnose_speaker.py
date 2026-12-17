#!/usr/bin/env python3
"""只读诊断：列出匿名簇与本人具名锚点的相似度，找出被误裂的"本人"簇。

不做任何写入/归并 —— 归并是要用户确认的安全边界。
用法：python3 tools/diagnose_speaker.py
"""
import os, sqlite3, struct, sys
import numpy as np

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "server"))
os.environ.setdefault("DH_DATA_DIR", os.path.expanduser("~/Library/Application Support/DigitalHuman/data"))
os.environ.setdefault("DH_ENV_FILE", os.path.expanduser("~/Library/Application Support/DigitalHuman/env.local"))
from app import config  # noqa: E402

db = os.path.join(os.environ["DH_DATA_DIR"], "tenants", "default", "digitalhuman.db")
con = sqlite3.connect(db)

def load(raw: bytes) -> np.ndarray:
    return np.asarray(struct.unpack(f"{len(raw)//4}f", raw), dtype=np.float32)

def cos(a: np.ndarray, b: np.ndarray) -> float:
    return float(np.dot(a, b) / (np.linalg.norm(a) * np.linalg.norm(b) + 1e-9))

# 别名从配置读取（DH_SELF_ALIASES / DH_SELF_LABEL），不硬编码任何真实姓名
aliases = sorted({a for a in getattr(config, "SELF_ALIASES", set()) if a} or {"本人"})
ph = ",".join("?" for _ in aliases)
anchors = [load(r[0]) for r in con.execute(
    f"SELECT embedding FROM named_anchor WHERE name IN ({ph})", aliases)]
if not anchors:
    anchors = [load(r[0]) for r in con.execute(
        f"SELECT embedding FROM named_speaker WHERE name IN ({ph})", aliases)]
print(f"本人相关锚点: {len(anchors)} 个 | 具名匹配阈值: {config.NAMED_VOICEPRINT_THRESHOLD}")

rows = []
for label, raw, cnt in con.execute(
        "SELECT label,embedding,count FROM speaker ORDER BY count DESC"):
    emb = load(raw)
    sim = max(cos(emb, a) for a in anchors)
    rows.append((label, cnt, sim))
con.close()

print("\n与本人锚点相似度 ≥ 阈值 的匿名簇（疑似被误裂的本人声音）：")
hits = [r for r in rows if r[2] >= config.NAMED_VOICEPRINT_THRESHOLD]
for label, cnt, sim in sorted(hits, key=lambda x: -x[2])[:20]:
    print(f"  {label:10s} {cnt:4d} 段  sim={sim:.3f}")
print(f"\n合计 {len(hits)} 个簇、{sum(r[1] for r in hits)} 段疑似本人被误标。")
print("归并命令（逐个确认后执行，不要批量）：")
print(f"  控制台 POST /api/console/voiceprint/merge  {{label, name:'{aliases[0]}'}}")
