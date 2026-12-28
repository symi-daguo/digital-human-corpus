"""智能家居语料识别后的自动业务分流与投递（0.1.11）。

设计边界（与主链路严格隔离）：
- 默认关闭（`DH_AUTO_DISPATCH=0`）：关闭时 pipeline 不入队、后台 worker 不查库不投递，行为与旧版一致。
- 只在 pipeline 日终 `final_pass=True` 完成并 `mark_final` 后入队一次；使用终稿段的最终 ASR 文本，
  不碰手机上传临时文本、不在增量轮反复触发。`ref = f"{tenant}:{date}:{seg_id}"` 全局稳定，
  用 `INSERT OR IGNORE` 原子占坑（`biz_dispatch.ref` 主键），重启或重复终稿都不会产生第二条任务。
- 状态 `status` 只用规格四态：`pending`（待分类或待自动重试）/ `sent` / `failed` / `skipped`（other 不投递）。
  `biz_type` 为 `pending`（尚未分类成功）/ `product` / `customer_need` / `other`。
- LLM 不可用或分类结果不可解析：保持 `status='pending'`、`biz_type='pending'`，原文完整保留，绝不投递、绝不误判 other。
- 并发与重启安全：处理前在 SQLite 写锁内做原子租约占坑（`lease_until`）；`status='sent'` 的记录无论自动还是手动重试
  都不会再发 HTTP；同时投递请求携带 `X-Idempotency-Key: <ref>` / `clientRequestId=<ref>` 供工作台侧幂等去重。
- 投递失败指数退避（30s 起、封顶 1800s），达到 `DH_AUTO_DISPATCH_MAX_RETRY`（默认 5）次后停止自动重试，
  保留 `failed` 状态与 `last_error` 供工作台手动重试；手动重试不受自动次数上限限制（但仍不会重发 `sent`）。
"""
from __future__ import annotations

import asyncio
import json
import logging
import re
import secrets
import threading
import time
from typing import Any

from fastapi import APIRouter, Body, Header, HTTPException
from fastapi.concurrency import run_in_threadpool

from . import config, llm, store, tenants, workbench_push

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api/console")

BIZ_PRODUCT = "product"
BIZ_CUSTOMER = "customer_need"
BIZ_OTHER = "other"
BIZ_PENDING = "pending"
VALID_BIZ = {BIZ_PRODUCT, BIZ_CUSTOMER, BIZ_OTHER}
VALID_STATUS = {"pending", "sent", "failed", "skipped"}

ST_LEASE_SEC = 300.0            # 单条任务租约 5 分钟（超时未完成可由其它轮次接管）
BACKOFF_BASE_SEC = 30.0         # 指数退避基数
BACKOFF_MAX_SEC = 1800.0        # 单次退避封顶 30 分钟
CLASSIFY_RETRY_SEC = 60.0       # LLM 不可用时的分类重试间隔（不消耗投递重试次数）

_loop: asyncio.AbstractEventLoop | None = None
_wake_event: asyncio.Event | None = None
_log_lock = threading.Lock()


def make_ref(tenant: str, date: str, seg_id: int | str) -> str:
    """稳定来源标识：`<tenant>:<date>:<seg_id>`（seg_id 用租户库内全局段号，跨设备也不冲突）。"""
    return f"{(tenant or tenants.DEFAULT_TENANT).strip()}:{date}:{seg_id}"


def _redact(text: str) -> str:
    s = str(text or "")
    if config.WORKBENCH_API_KEY:
        s = s.replace(config.WORKBENCH_API_KEY, "***")
    return s[:300]


def _check_auth(authorization: str | None) -> None:
    if config.TOKEN.strip():
        expected = f"Bearer {config.TOKEN}"
        if not authorization or not secrets.compare_digest(authorization, expected):
            raise HTTPException(status_code=401, detail="bad token")


def _resolve_tid(x_tenant: str | None, tenant: str = "") -> str:
    raw = (x_tenant or "").strip() or (tenant or "").strip() or tenants.DEFAULT_TENANT
    try:
        return tenants.resolve(raw).id
    except KeyError as e:
        raise HTTPException(status_code=403, detail=f"unknown tenant: {raw[:24]}") from e


