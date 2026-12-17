# 智能家居语音清洗 LoRA

面向门店 / 施工现场口述转写稿的文本清洗工具链：删除语气词、补标点、纠正行业术语同音误写，并把口语整理为可读的书面稿。

仓库只保留**可复用的模板、脚本与评测工具**；训练语料（真实对话）与模型权重体积大、涉及隐私，**一律不入库**。

## 当前模型选型

| 场景 | 模型 | 运行方式 | 说明 |
| --- | --- | --- | --- |
| Mac 主清洗 / 总结 | `Qwen3.5-4B-4bit`（MLX） | 服务端 `DH_LLM_BACKEND=mlx`（默认） | 术语纠正 94.4%，当前 Mac 生产首选 |
| 手机 / 端侧 GGUF | `smarthome-granite-v5-Q4_0.gguf` | `llama.cpp` `llama-server` | 当前手机生产模型；清洗效果达到验收线，脏话由服务端正则兜底 |
| 轻量蒸馏学生 | `Qwen3.5-0.8B` + LoRA | `llama.cpp` / MLX | 备选；显存与内存占用更低 |

> 模型权重文件放在本目录的 `models/` 下（已 gitignore），命名与启动脚本一致即可。

## 目录结构

```
lora/
├── VERSION                  当前 LoRA 版本
├── prompts/                 清洗 / 教师标注 prompt 模板
│   ├── clean_strong_v1.txt
│   ├── teacher_prompt_v4.txt
│   └── teacher_prompt_v5.txt
├── terms/
│   └── smarthome_terms.json 智能家居行业术语表（品牌 / 协议 / 平台 / 技术词）
├── scripts/
│   ├── start_granite_v5_mac.sh    在 Mac 启动 Granite V5 llama-server
│   ├── start_granite_v5_phone.sh  在 Android 端启动 Granite V5（adb 推送后执行）
│   ├── evaluate.py                对比 base / adapter 的四项指标
│   ├── extract-terms.py           从语料提取候选术语
│   ├── gen_clean.py               批量生成清洗结果
│   ├── train.sh                   训练入口
│   └── mlx2peft.py                MLX 权重转 PEFT 格式
├── kit/                     端侧推理辅助脚本与部署说明
├── data/                    训练语料（不入库，需本地准备）
└── models/                  模型权重（不入库，需本地下载）
```

## 启动模型

### Mac（MLX，默认生产）

```bash
# 服务端默认模型，首次启动按 docs/deployment.md 准备模型目录
DH_LLM_BACKEND=mlx DH_LLM_MODEL=qwen3.5-4b \
DH_LLM_SERVED_ID=/path/to/Qwen3.5-4B-4bit \
python3 server/run.py
```

### Mac（Granite V5 GGUF，可选）

```bash
# 先下载 smarthome-granite-v5-Q4_0.gguf 到 lora/models/
bash lora/scripts/start_granite_v5_mac.sh 8941
# 服务端指向该 OpenAI 兼容端点（外部后端不由服务端托管）
# DH_LLM_BASE_URL=http://127.0.0.1:8941/v1
# DH_LLM_MODEL=smarthome-granite-v5
# DH_LLM_SERVED_ID=
```

### 手机（Granite V5 GGUF）

```bash
# 将 llama.cpp 二进制与 GGUF 推送到 /data/local/tmp/smarthome/ 后
adb shell sh /data/local/tmp/smarthome/start_v5.sh
```

App 默认连接本机 `127.0.0.1:1239` 的 OpenAI 兼容服务；模型端口与启动参数请与 App 的默认配置保持一致。

## 评测

```bash
python lora/scripts/evaluate.py --data lora/data/clean/train-286.jsonl
python lora/scripts/evaluate.py --adapter lora/releases/adapter.safetensors \
  --data lora/data/clean/train-286.jsonl
```

指标包括：改动幅度、术语保留率、标签完整度（`[HH:MM]` 数量比）、语气词删除率。

## 数据与隐私

- `lora/data/`、`lora/models/`、`lora/releases/` 均在 `.gitignore` 中，**不会进入公开仓库**。
- 训练 / 评测语料必须来自自有合法数据，使用前请先脱敏（姓名、手机号、地址、公司名、账号等）。
- `training-windows/` 下的训练包只提交脚本与配置，`training-windows/data/` 同样排除在版本控制之外。

## 许可证

本目录代码与模板随主项目以 **AGPL-3.0** 发布；第三方模型与训练框架（LLaMA-Factory、verl、Qwen、Granite 等）的许可与使用限制见根目录 [`NOTICE.md`](../NOTICE.md)。