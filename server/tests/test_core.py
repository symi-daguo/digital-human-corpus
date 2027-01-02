"""核心逻辑回归测试（stdlib unittest，无第三方依赖）。

只测「一旦坏了会静默丢数据或算错」的点，不追求覆盖率：

1. `store.upsert_segment` 重传时必须保留已有转写
   —— 2026-10-23 事故：重传 419 段后 263 段 text 被清，日报 23404→7938 字。
2. `insights.is_low_value` 的判定边界
   —— reclaim 用它决定「口气类音频」能否提前到 3 天回收；
      判错会误删有效音频，或让无效音频占满硬盘。
3. `redact` 的掩码不留原值
   —— 隐私样本会进入 /summary 与手机洞察卡（会被截屏外发）。

运行（用 bundle 自带解释器，py3.13）：
    PYTHONPATH=server /Applications/数字人服务.app/Contents/Resources/python/bin/python3 \
        -m unittest discover -s server/tests -v
"""
from __future__ import annotations

import os
import time
import pathlib
import sys
import logging.handlers
import tempfile
import unittest
from unittest import mock

# ---- 必须在 import app.* 之前把数据目录指到临时位置 ------------------------
# config 在 import 时求值 DATA_DIR；晚一步就会读写真实生产库。
_TMP = tempfile.mkdtemp(prefix="dh-test-")
os.environ["DH_DATA_DIR"] = str(pathlib.Path(_TMP) / "data")
os.environ["DH_ENV_FILE"] = str(pathlib.Path(_TMP) / "env.local")
os.environ["DH_RECLAIM"] = "0"          # 测试里绝不触发真实删除
os.environ.pop("HTTP_PROXY", None)
os.environ.pop("http_proxy", None)
os.environ.pop("HTTPS_PROXY", None)
os.environ.pop("https_proxy", None)

_SERVER_ROOT = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(_SERVER_ROOT))

from app import config, insights, redact, store, tenants  # noqa: E402

# routes.py 依赖 fastapi（服务端运行依赖）。开发机上不一定装了 fastapi，
# 所以先探测再决定要不要跳过那一条用例——不能因为环境缺依赖就让整份测试跑不起来。
try:  # pragma: no cover - 只在 import 期跑一次
    import fastapi as _fastapi  # noqa: F401
    _HAS_FASTAPI = True
except ImportError:
    _HAS_FASTAPI = False


class UpsertKeepsTranscript(unittest.TestCase):
    """同一 seg_id 重传时，已有文本 / processed / is_user 必须保留。"""

    TID = "utest"

    @classmethod
    def setUpClass(cls):
        # tenants.add 对已存在的租户抛 ValueError（不是幂等接口），这里忽略即可
        try:
            tenants.add(cls.TID, "单测租户")
        except ValueError:
            pass

    def _upsert(self, seg_id: int, text_hint: str = ""):
        store.upsert_segment(
            seg_id=seg_id, session_id=1, date="2026-10-22",
            start_offset_ms=1792666887000, duration_ms=6000,
            speech_ratio=0.9, path=f"/tmp/{seg_id}.wav", tenant=self.TID,
        )
        if text_hint:
            store.mark_segment_processed(seg_id, text_hint, True, tenant=self.TID)

    def _row(self, seg_id: int) -> dict:
        for r in store.segments_of_date("2026-10-22", tenant=self.TID):
            if int(r["seg_id"]) == seg_id:
                return r
        self.fail(f"seg {seg_id} 不在库里")

    def test_first_upload_has_empty_text(self):
        self._upsert(9001)
        row = self._row(9001)
        self.assertEqual((row["text"] or ""), "")
        self.assertEqual(int(row["processed"] or 0), 0)

    def test_reupload_keeps_text_and_processed(self):
        """1.0.4 事故回归：第二次 upsert 不得把 text/processed 清空。"""
        self._upsert(9002, "今天聊了网关和调光方案")
        store.upsert_segment(
            seg_id=9002, session_id=1, date="2026-10-22",
            start_offset_ms=1792666887000, duration_ms=6000,
            speech_ratio=0.9, path="/tmp/9002-again.wav", tenant=self.TID,
        )
        row = self._row(9002)
        self.assertEqual(row["text"], "今天聊了网关和调光方案")
        self.assertEqual(int(row["processed"] or 0), 1)
        # is_user 也必须保留（2026-12-03 修）：
        # 原来 upsert 的 SET 里 is_user 出现两次，后者在 SQLite 里覆盖前者 →
        # 重传一律把 is_user 清成 NULL，已判定「本人」的段被退回「未判定」。
        # 这条断言就是当时漏掉的那一条（docstring 写了要保 is_user，断言没查）。
        self.assertEqual(int(row["is_user"] or 0), 1)
        # 路径要跟着最新上传更新（音频文件确实被覆盖）
        self.assertTrue(row["path"].endswith("9002-again.wav"))

    def test_reupload_sets_processed_when_no_text(self):
        """没有文本的段重传后仍应待转写（不能误标成已处理）。"""
        self._upsert(9003)
        store.upsert_segment(
            seg_id=9003, session_id=1, date="2026-10-22",
            start_offset_ms=1792666887000, duration_ms=6000,
            speech_ratio=0.9, path="/tmp/9003b.wav", tenant=self.TID,
        )
        row = self._row(9003)
        self.assertEqual((row["text"] or ""), "")
        self.assertEqual(int(row["processed"] or 0), 0)


    def test_get_segment_row_detects_existing(self):
        self._upsert(9005, "原样保留")
        row = store.get_segment_row(9005, tenant=self.TID)
        self.assertIsNotNone(row)
        self.assertEqual(row["date"], "2026-10-22")
        self.assertEqual(row["text"], "原样保留")

    def test_replaced_audio_resets_stale_transcript(self):
        """同 seg_id 音频内容变了（段号复用）时，旧转写必须清掉重做 ASR。"""
        self._upsert(9004, "旧录音的转写，不应留给新音频")
        store.reset_segment_transcript(9004, tenant=self.TID)
        row = self._row(9004)
        self.assertEqual((row["text"] or ""), "")
        self.assertEqual(int(row["processed"] or 0), 0)
        self.assertEqual((row["speaker_label"] or ""), "")
        self.assertEqual(int(row["is_speech"] or 0), 1)


class LowValueBoundary(unittest.TestCase):
    """reclaim 的低价值判定：宁可漏判，不可误判有效内容。"""

    def test_empty_is_low(self):
        self.assertTrue(insights.is_low_value(""))
        self.assertTrue(insights.is_low_value("   "))

    def test_pure_response_is_low(self):
        self.assertTrue(insights.is_low_value("嗯，对，好的。"))
        self.assertTrue(insights.is_low_value("行，可以。"))

    def test_real_content_is_not_low(self):
        self.assertFalse(insights.is_low_value("客户要三个房间都做调光，预算两万左右。"))
        # 含数字/型号等实体信号
        self.assertFalse(insights.is_low_value("这个 KNX 网关报价 1280 元。"))
        self.assertFalse(insights.is_low_value("明天上午十点去现场量尺。"))


class RedactMasksSecrets(unittest.TestCase):
    """隐私样本必须掩码，且原值不得出现在 classify/redact 的输出里。

    这两处的返回值会进日报、/summary 与手机洞察卡（会被截屏外发）。
    """

    def _samples(self, text: str) -> str:
        return "".join(s for c in redact.classify(text) for s in c["samples"])

    def test_phone_masked(self):
        joined = self._samples("我的手机是 13900000000")
        self.assertNotIn("13900000000", joined)
        self.assertIn("*", joined, "必须打码")

    def test_id_card_masked(self):
        joined = self._samples("身份证 110101199001010000")
        self.assertNotIn("110101199001010000", joined)

    def test_redact_removes_original(self):
        out, n = redact.redact("我的手机是 13900000000，密码是 abc123")
        self.assertGreater(n, 0)
        self.assertNotIn("13900000000", out)
        self.assertNotIn("abc123", out)

    def test_clean_text_untouched(self):
        self.assertEqual(redact.classify("好的"), [])

    def test_agent_sensitive_samples_fully_redacted(self):
        """2026-12-21 对齐 PPT 手册红线：设备名 / DID / 家庭 ID / 网络地址 / 手机号
        同时注入，redact 后不得残留任何原值（含 classify 的掩码样本）。"""
        text = ("设备名：客厅中控屏 房间名：主卧 DID: 1234567890abcdef "
                "家庭ID：home_8848 地址是 192.168.2.27 联系 13900000000 "
                "token: abcd1234efgh5678 密码是 abc123")
        out, n = redact.redact(text)
        self.assertGreater(n, 0)
        for secret in ("客厅中控屏", "主卧", "1234567890abcdef", "home_8848",
                       "192.168.2.27", "13900000000", "abcd1234efgh5678", "abc123"):
            self.assertNotIn(secret, out, f"{secret} 不应出现在脱敏输出中")
        samples = self._samples(text)
        for secret in ("客厅中控屏", "1234567890abcdef", "home_8848", "192.168.2.27", "13900000000"):
            self.assertNotIn(secret, samples, f"{secret} 不应出现在 classify 掩码样本中")
        cats = {c["category"] for c in redact.classify(text)}
        self.assertTrue({"ipv4", "device_id", "device_name", "phone_cn"} <= cats)
        self.assertTrue(any(c.startswith("kv_secret") for c in cats))