# --------------------------------------------------------------------------
# 入队（原子占坑，只入队不投递）
# --------------------------------------------------------------------------
def enqueue_final_date(date: str, tenant: str = tenants.DEFAULT_TENANT) -> int:
    """pipeline 日终终稿完成后的唯一入口。返回新入队（非重复 ref）的条数。

    仅处理「终稿已处理完成、有人声且有最终文本」的段；`INSERT OR IGNORE` 保证同 ref 幂等。
    """
    if not config.AUTO_DISPATCH:
        return 0
    segs = store.segments_of_date(date, tenant)
    now = time.time()
    items: list[tuple] = []
    for s in segs:
        if int(s.get("processed") or 0) != 1:
            continue
        if s.get("is_speech") is not None and int(s.get("is_speech") or 0) == 0:
            continue
        text = str(s.get("text") or "").strip()
        if not text:
            continue
        seg_id = int(s["seg_id"])
        ref = make_ref(tenant, date, seg_id)
        title = text[:24]
        items.append((
            ref, tenant, date, seg_id, int(s.get("src_seg_id") or 0),
            title, text, now, now,
        ))
    if not items:
        return 0

    added = 0
    with store._lock:  # noqa: SLF001 - 与 store 同一写锁，多行批量一个事务提交
        conn = store.connect(tenant)
        try:
            for it in items:
                cur = conn.execute(
                    "INSERT OR IGNORE INTO biz_dispatch"
                    " (ref, tenant, date, seg_id, src_seg_id, biz_type, status, title, text,"
                    "  created_at, updated_at)"
                    " VALUES (?,?,?,?,?, 'pending', 'pending', ?,?,?,?)",
                    (it[0], it[1], it[2], it[3], it[4], it[5], it[6], it[7], it[8]),
                )
                if cur.rowcount > 0:
                    added += 1
            conn.commit()
        except Exception:
            conn.rollback()
            raise
    if added:
        log.info("auto dispatch enqueued: tenant=%s date=%s new=%d", tenant, date, added)
        _notify_worker()
    return added


# --------------------------------------------------------------------------
# LLM 分类（用现有本地/已配置 LLM + smart_home 词表）
# --------------------------------------------------------------------------
def classify_segment(text: str, tenant: str = "") -> tuple[str, str, str] | None:
    """返回 (biz_type, reason, title)；LLM 失败/返回非约定 JSON 一律返回 None（交上层标 pending）。"""
    snippet = (text or "").strip()[:2000]
    if not snippet:
        return BIZ_OTHER, "内容为空，无需联动", "空内容"
    try:
        terms = config.load_industry_terms("smart_home")
    except Exception:
        terms = []
    terms_txt = "、".join(terms[:80]) if terms else "（无额外词表）"
    system = (
        "你是智能家居业务分流助手。把一段语音转写归类为三选一：\n"
        "1) product：产品/物料口述（产品介绍、型号参数、物料清单、报价规格、产品功能卖点说明）。\n"
        "2) customer_need：客户需求/待做方案（客户提出装修/改造/安装需求、场景联动诉求、痛点、预算、户型需求，需要后续跟进或做方案）。\n"
        "3) other：与智能家居产品资料、客户需求无关的日常闲聊、生活对话、无需联动内容。\n"
        f"行业参考术语（辅助识别专有名词）：{terms_txt}\n"
        "只输出一个 JSON 对象，不要 Markdown 代码围栏、不要其它文字："
        '{"type":"product|customer_need|other","reason":"不超过30字的判定原因","title":"不超过20字的标题"}'
    )
    raw = llm.chat_text(system, snippet, soft=True)
    if not raw or not raw.strip():
        return None
    s = raw.strip()
    if s.startswith("```"):
        s = re.sub(r"^```[a-zA-Z]*\s*", "", s)
        s = re.sub(r"\s*```$", "", s)
    i, j = s.find("{"), s.rfind("}")
    if i < 0 or j <= i:
        return None
    try:
        obj = json.loads(s[i:j + 1])
    except Exception:
        return None
    if not isinstance(obj, dict):
        return None
    t = str(obj.get("type") or obj.get("biz_type") or "").strip().lower()
    if t not in VALID_BIZ:
        return None
    reason = str(obj.get("reason") or "").strip()[:120] or f"LLM 判定为 {t}"
    title = str(obj.get("title") or "").strip()[:100] or snippet[:20]
    return t, reason, title


# --------------------------------------------------------------------------
# 状态读写（租约占坑 + 条件更新）
# --------------------------------------------------------------------------
def _get_row(tid: str, ref: str) -> dict[str, Any] | None:
    with store._lock:  # noqa: SLF001
        r = store.connect(tid).execute("SELECT * FROM biz_dispatch WHERE ref=?", (ref,)).fetchone()
        return dict(r) if r is not None else None


