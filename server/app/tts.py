"""TTS：把 Hermes 回复合成为 16kHz 单声道 WAV，供手机端直接播放。

后端与调度（0.2.0 起改为「常驻子进程 + 空闲退出」）：

1. **ming** —— 蚂蚁 Ming-3.0-tts-0.5B（MLX 8bit，MIT）。
   旧版每次合成新起一个进程，每句都要重新加载 1.5GB 权重（约 4s），导致实时对话
   等不起退回 `say` 机器人音；而进程内 `del` 又释放不掉 MLX 显存（2026-10-22 实测）。
   现改为 **常驻 worker 子进程**（`python -m app.tts --serve-worker`）：
   - 权重在 worker 子进程内只加载一次，后续句子热合成实测每句约 1.4~1.9s（RTF ~0.45）；
   - worker 空闲超过 `DH_TTS_IDLE_SEC`（默认 120s）由 `reap_idle()` 整进程关闭，
     macOS 完整回收约 1.9GB 内存（子进程退出 OS 必收回，无残留）；
   - 管道通信带超时看门狗：worker 卡死或异常立即杀子进程并回退下一后端，绝不哑声或卡主服务；
   - 可选声音参考克隆：仅当 `DH_TTS_REF_AUDIO` 与 `DH_TTS_REF_TEXT` 成对填写时传入，
     避免 mlx_audio 在未给 ref_text 时联网下载额外 Whisper 模型。

2. **piper**   —— 外部 Piper 命令行（可选，需自装）。
3. **say**     —— macOS 原生 `say` + `afconvert`（零模型内存，兜底）。
4. **edge**    —— `edge-tts`（可选，联网）。
"""
from __future__ import annotations

import atexit
import json
import logging
import os
import time
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

from . import config

log = logging.getLogger(__name__)

# 目标格式：与手机端录音、ASR 输入、声纹提取完全一致，避免任何重采样环节。
_TARGET_RATE = 16000
_TARGET_CHANNELS = 1

# 两套缓存：普通（质量优先，可用 ming）与 fast（延迟优先，跳过 ming）
_backend_cache: dict[bool, str | None] = {}

# ---- Ming-3.0-tts 常驻状态（2026-10-22）---------------------------------
# 为什么要常驻：CLI 每次冷启要 3~4s（加载 1.5GB 权重），播报/对话都受不了。
# ⚠️ 2026-12-06 删：原「进程内常驻 + 空闲卸载」方案实测走不通（见下方 _ming_synth
# 的说明），`_MING_IDLE_UNLOAD_SEC` 与 `DH_TTS_MING_IDLE_UNLOAD` 旋钮都成了死代码
# —— 设置面板上那个「Ming 空闲卸载（秒）」滑块调了没有任何效果。两者一并移除。
# 子进程合成要串行吗：不必。每次是独立进程，天然隔离；
# 但并发太多会把内存打爆，用信号量限制到 1 路。
_ming_lock = threading.Semaphore(1)


def _has(binary: str) -> bool:
    """可执行文件是否存在（绝对路径直接判存在，裸名字走 PATH 查找）。"""
    if not binary:
        return False
    if "/" in binary:
        return Path(binary).is_file()
    return shutil.which(binary) is not None


def _ming_dir() -> Path:
    return Path(config.TTS_MING_DIR)


def _ming_ready() -> bool:
    """模型权重存在 + mlx_audio 包可找到（用 PathFinder 纯文件查找，不把 MLX 库加载进主进程）。"""
    d = _ming_dir()
    if not (d / "model.safetensors").is_file():
        return False
    try:
        import importlib.machinery
        spec = importlib.machinery.PathFinder.find_spec("mlx_audio", sys.path)
        return spec is not None
    except Exception:
        return False


# ---- Ming 常驻 worker 子进程（与 ASR model_rpc 同思路：子进程活着复用热模型，退出即完整还内存） ----
_WPROC: subprocess.Popen | None = None
_WLOCK = threading.Lock()
_WLAST = 0.0
_WMETA: tuple[str, str, str] = ("", "", "")  # (model_dir, ref_audio, ref_text) 变更即重建子进程


