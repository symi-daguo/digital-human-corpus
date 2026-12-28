#!/usr/bin/env bash
# bump-version.sh: 一次性同步仓库根 VERSION 到全部版本文件。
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
# 同步范围（单一版本线）：VERSION、Android versionName/versionCode、
# macOS Info.plist、desktop package.json、tauri.conf.json、Cargo.toml、SKILL.md、
# 在线宣传页 docs/showcase/index.html（版本号、文件名与 Release 下载链接）。
#
# 警告：脚本会直接改上述文件。运行前请确认工作树干净或已备份。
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

# 2. Android: app/app/build.gradle.kts versionName + versionCode(+1)
# 2026-12-16 修：原脚本只改 versionName 不改 versionCode，
# 而 build.gradle.kts 要求「versionCode 每次发新包必须 +1（同签名可覆盖安装）」，
# 靠手改两次一次也会忘（196cacc 就把标题写成 v0.0.14 但 VERSION 只到 0.0.13）。
python3 - "$GRADLE_FILE" "$target" <<'PYEOF'
import re,sys
p,v=sys.argv[1],sys.argv[2]
s=open(p,encoding='utf-8').read()
s=re.sub(r'versionName = "[^"]*"', f'versionName = "{v}"', s, count=1)
m=re.search(r'versionCode = (\d+)', s)
if m:
    s=s[:m.start()]+f'versionCode = {int(m.group(1))+1}'+s[m.end():]
open(p,'w',encoding='utf-8').write(s)
PYEOF

# 3. macOS Info.plist（CFBundleShortVersionString + CFBundleVersion 构建号）
python3 - "$target" <<'PYEOF'
import re,sys
v=sys.argv[1]
p='macapp/Resources/Info.plist'
s=open(p,encoding='utf-8').read()
s=re.sub(r'(<key>CFBundleShortVersionString</key>\s*<string>)[^<]*(</string>)', rf'\g<1>{v}\g<2>', s, count=1)
build=v.split('.')[-1]
s=re.sub(r'(<key>CFBundleVersion</key>\s*<string>)[^<]*(</string>)', rf'\g<1>{build}\g<2>', s, count=1)
open(p,'w',encoding='utf-8').write(s)
PYEOF

# 4. desktop package.json / tauri.conf.json / Cargo.toml
python3 - "$target" <<'PYEOF'
import json,re,sys
v=sys.argv[1]
p='desktop/package.json'
d=json.load(open(p,encoding='utf-8')); d['version']=v
open(p,'w',encoding='utf-8').write(json.dumps(d,ensure_ascii=False,indent=2)+'\n')
# tauri.conf.json：保留两边的引号
p='desktop/src-tauri/tauri.conf.json'
s=open(p,encoding='utf-8').read()
s=re.sub(r'("version":\s*")[^"]*(")', lambda m: m.group(1)+v+m.group(2), s, count=1)
open(p,'w',encoding='utf-8').write(s)
# Cargo.toml：整行替换，避免正则捕获组歧义
p='desktop/src-tauri/Cargo.toml'
s=open(p,encoding='utf-8').read()
s=re.sub(r'(?m)^version = "[^"]*"$', f'version = "{v}"', s, count=1)
open(p,'w',encoding='utf-8').write(s)
PYEOF

# 5. SKILL.md 服务版本
python3 - "$target" <<'PYEOF'
import re,sys
v=sys.argv[1]
p='skills/digital-human/SKILL.md'
s=open(p,encoding='utf-8').read()
s=re.sub(r'服务版本：[^（]*', f'服务版本：{v}', s, count=1)
open(p,'w',encoding='utf-8').write(s)
PYEOF

# 6. 在线宣传页 docs/showcase/index.html（版本号、js-ver 徽标、下载文件名与 Release tag）
python3 - "$current" "$target" <<'PYEOF'
import re, sys
old, new = sys.argv[1], sys.argv[2]
p = 'docs/showcase/index.html'
s = open(p, encoding='utf-8').read()
s = s.replace(f'v{old}', f'v{new}')
s = s.replace(f'DigitalHuman_{old}_', f'DigitalHuman_{new}_')
s = re.sub(r'(<meta name="release-version" content=")[^"]+(")', rf'\g<1>{new}\g<2>', s, count=1)
s = re.sub(r'(<span class="js-ver">)[^<]+(</span>)', rf'\g<1>{new}\g<2>', s)
# 升版本时尚未构建上传新 Release，绝不能把旧版本的 SHA256 配到新文件名下面：
# 先把哈希区块替换为待同步提示，发布完成后运行 tools/update-showcase-hashes.py 回填官方值。
s = re.sub(
    r'(<!-- HASH_BLOCK_START -->).*?(<!-- HASH_BLOCK_END -->)',
    lambda m: m.group(1) + '\n# 新版本发布后请运行：python3 tools/update-showcase-hashes.py 同步官方大小与 SHA256\n' + m.group(2),
    s, flags=re.S,
)
open(p, 'w', encoding='utf-8').write(s)
PYEOF

echo ""
echo "=== 验证同步结果 ==="
echo "VERSION:           $(cat "$VERSION_FILE")"
grep "versionName = " "$GRADLE_FILE" | head -1
echo "plist:             $(plutil -extract CFBundleShortVersionString raw macapp/Resources/Info.plist 2>/dev/null)"
echo "desktop:           $(grep '"'"'"version"'"'"' desktop/package.json | head -1 | tr -d ' ')"
echo "tauri:             $(grep '"'"'"version"'"'"' desktop/src-tauri/tauri.conf.json | head -1 | tr -d ' ')"
echo "cargo:             $(grep '^version' desktop/src-tauri/Cargo.toml | head -1)"
echo "SKILL:             $(grep '服务版本' skills/digital-human/SKILL.md | head -1)"

echo ""
echo "✅ 完成。下一步："
echo "  - Android: cd app && ./gradlew :app:assembleRelease"
echo "  - macOS:   cd macapp && swift build -c release + Scripts/build.sh"
echo "  - Desktop: cd desktop && npx tauri build"
echo "  - Server:  无需重 build（启动时从 VERSION 文件读取，bundle 内会自动同步）"
