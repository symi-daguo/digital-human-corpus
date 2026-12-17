"""评测：对比 base 与 adapter 在真实语料上的四项指标

指标：
- 改动幅度（目标 20–30%）
- 术语保留率（原文出现的行业术语，输出里还在不在）
- 标签完整度（[HH:MM] 数量比）
- 语气词删除率

用法：
  python evaluate.py --adapter adapter.safetensors --data ../data/clean/train-286.jsonl
  python evaluate.py                      # 只测 base（不传 --adapter）
"""
import os, json, re, argparse, difflib, statistics

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
FILL = ["嗯", "啊", "呃", "那个", "就是说", "然后呢", "反正", "其实", "就是就是", "它是它是"]


def load_terms(path):
    d = json.load(open(path, encoding="utf-8"))
    allt = []
    for k in ("brands_cn", "brands_intl", "protocols", "platforms", "tech_terms"):
        allt += d.get(k, [])
    return sorted(set(allt), key=len, reverse=True)


def score(raw, out, terms):
    sm = difflib.SequenceMatcher(None, raw, out)
    same = sum(b.size for b in sm.get_matching_blocks())
    change = 1 - same / max(len(raw), 1)
    rt = [t for t in terms if t in raw]
    kept = sum(1 for t in rt if t in out)
    term_keep = kept / max(len(rt), 1) if rt else 1.0
    rts = len(re.findall(r'\[\d{2}:\d{2}\]', raw))
    ots = len(re.findall(r'\[\d{2}:\d{2}\]', out))
    ts_ok = ots / max(rts, 1)
    fr = sum(raw.count(f) for f in FILL)
    fo = sum(out.count(f) for f in FILL)
    fill_cut = 1 - fo / max(fr, 1) if fr else 1.0
    return dict(change=change, term_keep=term_keep, ts_ok=ts_ok, fill_cut=fill_cut, n_terms=len(rt))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default=os.environ.get("BASE_MODEL", "Qwen/Qwen3.5-0.8B"),
                    help="base 模型路径或 HF id")
    ap.add_argument("--adapter", default=None, help="MLX adapter；不传则只测 base")
    ap.add_argument("--data", default=os.path.join(ROOT, "data", "clean", "train-286.jsonl"),
                    help="评测数据（messages 格式 jsonl）")
    ap.add_argument("--terms", default=os.path.join(ROOT, "terms", "smarthome_terms.json"))
    ap.add_argument("--n", type=int, default=8, help="评测条数")
    ap.add_argument("--out", default=None, help="结果 json 路径")
    a = ap.parse_args()

    from mlx_vlm import load, generate
    from mlx_vlm.prompt_utils import apply_chat_template
    from mlx_vlm.utils import load_config

    terms = load_terms(a.terms)
    rows = [json.loads(l) for l in open(a.data, encoding="utf-8") if l.strip()][:a.n]
    if not rows:
        raise SystemExit(f"评测数据为空: {a.data}")

    print(f"  base={os.path.basename(a.model)} adapter={os.path.basename(a.adapter) if a.adapter else '无'}", flush=True)
    model, processor = load(a.model, adapter_path=a.adapter)
    cfg = load_config(a.model)
    SYS = "你是逐字稿整理助手，把口语转写成书面稿，保留行首[HH:MM]与[说话人N]标签，专业术语原样保留。"

    res = []
    for i, r in enumerate(rows, 1):
        d = {m["role"]: m["content"] for m in r["messages"]}
        raw = d.get("user", "")
        if not raw:
            continue
        msgs = [{"role": "system", "content": SYS}, {"role": "user", "content": raw}]
        fmt = apply_chat_template(processor, cfg, msgs, num_images=0,
                                 add_generation_prompt=True, enable_thinking=False)
        out = generate(model, processor, fmt, max_tokens=1200, verbose=False)
        text = (out.text if hasattr(out, "text") else str(out)).strip()
        s = score(raw, text, terms)
        res.append(s)
        print(f"    [{i}/{len(rows)}] 改动 {s['change']*100:.0f}% | 术语 {s['term_keep']*100:.0f}% "
              f"({s['n_terms']}个) | 标签 {s['ts_ok']*100:.0f}% | 语气词删 {s['fill_cut']*100:.0f}%", flush=True)

    avg = {k: statistics.mean([r[k] for r in res]) for k in ("change", "term_keep", "ts_ok", "fill_cut")}
    print(f"\n  === 平均 ===")
    print(f"    改动 {avg['change']*100:.1f}% | 术语 {avg['term_keep']*100:.1f}% | "
          f"标签 {avg['ts_ok']*100:.1f}% | 语气词删 {avg['fill_cut']*100:.1f}%")
    if a.out:
        json.dump({"model": a.model, "adapter": a.adapter, "avg": avg, "detail": res},
                  open(a.out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        print(f"  明细 → {a.out}")


if __name__ == "__main__":
    main()
