# 变更日志

本文件记录**当前这条开源主线**（0.0.x）的版本演进。

> **关于版本线**：0.0.x 是隐私重发后的新主线 —— 旧版本因历史泄露已整体删除，
> 不再维护。0.0.1 之前的历史不在本仓库，也不在本文件里。

格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

## [0.0.20] — 2026-12-17

FunASR-Nano 终稿模型初始化防护补全。

### 修复

- **缺少 `merges.txt` 同样会杀进程**：实测 sherpa-onnx 的 FunASR-Nano tokenizer 初始化
  在 `Qwen3-0.6B/merges.txt` 缺失时也会 C++ `exit(255)`；调用前校验补上 `merges.txt`，
  缺任一 tokenizer 文件即告警并安全降级保留增量转写；补充对应单元测试（37 项）。
- README 与 `docs/deployment.md` 同步注明 `vocab.json` 与 `merges.txt` 均为必需。

## [0.0.19] — 2026-12-17

运行日志、采集同步、清洗准确性与交互逻辑的全量审查修复。

### 修复

- **Android 17 后台拉 DSH 刷屏**：`TalkController` 自动模式只在本地唤醒词命中后才尝试
  打开 DeepSeek Harness Go，并加 15 秒限频；App 在后台时不再直接 `startActivity`
  （Android 17 会 `Background activity launch blocked!` 且不抛异常），改为发送可点击通知，
  手动点击「对话」仍直接拉起；同时修正旧实现误报「已打开」的问题
- **LOCAL 模式上传竞态丢段**：上传待办改为只看 `uploadedAt` 是否为空，不再只看
  `status=PENDING`；本地清洗先完成后状态变为 `PROCESSED` 的段也会补传。修复 2026-12-16
  手机 1391 段中 314 段（约 35 分钟音频）漏传 Mac、两端日报不一致的问题；
  `markSynced` 不再把 `PROCESSED` 降级回 `SYNCED`，`/api/v1/sync/status` 的待传数同步修正
- **本机模式保留期清理失效**：`RetentionWorker` 与 LRU 改用 `purgeableBefore`
  （已上传到期，或已本机清洗 `PROCESSED` 且录制到期），修复本机模式音频永远不被清理、
  长期占满存储的问题；文字与清洗稿仍永久保留
- **日终 final 请求被丢弃**：`pipeline.trigger` 到自动补跑上限时，排队中的 `final_pass`
  额外放行一轮，不再整体 drop；`final_pass` 即使没有新段/关闭重转也会执行清理并
  `mark_final`，避免 `final_at=0`、音频不回收与终稿总结缺失
- **总结时间块缓存**：`daily_summary` 的每块概括按 prompt+文本哈希落盘缓存，只缓存
  非空结果；避免多轮收尾重复计算全部时间块导致单轮数分钟与超时
- **日志降噪**：`pipeline.trigger` 窗口外 deferred 日志按 key 每 10 分钟最多一条；
  声纹大簇跳过日志由每簇一条 WARNING 改为集合变化时一条 INFO

- **上传段号复用导致旧转写错配**：手机重建本地库后段号从 1 重新发号，与服务端历史
  段号撞车，服务端旧「重传保护」会保留旧文本、只覆盖新音频，实测 2026-12-16/17 日报
  把旧转写错配到新录音（12-16 平均 99 字符/段、650 段 >10 字符/秒）。修复：
  手机端改用 DataStore 持久单调段号（`SettingsStore.allocateSegmentId`，清库后不回退）；
  服务端上传时若已有行日期不同或音频字节变化，清空旧转写并重新 ASR；同日同字节仍保留
  已清洗结果，避免重复计算
- **待传队列整行查询撑爆 CursorWindow**：`pendingUpload()` 改为只查 6 列最小投影、
  按开始时间倒序分批（每批 100），待传数改用 `COUNT(*)`；新增 v8→v9 迁移与
  `uploadEnabled` 字段：升级前未上传且早于昨天 00:00 的遗留段不再灌入 Mac，
  昨天+今天及之后新录段仍会自动补传，`requeue` 可显式重新开放
