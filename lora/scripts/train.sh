#!/bin/bash
# 学生训练（0.8B，从 base 或指定 checkpoint 续训）
set -e
V=${V:-~/mlxvlm-env}
MODEL=${MODEL:-~/Downloads/models/qwen35-0.8b-mlx}
DATA=${DATA:-data}
ITERS=${ITERS:-500}
LR=${LR:-5e-5}
OUT=${OUT:-adapter.safetensors}
RESUME=${RESUME:-}

ARGS=(--model "$MODEL" --data "$DATA" --train-on-completions
      --batch-size 1 --gradient-accumulation-steps 4 --iters "$ITERS"
      --max-seq-length 1024 --learning-rate "$LR"
      --adapter-file "$OUT" --max-memory-gb 16 --grad-checkpoint
      --steps-per-report 50)
[ -n "$RESUME" ] && ARGS+=(--resume-adapter-file "$RESUME")

echo "训练 $ITERS 步 → $OUT"
caffeinate -i "$V/bin/python" -u -m mlx_vlm.train "${ARGS[@]}"
