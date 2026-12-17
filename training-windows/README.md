# Windows 训练包 —— 智能家居语料清洗 LoRA

给 Windows 训练机用的脚本与配置集合：**首选腾讯 WePocketModel 1.0 4B（官方 verl 框架）**，Qwen3.5-4B / 0.8B（LLaMA-Factory）保留作备选。

> **本目录不含语料与模型权重。** `data/`、`output/`、`.venv/`、模型目录均在 `.gitignore` 中；
> 真实语料涉及隐私，**不得提交到 Git 仓库**。模型权重由 Windows 训练机按脚本自行下载。

## 一、目录内容

| 文件 | 用途 |
| --- | --- |
| `setup_wepocket.bat` | WePocket 环境准备（Python 3.10 + verl + 下载 4B 权重） |
| `train_wepocket.bat` | WePocket 4B 一键训练（首选） |
| `convert_wepocket.py` | `train-400.jsonl` → WePocket 官方 generate 格式 |
| `setup.bat` | LLaMA-Factory 环境（Python 3.12 + PyTorch CUDA + LLaMA-Factory v0.9.5） |
| `train_4b.bat` / `train_4b_qlora.yaml` | Qwen3.5-4B QLoRA（备选） |
| `train.bat` / `train_0.8b_qlora.yaml` | Qwen3.5-0.8B QLoRA（8GB 显存低配） |
| `convert_data.py` | `train-400.jsonl` → LLaMA-Factory Alpaca 格式 |
| `dataset_info.json` | LLaMA-Factory 数据集注册 |
| `data/` | **不入库**，使用者本地准备（见下一节） |

## 二、本地准备 `data/`（不入库）

在训练机本地创建 `training-windows/data/`，放入下列文件：

| 文件 | 来源 / 格式 |
| --- | --- |
| `smarthome_terms.json` | 复制仓库公共模板：`lora/terms/smarthome_terms.json` |
| `prompt-clean.txt` | 复制仓库公共模板：`lora/prompts/clean_strong_v1.txt` |
| `train-400.jsonl` | 自有语料标注后的训练集（`system` / `user` / `assistant` 三段式，JSONL） |
| `raw-400.jsonl` | 对应原始语料（日期、术语密度等元数据） |
| `wepocket_generate.jsonl` | 由 `convert_wepocket.py` 生成（WePocket 格式） |
| `dh_clean_alpaca.json` | 由 `convert_data.py` 生成（LLaMA-Factory 格式） |
| `latest-corpus-*.jsonl` | 可选：自有语料备份 / 待标注数据；请先脱敏 |

> **脱敏红线**：入训语料必须自行脱敏（姓名、手机号、身份证、地址、公司名、账号、密钥等），
> 可使用 `tools/training/sanitize_audit.py` 做提交前扫描，退出码 0 才算通过。
> 语料只留在本机，切勿提交、上传或打包进公开仓库。

## 三、Windows 操作步骤

### 1. 前置条件

- Python 3.12（WePocket 路线用 3.10；按对应 `setup*.bat` 为准）
- NVIDIA 显卡驱动支持 CUDA 12.1+（`nvidia-smi` 可查看）
- 磁盘至少 30GB 可用（模型 + 依赖 + checkpoint）
- 8GB 显存可走 0.8B QLoRA；12GB 显存（如 RTX 4070 Ti）可走 4B QLoRA

### 2. 安装环境

```bat
setup_wepocket.bat
```
或备选路线：
```bat
setup.bat
```

脚本会检查 Python → 建 `.venv` → 安装 PyTorch（CUDA 12.1）与对应训练框架 → 打印显卡信息。若显示 `CUDA: False`，按脚本内提示重装 CUDA 版 PyTorch。

### 3. 训练

```bat
:: 首选：WePocketModel 1.0 4B
train_wepocket.bat

:: 备选：Qwen3.5-4B
train_4b.bat

:: 低配：Qwen3.5-0.8B（8GB 显存）
train.bat
```

- WePocket 输出目录：`output/wepocket-4b-clean/`
- Qwen3.5 输出目录：`output/dh-clean-4b/` 或 `output/dh-clean-0.8b/`

### 4. 显存不足时

在对应的 `*_qlora.yaml` 中把 `per_device_train_batch_size` 改为 `1`，或把 `cutoff_len` 降到 `1024`。

### 5. 取出成果

训练产出为 **LoRA adapter**（约 10–50MB）。发回 Mac 后按 `lora/README.md` 的流程评测、转换并下发到手机或服务端。

## 四、关键参数说明

| 参数 | 值 | 说明 |
| --- | --- | --- |
| `quantization_bit` | 4 | 4bit QLoRA，小显存可行；改 8 会 OOM |
| `template` | qwen | 必须与推理端模板一致，否则输出语义错乱 |
| `dataloader_num_workers` / `preprocessing_num_workers` | 0 | Windows spawn 模式下需为 0 |
| `cutoff_len` | 1024–2048 | 按配置与显存选择 |
| `per_device_train_batch_size` | 1–2 | 显存越小取越小，用梯度累积补有效 batch |
| `fp16` / `bf16` | fp16（老卡）/ 按配置 | 老卡不支持 bf16 时用 fp16 |
| `optim` | paged_adamw_8bit | 省显存 |

## 五、验收标准

训练完成后用评测集对比（见 `lora/scripts/evaluate.py`），达标线：

- 纠正明显同音错字、术语保留（如技术栈 / Aqara / KNX 等）
- 删除「嗯 / 那个 / 就是说 / 然后呢」等语气词
- 保留行首 `[HH:MM]` 时间戳与 `[说话人N]` 标签
- 不改变原意、不丢信息、不改变人称
- 与 base 模型量化后对比，术语纠正与标签完整度不退化

## 六、许可证

- LLaMA-Factory v0.9.5：Apache-2.0
- verl / WePocketModel 1.0：以官方仓库声明为准（Apache-2.0）
- Qwen3.5 系列：Apache-2.0
- 训练数据：使用者自有合法语料，**不入库、不随项目分发**
- 本项目脚本：AGPL-3.0（见根目录 `LICENSE`）