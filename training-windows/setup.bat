@echo off
chcp 65001 >nul
REM 数字人语料清洗训练 —— Windows 一键环境准备
REM 需要：Python 3.12 + NVIDIA 显卡驱动（支持 CUDA 12.1+）

echo [1/5] 检查 Python 版本...
python --version
python -c "import sys; assert (3,12) <= sys.version_info[:2] < (3,14), '需要 Python 3.12 或 3.13'" || goto :fail

echo [2/5] 创建虚拟环境...
if not exist .venv python -m venv .venv
call .venv\Scripts\activate.bat

echo [3/5] 升级 pip 并安装 PyTorch(CUDA 12.1)...
python -m pip install -q --upgrade pip
python -m pip install -q torch torchvision torchaudio --index-url https://download.pytorch.org/whl/cu121

echo [4/5] 安装 LLaMA-Factory v0.9.5 + bitsandbytes...
python -m pip install -q "llama-factory==0.9.5" bitsandbytes accelerate peft

echo [5/5] 验证...
python -c "import torch; print('CUDA:', torch.cuda.is_available(), '显卡:', torch.cuda.get_device_name(0) if torch.cuda.is_available() else '无')"
llamafactory-cli version

echo.
echo 环境就绪。下一步：train.bat
pause
exit /b 0

:fail
echo 环境检查失败，见上方错误。
pause
exit /b 1