class ReclaimPlanSafety(unittest.TestCase):
    """回收计划的安全边界：没有转写文本的段绝不进入删除清单。"""

    TID = "utest"

    @classmethod
    def setUpClass(cls):
        # tenants.add 对已存在的租户抛 ValueError（不是幂等接口），这里忽略即可
        try:
            tenants.add(cls.TID, "单测租户")
        except ValueError:
            pass   # 幂等：已存在时 add 会覆盖同名显示名

    def test_plan_skips_segments_without_text(self):
        from app import reclaim
        # 造一个 60 天前、无文本的段 + 对应 wav；plan 不应把它列进删除清单
        old_ms = 1758000000000
        t = tenants.resolve(self.TID)
        d = t.audio_dir / "2026-09-16"
        d.mkdir(parents=True, exist_ok=True)
        wav = d / "9101.wav"
        wav.write_bytes(b"RIFF0000WAVE")
        store.upsert_segment(
            seg_id=9101, session_id=1, date="2026-09-16",
            start_offset_ms=old_ms, duration_ms=6000, speech_ratio=0.9,
            path=str(wav), tenant=self.TID,
        )
        plan = reclaim.plan(self.TID)
        paths = [str(p) for p, _, _ in plan["files"]]
        self.assertNotIn(str(wav), paths, "无转写文本的 wav 绝不能被回收")

    def test_plan_includes_aged_with_text(self):
        from app import reclaim
        old_ms = 1758000000000
        t = tenants.resolve(self.TID)
        d = t.audio_dir / "2026-09-16"
        d.mkdir(parents=True, exist_ok=True)
        wav = d / "9102.wav"
        wav.write_bytes(b"RIFF0000WAVE")
        store.upsert_segment(
            seg_id=9102, session_id=1, date="2026-09-16",
            start_offset_ms=old_ms, duration_ms=6000, speech_ratio=0.9,
            path=str(wav), tenant=self.TID,
        )
        store.mark_segment_processed(9102, "这段有转写，可以回收音频", None, tenant=self.TID)
        plan = reclaim.plan(self.TID)
        paths = [str(p) for p, _, _ in plan["files"]]
        self.assertIn(str(wav), paths, "有文本且超龄的 wav 应进入回收清单")


class UploadRejectsBadWav(unittest.TestCase):
    """上传端点的 WAV 头校验（2026-12-03）。

    坏 WAV 进库的代价不是「这段转写不出来」这么轻：
    wave.open 抛的是 wave.Error（既不是 OSError 也不是 ValueError），
    原来整条管线都没有捕获它 → 整天转写崩掉 → 该日期永久卡在 pending，
    sweeper 每 10 分钟重排队一次，永不出日报。

    所以要在**入口**挡：坏文件当场 400，不进库。
    """

    @unittest.skipUnless(
        _HAS_FASTAPI, "fastapi 未安装（它是服务端运行依赖，非测试依赖）")
    def test_rejects_non_wav_payload(self):
        from app.routes import _looks_like_wav
        # 正常 WAV 头：RIFF + size + WAVE
        self.assertTrue(_looks_like_wav(b"RIFF" + b"\x24\x00\x00\x00" + b"WAVEfmt "))
        # 垃圾内容 / 空 body / 只有 RIFF 都没有 WAVE 标记
        self.assertFalse(_looks_like_wav(b"hello, this is not a wav file at all"))
        self.assertFalse(_looks_like_wav(b""))
        self.assertFalse(_looks_like_wav(b"RIFF"))
        self.assertFalse(_looks_like_wav(b"RIFF\x24\x00\x00\x00WAVX"))


class PairTokenHardening(unittest.TestCase):
    """公开默认口令 digital-human 必须被自动轮换成随机 Token（2026-12-16）。"""

    def test_legacy_default_is_replaced_with_random(self):
        from app import config
        saved_tok = (os.environ.get("DH_TOKEN"), config.TOKEN,
                     os.environ.get("DH_ENV_FILE"))
        tmp_env = pathlib.Path(tempfile.mkdtemp(prefix="dh-token-")) / "env.local"
        try:
            os.environ["DH_ENV_FILE"] = str(tmp_env)
            os.environ["DH_TOKEN"] = "digital-human"
            config._apply_env()
            tok = config.ensure_pair_token()
            self.assertTrue(tok.startswith("dhm_"))
            self.assertGreaterEqual(len(tok), 24)
            self.assertNotEqual(tok, "digital-human")
            self.assertEqual(config.TOKEN, tok)
            self.assertIn(f"DH_TOKEN={tok}", tmp_env.read_text(encoding="utf-8"))
        finally:
            old, old_tok, old_env = saved_tok
            if old is None:
                os.environ.pop("DH_TOKEN", None)
            else:
                os.environ["DH_TOKEN"] = old
            if old_env is None:
                os.environ.pop("DH_ENV_FILE", None)
            else:
                os.environ["DH_ENV_FILE"] = old_env
            config.TOKEN = old_tok

    def test_explicit_empty_token_is_kept(self):
        from app import config
        saved_tok = (os.environ.get("DH_TOKEN"), config.TOKEN,
                     os.environ.get("DH_ENV_FILE"))
        tmp_env = pathlib.Path(tempfile.mkdtemp(prefix="dh-token-")) / "env.local"
        try:
            os.environ["DH_ENV_FILE"] = str(tmp_env)
            os.environ["DH_TOKEN"] = ""
            config._apply_env()
            self.assertEqual(config.ensure_pair_token(), "")
            self.assertFalse(tmp_env.exists())
        finally:
            old, old_tok, old_env = saved_tok
            if old is None:
                os.environ.pop("DH_TOKEN", None)
            else:
                os.environ["DH_TOKEN"] = old
            if old_env is None:
                os.environ.pop("DH_ENV_FILE", None)
            else:
                os.environ["DH_ENV_FILE"] = old_env
            config.TOKEN = old_tok


class ReclaimNotStarved(unittest.TestCase):
    """回收必须独立于聚合窗口与管线忙碌（2026-12-16 审查：曾被提前 return 饿死）。"""

    def test_reclaim_runs_when_window_closed_and_pipeline_busy(self):
        import asyncio
        from types import SimpleNamespace
        from unittest import mock
        from app import sweeper, config, pipeline, reclaim

        hit = []
        with mock.patch.object(config, "agg_active", return_value=False), \
             mock.patch.object(pipeline, "any_running", return_value=True), \
             mock.patch.object(sweeper.tenants, "all_tenants",
                               return_value=[SimpleNamespace(id="utest")]), \
             mock.patch.object(reclaim, "maybe_sweep",
                               side_effect=lambda tid: hit.append(tid)):
            asyncio.run(sweeper.sweep_async())
        self.assertEqual(hit, ["utest"])


class BackendLogNoise(unittest.TestCase):
    """llm.log 里 socketserver 断连 traceback 应折叠，正常行保留。"""

    def test_connection_traceback_is_collapsed(self):
        import io
        from app import llm

        class FakeLogger:
            def __init__(self):
                self.lines = []

            def info(self, fmt, *args):
                self.lines.append(fmt % args if args else fmt)

        stream = io.BytesIO(
            b"INFO model loaded\n"
            b"----------------------------------------\n"
            b"Exception occurred during processing of request from ('127.0.0.1', 50000)\n"
            b"Traceback (most recent call last):\n"
            b"  File \"socketserver.py\", line 683, in process_request_thread\n"
            b"    self.finish_request(request, client_address)\n"
            b"BrokenPipeError: [Errno 32] Broken pipe\n"
            b"----------------------------------------\n"
            b"INFO next request\n"
        )
        lg = FakeLogger()
        llm._pump_backend_log(stream, lg)
        self.assertEqual(lg.lines, ["INFO model loaded", "INFO next request"])


