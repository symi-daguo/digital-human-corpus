"""业务自动分流与投递（0.1.11）自动化测试。

全程使用本地假工作台 HTTP 服务（ThreadingHTTPServer 绑定 127.0.0.1 随机端口），
绝不连接任何真实工作台或其它项目；LLM 分类经 mock 注入；DB 落在测试临时目录独立租户库。
"""
from __future__ import annotations

import asyncio
import http.server
import json
import logging
import os
import pathlib
import socket
import sys
import tempfile
import threading
import unittest
from unittest import mock

_TMP = tempfile.mkdtemp(prefix="dh-test-biz-")
os.environ.setdefault("DH_DATA_DIR", str(pathlib.Path(_TMP) / "data"))
os.environ.setdefault("DH_ENV_FILE", str(pathlib.Path(_TMP) / "env.local"))
os.environ["DH_RECLAIM"] = "0"
os.environ.pop("HTTP_PROXY", None)
os.environ.pop("http_proxy", None)
os.environ.pop("HTTPS_PROXY", None)
os.environ.pop("https_proxy", None)

_SERVER_ROOT = pathlib.Path(__file__).resolve().parents[1]
if str(_SERVER_ROOT) not in sys.path:
    sys.path.insert(0, str(_SERVER_ROOT))

from app import auto_dispatch, config, routes, store, tenants, workbench_push  # noqa: E402


class FakeWorkbenchHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):  # 静默，避免测试输出噪音
        pass

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length > 0 else b""
        try:
            body = json.loads(raw.decode("utf-8")) if raw else {}
        except Exception:
            body = {}
        srv = self.server
        srv.requests.append({
            "path": self.path,
            "headers": dict(self.headers),
            "body": body,
        })
        mode = getattr(srv, "mode", "ok")
        if mode == "404" and self.path == "/api/orders/intake":
            self.send_response(404)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"error":"not found"}')
            return
        if mode == "500":
            self.send_response(500)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"error":"boom"}')
            return
        if self.path == "/api/orders/intake":
            payload = {"orderId": "ord-test-1", "draftPlanId": "plan-test-1"}
        elif self.path == "/api/content/extractions/transcript":
            payload = {
                "id": "job-test-1", "status": "ok", "score": 92,
                "document": {"docType": body.get("docType") or "meeting",
                             "title": body.get("title") or "", "fields": [], "confirmed": True},
                "deficiencies": [],
            }
        else:
            self.send_response(404)
            self.end_headers()
            return
        data = json.dumps(payload).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def make_fake_server() -> tuple[http.server.ThreadingHTTPServer, threading.Thread]:
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), FakeWorkbenchHandler)
    srv.requests = []
    srv.mode = "ok"
    th = threading.Thread(target=srv.serve_forever, daemon=True)
    th.start()
    return srv, th


