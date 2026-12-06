#!/usr/bin/env bash
# 还原声纹模型 speaker_ecapa.onnx。
# 仓库不存单个 37.8MB 大文件，改存 base64 分片（speaker_ecapa.onnx.b64partN）。
# 用法：在仓库根目录执行  bash tools/restore-speaker-model.sh
#
# ⚠️ 2026-12-06 补 SHA256 校验：README 一直写着「脚本会校验 SHA256」，但此前
# 脚本只做拼接 + base64 解码，**没有任何校验**。11 个分片里只要有一片损坏或漏传，
# 就会静默产出一个坏模型并 exit 0 —— 声纹匹配率下降要到很久以后才暴露得出来。
# 现在还原后必须与下面的基准哈希一致，否则删掉产物并以非 0 退出。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIR="$ROOT/app/app/src/main/assets/speaker"
OUT="$DIR/speaker_ecapa.onnx"

# 基准值：由入库的 11 个分片还原得到（2026-12-06 实测，39593765 字节）。
# 改动分片后必须同步更新这两个常量，否则还原会被判失败。
EXPECTED_SHA256="e2d2048292e055f7b61cdec3db010503f35369b245bf0b3bbad021c9a91e4053"
EXPECTED_BYTES=39593765

python3 - "$DIR" "$OUT" "$EXPECTED_SHA256" "$EXPECTED_BYTES" <<'PY'
import base64, glob, hashlib, os, sys

d, out, want_sha, want_bytes = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4])
parts = sorted(glob.glob(os.path.join(d, 'speaker_ecapa.onnx.b64part*')),
               key=lambda p: int(p.rsplit('part', 1)[1]))
if not parts:
    sys.exit('未找到模型分片：speaker_ecapa.onnx.b64part*')
print(f'分片 {len(parts)} 个：{os.path.basename(parts[0])} … {os.path.basename(parts[-1])}')

blob = ''.join(open(p, encoding='ascii').read() for p in parts)
try:
    data = base64.b64decode(blob)
except Exception as e:  # base64 本身坏了（分片被截断/追加了脏字节）
    sys.exit(f'分片 base64 解码失败：{type(e).__name__}: {e}\n'
             '某个分片已损坏或被改动。git checkout -- 该分片后重试。')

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
