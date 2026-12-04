#!/usr/bin/env python3
"""合并训练数据、统一形态、按内容哈希去重与切分。

要解决的三个问题（2026-12-03）
------------------------------
1. **形态不统一**
   现有 2382 条清洗样本的 system 是 50 字的 CLEAN_SYS，而手机端实际用的是
   316 字的 SYSTEM_PROMPT；且现有样本的 assistant **带** `[HH:MM] [说话人N]`
   前缀，而 4B 教师实测输出**不带**。
   → 模型会学成「随机保留/去掉标签」。这里统一成：
     system = 手机端 SYSTEM_PROMPT（从 Android 源码取，单一事实源）
     user   = `[HH:mm] [说话人N] 原文`
     assistant = 清洗正文（**不带**标签 —— 日报层 reportLine() 会重新拼）

2. **数据泄漏**
   原来的切分是随机切（train 2428 / valid 134 / test 136），
   同一段口语的不同改写变体会跨集 → 实测 test 前 30 条里有 9 条在 train 里
   （泄漏率 30%），指标因此偏乐观。
   → 这里按 **user 内容的 md5 哈希分桶**，同段所有变体必进同一个集。

3. **真实口语缺失**
   现有数据全是 teacher 蒸馏的规整句，真机真实口语 OOD 严重
   （训出来的模型在真机上崩成客服话术）。
   → 由 prep_real_voice.py 产出的 real_voice.jsonl 补进来。

用法：
    python3 build_dataset.py \
        --existing $WORK/data/phone_full.jsonl \
        --real     $WORK/data/real_voice.jsonl \
        --outdir   $WORK/data/full2 \
        --val-ratio 0.05 --test-ratio 0.05
"""
from __future__ import annotations

import argparse
import collections
import difflib
import hashlib
import json
import os
import re
import sys

DEFAULT_KT_SRC = (
    os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..",
                 "app", "app", "src", "main", "java", "com", "symi",
                 "digitalhuman", "local", "LocalApiServer.kt")
)

# 只训「清洗」这一模态。terms_* / knowledge 类是问答模态，混进来会污染清洗行为。
CLEAN_SOURCES = {"v10_voice_clean", "v10_train", "voice_clean"}

_TAG_RE = re.compile(r"^\s*\[\d{1,2}:\d{2}\]\s*(?:\[[^\]]*\]\s*)?(.*)$", re.S)


def read_system_prompt(src: str) -> str:
    s = open(src, encoding="utf-8").read()
    i = s.index("private val SYSTEM_PROMPT")
    j = s.index('"""', i)
    k = s.index('"""', j + 3)
    return s[j + 3:k]


def strip_tag(text: str) -> str:
    return _TAG_RE.sub(r"\1", text or "").strip()


