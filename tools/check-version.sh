#!/bin/bash
# 版本一致性自检
#
# 2026-11-03 立。起因：1.0.5 发布时 `desktop/package.json` 与
# `desktop/src-tauri/tauri.conf.json` 漏改，仍停在 1.0.4 —— 桌面端打出来的包
# 版本号会与 Android/macOS 不一致，而打包流程本身不会报错（静默漂移）。
# tones 之前也踩过同类（plist 停在 1.0.0）。
#
# ⚠️ 2026-12-04 修：本脚本原来把五个文件**都**跟 VERSION 比，于是自检永远 FAIL。
# 但 tools/bump-version.sh 文件头已明文写下「两条版本线」：
#   应用线  VERSION + gradle versionName          → 1.3.x
#   壳线    plist + desktop/package.json + tauri  → 1.0.x（独立节奏，
#           「把 1.0.7 的壳写成 1.3.43 是版本谎报」）
# 所以正确判据是：应用线两处互相比，壳线三处互相比，**跨线不比**。
#
# 用法：
#   tools/check-version.sh        # 一致 exit 0，不一致 exit 1
#   tools/check-version.sh -q     # 只输出结论
set -o pipefail
cd "$(dirname "$0")/.." || exit 1

QUIET=0
[ "${1:-}" = "-q" ] && QUIET=1

V=$(tr -d '[:space:]' < VERSION 2>/dev/null)
G=$(sed -nE 's/^.*versionName = "([^"]+)".*$/\1/p' app/app/build.gradle.kts 2>/dev/null | head -1)
P=$(plutil -extract CFBundleShortVersionString raw macapp/Resources/Info.plist 2>/dev/null)
D=$(sed -nE 's/^.*"version": "([^"]+)".*$/\1/p' desktop/package.json 2>/dev/null | head -1)
T=$(sed -nE 's/^.*"version": "([^"]+)".*$/\1/p' desktop/src-tauri/tauri.conf.json 2>/dev/null | head -1)

fail=0
[ "$QUIET" -eq 0 ] && echo "版本一致性检查（应用线基准 VERSION=${V}）"

# 应用线（1.3.x）：VERSION 与 gradle versionName 必须一致
check_app() {
    local name="$1" val="$2"
    if [ -z "$val" ]; then
        [ "$QUIET" -eq 0 ] && printf "  FAIL %-8s 读不到\n" "$name"
        fail=1
    elif [ "$val" = "$V" ]; then
        [ "$QUIET" -eq 0 ] && printf "  OK   %-8s %s\n" "$name" "$val"
    else
        [ "$QUIET" -eq 0 ] && printf "  FAIL %-8s %s  (应用线应为 %s)\n" "$name" "$val" "$V"
        fail=1
    fi
}

# 壳线（1.0.x）：三者只需**互相**一致，不跟 VERSION 比
check_shell() {
    local name="$1" val="$2" ref="$3"
    if [ -z "$val" ]; then
        [ "$QUIET" -eq 0 ] && printf "  FAIL %-8s 读不到\n" "$name"
        fail=1
    elif [ "$val" = "$ref" ]; then
        [ "$QUIET" -eq 0 ] && printf "  OK   %-8s %s\n" "$name" "$val"
    else
        [ "$QUIET" -eq 0 ] && printf "  FAIL %-8s %s  (壳线应与 plist %s 一致)\n" "$name" "$val" "$ref"
        fail=1
    fi
}

check_app "VERSION" "$V"
check_app "gradle" "$G"

[ "$QUIET" -eq 0 ] && echo "  -- 壳线（1.0.x，独立节奏；把壳写成应用线版本号是版本谎报）--"
check_shell "plist" "$P" "$P"
check_shell "desktop" "$D" "$P"
check_shell "tauri" "$T" "$P"

if [ $fail -ne 0 ]; then
    echo "版本不一致 -> 应用线跑 tools/bump-version.sh <目标版本>；" >&2
    echo "             壳线手工改 macapp/Resources/Info.plist + desktop/package.json + desktop/src-tauri/tauri.conf.json（三者一致）" >&2
    exit 1
fi
[ "$QUIET" -eq 0 ] && echo "  OK   应用线 ${V} / 壳线 ${P} 各自一致"
exit 0