def _claim_row(tid: str, ref: str, manual: bool) -> dict[str, Any] | None:
    """原子占坑：检查状态/退避/次数/租约并写入 lease_until 在同一锁内完成。"""
    now = time.time()
    with store._lock:  # noqa: SLF001
        conn = store.connect(tid)
        r = conn.execute("SELECT * FROM biz_dispatch WHERE ref=?", (ref,)).fetchone()
        if r is None:
            return None
        row = dict(r)
        if row["status"] in ("sent", "skipped"):
            return None
        if not manual:
            if not config.AUTO_DISPATCH:
                return None
            if float(row["lease_until"] or 0) > now or float(row["next_retry_at"] or 0) > now:
                return None
            if row["status"] == "failed" and int(row["retry_count"] or 0) >= config.AUTO_DISPATCH_MAX_RETRY:
                return None
        else:
            # 手动重试若已有未过期租约（另一线程正在处理中），不再并发重发
            if float(row["lease_until"] or 0) > now:
                return None
        conn.execute("UPDATE biz_dispatch SET lease_until=?, updated_at=? WHERE ref=?",
                     (now + ST_LEASE_SEC, now, ref))
        conn.commit()
        return row


def _update_row(tid: str, ref: str, sets: dict[str, Any]) -> None:
    sets = dict(sets)
    sets["updated_at"] = time.time()
    cols = ", ".join(f"{k}=?" for k in sets)
    with store._lock:  # noqa: SLF001
        conn = store.connect(tid)
        conn.execute(f"UPDATE biz_dispatch SET {cols} WHERE ref=?", (*sets.values(), ref))
        conn.commit()


def _finish_classify_pending(tid: str, ref: str, reason: str) -> dict[str, Any]:
    _update_row(tid, ref, {
        "status": "pending", "biz_type": BIZ_PENDING,
        "reason": reason, "next_retry_at": time.time() + CLASSIFY_RETRY_SEC,
        "lease_until": 0.0, "last_error": "",
    })
    return {"status": "pending", "ref": ref, "biz_type": BIZ_PENDING}


def process_one(ref: str, tenant: str = tenants.DEFAULT_TENANT, manual: bool = False) -> dict[str, Any]:
    """处理一条 outbox 记录（供后台 worker 与控制台手动重试调用）。任何异常都在内部收口，不向外抛。"""
    tid = (tenant or tenants.DEFAULT_TENANT).strip()
    try:
        row = _claim_row(tid, ref, manual)
    except Exception as e:
        return {"status": "error", "ref": ref, "error": _redact(str(e))}
    if row is None:
        cur = _get_row(tid, ref)
        if cur is None:
            return {"status": "missing", "ref": ref}
        # sent / skipped / 处理中租约占用：绝不重复投递
        if manual and cur["status"] == "sent":
            return {"status": "sent", "duplicate": True, "ref": ref}
        return {"status": cur["status"], "ref": ref, "unchanged": True}

    biz = row["biz_type"]
    reason = row["reason"]
    title = row["title"]
    try:
        # ① 尚未分类成功 -> 先跑 LLM 分类
        if biz not in VALID_BIZ:
            try:
                avail = llm.available()
            except Exception:
                avail = False
            if not avail:
                return _finish_classify_pending(tid, ref, "本地 LLM 不可用，暂标待处理（保留原文、不投递）")
            cls = classify_segment(row["text"], tenant=tid)
            if cls is None:
                return _finish_classify_pending(tid, ref, "分类结果暂不可用，稍后自动重试（未投递）")
            biz, reason, title = cls
            _update_row(tid, ref, {
                "biz_type": biz, "reason": reason, "title": title,
                "doc_type": "product" if biz == BIZ_PRODUCT else "",
            })

        # ② other 只记 skipped，绝不投递
        if biz == BIZ_OTHER:
            _update_row(tid, ref, {
                "status": "skipped", "biz_type": BIZ_OTHER, "pushed_at": 0.0,
                "next_retry_at": 0.0, "lease_until": 0.0, "last_error": "",
            })
            log.info("auto dispatch skipped (other): ref=%s reason=%s", ref, reason[:40])
            return {"status": "skipped", "ref": ref, "biz_type": BIZ_OTHER, "reason": reason}

        # ③ 投递
        eff_timeout = min(config.WORKBENCH_TIMEOUT, config.AUTO_DISPATCH_TIMEOUT)
        job_id, order_id, draft_id, doc_type_out = "", "", "", ""
        if biz == BIZ_PRODUCT:
            resp = workbench_push.push_transcript(
                row["text"], title=title or row["text"][:24], doc_type="product",
                tenant=tid, idempotency_key=ref, ref=ref, timeout=eff_timeout)
            s = workbench_push.summarize(resp)
            job_id = s.get("jobId") or str(resp.get("jobId") or "")
            doc_type_out = "product"
            _update_row(tid, ref, {
                "status": "sent", "doc_type": doc_type_out, "job_id": job_id,
                "order_id": "", "draft_plan_id": "", "pushed_at": time.time(),
                "last_error": "", "next_retry_at": 0.0, "lease_until": 0.0,
            })
            log.info("auto dispatch sent product: ref=%s jobId=%s", ref, job_id[:40])
            return {"status": "sent", "ref": ref, "biz_type": BIZ_PRODUCT, "jobId": job_id}

        # customer_need
        resp = workbench_push.push_customer_need(
            row["text"], ref=ref, tenant=tid, timeout=eff_timeout)
        si = workbench_push.summarize_intake(resp)
        order_id, draft_id, job_id = si["orderId"], si["draftPlanId"], si["jobId"]
        _update_row(tid, ref, {
            "status": "sent", "doc_type": doc_type_out, "job_id": job_id,
            "order_id": order_id, "draft_plan_id": draft_id, "pushed_at": time.time(),
            "last_error": "", "next_retry_at": 0.0, "lease_until": 0.0,
        })
        log.info("auto dispatch sent customer_need: ref=%s orderId=%s draftPlanId=%s",
                 ref, order_id[:40], draft_id[:40])
        return {
            "status": "sent", "ref": ref, "biz_type": BIZ_CUSTOMER,
            "orderId": order_id, "draftPlanId": draft_id,
        }

    except workbench_push.WorkbenchError as e:
        err = _redact(e.detail)
        return _record_failure(tid, ref, row, err)
    except Exception as e:  # 任何意外异常都落 failed 并可重试，绝不外溢主链路
        err = _redact(f"{type(e).__name__}: {e}")
        return _record_failure(tid, ref, row, err)