- **无变化补标轮重复算总结**：原始转写未变化且非 final 轮时沿用既有干净稿/总结，
  只补说话人角色；避免每次 roleless 补标都白跑数分钟 LLM 总结
- **final 轮补齐与调度**：`_plan_next_round()` 在自动补跑达上限时仍保留未执行的
  final 轮；无新段但 final_pass 时不再早退为「no new segments」

- **FunASR-Nano 模型缺文件导致日终轮杀进程**：实测 `Qwen3-0.6B/vocab.json` 缺失时
  sherpa-onnx 在 C++ 层直接 `exit(255)`，整个服务进程退出、final 轮中断。现在加载前
  校验 `vocab.json`，缺失时记录一次告警并安全降级为保留增量转写，不再崩溃
- **roleless 补标范围收敛**：只对 `processed=1` 的已转写段做声纹补标，避免积压时把
  尚未转写的段提前送去聚类、每轮空耗大量声纹计算；同时单轮转写上限支持
  `DH_MAX_SEGS_PER_ROUND` 环境变量（默认仍 120，仅数据修复时临时调大）
- **无变化补标轮跳过 LLM**：原始稿未变化且非 final 时沿用既有干净稿/总结

### 测试

- 新增回归测试（共 36 项通过）：final 保留/final_pass 无新段落终稿、总结块缓存命中与
  prompt 失效、上传日期/音频变化重置旧转写、已有行探测、分段上传与清理条件、FunASR-Nano 缺 vocab.json 安全降级
- 真机与 Mac 验收结果见 `docs/verification.md` 的 v0.0.19 章节

## [0.0.18] — 2026-12-16

长期运行稳定性 + 跨平台构建工具链升级。

### 修复

- **Mac 壳停止/重启清场精确化**：不再用 `pkill -f "Contents/Resources/server/run.py"`
  与 `pkill -f "mlx_lm.server"` 全局匹配（会误杀用户手动起的其它 mlx / llama-server）；
  改为按本应用监听端口检查监听进程、逐项校验命令行，模型只认本应用 pid 文件或带本应用
  数据/模型目录的进程，先 SIGTERM 等待再按需 SIGKILL
- **本地文字模型生命周期统一归服务端**：移除 Mac Swift 壳重复拉起 mlx-lm 的旧路径
  （该路径直写 `logs/llm.log` 绕过轮转）；所有本地后端均由服务端 spawn，日志统一走
  `RotatingFileHandler(20MB × 5)`
- **切换云端/外部后端时释放本地模型**：`llm.reconcile_backend()` 不再在云端模式直接
  return，会按 pid 文件/内存句柄回收此前托管的 mlx；工作台保存 LLM/窗口配置后立即
  reconcile，不再等下一轮 60s 守护；窗口外不误杀非本模块托管的外部后端
- **停止前校验进程归属**：按 pid 停止前用 `ps`/`tasklist` 确认确为 `mlx_lm.server` /
  `llama-server` / `run-llm.sh`，降低 pid 复用误杀风险；服务端优雅退出时在 lifespan
  回收自己托管的模型进程，释放 3~4GB 内存

### 构建与 CI

- GitHub Actions 升级到最新稳定版：`actions/checkout@v7`、`dtolnay/rust-toolchain@stable`、
  `actions/setup-node@v7`、`actions/upload-artifact@v7`、`softprops/action-gh-release@v3`
- CI Node 由 22 升级到最新 LTS 26（`desktop/package.json` 最低要求 Node ≥ 24）

### 测试与文档

- 新增 7 项回归测试（共 24 项）：云端切换回收自有后端/不碰外部后端、窗口外不杀未托管
  端口监听、pid 非模型进程拒绝停止、服务退出仅回收自有后端、`llm.log` 文件级实际轮转
- README / deployment / training-plan 同步最新构建标签与安全重启方式
- **隐私复扫清除 0.0.17 历史残留**：联系人人名、方言示例中的真实转写、本机用户名路径与
  文档/注释中的内部 App 包名等全部替换为脱敏占位/配置读取（`tools/diagnose_speaker.py` 改用
  `DH_SELF_ALIASES`）；公开仓库重建为仅含 v0.0.18 的单一干净提交，旧提交对象、
  `desktop-v0.0.17` 标签与 Release 一并删除

