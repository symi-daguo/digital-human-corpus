#!/usr/bin/env python3
"""把 train-400.jsonl（本项目标注数据）转成 LLaMA-Factory 的 sharegpt/alpaca 格式。

输入格式：{"messages":[{"role":"system"...},{"role":"user"...},{"role":"assistant"...}]}
输出格式：Alpaca instruction/input/output（LLaMA-Factory 原生支持，dataset: dh_clean）

用法（Windows）：
    python convert_data.py
    # 可选：限制条数做冒烟测试
    python convert_data.py --limit 20
"""
import argparse, json, os

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, "data", "train-400.jsonl")
DST = os.path.join(HERE, "data", "dh_clean_alpaca.json")

ap = argparse.ArgumentParser()
ap.add_argument("--limit", type=int, default=0, help="只取前 N 条（冒烟测试用）")
a = ap.parse_args()

rows = []
with open(SRC, encoding="utf-8") as f:
    for i, line in enumerate(f, 1):
        if a.limit and i > a.limit:
            break
        if not line.strip():
            continue
        m = json.loads(line)["messages"]
        system = next((x["content"] for x in m if x["role"] == "system"), "")
        user = next((x["content"] for x in m if x["role"] == "user"), "")
        assistant = next((x["content"] for x in m if x["role"] == "assistant"), "")
        rows.append({
            "instruction": system,
            "input": user,
            "output": assistant,
        })

with open(DST, "w", encoding="utf-8") as f:
    json.dump(rows, f, ensure_ascii=False, indent=2)

print(f"  {len(rows)} 条 -> {DST}")
