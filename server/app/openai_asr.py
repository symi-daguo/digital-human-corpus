"""OpenAI 兼容的 ASR 端点（供上游平台 / 外部 Agent 调用）。

对外暴露与 OpenAI Audio Transcriptions 兼容的 HTTP 接口，让
open-smart-space 这类上游系统的接待转写能力可以直接对接本服务的本地 ASR，
而不必改造 DH 既有采集链路。

契约对齐（与上游 `ReceptionServiceImpl.callAsr` 约定一致）：

- `POST /v1/audio/transcriptions`（同时兼容无 `/v1` 前缀的 `/audio/transcriptions`）
  multipart 表单字段：
    - `file`            : 音频文件（必填；16kHz 单声道 PCM WAV 可直接入模型）
    - `model`           : 模型名（可选，默认空；名称含 `final` / `funasr` 走
                          final 级后端，其余走 incremental 级后端，见 `_stage_for_model`）
    - `response_format` : 仅接收并忽略；本端点固定返回 JSON
    - `language`        : 仅接收并忽略；语言守卫沿用 `asr` 模块既有配置
  鉴权：复用 DH 配对 Token 语义（`Authorization: Bearer <DH_TOKEN>`，
  恒定时间比较；`config.TOKEN` 为空时放行，仅限回环调试）。
  响应：`{"text": "<转写文本>"}`；入参非法给 400，超限给 413，ASR 后端失败给 502，
  不向调用方回裸栈。

- `GET /v1/health` 与 `GET /health`：免鉴权、只读、极轻，**不触发任何模型加载**，
  供上游做探活（超时 <1s）。

与 `/api/*` 既有行为互不影响：本 router 挂在根路径下，不改写既有路由。
"""
from __future__ import annotations

import logging
import shutil
import subprocess
import tempfile
import wave
from pathlib import Path

from fastapi import APIRouter, Header, HTTPException, UploadFile, File, Form
from fastapi.concurrency import run_in_threadpool

from . import asr, config
from ._version import VERSION

log = logging.getLogger(__name__)
router = APIRouter()

# 单请求音频上限 30MB（OpenAI 官方 transcriptions 上限 25MB，这里留一点余量）。
MAX_UPLOAD_BYTES = 30 * 1024 * 1024

# 目标格式：与 `asr.transcribe` 输入要求一致（16kHz 单声道 PCM WAV）。
_TARGET_RATE = 16000
_TARGET_CHANNELS = 1


def _check_auth(authorization: str | None) -> None:
    """复用 DH 配对 Token 语义（与 routes._check_auth 同实现）。

    刻意在这里保留一份轻量副本：本模块挂在根路径、不依赖 `/api` 路由，
    避免 router 之间反向耦合；TOKEN 为空时放行（仅回环调试，main.py 有 fail-fast）。
    """
    import secrets

    if not config.TOKEN:
        return
    expected = f"Bearer {config.TOKEN}"
    if not authorization or not secrets.compare_digest(authorization, expected):
        raise HTTPException(status_code=401, detail="bad token")


def _looks_like_wav(body: bytes) -> bool:
    """RIFF/WAVE 头粗校验（与 routes._looks_like_wav 同一标准）。"""
    return len(body) >= 12 and body[:4] == b"RIFF" and body[8:12] == b"WAVE"


def _is_16k_mono_wav(path: Path) -> bool:
    """用 stdlib wave 校验：16kHz / 单声道 / 至少一帧。"""
    try:
        with wave.open(str(path)) as f:
            return (f.getnchannels() == _TARGET_CHANNELS
                    and f.getframerate() == _TARGET_RATE
                    and f.getnframes() > 0)
    except (OSError, wave.Error):
        return False