def _ming_cfg_key() -> tuple[str, str, str]:
    ref_a = config.TTS_REF_AUDIO.strip()
    ref_t = config.TTS_REF_TEXT.strip()
    # 成对配置才启用 ref_audio；只填一个一律走内置音色（防联网拉外部 ASR）
    pair_a, pair_t = (ref_a, ref_t) if (ref_a and ref_t and Path(ref_a).is_file()) else ("", "")
    return (str(_ming_dir()), pair_a, pair_t)


def _drain_worker_stderr(proc: subprocess.Popen) -> None:
    try:
        assert proc.stderr is not None
        for line in proc.stderr:
            s = line.rstrip()
            if s and "Audio successfully generated" not in s:
                log.debug("tts_worker: %s", s[:300])
    except Exception:
        pass


def _spawn_ming_worker() -> subprocess.Popen:
    global _WPROC, _WMETA
    srv = Path(__file__).resolve().parent.parent
    env = os.environ.copy()
    env["PYTHONPATH"] = str(srv) + (os.pathsep + env["PYTHONPATH"] if env.get("PYTHONPATH") else "")
    p = subprocess.Popen(
        [sys.executable, "-u", "-m", "app.tts", "--serve-worker"],
        cwd=str(srv),
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        bufsize=1,
        env=env,
    )
    threading.Thread(target=_drain_worker_stderr, args=(p,), daemon=True).start()
    _WPROC = p
    _WMETA = _ming_cfg_key()
    log.info("tts worker started pid=%s", p.pid)
    return p


def _stop_ming_worker(reason: str) -> None:
    global _WPROC
    p, _WPROC = _WPROC, None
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
                    p.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    p.kill()
                    p.wait(timeout=2)
    except Exception:
        try:
            p.kill()
        except Exception:
            pass
    log.info("tts worker stopped (%s), memory released", reason)


def _call_ming_worker(text: str, out_path: Path) -> bool:
    global _WLAST
    import selectors

    timeout = max(30.0, min(180.0, len(text) * 3.0 + 25.0))
    with _WLOCK:
        p = _WPROC
        if p is not None and (p.poll() is not None or _WMETA != _ming_cfg_key()):
            _stop_ming_worker("config changed or exited")
            p = None
        if p is None:
            p = _spawn_ming_worker()
        try:
            req = {
                "op": "synth",
                "text": text,
                "out": str(out_path.resolve()),
                "lang": config.TTS_MING_LANG or "zh",
                "ref_audio": _WMETA[1],
                "ref_text": _WMETA[2],
            }
            assert p.stdin is not None and p.stdout is not None
            p.stdin.write(json.dumps(req, ensure_ascii=False) + "\n")
            p.stdin.flush()

            sel = selectors.DefaultSelector()
            try:
                sel.register(p.stdout, selectors.EVENT_READ)
                events = sel.select(timeout=timeout)
            finally:
                sel.close()
            if not events:
                _stop_ming_worker(f"synth timeout>{timeout:.0f}s")
                return False
            line = p.stdout.readline()
            if not line:
                _stop_ming_worker("worker closed stdout unexpectedly")
                return False
            resp = json.loads(line)
            _WLAST = time.monotonic()
            if not resp.get("ok"):
                log.warning("Ming worker 合成失败：%s", str(resp.get("error", ""))[:200])
                return False
            log.info("Ming TTS 合成完成（常驻 worker）：%d 字 → %.1fs", len(text), float(resp.get("sec", 0)))
            return True
        except Exception as e:
            log.warning("Ming TTS worker 通信异常：%s", e)
            _stop_ming_worker("rpc exception")
            return False


def _synth_ming(text: str, out_path: Path) -> bool:
    return _call_ming_worker(text, out_path)


def prewarm() -> bool:
    """后台预热 Ming worker（提前把权重加载好，第一句对话不用等冷加载）。"""
    if not _ming_ready():
        return False
    try:
        with tempfile.TemporaryDirectory(prefix="dh-tts-warm-") as td:
            return _call_ming_worker("嗯，好的。", Path(td) / "warm.wav")
    except Exception:
        return False