class BackendLifecycleSafety(unittest.TestCase):
    """本地文字模型后端的归属校验：切云/退出只停自己拉起的进程。"""

    def test_cloud_mode_stops_owned_backend(self):
        from app import config, llm
        with mock.patch.object(config, "llm_is_cloud", return_value=True), \
             mock.patch.object(llm, "_has_owned_backend", return_value=True), \
             mock.patch.object(llm, "_stop_backend") as stop, \
             mock.patch.object(llm, "_backend_state_logged", ""):
            llm.reconcile_backend()
        stop.assert_called_once_with(allow_port_fallback=False)

    def test_cloud_mode_leaves_external_backend_alone(self):
        from app import config, llm
        with mock.patch.object(config, "llm_is_cloud", return_value=True), \
             mock.patch.object(llm, "_has_owned_backend", return_value=False), \
             mock.patch.object(llm, "_stop_backend") as stop, \
             mock.patch.object(llm, "_backend_state_logged", ""):
            llm.reconcile_backend()
        stop.assert_not_called()

    def test_outside_window_does_not_kill_unowned_port_listener(self):
        from app import config, llm, pipeline
        with mock.patch.object(config, "llm_is_cloud", return_value=False), \
             mock.patch.object(config, "agg_active", return_value=False), \
             mock.patch.object(config, "LLM_SERVED_ID", "/tmp/our-model"), \
             mock.patch.object(pipeline, "any_running", return_value=False), \
             mock.patch.object(llm, "_backend_running", return_value=True), \
             mock.patch.object(llm, "_has_owned_backend", return_value=False), \
             mock.patch.object(llm, "_port_listener_is_ours", return_value=False), \
             mock.patch.object(llm, "_stop_backend") as stop, \
             mock.patch.object(llm, "_backend_state_logged", ""):
            llm.reconcile_backend()
        stop.assert_not_called()

    def test_outside_window_stops_owned_backend(self):
        from app import config, llm, pipeline
        with mock.patch.object(config, "llm_is_cloud", return_value=False), \
             mock.patch.object(config, "agg_active", return_value=False), \
             mock.patch.object(config, "LLM_SERVED_ID", "/tmp/our-model"), \
             mock.patch.object(pipeline, "any_running", return_value=False), \
             mock.patch.object(llm, "_backend_running", return_value=True), \
             mock.patch.object(llm, "_has_owned_backend", return_value=True), \
             mock.patch.object(llm, "_port_listener_is_ours", return_value=True), \
             mock.patch.object(llm, "_stop_backend") as stop, \
             mock.patch.object(llm, "_backend_state_logged", ""):
            llm.reconcile_backend()
        stop.assert_called_once_with(allow_port_fallback=True)

    def test_stop_refuses_unrelated_pid_file_process(self):
        from app import config, llm
        with tempfile.TemporaryDirectory() as d:
            with mock.patch.object(config, "LOGS_DIR", pathlib.Path(d)), \
                 mock.patch.object(llm, "_backend_proc", None), \
                 mock.patch.object(llm, "_pid_is_llm_backend", return_value=False), \
                 mock.patch.object(llm, "_terminate_pid") as term:
                (pathlib.Path(d) / "llm-backend.pid").write_text("424242\n")
                llm._stop_backend(allow_port_fallback=False)
            term.assert_not_called()
            self.assertFalse((pathlib.Path(d) / "llm-backend.pid").exists())

    def test_shutdown_only_stops_owned_backend(self):
        from app import llm
        with mock.patch.object(llm, "_has_owned_backend", return_value=False), \
             mock.patch.object(llm, "_stop_backend") as stop:
            llm.stop_backend_for_shutdown()
        stop.assert_not_called()
        with mock.patch.object(llm, "_has_owned_backend", return_value=True), \
             mock.patch.object(llm, "_stop_backend") as stop:
            llm.stop_backend_for_shutdown()
        stop.assert_called_once_with(allow_port_fallback=False)


class BackendLogRotation(unittest.TestCase):
    """llm.log 必须真的按 20MB×5 轮转（用小阈值验证文件级轮转链）。"""

    def test_rotating_handler_creates_backup_and_caps_size(self):
        import logging
        from app import config, llm

        lg = logging.getLogger("dh.llm.backend")
        old_handlers = list(lg.handlers)
        old_dir = config.LOGS_DIR
        old_max = llm._LLM_LOG_MAX_BYTES
        old_count = llm._LLM_LOG_BACKUP_COUNT
        old_obj = llm._backend_logger_obj
        try:
            for h in old_handlers:
                lg.removeHandler(h)
                h.close()
            llm._backend_logger_obj = None
            with tempfile.TemporaryDirectory() as d:
                config.LOGS_DIR = pathlib.Path(d)
                llm._LLM_LOG_MAX_BYTES = 512
                llm._LLM_LOG_BACKUP_COUNT = 2
                logger = llm._get_backend_logger()
                rot = [h for h in logger.handlers
                       if isinstance(h, logging.handlers.RotatingFileHandler)]
                self.assertEqual(len(rot), 1)
                self.assertEqual(rot[0].maxBytes, 512)
                self.assertEqual(rot[0].backupCount, 2)
                for i in range(30):
                    logger.info("line-%02d %s", i, "x" * 80)
                for h in logger.handlers:
                    h.flush()
                log = pathlib.Path(d) / "llm.log"
                self.assertTrue(log.exists())
                self.assertTrue((pathlib.Path(d) / "llm.log.1").exists())
                # 活动文件不超过 maxBytes，备份数量不超过 backupCount
                self.assertLessEqual(log.stat().st_size, 512 + 256)
                self.assertFalse((pathlib.Path(d) / "llm.log.3").exists())
                self.assertGreater((pathlib.Path(d) / "llm.log.1").stat().st_size, 0)
        finally:
            for h in list(lg.handlers):
                lg.removeHandler(h)
                h.close()
            config.LOGS_DIR = old_dir
            llm._LLM_LOG_MAX_BYTES = old_max
            llm._LLM_LOG_BACKUP_COUNT = old_count
            llm._backend_logger_obj = old_obj


class AdapterPathTests(unittest.TestCase):
    """DH_LLM_ADAPTER_PATH 解析与 OpenAI 请求体 adapters 字段。"""

    def test_active_adapter_path_rules(self):
        from app import llm
        with tempfile.TemporaryDirectory() as td:
            d = pathlib.Path(td)
            (d / "adapter_config.json").write_text("{}")
            (d / "adapters.safetensors").write_bytes(b"x")
            with mock.patch.object(config, "LLM_BACKEND", "mlx"), \
                    mock.patch.object(config, "LLM_PROVIDER", "local"), \
                    mock.patch.object(config, "LLM_ADAPTER_PATH", str(d)):
                self.assertEqual(llm._active_adapter_path(), str(d))
            with mock.patch.object(config, "LLM_BACKEND", "llama"), \
                    mock.patch.object(config, "LLM_PROVIDER", "local"), \
                    mock.patch.object(config, "LLM_ADAPTER_PATH", str(d)):
                self.assertEqual(llm._active_adapter_path(), "")
            with mock.patch.object(config, "LLM_BACKEND", "mlx"), \
                    mock.patch.object(config, "LLM_PROVIDER", "local"), \
                    mock.patch.object(config, "LLM_ADAPTER_PATH", str(d / "missing")):
                self.assertEqual(llm._active_adapter_path(), "")

    def test_chat_openai_adapters_field(self):
        import json as _json
        from app import llm

        class _Resp:
            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

            def read(self):
                return _json.dumps({"choices": [{"message": {"content": "ok"}}]}).encode()

        captured = []

        class _Opener:
            def open(self, req, timeout=0):
                captured.append(_json.loads(req.data.decode("utf-8")))
                return _Resp()

        with tempfile.TemporaryDirectory() as td:
            d = pathlib.Path(td)
            (d / "adapter_config.json").write_text("{}")
            (d / "adapters.safetensors").write_bytes(b"x")
            for adir, expect_field in [(str(d), True), (str(d / "bad"), False)]:
                captured.clear()
                with mock.patch.object(config, "LLM_BACKEND", "mlx"), \
                        mock.patch.object(config, "LLM_PROVIDER", "local"), \
                        mock.patch.object(config, "LLM_BASE_URL", "http://127.0.0.1:1249/v1"), \
                        mock.patch.object(config, "LLM_SERVED_ID", "/fake/model"), \
                        mock.patch.object(config, "LLM_ADAPTER_PATH", adir), \
                        mock.patch.object(llm, "_opener", return_value=_Opener()):
                    got = llm._chat_openai("sys", "user")
                    self.assertEqual(got, "ok")
                self.assertEqual(len(captured), 1)
                if expect_field:
                    self.assertEqual(captured[0].get("adapters"), str(d))
                else:
                    self.assertNotIn("adapters", captured[0])


