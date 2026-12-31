"""ASR 适配层。只动这里，不动管线。

两级后端（2026-09-04 起，按调用 stage 分发）：
- incremental：SenseVoice-Small int8 —— 58x 实时，准实时增量轮秒级出稿。
- final：默认 auto（有 Qwen3-ASR 模型则用 Qwen3-ASR-0.6B int8 + 逗号热词，
  否则平滑回退 Fun-ASR-Nano）—— 实测 Qwen3-ASR 长段完整不复读、英文专名准。
- whisper_cpp：回退后端。任一新后端加载失败自动落回，管线不断。

历史备注：曾预留 qwen3-asr 分支，但依赖（qwen_asr）从未声明、实现从未验证，
按 YAGNI 移除。2026-09-04 用 sherpa-onnx 1.13.7（与 VAD/声纹同栈）实装两级后端。
"""
from __future__ import annotations

import array
import logging
import math
import os
import re
import signal
import subprocess
import wave
import threading
import time
from pathlib import Path

from . import config

log = logging.getLogger(__name__)

_TS_RE = re.compile(r"^\[\d{2}:\d{2}:\d{2}\.\d{3} --> \d{2}:\d{2}:\d{2}\.\d{3}\]\s*(.*)$")

# 语言守卫（2026-09-04 用户要求：只处理中文和英文，其他语言暂不处理）。
# 检测日语假名（U+3040-30FF）与韩文谚文（U+AC00-D7A3）。ASR 强制 language="zh"
# 仍可能偶发误判成日语（实测：Fun-ASR-Nano 日终重转把中文说成
# 「もうすぐ ここを…」混进原始稿），这里从结果层兜住。
_KANA_HANGUL_RE = re.compile(r"[\u3040-\u30ff\uac00-\ud7a3]")

# ---- ASR 机器标记清理（2026-10-20）--------------------------------------
# sherpa-onnx 的 SenseVoice / Fun-ASR-Nano 会把非语音事件吐成 [noise]、
# <|nospeech|>、<|emo_xxx|> 这类机器标记，原样进稿子很碍眼——实测 10-20
# 有段转写正文全是「[noise] 部项」，读者完全看不懂。
# 在共享解码出口统一清掉，三个后端都受益。
# 刻意只匹配这两种形态：[HH:MM] 时间戳与 [说话人] 标签由 pipeline 后加，
# 不会出现在 ASR 输出里，但正则绝不去碰它们，避免误伤。
_ASR_MARKER_RE = re.compile(r"\[noise\]|<\|[^|]{0,32}\|>")


def strip_asr_markers(text: str) -> str:
    """清掉 ASR 机器标记，并把清理后留下的多余空格规整掉。"""
    if not text:
        return text
    out = _ASR_MARKER_RE.sub("", text)
    out = re.sub(r"[ \t]{2,}", " ", out)
    return out.strip()


def looks_non_zh_en(text: str) -> bool:
    """转写结果里出现假名/谚文 = 后端把语音误判成了其他语言。"""
    return bool(_KANA_HANGUL_RE.search(text or ""))


# ---- 重复幻觉抑制（2026-09-17）------------------------------------------
#
# 症状：同一句在一段音频里被吐很多遍，下游照单全收，日报出现大段重复。
# 实测（2026-09-16）：
#   * 一条 31 秒的段，180 字里「对角线固定，这不挺好吗？这。」出现 5 次；
#   * 另一条把「ETS－」吐了 200 多遍（几百字全是幻觉）；
#   * 「这个这个这个…」「本体 本体 本体…」各几百字。
# 三个后端（SenseVoice / Fun-ASR-Nano / whisper）都会，只是频率不同。
#
# 判据分两档，刻意保守——只打「重复」，不打「口吃」：
#   * 长单元（≥4 字）：连续 ≥4 次即判幻觉。自然口语几乎不会把一整句连说 4 遍。
#   * 短单元（1-3 字）：要连续 ≥12 次才判。因为「对对对」「好好好」「这个这个」
#     是人真的会说的，门槛低了会把正常语气词删掉。
# 取**最短满足条件的周期**：这样「对角线固定，这不挺好吗？这。」整体作为周期
# 被识别，而不是被拆成两半。
REPEAT_LONG_UNIT_MIN = 4      # 「长单元」的起点长度
REPEAT_LONG_UNIT_TIMES = 4    # 长单元连续几次算幻觉
REPEAT_SHORT_UNIT_TIMES = 12  # 短单元连续几次算幻觉
REPEAT_MAX_UNIT = 80          # 周期搜索上限（再长就不像幻觉，像正常重复引用）


