#!/usr/bin/env python3
"""MiniCPM5-1B 基座 vs 微调版 A/B 对拍。

走的是手机端同一条链路：llama-server + /v1/chat/completions + GGUF 内嵌 jinja 模板
+ chat_template_kwargs.enable_thinking=false。

用法: python3 ab_test.py <base.gguf> <ft.gguf> <out.json>
"""
import json
import os
import subprocess
import sys
import time
import urllib.request

PORT_BASE, PORT_FT = 8901, 8902
LLAMA_SERVER = os.environ.get("LLAMA_SERVER", "/opt/homebrew/bin/llama-server")


def start_server(model, port):
    p = subprocess.Popen(
        [
            LLAMA_SERVER,
            "-m", model,
            "--host", "127.0.0.1",
            "--port", str(port),
            "--jinja",
            "-ngl", "99",
            "-c", "2048",
            "-t", "8",
            "--no-warmup",
        ],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    for _ in range(120):
        time.sleep(1)
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/health", timeout=3) as r:
                if r.status == 200:
                    return p
        except Exception:
            continue
    raise RuntimeError(f"server {port} 启动超时")


def chat(port, messages, tools=None, max_tokens=200):
    body = {
        "messages": messages,
        "max_tokens": max_tokens,
        "temperature": 0.0,
        "chat_template_kwargs": {"enable_thinking": False},
    }
    if tools:
        body["tools"] = tools
    req = urllib.request.Request(
        f"http://127.0.0.1:{port}/v1/chat/completions",
        data=json.dumps(body).encode(),
        headers={"Content-Type": "application/json"},
    )
    t0 = time.time()
    with urllib.request.urlopen(req, timeout=180) as r:
        d = json.loads(r.read())
    txt = d["choices"][0]["message"].get("content") or ""
    return txt, time.time() - t0, d.get("usage", {})


CLEAN_SYS = "你是逐字稿整理助手，把口语转写成书面稿，保留行首[HH:MM]与[说话人N]标签，专业术语原样保留。"

CASES = [
    {
        "name": "清洗·训练集内样本",
        "messages": [
            {"role": "system", "content": CLEAN_SYS},
            {"role": "user", "content": "[16:41] [说话人802] 嗯，那个，中控面板要先接到网关里头，然后这个面板是支持安卓手机去下载的。如果是苹果手机的话，我们要把手机里面的纯净模式给它关闭，就可以下载了。"},
        ],
    },
    {
        "name": "清洗·未见样本（术语同音误写）",
        "messages": [
            {"role": "system", "content": CLEAN_SYS},
            {"role": "user", "content": "[09:12] [说话人77] 那个模块呢，你要用网线接到继电器上面，然后通过那个网关下发给灯带。"},
        ],
    },
    {
        "name": "知识问答·术语定义",
        "messages": [
            {"role": "user", "content": "智能家居行业里的「网关」指什么？产品沟通中怎么用这个词？"},
        ],
    },
]

TOOLS = [
    {
        "type": "function",
        "function": {
            "name": "control_device",
            "description": "控制智能家居设备",
            "parameters": {
                "type": "object",
                "properties": {
                    "area": {"type": "string", "description": "区域"},
                    "device": {"type": "string", "description": "设备"},
                    "action": {"type": "string", "description": "动作"},
                },
                "required": ["area", "device", "action"],
            },
        },
    }
]

TOOL_CASE = {
    "name": "工具调用·路由",
    "messages": [{"role": "user", "content": "把客厅的灯打开"}],
    "tools": TOOLS,
}


def run(port, case):
    try:
        return chat(port, case["messages"], case.get("tools"))
    except Exception as e:
        return f"[ERROR] {type(e).__name__}: {e}", 0.0, {}


def main():
    base_gguf, ft_gguf, out_path = sys.argv[1], sys.argv[2], sys.argv[3]
    sb = start_server(base_gguf, PORT_BASE)
    sf = start_server(ft_gguf, PORT_FT)
    results = []
    try:
        for case in CASES + [TOOL_CASE]:
            bt, bd, bu = run(PORT_BASE, case)
            ft, fd, fu = run(PORT_FT, case)
            results.append(
                {
                    "case": case["name"],
                    "base_output": bt,
                    "ft_output": ft,
                    "base_tokens": bu.get("completion_tokens"),
                    "ft_tokens": fu.get("completion_tokens"),
                    "base_sec": round(bd, 2),
                    "ft_sec": round(fd, 2),
                }
            )
            print(f"\n===== {case['name']} =====")
            print(f"[基座] {bt}")
            print(f"[微调] {ft}")
    finally:
        sb.terminate()
        sf.terminate()
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(results, f, ensure_ascii=False, indent=2)
    print(f"\n结果写入 {out_path}")


if __name__ == "__main__":
    main()