if __name__ == "__main__":
    unittest.main(verbosity=2)


class PipelineFinalPreservation(unittest.TestCase):
    """v0.0.19：runner 到自动补跑上限时，排队中的 final_pass 不能被丢掉。"""

    @staticmethod
    def _plan(round_no, pending, final_ran=False, extra=False):
        from app import pipeline
        return pipeline._plan_next_round(round_no, 3, pending, final_ran, extra)

    def test_done_when_no_pending(self):
        self.assertEqual(self._plan(0, None), "done")

    def test_rerun_before_cap(self):
        self.assertEqual(self._plan(0, (True, False, False)), "rerun")
        self.assertEqual(self._plan(2, (True, True, False)), "rerun")

    def test_final_survives_cap(self):
        self.assertEqual(self._plan(3, (True, True, False), final_ran=False), "final")

    def test_final_not_duplicated(self):
        self.assertEqual(self._plan(3, (True, True, False), final_ran=True), "drop")
        self.assertEqual(self._plan(3, (True, True, False), final_ran=False, extra=True), "drop")

    def test_non_final_dropped_at_cap(self):
        self.assertEqual(self._plan(3, (True, False, False)), "drop")


class PipelineFinalPassAlwaysRuns(unittest.TestCase):
    """v0.0.19：final_pass 即使没有新段/关闭重转，也必须执行清理与 mark_final。"""

    def test_final_pass_marks_final_without_new_segments(self):
        from app import pipeline

        with mock.patch.object(pipeline.config, "is_valid_date", return_value=True), \
                mock.patch.object(pipeline.config, "ASR_FINAL_REWRITE", False), \
                mock.patch.object(pipeline.store, "segments_of_date", return_value=[]), \
                mock.patch.object(pipeline.store, "get_report", return_value=None), \
                mock.patch.object(pipeline.store, "upsert_report") as upsert, \
                mock.patch.object(pipeline.store, "cleanup_audio_files") as cleanup, \
                mock.patch.object(pipeline.store, "mark_final") as mark_final, \
                mock.patch.object(pipeline, "_backup_text") as backup:
            ok = pipeline.run_for_date(
                "2026-12-16", with_llm=False, final_pass=True, tenant="utest")
        self.assertTrue(ok)
        cleanup.assert_called_once()
        mark_final.assert_called_once()
        self.assertGreaterEqual(upsert.call_count, 1)
        backup.assert_called_once()


class SummaryBlockCache(unittest.TestCase):
    """v0.0.19：总结时间块缓存命中、空结果不缓存。"""

    def setUp(self):
        from app import llm
        self.llm = llm
        self._saved = (
            llm._summary_cache.copy(), llm._summary_cache_loaded,
            llm._summary_cache_dirty,
        )
        llm._summary_cache.clear()
        llm._summary_cache_loaded = True
        llm._summary_cache_dirty = False

    def tearDown(self):
        llm = self.llm
        llm._summary_cache.clear()
        llm._summary_cache.update(self._saved[0])
        llm._summary_cache_loaded = self._saved[1]
        llm._summary_cache_dirty = self._saved[2]

    def test_non_empty_result_cached(self):
        with mock.patch.object(self.llm, "_chat", return_value="要点A") as chat:
            r1 = self.llm._summary_one_cached("10:00-10:10", "块文本", "提示")
            r2 = self.llm._summary_one_cached("10:00-10:10", "块文本", "提示")
        self.assertEqual(r1, "要点A")
        self.assertEqual(r2, "要点A")
        self.assertEqual(chat.call_count, 1)

    def test_empty_result_not_cached(self):
        with mock.patch.object(self.llm, "_chat", return_value="") as chat:
            self.llm._summary_one_cached("10:00-10:10", "块文本2", "提示")
            self.llm._summary_one_cached("10:00-10:10", "块文本2", "提示")
        self.assertEqual(chat.call_count, 2)

    def test_prompt_change_invalidates_key(self):
        k1 = self.llm._summary_key("同一块")
        with mock.patch.object(self.llm, "perblock_system", return_value="changed-prompt"):
            k2 = self.llm._summary_key("同一块")
        self.assertNotEqual(k1, k2)


class FunAsrNanoIncompleteModelGuard(unittest.TestCase):
    """v0.0.20：缺少 vocab.json 或 merges.txt 的 FunASR-Nano 目录必须在调用 C++
    前降级，否则 sherpa-onnx 初始化会 exit(255) 杀掉整个服务进程（2026-12-17 实测）。"""

    def _check_missing(self, missing_name):
        import tempfile
        from pathlib import Path
        from app import asr

        saved_failed = set(asr._failed)
        asr._failed.clear()
        try:
            with tempfile.TemporaryDirectory() as td:
                d = Path(td)
                tok = d / "Qwen3-0.6B"
                tok.mkdir()
                for name in ("encoder_adaptor.int8.onnx", asr.config.FUNASR_NANO_LLM,
                             "embedding.int8.onnx"):
                    (d / name).write_bytes(b"x")
                for name in ("vocab.json", "merges.txt"):
                    if name != missing_name:
                        (tok / name).write_bytes(b"{}")
                with mock.patch.object(asr.config, "FUNASR_NANO_DIR", d):
                    self.assertIsNone(asr._transcribe_funasr_nano(Path("missing.wav")))
                self.assertIn("funasr_nano", asr._failed)
        finally:
            asr._failed.clear()
            asr._failed.update(saved_failed)

    def test_missing_vocab_falls_back_without_crashing(self):
        self._check_missing("vocab.json")

    def test_missing_merges_falls_back_without_crashing(self):
        self._check_missing("merges.txt")


class IdleModelReap(unittest.TestCase):
    """v0.0.21：流水线模型空闲回收。进程内释放只是回退路径；正常走 model_rpc
    子进程，空闲后整进程退出才能回收 sherpa-onnx/ORT 不归还的 RSS。"""

    def test_asr_release_only_when_idle(self):
        import time
        from app import asr

        with mock.patch.object(asr, "_recognizers", {"x": object()}), \
                mock.patch.object(asr, "_last_used", time.monotonic()):
            self.assertEqual(asr.release_if_idle(60), 0)
        with mock.patch.object(asr, "_recognizers", {"x": object()}), \
                mock.patch.object(asr, "_last_used", 0.0):
            self.assertEqual(asr.release_if_idle(60), 1)

    def test_tag_release_only_when_idle(self):
        import time
        from app import audio_tagging

        with mock.patch.object(audio_tagging, "_tagger", object()), \
                mock.patch.object(audio_tagging, "_last_used", time.monotonic()):
            self.assertFalse(audio_tagging.release_if_idle(60))
        with mock.patch.object(audio_tagging, "_tagger", object()), \
                mock.patch.object(audio_tagging, "_last_used", 0.0):
            self.assertTrue(audio_tagging.release_if_idle(60))

    def test_worker_reap_respects_idle(self):
        import time
        from app import model_rpc

        fake = mock.MagicMock()
        fake.poll.return_value = None
        with mock.patch.object(model_rpc, "_proc", fake), \
                mock.patch.object(model_rpc, "_last_used", time.monotonic()):
            self.assertFalse(model_rpc.reap_if_idle(60))
            fake.stdin.close.assert_not_called()
        with mock.patch.object(model_rpc, "_proc", fake), \
                mock.patch.object(model_rpc, "_last_used", 0.0), \
                mock.patch.object(model_rpc, "_stop_locked") as stop:
            self.assertTrue(model_rpc.reap_if_idle(60))
            stop.assert_called_once()


