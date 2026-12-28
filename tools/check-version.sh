#!/bin/bash
# 版本一致性自检：全部版本文件必须与 VERSION 一致。
#
# 单一版本线。任何一处漂移都会让打出的包版本号与仓库声明不符，
# 而打包流程本身不会报错（静默漂移）。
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
C=$(sed -nE 's/^version = "([^"]+)".*$/\1/p' desktop/src-tauri/Cargo.toml 2>/dev/null | head -1)
S=$(sed -nE 's/^\*\*服务版本：([^（]*).*$/\1/p' skills/digital-human/SKILL.md 2>/dev/null | head -1 | tr -d ' ')

fail=0
[ "$QUIET" -eq 0 ] && echo "版本一致性检查（基准 VERSION=${V}）"

check() {
    local name="$1" val="$2"
    if [ -z "$val" ]; then
        [ "$QUIET" -eq 0 ] && printf "  FAIL %-8s 读不到\n" "$name"
        fail=1
    elif [ "$val" = "$V" ]; then
        [ "$QUIET" -eq 0 ] && printf "  OK   %-8s %s\n" "$name" "$val"
    else
        [ "$QUIET" -eq 0 ] && printf "  FAIL %-8s %s  (应为 %s)\n" "$name" "$val" "$V"
        fail=1
    fi
}

check VERSION "$V"
check gradle "$G"
check plist "$P"
check desktop "$D"
check tauri "$T"
check cargo "$C"
check SKILL "$S"

if [ $fail -ne 0 ]; then
    echo "版本不一致 -> 跑 tools/bump-version.sh <目标版本> 统一同步。" >&2
    exit 1
fi
[ "$QUIET" -eq 0 ] && echo "  OK   全部版本文件一致：${V}"
exit 0
