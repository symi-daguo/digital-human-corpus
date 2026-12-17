@echo off
chcp 65001 >nul
REM WePocketModel 1.0 4B 官方 LoRA 微调环境（verl 框架，不是 LLaMA-Factory）
REM 前置：Python 3.10 + Git(for bash) + NVIDIA BF16 显卡（4070 Ti 支持）

echo [1/4] 检查 Python 3.10（官方要求，其他版本可能不兼容）...
py -3.10 --version
if errorlevel 1 (
  echo 没找到 Python 3.10，请先安装: https://www.python.org/downloads/release/python-31015/
  pause
  exit /b 1
)

echo [2/4] 克隆 WePocket 官方仓库（含 finetune 框架）...
if not exist WePocketModel git clone --depth 1 https://github.com/Tencent/WePocketModel.git

echo [3/4] 建虚拟环境 + 装依赖（PyTorch CUDA 12.8 先装，再装官方 requirements）...
cd WePocketModel
py -3.10 -m venv .venv-finetune
call .venv-finetune\Scripts\activate.bat
python -m pip install --upgrade pip
python -m pip install torch==2.10.0 torchvision==0.25.0 --index-url https://download.pytorch.org/whl/cu128
python -m pip install -r finetune\requirements.txt

echo [4/4] 下载 4B 基座权重（约 8GB，HF 镜像）...
set HF_ENDPOINT=https://hf-mirror.com
python -c "from huggingface_hub import snapshot_download; snapshot_download('tencent/WePocketModel1.0-4B', local_dir='..\\models\\WePocketModel1.0-4B')"

echo.
echo 环境就绪。下一步：train_wepocket.bat
pause