def reap_idle() -> bool:
    """空闲超时关闭 Ming worker 子进程，让 OS 完整收回权重内存。

    由 llm.py 后台窗口管理循环定时调用（原有钩子，现已接入真实逻辑）。
    """
    with _WLOCK:
        p = _WPROC
        if p is None or p.poll() is not None:
            return False
        if time.monotonic() - _WLAST < config.TTS_IDLE_SEC:
            return False
        _stop_ming_worker(f"idle>{config.TTS_IDLE_SEC:.0f}s")
        return True


def shutdown() -> None:
    with _WLOCK:
        _stop_ming_worker("process exit")


atexit.register(shutdown)


def _synth_with_backend(name: str, text: str, out_path: Path) -> bool:
    if name == "ming":
        return _synth_ming(text, out_path)
    if name == "piper":
        return _synth_piper(text, out_path)
    if name == "say":
        return _synth_say(text, out_path)
    return _synth_edge(text, out_path)


def _piper_ready() -> bool:
    return (
        _has(config.PIPER_BIN or "piper")
        and bool(config.PIPER_MODEL)
        and Path(config.PIPER_MODEL).is_file()
    )


def _say_ready() -> bool:
    return _has("say") and _has("afconvert")


def _edge_ready() -> bool:
    """edge-tts 可能是 CLI，也可能是 Python 包（两者都认）。"""
    if _has("edge-tts"):
        return True
    try:
        import edge_tts  # noqa: F401
        return True
    except Exception:
        return False


def backend(fast: bool = False) -> str:
    """按显式配置与可用性选后端；fast=True 走实时对话策略（DH_TTS_FAST_BACKEND）。"""
    want = (config.TTS_BACKEND or "auto").strip().lower()
    if fast:
        fwant = (config.TTS_FAST_BACKEND or "auto").strip().lower()
        if want == "say" or fwant == "say":
            return "say" if _say_ready() else (want if want != "say" else "")
        if fwant in ("auto", "ming") and _ming_ready():
            return "ming"
        # fallback order for conversation
        for cand in ("say", "piper", "edge"):
            if cand in ("say",) and _say_ready():
                return cand
            if cand == "piper" and _piper_ready():
                return cand
            if cand == "edge" and _edge_ready():
                return cand
        return "say" if _say_ready() else ""

    if want in ("ming", "piper", "say", "edge"):
        ready_map = {"ming": _ming_ready, "piper": _piper_ready, "say": _say_ready, "edge": _edge_ready}
        if ready_map[want]():
            return want
    for cand in ("ming", "piper", "say", "edge"):
        if {"ming": _ming_ready, "piper": _piper_ready, "say": _say_ready, "edge": _edge_ready}[cand]():
            return cand
    return ""


def _fallback_reason() -> str:
    return (f"piper={_piper_ready()} say={_say_ready()} edge={_edge_ready()}")


def reset_cache() -> None:
    """配置热更新后重新探测后端（控制台保存 TTS 配置时调用）。

    顺带释放常驻的 Ming 模型：换了 `DH_TTS_MING_DIR` 还占着旧模型，
    下次合成会以为「已加载」而用错路径。
    """
    _backend_cache.clear()


def synthesize(text: str, out_path: Path, fast: bool = False) -> Path | None:
    """合成语音，写出 16kHz 单声道 16bit WAV；失败自动回退下一可用后端，仍失败返回 None（不抛异常）。"""
    text = (text or "").strip()
    if not text:
        return None
    primary = backend(fast=fast)
    if not primary:
        return None
    order = [primary]
    for cand in ("ming", "piper", "say", "edge"):
        if cand not in order:
            order.append(cand)
    if config.TTS_BACKEND == "say":
        order = ["say"]
    ready_map = {"ming": _ming_ready, "piper": _piper_ready, "say": _say_ready, "edge": _edge_ready}

    out_path.parent.mkdir(parents=True, exist_ok=True)
    for name in order:
        if name != primary and not ready_map[name]():
            continue
        try:
            ok = _synth_with_backend(name, text, out_path)
        except Exception as e:
            log.warning("TTS 合成异常（%s）：%s", name, e)
            ok = False
        if ok and out_path.is_file() and out_path.stat().st_size > 44:
            return out_path
        log.warning("TTS 后端 %s 未产出有效音频，尝试下一后端", name)
    return None