class LlmAvailableLocalMlx(unittest.TestCase):
    """v0.0.21：本地 MLX 的 available() 不走 /v1/models（会卡在 scan_cache_dir），
    改走 /health + 真实 chat 探测。"""

    def test_local_mlx_skips_models_endpoint(self):
        from app import llm

        class _Resp:
            status = 200

            def __enter__(self):
                return self

            def __exit__(self, *exc):
                return False

        seen = []

        def fake_open(req, timeout=0):
            seen.append(req.full_url)
            if req.full_url.endswith("/models"):
                raise AssertionError("mlx local 不应请求 /v1/models")
            return _Resp()

        opener = mock.MagicMock()
        opener.open.side_effect = fake_open
        with mock.patch.object(llm.config, "LLM_BACKEND", "mlx"), \
                mock.patch.object(llm.config, "llm_is_cloud", return_value=False), \
                mock.patch.object(llm.config, "llm_base_url",
                                  return_value="http://127.0.0.1:1235/v1"), \
                mock.patch.object(llm, "_opener", return_value=opener), \
                mock.patch.object(llm, "_probe_ok", return_value=True):
            self.assertTrue(llm.available())
        self.assertIn("http://127.0.0.1:1235/health", seen)


class ComputeCapability(unittest.TestCase):
    """v0.0.21：capability 以「配置了可用模型」判算力，不因 LLM 进程窗口外退出误报 storage。"""

    def test_configured_mlx_checks_model_dir(self):
        import pathlib
        import tempfile
        from app import llm

        with tempfile.TemporaryDirectory() as td, \
                mock.patch.object(llm.config, "llm_is_cloud", return_value=False), \
                mock.patch.object(llm.config, "LLM_BACKEND", "mlx"), \
                mock.patch.object(llm, "_model_dir", return_value=td):
            self.assertFalse(llm.configured())
            (pathlib.Path(td) / "config.json").write_text("{}", encoding="utf-8")
            self.assertTrue(llm.configured())

    def test_configured_cloud_requires_key(self):
        from app import llm

        with mock.patch.object(llm.config, "llm_is_cloud", return_value=True), \
                mock.patch.object(llm.config, "LLM_API_KEY", ""):
            self.assertFalse(llm.configured())
        with mock.patch.object(llm.config, "llm_is_cloud", return_value=True), \
                mock.patch.object(llm.config, "LLM_API_KEY", "k"):
            self.assertTrue(llm.configured())

    def test_reachable_mlx_uses_root_health(self):
        from app import llm

        class _Resp:
            status = 200

            def __enter__(self):
                return self

            def __exit__(self, *exc):
                return False

        seen = []

        def fake_open(req, timeout=0):
            seen.append(req.full_url)
            return _Resp()

        opener = mock.MagicMock()
        opener.open.side_effect = fake_open
        with mock.patch.object(llm.config, "llm_is_cloud", return_value=False), \
                mock.patch.object(llm.config, "LLM_BACKEND", "mlx"), \
                mock.patch.object(llm.config, "llm_base_url",
                                  return_value="http://127.0.0.1:1235/v1"), \
                mock.patch.object(llm, "_opener", return_value=opener):
            self.assertEqual(llm.reachable(), (True, "ready"))
        self.assertEqual(seen, ["http://127.0.0.1:1235/health"])

    def test_capability_compute_when_model_idle(self):
        from app import routes

        with mock.patch.object(routes, "_check_auth"), \
                mock.patch.object(routes.llm, "reachable", return_value=(False, "unreachable")), \
                mock.patch.object(routes.llm, "configured", return_value=True):
            r = routes.capability()
        self.assertEqual(r["tier"], "compute")
        self.assertTrue(r["llm"]["configured"])
        self.assertFalse(r["llm"]["ready"])


class CleanPromptSeparation(unittest.TestCase):
    """v0.0.22：清洗提示词不得混入行业 few-shot 提示。

    实测（2026-12-21）：`_industry_hint()` 结尾“其余一律原样保留”会把清洗指令压掉；
    同音错字由 `apply_industry_fixes()` 确定性命中，清洗提示词保持纯净。
    """

    def test_clean_system_has_no_industry_retain_clause(self):
        from app import llm

        sys = llm.clean_system()
        self.assertNotIn("行业术语表", sys)
        self.assertNotIn("其余一律原样保留", sys)
        self.assertIn("逐字删除所有语气词", sys)


class FinalCleanupKeepsUnprocessed(unittest.TestCase):
    """2026-12-22：终稿清理只删已处理段的 wav。

    12-21 实测：终稿轮期间新传的 76 段（processed=0）音频被整日清理删掉，
    随后增量轮因缺文件被标 processed=1/text=''——转写永久丢失。
    """

    TID = "utest"

    @classmethod
    def setUpClass(cls):
        try:
            tenants.add(cls.TID, "单测租户")
        except ValueError:
            pass

    def test_cleanup_only_processed_files(self):
        t = tenants.resolve(self.TID)
        d = t.audio_dir / "2026-12-22"
        d.mkdir(parents=True, exist_ok=True)
        done_wav = d / "9201.wav"
        pend_wav = d / "9202.wav"
        done_wav.write_bytes(b"RIFF0000WAVEdone")
        pend_wav.write_bytes(b"RIFF0000WAVEpend")
        store.upsert_segment(seg_id=9201, session_id=1, date="2026-12-22",
                             start_offset_ms=1797840000000, duration_ms=5000,
                             speech_ratio=0.9, path=str(done_wav), tenant=self.TID)
        store.mark_segment_processed(9201, "已处理的段", None, tenant=self.TID)
        store.upsert_segment(seg_id=9202, session_id=1, date="2026-12-22",
                             start_offset_ms=1797840100000, duration_ms=5000,
                             speech_ratio=0.9, path=str(pend_wav), tenant=self.TID)
        store.cleanup_audio_files("2026-12-22", tenant=self.TID)
        self.assertFalse(done_wav.exists(), "processed 段的 wav 应被清理")
        self.assertTrue(pend_wav.exists(), "未处理新段的 wav 绝不能被终稿清理删除")
        row = store.get_segment_row(9202, tenant=self.TID)
        self.assertEqual(row["processed"], 0)
        self.assertEqual(row["text"], "")
        self.assertEqual(row["path"], str(pend_wav))
        # 收尾：清掉测试 wav
        pend_wav.unlink(missing_ok=True)


class VoiceprintSelfThreshold(unittest.TestCase):
    """2026-12-22：本人专属阈值 0.48（短音频本人相似度 0.49–0.74），其他具名角色仍 0.6。"""

    def _match(self, v, anchors, ref=None):
        from unittest import mock
        from app import voiceprint, config

        with mock.patch.object(config, "SELF_VOICEPRINT_THRESHOLD", 0.48), \
                mock.patch.object(config, "NAMED_VOICEPRINT_THRESHOLD", 0.6), \
                mock.patch.object(config, "SELF_ALIASES", {"本人", "测试昵称"}), \
                mock.patch.object(config, "SELF_LABEL", "本人"):
            return voiceprint._match_identity(v, anchors, ref)

    def test_self_alias_matches_below_generic_threshold(self):
        import math
        # 与 self 锚点余弦 = 0.5（< 0.6，>= 0.48）→ 本人
        v = [0.5, math.sqrt(1 - 0.25), 0.0]
        self.assertEqual(self._match(v, {"测试昵称": [[1.0, 0.0, 0.0]]}, None), "本人")

    def test_self_below_self_threshold_is_unmatched(self):
        import math
        v = [0.4, math.sqrt(1 - 0.16), 0.0]
        self.assertEqual(self._match(v, {"测试昵称": [[1.0, 0.0, 0.0]]}, None), "")

    def test_other_named_role_wins_when_higher(self):
        # v 与 self 0.45、与同事甲锚点 0.89 → 应优先同事甲
        v = [0.45, 0.893, 0.0]
        anchors = {"测试昵称": [[1.0, 0.0, 0.0]], "同事甲": [[0.0, 1.0, 0.0]]}
        self.assertEqual(self._match(v, anchors, None), "同事甲")


