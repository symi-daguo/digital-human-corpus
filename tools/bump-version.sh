#!/usr/bin/env bash
# bump-version.sh: 一次性同步仓库根 VERSION 文件到 Android 客户端。
#
# 用法：
#   ./tools/bump-version.sh <new_version>     # 指定具体版本
#   ./tools/bump-version.sh patch              # MAJOR.MINOR.PATCH+1
#   ./tools/bump-version.sh minor              # MAJOR.MINOR+1.0
#   ./tools/bump-version.sh major              # MAJOR+1.0.0
#
# 语义版本约定（SemVer）：
#   - PATCH：bug 修复、性能优化、文档更新（向后兼容）
#   - MINOR：新功能、新页面、不破坏 API 的变更
#   - MAJOR：不兼容的 API 变更、UI 大改
#
# ⚠️ 本项目有**两条版本线**（2026-12-03 查证后明确）：
#
#   · VERSION + app/app/build.gradle.kts  → 1.3.x 线（Android 客户端 + 服务端）
#   · macapp/ + desktop/                  → 1.0.x 线（两个桌面壳自己的节奏）
#
# 证据：dceab2f 之后壳停在 1.0.7，而应用一路走到 1.3.42，壳的版本文件
# 一次都没跟着改过；README 里 macOS 产物也是独立的 1.0.x 口径。
#
# 所以本脚本**只改 VERSION 与 Android versionName**，
# 不再碰 macapp/Resources/Info.plist、desktop/package.json、
# desktop/src-tauri/tauri.conf.json —— 把 1.0.x 的壳写成 1.3.43 是版本谎报。
# 壳要升版时单独改那三个文件（package.json / tauri.conf.json / Info.plist
# 要保持一致，Cargo.toml 是另一条 0.4.x 线）。
#
# 警告：脚本会直接改 VERSION 与 Android versionName。运行前请确认
#       工作树干净或有未提交修改已备份。
set -eo pipefail

cd "$(cd "$(dirname "$0")/.." && pwd)"

VERSION_FILE="VERSION"
GRADLE_FILE="app/app/build.gradle.kts"

current="$(cat "$VERSION_FILE" | tr -d '[:space:]')"

usage() {
    echo "用法: $0 <new_version|major|minor|patch>" >&2
    exit 1
}

[[ $# -eq 1 ]] || usage

target="$1"
if [[ "$target" = "major" || "$target" = "minor" || "$target" = "patch" ]]; then
    IFS='.' read -r M m p <<< "$current"
    case "$target" in
        major) M=$((M + 1)); m=0; p=0 ;;
        minor) m=$((m + 1)); p=0 ;;
        patch) p=$((p + 1)) ;;
    esac
    target="$M.$m.$p"
fi

if ! [[ "$target" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "ERROR: 版本号必须是 MAJOR.MINOR.PATCH 形式（如 1.2.3），收到 '$target'" >&2
    exit 2
fi

if [[ "$current" = "$target" ]]; then
    echo "INFO: 当前版本已经是 ${current}，无需改动"
    exit 0
fi

# 拒绝降版本：数字比较
IFS='.' read -r CM Cm Cp <<< "$current"
IFS='.' read -r TM Tm Tp <<< "$target"
if (( TM < CM )) || (( TM == CM && Tm < Cm )) || (( TM == CM && Tm == Cm && Tp < Cp )); then
    echo "ERROR: 不允许从 ${current} 降到 ${target}（SemVer 不允许）" >&2
    exit 3
fi

echo "Bumping $current → $target"

# 1. 根 VERSION
echo "$target" > "$VERSION_FILE"

# 2. Android: app/app/build.gradle.kts versionName
sed -i.bak "s|versionName = \".*\"|versionName = \"$target\"|" "$GRADLE_FILE"
rm -f "$GRADLE_FILE.bak"

# 3~4. macOS Info.plist / desktop package.json / tauri.conf.json —— **不动**
#
# 这三个文件在 1.0.x 线上，不跟 VERSION 同步（理由见文件头的「两条版本线」）。
# 原来这里会把它们改成 $target，等于把 1.0.7 的壳写成 1.3.43。
# 壳要升版时手工改这三处（package.json 与 tauri.conf.json 要一致）。

echo ""
echo "=== 验证同步结果 ==="
echo "VERSION:           $(cat "$VERSION_FILE")"
grep "versionName = " "$GRADLE_FILE" | head -1
echo ""
echo "以下三个文件在 1.0.x 线上，不随 VERSION 变化（本次未改）："
echo "  macapp/Resources/Info.plist       $(grep -A 1 CFBundleShortVersionString macapp/Resources/Info.plist | tail -1 | tr -d '\t ')"
echo "  desktop/package.json              $(grep '"version"' desktop/package.json | head -1 | tr -d ' ')"
echo "  desktop/src-tauri/tauri.conf.json $(grep '"version"' desktop/src-tauri/tauri.conf.json | head -1 | tr -d ' ')"

echo ""
echo "✅ 完成。下一步："
echo "  - Android: cd app && ./gradlew :app:assembleRelease"
echo "  - macOS:   cd macapp && swift build -c release + Scripts/build.sh"
echo "  - Desktop: cd desktop && npx tauri build"
echo "  - Server:  无需重 build（启动时从 VERSION 文件读取，bundle 内会自动同步）"