def collapse_repeats(text: str) -> str:
    """把「同一段连续重复 N 遍」压成 1 遍。

    纯函数、幂等（压缩后的文本再跑一遍不会继续变短）。

    性能：先按「首字符是否相同」剪枝（周期 p 的必要条件是 text[i]==text[i+p]），
    绝大多数 p 在 O(1) 内被排除；再按「剩余长度够不够重复 need 次」二次剪枝。
    实测单条 180 字文本 < 1 ms，全天几百段无感。
    """
    if not text:
        return text
    n = len(text)
    if n < REPEAT_LONG_UNIT_MIN * REPEAT_LONG_UNIT_TIMES:
        return text

    out: list[str] = []
    i = 0
    while i < n:
        hit: tuple[int, int] | None = None
        limit = min(REPEAT_MAX_UNIT, n - i)
        for p in range(1, limit + 1):
            need = (REPEAT_LONG_UNIT_TIMES if p >= REPEAT_LONG_UNIT_MIN
                    else REPEAT_SHORT_UNIT_TIMES)
            if (n - i) // p < need:
                continue
            if i + p >= n or text[i] != text[i + p]:
                continue
            unit = text[i:i + p]
            if not unit.strip():
                continue
            k = 1
            j = i + p
            while j + p <= n and text[j:j + p] == unit:
                k += 1
                j += p
            if k >= need:
                hit = (p, k)
                break
        if hit is None:
            out.append(text[i])
            i += 1
        else:
            p, k = hit
            out.append(text[i:i + p])   # 只留一份
            i += p * k
    return "".join(out)


# 懒加载单例：模型加载要数秒且占内存数百 MB，进程内只加载一次。
# 锁保护首次并发调用（uvicorn 线程池可能同时转写多段）。
_lock = threading.Lock()
_recognizers: dict[str, object] = {}
_last_used = 0.0
_failed: set[str] = set()   # 加载失败过的后端：不再反复尝试，直接走 whisper


def local_transcribe(wav_path: Path, stage: str = "incremental") -> str:
    """进程内转写（模型子进程内使用，也是 worker 不可用时的回退实现）。"""
    return collapse_repeats(_transcribe_raw(wav_path, stage))


def transcribe(wav_path: Path, stage: str = "incremental") -> str:
    """对外入口：转写 + 重复幻觉压缩。

    压缩放在最外层而不是塞进三个后端里：它们都会吐重复幻觉、只是频率不同，
    在出口统一掐一次最省事，也保证「这次是哪个后端生效」不影响这一层的行为。
    模型放独立子进程（model_rpc），空闲整进程退出回收内存。
    """
    from . import model_rpc

    return model_rpc.call_asr(wav_path, stage, local_transcribe)


def _qwen3_files() -> list[Path]:
    d = config.qwen3_asr_dir()
    return [
        d / "conv_frontend.onnx",
        d / "encoder.int8.onnx",
        d / "decoder.int8.onnx",
        d / "tokenizer" / "vocab.json",
        d / "tokenizer" / "merges.txt",
    ]


def _qwen3_ready() -> bool:
    """Qwen3-ASR 必需文件齐全且非空（sherpa-onnx 部分 tokenizer 缺文件会在 C++ 层直接退进程）。"""
    try:
        return all(p.is_file() and p.stat().st_size > 0 for p in _qwen3_files())
    except OSError:
        return False


def _hotwords_csv() -> str:
    """配置层热词空格分隔 → sherpa-onnx 要求的逗号分隔。

    旧版直接把空格串传给 from_funasr_nano 的 hotwords（官方要求逗号分隔），
    整串被当成一个词导致热词基本失效（2026-12-31 实测抓出）。
    """
    return ",".join(w for w in (config.ASR_HOTWORDS or "").split() if w)


def _resolve_backend(stage: str) -> str:
    """解析实际生效的后端名（auto 在此落定）。"""
    raw = (config.ASR_BACKEND_FINAL if stage == "final"
           else config.ASR_BACKEND_INCREMENTAL) or ""
    raw = raw.strip().lower()
    if raw == "auto":
        return "qwen3_asr" if _qwen3_ready() else "funasr_nano"
    return raw


