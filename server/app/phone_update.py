"""团队手机 OTA 推送升级（0.1.10）。

设计原则：
- 复用既有 Bearer Token 鉴权与 X-Tenant 空间隔离：APK 与清单按租户存放于
  `<DATA_DIR>/ota/<tenant_id>/`，不公开裸奔静态下载，也不用把内部 APK 传到外部网盘。
- Mac 端工作台上传 APK（分块流式写盘，不把 300MB 整包读进内存）→ 服务端流式算 SHA256、
  直接解析 APK 内 `AndroidManifest.xml` 读取真实 versionCode/versionName（杜绝手填版本写错）→
  原子替换清单并清理旧包（每租户最多保留最近 2 个安装包，防挤爆磁盘）。
- 手机端两种拉取方式：① 每 30s 遥测心跳响应里直接带 `update` 指令（推送最快 30 秒送达）；
  ② 手机打开 App / 周期 Worker 调 `GET /api/phone/app-update/check` 主动检查。
- 下载接口支持 HTTP `Range` 断点续传；手机下载后先验 SHA256 再验签名证书与当前安装包一致，
  最后通过系统安装器弹确认框（非 root 安卓系统强制要求用户点击一次）。
"""
from __future__ import annotations

import hashlib
import json
import logging
import os
import re
import shutil
import struct
import time
import zipfile
from pathlib import Path
from typing import Any, Iterator

from fastapi import APIRouter, Body, File, Form, Header, HTTPException, Request, UploadFile
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import StreamingResponse

from . import config, store, tenants

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api")

MAX_KEEP_APK = 2
CHUNK = 4 * 1024 * 1024
_STREAM_CHUNK = 1024 * 1024
CACHE = {"ts": 0.0, "mtime": 0.0, "data": None}


def _check_auth(authorization: str | None) -> None:
    import secrets
    if config.TOKEN.strip():
        expected = f"Bearer {config.TOKEN}"
        if not authorization or not secrets.compare_digest(authorization, expected):
            raise HTTPException(status_code=401, detail="bad token")


def _resolve_tid(x_tenant: str | None, tenant: str = "", install: str = "") -> str:
    from . import profiles
    raw = (x_tenant or "").strip() or (tenant or "").strip() or tenants.DEFAULT_TENANT
    try:
        tid = tenants.resolve(raw).id
    except KeyError as e:
        raise HTTPException(status_code=403, detail=f"unknown tenant: {raw[:24]}") from e
    if install:
        p = profiles.get_profile(install)
        if p is not None:
            tid = p.tenant
    return tid


def _ota_dir(tid: str) -> Path:
    d = config.DATA_DIR / "ota" / tid
    d.mkdir(parents=True, exist_ok=True)
    return d


def _manifest_path(tid: str) -> Path:
    return _ota_dir(tid) / "manifest.json"


def _load_manifest(tid: str) -> dict[str, Any] | None:
    p = _manifest_path(tid)
    try:
        st = p.stat()
    except OSError:
        return None
    if CACHE.get("data") is not None and CACHE.get("mtime") == st.st_mtime and CACHE.get("tid") == tid:
        return CACHE["data"]
    try:
        data = json.loads(p.read_text(encoding="utf-8"))
    except Exception:
        return None
    if not isinstance(data, dict):
        return None
    CACHE.update({"mtime": st.st_mtime, "tid": tid, "data": data})
    return data


def _save_manifest(tid: str, m: dict[str, Any]) -> None:
    p = _manifest_path(tid)
    tmp = p.with_suffix(".json.tmp")
    tmp.write_text(json.dumps(m, ensure_ascii=False, indent=2), encoding="utf-8")
    os.replace(tmp, p)
    CACHE["mtime"] = 0.0


def public_manifest(tid: str) -> dict[str, Any]:
    m = _load_manifest(tid)
    if not m:
        return {"published": False}
    d = _ota_dir(tid) / str(m.get("filename") or "")
    return {
        "published": True,
        "version_code": m.get("version_code"),
        "version_name": m.get("version_name"),
        "sha256": m.get("sha256"),
        "size_bytes": m.get("size_bytes"),
        "filename": m.get("filename"),
        "enabled": bool(m.get("enabled", False)),
        "auto_prompt": bool(m.get("auto_prompt", True)),
        "target_install_keys": m.get("target_install_keys") or [],
        "note": m.get("note") or "",
        "published_at": m.get("published_at"),
        "file_present": d.is_file(),
    }


