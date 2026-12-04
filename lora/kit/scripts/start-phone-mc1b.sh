#!/system/bin/sh
# 启动 MiniCPM5-1B 自训模型（清洗 + 对话/工具调用）——手机端脚本
#
# 用法（先推模型与本脚本）：
#   adb push <GGUF> /data/local/tmp/smarthome/models/minicpm5-1b-ft-Q4_K_M-v3.gguf
#   adb push start-phone-mc1b.sh /data/local/tmp/smarthome/start_mc1b.sh
#   adb shell "sh /data/local/tmp/smarthome/start_mc1b.sh 4096 4"
#
# ⚠️ 不要加 -sp（2026-12-03 实测，2026-12-04 更正上一版的错误结论）
#   MiniCPM5 词表里 <function(18) </function(19) <param(20) </param(21) 这些
#   工具调用标签被标成 **CONTROL token**，而 llama.cpp 默认不打印 control token
#   → 标签会被剥掉。`-sp` 确实能把标签打出来，**但手机（12843）与 Mac（12774）
#   两版 llama.cpp 都会把整个输出打成 `******` 垃圾**，清洗域与对话域一起废掉。
#   → 结论：结构化 XML 工具调用在当前 llama.cpp 上走不通。改走**自然语言意图**
#     （模型直接说「将客厅灯光打开」），由 Hermes 规则层解析（实测 14/14 = 100%）。
#
# ⚠️ 推理协议
#   清洗域：/completion + 手工拼 prompt（system = 强改写 prompt）
#   对话域：/completion + 手工拼 prompt（system = 管家 prompt + tools 块）
#   **不要用 /v1/chat/completions**：llama.cpp 默认给 assistant 起始追加
#   `<think>\n\n</think>\n\n`，与训练时的渲染不一致 → 输出为空；
#   传 chat_template_kwargs={"enable_thinking":null} 又会触发 500（peg 格式检测）。
#
# ⚠️ q/k 行置换：转换器默认带 permute_qk（对齐官方 GGUF 的 interleaved 行序）。
#    实测置换版与不置换版在手机上都能正常输出——上一版写「必须置换」是错的，
#    保持与官方一致即可，不必当成硬前提。
cd /data/local/tmp/smarthome || exit 1
export LD_LIBRARY_PATH=/data/local/tmp/smarthome/llama
pkill -f llama-server 2>/dev/null
sleep 2
MODEL=${MODEL:-models/minicpm5-1b-ft-Q4_K_M-v3.gguf}
CTX=${1:-4096}
TH=${2:-4}
LOG=/data/local/tmp/smarthome/mc1b.log
nohup ./llama/llama-server -m "$MODEL" --host 127.0.0.1 --port 1239 \
  -t "$TH" -c "$CTX" -np 1 --no-warmup --jinja \
  > "$LOG" 2>&1 &
echo "started model=$MODEL ctx=$CTX threads=$TH"
