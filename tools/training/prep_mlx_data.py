#!/usr/bin/env python3
"""把语料包（alpaca 格式）转成 MLX-LM 训练格式（messages 格式）。

用法:
    python3 prep_mlx_data.py --corpus <all_train.jsonl> --out data/full.jsonl
    python3 prep_mlx_data.py --corpus <all_train.jsonl> --out data/smoke.jsonl --limit 400 --seed 0

格式约定（MLX-LM --train 接受的 messages jsonl）：
    {"messages": [{"role": "system", ...}, {"role": "user", ...}, {"role": "assistant", ...}]}

抽样规则：
  - 只取手机端真正相关的源（语音清洗 + 术语表），知识问答类留给「问答/路由」模型单独训
  - 稳定随机（seed 固定）→ 构建可复现
"""
import argparse
import collections
import json
import random

# 手机端 Agent 相关：逐字稿清洗 + 技术术语
PHONE_SOURCES = {
    "v10_voice_clean",
    "v10_train",
    "voice_clean",
    "terms_tech",
    "terms_protocol",
    "terms_alias",
    "terms_platform",
}

# 知识/问答类（可用于「懂行业」的第二阶段）
KNOWLEDGE_SOURCES = {
    "kb_md_section",
    "ai_knowledge",
    "kb_study_cards",
    "kb_study_quiz",
    "kb_study_points",
    "ai_dialog",
    "office_compliance",
    "office_product",
    "office_hardware",
    "office_platform",
    "office_marketing",
    "office_protocol",
    "extra_web",
    "extra_marketing",
}


def to_messages(rec):
    inst = (rec.get("instruction") or "").strip()
    out = (rec.get("output") or "").strip()
    if not inst or not out:
        return None
    msgs = []
    sys_p = (rec.get("system") or "").strip()
    if sys_p:
        msgs.append({"role": "system", "content": sys_p})
    msgs.append({"role": "user", "content": inst})
    msgs.append({"role": "assistant", "content": out})
    return {"messages": msgs, "source": rec.get("source", "?")}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--corpus", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--limit", type=int, default=0, help="0 = 全量")
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--mode", choices=["phone", "knowledge", "all"], default="phone")
    args = ap.parse_args()

    rows = []
    stats = collections.Counter()
    with open(args.corpus, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            rec = json.loads(line)
            src = rec.get("source", "?")
            if args.mode == "phone" and src not in PHONE_SOURCES:
                continue
            if args.mode == "knowledge" and src not in KNOWLEDGE_SOURCES:
                continue
            m = to_messages(rec)
            if m is None:
                stats["skip_empty"] += 1
                continue
            rows.append(m)
            stats[src] += 1

    random.Random(args.seed).shuffle(rows)
    if args.limit:
        rows = rows[: args.limit]

    with open(args.out, "w", encoding="utf-8") as f:
        for r in rows:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")

    print(f"写入 {args.out}：{len(rows)} 条（mode={args.mode}, seed={args.seed}）")
    for k, v in stats.most_common():
        print(f"  {v:6d}  {k}")


if __name__ == "__main__":
    main()
