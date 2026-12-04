@echo off
REM 手机端启动（Windows）。用法：start-phone.bat 4b   或   start-phone.bat 2b
setlocal
set MODE=%1
if "%MODE%"=="" set MODE=4b

echo === 检查 adb ===
adb devices

if "%MODE%"=="4b" (
  set MAIN=/data/local/tmp/Qwen3.5-4B-Q4_K_M.gguf
  set DRAFT=/data/local/tmp/Qwen3.5-0.8B-Q4_K_M.gguf
) else (
  set MAIN=/data/local/tmp/Qwen3.5-2B-Q4_K_M.gguf
  set DRAFT=/data/local/tmp/Qwen3.5-0.8B-Q4_K_M.gguf
)

echo === 停旧进程 ===
adb shell "pkill -f llama-server 2>/dev/null"

echo === 启动 %MODE% + 0.8B draft（投机解码）===
adb shell "/data/local/tmp/llama-server -m %MAIN% -md %DRAFT% --spec-type draft-simple --spec-draft-n-max 8 --host 127.0.0.1 --port 1239 -t 6 -c 4096 --no-warmup > /data/local/tmp/llama.log 2>&1 &"

timeout /t 25 /nobreak >nul

echo === 端口转发 ===
adb forward tcp:1239 tcp:1239

echo === 健康检查 ===
curl -s http://127.0.0.1:1239/health
echo.

echo === 手机内存 ===
adb shell "cat /proc/meminfo | grep MemAvailable"
echo.
echo 服务已就绪：http://127.0.0.1:1239
