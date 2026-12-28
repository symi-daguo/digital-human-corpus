"""手机远程诊断与运行日志回传（0.1.8）。

背景：手机不在电脑旁时 ADB / logcat 不可用。手机通过既有的鉴权 REST 通道
（局域网直连或 FRP 中转，Bearer Token 相同）周期上报：
  1) 最近一次采集状态快照（覆盖写 phone_status，一机一行）；
  2) 本地 service_event 自上次确认后的增量日志（phone_event 按 (install_key, client_event_id) 去重，
     每机最多保留最近 MAX_EVENTS_PER_DEVICE 条）。

服务端控制台 /console 的「手机诊断」页与本文件读取接口读取这些数据，并提供 24 小时
段级时间轴空洞分析，用于区分「环境安静未触发 VAD」与「录音循环卡死 / 系统静音麦克风 / 进程冻结」。
"""
from __future__ import annotations

import json
import logging
import math
import secrets
import time
from datetime import datetime
from typing import Any

from fastapi import APIRouter, Body, Header, HTTPException

from . import config, phone_update, profiles, store, tenants

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api")

MAX_EVENTS_PER_DEVICE = 2000
MAX_EVENTS_PER_BATCH = 100
MAX_STATUS_BYTES = 16 * 1024


def _check_auth(authorization: str | None) -> None:
    if config.TOKEN.strip():
        expected = f"Bearer {config.TOKEN}"
        if not authorization or not secrets.compare_digest(authorization, expected):
            raise HTTPException(status_code=401, detail="bad token")


def _resolve_tid(x_tenant: str | None, tenant: str, install_key: str) -> str:
    raw = (x_tenant or "").strip() or (tenant or "").strip() or tenants.DEFAULT_TENANT
    try:
        tid = tenants.resolve(raw).id
    except KeyError as e:
        raise HTTPException(status_code=403, detail=f"unknown tenant: {raw[:24]}") from e
    if install_key:
        p = profiles.get_profile(install_key)
        if p is not None:
            return p.tenant
    return tid


def _as_bool(v: Any, default: bool = False) -> bool:
    return v if isinstance(v, bool) else default


def _as_num(v: Any, default: float = 0.0) -> float:
    if isinstance(v, bool) or not isinstance(v, (int, float)):
        return default
    f = float(v)
    return f if math.isfinite(f) else default


def ingest_telemetry(tid: str, body: dict) -> dict[str, Any]:
    """原子写入一次心跳 + 一批增量事件。返回确认的 client_event_id 水位。"""
    install_key = str(body.get("install_key") or "")[:64]
    if not install_key:
        raise HTTPException(status_code=400, detail="missing install_key")
    device_label = str(body.get("device_label") or "")[:40]
    st = body.get("status")
    status_obj: dict[str, Any] = st if isinstance(st, dict) else {}
    payload_text = json.dumps(status_obj, ensure_ascii=False, separators=(",", ":"))
    if len(payload_text.encode("utf-8")) > MAX_STATUS_BYTES:
        payload_text = json.dumps({"truncated": True}, ensure_ascii=False)

    raw_events = body.get("events")
    events: list[tuple[int, float, str, str]] = []
    if isinstance(raw_events, list):
        for e in raw_events[:MAX_EVENTS_PER_BATCH]:
            if not isinstance(e, dict):
                continue
            cid = int(_as_num(e.get("id"), 0))
            if cid <= 0:
                continue
            at_ms = _as_num(e.get("at"), 0)
            # 客户端给的是 epoch 毫秒；异常时间戳（如 0）回退到当前时间
            at_s = at_ms / 1000.0 if 1.6e12 <= at_ms <= 2.2e12 else time.time()
            etype = str(e.get("type") or "")[:48]
            detail = str(e.get("detail") or "")[:240]
            events.append((cid, at_s, etype, detail))

    now = time.time()
    with store._lock:  # noqa: SLF001 - 与 store._write 同一锁模型，多语句一个事务提交
        conn = store.connect(tid)
        try:
            conn.execute(
                "INSERT INTO phone_status (install_key, device_label, updated_at, payload)"
                " VALUES (?,?,?,?)"
                " ON CONFLICT(install_key) DO UPDATE SET device_label=CASE WHEN excluded.device_label != '' THEN excluded.device_label ELSE phone_status.device_label END,"
                " updated_at=excluded.updated_at, payload=excluded.payload",
                (install_key, device_label, now, payload_text),
            )
            if events:
                conn.executemany(
                    "INSERT OR IGNORE INTO phone_event"
                    " (install_key, client_event_id, at, type, detail, received_at)"
                    " VALUES (?,?,?,?,?,?)",
                    [(install_key, cid, at_s, tp, dt, now) for cid, at_s, tp, dt in events],
                )
            conn.execute(
                "DELETE FROM phone_event WHERE install_key=? AND id NOT IN ("
                " SELECT id FROM phone_event WHERE install_key=? ORDER BY id DESC LIMIT ?)",
                (install_key, install_key, MAX_EVENTS_PER_DEVICE),
            )
            conn.commit()
        except Exception:
            conn.rollback()
            raise

    acked = max((c for c, *_ in events), default=0)
    return {"ok": True, "acked_event_id": acked}


