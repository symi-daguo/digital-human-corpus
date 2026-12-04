#!/usr/bin/env python3
"""真机盲测：用**训练集里没有**的真实段评测 GGUF 清洗模型。

为什么需要单独的盲测（2026-12-03）
------------------------------------
`eval_gguf.py` 的四项指标有已知问题：
  · 评测集前 30 条里有 9 条与训练集重叠（数据泄漏）→ 指标偏乐观
  · term_keep / fill_cut 是**比率型**指标，输出短一点也能拿高分
  · 没有「输出崩坏成客服话术」的检测 —— 而这正是 MiniCPM5-1B
    在真机真实口语上最严重的失败形态

本脚本从**手机本机 API** 拉真实段。这些段当天在 LOCAL 模式下没有上传到
服务端库 → 天然不在训练集里 → 是真盲测。

用法：
    # 手机开 adb forward tcp:8089
    python3 eval_real_blind.py --model $WORK/out/minicpm5-1b-ft-Q4_K_M.gguf \
        --base "$HOME/Library/Application Support/DigitalHuman/data/tenants/default/digitalhuman.db" \
        --port 8961 --n 200 --out $WORK/out/blind.json
"""
from __future__ import annotations

import argparse
import collections
import datetime
import hashlib
import json
import os
import re
import sqlite3
import subprocess
import time
import urllib.request

DEFAULT_KT_SRC = (
    os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..",
                 "app", "app", "src", "main", "java", "com", "symi",
                 "digitalhuman", "local", "LocalApiServer.kt")
)

# 客服话术特征：模型「忘记自己在做改写、转而跟用户对话」时的典型开头。
CS_PATTERNS = [
    "您好", "你好，", "请问", "有什么可以帮", "需要我帮", "作为助手",
    "我理解您的", "很高兴", "抱歉", "如果您有",
]
CS_STRONG = ["您好", "请问", "有什么可以帮", "我理解您的", "作为助手"]

# ⚠️ 实测（2026-12-03）发现的**真正失败形态**，比客服话术更常见：
#   模型**复述 SYSTEM_PROMPT 的编号条目**，比如
#     "1. 必须删除重复内容。"
#     "1. 必须使用中文语音识别与语音识别、语法和语义化、语用词法：7. 2. 0."
# 这种输出里**没有**任何客服词 → 客服检测器完全测不出来；
# 而 fill_cut / term_keep 在这种垃圾输出下**依然是 1.000 / 0.960**（漂亮的假象）。
# 所以必须单独检测「复述」与「数字乱码」两种形态。
PROMPT_ECHO_MARKERS = [
    "必须删除", "必须使用", "必须确保", "必须补全", "必须用阿拉伯",
    "必须保留", "必须加", "绝对不要", "不要改写", "不要扩写",
]
NUM_ONLY_RE = re.compile(r"^[\s\d\W]*$")


def is_prompt_echo(out: str) -> bool:
    """输出是不是在复述 SYSTEM_PROMPT 的条目（而不是清洗正文）。"""
    if not out:
        return False
    head = out.strip()[:120]
    # ① 复述了 prompt 里的原句
    if any(m in head for m in PROMPT_ECHO_MARKERS):
        return True
    # ② 以编号条目开头且正文很短（"1. xxx" / "1. 3. 2. 4."）
    if re.match(r"^\s*\d+\s*[.、]\s*\S", head) and len(head) < 60:
        return True
    # ③ 纯数字/标点的乱码
    if NUM_ONLY_RE.match(out.strip()):
        return True
    return False


def is_numeric_garbage(out: str) -> bool:
    """数字占比过高（"王明 8. 7. 2. 1. 5. 3. 4. 6."）。"""
    s = out.strip()
    if not s:
        return False
    digits = sum(1 for c in s if c.isdigit() or c in ". 、")
    return digits / len(s) > 0.45


def read_system_prompt(src: str) -> str:
    s = open(src, encoding="utf-8").read()
    i = s.index("private val SYSTEM_PROMPT")
    j = s.index('"""', i)
    k = s.index('"""', j + 3)
    return s[j + 3:k]


def strip_tag(text: str) -> str:
    return re.sub(r"^\s*\[\d{1,2}:\d{2}\]\s*(?:\[[^\]]*\]\s*)?(.*)$", r"\1",
                  text or "", flags=re.S).strip()