# --------------------------------------------------------------------------
# 各后端实现：统一产出 16k mono WAV，非 16k 的一律经 afconvert 归一
# --------------------------------------------------------------------------
def _synth_say(text: str, out_path: Path) -> bool:
    """macOS 原生。say 输出 AIFF，再用 afconvert 转 16k mono WAV。"""
    with tempfile.TemporaryDirectory(prefix="dh-tts-") as td:
        aiff = Path(td) / "raw.aiff"
        cmd = ["say", "-o", str(aiff)]
        if config.TTS_VOICE:
            cmd += ["-v", config.TTS_VOICE]
        if config.TTS_RATE:
            cmd += ["-r", str(config.TTS_RATE)]
        # `--` 分隔符：回复文本可能是 "-5度" 之类以减号开头的串，
        # 不加会被 say 当成命令行选项。
        cmd += ["--", text]
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=30)
        if r.returncode != 0:
            log.warning("say 失败：%s", (r.stderr or "").strip()[:200])
            return False
        if not aiff.is_file() or aiff.stat().st_size == 0:
            return False
        return _to_wav(aiff, out_path)


def _synth_piper(text: str, out_path: Path) -> bool:
    """piper 从 stdin 读文本，写 WAV（采样率随模型，多为 22050Hz）。"""
    binary = config.PIPER_BIN or "piper"
    with tempfile.TemporaryDirectory(prefix="dh-tts-") as td:
        raw = Path(td) / "raw.wav"
        cmd = [binary, "-m", config.PIPER_MODEL, "-f", str(raw)]
        r = subprocess.run(cmd, input=text, capture_output=True, text=True, timeout=60)
        if r.returncode != 0:
            log.warning("piper 失败：%s", (r.stderr or "").strip()[:200])
            return False
        if not raw.is_file() or raw.stat().st_size == 0:
            return False
        return _to_wav(raw, out_path)


def _synth_edge(text: str, out_path: Path) -> bool:
    """edge-tts 出 mp3，同样要转码。声音名是 zh-CN-XiaoxiaoNeural 这类，
    与 say 的声音名不同，所以这里不传 config.TTS_VOICE。"""
    with tempfile.TemporaryDirectory(prefix="dh-tts-") as td:
        mp3 = Path(td) / "raw.mp3"
        cmd = ["edge-tts", "--voice", "zh-CN-XiaoxiaoNeural",
               "--text", text, "--write-media", str(mp3)]
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
        if r.returncode != 0:
            log.warning("edge-tts 失败：%s", (r.stderr or "").strip()[:200])
            return False
        if not mp3.is_file() or mp3.stat().st_size == 0:
            return False
        return _to_wav(mp3, out_path)


def _to_wav(src: Path, dst: Path) -> bool:
    """把任意 16bit PCM WAV 转成 16kHz / 单声道；非 WAV 先尝试 macOS afconvert，跨平台回退纯 numpy。"""
    import shutil as _sh
    if _sh.which("afconvert"):
        cmd = ["afconvert", "-f", "WAVE", "-d", f"LEI16@{_TARGET_RATE}",
               "-c", str(_TARGET_CHANNELS), str(src), str(dst)]
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
        if r.returncode == 0 and dst.is_file() and dst.stat().st_size > 44:
            return True
    # pure python + numpy fallback (worker 内部或 Linux/Windows 无 afconvert 时)
    try:
        import numpy as np
        import wave
        with wave.open(str(src), "rb") as wf:
            sr = wf.getframerate()
            nch = wf.getnchannels()
            raw = wf.readframes(wf.getnframes())
        arr = np.frombuffer(raw, dtype=np.int16).astype(np.float32)
        if nch > 1:
            arr = arr.reshape(-1, nch).mean(axis=1)
        if sr != _TARGET_RATE and len(arr) > 1:
            n_new = max(1, int(round(len(arr) * _TARGET_RATE / sr)))
            arr = np.interp(np.linspace(0, len(arr) - 1, n_new), np.arange(len(arr)), arr).astype(np.float32)
        pcm = np.clip(arr, -32768, 32767).astype(np.int16)
        with wave.open(str(dst), "wb") as out_w:
            out_w.setnchannels(1)
            out_w.setsampwidth(2)
            out_w.setframerate(_TARGET_RATE)
            out_w.writeframes(pcm.tobytes())
        return dst.is_file() and dst.stat().st_size > 44
    except Exception as e:
        log.warning("wav 重采样转换失败：%s", e)
        return False