def bucket(md5_hex: str, nbuckets: int = 100) -> int:
    """内容哈希分桶：同一段的所有变体落到同一个桶 → 切分后不跨集。"""
    return int(md5_hex[:8], 16) % nbuckets


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--existing", required=True, help="prep_mlx_data.py 产出的 phone_full.jsonl")
    # ⚠️ action="append" 的默认值必须是 None/[]：给 "" 时 argparse 会试图对字符串
    #    做 append，直接抛 `AttributeError: 'str' object has no attribute 'append'`。
    #    （2026-12-03 实测踩到：改完没实跑，链路第 2 步整条炸掉。）
    ap.add_argument("--real", default=None, action="append",
                    help="prep_real_voice.py 产出的 real_voice.jsonl（可多次传，合并）")
    ap.add_argument("--sys-prompt-file", default="",
                    help="训练用 system prompt 文件（默认取手机端 SYSTEM_PROMPT）。"
                         "强改写口径传 lora/prompts/clean_strong_v1.txt")
    ap.add_argument("--outdir", required=True)
    ap.add_argument("--kt-src", default=DEFAULT_KT_SRC)
    ap.add_argument("--val-ratio", type=float, default=0.05)
    ap.add_argument("--test-ratio", type=float, default=0.05)
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--max-tokens", type=int, default=1024,
                    help="超过这个 token 数的样本直接丢弃（训练 seq len 的上限）。"
                         "⚠️ 不丢会 NaN：序列被截断时 assistant 段可能被整段切掉，"
                         "标签全被 mask → loss=0/0=NaN → 权重全变 NaN（2026-12-03 实测第 280 步炸）")
    ap.add_argument("--tokenizer", default=os.environ.get(
        "DH_TOKENIZER", os.path.expanduser("~/models/MiniCPM5-1B-mlx")),
        help="算真实渲染长度的 tokenizer（与训练同一个）；"
             "也可用环境变量 DH_TOKENIZER 指定")
    args = ap.parse_args()

    if args.sys_prompt_file:
        sysp = open(args.sys_prompt_file, encoding="utf-8").read().strip()
        print(f"system prompt（来自 {os.path.basename(args.sys_prompt_file)}）: {len(sysp)} 字符")
    else:
        sysp = read_system_prompt(args.kt_src)
        print(f"system prompt（来自 Android 源码）: {len(sysp)} 字符")

    rows = []
    stats = collections.Counter()

    # ---- 1. 现有 teacher 蒸馏数据：只取清洗类，统一形态 ----
    if os.path.exists(args.existing):
        for line in open(args.existing, encoding="utf-8"):
            line = line.strip()
            if not line:
                continue
            rec = json.loads(line)
            src = rec.get("source", "?")
            if src not in CLEAN_SOURCES:
                stats["skip_" + src] += 1
                continue
            msgs = rec.get("messages") or []
            u = next((m["content"] for m in msgs if m["role"] == "user"), "")
            a = next((m["content"] for m in msgs if m["role"] == "assistant"), "")
            if not u or not a:
                stats["skip_empty"] += 1
                continue
            a = strip_tag(a)  # 剥掉 assistant 的标签前缀（与 4B 教师实测行为一致）
            if not a:
                stats["skip_empty_after_strip"] += 1
                continue
            rows.append({
                "messages": [
                    {"role": "system", "content": sysp},
                    {"role": "user", "content": u.strip()},
                    {"role": "assistant", "content": a},
                ],
                "source": src,
            })
            stats["kept_" + src] += 1

    # ---- 2. 真实语料（prep_real_voice.py 产出，已是新形态）----
    for rp in (args.real or []):
        if not os.path.exists(rp):
            print(f"⚠️ 真实语料文件不存在，跳过: {rp}")
            continue
        n0 = len(rows)
        for line in open(rp, encoding="utf-8"):
            line = line.strip()
            if not line:
                continue
            rec = json.loads(line)
            # ⚠️ 多域（2026-12-03）：带 tools 的记录是「对话域」，
            #    它有自己的 system prompt（智能家居管家 + 工具协议），
            #    覆盖成清洗 prompt 会把工具协议弄丢 → 训练/推理对不上。
            #    这类记录保留自己的 system 与 tools 字段。
            if rec.get("tools"):
                if rec["messages"][0]["role"] != "system":
                    rec["messages"].insert(0, {"role": "system", "content": sysp})
            else:
                # 真实语料的 system 是生成时用的那个 prompt；
                # 统一覆盖成训练用的 sysp（推理与训练必须同一份 prompt）。
                rec["messages"][0]["content"] = sysp
            rows.append(rec)
        stats[f"kept_real_{os.path.basename(rp)}"] += len(rows) - n0

    print("\n来源统计：")
    for k, v in sorted(stats.items()):
        print(f"  {v:6d}  {k}")

    # ---- 3. 去重（按 user 内容 md5，跨所有来源）----
    #
    # ⚠️ 关键细节（2026-12-03 实测踩到）：同一段真实录音可能被**两个 teacher 版本**
    # 标过答案（不同 prompt → 不同改写幅度），它们的 user 完全相同 → md5 相同。
    # 朴素去重会**只留下先遇到的那个** —— 强改写版（幅度 58%）被 28% 那版挤掉，
    # 训练等于白跑（模型照样学成复述）。
    # 所以这里不丢数据，而是**保留改写幅度更大的那个版本**。
    def rewrite_ratio(u: str, a: str) -> float:
        u2, a2 = strip_tag(u), strip_tag(a)
        if not u2:
            return 0.0
        return 1.0 - difflib.SequenceMatcher(None, u2, a2).ratio()

    by_user: dict[str, dict] = {}
    for r in rows:
        # 分域去重（2026-12-03）：同一句 user 在「清洗域」和「对话域」是**不同任务**，
        #   共用同一个 md5 会互相覆盖（对话域样本被清洗域的高改写版本挤掉）。
        #   所以去重键加上 system prompt。
        u = r["messages"][1]["content"].strip()
        dom = r["messages"][0].get("content", "")[:40]
        h = hashlib.md5((u + "\x00" + dom).encode()).hexdigest()
        cur = by_user.get(h)
        if cur is None:
            by_user[h] = r
        elif rewrite_ratio(r["messages"][1]["content"], r["messages"][2]["content"]) > \
                rewrite_ratio(cur["messages"][1]["content"], cur["messages"][2]["content"]):
            by_user[h] = r
    dedup = list(by_user.values())
    dup = len(rows) - len(dedup)
    for r in dedup:
        r["md5"] = hashlib.md5(r["messages"][1]["content"].strip().encode()).hexdigest()
    print(f"\n去重: {len(rows)} → {len(dedup)}（去掉 {dup} 条重复；"
          f"同一段有多个 teacher 版本时保留改写幅度更大的）")
    # 去重后的改写幅度分布 —— 这是判断 1B 能不能学会改写的关键指标。
    # ⚠️ 只统计「清洗域」：对话域（工具调用/知识问答）不是改写任务，幅度指标对它无意义。
    clean_rows = [r for r in dedup if r["messages"][0].get("content") == sysp]
    ratios = sorted(rewrite_ratio(r["messages"][1]["content"], r["messages"][2]["content"])
                    for r in clean_rows)
    print(f"\n清洗域 {len(clean_rows)} 条｜对话域 {len(dedup)-len(clean_rows)} 条")
    if ratios:
        print(f"  清洗域去重后改写幅度：中位 {ratios[len(ratios)//2]*100:.1f}%  "
              f"p10 {ratios[len(ratios)//10]*100:.1f}%  "
              f"最大 {ratios[-1]*100:.1f}%")
        if ratios[len(ratios) // 2] < 0.40:
            print("  ⚠️ 中位改写幅度低于 40%：1B 大概率会退化成复述输入，"
                  "换用 lora/prompts/clean_strong_v1.txt 作教师 prompt")

    # ---- 3.5 超长样本过滤（防 NaN，2026-12-03）----
    # 用**真实渲染**算长度（含 chat 模板与 tools 块），与训练时 mlx_lm 的口径一致。
    if args.max_tokens > 0:
        from transformers import AutoTokenizer
        _tok = AutoTokenizer.from_pretrained(args.tokenizer)
        keep, dropped = [], []
        for r in dedup:
            try:
                s = _tok.apply_chat_template(r["messages"], tools=r.get("tools"),
                                             tokenize=False)
                if not isinstance(s, str):
                    raise TypeError(f"apply_chat_template 返回 {type(s)}")
                n = len(_tok(s, add_special_tokens=False)["input_ids"])
            except Exception as _e:
                n = 0
                stats["len_err"] += 1
                if stats["len_err"] <= 3:
                    print(f"   ⚠️ 长度计算失败({type(_e).__name__}: {str(_e)[:80]}) src={r.get('source')}")
            if n > args.max_tokens:
                dropped.append((n, r.get("source", "?")))
            else:
                keep.append(r)
        if dropped:
            by_src = collections.Counter(s for _, s in dropped)
            mx = max(n for n, _ in dropped)
            print(f"\n超长过滤（>{args.max_tokens} token）: 丢弃 {len(dropped)} 条 {dict(by_src)}"
                  f"｜最长 {mx} token（截断会把标签整段 mask → loss=NaN）")
        dedup = keep

    # ---- 4. 按哈希分桶切分（同段变体不跨集）----
    nb = 100
    lo_val = int(nb * args.val_ratio)
    lo_test = int(nb * (args.val_ratio + args.test_ratio))
    splits = {"train": [], "valid": [], "test": []}
    for r in dedup:
        b = bucket(r["md5"], nb)
        if b < lo_val:
            splits["valid"].append(r)
        elif b < lo_test:
            splits["test"].append(r)
        else:
            splits["train"].append(r)

    # ---- 5. 泄漏自检：任一段的 md5 不应同时出现在 train 和 test/valid ----
    tr = {r["md5"] for r in splits["train"]}
    va = {r["md5"] for r in splits["valid"]}
    te = {r["md5"] for r in splits["test"]}
    leak = len((tr & va) | (tr & te) | (va & te))
    print(f"\n切分（哈希分桶）: train {len(splits['train'])} / valid {len(splits['valid'])} "
          f"/ test {len(splits['test'])}")
    print(f"跨集重叠 md5 数: {leak}  {'✅ 无泄漏' if leak == 0 else '❌ 仍有泄漏'}")

    # ---- 6. 写盘 ----
    os.makedirs(args.outdir, exist_ok=True)
    for name, rs in splits.items():
        p = os.path.join(args.outdir, f"{name}.jsonl")
        with open(p, "w", encoding="utf-8") as f:
            for r in rs:
                f.write(json.dumps(r, ensure_ascii=False) + "\n")
        print(f"  {p}: {len(rs)} 条")

    # ---- 7. 形态自检（分域）----
    bad = 0
    n_clean = 0
    n_chat = 0
    n_untagged = 0
    tool_ok = 0
    tool_n = 0
    for r in splits["train"][:800]:
        m = r["messages"]
        if r.get("tools"):
            # 对话域：必须有 system + tools + 恰好 3 条消息
            n_chat += 1
            if len(m) != 3 or m[0]["role"] != "system":
                bad += 1
            if not r.get("tools"):
                bad += 1
            else:
                tool_n += 1
                if m[2]["content"].lstrip().startswith("<function") or \
                        (m[1]["content"] and not m[2]["content"].lstrip().startswith("<function")):
                    tool_ok += 1
            continue
        # 清洗域：assistant 不带标签是硬要求；user 带标签是「App 的实际形态」，
        # 但 teacher 蒸馏语料里有 2383 条是无标签的（合法数据：教模型兼容无标签输入），
        # 所以只统计提示，不判失败。
        n_clean += 1
        if m[0]["content"] != sysp:
            bad += 1
        if not m[1]["content"].lstrip().startswith("["):
            n_untagged += 1
        if m[2]["content"].lstrip().startswith("["):
            bad += 1
    print(f"\n形态自检（前 800 条: 清洗域 {n_clean} / 对话域 {n_chat}）: "
          f"{'✅' if bad == 0 else f'❌ {bad} 处不符'}")
    if tool_n:
        print(f"  工具调用样本格式自洽: {tool_ok}/{tool_n}")
    if n_untagged:
        print(f"  ℹ️ 清洗域 user 无标签样本 {n_untagged} 条（合法：兼容无标签输入）")

    # ---- 8. 来源分布 ----
    print("\n各集来源分布：")
    for name, rs in splits.items():
        c = collections.Counter(r.get("source", "?") for r in rs)
        print(f"  {name}: " + ", ".join(f"{k}={v}" for k, v in c.most_common()))


if __name__ == "__main__":
    main()