def _transcribe_raw(wav_path: Path, stage: str = "incremental") -> str:
    """按 stage 选后端转写。stage ∈ {incremental, final}。

    语言守卫：主后端结果含假名/谚文（误判成日/韩语）时，先用 whisper.cpp
    （-l zh 强制中文词表）重转一次；whisper 也拿不出结果才保留原结果。

    回退链：qwen3_asr 模型缺失/加载失败自动回退 funasr_nano，再回退 whisper.cpp，
    保证只装了旧模型的老用户升级后照常出终稿。
    """
    backend = _resolve_backend(stage)
    table = {
        "sensevoice": _transcribe_sensevoice,
        "funasr_nano": _transcribe_funasr_nano,
        "qwen3_asr": _transcribe_qwen3_asr,
        "whisper": _transcribe_whisper_cpp,
    }
    tried: list[str] = []

    def run_one(b: str) -> str | None:
        if b in tried:
            return None
        tried.append(b)
        fn = table.get(b)
        if fn is None or b in _failed:
            return None
        return fn(wav_path)

    text = run_one(backend)
    if text is None:
        chain = (["funasr_nano", "qwen3_asr", "whisper"] if stage == "final"
                 else ["sensevoice", "funasr_nano", "whisper"])
        for alt_b in chain:
            if alt_b == "qwen3_asr" and not _qwen3_ready():
                continue
            text = run_one(alt_b)
            if text is not None:
                break
    if text is None:
        text = _transcribe_whisper_cpp(wav_path)
    if text and looks_non_zh_en(text) and backend != "whisper":
        if not config.WHISPER_MODEL:
            log.debug("ASR backend %s produced non zh/en text (%r); "
                      "whisper fallback unconfigured, keep original",
                      backend, text[:60])
            return text
        log.warning("ASR backend %s produced non zh/en text (%r), retry with whisper",
                    backend, text[:60])
        alt = _transcribe_whisper_cpp(wav_path)
        if alt.strip():
            return alt
    return text


def invalidate() -> None:
    """丢弃已加载的识别器缓存。

    行业切换后 Fun-ASR-Nano 的热词变了，而热词是构建时传进去的（不是每
    次解码的参数）——不重建识别器，热词会一直是旧行业的，表现为「手机上
    显示切到装修了，转写还是按智能家居的词纠错」。
    同时清掉 _failed，让之前加载失败的后端（比如下完新模型后）能重试一次。
    """
    global _last_used
    with _lock:
        _recognizers.clear()
        _failed.clear()
        _last_used = 0.0
    from . import model_rpc

    model_rpc.invalidate_asr()


def release_if_idle(idle_sec: float) -> int:
    """空闲卸载识别器，释放 ONNX 会话内存；下次转写按需重建（热词随 config 重算）。"""
    global _last_used
    with _lock:
        if not _recognizers or time.monotonic() - _last_used < idle_sec:
            return 0
        n = len(_recognizers)
        _recognizers.clear()
        _last_used = 0.0
    import gc
    gc.collect()
    log.info("ASR models released after %.0fs idle (%d backends), memory freed", idle_sec, n)
    return n


def _recognizer(name: str, build):
    """懒加载共享逻辑：首次构建失败会把后端记入 _failed 并返回 None。"""
    global _last_used
    if name in _recognizers:
        _last_used = time.monotonic()
        return _recognizers[name]
    with _lock:
        if name in _recognizers:
            _last_used = time.monotonic()
            return _recognizers[name]
        try:
            rec = build()
        except Exception as e:
            log.error("ASR backend %s failed to load, will fall back to whisper: %s", name, e)
            _failed.add(name)
            return None
        _recognizers[name] = rec
        _last_used = time.monotonic()
        log.info("ASR backend %s loaded", name)
        return rec


def _decode(rec, wav_path: Path) -> str:
    """共享解码：16kHz 单声道 WAV（手机端即 16k）→ 纯文本。"""
    import wave

    import numpy as np

    # wave.Error 不是 OSError/ValueError 的子类，坏文件会直接穿透整个管线，
    # 让该日期整天转写失败并永久卡在 pending（2026-12-03 修）。
    try:
        f = wave.open(str(wav_path))
    except (OSError, wave.Error) as e:
        log.warning("open wav failed %s: %s", wav_path, e)
        return ""
    with f:
        if f.getnchannels() != 1 or f.getframerate() != 16000:
            log.warning("unexpected wav format %s (channels=%d rate=%d)",
                        wav_path, f.getnchannels(), f.getframerate())
        raw = f.readframes(f.getnframes())
    samples = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
    s = rec.create_stream()
    s.accept_waveform(16000, samples)
    rec.decode_stream(s)
    return strip_asr_markers(s.result.text)


