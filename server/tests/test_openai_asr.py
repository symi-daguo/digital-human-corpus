"""OpenAI 兼容 ASR 端点回归测试（stdlib unittest，无真实模型调用）。

覆盖 `app/openai_asr.py` 的对外契约：

- 健康检查免鉴权、只读、不加载模型；
- 转写端点走 DH 配对 Token 鉴权（无 token 401 / 有 token 200）；
- 合法 16k 单声道 WAV 返回 `{"text": ...}`；
- 空文件 / 非音频 / 超限文件分别 400 / 400 / 413；
- `model` 名按约定映射到 ASR 档位（incremental / final）。

ASR 推理经 `asr.transcribe` 注入 mock，不碰模型子进程与真实语料库。
运行（bundle 自带解释器，py3.13）：
    PYTHONPATH=server /Applications/数字人服务.app/Contents/Resources/python/bin/python3 \
        -m unittest discover -s server/tests -v
"""
from __future__ import annotations

import io
import os
import pathlib
import sys
import tempfile
import unittest
import wave
from unittest import mock

# ---- 必须在 import app.* 之前把数据目录指到临时位置 ------------------------
_TMP = tempfile.mkdtemp(prefix="dh-test-asr-")
os.environ["DH_DATA_DIR"] = str(pathlib.Path(_TMP) / "data")
os.environ["DH_ENV_FILE"] = str(pathlib.Path(_TMP) / "env.local")
os.environ["DH_RECLAIM"] = "0"
os.environ.pop("HTTP_PROXY", None)
os.environ.pop("http_proxy", None)
os.environ.pop("HTTPS_PROXY", None)
os.environ.pop("https_proxy", None)

_SERVER_ROOT = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(_SERVER_ROOT))

# fastapi / httpx 是服务端运行依赖；开发机缺装时跳过，不让整份测试跑不起来。
try:  # pragma: no cover - 只在 import 期跑一次
    from fastapi import FastAPI
    from fastapi.testclient import TestClient
    import httpx  # noqa: F401
    _HAS_FASTAPI = True
except ImportError:
    _HAS_FASTAPI = False

from app import asr, config, openai_asr  # noqa: E402

TOKEN = "utest-token"


def _make_wav(rate: int = 16000, channels: int = 1, seconds: float = 0.3) -> bytes:
    """生成一段合法 16bit PCM WAV（静音帧），用于通过入参校验。"""
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(channels)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(b"\x00\x00" * int(rate * seconds))
    return buf.getvalue()


@unittest.skipUnless(_HAS_FASTAPI, "fastapi / httpx 未安装（服务端运行依赖）")
class OpenAiAsrEndpoint(unittest.TestCase):
    def setUp(self):
        self._prev_token = config.TOKEN
        config.TOKEN = TOKEN
        self.app = FastAPI()
        self.app.include_router(openai_asr.router)
        self.client = TestClient(self.app)

    def tearDown(self):
        config.TOKEN = self._prev_token

    # ---- 健康检查 -----------------------------------------------------------

    def test_health_endpoints_open_and_light(self):
        for path in ("/v1/health", "/health"):
            r = self.client.get(path)
            self.assertEqual(r.status_code, 200, path)
            body = r.json()
            self.assertTrue(body["ok"])
            self.assertEqual(body["status"], "ok")
            self.assertIn("version", body)

    # ---- 鉴权 ---------------------------------------------------------------

    def test_transcription_requires_token(self):
        wav = _make_wav()
        # 不带 Authorization → 401
        r = self.client.post("/v1/audio/transcriptions",
                             files={"file": ("rec.wav", wav, "audio/wav")})
        self.assertEqual(r.status_code, 401)

        # 错误 Token → 401
        r = self.client.post(
            "/v1/audio/transcriptions",
            files={"file": ("rec.wav", wav, "audio/wav")},
            headers={"Authorization": "Bearer wrong-token"})
        self.assertEqual(r.status_code, 401)

        # 正确 Token → 200（mock 转写）
        with mock.patch.object(asr, "transcribe", return_value="你好世界"):
            r = self.client.post(
                "/v1/audio/transcriptions",
                files={"file": ("rec.wav", wav, "audio/wav")},
                headers={"Authorization": f"Bearer {TOKEN}"})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json(), {"text": "你好世界"})

    # ---- 入参校验 -----------------------------------------------------------

    def test_empty_file_rejected(self):
        r = self.client.post(
            "/v1/audio/transcriptions",
            files={"file": ("rec.wav", b"", "audio/wav")},
            headers={"Authorization": f"Bearer {TOKEN}"})
        self.assertEqual(r.status_code, 400)

    def test_non_audio_rejected(self):
        r = self.client.post(
            "/v1/audio/transcriptions",
            files={"file": ("rec.bin", b"not an audio file at all", "application/octet-stream")},
            headers={"Authorization": f"Bearer {TOKEN}"})
        self.assertEqual(r.status_code, 400)

    def test_file_size_limit_enforced(self):
        # 把上限压到 1KB，上传 2KB 静音数据 → 413（不真正读模型）
        with mock.patch.object(openai_asr, "MAX_UPLOAD_BYTES", 1024):
            r = self.client.post(
                "/v1/audio/transcriptions",
                files={"file": ("rec.wav", b"\x00" * 2048, "audio/wav")},
                headers={"Authorization": f"Bearer {TOKEN}"})
        self.assertEqual(r.status_code, 413)

    # ---- model → ASR 档位映射 ----------------------------------------------

    def test_model_name_maps_to_asr_stage(self):
        wav = _make_wav()
        cases = [
            ("", "incremental"),
            ("sensevoice", "incremental"),
            ("funasr-final", "final"),
            ("fun-asr nano", "final"),
            ("final-rewrite", "final"),
        ]
        for model, stage in cases:
            with mock.patch.object(asr, "transcribe", return_value="x") as m:
                r = self.client.post(
                    "/v1/audio/transcriptions",
                    files={"file": ("rec.wav", wav, "audio/wav")},
                    data={"model": model},
                    headers={"Authorization": f"Bearer {TOKEN}"})
            self.assertEqual(r.status_code, 200, model)
            m.assert_called_once()
            self.assertEqual(m.call_args.args[1], stage, model)

    def test_legacy_path_without_v1_prefix(self):
        wav = _make_wav()
        with mock.patch.object(asr, "transcribe", return_value="旧路径"):
            r = self.client.post(
                "/audio/transcriptions",
                files={"file": ("rec.wav", wav, "audio/wav")},
                headers={"Authorization": f"Bearer {TOKEN}"})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json(), {"text": "旧路径"})


if __name__ == "__main__":
    unittest.main()
