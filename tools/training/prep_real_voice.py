#!/usr/bin/env python3
"""从服务端真实语料库取真实段，用 4B 教师生成清洗稿，产出 MLX 训练格式。

为什么需要这个脚本（2026-12-03）
------------------------------
现有语料包 `corpus-minicpm5/data/all_train.jsonl` 里的 2382 条清洗样本，
是用 teacher_prompt_v5 蒸馏出来的「相对规整」的口语句。
拿它训出来的 MiniCPM5-1B，在**真机真实口语**上会崩成客服话术
（实测：「[本人] 您好，请将此页面制作一个宣传单页面的视频。」）。

真机口语更碎更乱（大量「你把你你也点…」「那个那个…」）→ 训练分布外。

本脚本补上这一块：**直接从服务端库里捞真实录音段**，让 4B 当老师现场标答案，
形态（标签格式、system prompt、逐段粒度）与手机端调用**逐字对齐**。

用法：
    python3 prep_real_voice.py \
        --db "$HOME/Library/Application Support/DigitalHuman/data/tenants/default/digitalhuman.db" \
        --out "$WORK/data/real_voice.jsonl" \
        --n 2400 --workers 4 --days 45

输出每行：
    {"messages": [{"role":"system",...},{"role":"user",...},{"role":"assistant",...}],
     "source": "real_voice"}

⚠️ 语料含真实对话内容，只落本机，不要入库。
"""
from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import os
import random
import re
import sqlite3
import sys
import time
from multiprocessing import Pool

# 手机端 SYSTEM_PROMPT 的单一事实源：Android 源码。
# 不复制一份到这里 —— 复制就会漂移（清洗规则改了一边另一边不知道）。
DEFAULT_KT_SRC = (
    os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..",
                 "app", "app", "src", "main", "java", "com", "symi",
                 "digitalhuman", "local", "LocalApiServer.kt")
)
DEFAULT_TEACHER = os.path.expanduser(
    "~/Library/Application Support/DigitalHuman/llm-models/Qwen3.5-4B-4bit"
)


def read_system_prompt(src: str) -> str:
    """从 LocalApiServer.kt 提取 SYSTEM_PROMPT（三引号字面量）。"""
    s = open(src, encoding="utf-8").read()
    i = s.index("private val SYSTEM_PROMPT")
    j = s.index('"""', i)
    k = s.index('"""', j + 3)
    return s[j + 3:k]


def load_prompt(src: str, prompt_file: str) -> str:
    """取 teacher 用的 system prompt。

    两种来源（2026-12-03 实测的坑）：
      · 手机端 SYSTEM_PROMPT（默认）—— 与推理一致，但第 8 条「不要改写原意」
        会让 4B teacher 改得很保守（实测改写幅度中位 27.8%）。
        1B 模型学「小改动」比学「改写」容易 → 退化成**复述输入**（盲测崩坏 31%）。
      · teacher_prompt_v5（--prompt-file）—— 要求「口语改书面语」，
        改写幅度中位 50.2%，1B 才学得到真正的改写。
    """
    if prompt_file:
        return open(prompt_file, encoding="utf-8").read().strip()
    return read_system_prompt(src)


# 时间标签格式：与手机端 LocalApiServer.segTime 完全一致（HH:mm, Locale.US）
def seg_time(ms: int) -> str:
    return datetime.datetime.fromtimestamp(ms / 1000).strftime("%H:%M")


def speaker_tag(label: str) -> str:
    """说话人标签：服务端库里是「本人」「乙」「说话人27」，与训练数据同形态。"""
    return (label or "").strip() or "本人"


def fetch_segments(db_path: str, days: int, min_len: int, max_len: int):
    """从服务端库取真实段。只取有文本、说话人已判定、长度适中的。"""
    con = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    try:
        cutoff = (datetime.date.today() - datetime.timedelta(days=days)).isoformat()
        rows = con.execute(
            """
            SELECT date, start_offset_ms, speaker_label, text
            FROM uploaded_segment
            WHERE text != '' AND speaker_label != ''
              AND length(text) BETWEEN ? AND ?
              AND date >= ?
            ORDER BY date DESC, start_offset_ms ASC
            """,
            (min_len, max_len, cutoff),
        ).fetchall()
    finally:
        con.close()
    return rows


def sample_segments(rows, n: int, seed: int):
    """稳定采样：先按天均匀铺开（避免只集中在最近几天），再随机取。"""
    by_day: dict[str, list] = {}
    for r in rows:
        by_day.setdefault(r[0], []).append(r)
    days = sorted(by_day.keys(), reverse=True)
    if not days:
        return []
    picked: list = []
    # 第一轮：每天轮流取，直到取满或所有天取完
    idx = 0
    while len(picked) < n and any(by_day[d] for d in days):
        d = days[idx % len(days)]
        bucket = by_day[d]
        if bucket:
            picked.append(bucket.pop())
        idx += 1
    # 第二轮：剩下的随机补
    rest = [r for d in days for r in by_day[d]]
    random.Random(seed).shuffle(rest)
    picked.extend(rest[: max(0, n - len(picked))])
    random.Random(seed).shuffle(picked)
    return picked


_TAG_RE = re.compile(r"^\s*\[\d{1,2}:\d{2}\]\s*(?:\[[^\]]*\]\s*)?(.*)$", re.S)


