#!/bin/bash
# 从第三方 APK 里的 proot rootfs 模板，构建本项目的 rootfs.tar.gz
#
# 用法：./build-rootfs.sh <dsh.apk> [输出目录]
# 产物：<输出目录>/rootfs.tar.gz（约 328 MB）+ 同目录 sha256.txt
#
# 为什么要从 dsh.apk 取模板：它的 rootfs 自带 /opt/python（3.12 + pip）与
# /usr/lib/ld-linux-aarch64.so.1 —— Android 是 Bionic libc，宿主没有 glibc 链接器，
# 单独推一个 linux Python 进去必然 "No such file or directory"。
set -euo pipefail

APK="${1:?用法: $0 <dsh.apk> [输出目录]}"
OUT="${2:-$PWD/out}"
SRC_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$SRC_DIR/../.." && pwd)"
MODELS="${DH_MODELS_DIR:-$HOME/Library/Application Support/DigitalHuman/models}"

mkdir -p "$OUT"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

echo "[1/6] 提取 proot 与 rootfs 模板"
unzip -o -q "$APK" "lib/arm64-v8a/libproot.so" "lib/arm64-v8a/libproot-loader.so" \
                   "lib/arm64-v8a/libtalloc.so" "lib/arm64-v8a/libandroid-shmem.so" \
                   "assets/runtime/rootfs-arm64-v8a.tar.xz" -d "$WORK/ext"
mkdir -p "$SRC_DIR/src/main/jniLibs/arm64-v8a"
cp "$WORK/ext/lib/arm64-v8a/libproot.so" "$WORK/ext/lib/arm64-v8a/libproot-loader.so" \
   "$WORK/ext/lib/arm64-v8a/libtalloc.so" "$WORK/ext/lib/arm64-v8a/libandroid-shmem.so" \
   "$SRC_DIR/src/main/jniLibs/arm64-v8a/"
echo "      proot $(stat -f%z "$SRC_DIR/src/main/jniLibs/arm64-v8a/libproot.so") 字节"

echo "[2/6] 解压模板"
mkdir -p "$WORK/rootfs"
tar xf "$WORK/ext/assets/runtime/rootfs-arm64-v8a.tar.xz" -C "$WORK/rootfs"
du -sh "$WORK/rootfs" | sed 's/^/      /'

echo "[3/6] 裁剪（删别人的应用 / node / 文档 / 语言包）"
/bin/rm -rf "$WORK/rootfs/opt/dsh" "$WORK/rootfs/opt/node" "$WORK/rootfs/opt/dsh-go"
/bin/rm -rf "$WORK/rootfs"/usr/share/{doc,man,locale,info} "$WORK/rootfs"/var/cache/apt "$WORK/rootfs"/var/lib/apt/lists
du -sh "$WORK/rootfs" | sed 's/^/      /'

echo "[4/6] 装 aarch64 依赖（离线 wheel 解压，不走 pip install）"
SP="$WORK/rootfs/opt/python/lib/python3.12/site-packages"
mkdir -p "$SP" "$WORK/wheels"
python3 -m pip download --quiet \
  --platform manylinux_2_28_aarch64 --platform manylinux_2_17_aarch64 --platform manylinux2014_aarch64 \
  --python-version 312 --only-binary=:all: -d "$WORK/wheels" \
  fastapi uvicorn pydantic httpx python-multipart sherpa-onnx onnxruntime numpy
for w in "$WORK"/wheels/*.whl; do unzip -o -q "$w" -d "$SP"; done
echo "      $(ls "$WORK"/wheels | wc -l | tr -d ' ') 个 wheel"

echo "[5/6] 放业务代码与模型"
mkdir -p "$WORK/rootfs/app"
cp -R "$REPO/server/app/." "$WORK/rootfs/app/"
find "$WORK/rootfs/app" -name "__pycache__" -type d -exec /bin/rm -rf {} + 2>/dev/null || true
mkdir -p "$WORK/rootfs/models"
cp -R "$MODELS/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17" "$WORK/rootfs/models/" 2>/dev/null || \
  echo "      ⚠️ 缺 SenseVoice 模型，ASR 会不可用"
cp "$MODELS/speaker_ecapa.onnx" "$WORK/rootfs/models/" 2>/dev/null || \
  echo "      ⚠️ 缺 speaker_ecapa.onnx，声纹会不可用"

echo "[6/6] 打包"
tar czf "$OUT/rootfs.bin"   # 故意不叫 .gz：AGP 会自动解包 .gz -C "$WORK/rootfs" .
shasum -a 256 "$OUT/rootfs.bin" | tee "$OUT/sha256.txt"
ls -lh "$OUT/rootfs.bin"

echo
echo "下一步：cp $OUT/rootfs.bin $SRC_DIR/src/main/assets/"
