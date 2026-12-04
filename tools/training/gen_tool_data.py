#!/usr/bin/env python3
"""生成 HA 工具调用训练数据（2026-12-03）。

## 为什么是「规则生成标签」而不是「教师生成标签」

工具调用的标签是**确定的**（area / device / action 三个字段由合成参数直接给出），
让模型去生成只会引入幻觉，而且幻觉出来的标签会直接变成「危险操作被误执行」。
所以：**输入侧用真实语料的词汇与句式扩出多样性，输出侧用规则生成，保证 100% 精确。**

## 为什么工具集要窄

微软 Mage-VL-Cowork（4B，OSWorld 66.0）的结论：**给能力有限的小模型，
一个清晰、不冗余的选择空间，比一个「全都要」的工具箱更有价值**——
去掉一个冗余工具，教师涨 2.4 分，学生涨 12.5 分。
所以这里只有一个工具 `control_device`，四个参数（area/device/action/value）。

## 词表从哪来

全部来自**真实门店语料**（sanitized real_voice）的词频统计，不是拍脑袋编的：
设备：灯211 开关105 网关79 电视67 窗帘54 空调42 继电器23 …
区域：主卧43 厨房32 客厅25 卫生间19 次卧15 门店12 展厅11 …
动作：打开104 设置70 调节29 关掉24 启动17 调到15 关闭12 …
句式：也从真实指令片段归纳（「关闭电视」「把它灯关掉」「把灯的亮度调到百分之四十」
「小爱同学我在打开射灯」「继电器一到继电器8把它打开」…）

用法：
    python3 gen_tool_data.py --out tool_data.jsonl --n 900 --neg-ratio 0.15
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

# ---- 真实语料词表（频次来自 sanitized real_voice 统计）----
DEVICES = [
    ("灯", 40), ("空调", 22), ("窗帘", 18), ("电视", 14), ("灯带", 12),
    ("射灯", 6), ("地暖", 6), ("风扇", 4), ("插座", 4), ("面板", 4),
    ("音响", 3), ("除湿机", 2), ("背景音乐", 2), ("电动窗帘", 2),
]
AREAS = [
    ("客厅", 20), ("主卧", 22), ("次卧", 12), ("厨房", 16), ("卫生间", 12),
    ("阳台", 6), ("办公室", 6), ("展厅", 8), ("前台", 5), ("样板间", 4),
    ("过道", 3), ("大厅", 3), ("一楼", 3), ("二楼", 2), ("玄关", 3),
    ("门店", 5), ("全部", 6),
]
WAKE = ["", "", "", "小爱同学，", "小度小度，", "Siri，", "Hey Siri，", "你好，"]

ON_VERBS = ["打开", "开启", "启动", "开一下"]
OFF_VERBS = ["关闭", "关掉", "关上", "关一下"]
DIM_VERBS = ["调节", "调整", "调到", "设定", "设置"]


def weighted(rng: random.Random, items):
    pool = []
    for w, c in items:
        pool.extend([w] * c)
    return rng.choice(pool)


def make_utterance(rng, area, device, kind, value=None, with_area=True):
    """按真实句式拼 utterance（kind: on/off/dim）。

    ⚠️ 区域必须**可从 utterance 推断**（2026-12-03 实测教训）：
      原来「打开电视」这种没提区域的句子，金标却随机填了「客厅」→
      模型学成「一律填最常见的区域」，准确率被拖垮。
      所以：**utterance 里没出现区域 → 金标的 area 就是「全部」**。
    """
    wake = rng.choice(WAKE)
    if kind == "on":
        v = rng.choice(ON_VERBS)
        tpls = ["{wake}{v}{area}的{dev}", "{wake}{v}{dev}", "{wake}把{area}的{dev}{v}",
                "{wake}你把{dev}{v}", "{wake}帮我{v}{area}的{dev}",
                "{wake}给我把{area}的{dev}{v}", "{wake}{v}{area}{dev}",
                "{wake}它{dev}你{v}一下", "{wake}帮忙把{dev}{v}"]
    elif kind == "off":
        v = rng.choice(OFF_VERBS)
        tpls = ["{wake}{v}{area}的{dev}", "{wake}{v}{dev}", "{wake}把{area}的{dev}{v}",
                "{wake}你把{dev}{v}", "{wake}帮我{v}{area}的{dev}",
                "{wake}给我把{area}的{dev}{v}", "{wake}它{dev}{v}了",
                "{wake}帮忙把{dev}{v}", "{wake}{area}{dev}{v}一下"]
    else:
        v = rng.choice(DIM_VERBS)
        tpls = ["{wake}把{dev}的亮度调到{val}", "{wake}把{area}的{dev}亮度{val}",
                "{wake}{dev}亮度{val}", "{wake}{v}{area}的{dev}到{val}",
                "{wake}帮我把{area}的{dev}{v}到{val}", "{wake}把{dev}的{val}"]
    if with_area:
        tpl = rng.choice([t for t in tpls if "{area}" in t] or tpls)
    else:
        # 不带区域的句式：只挑不含 {area} 的
        tpl = rng.choice([t for t in tpls if "{area}" not in t] or tpls)
        if "{area}" in tpl:
            tpl = "{wake}{v}{dev}"
    return tpl.format(wake=wake, v=v, area=area, dev=device,
                      val=value or f"百分之{rng.choice([10,20,30,40,50,60,70,80,90,100])}")


def make_xml(area, device, action, value=None):
    parts = [f'<param name="area">{area}</param>',
             f'<param name="device">{device}</param>',
             f'<param name="action">{action}</param>']
    if value:
        parts.append(f'<param name="value">{value}</param>')
    return ('<function name="control_device">' + "".join(parts) + "</function>")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--n", type=int, default=900, help="控制类样本数")
    ap.add_argument("--neg-ratio", type=float, default=0.15, help="负样本占比（不该调用工具）")
    ap.add_argument("--neg-file", default="", help="负样本来源（instruction/output 格式的 jsonl）")
    ap.add_argument("--neg-n", type=int, default=200)
    ap.add_argument("--seed", type=int, default=0)
    args = ap.parse_args()

    rng = random.Random(args.seed)
    rows = []
    seen = set()

    # ---- 控制类：规则生成标签 ----
    n_ctrl = args.n
    n_dim = int(n_ctrl * 0.15)
    n_on = (n_ctrl - n_dim) // 2
    n_off = n_ctrl - n_dim - n_on
    for kind, cnt in (("on", n_on), ("off", n_off), ("dim", n_dim)):
        for _ in range(cnt):
            device = weighted(rng, DEVICES)
            # 一半带区域、一半不带（不带 → area=全部）。
            # 区域分布用均匀采样，不要按频次加权 —— 否则模型学到「默认填最高频的那个」。
            with_area = rng.random() < 0.5
            if with_area:
                area = rng.choice([a for a, _ in AREAS if a != "全部"])
            else:
                area = "全部"
            value = None
            if kind == "dim":
                value = f"百分之{rng.choice([10,20,30,40,50,60,70,80,90,100])}"
                u = make_utterance(rng, area, device, kind, value, with_area)
                action = "调节"
            else:
                u = make_utterance(rng, area, device, kind, None, with_area)
                action = "打开" if kind == "on" else "关闭"
            if u in seen:
                continue
            seen.add(u)
            rows.append({
                "messages": [
                    {"role": "system", "content": SYSTEM},
                    {"role": "user", "content": u},
                    {"role": "assistant", "content": make_xml(area, device, action, value)},
                ],
                "tools": TOOLS,
                "source": "tool_control",
            })

    # ---- 负样本：不该调用工具 ----
    if args.neg_file and Path(args.neg_file).exists():
        n_neg = 0
        for line in open(args.neg_file, encoding="utf-8"):
            line = line.strip()
            if not line:
                continue
            d = json.loads(line)
            q = (d.get("instruction") or "").strip()
            a = (d.get("output") or "").strip()
            if not q or not a or q in seen:
                continue
            seen.add(q)
            rows.append({
                "messages": [
                    {"role": "system", "content": SYSTEM},
                    {"role": "user", "content": q},
                    {"role": "assistant", "content": a},
                ],
                "tools": TOOLS,
                "source": "tool_negative",
            })
            n_neg += 1
            if n_neg >= args.neg_n:
                break
        print(f"负样本 {n_neg} 条")

    rng.shuffle(rows)
    Path(args.out).parent.mkdir(parents=True, exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as f:
        for r in rows:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    ctrl = sum(1 for r in rows if r["source"] == "tool_control")
    print(f"已写出 {args.out}：共 {len(rows)} 条（控制 {ctrl} / 负样本 {len(rows)-ctrl}）")
    print("样例：")
    for r in rows[:3]:
        print(f"   user: {r['messages'][1]['content']}")
        print(f"   asst: {r['messages'][2]['content']}")


if __name__ == "__main__":
    main()