def strip_tag(text: str) -> str:
    """剥掉 output 里的 [HH:mm] [说话人N] 前缀 —— 与 teacher 实测行为一致。"""
    return _TAG_RE.sub(r"\1", text or "").strip()


_WORKER = {}


def _init_worker(teacher_path: str, sys_prompt: str):
    os.environ.setdefault("HF_HUB_OFFLINE", "1")
    sys.path.insert(0, os.path.join(os.path.dirname(sys.executable), "..", "lib",
                                    "python%d.%d" % sys.version_info[:2], "site-packages"))
    from mlx_lm import load, generate  # noqa: E402
    model, tok = load(teacher_path)
    _WORKER["model"] = model
    _WORKER["tok"] = tok
    _WORKER["gen"] = generate
    _WORKER["sys"] = sys_prompt


def _run_one(job):
    """给一段真实口语打 teacher 答案。"""
    idx, date, ms, label, text = job
    model, tok, gen = _WORKER["model"], _WORKER["tok"], _WORKER["gen"]
    sysp = _WORKER["sys"]
    tagged = f"[{seg_time(ms)}] [{speaker_tag(label)}] {text.strip()}"
    try:
        prompt = tok.apply_chat_template(
            [{"role": "system", "content": sysp}, {"role": "user", "content": tagged}],
            tokenize=False, add_generation_prompt=True, enable_thinking=False,
        )
        out = gen(model, tok, prompt=prompt, max_tokens=300, verbose=False)
        out = (out or "").strip()
        # teacher 偶尔把标签也吐出来，剥掉
        out = strip_tag(out)
        if not out or len(out) > max(20, len(text) * 3):
            return None
        return {
            "messages": [
                {"role": "system", "content": sysp},
                {"role": "user", "content": tagged},
                {"role": "assistant", "content": out},
            ],
            "source": "real_voice",
            "meta": {"date": date, "seg_ms": ms, "speaker": speaker_tag(label),
                     "chars": len(text), "md5": hashlib.md5(tagged.encode()).hexdigest()},
        }
    except Exception as e:  # 单段失败不该拖垮整批
        print(f"  [warn] seg#{idx} 生成失败: {e}", file=sys.stderr)
        return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", required=True, help="服务端 digitalhuman.db")
    ap.add_argument("--out", required=True)
    ap.add_argument("--teacher", default=DEFAULT_TEACHER)
    ap.add_argument("--kt-src", default=DEFAULT_KT_SRC, help="提取 SYSTEM_PROMPT 的 Android 源文件")
    ap.add_argument("--prompt-file", default="",
                    help="teacher 用的 system prompt 文件（默认取手机端 SYSTEM_PROMPT）。"
                         "要用强改写口径就传 lora/prompts/teacher_prompt_v5.txt")
    ap.add_argument("--n", type=int, default=2400, help="采样段数")
    ap.add_argument("--days", type=int, default=45, help="只看最近多少天")
    ap.add_argument("--min-len", type=int, default=20)
    ap.add_argument("--max-len", type=int, default=400)
    ap.add_argument("--workers", type=int, default=4)
    ap.add_argument("--seed", type=int, default=0)
    args = ap.parse_args()

    if not os.path.exists(args.teacher):
        sys.exit(f"教师模型不存在: {args.teacher}")
    if not os.path.exists(args.db):
        sys.exit(f"语料库不存在: {args.db}")
    sysp = load_prompt(args.kt_src, args.prompt_file)
    src_label = os.path.basename(args.prompt_file) if args.prompt_file else os.path.basename(args.kt_src)
    print(f"system prompt: {len(sysp)} 字符（来源 {src_label}）")

    rows = fetch_segments(args.db, args.days, args.min_len, args.max_len)
    print(f"真实段候选（{args.days} 天内, {args.min_len}~{args.max_len} 字）: {len(rows)}")
    picked = sample_segments(rows, args.n, args.seed)
    print(f"采样: {len(picked)} 段")

    jobs = [(i, r[0], r[1], r[2], r[3]) for i, r in enumerate(picked)]
    t0 = time.time()
    results = []

    # 流式落盘：每 50 条 flush 一次。
    # 为什么不用「跑完一次性写」：4000 段要十几分钟，中途被 kill / 内存压力 /
    # 机器重启都会丢掉全部进度。这个活很贵，不能重来。
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as f:
        with Pool(args.workers, initializer=_init_worker,
                  initargs=(args.teacher, sysp)) as pool:
            for k, r in enumerate(pool.imap_unordered(_run_one, jobs, chunksize=8), 1):
                if r:
                    results.append(r)
                    f.write(json.dumps(r, ensure_ascii=False) + "\n")
                    if len(results) % 50 == 0:
                        f.flush()
                if k % 100 == 0:
                    el = time.time() - t0
                    print(f"  {k}/{len(jobs)}  用时 {el:.0f}s  成功 {len(results)}"
                          f"  预计剩余 {el / max(k, 1) * (len(jobs) - k):.0f}s", flush=True)

    print(f"\n写入 {args.out}: {len(results)} 条，用时 {time.time() - t0:.0f}s")
    if results:
        avg_in = sum(len(r["messages"][1]["content"]) for r in results) / len(results)
        avg_out = sum(len(r["messages"][2]["content"]) for r in results) / len(results)
        print(f"  平均输入 {avg_in:.0f} 字 / 平均输出 {avg_out:.0f} 字")


if __name__ == "__main__":
    main()