class BizDispatchTests(unittest.TestCase):
    TID = "utbiz"
    DATE = "2026-12-28"

    @classmethod
    def setUpClass(cls):
        try:
            tenants.add(cls.TID, "业务联动测试空间")
        except ValueError:
            pass

    def setUp(self):
        self.srv, self.th = make_fake_server()
        port = self.srv.server_address[1]
        self.base_url = f"http://127.0.0.1:{port}"
        # 保存配置原值
        self._saved = {
            k: getattr(config, k) for k in (
                "TOKEN", "AUTO_DISPATCH", "AUTO_DISPATCH_MAX_RETRY", "AUTO_DISPATCH_TIMEOUT",
                "WORKBENCH_BASE_URL", "WORKBENCH_API_KEY", "WORKBENCH_TENANT_ID",
                "WORKBENCH_TENANT_MAP_RAW", "WORKBENCH_TIMEOUT", "WORKBENCH_PUSH_VIA_HERMES",
            )
        }
        config.TOKEN = "test-auth-token-0123456789abcdef"
        config.AUTO_DISPATCH = True
        config.AUTO_DISPATCH_MAX_RETRY = 5
        config.AUTO_DISPATCH_TIMEOUT = 10.0
        config.WORKBENCH_BASE_URL = self.base_url
        config.WORKBENCH_API_KEY = "fake-workbench-key-9999"
        config.WORKBENCH_TENANT_ID = "wb-tenant-test"
        config.WORKBENCH_TENANT_MAP_RAW = ""
        config.WORKBENCH_TIMEOUT = 10.0
        config.WORKBENCH_PUSH_VIA_HERMES = False
        self._clean_db()

    def tearDown(self):
        self.srv.shutdown()
        self.srv.server_close()
        self.th.join(timeout=3)
        self._clean_db()
        for k, v in self._saved.items():
            setattr(config, k, v)

    def _clean_db(self):
        conn = store.connect(self.TID)
        with store._lock:  # noqa: SLF001
            for tb in ("biz_dispatch", "uploaded_segment", "workbench_push", "report"):
                conn.execute(f"DELETE FROM {tb}")
            conn.commit()

    def _insert_seg(self, seg_id: int, text: str, processed: int = 1, is_speech: int = 1) -> int:
        start_ms = 1798420000000 + seg_id * 100_000
        store.upsert_segment(
            seg_id=seg_id, session_id=1, date=self.DATE, start_offset_ms=start_ms,
            duration_ms=5000, speech_ratio=0.9, path=f"/tmp/nonexist-{seg_id}.wav",
            device_label="测试机", tenant=self.TID, install_key="inst-biz", src_seg_id=seg_id,
        )
        if processed == 1:
            store.mark_segment_processed(seg_id, text, False, is_speech=is_speech, tenant=self.TID)
        else:
            # 未处理临时文本（processed=0）
            with store._lock:  # noqa: SLF001
                conn = store.connect(self.TID)
                conn.execute("UPDATE uploaded_segment SET text=? WHERE seg_id=?", (text, seg_id))
                conn.commit()
        return seg_id

    def test_01_product_once_idem_key_and_restart_and_manual_dedup(self):
        text = "智能调光面板支持三路调光与场景记忆，这是产品功能与规格说明口述文本。"
        sid = self._insert_seg(101, text)
        ref = auto_dispatch.make_ref(self.TID, self.DATE, sid)

        with mock.patch.object(config, "AUTO_DISPATCH", True), \
                mock.patch.object(auto_dispatch.llm, "available", return_value=True), \
                mock.patch.object(auto_dispatch.llm, "chat_text",
                                  return_value='{"type":"product","reason":"物料规格口述","title":"调光面板"}'):
            n1 = auto_dispatch.enqueue_final_date(self.DATE, self.TID)
            n2 = auto_dispatch.enqueue_final_date(self.DATE, self.TID)  # 重复入队幂等
            self.assertEqual(n1, 1)
            self.assertEqual(n2, 0)

            r = auto_dispatch.process_one(ref, self.TID, manual=False)
            self.assertEqual(r["status"], "sent")
            # 自动重复触发 + 手动重试都不会再请求
            auto_dispatch.process_one(ref, self.TID, manual=False)
            r_manual = auto_dispatch.process_one(ref, self.TID, manual=True)
            self.assertTrue(r_manual.get("duplicate"))

            # 模拟服务重启：关闭并清掉缓存连接，从磁盘重新打开同一 SQLite 文件
            with store._lock:  # noqa: SLF001
                old_conn = store._conns.pop(self.TID)  # noqa: SLF001
                old_conn.close()
            auto_dispatch.enqueue_final_date(self.DATE, self.TID)
            auto_dispatch.process_one(ref, self.TID, manual=False)
            auto_dispatch.process_one(ref, self.TID, manual=True)

        reqs = self.srv.requests
        self.assertEqual(len(reqs), 1, f"同 ref 重启/重试后发生了重复投递: {len(reqs)}")
        q = reqs[0]
        self.assertEqual(q["path"], workbench_push.TRANSCRIPT_PATH)
        self.assertEqual(q["body"]["docType"], "product")
        self.assertEqual(q["body"]["ref"], ref)
        self.assertEqual(q["body"]["text"], text)
        self.assertEqual(q["headers"].get("X-Idempotency-Key"), ref)
        self.assertEqual(q["headers"].get("X-Tenant-Id"), "wb-tenant-test")

        row = store._query_one("SELECT * FROM biz_dispatch WHERE ref=?", (ref,), tenant=self.TID)  # noqa: SLF001
        self.assertEqual(row["status"], "sent")
        self.assertEqual(row["biz_type"], "product")
        self.assertEqual(row["doc_type"], "product")
        self.assertEqual(row["job_id"], "job-test-1")
        self.assertGreater(row["pushed_at"], 0)

    def test_02_customer_need_orders_intake_once_and_saves_ids(self):
        text = "客户家里三室两厅想做全屋智能灯光和窗帘联动，预算中等，需要我们后续出一版方案。"
        sid = self._insert_seg(201, text)
        ref = auto_dispatch.make_ref(self.TID, self.DATE, sid)
        with mock.patch.object(auto_dispatch.llm, "available", return_value=True), \
                mock.patch.object(auto_dispatch.llm, "chat_text",
                                  return_value='```json\n{"type":"customer_need","reason":"客户方案诉求","title":"全屋智能需求"}\n```'):
            auto_dispatch.enqueue_final_date(self.DATE, self.TID)
            r = auto_dispatch.process_one(ref, self.TID)
            self.assertEqual(r["status"], "sent")
            auto_dispatch.process_one(ref, self.TID, manual=True)

        reqs = [x for x in self.srv.requests if x["path"] == workbench_push.ORDER_INTAKE_PATH]
        self.assertEqual(len(reqs), 1)
        self.assertEqual(len(self.srv.requests), 1, "customer_need 不应调用 transcript 接口")
        q = reqs[0]
        self.assertEqual(q["body"], {"rawInput": text, "clientRequestId": ref, "source": "digital-human"})
        self.assertEqual(q["headers"].get("Authorization"), "Bearer fake-workbench-key-9999")
        self.assertEqual(q["headers"].get("X-Tenant-Id"), "wb-tenant-test")
        self.assertEqual(q["headers"].get("X-Idempotency-Key"), ref)

        row = store._query_one("SELECT * FROM biz_dispatch WHERE ref=?", (ref,), tenant=self.TID)  # noqa: SLF001
        self.assertEqual(row["status"], "sent")
        self.assertEqual(row["order_id"], "ord-test-1")
        self.assertEqual(row["draft_plan_id"], "plan-test-1")

    def test_03_other_skipped_no_delivery(self):
        sid = self._insert_seg(301, "今天中午吃什么好呢，楼下那家面馆味道还不错。")
        ref = auto_dispatch.make_ref(self.TID, self.DATE, sid)
        with mock.patch.object(auto_dispatch.llm, "available", return_value=True), \
                mock.patch.object(auto_dispatch.llm, "chat_text",
                                  return_value='{"type":"other","reason":"日常闲聊","title":"吃饭"}'):
            auto_dispatch.enqueue_final_date(self.DATE, self.TID)
            r = auto_dispatch.process_one(ref, self.TID)
            self.assertEqual(r["status"], "skipped")
            auto_dispatch.process_one(ref, self.TID, manual=True)
        self.assertEqual(len(self.srv.requests), 0, "other 绝不能产生投递")
        row = store._query_one("SELECT * FROM biz_dispatch WHERE ref=?", (ref,), tenant=self.TID)  # noqa: SLF001
        self.assertEqual(row["status"], "skipped")
        self.assertEqual(row["pushed_at"], 0)

    def test_04_llm_unavailable_pending_keeps_raw_text(self):
        text = "这是一段需要分类但目前本地大模型暂不可用时的原始口述文本，必须完整保留下来。"
        sid = self._insert_seg(401, text)
        ref = auto_dispatch.make_ref(self.TID, self.DATE, sid)
        with mock.patch.object(auto_dispatch.llm, "available", return_value=False), \
                mock.patch.object(auto_dispatch.llm, "chat_text", return_value=""):
            auto_dispatch.enqueue_final_date(self.DATE, self.TID)
            r = auto_dispatch.process_one(ref, self.TID)
        self.assertEqual(r["status"], "pending")
        self.assertEqual(len(self.srv.requests), 0)
        row = store._query_one("SELECT * FROM biz_dispatch WHERE ref=?", (ref,), tenant=self.TID)  # noqa: SLF001
        self.assertEqual(row["status"], "pending")
        self.assertEqual(row["biz_type"], "pending")
        self.assertEqual(row["text"], text, "LLM 不可用时不得丢失原文")
        self.assertEqual(row["retry_count"], 0)

    def test_05_customer_404_and_offline_fail_retry_backoff_cap_and_manual_recovery(self):
        text = "客户想做一套办公室人体存在感应与空调联动控制方案，明天希望能给出初步配置。"
        sid = self._insert_seg(501, text)
        ref = auto_dispatch.make_ref(self.TID, self.DATE, sid)
        with mock.patch.object(auto_dispatch.llm, "available", return_value=True), \
                mock.patch.object(auto_dispatch.llm, "chat_text",
                                  return_value='{"type":"customer_need","reason":"方案需求","title":"办公联动方案"}'):
            auto_dispatch.enqueue_final_date(self.DATE, self.TID)
            # ① 工作台返回 404 -> failed 且保留重试（不得静默丢弃）
            self.srv.mode = "404"
            r1 = auto_dispatch.process_one(ref, self.TID)
            self.assertEqual(r1["status"], "failed")
            self.assertIn("404", r1["last_error"])
            row1 = store._query_one("SELECT * FROM biz_dispatch WHERE ref=?", (ref,), tenant=self.TID)  # noqa: SLF001
            self.assertEqual(row1["text"], text)
            self.assertGreater(row1["next_retry_at"], 0)
            delay1 = row1["next_retry_at"] - row1["updated_at"]
            self.assertAlmostEqual(delay1, 30.0, delta=5.0)

            # ② 手动立即重试仍失败 -> 指数退避变长（约 60s）
            r2 = auto_dispatch.process_one(ref, self.TID, manual=True)
            self.assertEqual(r2["status"], "failed")
            row2 = store._query_one("SELECT * FROM biz_dispatch WHERE ref=?", (ref,), tenant=self.TID)  # noqa: SLF001
            delay2 = row2["next_retry_at"] - row2["updated_at"]
            self.assertAlmostEqual(delay2, 60.0, delta=5.0)
            self.assertGreater(delay2, delay1 * 1.5)

            # ③ 达到自动重试上限后不再自动重试（设上限 3：第 3 次失败后 next_retry_at=0）
            config.AUTO_DISPATCH_MAX_RETRY = 3
            r3 = auto_dispatch.process_one(ref, self.TID, manual=True)
            self.assertEqual(r3["status"], "failed")
            self.assertEqual(r3["retry_count"], 3)
            self.assertEqual(r3["next_retry_at"], 0.0)
            cnt_before = len(self.srv.requests)
            auto_dispatch._process_due_batch(10)  # 超过自动重试上限，自动 worker 不应再发
            self.assertEqual(len(self.srv.requests), cnt_before)

            # ④ 工作台完全离线（端口已关闭）-> failed 且保留重试，原文仍在
            closed = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            closed.bind(("127.0.0.1", 0))
            dead_port = closed.getsockname()[1]
            closed.close()
            config.WORKBENCH_BASE_URL = f"http://127.0.0.1:{dead_port}"
            r_off = auto_dispatch.process_one(ref, self.TID, manual=True)
            self.assertEqual(r_off["status"], "failed")
            row_off = store._query_one("SELECT * FROM biz_dispatch WHERE ref=?", (ref,), tenant=self.TID)  # noqa: SLF001
            self.assertEqual(row_off["text"], text)
            self.assertTrue(row_off["last_error"])

            # ⑤ 工作台恢复在线 -> 手动重试成功（不受已达上限影响）且清空 last_error
            config.WORKBENCH_BASE_URL = self.base_url
            self.srv.mode = "ok"
            r_ok = auto_dispatch.process_one(ref, self.TID, manual=True)
            self.assertEqual(r_ok["status"], "sent")
            row_ok = store._query_one("SELECT * FROM biz_dispatch WHERE ref=?", (ref,), tenant=self.TID)  # noqa: SLF001
            self.assertEqual(row_ok["status"], "sent")
            self.assertEqual(row_ok["order_id"], "ord-test-1")
            self.assertEqual(row_ok["draft_plan_id"], "plan-test-1")
            self.assertEqual(row_ok["last_error"], "")

    def test_06_off_switch_and_only_final_trigger(self):
        text = "智能开关面板产品的四路继电器参数说明口述内容。"
        sid = self._insert_seg(601, text)
        ref = auto_dispatch.make_ref(self.TID, self.DATE, sid)
        config.AUTO_DISPATCH = False
        with mock.patch.object(auto_dispatch.llm, "chat_text") as m_chat:
            n = auto_dispatch.enqueue_final_date(self.DATE, self.TID)
            self.assertEqual(n, 0, "开关关闭时不应产生任何 outbox 入队")
            m_chat.assert_not_called()
        self.assertIsNone(store._query_one("SELECT * FROM biz_dispatch WHERE ref=?", (ref,), tenant=self.TID))  # noqa: SLF001

        # 即便库里有遗留 pending 行，开关关闭时后台自动批处理也不投递
        now = __import__("time").time()
        conn = store.connect(self.TID)
        with store._lock:  # noqa: SLF001
            conn.execute(
                "INSERT INTO biz_dispatch (ref, tenant, date, seg_id, biz_type, status, title, text, created_at, updated_at)"
                " VALUES (?,?,?,?, 'product', 'pending', 't', ?, ?, ?)",
                (ref, self.TID, self.DATE, sid, text, now, now),
            )
            conn.commit()
        done = auto_dispatch._process_due_batch(10)
        self.assertEqual(done, 0)
        self.assertEqual(len(self.srv.requests), 0)

        # AST 校验 pipeline.py 的钩子只位于 `if final_pass:` 分支内且有异常兜底
        import ast
        tree = ast.parse((_SERVER_ROOT / "app" / "pipeline.py").read_text(encoding="utf-8"))
        found_in_final = False

        class Visitor(ast.NodeVisitor):
            def __init__(self):
                self.in_final = False
                self.in_try = False

            def visit_If(self, node):
                is_final = (isinstance(node.test, ast.Name) and node.test.id == "final_pass")
                prev_f, prev_t = self.in_final, self.in_try
                if is_final:
                    self.in_final = True
                self.generic_visit(node)
                self.in_final, self.in_try = prev_f, prev_t

            def visit_Try(self, node):
                prev_t = self.in_try
                self.in_try = True
                self.generic_visit(node)
                self.in_try = prev_t

            def visit_Call(self, node):
                nonlocal found_in_final
                fn = node.func
                if (isinstance(fn, ast.Attribute) and fn.attr == "enqueue_final_date"
                        and isinstance(fn.value, ast.Name) and fn.value.id == "auto_dispatch"):
                    if self.in_final and self.in_try:
                        found_in_final = True
                self.generic_visit(node)

        Visitor().visit(tree)
        self.assertTrue(found_in_final, "enqueue_final_date 必须在 pipeline 的 if final_pass + try 保护块内")

        # 入队函数抛异常也不允许影响 pipeline：验证 try/except 块里确实捕获 Exception
        psrc = (_SERVER_ROOT / "app" / "pipeline.py").read_text(encoding="utf-8")
        self.assertIn("auto dispatch enqueue skipped (non-blocking)", psrc)

    def test_07_provisional_text_and_unprocessed_not_enqueued(self):
        # processed=0 的手机本地临时稿即使文本非空也绝不入队
        self._insert_seg(701, "手机本地临时识别文本不应进入自动分流。", processed=0)
        with mock.patch.object(auto_dispatch.llm, "chat_text", return_value='{"type":"product"}'):
            n = auto_dispatch.enqueue_final_date(self.DATE, self.TID)
        self.assertEqual(n, 0)
        self.assertEqual(len(self.srv.requests), 0)

    def test_08_manual_push_backward_compat_and_optional_header(self):
        text = "手动调用的物料口述说明文本，长度超过二十个字用于校验通过。"
        # 不传 X-Idempotency-Key：工作台请求体与头都保持旧版行为（docType 默认 meeting，无幂等头，无 body.ref）
        r1 = routes.push_workbench(
            payload={"text": text, "ref": "manual-ref-1"}, authorization="Bearer test-auth-token-0123456789abcdef",
            x_tenant=self.TID, tenant="", x_idempotency_key=None,
        )
        self.assertTrue(r1["ok"])
        self.assertEqual(r1["status"], "pushed")
        self.assertEqual(r1["docType"], "meeting")
        self.assertFalse(r1["duplicate"])
        # 手动 ref 幂等原行为不变：同 ref 第二次直接回显 duplicate 不再请求工作台
        r_dup = routes.push_workbench(
            payload={"text": text, "ref": "manual-ref-1"}, authorization="Bearer test-auth-token-0123456789abcdef",
            x_tenant=self.TID, tenant="", x_idempotency_key=None,
        )
        self.assertTrue(r_dup["duplicate"])
        self.assertEqual(len(self.srv.requests), 1)
        q1 = self.srv.requests[0]
        self.assertEqual(q1["path"], workbench_push.TRANSCRIPT_PATH)
        self.assertEqual(q1["body"].get("docType"), "meeting")
        self.assertNotIn("X-Idempotency-Key", q1["headers"])
        self.assertNotIn("ref", q1["body"])

        # 传 X-Idempotency-Key 时透传给工作台
        r2 = routes.push_workbench(
            payload={"text": text, "docType": "product", "title": "手动产品"}, authorization="Bearer test-auth-token-0123456789abcdef",
            x_tenant=self.TID, tenant="", x_idempotency_key="manual-key-xyz",
        )
        self.assertTrue(r2["ok"])
        q2 = self.srv.requests[-1]
        self.assertEqual(q2["headers"].get("X-Idempotency-Key"), "manual-key-xyz")
        self.assertEqual(q2["body"].get("docType"), "product")

    def test_09_console_api_filter_retry_and_no_secret_or_tenant_list_in_logs(self):
        text = "智能窗帘电机产品规格说明，支持静音轨道与远程控制功能。"
        sid = self._insert_seg(901, text)
        ref = auto_dispatch.make_ref(self.TID, self.DATE, sid)
        records: list[str] = []

        class Capture(logging.Handler):
            def emit(self, record):
                records.append(record.getMessage())

        h = Capture()
        logging.getLogger("app.auto_dispatch").addHandler(h)
        logging.getLogger("app.workbench_push").addHandler(h)
        try:
            self.srv.mode = "500"
            with mock.patch.object(auto_dispatch.llm, "available", return_value=True), \
                    mock.patch.object(auto_dispatch.llm, "chat_text",
                                      return_value='{"type":"product","reason":"规格","title":"窗帘电机"}'):
                auto_dispatch.enqueue_final_date(self.DATE, self.TID)
                r1 = auto_dispatch.process_one(ref, self.TID)
                self.assertEqual(r1["status"], "failed")

            # 控制台列表与状态筛选
            lst = auto_dispatch.console_list(
                status="failed", biz_type="", date="", kw="", limit=50, tenant="",
                authorization="Bearer test-auth-token-0123456789abcdef", x_tenant=self.TID,
            )
            self.assertTrue(lst["ok"])
            self.assertEqual(lst["stats"]["failed"], 1)
            self.assertEqual(len(lst["items"]), 1)
            self.assertEqual(lst["items"][0]["ref"], ref)
            self.assertIn("500", lst["items"][0]["last_error"])

            # 工作台恢复后控制台手动重试接口 -> sent
            self.srv.mode = "ok"
            res = asyncio.run(auto_dispatch.console_retry(
                body={"ref": ref}, tenant="",
                authorization="Bearer test-auth-token-0123456789abcdef", x_tenant=self.TID,
            ))
            self.assertTrue(res["ok"])
            self.assertEqual(res["status"], "sent")

            # 未鉴权访问拒绝
            from fastapi import HTTPException
            with self.assertRaises(HTTPException) as ctx:
                auto_dispatch.console_list(
                    status="", biz_type="", date="", kw="", limit=50, tenant="",
                    authorization="Bearer wrong", x_tenant=self.TID,
                )
            self.assertEqual(ctx.exception.status_code, 401)
        finally:
            logging.getLogger("app.auto_dispatch").removeHandler(h)
            logging.getLogger("app.workbench_push").removeHandler(h)

        joined = "\n".join(records)
        self.assertNotIn("fake-workbench-key-9999", joined, "日志绝不能打印 API Key")
        self.assertNotIn("test-auth-token", joined, "日志绝不能打印 Token")

        # main.py 启动日志不再打印 Token 明文或完整租户列表
        main_src = (_SERVER_ROOT / "app" / "main.py").read_text(encoding="utf-8")
        self.assertNotIn("config.TOKEN or '(未启用鉴权", main_src)
        self.assertNotIn("', '.join(t.id for t in tenants.all_tenants())", main_src)


if __name__ == "__main__":
    unittest.main()
