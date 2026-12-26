#!/usr/bin/env python3
"""Qwen3-ASR-0.6B 端侧候选验证（Mac 实测）。

背景：2026-12-20 调研认为 Qwen3-ASR-0.6B（Apache-2.0，30 语种 + 22 中文方言，
官方 SFT 脚本，prompt 可注入热词）是 SenseVoice 的升级候选。本脚本用真实
门店录音做同条件 A/B：

  1. SenseVoice int8（现役，手机/Mac 同模型）
  2. Fun-ASR-Nano int8（带行业热词，作强参照，不当作 ground truth）
  3. Qwen3-ASR-0.6B（无 prompt / 带行业词 prompt 两组）

指标：
  - RTF（转写耗时 / 音频时长）
  - 空输出段数
  - 与参照模型 CER（字符错误率；没有人工标注时的相对口径）
  - 行业词命中次数、相对 Fun-ASR 输出中术语的保留率

隐私：报告只落盘聚合指标 + 脱敏片段（编号哈希、文本过 app.redact 并遮数字），
不写原始转写全文。

用法：
  python3 server/tools/asr_qwen3_bench.py --limit 40 --out /tmp/dh-asr-qwen3.json
  # 需要 sherpa_onnx 2.0.4（可 --sherpa-path 指向安装目录）
"""
from __future__ import annotations

import argparse
import glob
import hashlib
import json
import os
import re
import sqlite3
import sys
import time
import wave
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "server"))

RUNTIME = Path.home() / "Library/Application Support/DigitalHuman"
AUDIO_ROOT = RUNTIME / "data/tenants/default/audio"
DB_PATH = RUNTIME / "data/tenants/default/digitalhuman.db"
MODELS = RUNTIME / "models"


def read_wav(path: Path) -> tuple[np.ndarray, int]:
    with wave.open(str(path)) as f:
        sr = f.getframerate()
        ch = f.getnchannels()
        raw = f.readframes(f.getnframes())
    x = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
    if ch > 1:
        x = x.reshape(-1, ch).mean(axis=1)
    return x, sr


def load_terms(path: Path) -> list[str]:
    """行业词表。`A=B` 是纠错映射（奥维码=二维码），不是热词：只用于统计口径，
    喂给 ASR prompt 会把「A=B」当输出格式学走（2026-12-20 实测 112 词整表泄漏）。"""
    out: list[str] = []
    for line in path.read_text(encoding="utf-8").splitlines():
        s = line.strip()
        if s and not s.startswith("#") and "=" not in s:
            out.append(s)
    return sorted(set(out), key=len, reverse=True)


# 实测短表：太长会触发模型复述词表（与 Typhoon 的 10 词 vs 500 词实验一致）
HOT_TERMS = [
    "KNX", "RS485", "Matter", "HomeKit", "MQTT", "Zigbee", "Z-Wave",
    "Mesh", "网关", "中控屏", "调光", "窗帘电机", "智能家居",
    "华为智慧生活", "米家", "Home Assistant", "Node-RED",
]


def build_hot_prompt(terms: list[str], extra: str | None = None) -> tuple[str, str]:
    if extra:
        picked = [x.strip() for x in extra.split(",") if x.strip()]
    else:
        avail = set(terms)
        picked = [t for t in HOT_TERMS if t in avail] or terms[:16]
    return "Vocabulary: " + ", ".join(picked), " ".join(picked)


_NORM_RE = re.compile(r"[^0-9a-z\u4e00-\u9fff]+", re.I)


def norm(s: str) -> str:
    return _NORM_RE.sub("", s or "").lower()


def edit_distance(a: str, b: str) -> int:
    if a == b:
        return 0
    if not a:
        return len(b)
    if not b:
        return len(a)
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        cur = [i]
        for j, cb in enumerate(b, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (ca != cb)))
        prev = cur
    return prev[-1]


def cer(hyp: str, ref: str) -> float:
    h, r = norm(hyp), norm(ref)
    if not r:
        return 0.0 if not h else 1.0
    return edit_distance(h, r) / len(r)


