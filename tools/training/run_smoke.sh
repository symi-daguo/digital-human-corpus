#!/bin/bash
# MiniCPM5-1B 在 M1 Max 上的 LoRA 冒烟训练（实测峰值内存与 loss）
set -e
# 工作目录（放权重/数据/产物），可用环境变量覆盖；默认值刻意不含本机绝对路径
WORK=${WORK:-$HOME/mlx-train}
V=${V:-$HOME/mlx-env}
M=${M:-$HOME/models/MiniCPM5-1B-mlx}
cd "$WORK"
D=${D:-data/smoke}
ITERS=${ITERS:-20}
OUT=${OUT:-out/smoke}
NUM_LAYERS=${NUM_LAYERS:--1}
BS=${BS:-1}
SEQ=${SEQ:-1024}
LR=${LR:-1e-4}
FT=${FT:-lora}
GA=${GA:-1}
RANK=${RANK:-8}
ALPHA=${ALPHA:-16}
EPOCHS=${EPOCHS:-}

echo "=== 训练前内存 ==="
vm_stat | awk '/Pages free|Pages inactive|Pages active/{print "  "$0}'
sysctl vm.swapusage

/usr/bin/time -l "$V/bin/python" -m mlx_lm lora \
  --model "$M" --train \
  --data "$D" \
  --fine-tune-type "$FT" \
  --num-layers "$NUM_LAYERS" \
  --batch-size "$BS" \
  --iters "$ITERS" \
  --grad-accumulation-steps "$GA" \
  --learning-rate "$LR" \
  --max-seq-length "$SEQ" \
  --mask-prompt \
  --steps-per-report 5 \
  --val-batches 2 \
  --steps-per-eval 10 \
  --adapter-path "$OUT" 2>&1 | grep -vE "^\s*$|Warning|warn"

echo "=== 训练后内存 ==="
vm_stat | awk '/Pages free|Pages inactive|Pages active/{print "  "$0}'
sysctl vm.swapusage
