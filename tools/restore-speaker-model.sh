#!/usr/bin/env bash
# 还原声纹模型 speaker_ecapa.onnx。
# 仓库不存单个 37.8MB 大文件，改存 11 个分片（speaker_ecapa.onnx.b64partN）。
# 用法：在仓库根目录执行  bash tools/restore-speaker-model.sh
#
# ⚠️ 2026-12-06 补 SHA256 校验：README 一直写着「脚本会校验 SHA256」，但此前
# 脚本只做拼接 + 解码，**没有任何校验**。11 个分片里只要有一片损坏或漏传，
# 就会静默产出一个坏模型并 exit 0 —— 声纹匹配率下降要到很久以后才暴露得出来。
# 现在还原后必须与下面的基准哈希一致，否则删掉产物并以非 0 退出。
#
# ⚠️ 2026-12-07 兼容两种分片格式：历史上有过两种存法 ——
#   · **原始二进制分块**（当前仓库）：11 块直接拼起来就是模型文件
#   · **base64 文本分片**（旧链）：拼起来是 ASCII，还要再 b64decode
# 两种都认：先按原始二进制比对哈希，不匹配再试 base64 解码。
# 早先只写了 base64 分支，对当前仓库会直接失败。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PART_DIR="$ROOT/tools/model-parts/speaker"
DIR="$ROOT/app/app/src/main/assets/speaker"
OUT="$DIR/speaker_ecapa.onnx"
mkdir -p "$DIR"

# 基准值：模型文件本身的哈希（与分片存法无关）。2026-12-07 实测 39593765 字节。
# 换模型时必须同步更新这两个常量，否则还原会被判失败。
EXPECTED_SHA256="e2d2048292e055f7b61cdec3db010503f35369b245bf0b3bbad021c9a91e4053"
EXPECTED_BYTES=39593765

python3 - "$PART_DIR" "$OUT" "$EXPECTED_SHA256" "$EXPECTED_BYTES" <<'PY'
import base64, glob, hashlib, os, sys

d, out, want_sha, want_bytes = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4])
parts = sorted(glob.glob(os.path.join(d, 'speaker_ecapa.onnx.b64part*')),
               key=lambda p: int(p.rsplit('part', 1)[1]))
if not parts:
    sys.exit('未找到模型分片：speaker_ecapa.onnx.b64part*')
print(f'分片 {len(parts)} 个：{os.path.basename(parts[0])} … {os.path.basename(parts[-1])}')

blob = b''.join(open(p, 'rb').read() for p in parts)
print(f'拼接后 {len(blob)} bytes')

# 格式一：原始二进制分块 —— 拼起来就是模型
data, how = blob, '原始二进制分块'
if hashlib.sha256(blob).hexdigest() != want_sha:
    # 格式二：base64 文本分片
    try:
        data = base64.b64decode(blob, validate=True)
        how = 'base64 分片'
    except Exception as e:
        sys.exit(
            f'分片既不是原始二进制（sha256 不匹配），也无法当 base64 解码：\n'
            f'  {type(e).__name__}: {e}\n'
            f'  拼接后 sha256: {hashlib.sha256(blob).hexdigest()}\n'
            f'  期望      sha256: {want_sha}\n'
            '某个分片已损坏或漏传。git checkout -- 该分片后重试。'
        )
print(f'识别为：{how}')

# 先写临时文件，校验通过才改名 —— 避免坏模型留在磁盘上被后续构建打包进去。
tmp = out + '.tmp'
with open(tmp, 'wb') as f:
    f.write(data)

got_sha = hashlib.sha256(data).hexdigest()
if len(data) != want_bytes or got_sha != want_sha:
    os.remove(tmp)
    sys.exit(
        '还原结果校验失败，已删除产物：\n'
        f'  字节数  期望 {want_bytes}  实际 {len(data)}\n'
        f'  SHA256  期望 {want_sha}\n'
        f'          实际 {got_sha}\n'
        '分片可能损坏或漏传。重新 git clone 后再试。'
    )

os.replace(tmp, out)
print(f'已还原并校验通过：{out} ({len(data)} bytes, sha256 {got_sha[:16]}…)')
PY