def directive_for(tid: str, install_key: str, current_version_code: int) -> dict[str, Any] | None:
    """判断该设备是否应收到升级指令（纯函数逻辑便于单测）。"""
    m = _load_manifest(tid)
    if not m or not m.get("enabled"):
        return None
    vc = m.get("version_code")
    if not isinstance(vc, int) or vc <= 0 or vc <= current_version_code:
        return None
    targets = m.get("target_install_keys") or []
    if targets and install_key and install_key not in targets:
        return None
    d = _ota_dir(tid) / str(m.get("filename") or "")
    if not d.is_file():
        return None
    return {
        "version_code": vc,
        "version_name": m.get("version_name") or "",
        "sha256": str(m.get("sha256") or "").lower(),
        "size_bytes": int(m.get("size_bytes") or 0),
        "note": m.get("note") or "",
        "auto_prompt": bool(m.get("auto_prompt", True)),
        "download_url": "/api/phone/app-update/download",
    }


# --------------------------------------------------------------------------
# APK AndroidManifest.xml 解析（纯 Python 解析二进制 AXML，无外部命令依赖）
# --------------------------------------------------------------------------
def _decode_length8(buf: bytes, off: int) -> tuple[int, int]:
    v = buf[off]
    if v & 0x80:
        return ((v & 0x7F) << 8) | buf[off + 1], 2
    return v, 1


def _decode_length16(buf: bytes, off: int) -> tuple[int, int]:
    v = struct.unpack_from("<H", buf, off)[0]
    if v & 0x8000:
        v2 = struct.unpack_from("<H", buf, off + 2)[0]
        return ((v & 0x7FFF) << 16) | v2, 4
    return v, 2


def _parse_string_pool(chunk: bytes) -> list[str]:
    sc, _, flags, sstart, _ = struct.unpack_from("<5I", chunk, 8)
    offsets = [struct.unpack_from("<I", chunk, 28 + 4 * i)[0] for i in range(sc)]
    out: list[str] = []
    utf8 = bool(flags & 0x100)
    for o in offsets:
        pos = sstart + o
        try:
            if utf8:
                _, n1 = _decode_length8(chunk, pos)
                blen, n2 = _decode_length8(chunk, pos + n1)
                start = pos + n1 + n2
                out.append(chunk[start:start + blen].decode("utf-8", errors="replace"))
            else:
                slen, n = _decode_length16(chunk, pos)
                start = pos + n
                out.append(chunk[start:start + slen * 2].decode("utf-16-le", errors="replace"))
        except Exception:
            out.append("")
    return out


def parse_apk_version(apk_path: Path) -> tuple[int, str]:
    """从 APK 二进制 AndroidManifest.xml 读取 (versionCode, versionName)。

    同时按字符串名（`versionCode`/`versionName`）与资源 ID（0x0101021b/1c）双重识别属性。
    """
    with zipfile.ZipFile(apk_path) as z:
        data = z.read("AndroidManifest.xml")
    strings: list[str] = []
    pos = 0
    if len(data) < 8 or struct.unpack_from("<H", data, 0)[0] != 0x0003:
        raise ValueError("not a binary AndroidManifest.xml")
    top_hsize = struct.unpack_from("<H", data, 2)[0]
    pos = top_hsize
    while pos + 8 <= len(data):
        ctype, hsize, csize = struct.unpack_from("<HHI", data, pos)
        if csize <= 0:
            break
        chunk = data[pos:pos + csize]
        if ctype == 0x0001:  # string pool
            strings = _parse_string_pool(chunk)
        elif ctype == 0x0102 and len(chunk) >= 36:  # RES_XML_START_ELEMENT_TYPE
            hsize = struct.unpack_from("<H", chunk, 2)[0]
            name_idx = struct.unpack_from("<I", chunk, 20)[0]
            el_name = strings[name_idx] if 0 <= name_idx < len(strings) else ""
            if el_name == "manifest":
                # attributeStart 相对 attrExt 起点（即 chunk + headerSize）
                attr_start = struct.unpack_from("<H", chunk, 24)[0]
                attr_size, attr_count = struct.unpack_from("<HH", chunk, 26)
                base = hsize + attr_start
                vc, vn = 0, ""
                for i in range(attr_count):
                    ap = base + i * attr_size
                    if ap + 20 > len(chunk):
                        break
                    ns_i, aname_i, raw_i = struct.unpack_from("<3I", chunk, ap)
                    dtype = chunk[ap + 15]
                    ddata = struct.unpack_from("<I", chunk, ap + 16)[0]
                    aname = strings[aname_i] if 0 <= aname_i < len(strings) else ""
                    raw_s = strings[raw_i] if 0 <= raw_i < len(strings) and raw_i != 0xFFFFFFFF else ""
                    sval = raw_s or (strings[ddata] if 0 <= ddata < len(strings) else "")
                    if aname == "versionCode" or aname_i in (0,):
                        if aname != "versionCode":
                            continue
                        if dtype in (0x10, 0x11):
                            vc = int(ddata)
                        else:
                            try:
                                vc = int(str(sval).strip())
                            except Exception:
                                vc = int(ddata)
                    elif aname == "versionName":
                        vn = str(sval)
                if vc > 0:
                    return vc, vn
        pos += csize
    raise ValueError("versionCode not found in AndroidManifest.xml")


