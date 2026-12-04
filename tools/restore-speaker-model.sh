#!/usr/bin/env bash
# 还原声纹模型 speaker_ecapa.onnx。
# 仓库不存单个 37.8MB 大文件，改存 base64 分片（speaker_ecapa.onnx.b64partN）。
# 用法：在仓库根目录执行  bash tools/restore-speaker-model.sh
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIR="$ROOT/app/app/src/main/assets/speaker"
OUT="$DIR/speaker_ecapa.onnx"

python3 - "$DIR" "$OUT" <<'PY'
import base64, glob, os, sys
d, out = sys.argv[1], sys.argv[2]
parts = sorted(glob.glob(os.path.join(d, 'speaker_ecapa.onnx.b64part*')),
               key=lambda p: int(p.rsplit('part', 1)[1]))
if not parts:
    sys.exit('未找到模型分片：speaker_ecapa.onnx.b64part*')
blob = ''.join(open(p, encoding='ascii').read() for p in parts)
data = base64.b64decode(blob)
with open(out, 'wb') as f:
    f.write(data)
print(f'已还原：{out} ({len(data)} bytes)')
PY
