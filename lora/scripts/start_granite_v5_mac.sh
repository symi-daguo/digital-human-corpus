#!/bin/bash
# Granite V5 本地 llama-server（Mac）——供服务端 llm 适配层作为外部 OpenAI 后端使用。
# 用法：bash lora/scripts/start_granite_v5_mac.sh [port]
# 注意：服务端默认托管 mlx_lm；用外部 llama-server 需把 DH_LLM_SERVED_ID 置空，
#       并让 DH_LLM_BASE_URL 指向本脚本端口。停止托管后需自行保活。
set -e
PORT="${1:-8941}"
MODEL="$(cd "$(dirname "$0")/.." && pwd)/models/smarthome-granite-v5-Q4_0.gguf"
[ -f "$MODEL" ] || { echo "模型不存在：$MODEL" >&2; exit 1; }
exec /opt/homebrew/bin/llama-server -m "$MODEL" --host 127.0.0.1 --port "$PORT" \
  -c 8192 -t 8 --parallel 1 --no-warmup --reasoning off
