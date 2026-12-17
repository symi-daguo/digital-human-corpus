@echo off
chcp 65001 >nul
call .venv\Scripts\activate.bat

REM 转换数据（首次或数据更新后运行）
python convert_data.py

REM 把数据集注册和配置放进 LLaMA-Factory 安装目录
for /f "delims=" %%i in ('python -c "import llamafactory,os;print(os.path.dirname(llamafactory.__file__))"') do set LF=%%i
copy /Y dataset_info.json "%LF%\data\dataset_info.json"
copy /Y train_0.8b_qlora.yaml .\
copy /Y data\dh_clean_alpaca.json "%LF%\data\dh_clean_alpaca.json"

REM 训练（输出在本目录 output\ 下）
llamafactory-cli train train_0.8b_qlora.yaml
pause
