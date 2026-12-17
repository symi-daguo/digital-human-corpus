#!/system/bin/sh
# Granite V5 在手机（联发科/骁龙通用，走现有 llama.cpp CPU）启动到 1241。
# 通过 adb push 到 /data/local/tmp/smarthome/ 后执行；老模型 1239 不受影响。
cd /data/local/tmp/smarthome || exit 1
export LD_LIBRARY_PATH=/data/local/tmp/smarthome/llama
MODEL=models/smarthome-granite-v5-Q4_0.gguf
[ -f "$MODEL" ] || { echo "missing $MODEL"; exit 1; }
nohup ./llama/llama-server -m "$MODEL" --host 127.0.0.1 --port 1241 \
  -c 8192 -t 6 -np 1 --no-warmup --reasoning off \
  > /data/local/tmp/smarthome/v5-1241.log 2>&1 &
echo "started V5 on 1241"