## [0.0.17] — 2026-12-16

安全加固 + 跨平台构建 + 文档与仓库合规收尾。

### 安全

- **移除公开默认配对口令 `digital-human`**：服务端首次启动生成随机 Token
  （`dhm_` + 随机串）并写入 `env.local`，历史 `digital-human` 自动轮换；
  Mac 菜单栏壳首次模板直接生成随机 Token；Android 不再内置默认 Token，首次配对从 Mac 端复制
- `env_file_path()` 显式 `DH_ENV_FILE` 优先级修正：不再误写入代码目录或只读 bundle
- 备份恢复改为**流式落盘到临时文件**并限制 2GiB，不再整包读入内存

### 修复

- **llm.log 无上限刷屏**：改为 `RotatingFileHandler`（20MB × 5），子进程 stdout/stderr 走 PIPE
  守护线程泵入，折叠 socketserver 断连（BrokenPipe/InterruptedError）traceback
- **音频回收被饿死**：`sweep_async` 把每日 `reclaim.maybe_sweep` 移到聚合窗口 / 管线忙碌
  提前 return 之前，窗口外也能按时回收 wav
- **llama-server 跨平台**：不再硬编码 `/opt/homebrew/bin/llama-server`，按
  `DH_LLAMA_SERVER` → PATH → 常见路径查找；支持 Windows `taskkill` 与 POSIX PID 停止，
  不再全局 `pkill -f` 误杀其它端口的 llama-server；后端探测改走禁代理 opener
- **训练包语料排除**：`training-windows/data/` 整目录加入 `.gitignore` 并取消 Git 跟踪，
  私有语料与标注产物不再进入公开仓库
- 修复 `pipeline._pending` 三元素元组类型注解、修正 SQLite journal 模式文档注释

### 文档

- README 重写：目录结构单一准确、模型清单更新为当前生产组合（Mac `Qwen3.5-4B-4bit` MLX /
  手机 `smarthome-granite-v5-Q4_0.gguf`）、技术栈表格归位、Windows/Linux 本地 GGUF 说明、
  日志轮转与随机配对 Token 说明
- `training-windows/README.md` 重写：明确 `data/` 不入库与本地准备方法
- 脱敏部署 / 验证文档中的真实对话样例与测试设备标识；`lora/README.md` 重写为准确、
  不含私有语料记录的工具链说明
- 补齐 `[0.0.15]`、`[0.0.16]` 变更记录

### 测试

- 新增 4 条单测：旧默认 Token 自动轮换、显式空 Token 保留、窗口外 + 管线忙仍执行回收、
  llm 日志断连 traceback 折叠；合计 17 条全部通过

## [0.0.16] — 2026-12-16

### 修复

- `BootReceiver` 开机 / 升级时补调 `GuardService.requestRestore(context)`，复用 `restoreNow()`
- 放开 `cryptography` 版本上界到 `<52`
- 记录 Android 12+ 后台启动 FGS 无麦克风访问权限的系统限制（需用户点亮 App 后恢复采集）

## [0.0.15] — 2026-12-16

### 修复

- **本机清洗队列卡死**：`Daos.pendingCleanAll` 去掉 `status='PENDING'` 条件，改为只看
  `text != '' AND cleaned = ''`；已上传（SYNCED）的段不再被排除在清洗队列之外
- **声纹混合大簇**：`voiceprint.py` 冻结簇不再留在匹配池继续吸附，修复簇计数被钉住导致
  本人被误聚成他人标签的问题

## [0.0.14] — 2026-12-16

三路审查（ponytail-audit / 日志 / 内存 / 磁盘）+ 新基座调研后的补丁版。

### 修复

- **CHANGELOG 断更 5 个版本**：0.0.8 之后 0.0.9～0.0.13 的变更全部补回本条下方
  （这是本次审计发现的「完整性」缺口——版本在跑、日志没记）
- **版本号错位**：`196cacc` 的提交标题写 v0.0.14，但 `VERSION` 实际只升到 `0.0.13`；
  本版把 `VERSION`/Android `versionName`/`versionCode` 统一到 `0.0.14`（`versionCode 130`）