def health() -> dict:
    """给 /api/talk/health 用的自检信息。"""
    return {
        "backend": backend() or None,
        "voice": config.TTS_VOICE if backend() == "say" else None,
        "ming_ready": _ming_ready(),
        "ming_loaded": _ming_worker_loaded(),
        "tts_idle_sec": config.TTS_IDLE_SEC,
        "ming_dir": str(_ming_dir()),
        "piper_ready": _piper_ready(),
        "say_ready": _say_ready(),
        "edge_ready": _edge_ready(),
    }


def _ming_worker_loaded() -> bool:
    p = _WPROC
    return bool(p is not None and p.poll() is None)


def _write_wav16_local(samples, src_rate: int, dst: Path) -> None:
    import numpy as np
    import wave
    arr = np.asarray(samples, dtype=np.float32)
    # mlx 输出可能为 -1..1 float32，也可能含更大幅度；安全归一
    if arr.size and float(np.max(np.abs(arr))) > 1.5:
        peak = float(np.max(np.abs(arr))) or 1.0
        arr = arr / peak
    if src_rate != _TARGET_RATE and len(arr) > 1:
        n_new = max(1, int(round(len(arr) * _TARGET_RATE / src_rate)))
        arr = np.interp(np.linspace(0, len(arr) - 1, n_new), np.arange(len(arr)), arr).astype(np.float32)
    pcm = np.clip(arr * 32767.0, -32768, 32767).astype(np.int16)
    dst.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(dst), "wb") as w:
        w.setnchannels(_TARGET_CHANNELS)
        w.setsampwidth(2)
        w.setframerate(_TARGET_RATE)
        w.writeframes(pcm.tobytes())


def _worker_loop() -> int:
    """Ming worker 子进程主循环：模型只加载一次，stdout 重定向到 stderr 防打印污染协议。"""
    os.environ["DH_MODEL_WORKER"] = "1"
    proto = os.fdopen(os.dup(1), "w", encoding="utf-8", buffering=1)
    os.dup2(2, 1)
    sys.stdout = sys.stderr

    model = None
    model_loaded_path = ""
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            req = json.loads(line)
            if req.get("op") == "ping":
                proto.write(json.dumps({"ok": True, "loaded": model is not None}) + "\n")
                proto.flush()
                continue
            t0 = time.time()
            text = str(req.get("text") or "")
            out_p = Path(str(req["out"]))
            lang = str(req.get("lang") or "zh")
            mdir = str(config.TTS_MING_DIR)
            from mlx_audio.tts.utils import load_model
            from mlx_audio.tts.generate import generate_audio
            if model is None or model_loaded_path != mdir:
                model = load_model(model_path=mdir)
                model_loaded_path = mdir
            kw = {}
            ra = str(req.get("ref_audio") or "")
            rt_text = str(req.get("ref_text") or "")
            if ra and rt_text and Path(ra).is_file():
                kw["ref_audio"] = ra
                kw["ref_text"] = rt_text
            with tempfile.TemporaryDirectory(prefix="dh-tts-gen-") as td:
                generate_audio(
                    text=text, model=model, lang_code=lang,
                    output_path=td, file_prefix="seg", audio_format="wav",
                    save=True, verbose=False, **kw,
                )
                files = sorted(Path(td).glob("*.wav"))
                if not files:
                    raise RuntimeError("mlx_audio generated no wav file")
                # read via soundfile-free wave in mlx_audio? raw wav may be float32 wav or int16 -> use mlx_audio.audio_io
                from mlx_audio.audio_io import read as audio_read
                audio_np, sr = audio_read(str(files[0]))
                _write_wav16_local(audio_np, int(sr), out_p)
            resp = {"ok": True, "path": str(out_p), "sec": round(time.time() - t0, 2)}
        except Exception as e:
            import traceback
            traceback.print_exc(file=sys.stderr)
            resp = {"ok": False, "error": f"{type(e).__name__}: {str(e)[:200]}"}
        proto.write(json.dumps(resp, ensure_ascii=False) + "\n")
        proto.flush()
    return 0


if __name__ == "__main__":
    if "--serve-worker" in sys.argv:
        raise SystemExit(_worker_loop())
