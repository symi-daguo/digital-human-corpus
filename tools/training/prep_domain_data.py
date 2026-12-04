#!/usr/bin/env python3
"""准备「对话域」训练数据（2026-12-03）。

## 为什么分两个域

手机端那颗 1B 要干两件形态完全不同的事，用**不同的 system prompt**：

| 域 | system prompt | 数据 | 推理端入口 |
|---|---|---|---|
| 清洗域 | `lora/prompts/clean_strong_v1.txt`（强改写） | 真机口语改写 | 清洗流水线 |
| 对话域 | 「你是智能家居管家…」（带 tools） | 知识/路由/行业/工具调用 | 本机对话（LOCAL_LLM） |

混在一起会让模型在两个任务间摇摆——所以两域的数据用各自的 system prompt，且**去重按域分开**。

## 行业筛选为什么必须做

win 切好的 `data/lf/` 总量 11,888，但其中大部分是 **DSH/工程侧**知识（agent-toolchain、MCP、浏览器、代码），
不是门店智能家居。手机端模型要的是**行业专用**能力，所以按关键词筛出行业子集，
其余（工程知识）不进训练集——它属于桌面端那条线。

用法：
    python3 prep_domain_data.py --lf-dir <win-training-kit/data/lf> \
        --out domain_chat.jsonl --v10-train <v10_train/train.jsonl>
"""
from __future__ import annotations

import argparse
import json
import random
import re
from pathlib import Path

SYSTEM = ("你是智能家居管家。用户说话时，需要控制设备就调用 control_device 工具，"
          "不需要就正常回答。")

TOOLS = [{
    "type": "function",
    "function": {
        "name": "control_device",
        "description": "控制智能家居设备",
        "parameters": {
            "type": "object",
            "properties": {
                "area": {"type": "string", "description": "区域，如 客厅/主卧/全部"},
                "device": {"type": "string", "description": "设备，如 灯/空调/窗帘"},
                "action": {"type": "string", "description": "动作，如 打开/关闭/调节"},
                "value": {"type": "string", "description": "调节目标值，如 百分之五十 或 26度"},
            },
            "required": ["area", "device", "action"],
        },
    },
}]

# 行业相关性判定（门店智能家居）
INDUSTRY = re.compile(
    r"智能家居|门店|展厅|样品|样板|导购|安装|布线|水电|点位|"
    r"KNX|Aqara|米家|继电器|灯带|面板|开关|插座|窗帘|卷帘|新风|地暖|"
    r"智能|物联|全案|标准化|售后|弱电|Matter|MODBUS|modbus|485|"
    r"经销商|客户|门店运营|方案",
    re.I,
)

_TAG_RE = re.compile(r"^\s*\[\d{1,2}:\d{2}\]\s*(?:\[[^\]]*\]\s*)?(.*)$", re.S)


def strip_tag(t: str) -> str:
    return _TAG_RE.sub(r"\1", t or "").strip()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--lf-dir", required=True, help="win-training-kit/data/lf")
    ap.add_argument("--v10-train", default="", help="v10_train/train.jsonl（instruction/output 格式）")
    ap.add_argument("--out", required=True)
    ap.add_argument("--out-clean", default="", help="v10_train 转成清洗域格式的输出（可选）")
    ap.add_argument("--no-tools", action="store_true", help="对话域样本不带 tools 字段")
    ap.add_argument("--cap", type=int, default=1200,
                    help="行业/知识/路由子集上限（默认 1200）。"
                         "对话域里「正常回答」的样本太多，模型会偏向不调工具"
                         "（实测 2212 知识 vs 860 工具 → 工具调用准确率只有 42.5%）")
    args = ap.parse_args()

    rows = []
    stats = {"kept_industry": 0, "skip_not_industry": 0}
    lf = Path(args.lf_dir)
    for sub in ("knowledge", "router", "industry"):
        p = lf / sub / "train.jsonl"
        if not p.exists():
            continue
        for line in open(p, encoding="utf-8"):
            line = line.strip()
            if not line:
                continue
            d = json.loads(line)
            q = (d.get("instruction") or "").strip()
            a = (d.get("output") or "").strip()
            if not q or not a:
                continue
            if not INDUSTRY.search(q + a):
                stats["skip_not_industry"] += 1
                continue
            rec = {
                "messages": [
                    {"role": "system", "content": SYSTEM},
                    {"role": "user", "content": q},
                    {"role": "assistant", "content": a},
                ],
                "source": f"chat_{sub}",
            }
            if not args.no_tools:
                rec["tools"] = TOOLS
            rows.append(rec)
            stats["kept_industry"] += 1

    if args.cap > 0 and len(rows) > args.cap:
        random.Random(0).shuffle(rows)
        rows = rows[:args.cap]
    Path(args.out).parent.mkdir(parents=True, exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as f:
        for r in rows:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")

    print(f"对话域（管家 prompt）: {len(rows)} 条 → {args.out}")
    print(f"  行业筛掉 {stats['skip_not_industry']} 条（DSH/工程侧知识，不进手机端模型）")

    if args.v10_train and args.out_clean:
        n = 0
        with open(args.out_clean, "w", encoding="utf-8") as f:
            for line in open(args.v10_train, encoding="utf-8"):
                line = line.strip()
                if not line:
                    continue
                d = json.loads(line)
                q = (d.get("instruction") or "").strip()
                a = strip_tag((d.get("output") or "").strip())
                if not q or not a:
                    continue
                f.write(json.dumps({
                    "messages": [
                        {"role": "user", "content": q},
                        {"role": "assistant", "content": a},
                    ],
                    "source": "v10_train",
                }, ensure_ascii=False) + "\n")
                n += 1
        print(f"清洗域补充（v10 风格，标签已剥）: {n} 条 → {args.out_clean}")


if __name__ == "__main__":
    main()