def _record_failure(tid: str, ref: str, row: dict[str, Any], err: str) -> dict[str, Any]:
    new_retry = int(row.get("retry_count") or 0) + 1
    max_r = max(0, int(config.AUTO_DISPATCH_MAX_RETRY))
    backoff = min(BACKOFF_BASE_SEC * (2 ** min(new_retry - 1, 6)), BACKOFF_MAX_SEC)
    next_at = time.time() + backoff if new_retry < max_r else 0.0
    _update_row(tid, ref, {
        "status": "failed", "retry_count": new_retry, "next_retry_at": next_at,
        "lease_until": 0.0, "last_error": err,
    })
    log.warning("auto dispatch failed: ref=%s retry=%d next_auto=%s err=%s",
                ref, new_retry, bool(next_at), err[:120])
    return {"status": "failed", "ref": ref, "retry_count": new_retry,
            "next_retry_at": next_at, "last_error": err}


# --------------------------------------------------------------------------
# 查询 / 后台循环 / 控制台 API
# --------------------------------------------------------------------------
def list_records(tid: str, status: str = "", biz_type: str = "",
                 date: str = "", kw: str = "", limit: int = 200) -> list[dict[str, Any]]:
    where: list[str] = []
    params: list[Any] = []
    if status and status in VALID_STATUS:
        where.append("status=?"); params.append(status)
    if biz_type and biz_type in (VALID_BIZ | {BIZ_PENDING}):
        where.append("biz_type=?"); params.append(biz_type)
    if date and config.is_valid_date(date):
        where.append("date=?"); params.append(date)
    if kw:
        like = f"%{kw[:80]}%"
        where.append("(ref LIKE ? OR title LIKE ? OR text LIKE ? OR last_error LIKE ? OR reason LIKE ?)")
        params.extend([like, like, like, like, like])
    clause = f"WHERE {' AND '.join(where)}" if where else ""
    lim = max(1, min(int(limit), 500))
    params.append(lim)
    with store._lock:  # noqa: SLF001
        rows = store.connect(tid).execute(
            f"SELECT * FROM biz_dispatch {clause} ORDER BY updated_at DESC LIMIT ?",
            tuple(params),
        ).fetchall()
        return [dict(r) for r in rows]