def term_hits(text: str, terms: list[str]) -> dict[str, int]:
    res: dict[str, int] = {}
    for t in terms:
        if t and t in text:
            res[t] = text.count(t)
    return res


def mask_text(text: str, terms: set[str]) -> str:
    """出口脱敏：redact 规则 + 数字串遮盖（保留词表里的型号如 RS485 不动）。"""
    from app.redact import redact

    t, _ = redact(text or "")
    # 数字整段遮掉，避免门牌/价格/手机号残余；行业词里的数字保留
    def repl(m: re.Match) -> str:
        core = m.group(0)
        if core in terms:
            return core
        return "*" * len(core)

    return re.sub(r"\d{2,}", repl, t)


class QwenEngine:
    def __init__(self, model_dir: Path, threads: int = 8):
        import torch
        from transformers import AutoProcessor, Qwen3ASRForConditionalGeneration

        torch.set_num_threads(threads)
        self.torch = torch
        self.proc = AutoProcessor.from_pretrained(str(model_dir))
        self.model = Qwen3ASRForConditionalGeneration.from_pretrained(
            str(model_dir), dtype=torch.bfloat16
        ).eval()
        self.pad = self.proc.tokenizer.pad_token_id or 0

    def transcribe(self, x: np.ndarray, sr: int, prompt: str | None) -> tuple[str, float]:
        torch = self.torch
        inp = self.proc.apply_transcription_request(
            audio=x, language="Chinese", prompt=prompt, sampling_rate=sr
        )
        inp = {
            k: (v.to(torch.bfloat16) if torch.is_tensor(v) and v.is_floating_point() else v)
            for k, v in inp.items()
        }
        n_in = int(inp["input_ids"].shape[1])
        dur = len(x) / float(sr)
        max_new = max(64, int(dur * 8) + 32)
        t0 = time.time()
        with torch.inference_mode():
            out = self.model.generate(**inp, max_new_tokens=max_new, do_sample=False)
        dt = time.time() - t0
        txt = self.proc.batch_decode(out[:, n_in:], skip_special_tokens=True)[0].strip()
        if "<asr_text>" in txt:
            txt = txt.split("<asr_text>", 1)[1]
        txt = txt.replace("<|im_end|>", "").strip()
        return txt, dt


class SherpaEngine:
    def __init__(self, kind: str, model_dir: Path, hotwords: str = "", threads: int = 4):
        import sherpa_onnx

        if kind == "sensevoice":
            self.rec = sherpa_onnx.OfflineRecognizer.from_sense_voice(
                model=str(model_dir / "model.int8.onnx"),
                tokens=str(model_dir / "tokens.txt"),
                num_threads=threads,
                language="zh",
                use_itn=True,
            )
        elif kind == "funasr_nano":
            self.rec = sherpa_onnx.OfflineRecognizer.from_funasr_nano(
                encoder_adaptor=str(model_dir / "encoder_adaptor.int8.onnx"),
                llm=str(model_dir / "llm_int8_max1024.onnx"),
                embedding=str(model_dir / "embedding.int8.onnx"),
                tokenizer=str(model_dir / "Qwen3-0.6B"),
                num_threads=threads,
                language="zh",
                hotwords=hotwords,
            )
        else:
            raise ValueError(kind)

    def transcribe(self, x: np.ndarray, sr: int, _prompt: str | None = None) -> tuple[str, float]:
        t0 = time.time()
        st = self.rec.create_stream()
        st.accept_waveform(sr, x)
        self.rec.decode_stream(st)
        return (st.result.text or "").strip(), time.time() - t0


def collect(dates: list[str] | None, limit: int) -> list[dict]:
    con = sqlite3.connect(str(DB_PATH))
    files = sorted(glob.glob(str(AUDIO_ROOT / "*" / "*.wav")), reverse=True)
    out: list[dict] = []
    for fp in files:
        p = Path(fp)
        date = p.parent.name
        if dates and date not in dates:
            continue
        sid = int(p.stem)
        row = con.execute(
            "select date, duration_ms, start_offset_ms from uploaded_segment where seg_id=?",
            (sid,),
        ).fetchone()
        out.append(
            {
                "seg_id": sid,
                "date": row[0] if row else date,
                "duration_ms": row[1] if row else None,
                "path": str(p),
            }
        )
        if limit and len(out) >= limit:
            break
    return out