def fill_ratio(raw: str, out: str) -> float:
    """语气词删除率：原文里的口水词有多少在输出里不见了。"""
    FILL = re.compile("呃|啊|那个|就是说|然后呢|这个呢|嗯|哦|噢")
    raw_hits = FILL.findall(raw)
    if not raw_hits:
        return 1.0
    out_c = out
    kept = sum(1 for w in raw_hits if w in out_c)
    return 1.0 - kept / len(raw_hits)


def term_keep_ratio(raw: str, out: str, terms) -> float:
    """术语保留率：原文里的行业术语在输出里还在吗。"""
    present = [t for t in terms if t and t in raw]
    if not present:
        return 1.0
    kept = sum(1 for t in present if t in out)
    return kept / len(present)


def repetition_ratio(text: str, n: int = 8) -> float:
    if len(text) < n * 2:
        return 0.0
    grams = [text[i:i + n] for i in range(len(text) - n + 1)]
    c = collections.Counter(grams)
    return max(c.values()) / max(len(grams), 1)


def load_terms(path: str):
    try:
        d = json.load(open(path, encoding="utf-8"))
    except Exception:
        return []
    out = []
    for k in ("brands_cn", "brands_intl", "protocols", "platforms", "tech_terms"):
        out.extend(d.get(k, []) or [])
    for k, v in (d.get("aliases") or {}).items():
        out.append(k)
        out.extend(v or [])
    return [t for t in out if isinstance(t, str) and len(t) >= 2]


def fetch_phone_segments(port: int, limit: int):
    """从手机本机 API 拉真实段（带鉴权）。"""
    key = ""
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/v1/settings", timeout=8) as r:
            key = json.load(r).get("api_key", "")
    except Exception as e:
        print(f"⚠️ 取 API key 失败（{e}）→ 试无鉴权")
    req = urllib.request.Request(
        f"http://127.0.0.1:{port}/api/v1/segments?limit={limit}",
        headers={"X-API-Key": key} if key else {})
    with urllib.request.urlopen(req, timeout=20) as r:
        d = json.load(r)
    segs = d if isinstance(d, list) else d.get("segments", [])
    out = []
    for s in segs:
        t = (s.get("text") or "").strip()
        if not t:
            continue
        ms = s.get("start_ms") or s.get("startOffsetMs") or 0
        hhmm = datetime.datetime.fromtimestamp(ms / 1000).strftime("%H:%M") if ms else "00:00"
        who = (s.get("speaker") or s.get("speakerLabel") or "本人").strip() or "本人"
        out.append({"id": s.get("id"), "tagged": f"[{hhmm}] [{who}] {t}",
                    "raw": t, "ms": ms, "speaker": who})
    return out


def fetch_service_segments(db_path: str, limit: int):
    """备选：从服务端库取真实段（老数据，可能已在训练集里 → 会标注）。"""
    con = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    try:
        rows = con.execute(
            "SELECT date, start_offset_ms, speaker_label, text FROM uploaded_segment "
            "WHERE text!='' AND speaker_label!='' AND length(text) BETWEEN 20 AND 400 "
            "ORDER BY date DESC LIMIT ?", (limit,)).fetchall()
    finally:
        con.close()
    out = []
    for date, ms, label, text in rows:
        hhmm = datetime.datetime.fromtimestamp(ms / 1000).strftime("%H:%M")
        out.append({"id": None, "tagged": f"[{hhmm}] [{label or '本人'}] {text.strip()}",
                    "raw": text.strip(), "ms": ms, "speaker": label or "本人", "date": date})
    return out


def start_server(model: str, port: int, ctx: int = 16384, threads: int = 8):
    # 端口上已经有实例在跑就直接复用：
    # 盲测经常要跑多轮（base / ft / 改 prompt 再跑），每次重启模型要 10~20 秒，
    # 而且端口被占会让 start_server 直接超时失败。
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/health", timeout=2) as r:
            if r.status == 200:
                print(f"  端口 {port} 已有实例，复用")
                return
    except Exception:
        pass
    exe = "/opt/homebrew/bin/llama-server"
    logf = open(f"/tmp/blind-llama-{port}.log", "w")
    subprocess.Popen([exe, "-m", model, "--host", "127.0.0.1", "--port", str(port),
                       "-t", str(threads), "-c", str(ctx), "--no-warmup", "--jinja"],
                      stdout=logf, stderr=logf)
    for _ in range(60):
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/health", timeout=2) as r:
                if r.status == 200:
                    return
        except Exception:
            time.sleep(1)
    raise RuntimeError("llama-server 启动超时")