- **README 模型段过时**：仍把 `smarthome-granite-v5` 写成唯一清洗模型、手机 1241 跑 Granite V5；
  已改为当前生产组合（手机 `smarthome-4b-v10-IQ3_XXS.gguf` / Mac `Qwen3.5-4B-4bit`）

### 审查记录（2026-12-16）

| 项 | 结果 |
| --- | --- |
| 单测 `pytest server/tests/` | **13 passed** |
| Mac 运行日志（12-15/16） | 53 行全 INFO，无 ERROR/WARNING |
| 手机 App 日志（近 2000 行） | 无本 App 的 E/W |
| 内存 | Mac：DigitalHumanApp 43MB + server 46MB；手机：App 69MB，可用 6.2GB |
| 快照保留 | `_AUTO_BACKUP_KEEP=7` 滚动清理，`backups/` 495MB 稳定 |
| Agent 接入 | Hermes `available()` 10 秒缓存（按 base_url 分键），调用点 `talk.py` / `workbench_push.py` |
| 历史错误日志 | 433 条（11-28 ~ 12-14，早已停止增长）——其中 `llm probe failed` 53 条、
  `clean chunk 丢失时间戳` 19 条、`hermes timed out` 13 条，均为历史事件，非持续刷屏 |

### 模型调研（不改生产）

同日调研 2026-12 最新可替代基座，结论写入 `docs/verification.md`：
当前生产基座 Qwen3.5-4B 继续保留；备选基座实测术语纠正仍不如现有微调模型，不替换生产。

## [0.0.13] — 2026-12-12

修「手机与 Mac 不同步」——配置错误 + 端点缓存 + 诊断接口。

### 修复

- **同步配置三处错**：`macIp` 配成了手机自己的 WiFi IP、端口 8088 而非 8766；
  修后 `Endpoints.invalidate()` 让设置变更立即生效（原缓存 60 秒）
- 新增 `POST /api/v1/settings`（Agent/ADB 改配置）、`GET /api/v1/sync/status`（一次看清链路）、
  自动识别「macIp 填成手机 IP」并警告

## [0.0.12] — 2026-12-09

- 修**声纹删除后列表不刷新**（`deleteSpeaker` 只刷 speakers 没刷 roles，
  用户以为删不掉）；新增「并入本人」合并入口
- `note`/`samplePath` 补列前先查 `PRAGMA table_info`，启动不再刷
  `duplicate column name` 错误日志

## [0.0.11] — 2026-12-09

声纹角色管理：注册录音保存到 `filesDir/voiceprints/`、试听样本、
改名（全部锚点同步改）、备注、删除、备份（zip 导出到 Download）。

## [0.0.10] — 2026-12-09

- 修**工作台停在 12-04**：`report` 有行但 `uploaded_segment` 缺段 → `speech_segments=0`
- `/api/v1/report/import` 允许更好的 `summary` 覆盖本机（raw/clean 仍本机优先）
- 日报拼接层 `dedupeAdjacent()`：VAD 抖动造成的相邻重复段去重（源数据不删）

## [0.0.9] — 2026-12-09

修**语料劣化**：清洗回退到 4B 模型 + 补术语词表，实测原话恢复。

## [0.0.8] — 2026-12-07

把 0.0.7 审查里明确遗留的项全部做掉。

### 修复

- **控制台对比度**：暗色 `--faint` `#6b7484` → `#8791a2`（最差 3.38 → 5.01，
  它是 23 张卡标题/表头/空态文案共用色）；浅色强调色 teal/amber/red/blue 加深，
  Pill 底从 3.83–4.25 提到 4.69–5.15。三种用法全部 ≥4.5
- **控制台缺 `--green`**：原先拿 teal 顶替「成功/就绪」，与 Android/macOS 同语义两个色相
- **Android 触控目标**：`CollapsibleHint` 24dp → 48dp（设置页 9 处共用，全项目最差可点区域）；
  声纹弹窗 7 个按钮 44→48dp；停止回放 36→48dp；播放 32→48dp
- **三个「失败被吞」**：立即处理、日报自动生成失败、手动开始被采集时段拦截 ——
  原来都只进 logcat，用户点了按钮得不到任何反馈
