#!/usr/bin/env python3
"""从 GitHub Release 官方 API 同步在线宣传页的下载文件大小与 SHA256。

用法：
    python3 tools/update-showcase-hashes.py          # 发布后回填官方 size / sha256 到 docs/showcase/index.html
    python3 tools/update-showcase-hashes.py --check  # 只核对线上官方值与页面一致，不改文件（不一致退出 1）

说明：
- 版本号取自根目录 VERSION；自动查询 android-v<VERSION> 与 desktop-v<VERSION> 两个 Release。
- 优先用已登录的 gh CLI 调 GitHub API（避免匿名限流），没有 gh 时回退标准库 urllib 访问公开 API。
- 若 Release 或资产尚未上传完成，不修改页面，直接以非零退出并提示先发布资产。
"""
from __future__ import annotations

import json
import re
import subprocess
import sys
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
HTML_PATH = ROOT / "docs" / "showcase" / "index.html"
REPO = "symi-daguo/digital-human-corpus"


def fetch_release(tag: str) -> dict:
    endpoint = f"repos/{REPO}/releases/tags/{tag}"
    try:
        out = subprocess.run(
            ["gh", "api", endpoint], capture_output=True, text=True, timeout=30, check=True
        )
        return json.loads(out.stdout)
    except (OSError, subprocess.CalledProcessError, subprocess.TimeoutExpired):
        req = urllib.request.Request(
            f"https://api.github.com/{endpoint}",
            headers={"User-Agent": "digital-human-corpus-showcase-sync", "Accept": "application/vnd.github+json"},
        )
        with urllib.request.urlopen(req, timeout=30) as r:
            return json.loads(r.read().decode("utf-8"))


def expected_items(version: str) -> list[tuple[str, int, str]]:
    plan = [
        (f"android-v{version}", f"DigitalHuman_{version}_arm64.apk"),
        (f"desktop-v{version}", f"DigitalHuman_{version}_x64-setup.exe"),
        (f"desktop-v{version}", f"DigitalHuman_{version}_amd64.deb"),
        (f"desktop-v{version}", f"DigitalHuman_{version}_amd64.AppImage"),
    ]
    cache: dict[str, dict] = {}
    out = []
    for tag, fname in plan:
        if tag not in cache:
            cache[tag] = fetch_release(tag)
        assets = {a["name"]: a for a in cache[tag].get("assets", [])}
        if fname not in assets:
            raise SystemExit(f"未找到 Release 资产：{tag}/{fname}，请确认构建与上传已完成后再同步。")
        a = assets[fname]
        digest = (a.get("digest") or "").removeprefix("sha256:").strip()
        if not re.fullmatch(r"[0-9a-f]{64}", digest):
            raise SystemExit(f"资产 {fname} 缺少官方 SHA256 digest（GitHub 尚未完成处理？）。")
        size = int(a["size"])
        if size <= 0:
            raise SystemExit(f"资产 {fname} size 异常：{size}")
        out.append((fname, size, digest))
    return out


def render(html_text: str, items: list[tuple[str, int, str]]) -> str:
    s = html_text
    for fname, size, _sha in items:
        label = f"{size:,} 字节（{size / 1024 / 1024:.2f} MiB）"
        pat = rf'<span data-bytes-for="{re.escape(fname)}">.*?</span>'
        s, n = re.subn(pat, f'<span data-bytes-for="{fname}">{label}</span>', s, count=1, flags=re.S)
        if n != 1:
            raise SystemExit(f"页面中未找到字节标记 data-bytes-for={fname}（或重复 {n} 处）。")

    lines = []
    for idx, (fname, _size, sha) in enumerate(items):
        if idx:
            lines.append("")
        lines.append(f'<span class="hn">{fname}</span>')
        lines.append(sha)
    block = "\n".join(lines)
    s, n = re.subn(
        r"(<!-- HASH_BLOCK_START -->).*?(<!-- HASH_BLOCK_END -->)",
        lambda m: m.group(1) + "\n" + block + "\n" + m.group(2),
        s,
        count=1,
        flags=re.S,
    )
    if n != 1:
        raise SystemExit("页面缺少 HASH_BLOCK_START / HASH_BLOCK_END 标记。")
    return s


def main() -> int:
    check_only = "--check" in sys.argv[1:]
    version = (ROOT / "VERSION").read_text(encoding="utf-8").strip()
    original = HTML_PATH.read_text(encoding="utf-8")
    items = expected_items(version)
    updated = render(original, items)
    if check_only:
        if updated != original:
            print("FAIL: 展示页的大小或 SHA256 与 GitHub 官方 Release 不一致，请运行 python3 tools/update-showcase-hashes.py 更新", file=sys.stderr)
            return 1
        print(f"OK: 展示页 {version} 的 4 个安装包大小与 SHA256 与 GitHub 官方 Release 完全一致")
        return 0
    if updated != original:
        HTML_PATH.write_text(updated, encoding="utf-8")
        print(f"已同步 {len(items)} 个资产的官方大小与 SHA256 到 {HTML_PATH.relative_to(ROOT)}")
    else:
        print("展示页大小与 SHA256 已与官方一致，无需改动")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