class PhoneTelemetryAndProvisionalText(unittest.TestCase):
    """0.1.8 手机远程遥测与窗口外临时文本入库的回归测试。"""

    TID = "utphone"

    @classmethod
    def setUpClass(cls):
        try:
            tenants.add(cls.TID, "遥测测试空间")
        except ValueError:
            pass

    def test_ingest_dedup_ack_and_status(self):
        from app import phone_diag
        body = {
            "install_key": "inst-phone-1",
            "device_label": "测试机",
            "status": {"capture_running": True, "battery_opt_ignored": True},
            "events": [
                {"id": 10, "at": 1798420000000, "type": "CAPTURE_STARTED", "detail": "session=1"},
                {"id": 11, "at": 1798420001000, "type": "MIC_SILENCED", "detail": "system"},
            ],
        }
        r1 = phone_diag.ingest_telemetry(self.TID, body)
        self.assertTrue(r1["ok"])
        self.assertEqual(r1["acked_event_id"], 11)
        # 重传同批事件（网络重试）不得重复入库
        r2 = phone_diag.ingest_telemetry(self.TID, body)
        self.assertEqual(r2["acked_event_id"], 11)
        rows = store._query(
            "SELECT * FROM phone_event WHERE install_key=?", ("inst-phone-1",), tenant=self.TID,
        )
        self.assertEqual(len(rows), 2)
        st = store._query_one(
            "SELECT * FROM phone_status WHERE install_key=?", ("inst-phone-1",), tenant=self.TID,
        )
        self.assertIsNotNone(st)
        self.assertEqual(st["device_label"], "测试机")

    def test_assess_phone_flags_mic_silenced_and_stall(self):
        from app import phone_diag
        now = 1_800_000_000.0
        lv1, iss1 = phone_diag.assess_phone(now - 10, {
            "capture_running": True, "mic_silenced": True, "battery_opt_ignored": True,
        }, now)
        self.assertEqual(lv1, "crit")
        self.assertTrue(any("静音" in s for s in iss1))

        lv2, iss2 = phone_diag.assess_phone(now - 10, {
            "capture_running": True, "audio_read_age_ms": 30000, "battery_opt_ignored": True,
        }, now)
        self.assertEqual(lv2, "crit")

        lv3, iss3 = phone_diag.assess_phone(now - 10, {
            "capture_running": True, "battery_opt_ignored": False,
        }, now)
        self.assertEqual(lv3, "warn")

    def test_compute_gaps_filters_overnight(self):
        from app import phone_diag
        base = 1798400000000  # epoch ms
        rows = [
            {"start_offset_ms": base, "duration_ms": 5000, "src_seg_id": 1, "session_id": 1},
            # 2 分钟后 -> 空洞 1（2min，若阈值 10min 不命中；这里用 5min 间隔制造命中）
        ]
        # 构造一段 15 分钟空洞与一段 8 小时夜间空洞
        rows = [
            {"start_offset_ms": base, "duration_ms": 10_000, "src_seg_id": 1, "session_id": 1},
            {"start_offset_ms": base + 10_000 + 15 * 60_000, "duration_ms": 10_000, "src_seg_id": 2, "session_id": 1},
            {"start_offset_ms": base + 8 * 3600_000, "duration_ms": 10_000, "src_seg_id": 3, "session_id": 2},
        ]
        gaps = phone_diag.compute_gaps(rows, gap_min_ms=10 * 60_000)
        self.assertEqual(len(gaps), 1)
        self.assertAlmostEqual(gaps[0]["minutes"], 15.0, places=2)
        self.assertFalse(gaps[0]["session_changed"])

    def test_provisional_local_text_and_mac_priority(self):
        seg_id = 888001
        # 新段：带手机本地临时稿 -> text 与 speaker_label 立即可见，processed 仍为 0
        store.upsert_segment(
            seg_id=seg_id, session_id=9, date="2026-12-28",
            start_offset_ms=1798420000000, duration_ms=5000,
            speech_ratio=0.8, path="/tmp/888001.wav", tenant=self.TID,
            local_text="大家好我是临时转写", local_speaker="他人",
        )
        row = store._query_one("SELECT * FROM uploaded_segment WHERE seg_id=?", (seg_id,), tenant=self.TID)
        self.assertEqual(row["text"], "大家好我是临时转写")
        self.assertEqual(row["speaker_label"], "他人")
        self.assertEqual(row["processed"], 0)

        # Mac 正式处理覆盖 text/speaker_label/processed
        store.mark_segment_processed(seg_id, "Mac正式转写结果", True, tenant=self.TID)
        store._write("UPDATE uploaded_segment SET speaker_label=? WHERE seg_id=?",
                     ("本人", seg_id), tenant=self.TID)

        # 之后手机重传同一 WAV 并带本地临时稿：绝不能覆盖 Mac 已处理结果
        store.upsert_segment(
            seg_id=seg_id, session_id=9, date="2026-12-28",
            start_offset_ms=1798420000000, duration_ms=5000,
            speech_ratio=0.8, path="/tmp/888001.wav", tenant=self.TID,
            local_text="旧手机临时稿不应覆盖", local_speaker="他人",
        )
        row2 = store._query_one("SELECT * FROM uploaded_segment WHERE seg_id=?", (seg_id,), tenant=self.TID)
        self.assertEqual(row2["text"], "Mac正式转写结果")
        self.assertEqual(row2["speaker_label"], "本人")
        self.assertEqual(row2["processed"], 1)


class PhoneOtaUpdateTests(unittest.TestCase):
    """0.1.10 团队 OTA：APK 版本解析、Range、推送条件与遥测携带指令。"""

    TID = "utota"

    @classmethod
    def setUpClass(cls):
        try:
            tenants.add(cls.TID, "OTA 测试空间")
        except ValueError:
            pass

    def _make_dummy_axml_apk(self, path: pathlib.Path, vc: int, vn: str) -> None:
        import struct, zipfile
        # 1) UTF-8 字符串池：["manifest", "versionCode", "versionName", vn]
        strs = ["manifest", "versionCode", "versionName", vn]
        encoded = []
        for s in strs:
            b = s.encode("utf-8")
            # ASCII 长度 <128 -> 单字节 u16len / bytelen
            encoded.append(bytes([len(s), len(b)]) + b + b"\x00")
        offsets = []
        blob = bytearray()
        for e in encoded:
            offsets.append(len(blob))
            blob.extend(e)
        while len(blob) % 4 != 0:
            blob.append(0)
        sc = len(strs)
        strings_start = 28 + 4 * sc
        csize = strings_start + len(blob)
        hdr = struct.pack("<HH6I", 0x0001, 28, csize, sc, 0, 0x100, strings_start, 0)
        # struct "<HH6I" 共 28 字节
        pool = hdr + b"".join(struct.pack("<I", o) for o in offsets) + bytes(blob)

        # 2) 资源映射块（可省略，保持空映射块 0x0180 更标准）
        rmap = struct.pack("<HHI", 0x0180, 8, 8)

        # 3) start element (0x0102) 包在 zip 里
        # ResXMLTree_node(16B) + attrExt头: ns(4)+name(4) -> 24B 处是 attributeStart(2), attributeSize(2), attributeCount(2), id/class/style(6B)
        def attr(aname_idx, raw_idx, dtype, data):
            return struct.pack("<IIIHBBI", 0xFFFFFFFF, aname_idx, raw_idx, 8, 0, dtype, data)

        a_vc = attr(1, 0xFFFFFFFF, 0x10, vc)          # TYPE_INT_DEC
        a_vn = attr(2, 3, 0x03, 3)                     # TYPE_STRING -> string pool index 3
        attrs = a_vc + a_vn
        attr_ext = struct.pack("<II6H", 0xFFFFFFFF, 0, 20, 20, 2, 0, 0, 0)
        node_hdr = struct.pack("<HHIII", 0x0102, 16, 16 + len(attr_ext) + len(attrs), 1, 0xFFFFFFFF)
        se = node_hdr + attr_ext + attrs
        xml_hdr = struct.pack("<HHI", 0x0003, 8, 8 + len(pool) + len(rmap) + len(se))
        axml = xml_hdr + pool + rmap + se
        with zipfile.ZipFile(path, "w") as z:
            z.writestr("AndroidManifest.xml", axml)
        # 补齐到非空文件字节（服务端只读 manifest 解析）
        return path

    def test_parse_apk_version_from_axml(self):
        from app import phone_update
        tmp = pathlib.Path(_TMP) / "ota_ver_test.apk"
        self._make_dummy_axml_apk(tmp, 155, "0.1.10")
        vc, vn = phone_update.parse_apk_version(tmp)
        self.assertEqual(vc, 155)
        self.assertEqual(vn, "0.1.10")
        tmp.unlink(missing_ok=True)

    def test_range_parser_and_directive_rules(self):
        from app import phone_update
        self.assertEqual(phone_update.parse_range_header("bytes=10-19", 100), (10, 19))
        self.assertEqual(phone_update.parse_range_header("bytes=90-", 100), (90, 99))
        self.assertEqual(phone_update.parse_range_header("bytes=-10", 100), (90, 99))
        self.assertIsNone(phone_update.parse_range_header("bytes=200-", 100))
        self.assertIsNone(phone_update.parse_range_header("bytes=abc", 100))

        odir = phone_update._ota_dir(self.TID)
        apk = odir / "pkg_155.apk"
        apk.write_bytes(b"PK\x03\x04-dummy-ota-bytes" * 100)
        m = {
            "version_code": 155, "version_name": "0.1.10", "sha256": "ab" * 32,
            "size_bytes": apk.stat().st_size, "filename": "pkg_155.apk",
            "enabled": True, "auto_prompt": True, "target_install_keys": [], "note": "", "published_at": 1.0,
        }
        phone_update._save_manifest(self.TID, m)
        try:
            self.assertIsNotNone(phone_update.directive_for(self.TID, "inst-1", 154))
            self.assertIsNone(phone_update.directive_for(self.TID, "inst-1", 155))
            # 定向仅 inst-target 时其它设备不收
            m["target_install_keys"] = ["inst-target"]
            phone_update._save_manifest(self.TID, m)
            self.assertIsNone(phone_update.directive_for(self.TID, "inst-1", 154))
            self.assertIsNotNone(phone_update.directive_for(self.TID, "inst-target", 154))
            # 关闭开关
            m["enabled"] = False
            phone_update._save_manifest(self.TID, m)
            self.assertIsNone(phone_update.directive_for(self.TID, "inst-target", 154))
        finally:
            phone_update._manifest_path(self.TID).unlink(missing_ok=True)
            apk.unlink(missing_ok=True)

    def test_telemetry_carries_update_directive(self):
        import asyncio
        from app import phone_update, phone_diag, config
        old_token = config.TOKEN
        config.TOKEN = ""
        odir = phone_update._ota_dir(self.TID)
        apk = odir / "pkg_155.apk"
        apk.write_bytes(b"PK\x03\x04-dummy" * 200)
        m = {
            "version_code": 155, "version_name": "0.1.10", "sha256": "cd" * 32,
            "size_bytes": apk.stat().st_size, "filename": "pkg_155.apk",
            "enabled": True, "auto_prompt": True, "target_install_keys": [], "note": "测试推送", "published_at": 1.0,
        }
        phone_update._save_manifest(self.TID, m)
        try:
            body = {
                "install_key": "inst-ota-push", "device_label": "设备A",
                "status": {"version_code": 154, "capture_running": True}, "events": [],
            }
            res = asyncio.run(phone_diag.post_telemetry(
                body=body, authorization=None, x_tenant=self.TID, x_install_id="inst-ota-push",
            ))
            self.assertTrue(res["ok"])
            self.assertIsNotNone(res["update"])
            self.assertEqual(res["update"]["version_code"], 155)
            self.assertEqual(res["update"]["sha256"], "cd" * 32)

            # 手机已是 155 -> 不再下发更新
            body["status"]["version_code"] = 155
            res2 = asyncio.run(phone_diag.post_telemetry(
                body=body, authorization=None, x_tenant=self.TID, x_install_id="inst-ota-push",
            ))
            self.assertIsNone(res2["update"])
        finally:
            config.TOKEN = old_token
            phone_update._manifest_path(self.TID).unlink(missing_ok=True)
            apk.unlink(missing_ok=True)