- **控制台无障碍**（改前全站 0 个 aria/role）：错误条 `role=status`+`aria-live`、
  页签 `role=tablist`/`tab`/`aria-selected`、5 个输入框补 `aria-label`、
  可点 div 补 `role=button`+`tabindex` **并补 Enter/空格键盘事件**
- **还原脚本兼容两种分片格式**：当前仓库存的是原始二进制分块，旧链是 base64 文本，
  早先只写了 base64 分支 → 对当前仓库直接失败

### 移除

- 24 个零引用死符号（Kotlin 16 / Python 5 / Swift 4），逐个 `git grep` 实证后删

## [0.0.7] — 2026-12-06

三路审查（ponytail 死代码 / UI-UX 三端 / 文档合规）+ 修复。

### 修复（4 个真 bug）

- **`config.py` LLM 裸默认是 1234** —— 而该文件自己的 docstring 写着
  「从 1235 掉回 1234 → 管线照常跑完，只有干净稿与总结是空的，日志里连一条 warning 都没有」。
  默认值触发的正是它自己警告的静默丢数据。改 1235
- **`jsonString` 手写转义产出非法 JSON** —— 只处理 `\\ " \n \t` 并把 `\r` 直接删掉，
  `\b`/`\f` 等 <0x20 控制字符原样留在字符串里。改用 `kotlinx.serialization`
- **`has_alias` 漏传** —— 两份 docstring 都写明它是唤醒词线索、设计意图是
  「两边只要有一边认为在叫它就算在叫它」，但调用处没传 → Hermes 永远收到 False
- **Mac 概览页数据说反话** —— 「今日人声段」日终处理前恒为 0 且文案显示
  「今天还没有采集」。根因是 `report_dates()` 只返回已有 report 行的日期。
  新增不依赖 report 的实时口径

### 安全

- 撤掉 Tauri 的 `shell:allow-execute` 权限（capabilities 描述写着「不开 shell」
  却又授了它，自相矛盾；前端零引用）+ 删 `tauri-plugin-shell` 依赖与注册

### 移除

- 2 个「用户能调但代码不读」的死配置滑块：`DH_TTS_MING_IDLE_UNLOAD`、
  `DH_TIMESTAMP_GAP_MIN`（连同 README 两处说明）
- `tray-32.png`（与 `32x32.png` 逐字节相同）

### 文档

- 8 项失实：`_version.py`「4 个组件」实为 7 处、`lora/README` 版本写死、
  AGP 9.4.1→9.5.3、README 说桌面壳用 Vue 而实际无该依赖、
  `deployment.md` 声称「仓库内」的文件不存在、`server/README` 指向不存在的 docs、
  两处 mlx 端口与同文件 1235 矛盾
- NOTICE：删掉 `soundfile`（不是依赖）、补上 `mlx-audio`（直接依赖却漏列）
- README 许可证节补一条边界：**AGPL 拦不住 fork 后改名卖**（只要保持 AGPL + 开源），
  它保证的是「改了就必须开源」，不是「别人不能拿它做生意」
- 还原脚本补 SHA256 校验（README 一直承诺会校验，实际没有）
- `routes.py` 的 `force=1` 注释承诺「即使全部段都已转写过也继续重建」，
  实际 `run_for_date` 收了 `force` 从不读它 —— **未实现**，本版只把注释改如实

## [0.0.6] — 2026-12-05

设置页说明折叠 + 去重 + 留白统一；修 DSH 包可见性误判未安装。

## [0.0.5] — 2026-12-05

LLM 后端可配置（mlx / llama 双支持）+ 已验证机型说明。

## [0.0.4] — 2026-12-05

唤醒词可配置（内置词不可删 + 自定义词双模式生效）。

## [0.0.3] — 2026-12-05

- 手机端日报导入 API + versionCode 对齐已装版本
- 禁用降级静默清库 + 修复版本工具 cargo 替换
- 回归标准 AGPL 口径，移除额外商用限制条款
- 清理代码注释历史版本号 + 统一版本线

## [0.0.2] — 2026-12-05

三路审查修复 + 依赖升级 + 死代码清理。

## [0.0.1] — 2026-12-05

隐私重发后的新主线起点：版本重置、全量文档对齐、模型分片入库。
