"""用 4B 教师为术语密集语料生成书面稿（数据蒸馏）

用法：
  python gen_clean.py                      # 用默认路径
  SRC=xxx OUT=yyy python gen_clean.py      # 覆盖输入输出
  TEACHER_MODEL=... PROMPT=... python gen_clean.py

默认从 ../data/raw/raw.jsonl 读，写到 ../data/clean/clean.jsonl
"""
import os, sys, json, time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)

TEACHER = os.environ.get(
    "TEACHER_MODEL",
    os.path.expanduser("~/Library/Application Support/DigitalHuman/llm-models/Qwen3.5-4B-4bit"))
PROMPT = os.environ.get("PROMPT", os.path.join(ROOT, "prompts", "teacher_prompt_v4.txt"))
SRC = os.environ.get("SRC", os.path.join(ROOT, "data", "raw", "raw.jsonl"))
OUT = os.environ.get("OUT", os.path.join(ROOT, "data", "clean", "clean.jsonl"))

if not os.path.exists(TEACHER):
    sys.exit(f"教师模型不存在: {TEACHER}\n用 TEACHER_MODEL 环境变量指定路径")
for p, name in ((PROMPT, "prompt"), (SRC, "语料")):
    if not os.path.exists(p):
        sys.exit(f"{name}不存在: {p}")

from mlx_vlm import load, generate
from mlx_vlm.prompt_utils import apply_chat_template
from mlx_vlm.utils import load_config

SYS = open(PROMPT, encoding="utf-8").read()
rows = [json.loads(l) for l in open(SRC, encoding="utf-8") if l.strip()]
print(f"  教师 {os.path.basename(TEACHER)} | 语料 {len(rows)} 段", flush=True)
model, processor = load(TEACHER); cfg = load_config(TEACHER)

os.makedirs(os.path.dirname(OUT), exist_ok=True)
t0 = time.time(); done = 0
with open(OUT, "w", encoding="utf-8") as f:
    for i, r in enumerate(rows, 1):
        raw = r["text"] if "text" in r else r["user"]
        msgs = [{"role": "system", "content": SYS}, {"role": "user", "content": raw}]
        try:
            fmt = apply_chat_template(processor, cfg, msgs, num_images=0,
                                     add_generation_prompt=True, enable_thinking=False)
            out = generate(model, processor, fmt, max_tokens=1200, verbose=False)
            text = (out.text if hasattr(out, "text") else str(out)).strip()
            if not text or len(text) < 20:
                continue
            rec = {"messages": [
                {"role": "system", "content": "你是逐字稿整理助手，把口语转写成书面稿，保留行首[HH:MM]与[说话人N]标签，专业术语原样保留。"},
                {"role": "user", "content": raw},
                {"role": "assistant", "content": text}],
                "meta": {k: r.get(k) for k in ("date", "ts", "density", "n_terms") if r.get(k) is not None}}
            f.write(json.dumps(rec, ensure_ascii=False) + "\n"); f.flush()
            done += 1
            if i % 20 == 0:
                el = time.time() - t0
                print(f"    [{i}/{len(rows)}] {len(raw)}→{len(text)} 字 | 均 {el/i:.1f}s/段", flush=True)
        except Exception as e:
            print(f"    [{i}] 失败 {type(e).__name__}: {str(e)[:60]}", flush=True)
print(f"  ✓ {done}/{len(rows)}，{(time.time()-t0)/60:.1f} 分钟 → {OUT}", flush=True)