RETRIES = 3


def _adb_serial() -> str:
    """选一台设备。**绝不硬编码序列号**（会写进公开仓库）。

    优先 `DH_ADB_SERIAL`；否则自动挑第一台 USB 直连的（排除 `ip:port` 与
    `adb-..._adb-tls-connect._tcp` 这类网络/TLS 设备）。
    """
    env = os.environ.get("DH_ADB_SERIAL", "").strip()
    if env:
        return env
    try:
        out = subprocess.run(["adb", "devices"], capture_output=True,
                             text=True, timeout=15).stdout
    except Exception:
        return ""
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            s = parts[0]
            if ":" in s or s.startswith("adb-"):
                continue          # 网络 / TLS 设备，跳过
            return s
    return ""


def _reforward(port: int) -> bool:
    """adb forward 断了就重建。**必须带 `-s <serial>`**。

    ⚠️ 2026-12-04 踩过：原来写的是裸 `adb forward` + `capture_output=True`。
    机器上挂着多台设备时裸命令直接报 `more than one device/emulator`，
    而错误被 capture 吞掉 → 隧道根本没重建 → 重试三次打的是同一条死隧道，
    等于没加重试。现在显式带 serial，并**检查退出码**，失败要看得见。
    """
    serial = _adb_serial()
    cmd = ["adb"]
    if serial:
        cmd += ["-s", serial]
    cmd += ["forward", f"tcp:{port}", f"tcp:{port}"]
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=15)
    except Exception as e:
        print(f"  [reforward] 执行失败: {e}")
        return False
    if r.returncode != 0:
        print(f"  [reforward] 失败（serial={serial or '未指定'}）: "
              f"{(r.stderr or r.stdout).strip()[:120]}")
        return False
    return True


