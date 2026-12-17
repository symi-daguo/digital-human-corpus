#!/bin/bash
# MiniCPM5-1B 端到端流水线：训练 → 合并 → GGUF → 量化 → 评测
#
# 用法：
#   ./pipeline.sh train   [ITERS] [LR] [GA]      # 训练
#   ./pipeline.sh build                          # 合并 + 转 GGUF + 量化 + 评测
#   ./pipeline.sh deploy                         # 推手机并实测
#
# 环境变量（默认值刻意不含本机绝对路径；机器相关路径请自己 export）：
#   V    MLX venv         默认 $HOME/mlx-env
#   WORK 工作目录         默认 $HOME/mlx-train（权重/数据/产物都在这）
#   SRC  HF 权重目录      默认 $HOME/models/MiniCPM5-1B
#   TPL  官方基线 GGUF    默认 /tmp/minicpm5-test/MiniCPM5-1B-Q4_K_M.gguf（提供词表/模板元数据）
#   DATA 训练数据子目录    默认 data/full
#   OUT  产物子目录       默认 out
set -e

# ⚠️ WORK 必须先赋值再 cd：否则会落在脚本所在目录（仓库 tools/training/），
#    产物就会散落在仓库里，且基线模型找不到导致评测起不来。
WORK=${WORK:-$HOME/mlx-train}
V=${V:-$HOME/mlx-env}
SRC=${SRC:-$HOME/models/MiniCPM5-1B}
TPL=${TPL:-/tmp/minicpm5-test/MiniCPM5-1B-Q4_K_M.gguf}
MLXMODEL=${MLXMODEL:-$HOME/models/MiniCPM5-1B-mlx}
DATA=${DATA:-data/full}
OUT=${OUT:-out}
ADAPTER=${ADAPTER:-$WORK/$OUT/v2/adapters.safetensors}
HERE=$(cd "$(dirname "$0")" && pwd)

cd "$WORK"

cmd=${1:-build}

case "$cmd" in
train)
  ITERS=${2:-2400}; LR=${3:-5e-5}; GA=${4:-4}
  echo "▶ 训练：$ITERS 步 / lr $LR / 梯度累积 $GA / 数据 $WORK/$DATA"
  D="$WORK/$DATA" ITERS="$ITERS" LR="$LR" GA="$GA" OUT="$OUT/v2" WORK="$WORK" \
    bash "$HERE/run_smoke.sh"
  ;;

build)
  echo "▶ 1/4 合并 LoRA 进 bf16 base"
  rm -rf "$WORK/$OUT/fused"
  "$V/bin/mlx_lm" fuse --model "$MLXMODEL" --adapter-path "$(dirname "$ADAPTER")" \
    --save-path "$WORK/$OUT/fused"

  echo "▶ 2/4 转 GGUF（f16）"
  "$V/bin/python" "$HERE/hf_to_gguf.py" --hf "$WORK/$OUT/fused" --template "$TPL" \
    --out "$WORK/$OUT/ft-hf-f16.gguf"

  echo "▶ 3/4 量化 Q4_K_M"
  /opt/homebrew/bin/llama-quantize "$WORK/$OUT/ft-hf-f16.gguf" \
    "$WORK/$OUT/minicpm5-1b-ft-Q4_K_M.gguf" Q4_K_M

  echo "▶ 4/4 评测（基线 vs 微调）"
  "$V/bin/python" "$HERE/eval_gguf.py" --model "$WORK/$OUT/minicpm5-1b-base-Q4_K_M.gguf" \
    --data "$WORK/$DATA/test.jsonl" --n "${N:-30}" --port 8931 --out "$WORK/$OUT/eval_base.json"
  "$V/bin/python" "$HERE/eval_gguf.py" --model "$WORK/$OUT/minicpm5-1b-ft-Q4_K_M.gguf" \
    --data "$WORK/$DATA/test.jsonl" --n "${N:-30}" --port 8932 --out "$WORK/$OUT/eval_ft.json"

  echo "▶ A/B 样本对比"
  "$V/bin/python" "$HERE/ab_test.py" "$WORK/$OUT/minicpm5-1b-base-Q4_K_M.gguf" \
    "$WORK/$OUT/minicpm5-1b-ft-Q4_K_M.gguf" "$WORK/$OUT/ab_result.json"
  ;;

deploy)
  PORT=${PORT:-1241}
  # n_ctx 默认 16384（2026-12-03）：日报总结要一次吃下全天内容（约 9000 token），
  # 原来的 2048 装不下 → llama-server 直接返回 400 exceed_context_size。
  # 4B（smarthome-4b-v10）在手机上只给得起 2048，换 1B 才腾得出这个上下文。
  CTX=${CTX:-16384}
  THREADS=${THREADS:-6}
  echo "▶ 推送到手机并启动（-c $CTX, -t $THREADS）"
  adb push "$WORK/$OUT/minicpm5-1b-ft-Q4_K_M.gguf" /data/local/tmp/
  adb shell "cd /data/local/tmp && nohup ./llama-server -m /data/local/tmp/minicpm5-1b-ft-Q4_K_M.gguf --host 127.0.0.1 --port $PORT -t $THREADS -c $CTX --jinja > /data/local/tmp/llama-mc1b.log 2>&1 &"
  adb forward tcp:8941 tcp:$PORT
  sleep 12
  curl -s http://127.0.0.1:8941/v1/chat/completions -H "Content-Type: application/json" \
    -d '{"messages":[{"role":"user","content":"你好"}],"max_tokens":60,"temperature":0,"chat_template_kwargs":{"enable_thinking":false}}'
  ;;

*)
  echo "未知命令: $cmd（train|build|deploy）"; exit 1;;
esac
