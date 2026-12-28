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


def call_asr(wav_path: Path, stage: str, fallback):
    try:
        return _call("asr", {
            "wav": str(wav_path),
            "stage": stage,
            "hotwords": config.ASR_HOTWORDS,
            "asr_prompt": config.ASR_PROMPT,
        }) or ""
    except Exception as e:
        log.warning("model worker ASR unavailable (%s); in-process fallback", e)
        return fallback(wav_path, stage)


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