def chat(port: int, system: str, user: str, maxtok: int = 300,
         min_p: float | None = None, seed: int | None = None):
    """走 /completion + 手工拼 prompt（2026-12-03 改）。

    为什么不用 /v1/chat/completions：
      llama.cpp 的 chat 模板在 assistant 起始处会按 enable_thinking 追加
      「<think>\\n\\n</think>\\n\\n」（MiniCPM5-1B 的模板就是这么写的），
      而 mlx_lm 训练时的 assistant 起始是**光秃秃的** `<|im_start|>assistant\\n`。
      推理多这一段 → 分布对不上 → 输出为空或乱码。
      实测：同一模型 /completion 手工拼 prompt → 正常改写；chat 端点 → 空输出。

    [min_p] 显式传才写进请求体；不传 = 吃 llama.cpp 默认（0.05）。
    2026-12-04 加这个形参是为了做「min_p=0.05 vs 0.0」的 A/B：
    「关掉 min_p」出自 MiniCPM5-15B-A2.5B 的发布说明，**不是我们手机上这个 1B**，
    而我们的复读率本来就是 0 —— 所以必须用同一套盲测跑改前/改后，掉了就回滚。
    """
    body = {"prompt": build_prompt(system, user),
            "n_predict": maxtok, "temperature": 0.2, "repeat_penalty": 1.1,
            "stop": ["<|im_end|>"], "cache_prompt": False}
    if min_p is not None:
        body["min_p"] = min_p
    # ⚠️ A/B 必须固定 seed（2026-12-04）：只设 temperature 时 llama.cpp 每次
    #    用随机种子，两组就同时变了 min_p **和** 种子 —— 差异小的时候无法区分
    #    「min_p 无效」与「种子噪声掩盖了差异」，回滚判据就失效了。
    if seed is not None:
        body["seed"] = seed
    req = urllib.request.Request(f"http://127.0.0.1:{port}/completion",
                                 data=json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json"})
    t0 = time.time()
    # ⚠️ 重试（2026-12-04 补）：adb forward 隧道会在长跑中途断一次（实测 200 段跑到
    # 第 7 段后 Connection refused，随后自愈）。原来没有重试 → 连接错误被静默记成
    # 「空输出」，于是 193 段全变空，看起来像「模型崩了」，实际是隧道抖动。
    # 判据必须分得清「模型没输出」与「根本没连上」，否则回滚判据会被假象误导。
    last = None
    for attempt in range(RETRIES):
        try:
            with urllib.request.urlopen(req, timeout=180) as r:
                d = json.load(r)
            if "error" in d:
                raise RuntimeError(d["error"].get("message", "")[:120])
            return d.get("content", "") or "", time.time() - t0
        except (urllib.error.URLError, ConnectionError, OSError) as e:
            last = e
            if attempt < RETRIES - 1:
                print(f"  [retry {attempt + 1}/{RETRIES - 1}] {type(e).__name__}，"
                      f"重建 adb forward 后重试")
                _reforward(port)
                time.sleep(2)
    raise RuntimeError(f"连不上 :{port}（重试 {RETRIES} 次）: {last}")


def build_prompt(system: str, user: str) -> str:
    """MiniCPM5-1B 的训练/推理 prompt 形态（与 mlx_lm 渲染结果逐字一致）。

    训练序列 = [BOS, "<s>", "<|im_start|>system\\n", …, "<|im_end|>\\n",
                "<|im_start|>user\\n", …, "<|im_end|>\\n", "<|im_start|>assistant\\n"]
    llama.cpp 的 /completion 会对字符串自动补 BOS（模板里的 "<s>" 会被解析成
    added token 130072），所以这里不要自己写 "<s>"，也不要写 think 块。
    """
    return (f"<|im_start|>system\n{system}<|im_end|>\n"
            f"<|im_start|>user\n{user}<|im_end|>\n"
            f"<|im_start|>assistant\n")



def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True)
    ap.add_argument("--source", default="phone", choices=["phone", "service"])
    ap.add_argument("--phone-port", type=int, default=8089)
    ap.add_argument("--db", default=os.path.expanduser(
        "~/Library/Application Support/DigitalHuman/data/tenants/default/digitalhuman.db"))
    ap.add_argument("--terms", default=os.path.join(
        os.path.dirname(os.path.abspath(__file__)), "..", "..",
        "lora", "terms", "smarthome_terms.json"))
    ap.add_argument("--port", type=int, default=8961)
    ap.add_argument("--n", type=int, default=200)
    ap.add_argument("--ctx", type=int, default=16384)
    ap.add_argument("--out", default="")
    ap.add_argument("--no-server", action="store_true", help="端口上已有服务，不自己起")
    ap.add_argument("--min-p", type=float, default=None,
                    help="显式传 min_p（不传 = 吃 llama.cpp 默认 0.05）。"
                         "用于 A/B：0.05 vs 0.0，指标掉了就回滚")
    ap.add_argument("--dump-jsonl", default="",
                    help="把本次取到的段落盘，供 A/B 两组复用（否则两组不是同一批数据）")
    ap.add_argument("--seed", type=int, default=None,
                    help="固定采样种子；A/B 两组必须传同一个，否则无法归因")
    ap.add_argument("--dump-only", action="store_true",
                    help="配合 --dump-jsonl：只落盘不推理")
    ap.add_argument("--fixed-jsonl", default="",
                    help="改从落盘文件读段，不再拉手机 API —— A/B 必须用这个保证同批")
    ap.add_argument("--sys-prompt-file", default="",
                    help="系统提示词文件。训练时用的 prompt 必须与推理时逐字一致；"
                         "不传则沿用手机端 LocalApiServer.kt 里的 SYSTEM_PROMPT")
    args = ap.parse_args()

    if args.sys_prompt_file:
        with open(args.sys_prompt_file, encoding="utf-8") as f:
            sysp = f.read().strip()
        print(f"system prompt 来源: {args.sys_prompt_file}")
    else:
        sysp = read_system_prompt(DEFAULT_KT_SRC)
        print("system prompt 来源: LocalApiServer.kt 的 SYSTEM_PROMPT")
    terms = load_terms(args.terms)
    print(f"system prompt {len(sysp)} 字符 | 术语 {len(terms)} 个")

    if args.fixed_jsonl:
        # ⚠️ A/B 必须喂同一批数据（2026-12-04 立）。
        # 手机 `/api/v1/segments` 走 `recentPage` = `ORDER BY startOffsetMs DESC`
        # （新段在前），而采集循环一直在跑 —— 隔几分钟再跑一次，前 N 段就换了一批。
        # 那样「指标没掉」可能只是数据变了，结论不成立。
        # 所以：先 `--dump-jsonl` 落盘一次，之后两组的 `--fixed-jsonl` 都读它。
        segs = []
        with open(args.fixed_jsonl, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if line:
                    segs.append(json.loads(line))
        print(f"固定盲测集: {len(segs)} 段（来自 {args.fixed_jsonl}）")
    elif args.source == "phone":
        segs = fetch_phone_segments(args.phone_port, args.n)
        print(f"手机盲测集: {len(segs)} 段（当天 LOCAL 模式未上传服务端 → 不在训练集里）")
    else:
        segs = fetch_service_segments(args.db, args.n)
        print(f"服务端语料: {len(segs)} 段（⚠️ 可能已在训练集里，不算盲测）")

    if args.dump_jsonl:
        with open(args.dump_jsonl, "w", encoding="utf-8") as f:
            for s in segs:
                f.write(json.dumps(s, ensure_ascii=False) + "\n")
        print(f"已落盘固定盲测集 → {args.dump_jsonl}（{len(segs)} 段）")

    if args.dump_only:
        print("--dump-only：只落盘，不跑推理。")
        return

    if not args.no_server:
        print(f"启动 llama-server :{args.port} -c {args.ctx}")
        start_server(args.model, args.port, args.ctx)

    rows = []
    t0 = time.time()
    for i, s in enumerate(segs, 1):
        try:
            out, dt = chat(args.port, sysp, s["tagged"],
                            min_p=args.min_p, seed=args.seed)
        except Exception as e:
            out, dt = "", 0.0
            print(f"  [err] {e}")
        rows.append({
            "id": s["id"], "tagged": s["tagged"], "out": out,
            "fill": fill_ratio(s["raw"], out),
            "term": term_keep_ratio(s["raw"], out, terms),
            "rep": repetition_ratio(out),
            "cs": any(p in out for p in CS_PATTERNS),
            "cs_strong": any(p in out for p in CS_STRONG),
            "echo": is_prompt_echo(out),
            "garbage": is_numeric_garbage(out),
            "len_ratio": len(out) / max(len(s["raw"]), 1),
        })
        if i % 25 == 0:
            print(f"  {i}/{len(segs)}  {time.time()-t0:.0f}s", flush=True)

    n = len(rows)
    ok = [r for r in rows if r["out"]]
    print(f"\n═══ 盲测结果（{n} 段，用时 {time.time()-t0:.0f}s）═══")
    print(f"  有输出: {len(ok)}/{n}")
    if ok:
        print(f"  语气词删除率 fill_cut : {sum(r['fill'] for r in ok)/len(ok):.3f}")
        print(f"  术语保留率 term_keep  : {sum(r['term'] for r in ok)/len(ok):.3f}")
        print(f"  复读率 rep            : {sum(r['rep'] for r in ok)/len(ok):.4f}")
        print(f"  输出/输入长度比       : {sum(r['len_ratio'] for r in ok)/len(ok):.3f}")
        cs = sum(1 for r in ok if r["cs"])
        css = sum(1 for r in ok if r["cs_strong"])
        echo = sum(1 for r in ok if r["echo"])
        garb = sum(1 for r in ok if r["garbage"])
        broken = sum(1 for r in ok if r["echo"] or r["garbage"] or r["cs_strong"])
        print(f"  客服话术特征命中     : {cs}/{len(ok)} ({cs*100//max(len(ok),1)}%)")
        print(f"    其中强特征          : {css}/{len(ok)}")
        print(f"  ⚠️ 复述 prompt 条目   : {echo}/{len(ok)} ({echo*100//max(len(ok),1)}%)")
        print(f"  ⚠️ 数字乱码           : {garb}/{len(ok)} ({garb*100//max(len(ok),1)}%)")
        print(f"  ══ 崩坏合计           : {broken}/{len(ok)} ({broken*100//max(len(ok),1)}%)")
        print()
        if broken == 0:
            print("  ✅ 判据通过：无客服话术、无复述、无数字乱码")
        else:
            print("  ❌ 判据不通过：模型在真机真实口语上崩了")
        print("\n  最差 5 条：")
        for r in sorted(ok, key=lambda x: (not (x["echo"] or x["garbage"] or x["cs_strong"]),
                                            -x["fill"]))[:5]:
            tag = "【崩坏】" if (r["echo"] or r["garbage"] or r["cs_strong"]) else "【正常】"
            print(f"    {tag} in : {r['tagged'][:96]}")
            print(f"           out: {r['out'][:96]}")
    if args.out:
        os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
        json.dump(rows, open(args.out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        print(f"\n明细写入 {args.out}")
    return broken if ok else n


if __name__ == "__main__":
    main()