@router.post("/phone/telemetry")
async def post_telemetry(body: dict = Body(default={}),
                         authorization: str | None = Header(default=None),
                         x_tenant: str | None = Header(default=None),
                         x_install_id: str | None = Header(default=None)) -> dict[str, Any]:
    _check_auth(authorization)
    if not isinstance(body, dict):
        raise HTTPException(status_code=400, detail="bad body")
    install = str(body.get("install_key") or x_install_id or "")[:64]
    tid = _resolve_tid(x_tenant, str(body.get("tenant") or ""), install)
    res = ingest_telemetry(tid, {**body, "install_key": install})
    st = body.get("status")
    vc_raw = st.get("version_code") if isinstance(st, dict) else 0
    vc = int(vc_raw) if isinstance(vc_raw, (int, float)) and not isinstance(vc_raw, bool) else 0
    res["update"] = phone_update.directive_for(tid, install, vc)
    return res


def compute_gaps(rows: list[dict[str, Any]], gap_min_ms: int = 600_000,
                 max_gap_ms: int = 6 * 3600 * 1000) -> list[dict[str, Any]]:
    """从 uploaded_segment 行（同一台设备、按 start_offset_ms 升序）找段级时间轴空洞。

    空洞定义：前一段结束到后一段开始之间的间隔超过 gap_min_ms 且不超过 max_gap_ms
    （超过 6 小时通常是夜间不在采集时段/无人说话，单独不列为日间空洞）。
    """
    out: list[dict[str, Any]] = []
    prev = None
    for r in rows:
        s = int(_as_num(r.get("start_offset_ms"), 0))
        d = max(0, int(_as_num(r.get("duration_ms"), 0)))
        if prev is not None:
            end_prev = int(prev["start_offset_ms"]) + max(0, int(prev["duration_ms"]))
            gap = s - end_prev
            if gap_min_ms < gap <= max_gap_ms:
                out.append({
                    "start_ms": end_prev,
                    "end_ms": s,
                    "start": datetime.fromtimestamp(end_prev / 1000).strftime("%Y-%m-%d %H:%M:%S"),
                    "end": datetime.fromtimestamp(s / 1000).strftime("%Y-%m-%d %H:%M:%S"),
                    "minutes": round(gap / 60000.0, 2),
                    "prev_src_seg": prev.get("src_seg_id"),
                    "next_src_seg": r.get("src_seg_id"),
                    "session_changed": prev.get("session_id") != r.get("session_id"),
                })
        prev = r
    return out


def assess_phone(updated_at: float, st: dict[str, Any], now: float) -> tuple[str, list[str]]:
    """按最新心跳快照给出健康等级（ok/warn/crit）与具体问题列表。"""
    issues: list[str] = []
    level = "ok"
    age = now - updated_at

    def bump(lv: str) -> None:
        nonlocal level
        rank = {"ok": 0, "warn": 1, "crit": 2}
        if rank[lv] > rank[level]:
            level = lv

    if age > 300:
        bump("warn")
        issues.append(f"心跳中断 {age / 60:.0f} 分钟未上报（手机可能断网、进程被清理或休眠冻结）")
    if not _as_bool(st.get("capture_running")):
        bump("warn")
        reason = "用户手动停止" if _as_bool(st.get("user_stopped")) else (
            "设置已暂停" if _as_bool(st.get("paused")) else "未在采集时段" if not _as_bool(st.get("in_capture_window"), True) else "采集服务未运行"
        )
        issues.append(f"采集未运行（{reason}）")

    if _as_bool(st.get("mic_silenced")):
        bump("crit")
        issues.append("麦克风正被系统静音或全零静音输入（可能其它应用抢占麦克风或后台录音权限受限）")

    read_age_ms = _as_num(st.get("audio_read_age_ms"), -1)
    if _as_bool(st.get("capture_running")) and read_age_ms > 15_000:
        bump("crit")
        issues.append(f"AudioRecord 已 {read_age_ms / 1000:.0f} 秒未读到音频帧（录音循环卡死/被系统暂停）")

    trig_paused = _as_bool(st.get("trigger_paused"))
    trig_up = _as_bool(st.get("trigger_up"))
    if trig_paused and trig_up:
        bump("warn")
        issues.append("状态不一致：triggerUp=true 但 triggerPaused=true（恢复信号未送达或乱序）")

    seg_age_ms = _as_num(st.get("last_segment_age_ms"), -1)
    rms = _as_num(st.get("rms_dbfs"), -80)
    if (_as_bool(st.get("capture_running")) and not trig_paused
            and not _as_bool(st.get("capture_paused")) and not _as_bool(st.get("playing_back"))
            and seg_age_ms > 1_200_000 and rms > -38):
        bump("warn")
        issues.append(f"有声压信号（{rms:.1f} dBFS）但已 {seg_age_ms / 60000:.0f} 分钟未切出新段（VAD 灵敏度/远场偏小声）")

    if not _as_bool(st.get("battery_opt_ignored"), True):
        bump("warn")
        issues.append("未加入系统电池优化白名单（后台/锁屏易被厂商省电策略限制或冻结）")

    pending_up = int(_as_num(st.get("pending_upload"), 0))
    if pending_up >= 50:
        bump("warn")
        issues.append(f"手机待上传段积压 {pending_up} 段")

    if _as_bool(st.get("low_memory")):
        bump("warn")
        issues.append("系统报告低内存（onTrimMemory / lowMemory）")
    return level, issues