def _transcribe_sensevoice(wav_path: Path) -> str | None:
    """SenseVoice-Small int8。内部 time-stamp 不输出——原始稿的 [HH:MM]
    时间行由 pipeline 按段 start_offset 注入，与 ASR 无关。"""
    d = config.SENSEVOICE_DIR
    if not (d / "model.int8.onnx").exists():
        log.error("sensevoice model missing at %s", d)
        _failed.add("sensevoice")
        return None

    def build():
        import sherpa_onnx
        return sherpa_onnx.OfflineRecognizer.from_sense_voice(
            model=str(d / "model.int8.onnx"),
            tokens=str(d / "tokens.txt"),
            num_threads=4, language=config.ASR_LANGUAGE, use_itn=True,
        )
    rec = _recognizer("sensevoice", build)
    return _decode(rec, wav_path) if rec is not None else None


def _transcribe_funasr_nano(wav_path: Path) -> str | None:
    """Fun-ASR-Nano int8（max_token_1024）+ 热词。
    llm 必须用 max1024 版：默认 512 上下文下 >20s 音频直接空输出（实测）。"""
    d = config.FUNASR_NANO_DIR
    need = [
        d / "encoder_adaptor.int8.onnx",
        d / config.FUNASR_NANO_LLM,
        d / "embedding.int8.onnx",
        d / "Qwen3-0.6B",
        # sherpa-onnx 的 FunASR-Nano tokenizer 初始化会直接读取 vocab.json 与 merges.txt；
        # 任一缺失时 C++ 层 exit(255) 杀掉整个服务进程（2026-12-17 实测），
        # 不是可捕获的 Python 异常，必须在调用前拦截并降级。
        d / "Qwen3-0.6B" / "vocab.json",
        d / "Qwen3-0.6B" / "merges.txt",
    ]
    if not all(p.exists() for p in need):
        log.warning("funasr_nano model files missing under %s (need vocab.json and merges.txt in Qwen3-0.6B); "
                    "final rewrite falls back to incremental transcripts", d)
        _failed.add("funasr_nano")
        return None

    def build():
        import sherpa_onnx
        return sherpa_onnx.OfflineRecognizer.from_funasr_nano(
            encoder_adaptor=str(d / "encoder_adaptor.int8.onnx"),
            llm=str(d / config.FUNASR_NANO_LLM),
            embedding=str(d / "embedding.int8.onnx"),
            tokenizer=str(d / "Qwen3-0.6B"),
            num_threads=4, language=config.ASR_LANGUAGE,
            hotwords=_hotwords_csv(),
            max_new_tokens=256,
        )
    rec = _recognizer("funasr_nano", build)
    return _decode(rec, wav_path) if rec is not None else None


_whisper_missing_warned = False


def _wav_rms(path: Path) -> float | None:
    """读取 16bit 单声道 WAV 的平均声能 RMS（抽样每 4 点取 1，毫秒级完成）。"""
    try:
        with wave.open(str(path), "rb") as w:
            if w.getsampwidth() != 2 or w.getnchannels() != 1:
                return None
            raw = w.readframes(w.getnframes())
        arr = array.array("h")
        arr.frombytes(raw)
        sample = arr[::4]
        if not sample:
            return 0.0
        return math.sqrt(sum(v * v for v in sample) / len(sample))
    except Exception:
        return None


