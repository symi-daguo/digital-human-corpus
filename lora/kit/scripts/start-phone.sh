#!/bin/bash
# 手机端启动（Mac/Linux）。用法：./start-phone.sh 4b|2b  [设备序列号]
set -e
MODE=${1:-4b}
DEV=${2:-}
ADB="adb"; [ -n "$DEV" ] && ADB="adb -s $DEV"

if [ "$MODE" = "4b" ]; then
  MAIN=/data/local/tmp/Qwen3.5-4B-Q4_K_M.gguf
else
  MAIN=/data/local/tmp/Qwen3.5-2B-Q4_K_M.gguf
fi
DRAFT=/data/local/tmp/Qwen3.5-0.8B-Q4_K_M.gguf

echo "=== 设备 ==="; $ADB devices
echo "=== 停旧进程 ==="; $ADB shell "pkill -f llama-server 2>/dev/null" || true
echo "=== 启动 $MODE + 0.8B draft ==="
$ADB shell "/data/local/tmp/llama-server -m $MAIN -md $DRAFT \
  --spec-type draft-simple --spec-draft-n-max 8 \
  --host 127.0.0.1 --port 1239 -t 6 -c 4096 --no-warmup > /data/local/tmp/llama.log 2>&1 &"
sleep 25
echo "=== 端口转发 ==="; $ADB forward tcp:1239 tcp:1239
echo "=== 健康检查 ==="; curl -s --max-time 5 http://127.0.0.1:1239/health; echo
echo "=== 内存 ==="; $ADB shell "cat /proc/meminfo | grep MemAvailable"
