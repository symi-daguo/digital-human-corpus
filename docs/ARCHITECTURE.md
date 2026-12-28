# 系统架构

本文概述产品的组成部分、部署形态与关键数据流，帮助部署与二次开发。

---

## 1. 组成

| 模块 | 位置 | 职责 |
| --- | --- | --- |
| Android 客户端 | `app/` | 分时录音、VAD、本机 KWS、离线 ASR、可选本机清洗、上传与同步、日报/统计界面 |
| 服务端 | `server/`（FastAPI） | 接收上传、ASR、说话人分离、LLM 清洗、日报汇总、TTS、Agent API、工作台页面 |
| Mac 壳 | `macapp/`（SwiftUI） | 菜单栏常驻、拉起与守护服务、配对与模型设置、开机自启 |
| 桌面壳 | `desktop/`（Tauri 2） | Windows / Linux 外壳，复用服务端工作台 |
| 设计插件 | `dsh-plugin/`、`skills/digital-human/` | 供智能体读取语料的插件与技能说明 |

数据流：

```
手机采集 → 上传(8766) → 暂存/队列 → VAD 过滤 → ASR → 声纹聚类
                                              ↓
                                     LLM 清洗（可选）→ 按天汇总日报 → 工作台 / Agent API
```

---

## 2. 三档部署形态

| | **A 手机自算** | **B 服务端算** | **C 无服务端** |
|---|---|---|---|
| 手机做什么 | 采集 + VAD + ASR + 本机清洗 + 声纹 + 日报 | 采集 + VAD + 上传原始音频 | 同 A |
| 服务端做什么 | 存储与汇总（不加载模型） | ASR + LLM 清洗 + 日报 | — |
| 服务端要求 | 1–2 vCPU / 2–4GB RAM | 有可用本地 LLM 或已配置云端 API | — |

手机端通过 `GET /api/capability` 询问服务端是否会计算：

```json
{
  "ok": true,
  "tier": "compute",
  "llm": {"ready": true, "detail": "ready", "model": "...", "is_cloud": false},
  "version": "0.1.12"
}
```

- `compute`：服务端配置了可用模型（本地模型文件或云端 API）。
- `storage`：服务端不计算，手机会自行处理。

选档规则（`app/.../sync/Endpoints.kt` 的 `resolveTier`）：

| 手机 `computeMode` | 服务端 `compute` | 服务端 `storage` / 探不到 |
|---|---|---|
| `AUTO`（默认） | SERVER | PHONE |
| `PHONE` | PHONE | PHONE |
| `SERVER` | SERVER | PHONE |

拿不到能力声明（断网、旧版服务端、解析失败）一律按手机自算，避免语料静默排队。
结果缓存 60 秒；`tier == SERVER` 时手机跳过本地清洗，节省 CPU 与电量。

---

## 3. 模型与进程模型

- **本机模型不常驻主进程**：Mac 端的音频分类、ASR、声纹提取由按需子进程 `model_worker` 承担，
  管线空闲超过 `DH_MODEL_IDLE_SEC`（默认 180 秒）后整进程退出，由系统回收内存；
  下次处理自动拉起。
- **LLM 按窗口启停**：Mac 端本地 LLM（MLX，Qwen3.5-4B-4bit）由服务端按聚合窗口
  （默认 `DH_AGG_WINDOWS=13:00,17:45`）与积压批量（`DH_AGG_BATCH_MIN=30`）决定启停，
  窗口外空闲即释放内存。实时模式会令 LLM 常驻，需要更多内存。
- **手机端**：ASR 引擎在每 100 次转写或长音频后重建以回收原生内存；本机 LLM 由外部
  `llama-server` 提供，未启动时自动回退规则清洗。

模型清单与下载方式见 [`deployment.md`](deployment.md)、[`../NOTICE.md`](../NOTICE.md)。

---

## 4. 数据与隔离

- **一机一租户**：`data/tenants/<租户>/` 目录级物理隔离，每租户独立 SQLite 库，
  备份、导出、删除均为目录级操作。
- **鉴权**：除健康检查外接口需要 Bearer Token；手机配对 Token 与 Agent token 分离；
  显式留空 Token 时服务拒绝绑定非 loopback 地址。
- **隐私**：默认全本地运行，无遥测；Agent 出口脱敏；原始音频按回收策略自动删除，
  转写文本保留在数据库中。
- **备份**：启动自动快照滚动保留 7 份；表结构迁移只增列不删列。

---

## 5. 代码入口

| 入口 | 说明 |
| --- | --- |
| `server/run.py` | 服务端启动（HTTPS 8766 + 回环 HTTP 8767） |
| `server/app/routes.py` | HTTP/HTTPS 路由与业务编排 |
| `server/app/agent_api.py` | Agent 只读接口（契约见 `skills/digital-human/SKILL.md`） |
| `server/app/console.py` | 工作台页面（含「手机诊断」页签） |
| `server/app/phone_diag.py` | 手机遥测心跳与运行日志接收、设备健康判定与 24 小时时间轴空窗分析（遥测响应顺带下发 OTA 升级指令） |
| `server/app/phone_update.py` | 团队 OTA 包托管、流式上传与版本解析、Range 断点下载、定向推送开关 |
| `server/app/auto_dispatch.py` | 智能家居业务自动分流 outbox（日终入队、LLM 分类、工作台投递、退避重试与业务联动页接口，默认关闭） |
| `server/app/store.py` | SQLite 结构与存储 |
| `app/.../ui/` | Android Compose 页面 |
| `app/.../service/` | 前台采集与守护服务 |
| `app/.../local/` | 本机 ASR / LLM / HTTP 服务 |
| `macapp/Sources/` | macOS 壳与设置界面 |
