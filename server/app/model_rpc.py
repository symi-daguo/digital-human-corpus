"""流水线模型父进程侧：按需拉起 model_worker，空闲超时整进程关闭。

子进程负责加载/运行模型（音频分类、ASR、声纹提取器），父进程保持轻量；
模型故障或子进程异常退出时，调用方通过 fallback 回到进程内实现，管线不断。
"""
from __future__ import annotations

import atexit
import json
import logging
import os
import subprocess
import sys
import threading
import time
from pathlib import Path

from . import config

log = logging.getLogger(__name__)

_proc: subprocess.Popen | None = None
_lock = threading.Lock()
_last_used = 0.0


def _drain_stderr(proc: subprocess.Popen) -> None:
    try:
        assert proc.stderr is not None
        for line in proc.stderr:
            line = line.rstrip()
            if line:
                log.debug("model_worker: %s", line)
    except Exception:
        pass


def _spawn_locked() -> subprocess.Popen:
    global _proc
    srv = Path(__file__).resolve().parent.parent
    env = os.environ.copy()
    env["DH_MODEL_WORKER"] = "1"
    _proc = subprocess.Popen(
        [sys.executable, "-m", "app.model_worker"],
        cwd=str(srv),
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        bufsize=1,
        env=env,
    )
    threading.Thread(target=_drain_stderr, args=(_proc,), daemon=True).start()
    log.info("model worker started pid=%s", _proc.pid)
    return _proc


def _stop_locked(reason: str) -> None:
    global _proc
    p, _proc = _proc, None
    if p is None:
        return
    try:
        if p.poll() is None:
            try:
                if p.stdin:
                    p.stdin.close()
                p.wait(timeout=3)
            except subprocess.TimeoutExpired:
                p.terminate()
                try:
                    p.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    p.kill()
                    p.wait(timeout=2)
    except Exception:
        try:
            p.kill()
        except Exception:
            pass
    log.info("model worker stopped (%s), memory released", reason)


def _call(op: str, payload: dict):
    global _proc, _last_used
    with _lock:
        p = _proc
        if p is None or p.poll() is not None:
            if p is not None:
                log.warning("model worker exited unexpectedly rc=%s; restarting", p.returncode)
                _proc = None
            p = _spawn_locked()
        try:
            assert p.stdin is not None and p.stdout is not None
            p.stdin.write(json.dumps({"op": op, **payload}, ensure_ascii=False) + "\n")
            p.stdin.flush()
            line = p.stdout.readline()
        except Exception as e:
            _stop_locked(f"rpc error: {e}")
            raise RuntimeError(f"model worker rpc failed: {e}") from e
        if not line:
            rc = p.poll()
            _stop_locked(f"eof rc={rc}")
            raise RuntimeError(f"model worker closed stdout (rc={rc})")
        resp = json.loads(line)
        if not resp.get("ok"):
            raise RuntimeError(resp.get("error") or "model worker error")
        _last_used = time.monotonic()
        return resp.get("result")


def _payload_asr(wav_path: Path, stage: str) -> dict:
    """打包 ASR 请求及热配置快照（子进程据此同步热切换的后端与模型目录）。"""
    return {
        "op": "asr",
        "wav": str(wav_path),
        "stage": stage,
        "hotwords": config.ASR_HOTWORDS,
        "asr_prompt": config.ASR_PROMPT,
        "cfg_sync": {
            "ASR_BACKEND_INCREMENTAL": config.ASR_BACKEND_INCREMENTAL,
            "ASR_BACKEND_FINAL": config.ASR_BACKEND_FINAL,
            "QWEN3_ASR_DIR": config.QWEN3_ASR_DIR,
            "QWEN3_ASR_MAX_TOKENS": config.QWEN3_ASR_MAX_TOKENS,
            "QWEN3_ASR_MAX_TOTAL_LEN": config.QWEN3_ASR_MAX_TOTAL_LEN,
            "FUNASR_NANO_DIR": str(config.FUNASR_NANO_DIR),
            "SENSEVOICE_DIR": str(config.SENSEVOICE_DIR),
        },
    }


def call_asr(wav_path: Path, stage: str, fallback):
    """在隔离 model_worker 子进程中转写，子进程异常时重拉重试一次。

    安全约束（2026-12-31 加）：worker 连续不可用时**不再回退到父进程内加载大模型**——
    那会让 FastAPI 主服务进程瞬间吃进 1.5~2.5GB 模型 RSS，且进程内释放不干净。
    重试仍失败则返回空串并记 warning：pipeline 对 final 重转遇空保留增量稿、对增量遇空
    延后重试，原 wav 不丢、主进程保持轻量。fallback 参数保留仅为兼容旧签名。
    """
    for attempt in (1, 2):
        try:
            res = _call("asr", _payload_asr(wav_path, stage))
            return res or ""
        except Exception as e:
            log.warning("model worker ASR failed (attempt %d/2): %s", attempt, e)
            with _lock:
                _stop_locked(f"asr failed attempt {attempt}")
    log.warning("model worker ASR unavailable after retry; return empty to protect main process memory")
    return ""


def call_tag(wav_path: Path, fallback):
    try:
        return bool(_call("tag", {"wav": str(wav_path)}))
    except Exception as e:
        log.warning("model worker tag unavailable (%s); in-process fallback", e)
        return fallback(wav_path)


def call_embed(wav_path: Path, fallback):
    try:
        return _call("embed", {"wav": str(wav_path)})
    except Exception as e:
        log.warning("model worker embed unavailable (%s); in-process fallback", e)
        return fallback(wav_path)


def invalidate_asr() -> None:
    if os.environ.get("DH_MODEL_WORKER") == "1":
        return
    p = _proc
    if p is None or p.poll() is not None:
        return
    try:
        _call("invalidate", {})
    except Exception as e:
        log.debug("model worker invalidate skipped: %s", e)


def reap_if_idle(idle_sec: float) -> bool:
    with _lock:
        p = _proc
        if p is None or p.poll() is not None or time.monotonic() - _last_used < idle_sec:
            return False
        _stop_locked(f"idle>{idle_sec:.0f}s")
        return True


def shutdown() -> None:
    with _lock:
        _stop_locked("process exit")


atexit.register(shutdown)
