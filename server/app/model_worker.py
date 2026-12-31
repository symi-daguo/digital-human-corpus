"""流水线模型子进程：音频分类 / ASR / 声纹 embedding。

为什么必须走子进程：sherpa-onnx 的 ONNX 会话销毁后 RSS 不会整块归还
（2026-12-20 实测：三类模型加载到 1066MB，调用进程内释放函数只回落到
870MB，反复加载每轮还继续上涨）。同 tts.py 对 Ming 的结论一致——只有
进程退出能让 OS 整块收回。父进程按需拉起本进程，空闲超时由父进程关闭。

协议：stdin 一行 JSON 请求 → stdout 一行 JSON 响应；所有日志走 stderr，
真实 stdout 只留给协议（防止库打印污染）。
"""
from __future__ import annotations

import json
import os
import sys
import traceback
from pathlib import Path


def _apply_cfg_sync(req: dict, config, asr) -> bool:
    """把父进程随请求带来的热配置同步到 worker 子进程，有变化时返回 True 并清 ASR 识别器缓存。"""
    changed = False
    for k, v in (req.get("cfg_sync") or {}).items():
        if hasattr(config, k) and getattr(config, k) != v:
            if k in ("FUNASR_NANO_DIR", "SENSEVOICE_DIR"):
                v = Path(v)
            setattr(config, k, v)
            changed = True
    hotwords = req.get("hotwords")
    if hotwords is not None and hotwords != config.ASR_HOTWORDS:
        config.ASR_HOTWORDS = hotwords
        changed = True
    prompt = req.get("asr_prompt")
    if prompt is not None and prompt != config.ASR_PROMPT:
        config.ASR_PROMPT = prompt
        changed = True
    if changed:
        asr.invalidate()
    return changed


def main() -> int:
    os.environ["DH_MODEL_WORKER"] = "1"
    proto = os.fdopen(os.dup(1), "w", encoding="utf-8", buffering=1)
    os.dup2(2, 1)
    sys.stdout = sys.stderr
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

    from app import asr, audio_tagging, config, voiceprint

    def handle(req: dict):
        op = req.get("op")
        if op == "tag":
            return audio_tagging.local_is_speech(Path(req["wav"]))
        if op == "asr":
            _apply_cfg_sync(req, config, asr)
            return asr.local_transcribe(Path(req["wav"]), req.get("stage", "incremental"))
        if op == "embed":
            return voiceprint.local_embed(Path(req["wav"]))
        if op == "invalidate":
            asr.invalidate()
            return True
        raise ValueError(f"unknown op {op!r}")

    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            resp = {"ok": True, "result": handle(json.loads(line))}
        except Exception as e:
            traceback.print_exc(file=sys.stderr)
            resp = {"ok": False, "error": f"{type(e).__name__}: {e}"}
        proto.write(json.dumps(resp, ensure_ascii=False) + "\n")
        proto.flush()
    return 0


if __name__ == "__main__":
    sys.exit(main())
