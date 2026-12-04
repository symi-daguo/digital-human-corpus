#!/usr/bin/env python3
"""对 GGUF（经 llama-server）跑四项指标，口径与 lora/scripts/evaluate.py 保持一致：

- change    改动幅度（相对口语原文的差异率）
- term_keep 术语保留率（原文出现的行业术语，输出里还在不在）
- ts_ok     标签完整度（[HH:MM] 数量比）
- fill_cut  语气词删除率

与既有 evaluate.py 的差别：这里测的是**真正要推给手机的 GGUF 产物**，
走 llama-server + /v1/chat/completions + enable_thinking=false，和手机端链路一致。

用法：
  python3 eval_gguf.py --model out/minicpm5-1b-ft-Q4_K_M.gguf --data data/full/test.jsonl --out out/eval_ft.json
"""
import argparse
import difflib
import os
import pathlib
import json
import re
import subprocess
import time
import urllib.request

FILL = ["嗯", "啊", "呃", "哦", "噢", "唉", "哎", "诶", "那个", "就是说", "然后呢", "反正", "其实", "就是就是", "它是它是"]
REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
DEFAULT_TERMS = str(REPO_ROOT / "lora" / "terms" / "smarthome_terms.json")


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
    rts = len(re.findall(r"\[\d{2}:\d{2}\]", raw))
    ots = len(re.findall(r"\[\d{2}:\d{2}\]", out))
    ts_ok = ots / max(rts, 1)
    fr = sum(raw.count(f) for f in FILL)
    fo = sum(out.count(f) for f in FILL)
    fill_cut = 1 - fo / fr if fr else 1.0
    # 复读退化检测：输出里最长重复片段占比
    return dict(
        change=change, term_keep=term_keep, ts_ok=ts_ok, fill_cut=fill_cut,
        n_terms=len(rt), out_len=len(out), raw_len=len(raw),
    )


def repetition_ratio(text):
    """粗略复读检测：输出里出现 >=4 次的 8 字滑窗比例。"""
    if len(text) < 16:
        return 0.0
    seen = {}
    for i in range(len(text) - 8):
        k = text[i : i + 8]
        seen[k] = seen.get(k, 0) + 1
    if not seen:
        return 0.0
    worst = max(seen.values())
    return worst / max(len(text) - 8, 1)


def start_server(model, port, threads=8):
    p = subprocess.Popen(
        ["/opt/homebrew/bin/llama-server", "-m", model, "--host", "127.0.0.1",
         "--port", str(port), "--jinja", "-c", "4096", "-t", str(threads)],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    for _ in range(120):
        time.sleep(1)
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/health", timeout=3) as r:
                if r.status == 200:
                    # 必须核对服务端加载的确实是目标模型，
                    # 否则会拿别的模型的输出当评测结果（本轮就踩过一次）
                    with urllib.request.urlopen(f"http://127.0.0.1:{port}/props", timeout=5) as rp:
                        props = json.loads(rp.read())
                    loaded = props.get("model_path", "")
                    if os.path.basename(loaded) != os.path.basename(model):
                        p.terminate()
                        raise RuntimeError(f"端口 {port} 上的服务加载的是 {loaded}，不是 {model}")
                    print(f"  已加载模型: {loaded}")
                    return p
        except RuntimeError:
            raise
        except Exception:
            continue
    raise RuntimeError(f"server {port} 启动超时")


def chat(port, messages, max_tokens=512):
    """走 /completion + 手工拼 prompt（2026-12-03 改）。

    与 eval_real_blind.py 同理由：chat 模板会给 assistant 起始追加 think 块，
    而训练时没有 → 分布对不上。详见 eval_real_blind.build_prompt 的说明。
    """
    system = next((m["content"] for m in messages if m["role"] == "system"), "")
    user = next((m["content"] for m in messages if m["role"] == "user"), "")
    body = {"prompt": build_prompt(system, user),
            "n_predict": max_tokens, "temperature": 0.0,
            "stop": ["<|im_end|>"], "cache_prompt": False}
    req = urllib.request.Request(
        f"http://127.0.0.1:{port}/completion",
        data=json.dumps(body).encode(), headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=300) as r:
        d = json.loads(r.read())
    return d.get("content", "") or ""


def build_prompt(system: str, user: str) -> str:
    """MiniCPM5-1B 训练时的 prompt 形态（与 mlx_lm 渲染结果逐字一致）。"""
    return (f"<|im_start|>system\n{system}<|im_end|>\n"
            f"<|im_start|>user\n{user}<|im_end|>\n"
            f"<|im_start|>assistant\n")



def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True)
    ap.add_argument("--data", required=True)
    ap.add_argument("--terms", default=DEFAULT_TERMS)
    ap.add_argument("--n", type=int, default=40)
    ap.add_argument("--port", type=int, default=8930)
    ap.add_argument("--out", required=True)
    a = ap.parse_args()

    terms = load_terms(a.terms)
    rows = [json.loads(l) for l in open(a.data, encoding="utf-8") if l.strip()]
    rows = rows[: a.n]

    srv = start_server(a.model, a.port)
    results = []
    try:
        for i, r in enumerate(rows):
            msgs = r["messages"]
            user = next((m["content"] for m in msgs if m["role"] == "user"), "")
            gold = next((m["content"] for m in msgs if m["role"] == "assistant"), "")
            # ⚠️ 必须只发 [system, user]（2026-12-03 修）：
            # 原来这里发的是整条 msgs（含 assistant 的**教师金标**），
            # 模型看到金标当上一轮回答，直接抄回来 →
            #   base / ft / 金标 三者逐字相同，19/30 条 base 与 ft 完全一致，
            #   change 0.52 / term_keep 0.92 / fill_cut 0.92 全是「抄对了」的假象。
            # 真实能力要用 eval_real_blind.py（只发 system+user）测。
            send = [m for m in msgs if m["role"] in ("system", "user")]
            try:
                out = chat(a.port, send)
            except Exception as e:
                out = ""
            sc = score(user, out, terms)
            sc["rep"] = repetition_ratio(out)
            sc["gold_len"] = len(gold)
            sc["raw_out"] = out[:400]
            sc["raw_in"] = user[:200]
            results.append(sc)
            if (i + 1) % 10 == 0:
                print(f"  {i+1}/{len(rows)}", flush=True)
    finally:
        srv.terminate()

    n = max(len(results), 1)
    avg = {k: sum(r[k] for r in results) / n for k in ("change", "term_keep", "ts_ok", "fill_cut", "rep")}
    payload = {"model": a.model, "n": len(results), "avg": avg, "samples": results}
    with open(a.out, "w", encoding="utf-8") as f:
        json.dump(payload, f, ensure_ascii=False, indent=2)
    print(f"\n模型: {a.model}  样本: {len(results)}")
    print(f"  改动幅度 change    = {avg['change']:.3f}")
    print(f"  术语保留率 term_keep= {avg['term_keep']:.3f}")
    print(f"  标签完整度 ts_ok    = {avg['ts_ok']:.3f}")
    print(f"  语气词删除 fill_cut = {avg['fill_cut']:.3f}")
    print(f"  复读率 rep          = {avg['rep']:.3f}")


if __name__ == "__main__":
    main()
