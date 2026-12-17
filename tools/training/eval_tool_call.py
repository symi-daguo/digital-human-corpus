#!/usr/bin/env python3
"""HA 工具调用评测（2026-12-03）。

判据（对齐手机端生产协议）：
  · 走 `/v1/chat/completions` + tools（对话域就是这条链路，llama.cpp 渲染 tools 块）
  · 控制样本：必须出 `<function name="control_device">`，且 area/device/action 全对
  · 负样本：**必须不出** function 调用（否则模型会乱调设备）

⚠️ 为什么不能用四项指标（change/term_keep/…）：
  那些测的是「文本改写」，工具调用是**结构**任务——
  抄一遍金标也能拿满分（2026-12-03 已经在评测脚本上踩过这个坑：金标泄题）。
"""
from __future__ import annotations

import argparse
import json
import os
import re
import time
import urllib.request

_FUNC_RE = re.compile(r"<function\s+name=\"([^\"]+)\"\s*>(.*?)</function>", re.S)
_PARAM_RE = re.compile(r"<param\s+name=\"([^\"]+)\"\s*>(.*?)</param>", re.S)


def post(url, body, timeout=180):
    req = urllib.request.Request(url, data=json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read())


def parse_call(text: str):
    """解析 XML 工具调用 → (函数名, {参数: 值})；没有就返回 (None, {})。"""
    m = _FUNC_RE.search(text or "")
    if not m:
        return None, {}
    params = {k: v.strip() for k, v in _PARAM_RE.findall(m.group(2))}
    return m.group(1), params


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True)
    ap.add_argument("--data", required=True, help="带 tools 的样本 jsonl")
    ap.add_argument("--port", type=int, default=1239)
    ap.add_argument("--n", type=int, default=200)
    ap.add_argument("--out", default="")
    ap.add_argument("--base-url", default="")
    ap.add_argument("--protocol", default="chat", choices=["chat", "completion"],
                    help="chat= /v1/chat/completions（手机生产链路）；"
                         "completion= /completion + 手工拼 prompt（Mac 那版 llama.cpp 的 "
                         "chat 端点会空输出，只能走这条）")
    ap.add_argument("--tokenizer", default=os.environ.get(
        "DH_TOKENIZER", os.path.expanduser("~/models/MiniCPM5-1B-mlx")),
        help="protocol=completion 时用它渲染 prompt（渲染结果与手机 llama.cpp 逐字一致）；"
             "也可用环境变量 DH_TOKENIZER 指定")
    args = ap.parse_args()

    base = args.base_url or f"http://127.0.0.1:{args.port}"
    rows = [json.loads(l) for l in open(args.data, encoding="utf-8") if l.strip()][: args.n]

    tok = None
    if args.protocol == "completion":
        from transformers import AutoTokenizer
        tok = AutoTokenizer.from_pretrained(args.tokenizer)

    ctrl = [r for r in rows if _FUNC_RE.search(r["messages"][2]["content"])]
    neg = [r for r in rows if not _FUNC_RE.search(r["messages"][2]["content"])]
    # 数据里控制/负样本混着，按 source 分开各测各的（抽样上限各自算）
    pool = (ctrl + neg)[: args.n]

    n_ok = n_bad = n_nocall = n_falsecall = 0
    detail = []
    t0 = time.time()
    for i, r in enumerate(pool, 1):
        msgs = r["messages"]
        # ⚠️ 只发 [system, user]：把含 assistant（金标）的整条 messages 发过去，
        #    模型会续写金标 —— 那是泄题，不是能力（eval_gguf.py 上踩过一次）。
        send_msgs = [m for m in msgs if m["role"] in ("system", "user")]
        if args.protocol == "chat":
            body = {"messages": send_msgs, "tools": r.get("tools", []),
                    "max_tokens": 200, "temperature": 0.0,
                    # 必须传 null：llama.cpp 默认按 enable_thinking=false 渲染，
                    # 会给 assistant 起始追加 <think>\n\n</think>\n\n；
                    # 而训练时（mlx_lm 渲染）没有这一段 → prompt 不一致 → 输出为空。
                    "chat_template_kwargs": {"enable_thinking": None}}
            url = f"{base}/v1/chat/completions"
        else:
            # 手工拼 prompt：用与训练同一个渲染器，ensure 不多 think 块
            prompt = tok.apply_chat_template(send_msgs, tools=r.get("tools", []),
                                             tokenize=False, add_generation_prompt=True)
            body = {"prompt": prompt, "n_predict": 200, "temperature": 0.0,
                    "stop": ["<|im_end|>"], "cache_prompt": False}
            url = f"{base}/completion"
        try:
            d = post(url, body)
            if args.protocol == "chat":
                out = d["choices"][0]["message"].get("content") or ""
            else:
                out = d.get("content") or ""
        except Exception as e:
            out = f"[ERROR] {type(e).__name__}: {e}"
        fn, params = parse_call(out)
        gold_fn, gold_params = parse_call(msgs[2]["content"])
        is_neg = not _FUNC_RE.search(msgs[2]["content"])
        if is_neg:
            ok = fn is None
            if ok:
                n_ok += 1
                why = "正确不调用"
            else:
                n_falsecall += 1
                n_bad += 1
                why = f"误调工具({fn})"
        else:
            if fn is None:
                n_nocall += 1
                n_bad += 1
                ok = False
                why = "没出工具调用"
            else:
                wrong = [k for k in ("area", "device", "action")
                         if params.get(k) != gold_params.get(k)]
                if not wrong:
                    n_ok += 1
                    ok = True
                    why = "字段全对"
                else:
                    n_bad += 1
                    ok = False
                    why = "字段错:" + ",".join(
                        f"{k}({params.get(k)}≠{gold_params.get(k)})" for k in wrong)
        detail.append({"user": msgs[1]["content"], "out": out[:300], "ok": ok, "why": why})
        if i % 20 == 0:
            print(f"  {i}/{len(pool)}  {time.time()-t0:.0f}s", flush=True)

    n = len(pool)
    print(f"\n═══ 工具调用评测（{n} 条：控制 {len(ctrl)} / 负样本 {len(neg)}）═══")
    print(f"  正确率        : {n_ok}/{n} = {n_ok/max(n,1)*100:.1f}%")
    print(f"  没出调用      : {n_nocall}")
    print(f"  误调工具      : {n_falsecall}")
    print(f"  用时          : {time.time()-t0:.0f}s（均 {(time.time()-t0)/max(n,1):.2f}s/条）")
    bad = [d for d in detail if not d["ok"]][:8]
    if bad:
        print("\n  错的样例：")
        for d in bad:
            print(f"   ✗ {d['user'][:44]}  {d['why']}")
            print(f"     out: {d['out'][:120]}")
    if args.out:
        json.dump({"ok": n_ok, "total": n, "detail": detail},
                  open(args.out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        print(f"\n明细写入 {args.out}")


if __name__ == "__main__":
    main()