def stats_of(tid: str) -> dict[str, int]:
    out = {"pending": 0, "sent": 0, "failed": 0, "skipped": 0}
    with store._lock:  # noqa: SLF001
        rows = store.connect(tid).execute(
            "SELECT status, COUNT(*) AS n FROM biz_dispatch GROUP BY status"
        ).fetchall()
        for r in rows:
            if r["status"] in out:
                out[r["status"]] = int(r["n"])
    return out


def _process_due_batch(limit: int = 8) -> int:
    """扫描各已登记租户的到期任务并处理（内部静默遍历，日志不打印租户列表）。"""
    now = time.time()
    max_r = max(0, int(config.AUTO_DISPATCH_MAX_RETRY))
    due: list[tuple[str, str]] = []
    try:
        tids = [t.id for t in tenants.all_tenants()]
    except Exception:
        tids = [tenants.DEFAULT_TENANT]
    for tid in tids:
        try:
            with store._lock:  # noqa: SLF001
                rows = store.connect(tid).execute(
                    "SELECT ref FROM biz_dispatch"
                    " WHERE status IN ('pending','failed') AND next_retry_at <= ?"
                    " AND (lease_until = 0 OR lease_until < ?)"
                    " AND NOT (status='failed' AND retry_count >= ?)"
                    " ORDER BY created_at ASC LIMIT ?",
                    (now, now, max_r, max(1, limit - len(due))),
                ).fetchall()
            due.extend((tid, r["ref"]) for r in rows)
            if len(due) >= limit:
                break
        except Exception as e:
            log.warning("auto dispatch scan failed in tenant %s: %s", tid, e)
    done = 0
    for tid, ref in due:
        if not config.AUTO_DISPATCH:
            break   # 处理中途被关闭：立即停止后续自动投递
        process_one(ref, tenant=tid, manual=False)
        done += 1
    return done


async def _worker_loop() -> None:
    while True:
        try:
            if config.AUTO_DISPATCH:
                await asyncio.to_thread(_process_due_batch, 8)
        except Exception as e:
            log.warning("auto dispatch worker tick error: %s", e)
        if _wake_event is not None:
            _wake_event.clear()
        try:
            if _wake_event is not None:
                await asyncio.wait_for(_wake_event.wait(), timeout=5.0)
            else:
                await asyncio.sleep(5.0)
        except asyncio.TimeoutError:
            pass


def _notify_worker() -> None:
    lp, ev = _loop, _wake_event
    if lp is not None and ev is not None and lp.is_running():
        try:
            lp.call_soon_threadsafe(ev.set)
        except Exception:
            pass


def start() -> asyncio.Task:
    """在 FastAPI lifespan 中启动（async 环境），返回 Task 供关闭时 cancel。"""
    global _loop, _wake_event
    _loop = asyncio.get_running_loop()
    _wake_event = asyncio.Event()
    return asyncio.create_task(_worker_loop(), name="auto_dispatch")


@router.get("/dispatch")
def console_list(status: str = "", biz_type: str = "", date: str = "", kw: str = "",
                 limit: int = 200, tenant: str = "",
                 authorization: str | None = Header(default=None),
                 x_tenant: str | None = Header(default=None)) -> dict[str, Any]:
    _check_auth(authorization)
    tid = _resolve_tid(x_tenant, tenant)
    return {
        "ok": True,
        "auto_dispatch": bool(config.AUTO_DISPATCH),
        "max_retry": int(config.AUTO_DISPATCH_MAX_RETRY),
        "stats": stats_of(tid),
        "items": list_records(tid, status=status, biz_type=biz_type, date=date, kw=kw, limit=limit),
    }


@router.post("/dispatch/retry")
async def console_retry(body: dict = Body(default={}),
                        tenant: str = "",
                        authorization: str | None = Header(default=None),
                        x_tenant: str | None = Header(default=None)) -> dict[str, Any]:
    _check_auth(authorization)
    b = body if isinstance(body, dict) else {}
    ref = str(b.get("ref") or "").strip()[:200]
    if not ref:
        raise HTTPException(status_code=400, detail="缺少 ref")
    tid = _resolve_tid(x_tenant, str(b.get("tenant") or tenant or ""))
    if _get_row(tid, ref) is None:
        raise HTTPException(status_code=404, detail="分发记录不存在")
    res = await run_in_threadpool(process_one, ref, tid, True)
    return {"ok": True, **res}