def build_diagnostics(tid: str, install: str = "", gap_min: int = 10, limit_logs: int = 200) -> dict[str, Any]:
    now = time.time()
    statuses = store._query("SELECT * FROM phone_status ORDER BY updated_at DESC", tenant=tid)  # noqa: SLF001
    phones = []
    for row in statuses:
        ik = row["install_key"]
        if install and ik != install:
            continue
        try:
            st = json.loads(row["payload"] or "{}")
        except Exception:
            st = {}
        if not isinstance(st, dict):
            st = {}
        age_s = round(now - row["updated_at"], 1)
        level, issues = assess_phone(row["updated_at"], st, now)
        phones.append({
            "install_key": ik,
            "device_label": row["device_label"] or st.get("device_label") or "",
            "updated_at": row["updated_at"],
            "age_s": age_s,
            "health": level,
            "issues": issues,
            "status": st,
        })

    # 段级空洞（近 24h）：按 install_key 分组；旧数据无 install_key 时按 device_label 分组
    cutoff_ms = int((now - 24 * 3600) * 1000)
    segs = store._query(  # noqa: SLF001
        "SELECT install_key, device_label, session_id, src_seg_id, start_offset_ms, duration_ms,"
        " processed, speaker_label FROM uploaded_segment"
        " WHERE start_offset_ms >= ? ORDER BY start_offset_ms ASC", (cutoff_ms,), tenant=tid,
    )
    by_dev: dict[str, list[dict]] = {}
    for s in segs:
        key = s["install_key"] or f"label:{s['device_label']}"
        if install and s["install_key"] != install:
            continue
        by_dev.setdefault(key, []).append(s)
    gaps = []
    gap_ms = max(1, int(gap_min)) * 60 * 1000
    for key, rs in by_dev.items():
        for g in compute_gaps(rs, gap_min_ms=gap_ms):
            gaps.append({"install_key": key, **g})
    gaps.sort(key=lambda g: g["start_ms"], reverse=True)

    if install:
        logs = store._query(  # noqa: SLF001
            "SELECT client_event_id, at, type, detail FROM phone_event"
            " WHERE install_key=? ORDER BY at DESC, client_event_id DESC LIMIT ?",
            (install, max(1, min(int(limit_logs), 500))), tenant=tid,
        )
    else:
        logs = store._query(  # noqa: SLF001
            "SELECT install_key, client_event_id, at, type, detail FROM phone_event"
            " ORDER BY at DESC, id DESC LIMIT ?",
            (max(1, min(int(limit_logs), 500)),), tenant=tid,
        )

    today = datetime.fromtimestamp(now).strftime("%Y-%m-%d")
    unprocessed = store._query_one(  # noqa: SLF001
        "SELECT COUNT(*) AS n FROM uploaded_segment WHERE date=? AND processed=0", (today,), tenant=tid,
    )
    return {
        "ok": True,
        "server_time": now,
        "tenant": tid,
        "phones": phones,
        "gaps": gaps[:100],
        "gap_min": int(gap_min),
        "logs": logs,
        "unprocessed_today": int((unprocessed or {}).get("n", 0)),
        "agg_windows": config.AGG_WINDOWS_RAW,
        "ota": phone_update.public_manifest(tid),
    }


@router.get("/console/phone/diagnostics")
def get_diagnostics(authorization: str | None = Header(default=None),
                    x_tenant: str = Header(default=""), tenant: str = "",
                    install: str = "", gap_min: int = 10, limit_logs: int = 200) -> dict[str, Any]:
    _check_auth(authorization)
    tid = _resolve_tid(x_tenant, tenant, "")
    return build_diagnostics(tid, install=install[:64], gap_min=gap_min, limit_logs=limit_logs)