def sha256_of(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(CHUNK), b""):
            h.update(b)
    return h.hexdigest()


# --------------------------------------------------------------------------
# 手机端接口
# --------------------------------------------------------------------------
@router.get("/phone/app-update/check")
def check_update(authorization: str | None = Header(default=None),
                 x_tenant: str | None = Header(default=None),
                 x_install_id: str | None = Header(default=None),
                 current_version_code: int = 0, install: str = "") -> dict[str, Any]:
    _check_auth(authorization)
    install_key = install or (x_install_id or "")
    tid = _resolve_tid(x_tenant, "", install_key)
    d = directive_for(tid, install_key, current_version_code)
    return {"ok": True, "update_available": d is not None, "update": d}


def parse_range_header(range_header: str | None, total: int) -> tuple[int, int] | None:
    """解析 `Range: bytes=start-end`。合法返回 (start, end_inclusive)；非法/越界返回 None（由调用方回 416）。"""
    if not range_header:
        return None
    m = re.fullmatch(r"bytes=(\d*)-(\d*)", range_header.strip())
    if not m:
        return None
    a, b = m.group(1), m.group(2)
    if not a and not b:
        return None
    if not a:
        # bytes=-500 最后 500 字节
        n = int(b)
        if n <= 0:
            return None
        return max(0, total - n), total - 1
    start = int(a)
    end = int(b) if b else total - 1
    end = min(end, total - 1)
    if start < 0 or start >= total or end < start:
        return None
    return start, end


def _file_iter(path: Path, start: int, length: int) -> Iterator[bytes]:
    remaining = length
    with open(path, "rb") as f:
        f.seek(start)
        while remaining > 0:
            b = f.read(min(_STREAM_CHUNK, remaining))
            if not b:
                break
            remaining -= len(b)
            yield b


@router.get("/phone/app-update/download")
def download_apk(authorization: str | None = Header(default=None),
                 x_tenant: str | None = Header(default=None),
                 x_install_id: str | None = Header(default=None),
                 request: Request = None,
                 install: str = "") -> StreamingResponse:
    _check_auth(authorization)
    install_key = install or (x_install_id or "")
    tid = _resolve_tid(x_tenant, "", install_key)
    m = _load_manifest(tid)
    if not m:
        raise HTTPException(status_code=404, detail="no published package")
    p = _ota_dir(tid) / str(m["filename"])
    if not p.is_file():
        raise HTTPException(status_code=404, detail="package file missing")
    total = p.stat().st_size
    rng = parse_range_header(request.headers.get("range") if request is not None else None, total)
    headers = {"Accept-Ranges": "bytes"}
    if request is not None and request.headers.get("range") and rng is None:
        headers["Content-Range"] = f"bytes */{total}"
        raise HTTPException(status_code=416, detail="range not satisfiable", headers=headers)
    if rng is not None:
        start, end = rng
        length = end - start + 1
        headers["Content-Range"] = f"bytes {start}-{end}/{total}"
        headers["Content-Length"] = str(length)
        return StreamingResponse(_file_iter(p, start, length), status_code=206, media_type="application/vnd.android.package-archive", headers=headers)
    headers["Content-Length"] = str(total)
    return StreamingResponse(_file_iter(p, 0, total), status_code=200, media_type="application/vnd.android.package-archive", headers=headers)