def _transcribe_qwen3_asr(wav_path: Path) -> str | None:
    """Qwen3-ASR-0.6B int8（sherpa-onnx 原生支持）——日终精修新后端。

    2026-12-31 本机同音频实测对比 Fun-ASR-Nano 与 SenseVoice：
    - Fun-ASR-Nano 在嘈杂/歌曲段出现「九九九…」「我的我的…」自回归死循环把后半句挤掉，
      加载 RSS 约 2.29GB、峰值 2.57GB；
    - SenseVoice 51 秒长段吞成十余字，静音幻觉「我。」；
    - Qwen3-ASR 长段完整不吞字、无无限复读；配逗号热词后英文缩写（KNX/Matter/HomeKit）全对；
      纯静音与纯噪声输出空串无幻觉；原生 30 种语言。
    - 单实例冷加载 RSS 约 1.5GB（比 Fun-ASR-Nano 低约 0.8GB），典型 ≤15s 段约 1.5~1.8GB；
      在 model_worker 子进程内运行、空闲整进程退出，闲置内存 0MB。

    它是离线自回归模型（非流式、无词级时间戳），默认用于 final 日终；
    incremental 增量轮继续默认用 SenseVoice 保持秒级快稿。
    """
    if not _qwen3_ready():
        log.warning("qwen3_asr model files incomplete under %s", config.qwen3_asr_dir())
        _failed.add("qwen3_asr")
        return None
    d = config.qwen3_asr_dir()

    def build():
        import sherpa_onnx
        return sherpa_onnx.OfflineRecognizer.from_qwen3_asr(
            conv_frontend=str(d / "conv_frontend.onnx"),
            encoder=str(d / "encoder.int8.onnx"),
            decoder=str(d / "decoder.int8.onnx"),
            tokenizer=str(d / "tokenizer"),
            num_threads=4, provider="cpu", debug=False,
            max_total_len=config.QWEN3_ASR_MAX_TOTAL_LEN,
            max_new_tokens=config.QWEN3_ASR_MAX_TOKENS,
            temperature=1e-6, top_p=0.8, seed=42,
            hotwords=_hotwords_csv(),
        )
    rec = _recognizer("qwen3_asr", build)
    return _decode(rec, wav_path) if rec is not None else None


def _transcribe_whisper_cpp(wav_path: Path) -> str:
    """whisper.cpp CLI（按需回退后端）：跑完进程退出、闲置 0 常驻内存。

    资源与幻觉护栏（0.1.12）：
    - 近零声能（纯静音/底噪）段直接跳过：Whisper 对纯静音/噪声容易编造字幕；
    - `-mc 0` 禁用跨窗口文本上下文（官方 condition_on_previous_text=False 等价）；
    - `-t` 限制计算线程（默认 4），不与采集/其它业务抢满 CPU；
    - 独立进程组运行，超时（默认 120s）整组 SIGKILL 并回收，杜绝孤儿进程残留。
    """
    global _whisper_missing_warned
    if not config.WHISPER_MODEL:
        if not _whisper_missing_warned:
            _whisper_missing_warned = True
            log.warning("whisper 回退后端未配置（DH_WHISPER_MODEL 为空），"
                        "非中英段将保留原后端结果；本提示每次进程只打一次")
        return ""
    rms = _wav_rms(wav_path)
    min_rms = float(getattr(config, "WHISPER_MIN_RMS", 150))
    if rms is not None and rms < min_rms:
        log.debug("whisper fallback skipped: low rms=%.1f < %.1f (%s)", rms, min_rms, wav_path.name)
        return ""
    threads = max(1, min(int(getattr(config, "WHISPER_THREADS", 4)), 8))
    timeout = float(getattr(config, "WHISPER_TIMEOUT", 120))
    cmd = [
        config.WHISPER_CPP_BIN,
        "-m", config.WHISPER_MODEL,
        "-l", config.ASR_LANGUAGE,
        "-np",                # 不打进度日志
        "-t", str(threads),
        "-mc", "0",
    ]
    if config.ASR_PROMPT:
        cmd += ["--prompt", config.ASR_PROMPT]
    cmd.append(str(wav_path))

    proc: subprocess.Popen | None = None
    try:
        proc = subprocess.Popen(
            cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            text=True, start_new_session=True,
        )
        out, err = proc.communicate(timeout=timeout)
    except subprocess.TimeoutExpired:
        if proc is not None:
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except Exception:
                try:
                    proc.kill()
                except Exception:
                    pass
            try:
                proc.communicate(timeout=5)
            except Exception:
                pass
        log.warning("whisper.cpp 超时（%.0fs）已终止进程组并释放内存", timeout)
        return ""
    except (FileNotFoundError, OSError) as e:
        if proc is not None:
            try:
                proc.kill()
                proc.wait(timeout=2)
            except Exception:
                pass
        log.warning("whisper.cpp 启动失败: %s", e)
        return ""

    if proc.returncode != 0:
        log.error("whisper.cpp failed (rc=%s): %s", proc.returncode, (err or "")[-500:])
        return ""
    lines = []
    for line in (out or "").splitlines():
        m = _TS_RE.match(line.strip())
        text = (m.group(1) if m else line).strip()
        if text:
            lines.append(text)
    return "\n".join(lines)