def summarize(name: str, texts: list[str], durs: list[float], walls: list[float]) -> dict:
    n = len(texts)
    audio_s = sum(durs)
    wall_s = sum(walls)
    leaks = sum(1 for t in texts if "Vocabulary" in t or "词汇：" in t)
    suspicious = sum(
        1 for t, d in zip(texts, durs) if len(t) > d * 10 + 40
    )
    return {
        "name": name,
        "n": n,
        "audio_s": round(audio_s, 1),
        "wall_s": round(wall_s, 1),
        "rtf": round(wall_s / audio_s, 3) if audio_s else 0.0,
        "empty": sum(1 for t in texts if not norm(t)),
        "leaks": leaks,
        "suspicious_long": suspicious,
        "chars": sum(len(t) for t in texts),
    }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--limit", type=int, default=40)
    ap.add_argument("--dates", nargs="*", default=None, help="只测这些日期，空=按时间倒序取")
    ap.add_argument("--out", default="/tmp/dh-asr-qwen3.json")
    ap.add_argument("--sherpa-path", default="/tmp/dh-pylibs")
    ap.add_argument("--terms", default=str(ROOT / "server/industries/smart_home.txt"))
    ap.add_argument("--qwen-dir", default=str(MODELS / "Qwen3-ASR-0.6B-hf"))
    ap.add_argument("--no-qwen", action="store_true")
    ap.add_argument("--no-funasr", action="store_true")
    ap.add_argument("--threads", type=int, default=8)
    ap.add_argument("--hot-terms", default=None, help="逗号分隔的短热词表；空=内置 17 个高频词")
    a = ap.parse_args()

    if a.sherpa_path and Path(a.sherpa_path).is_dir():
        sys.path.insert(0, a.sherpa_path)

    terms = load_terms(Path(a.terms))
    term_set = set(terms)
    items = collect(a.dates, a.limit)
    if not items:
        print("没有匹配的音频", file=sys.stderr)
        return 1
    hot_prompt, hot_inline = build_hot_prompt(terms, a.hot_terms)
    print(f"样例 {len(items)} 段，行业词 {len(terms)} 个；短热词 prompt {len(hot_prompt)} 字：{hot_prompt}", flush=True)

    engines: list[tuple[str, object]] = []
    engines.append(
        ("SenseVoice-2024", SherpaEngine("sensevoice", MODELS / "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"))
    )
    if not a.no_funasr and (MODELS / "FunASR-nano-onnx").is_dir():
        engines.append(
            ("FunASR-Nano(hot)", SherpaEngine("funasr_nano", MODELS / "FunASR-nano-onnx", hotwords=hot_inline))
        )
    qwen = None
    if not a.no_qwen and Path(a.qwen_dir).is_dir():
        qwen = QwenEngine(Path(a.qwen_dir), threads=a.threads)

    results: dict[str, list[str]] = {}
    stats: list[dict] = []
    durs = []
    for it in items:
        x, sr = read_wav(Path(it["path"]))
        it["dur"] = len(x) / float(sr)
        durs.append(it["dur"])

    for name, eng in engines:
        texts, walls = [], []
        t_all = time.time()
        for it in items:
            x, sr = read_wav(Path(it["path"]))
            txt, dt = eng.transcribe(x, sr, None)
            texts.append(txt)
            walls.append(dt)
        results[name] = texts
        s = summarize(name, texts, durs, walls)
        s["terms_hit"] = sum(sum(term_hits(t, terms).values()) for t in texts)
        s["terms_types"] = len({k for t in texts for k in term_hits(t, terms)})
        stats.append(s)
        print(f"{name}: RTF={s['rtf']} 空={s['empty']} 泄漏={s['leaks']} 术语命中={s['terms_hit']} ({s['terms_types']} 类)", flush=True)

    qwen_runs = [("Qwen3-ASR-0.6B", None)]
    qwen_runs.append(("Qwen3-ASR-0.6B+短热词", hot_prompt))
    if qwen is not None:
        for name, prompt in qwen_runs:
            texts, walls = [], []
            for it in items:
                x, sr = read_wav(Path(it["path"]))
                txt, dt = qwen.transcribe(x, sr, prompt)
                texts.append(txt)
                walls.append(dt)
            results[name] = texts
            s = summarize(name, texts, durs, walls)
            s["terms_hit"] = sum(sum(term_hits(t, terms).values()) for t in texts)
            s["terms_types"] = len({k for t in texts for k in term_hits(t, terms)})
            stats.append(s)
            print(f"{name}: RTF={s['rtf']} 空={s['empty']} 泄漏={s['leaks']} 术语命中={s['terms_hit']} ({s['terms_types']} 类)", flush=True)

    ref_name = "FunASR-Nano(hot)" if "FunASR-Nano(hot)" in results else "SenseVoice-2024"
    ref = results[ref_name]
    for s in stats:
        texts = results[s["name"]]
        if s["name"] == ref_name:
            s["cer_vs_ref"] = None
        else:
            s["cer_vs_ref"] = round(
                100 * sum(cer(h, r) for h, r in zip(texts, ref)) / len(ref), 2
            )
        # 参照输出里出现过的行业词，本引擎保留了多少
        ref_terms = [(k, v) for t in ref for k, v in term_hits(t, terms).items()]
        if ref_terms:
            total = sum(v for _, v in ref_terms)
            got = 0
            for t, rt in zip(texts, ref):
                for k, v in term_hits(rt, terms).items():
                    got += min(v, t.count(k))
            s["ref_term_keep"] = round(100 * got / total, 1)
        else:
            s["ref_term_keep"] = None

    print(f"\n参照 = {ref_name}\n")
    hdr = f"{'引擎':<24}{'RTF':>6}{'空':>4}{'泄漏':>4}{'字数':>7}{'术语命中':>8}{'术语类':>6}{'CER比参照':>10}{'术语保留':>8}"
    print(hdr)
    print("-" * 64)
    for s in stats:
        c = f"{s['cer_vs_ref']:.2f}%" if s["cer_vs_ref"] is not None else "  -"
        k = f"{s['ref_term_keep']:.1f}%" if s["ref_term_keep"] is not None else "  -"
        print(f"{s['name']:<24}{s['rtf']:>6.2f}{s['empty']:>4}{s['leaks']:>4}{s['chars']:>7}{s['terms_hit']:>8}{s['terms_types']:>6}{c:>10}{k:>8}")

    # 脱敏分歧样例：只输出最短的几段，数字与敏感串遮盖
    samples = []
    if "Qwen3-ASR-0.6B+短热词" in results and "SenseVoice-2024" in results:
        for i, it in enumerate(items):
            a_txt = results["SenseVoice-2024"][i]
            q_txt = results["Qwen3-ASR-0.6B+短热词"][i]
            if norm(a_txt) == norm(q_txt):
                continue
            samples.append(
                {
                    "uid": hashlib.sha256(f"{it['date']}:{it['seg_id']}".encode()).hexdigest()[:8],
                    "dur": round(it["dur"], 1),
                    "sense": mask_text(a_txt, term_set)[:80],
                    "qwen": mask_text(q_txt, term_set)[:80],
                }
            )
            if len(samples) >= 8:
                break

    report = {
        "generated_at": time.strftime("%Y-%m-%d %H:%M:%S"),
        "n": len(items),
        "audio_s": round(sum(durs), 1),
        "terms": len(terms),
        "prompt_chars": len(hot_prompt),
        "reference": ref_name,
        "engines": stats,
        "samples_masked": samples,
        "note": "无人工标注；CER/术语保留为相对强参照的代理指标；样例已脱敏并遮数字",
    }
    Path(a.out).write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\n报告（脱敏，仅聚合+掩码样例）→ {a.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
