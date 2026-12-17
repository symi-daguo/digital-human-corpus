@echo off
chcp 65001 >nul
REM 用 WePocket 官方 verl 框架做生成任务的 LoRA 微调

REM 转换语料（400 条 -> 官方 generate 格式）
python convert_wepocket.py

cd WePocketModel
call .venv-finetune\Scripts\activate.bat

set HF_ENDPOINT=https://hf-mirror.com
set BASE=%~dp0models\WePocketModel1.0-4B
set DATA=%~dp0data\wepocket_generate.jsonl
set RUN=%~dp0output\wepocket-4b-clean

REM 单卡 Generate 任务微调（官方脚本，纯文本语料）
CUDA_VISIBLE_DEVICES=0 NPROC_PER_NODE=1 bash finetune/train/scripts/generate.sh --model "%BASE%" --data "%DATA%" --output "%RUN%" --epochs 3 --batch-size 1

echo.
echo 训练完成，adapter 在 %RUN%\
pause
