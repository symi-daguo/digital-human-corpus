#!/usr/bin/env python3
"""把我们的 400 条清洗语料转成 WePocket 官方 finetune/generate 格式。

官方格式（UTF-8 JSONL，每行一条）：
  {"content": [{"type":"text","text":"<指令+口语原文>"}], "answer": "<书面稿>"}

纯文本任务：content 里只放 text，不放 image。
system prompt 拼进 content 的第一段 text（WePocket 没有独立 system 通道）。

用法：python convert_wepocket.py
"""
import json, os

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, "data", "train-400.jsonl")
DST = os.path.join(HERE, "data", "wepocket_generate.jsonl")

rows = []
with open(SRC, encoding="utf-8") as f:
    for line in f:
        if not line.strip():
            continue
        m = json.loads(line)["messages"]
        system = next((x["content"] for x in m if x["role"] == "system"), "")
        user = next((x["content"] for x in m if x["role"] == "user"), "")
        answer = next((x["content"] for x in m if x["role"] == "assistant"), "")
        prompt = f"{system}\n\n{user}" if system else user
        rows.append({
            "content": [{"type": "text", "text": prompt}],
            "answer": answer,
        })

with open(DST, "w", encoding="utf-8") as f:
    for r in rows:
        f.write(json.dumps(r, ensure_ascii=False) + "\n")

print(f"  {len(rows)} 条 -> {DST}")