class WhisperFallbackGuardTests(unittest.TestCase):
    """0.1.12 whisper.cpp 回退的声能门槛、命令护栏与超时回收测试。"""

    def setUp(self):
        import wave
        self._saved = {
            k: getattr(config, k) for k in (
                "WHISPER_CPP_BIN", "WHISPER_MODEL", "WHISPER_TIMEOUT", "WHISPER_THREADS",
                "WHISPER_MIN_RMS", "WHISPER_PROMPT", "ASR_PROMPT",
            ) if hasattr(config, k)
        }
        self._saved["ASR_PROMPT"] = config.ASR_PROMPT
        self.dir = pathlib.Path(tempfile.mkdtemp(prefix="whisper-guard-"))
        self.sil = self._make_wav("sil.wav", lambda t: 0)
        self.noise = self._make_wav("noise.wav", lambda i: 110 * ((i % 3) - 1))
        self.speech = self._make_wav("speech.wav", None, sine_amp=6000)

    def _make_wav(self, name, fn, sine_amp=0):
        import wave, math, struct
        p = self.dir / name
        with wave.open(str(p), "wb") as w:
            w.setnchannels(1); w.setsampwidth(2); w.setframerate(16000)
            frames = bytearray()
            for i in range(16000):
                v = int(sine_amp * math.sin(2 * math.pi * 220 * i / 16000)) if sine_amp else (fn(i) if fn else 0)
                frames.extend(struct.pack("<h", v))
            w.writeframes(bytes(frames))
        return p

    def tearDown(self):
        import shutil
        shutil.rmtree(self.dir, ignore_errors=True)
        for k, v in self._saved.items():
            setattr(config, k, v)

    def test_silence_and_low_noise_skipped_without_spawning_process(self):
        from app import asr
        config.WHISPER_CPP_BIN = "whisper-cli"
        config.WHISPER_MODEL = "/fake/model.bin"
        config.WHISPER_MIN_RMS = 150
        with mock.patch("app.asr.subprocess.Popen") as popen:
            self.assertEqual(asr._transcribe_whisper_cpp(self.sil), "")
            self.assertEqual(asr._transcribe_whisper_cpp(self.noise), "")
            popen.assert_not_called()

    def test_speech_command_flags_and_output_parsing(self):
        from app import asr
        config.WHISPER_CPP_BIN = "whisper-cli"
        config.WHISPER_MODEL = "/fake/model.bin"
        config.WHISPER_MIN_RMS = 150
        config.WHISPER_THREADS = 4
        config.WHISPER_TIMEOUT = 120
        config.ASR_PROMPT = "智能家居 调光 窗帘"
        fake_out = "[00:00:00.000 --> 00:00:01.000]  智能窗帘\n[00:00:01.000 --> 00:00:02.000]  可以远程控制\n"

        class FakeProc:
            pid = 4242
            returncode = 0
            def __init__(self, cmd, **kw):
                self.cmd = cmd
                self.kw = kw
            def communicate(self, timeout=None):
                return fake_out, ""

        with mock.patch("app.asr.subprocess.Popen", side_effect=lambda cmd, **kw: FakeProc(cmd, **kw)) as m_pop:
            got = asr._transcribe_whisper_cpp(self.speech)
        self.assertEqual(got, "智能窗帘\n可以远程控制")
        cmd = m_pop.call_args[0][0]
        self.assertIn("-mc", cmd)
        self.assertEqual(cmd[cmd.index("-mc") + 1], "0")
        self.assertIn("-t", cmd)
        self.assertEqual(cmd[cmd.index("-t") + 1], "4")
        self.assertIn("--prompt", cmd)
        self.assertEqual(cmd[cmd.index("--prompt") + 1], "智能家居 调光 窗帘")
        self.assertIn("-l", cmd)

    def test_timeout_kills_process_group_and_reaps(self):
        from app import asr
        import subprocess as sp
        config.WHISPER_CPP_BIN = "whisper-cli"
        config.WHISPER_MODEL = "/fake/model.bin"
        config.WHISPER_MIN_RMS = 150
        config.WHISPER_TIMEOUT = 20

        class HangingProc:
            pid = 987654
            returncode = -9
            calls = 0
            def __init__(self, cmd, **kw):
                assert kw.get("start_new_session") is True
            def communicate(self, timeout=None):
                self.calls += 1
                if self.calls == 1:
                    raise sp.TimeoutExpired(cmd="whisper-cli", timeout=timeout)
                return "", ""

        fake = HangingProc
        timeout = 20
        with mock.patch("app.asr.subprocess.Popen", side_effect=lambda cmd, **kw: fake(cmd, **kw)), \
                mock.patch("app.asr.os.killpg") as m_killpg:
            got = asr._transcribe_whisper_cpp(self.speech)
        self.assertEqual(got, "")
        m_killpg.assert_called_once_with(987654, __import__("signal").SIGKILL)

    def test_language_guard_uses_whisper_alt_result(self):
        from app import asr
        speech_text = "今天客厅的灯光已经调好了，请大家看一下效果。"
        config.WHISPER_MODEL = "/fake/model.bin"
        with mock.patch.object(asr, "_transcribe_sensevoice", return_value="もうすぐ ここを よろしく"), \
                mock.patch.object(asr.config, "ASR_BACKEND_INCREMENTAL", "sensevoice"), \
                mock.patch.object(asr, "_transcribe_whisper_cpp", return_value=speech_text):
            got = asr._transcribe_raw(pathlib.Path("/tmp/dummy.wav"), stage="incremental")
        self.assertEqual(got, speech_text)