def _convert_to_16k_mono_wav(src: Path, dst: Path) -> bool:
    """把任意可解码音频转成 16kHz 单声道 16bit PCM WAV。

    探测顺序：ffmpeg（若已安装，跨格式最稳）→ afconvert（macOS 自带，
    无 ffmpeg 时兜底）。两者都不可用或解码失败返回 False，由调用方给 400。
    与 tts._to_wav 保持同一套转换参数，避免两套重采样行为分叉。
    """
    ffmpeg = shutil.which("ffmpeg")
    if ffmpeg:
        cmd = [ffmpeg, "-y", "-i", str(src),
               "-ar", str(_TARGET_RATE), "-ac", str(_TARGET_CHANNELS),
               "-c:a", "pcm_s16le", str(dst)]
        try:
            r = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
        except (subprocess.TimeoutExpired, FileNotFoundError) as e:
            log.warning("ffmpeg 调用失败：%s", e)
            return False
        if r.returncode == 0 and dst.is_file() and dst.stat().st_size > 44:
            return True
        log.warning("ffmpeg 转码失败：%s", (r.stderr or "").strip()[:200])

    if shutil.which("afconvert"):
        cmd = ["afconvert", "-f", "WAVE", "-d", f"LEI16@{_TARGET_RATE}",
               "-c", str(_TARGET_CHANNELS), str(src), str(dst)]
        try:
            r = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
        except (subprocess.TimeoutExpired, FileNotFoundError) as e:
            log.warning("afconvert 调用失败：%s", e)
            return False
        if r.returncode == 0 and dst.is_file() and dst.stat().st_size > 44:
            return True
        log.warning("afconvert 转码失败：%s", (r.stderr or "").strip()[:200])

    return False


def _stage_for_model(model: str) -> str:
    """按调用方给的 model 名选择 ASR 后端档位。

    约定（可被上游按 model 名显式选档）：
      - 名称含 `final` / `funasr` / `fun-asr` → `final`（Fun-ASR-Nano，语义纠错）
      - 其余（含空串）→ `incremental`（SenseVoice-Small，准实时增量出稿）
    与 `asr.transcribe(wav, stage)` 的 stage 取值一一对应。
    """
    m = (model or "").lower()
    if "final" in m or "funasr" in m or "fun-asr" in m:
        return "final"
    return "incremental"


@router.get("/v1/health")
@router.get("/health")
def health() -> dict:
    """免鉴权探活：只返版本与状态，不加载模型、不读业务库。"""
    return {"ok": True, "status": "ok", "version": VERSION}


@router.post("/v1/audio/transcriptions")
@router.post("/audio/transcriptions")
async def transcriptions(
    file: UploadFile = File(...),
    model: str = Form(""),
    response_format: str = Form("json"),
    language: str = Form(""),
    authorization: str | None = Header(default=None),
) -> dict:
    """OpenAI 兼容转写入口：上传音频 → 返回 `{"text": "..."}`。"""
    _check_auth(authorization)

    body = await file.read(MAX_UPLOAD_BYTES + 1)
    if not body:
        raise HTTPException(status_code=400, detail="empty file")
    if len(body) > MAX_UPLOAD_BYTES:
        raise HTTPException(status_code=413,
                            detail=f"file too large (max {MAX_UPLOAD_BYTES // (1024 * 1024)}MB)")

    stage = _stage_for_model(model)

    with tempfile.TemporaryDirectory(prefix="dh-openai-asr-") as td:
        src = Path(td) / "upload"
        dst = Path(td) / "out.wav"
        src.write_bytes(body)

        wav: Path
        if _looks_like_wav(body) and _is_16k_mono_wav(src):
            wav = src
        else:
            # 非 16k 单声道 WAV（含 mp3/m4a/ogg 等）：先尝试转码归一。
            if not _convert_to_16k_mono_wav(src, dst):
                raise HTTPException(
                    status_code=400,
                    detail="unsupported audio format: need 16kHz mono WAV, "
                           "or install ffmpeg/afconvert to transcode",
                )
            wav = dst

        if not _is_16k_mono_wav(wav):
            raise HTTPException(status_code=400,
                                detail="audio is not a valid 16kHz mono WAV")

        # ASR 推理（模型子进程 / 回退后端）是阻塞调用，放进线程池，避免卡住事件循环。
        try:
            text = await run_in_threadpool(asr.transcribe, wav, stage)
        except HTTPException:
            raise
        except Exception as e:
            log.error("ASR transcription failed: %s", e)
            raise HTTPException(status_code=502,
                                detail=f"asr backend failed: {type(e).__name__}")

    return {"text": text or ""}