# --------------------------------------------------------------------------
# 工作台管理接口
# --------------------------------------------------------------------------
@router.post("/console/phone/update/publish")
async def publish_package(file: UploadFile = File(...),
                          enabled: str = Form(default="1"),
                          auto_prompt: str = Form(default="1"),
                          target_install_keys: str = Form(default=""),
                          note: str = Form(default=""),
                          authorization: str | None = Header(default=None),
                          x_tenant: str | None = Header(default=None)) -> dict[str, Any]:
    _check_auth(authorization)
    tid = _resolve_tid(x_tenant, "", "")
    fname = str(file.filename or "app.apk")
    if not fname.lower().endswith(".apk"):
        raise HTTPException(status_code=400, detail="仅支持 .apk 安装包")

    odir = _ota_dir(tid)
    tmp = odir / f"upload_{int(time.time())}_{os.getpid()}.part"

    def _write_chunk(b: bytes, append: bool) -> None:
        with open(tmp, "ab" if append else "wb") as f:
            f.write(b)

    try:
        first = True
        total = 0
        while True:
            chunk = await file.read(CHUNK)
            if not chunk:
                break
            await run_in_threadpool(_write_chunk, chunk, not first)
            first = False
            total += len(chunk)
        if total < 1024 * 1024:
            raise HTTPException(status_code=400, detail="文件过小，不是有效 APK")

        sha = await run_in_threadpool(sha256_of, tmp)
        try:
            vc, vn = await run_in_threadpool(parse_apk_version, tmp)
        except Exception as e:
            raise HTTPException(status_code=400, detail=f"无法解析 APK 版本信息：{e}") from e

        dest_name = f"pkg_{vc}.apk"
        dest = odir / dest_name
        os.replace(tmp, dest)

        targets = [s.strip()[:64] for s in re.split(r"[,，\n]", target_install_keys or "") if s.strip()][:200]
        m = {
            "version_code": vc,
            "version_name": vn,
            "sha256": sha,
            "size_bytes": dest.stat().st_size,
            "filename": dest_name,
            "enabled": enabled in ("1", "true", "True", "on"),
            "auto_prompt": auto_prompt in ("1", "true", "True", "on"),
            "target_install_keys": targets,
            "note": (note or "")[:300],
            "published_at": time.time(),
        }
        _save_manifest(tid, m)
        _prune_old_apks(odir, keep_name=dest_name)
        log.info("console: OTA package published tenant=%s version=%s(%s) sha=%s enabled=%s",
                 tid, vn, vc, sha[:12], m["enabled"])
        return {"ok": True, "package": public_manifest(tid)}
    finally:
        if tmp.exists():
            try:
                tmp.unlink()
            except OSError:
                pass


def _prune_old_apks(odir: Path, keep_name: str) -> None:
    files = [p for p in odir.glob("pkg_*.apk") if p.name != keep_name]
    files.sort(key=lambda p: p.stat().st_mtime if p.exists() else 0, reverse=True)
    keep_extra = max(0, MAX_KEEP_APK - 1)
    for old in files[keep_extra:]:
        try:
            old.unlink()
        except OSError:
            pass


@router.post("/console/phone/update/rollout")
def update_rollout(body: dict = Body(default={}),
                   authorization: str | None = Header(default=None),
                   x_tenant: str | None = Header(default=None)) -> dict[str, Any]:
    _check_auth(authorization)
    tid = _resolve_tid(x_tenant, "", "")
    m = _load_manifest(tid)
    if not m:
        raise HTTPException(status_code=404, detail="尚未上传任何 APK")
    b = body if isinstance(body, dict) else {}
    if "enabled" in b:
        m["enabled"] = bool(b["enabled"])
    if "auto_prompt" in b:
        m["auto_prompt"] = bool(b["auto_prompt"])
    if "target_install_keys" in b:
        raw = b["target_install_keys"]
        if isinstance(raw, list):
            m["target_install_keys"] = [str(x).strip()[:64] for x in raw if str(x).strip()][:200]
        else:
            m["target_install_keys"] = [s.strip()[:64] for s in re.split(r"[,，\n]", str(raw or "")) if s.strip()][:200]
    if "note" in b:
        m["note"] = str(b["note"] or "")[:300]
    _save_manifest(tid, m)
    return {"ok": True, "package": public_manifest(tid)}


@router.get("/console/phone/update/status")
def rollout_status(authorization: str | None = Header(default=None),
                   x_tenant: str | None = Header(default=None),
                   tenant: str = "") -> dict[str, Any]:
    _check_auth(authorization)
    tid = _resolve_tid(x_tenant, tenant, "")
    return {"ok": True, "package": public_manifest(tid)}