class ModelBackendUpgradeTests(unittest.TestCase):
    """0.2.0 新模型后端与内存安全护栏回归测试（全 mock，不拉起真实大模型）。"""

    def _mk_qwen3_dir(self, root: pathlib.Path, missing: str | None = None) -> pathlib.Path:
        d = root / "qwen3"
        for rel in ("conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx",
                   "tokenizer/vocab.json", "tokenizer/merges.txt"):
            p = d / rel
            p.parent.mkdir(parents=True, exist_ok=True)
            if rel != missing:
                p.write_bytes(b"x")
        return d

    def test_qwen3_ready_requires_all_files_nonempty(self):
        from app import asr, model_rpc  # noqa: F401
        with tempfile.TemporaryDirectory() as td:
            d = self._mk_qwen3_dir(pathlib.Path(td))
            with mock.patch.object(asr.config, "QWEN3_ASR_DIR", str(d)):
                self.assertTrue(asr._qwen3_ready())
            d2 = self._mk_qwen3_dir(pathlib.Path(td) / "bad", missing="tokenizer/vocab.json")
            with mock.patch.object(asr.config, "QWEN3_ASR_DIR", str(d2)):
                self.assertFalse(asr._qwen3_ready())
                self.assertIsNone(asr._transcribe_qwen3_asr(pathlib.Path("a.wav")))

    def test_hotwords_csv_conversion_for_sherpa(self):
        from app import asr
        with mock.patch.object(asr.config, "ASR_HOTWORDS", "星光网关  KNX  亖米"):
            self.assertEqual(asr._hotwords_csv(), "星光网关,KNX,亖米")
        with mock.patch.object(asr.config, "ASR_HOTWORDS", ""):
            self.assertEqual(asr._hotwords_csv(), "")

    def test_funasr_nano_receives_comma_hotwords(self):
        from app import asr
        fake_rec = mock.MagicMock()
        fake_sherpa = mock.MagicMock()
        fake_sherpa.OfflineRecognizer.from_funasr_nano.return_value = fake_rec
        with tempfile.TemporaryDirectory() as td:
            d = pathlib.Path(td)
            for rel in ("encoder_adaptor.int8.onnx", "embedding.int8.onnx", "Qwen3-0.6B/vocab.json", "Qwen3-0.6B/merges.txt"):
                p = d / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_bytes(b"x")
            (d / asr.config.FUNASR_NANO_LLM).write_bytes(b"x")
            with mock.patch.dict("sys.modules", {"sherpa_onnx": fake_sherpa}), \
                    mock.patch.object(asr.config, "FUNASR_NANO_DIR", d), \
                    mock.patch.object(asr.config, "ASR_HOTWORDS", "KNX 星光网关"), \
                    mock.patch.object(asr, "_recognizers", {}), \
                    mock.patch.object(asr, "_failed", set()), \
                    mock.patch.object(asr, "_decode", return_value="ok"):
                got = asr._transcribe_funasr_nano(pathlib.Path("a.wav"))
                self.assertEqual(got, "ok")
                kw = fake_sherpa.OfflineRecognizer.from_funasr_nano.call_args.kwargs
                self.assertEqual(kw["hotwords"], "KNX,星光网关")
                self.assertLessEqual(kw["max_new_tokens"], 512)

    def test_final_auto_prefers_qwen3_and_falls_back_to_funasr(self):
        from app import asr
        with mock.patch.object(asr.config, "ASR_BACKEND_FINAL", "auto"), \
                mock.patch.object(asr, "_qwen3_ready", return_value=True):
            self.assertEqual(asr._resolve_backend("final"), "qwen3_asr")
        with mock.patch.object(asr.config, "ASR_BACKEND_FINAL", "auto"), \
                mock.patch.object(asr, "_qwen3_ready", return_value=False):
            self.assertEqual(asr._resolve_backend("final"), "funasr_nano")
        # qwen3 returns None -> fallback to funasr_nano result
        with mock.patch.object(asr.config, "ASR_BACKEND_FINAL", "qwen3_asr"), \
                mock.patch.object(asr, "_transcribe_qwen3_asr", return_value=None), \
                mock.patch.object(asr, "_transcribe_funasr_nano", return_value="终稿文本"), \
                mock.patch.object(asr, "_failed", set()):
            self.assertEqual(asr._transcribe_raw(pathlib.Path("x.wav"), "final"), "终稿文本")

    def test_model_rpc_never_runs_models_in_parent_on_worker_failure(self):
        from app import model_rpc
        fallback = mock.MagicMock(return_value="should_not_run")
        with mock.patch.object(model_rpc, "_call", side_effect=RuntimeError("worker EOF")), \
                mock.patch.object(model_rpc, "_stop_locked"):
            got = model_rpc.call_asr(pathlib.Path("/tmp/a.wav"), "final", fallback)
        self.assertEqual(got, "")
        fallback.assert_not_called()

    def test_model_worker_cfg_sync_invalidates_on_backend_change(self):
        from app import model_worker
        fake_cfg = mock.MagicMock()
        fake_cfg.ASR_HOTWORDS = "旧"
        fake_cfg.ASR_BACKEND_FINAL = "funasr_nano"
        fake_asr = mock.MagicMock()
        req = {"hotwords": "新词", "cfg_sync": {"ASR_BACKEND_FINAL": "qwen3_asr"}}
        changed = model_worker._apply_cfg_sync(req, fake_cfg, fake_asr)
        self.assertTrue(changed)
        self.assertEqual(fake_cfg.ASR_BACKEND_FINAL, "qwen3_asr")
        self.assertEqual(fake_cfg.ASR_HOTWORDS, "新词")
        fake_asr.invalidate.assert_called_once()

    def test_tts_reap_idle_and_say_fallback_on_ming_failure(self):
        from app import tts
        fake_proc = mock.MagicMock()
        fake_proc.poll.return_value = None
        with mock.patch.object(tts, "_WPROC", fake_proc), \
                mock.patch.object(tts.config, "TTS_IDLE_SEC", 120):
            tts._WLAST = time.time()  # monotonic check below
            with mock.patch.object(tts.time, "monotonic", return_value=1000.0):
                tts._WLAST = 900.0
                self.assertFalse(tts.reap_idle())
                tts._WPROC = fake_proc
                tts._WLAST = 800.0
                self.assertTrue(tts.reap_idle())

        # synthesize fast with ming failing -> falls back to say
        with tempfile.TemporaryDirectory() as td:
            out = pathlib.Path(td) / "out.wav"
            def fake_say(_txt, dst):
                dst.write_bytes(b"\x00" * 128)
                return True
            with mock.patch.object(tts, "_ming_ready", return_value=True), \
                    mock.patch.object(tts, "_say_ready", return_value=True), \
                    mock.patch.object(tts, "_synth_ming", return_value=False), \
                    mock.patch.object(tts, "_synth_say", side_effect=fake_say), \
                    mock.patch.object(tts.config, "TTS_BACKEND", "auto"), \
                    mock.patch.object(tts.config, "TTS_FAST_BACKEND", "auto"):
                got = tts.synthesize("你好", out, fast=True)
                self.assertIsNotNone(got)
                self.assertTrue(out.exists())

    def test_tts_ref_audio_requires_both_path_and_text(self):
        from app import tts
        with tempfile.TemporaryDirectory() as td:
            ref = pathlib.Path(td) / "r.wav"
            ref.write_bytes(b"RIFF")
            with mock.patch.object(tts.config, "TTS_REF_AUDIO", str(ref)), \
                    mock.patch.object(tts.config, "TTS_REF_TEXT", ""):
                k = tts._ming_cfg_key()
                self.assertEqual(k[1], "" and k[2])
            with mock.patch.object(tts.config, "TTS_REF_AUDIO", str(ref)), \
                    mock.patch.object(tts.config, "TTS_REF_TEXT", "你好"):
                k = tts._ming_cfg_key()
                self.assertEqual(k[1], str(ref))
                self.assertEqual(k[2], "你好")

