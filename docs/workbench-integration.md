# 工作台对接（智能家居 AI 工作台）

采集端（这台 Mac）把一段**口述物料描述**送进「智能家居 AI 工作台」，
由工作台跑 LLM 做结构化抽取，判为产品类且无缺项时**直接落库成产品**；
工作台再基于这个产品出报价方案（PPTX）与配套讲解音频。

本文是这条链路的**使用与排障手册**：怎么配、怎么调、出错怎么查。

---

## 零、这条链路长什么样

```
手机端（录音 / 切段 / 上传）
        ↓  PUT /api/upload/{segId}
采集服务端（本机，FastAPI）
        ↓  两级 ASR → 说话人聚类 → LLM 清洗 → 日报
        │
        │  ← 新增：把一段物料描述推进工作台
        ↓
   POST /api/push/workbench
        │
        │  可选：先经 Hermes 理解与判定（不直接直投）
        ↓
Hermes（127.0.0.1:9876，voice invoke）
        ↓
智能家居 AI 工作台  POST /api/content/extractions/transcript
        ↓
  LLM 结构化抽取 → 产品落库 → 报价方案 → 讲解音频
```

**分工**：采集端只管「把语音变成文字」与「把东西送过去」；
工作台管「把文字变成结构化的产品资料」与后续方案。
本模块是两者之间那条**可选**的窄缝 —— 没配好时采集主链路完全不受影响。

---

## 一、前置条件

### 1.1 工作台侧

工作台要开一个**机器账号**并签发 API Key（JWT）：

```bash
# 管理员 token（工作台自己的登录接口拿）
TOK=<管理员 JWT>

# 1) 建机器账号（roleKey 取可用的角色键之一：
#    delivery/designer/finance/marketing/operator/purchase/sales/service/super_admin/tenant_admin/viewer）
curl -s -X POST http://127.0.0.1:3080/api/agent/service-accounts \
  -H "Authorization: Bearer $TOK" -H 'Content-Type: application/json' \
  -d '{"name":"采集服务","roleKey":"operator"}'
# → {"id":"<服务账号 id>", ...}

# 2) 签发 Key（ttlDays 365；Key 只显示一次，当场存好）
curl -s -X POST http://127.0.0.1:3080/api/agent/keys \
  -H "Authorization: Bearer $TOK" -H 'Content-Type: application/json' \
  -d '{"serviceAccountId":"<服务账号 id>","name":"采集服务入站","ttlDays":365}'
```

机器凭证**只能操作它自己那个租户**：请求必须带 `X-Tenant-Id` 指向该凭证所属租户，
指到别的租户会被工作台拒成 `403 API_KEY_TENANT_MISMATCH`。

> 采集侧需要的是**工作台租户 id**，不是服务账号 id —— 两者不是一回事，
> 填错的表现是 403 租户不匹配。

### 1.2 采集侧

在 `server/env.local` 里补齐四个配置（模板见 `server/env.local.example`）：

```bash
export DH_WORKBENCH_BASE_URL="http://127.0.0.1:3080"
export DH_WORKBENCH_API_KEY="<上一步签发的 JWT>"
export DH_WORKBENCH_TENANT_ID="<工作台租户 id>"
```

- 在 Mac 工作台「设置 → 业务联动」中修改保存后**热更新即时生效**（写入 `env.local` 并立即重绑运行参数）；
- 若直接手改 `env.local` 文件，启动时的 env 加载是 `setdefault` 语义（已存在的环境变量优先），需重启服务后生效。

---

## 二、接口

### 2.1 `POST /api/push/workbench` —— 把物料描述推进工作台

鉴权用采集服务自己的配对 Token（`Authorization: Bearer <DH_TOKEN>`），
与手机端连服务端用的是同一个。

请求体：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `text` | string | **必填**，正文，20 ~ 200000 字 |
| `title` | string | 标题，≤100 字 |
| `docType` | string | `product` \| `meeting` \| `generic`，缺省 `meeting` |
| `kind` | string | 目前只有 `transcript` |
| `tenant` | string | 采集端租户 id，缺省取 `X-Tenant` 头，再缺省 `default` |
| `ref` | string | 来源标识（通常是录音段的 `seg_id`）。**给了就幂等** |
| `viaHermes` | bool/string | 是否经 Hermes 中转，**优先于**部署默认值 |

可选请求头：`X-Idempotency-Key: <幂等键>`（0.1.11 起）。传了就透传给工作台的抽取接口；
不传时不带该头、请求体与响应格式与旧版完全一致。

响应体是摘要（不是工作台的全量响应 —— 全量含整篇文档与每个字段，读不下去）：

```json
{
  "ok": true,
  "duplicate": false,
  "status": "pushed",
  "ref": "seg-20261025-001",
  "tenant": "default",
  "workbenchTenant": "<工作台租户 id>",
  "jobId": "<抽取作业 id>",
  "jobStatus": "CONFIRMED",
  "docType": "product",
  "score": 97,
  "deficiencyCount": 0,
  "deficiencies": [],
  "fieldCount": 5,
  "confirmed": true,
  "viaHermes": false,
  "hermes": null
}
```

- `duplicate=true` 表示这个 `ref` 之前推过，本次**没有**再打工作台，返回的是上次的结果；
- `viaHermes=true` 时多一个 `hermes` 段，带 Hermes 的判定结果（见第四章）。

调一把：

```bash
curl -s -X POST http://127.0.0.1:8777/api/push/workbench \
  -H 'Content-Type: application/json' -H "Authorization: Bearer $DH_TOKEN"   # 本机 env.local 里自动生成的配对 Token \
  -d '{"kind":"transcript","title":"真hermes中转自检","docType":"product",
       "text":"现场勘察：客厅装一个智能面板，型号 i7，白色，86 面板，单价 899 元，含安装调试服务。",
       "ref":"real-hermes-108d","viaHermes":true}'
```

### 2.2 `POST /api/tts/synthesize` —— 任意文本合成语音

工作台的讲解音频由采集服务合成，这端点就是它的对外形态。

请求体：`{"text": "<要合成的文本>", "format": "wav"}`

- 文本上限 **20000 字符**（`config.TTS_SYNTH_MAX_CHARS`），超了返回 400 并说明；
- 只支持 `wav`：**16kHz 单声道**（手机端与 ASR 输入链路的格式）；
- 播报内容经 `X-TTS-Text` 头回传（URL 编码，只回显前若干字），
  调用方能确认「念的到底是哪段」。

与 `/tts/preview` 共用**同一个** `tts.synthesize` 与同一套后端探测：
预览能响，正式合成就必须能响。两边各写一套探测逻辑，迟早会漂移成
「预览正常、正式合成没声音」，而这种故障在设置页完全看不出来。

---

## 三、配置项

| 配置项 | 默认 | 作用 |
| --- | --- | --- |
| `DH_WORKBENCH_BASE_URL` | `http://127.0.0.1:3080` | 工作台基址 |
| `DH_WORKBENCH_API_KEY` | 空 | 机器凭证（JWT）。**只放 env.local，绝不入库** |
| `DH_WORKBENCH_TENANT_ID` | 空 | 默认工作台租户 id |
| `DH_WORKBENCH_TENANT_MAP` | 空 | 采集租户 → 工作台租户的一对一映射（JSON 串） |
| `DH_WORKBENCH_TIMEOUT` | `120` | 单次推送超时（秒）。工作台侧要走 LLM 抽取，比普通 API 慢一个量级 |
| `DH_WORKBENCH_PUSH_VIA_HERMES` | `0` | 是否**强制**经 Hermes 中转投递（仅手动接口） |
| `DH_AUTO_DISPATCH` | `0` | **自动业务分流总开关**（默认关闭）：开启后仅在日终 `final_pass` 终稿完成时按段入队一次，后台分类投递 |
| `DH_AUTO_DISPATCH_MAX_RETRY` | `5` | 自动重试次数上限（默认 5 次）；达到上限后保留 `failed` 供手动重试，`0` 表示不自动重试 |
| `DH_AUTO_DISPATCH_TIMEOUT` | `60` | 后台自动投递单次请求超时上限（秒，范围 5~600）；手动接口仍用 `DH_WORKBENCH_TIMEOUT` |

多工作台空间时才需要 `DH_WORKBENCH_TENANT_MAP`：

```bash
export DH_WORKBENCH_TENANT_MAP='{"default":"<租户 A>","store-2":"<租户 B>"}'
```

映射表**优先于**默认租户；两者都没有 → 503。

> 注意一个坑：映射表非空但**不含**当前采集租户时，
> 「缺配置检查」是查不出来的（它只看有没有映射），只有真正解析租户时才发现。
> 所以端点里必须显式做这一步解析。

---

## 四、经 Hermes 中转投递

### 4.1 为什么不是「让 Hermes 自己去投」

需求是「Hermes 把采集数据传给工作台做方案」。先查清 Hermes **实际有什么**：

本机 Hermes 暴露 `/hermes/voice/invoke` 与 `/hermes/voice/ack`，
是一条**语音大脑**链路：去重 → 意图归一 → 联网查询快路径 →
确定性设备控制快路径 → 大模型兜底。它**没有**「往外部业务系统投递数据」的通道。

所以「让 Hermes 发那个 POST」不能靠喊话达成。可选路径两条：

| 路径 | 做法 | 取舍 |
| --- | --- | --- |
| 改 Hermes 本机脚本 | 给接收器加一条确定性「工作台投递快路径」，照抄 `try_device_control` 的模式 | 能真正做到「Hermes 发起」，但那是**本机运行态脚本**（不在版本控制、随 Hermes 更新被覆盖），且动的是用户每天在用的服务 |
| **采集服务侧经 Hermes 中转**（采用） | 采集服务在投递前**先经过 Hermes 一次**：Hermes 作为必经关卡做判定（不可达即 503、不投递），再由采集服务执行投递 | 采集服务与工作台**都在版本控制内**，Hermes 是链路的必经环节而不只是旁路 |

### 4.2 Hermes 在这条链路上实际做了什么（实测）

真 Hermes（`127.0.0.1:9876`）实测，推一段物料描述，它回：

```json
{"ok": true, "skip": true, "reason": "not_conversation",
 "note_reason": "require_alias", "intent_type": "note_only",
 "reply_text": "", "reply_short": "", "ha_used": false, "duration_ms": 0}
```

即：**Hermes 记录了这一轮，但没有生成应答**。原因是它自己的硬门
`REQUIRE_ALIAS_TO_REPLY`（默认开）—— 文本里没有唤醒别名就一律只记录。

这是**正确行为不是缺陷**：采集端送来的是现场勘察记录，
本来就不是「在跟管家说话」，Hermes 不该对着它播报。

所以「经 Hermes 理解」的准确含义是：**它是投递链路的必经关卡与判定环节**，
而不是「Hermes 会把物料改写成一段话再交给工作台」。

失败处理与别处一致：**任何失败都明确报错，不静默降级**。
Hermes 不可达时返回 503 并说清「不做静默直投」——
否则调用方以为经过了 Hermes，其实没有，那比直接报错更坏。

### 4.3 刻意不做的事

不给物料描述硬套唤醒词外壳去「骗」Hermes 走对话分支。理由：

1. 会让 Hermes 每次推送都播报一句，打扰用户；
2. Hermes 的改写结果当前不进工作台，不产生业务价值；
3. 让 LLM 改写原始素材会**降低**建档准确率 —— 实测原文直投评分 97、0 缺项、CONFIRMED；
4. YAGNI。

若将来确实要让 Hermes 的语义理解并进工作台抽取，正确做法是做成**显式可选的增强**
（配置开关 + 理解结果作为独立上下文字段传给工作台，而不是改写原文），
而不是去改 Hermes 或硬造外壳。

### 4.4 一个容易踩空的地方

`hermes_client.invoke` 的 `user_aliases` 参数在当前 Hermes 版本里**完全没被读取**
（接收器脚本里 grep 零命中）。Hermes 只认「文本里的别名」，
以及调用方传的 `has_alias` 线索 —— 而 `has_alias` 在 2026-09-14 收紧后
只作对比参考、不能覆盖文本判定。

原来的 `user_aliases=[]` 传了等于没传。这不改变结论，但**别再把它当成开关用**。

---

## 五、幂等与失败处理

**幂等占坑在失败时必须撤销**，否则一次网络抖动就把素材永久标记成「已推送」。

- 占坑与判重是**同一条原子语句**（`store.claim_push` 用 `INSERT OR IGNORE`）：
  「先查后插」在并发下会双双判定为新 `ref`，同一段素材被推进两次；
- 推送失败 → 撤销占坑 → 同一个 `ref` 还能重推；
- 推送成功 → 保留占坑 → 第二次推同一个 `ref` 返回 `duplicate=true` 与上次的结果，
  **不再打工作台一次**。

---

## 六、故障排查

### `401 {"message":"USER_NOT_FOUND"}`

**最常见的一个**，而且极具误导性：HTTP 状态码是 401，但含义不是「Token 无效」，
而是「Token 解开了、但对应的用户不存在」。

根因几乎总是：**采集侧手里拿的是一把旧 Key**。

核对凭证**不能只看前 30 字符** —— JWT 的头部对所有 Key 都一模一样，
比对了等于没比对。必须解到 payload 的 `sub`：

```bash
node -e '
const fs=require("fs");
const tok=fs.readFileSync("/tmp/new_wb_key.txt","utf8").trim();
console.log(JSON.parse(Buffer.from(tok.split(".")[1]
  .replace(/-/g,"+").replace(/_/g,"/"),"base64").toString("utf8")));
'
# 看 sub 是不是当前那个服务账号 id
```

第二个坑：**改完 `env.local` 必须重启进程**。env 的加载是 `setdefault` 语义
（已存在的环境变量优先），候选顺序为 `DH_ENV_FILE` → 代码目录 `env.local`
→ 数据目录上一级。不重启就还在用旧值。

### `403 API_KEY_TENANT_MISMATCH`

`X-Tenant-Id` 指向的租户与机器凭证所属租户不一致。
凭证是哪个租户签的，就只能往哪个租户推。

### `503 工作台对接未配置，缺少：DH_WORKBENCH_API_KEY`

配置没读到。按第三章配齐并**重启服务**。

### `503 Hermes 不可达`

中转模式下 Hermes 不可达。这是**故意的**：宁可报错也不静默直投。
确认 Hermes 在跑、`DH_HERMES_BASE_URL` 指对了。

### `502 工作台返回 HTTP 4xx/5xx`

工作台明确拒了请求 —— 是我们发过去的东西有问题。
响应体会带上工作台的原话（如 zod 的字段校验详情），照着改。

---

## 七、自检

仓库自带一个自检脚本，**自带假 Hermes 与假工作台**（不依赖本机真的那两个在跑）：

```bash
cd server
"$APPPY" tools/check_push_and_tts.py
# → 通过 37 项，失败 0 项
```

它覆盖：正常推送、幂等重复、Hermes 不可达、Hermes 判定为 skip、
字符串 `"false"` 的解析方向、缺配置、基址不可达、租户不匹配等分支。

### 门禁必须与生产库隔离

自检**绝不打真实工作台**。早期版本用 `env.local` 里的真地址与真 Key，
结果跑一次门禁就在生产库里留下一批抽取作业与审计记录 ——
**门禁本身成了数据污染源**，跑一次脏一次库，只能靠人工清理兜着。

现在脚本自带一个最小假工作台（`FAKE_WORKBENCH_SRC`，只用标准库 `http.server`），
并把 `DH_WORKBENCH_BASE_URL` / `DH_WORKBENCH_API_KEY` / `DH_WORKBENCH_TENANT_ID`
三项**强制覆盖**成假值：凭据是假的、租户是假的，只有**代码路径**是真的。

判据落在**数据**上，不是「我以为打的是假的」：假工作台把收到的每个请求写进
`received.jsonl`，脚本跑完读它 —— 收不到请求就说明采集端打去了别处。
第 [8] 组四条断言就是查这个：请求是否全进了假工作台、是否带了机器凭证、
是否带了租户头、配置指向的是不是假地址。

**反向测试**（确认断言可证伪，脚本本身也要能被验）：

| 注入的坏法 | 变红的断言 |
| --- | --- |
| Hermes 不可达时静默直投 | 「Hermes 不可达：返回 503」「提示里点名了 Hermes」「明说没有静默直投」「失败后同一 ref 还能重推」 |
| `truthy()` 改用 `bool()` | 「viaHermes 传字符串 "false" 时确实不走中转」「没走中转时没有 hermes 段」 |
| 门禁改打真实工作台（真地址 + 真凭据 + 真租户） | **精确 1 条**：「门禁配置指向假工作台」 |

第三行那个坏法是精确的：推送**完全成功**（真工作台正常响应），
其余 36 条断言依然全绿，只有隔离那一条变红 ——
说明这条断言在「别的都正常、只是打错了地方」时也能抓住。
跑完该坏法后，生产库的抽取作业数确实 +4，反过来证实了旧版确实在污染。

---

## 八、已知边界

1. **只支持 `kind=transcript`**：目前只有「给一段文字就抽取」这一种入口。
   工作台的 `upload`（传文件）与 `url`（传网址）两条入口采集侧没接。
2. **Hermes 不做语义理解**（只记录不播报），见 4.2 / 4.3。
3. **`docType` 缺省是 `meeting`**（仅指手动接口 `POST /api/push/workbench`）：手动调用要落成产品必须显式传 `product`；
   自动分流（`DH_AUTO_DISPATCH`）对分类为 `product` 的段会**显式传 `docType=product`**，对客户需求走 `/api/orders/intake`。
4. **工作台侧的方案与讲解音频由工作台负责**：采集端只送到「建档」这一步，
   后面的报价 PPT 与讲解音频合成在工作台那边完成。
5. **本模块是可选的**：不配置任何 `DH_WORKBENCH_*` 时，采集主链路
   （录音 → ASR → 日报）完全不受影响。

---

## 九、2026-10-26 真机复验

上一节写的是设计与自检；这一节是**在装好的手机 + 生产实例 + 真实工作台**上再走一遍，
回答「这套对接拿到手能不能用」。所有数字都是实测读数。

### 复验环境

- 手机：小米 **<测试机型>**（Android 16，arm64-v8a），采集端 **1.0.5**
  （`adb install -r` 覆盖安装，`versionCode=24`，`firstInstallTime` 仍是 2026-09-02 —— 数据保留）；
- 采集端跑的是**已安装的菜单栏应用**（`/Applications/数字人服务.app`），不是源码实例；
- 工作台跑在 `127.0.0.1:3080`（容器），采集端在其上跑原生进程。

### 采集主链路（手机 → Mac）

服务端日志里能看到当天多次 `PUT /api/talk/audio/... 200`（来源是手机的局域网 IP），
管线产出 `1 speech segments, report covers 1403 chars`，说话人标注 `1/1 segments got a role`。
手机界面显示「采集中 LIVE」「Mac 可达（局域网）」「已同步」。

### `POST /api/push/workbench`

用**当天真机录下来的真实转写文本**（13 段、226 字）推：

```json
{"ok":true,"duplicate":false,"status":"pushed","ref":"seg-20016657-verify",
 "tenant":"default","workbenchTenant":"<工作台租户 id>",
 "jobId":"<作业 id>","jobStatus":"REVIEWING",
 "docType":"meeting","score":74,"deficiencyCount":1,"deficiencies":["时间"],
 "fieldCount":3,"confirmed":false,
 "viaHermes":true,
 "hermes":{"intentType":"note_only","skip":true,"reason":"not_conversation","durationMs":0}}
```

- **建档真的落库了**（看表，不看接口返回）：工作台库里 `ExtractedDocument` 多了一条
  `docType=meeting`、标题「真机采集 2026-10-26 现场口述」、正文就是那天的转写文本、
  `tenantId` 是采集端映射过去的工作台租户。
- **幂等**：同一个 `ref` 再推一次 → `duplicate:true`、`status:already_pushed`、
  `jobId` 不变、**不再走 hermes**（`hermes:null`）。
- **hermes 判 `note_only` 是正确行为**：那天的内容是闲聊，不是物料描述。
  强行套物料外壳只会降低建档准确率并打扰用户 —— 参见 4.3。

### `POST /api/tts/synthesize`

| 输入 | 结果 |
|---|---|
| 51 字 | HTTP 200 / 394,496 字节 / **12.20 秒** |
| 839 字 | HTTP 200 / 4,750,976 字节 / **148.34 秒** |

音频是真 WAV：`RIFF`/`WAVE` 头齐、16kHz、单声道、16bit PCM。
**合成耗时与字数成正比**（约每千字 120 秒，首次还要算模型加载）——
调用方给的超时必须按这个量级给，否则长文本必然失败。

### 端口：8766 与 8767 各是什么

采集服务同时开两个口，**用途不同，别搞混**：

| 端口 | 协议 | 监听 | 用途 |
|---|---|---|---|
| 8766 | **HTTPS**（自签证书 `CN=digital-human`） | `0.0.0.0` | 手机端在局域网上传 |
| 8767 | 纯 HTTP | `127.0.0.1` | 桌面壳起的回环工作台，**`/api/tts/synthesize` 也在这个口上** |

**外部服务（如工作台容器）要连 8767**，理由有两条：

1. 8766 是自签证书，不额外配置信任链的客户端握手会直接失败；
2. 容器里可以用 `host.docker.internal` 穿透到宿主的**回环**端口
   （Docker Desktop 的 vpnkit 会转发这类连接）——
   实测容器内 `GET host.docker.internal:8767/api/health` 返回 401，说明连上了、只是要 token。

> 注意区别：容器内的 `127.0.0.1` 指向**容器自己**，不是宿主。
> 而宿主自己访问采集端时，`http://127.0.0.1:8767` 是通的。

### 工作台侧的完整闭环

采集端把物料描述送建档之后，工作台这边继续跑完了剩下的链路（详细记录见工作台仓库的
《走查记录-1.0.8.md》第九节）：

- **报价**：45 个真实点位 → 12 行清单、设备合计 19,705、安装调试 3,941、整包 **23,646**，三项金额独立复算全对；
- **讲解音频**：工作台用**本端**的 `/api/tts/synthesize` 合成 1421 字讲稿 → 173 秒、269.30 秒音频、8.62MB；
- **交付包**：「交付四件套」zip 9,663,587 字节，7 个条目全部带 UTF-8 标志，包内 WAV 与接口 `bytes` 一致。

**这一环就是「讲解音频第四件」的真正来源**：工作台把讲稿交给本端合成，
所以采集端必须提供**任意文本 → 语音**的能力，这就是 `/api/tts/synthesize` 的用武之地。

### 复验中踩到的一个配置坑

工作台侧的 `.env` 里 `NARRATION_TTS_URL` 写的是 `host.docker.internal:8777`
—— **采集服务根本没有 8777 这个端口**（那是开发期临时实例的遗留），token 也是随手写的假值。

现象很隐蔽：状态接口**不报错**（URL 非空就算「配了」），
只有真去生成讲解音频时才 503。
**判据要落在「真跑一次」上**，不能落在「配置项填了没有」上。

（采集端这侧的配置在 `env.local` 的 `DH_WORKBENCH_*` 三项，
生产环境已配齐并验证：直投与经 hermes 中转两条路径都 `ok:true`。）

---

## 十、自动业务分流与投递（0.1.11 新增，默认关闭）

### 10.1 链路位置与触发时机

手动接口 `POST /api/push/workbench` 需要外部显式调用，pipeline 本身不会自动触发。
0.1.11 新增**可选的自动分流 outbox 链路**（`server/app/auto_dispatch.py`）：

```
pipeline.run_for_date(..., final_pass=True) 日终终稿跑完并成功 mark_final
        │  （仅在此触发；DH_AUTO_DISPATCH=0 时不入队、不写表、不调 LLM）
        ▼
outbox 表 biz_dispatch（每租户库内，INSERT OR IGNORE 按 ref 原子占坑入队）
        │  ref = <tenant>:<date>:<全局seg_id>
        ▼
后台 outbox worker（独立于 pipeline 协程异步运行，不与日报主链路共享锁）
        │  ① 用现有本地 LLM（llm.chat_text，自动关思考）+ smart_home 行业词表分类
        ▼
  ├── product        → 工作台抽取接口（docType=product + title + text + ref + X-Idempotency-Key）
  ├── customer_need  → 工作台 POST /api/orders/intake（rawInput + clientRequestId + source）
  └── other          → 只记 status=skipped，不发任何 HTTP
```

**为什么只在 `final_pass` 触发且只入队一次**：

- 手机刚上传的段可能只有本地临时 ASR（`processed=0`），增量轮文本还会继续补充与清洗；
  若按增量文本触发，同一句话会被反复分类、重复推送。
- 因此只在 `final_pass=True`（日终终稿）完成、写完 `final_at` 后，取**已 `processed=1`、人声、有最终文本**的段落库；
  段文本是终稿 ASR + 行业词表纠错后的结果，不取上传时的临时稿。
- `biz_dispatch.ref` 是表主键，入队语句是 `INSERT OR IGNORE`（原子占坑）。同一天重复跑终稿、进程重启、
  扫描器重试都只会命中 `ON CONFLICT IGNORE`，不会生成第二条任务，也不会把已 `sent` 的记录重置回待投。

**绝不阻塞主链路**：`pipeline` 只做毫秒级 SQLite 批量入队，并用 `try/except Exception` 包住；
分类（秒级 LLM）与投递（HTTP）全在独立后台 worker 里异步执行。任何分类/投递失败都只改 outbox 记录，
不影响采集接收、ASR、清洗和日报的返回值。

### 10.2 分类规则与 LLM 不可用保护

分类器调用现有 `llm.chat_text`（底层复用 `llm._chat`，本地 mlx 自动带 `enable_thinking=False`），
并把 `config.load_industry_terms("smart_home")` 的行业词表（前 80 个词）放进 system 提示词辅助识别专有名词。
提示词要求模型只返回 JSON：`{"type":"product|customer_need|other","reason":"…","title":"…"}`。

保护规则：

- LLM 不可达、`llm.available()` 为假、LLM 返回空串、非 JSON 或 `type` 不在三值枚举内：
  一律保持 `status=pending`、`biz_type=pending`，在 `reason` 写明待处理原因，`text` 原文完整保留，
  **绝不默认当成 other 丢弃，也不向任何外部接口投递**；60 秒后自动重新尝试分类（不消耗投递重试次数）。
- 分类成功后，`biz_type` 落定（之后失败重试只重试投递，不重复烧 LLM 分类）。

### 10.3 两类投递请求契约

#### `product`（产品/物料口述）

复用现有 `workbench_push.push_transcript`（即 `POST /api/push/workbench` 背后的抽取转发实现），显式参数：

- 目标：`POST {DH_WORKBENCH_BASE_URL}/api/content/extractions/transcript`
- JSON：`{"text": <完整段文本>, "docType": "product", "title": "<标题≤100字>", "ref": "<ref>"}`
- 请求头：
  - `Authorization: Bearer <DH_WORKBENCH_API_KEY>`
  - `X-Tenant-Id: <DH_WORKBENCH_TENANT_ID>`（若配了 `DH_WORKBENCH_TENANT_MAP` 映射则按映射解析）
  - `X-Idempotency-Key: <ref>`
- 成功回执：解析 `id` 作为 `job_id` 存入 `job_id` 列；`status` 置 `sent`、`doc_type` 列置 `product`、写 `pushed_at`。

#### `customer_need`（客户需求/待做方案）

- 目标：`POST {DH_WORKBENCH_BASE_URL}/api/orders/intake`
- JSON（严格按约定最小字段，不夹带多余字段避免严格 schema 拒绝）：

```json
{
  "rawInput": "<完整段文本>",
  "clientRequestId": "<ref>",
  "source": "digital-human"
}
```

- 请求头：
  - `Authorization: Bearer <DH_WORKBENCH_API_KEY>`
  - `X-Tenant-Id: <DH_WORKBENCH_TENANT_ID>`（映射表配置时按映射）
  - `X-Idempotency-Key: <ref>`
- 成功回执：从响应提取 `orderId` 与 `draftPlanId`（兼容顶层或 `data.` / `order.id` / `draftPlan.id` 常见嵌套）存入 `order_id`、`draft_plan_id`。
- **失败处理**：工作台返回 `404` 或其它 `4xx/5xx`、连接失败、超时、非 JSON 响应，统一记入 `status=failed`、
  `last_error` 记录原因（API Key 已做掩码），`text` 原文与重试状态完整保留，进入退避重试与手动重试流程，绝不静默丢弃。

#### `other`（无需联动）

`status` 置 `skipped`、`biz_type` 置 `other`、`pushed_at` 保持 `0`，不发出任何 HTTP 请求。对 `skipped` 记录的手动重试接口也不投递。

### 10.4 `biz_dispatch` outbox 表字段与幂等重试状态机

`biz_dispatch` 建在每个租户 SQLite 库内（自动 `CREATE TABLE IF NOT EXISTS`），与手动推送记录表 `workbench_push` 相互独立：

| 字段 | 说明 |
| --- | --- |
| `ref` | 主键，稳定来源标识 `tenant:date:segId`（`seg_id` 为租户库内全局段号，多设备不冲突） |
| `tenant` / `date` / `seg_id` / `src_seg_id` | 所属采集租户、日期、全局段 ID、手机本机段号 |
| `biz_type` | `pending`（待分类）/ `product` / `customer_need` / `other` |
| `doc_type` | 投递文档类型：`product` 记 `product`，其余空串 |
| `status` | `pending` / `sent` / `failed` / `skipped` |
| `title` / `text` | 标题与**完整原文**（落库保留，重试不丢原文） |
| `reason` | 简短判定原因，或待处理原因说明 |
| `job_id` / `order_id` / `draft_plan_id` | 远端回执 ID：产品抽取消 `job_id`；客户需求单号 `order_id`、方案草稿 `draft_plan_id` |
| `retry_count` | 已失败的投递尝试次数（LLM 不可用未投递时不计数） |
| `next_retry_at` | 下次允许自动重试的 epoch 秒；`0` 表示不再安排自动重试 |
| `lease_until` | 原子占坑租约到期时间（处理期间锁定 5 分钟，防并发重投；进程崩溃后租约到期可接管） |
| `last_error` | 最近一次失败原因（脱敏截断 ≤300 字） |
| `pushed_at` / `created_at` / `updated_at` | 投递成功时间与记录创建/更新时间 |

**重试策略**：

- 单次投递失败后 `retry_count + 1`，`status='failed'`，指数退避间隔为 `min(30 × 2^(n-1), 1800)` 秒
  （30s、60s、120s、240s…，单次封顶 30 分钟），写入 `next_retry_at`。
- 达到 `DH_AUTO_DISPATCH_MAX_RETRY`（默认 5 次）后，`next_retry_at=0`，自动扫描不再捞起该条，但记录和原文保留在表中不删除，可手动重试。
- 手动重试（控制台「业务联动」页按钮或 `POST /api/console/dispatch/retry`）在写锁内原子检查：
  - 若已经是 `sent`：直接返回 `status=sent, duplicate=true`，**不发任何 HTTP**，与 `X-Idempotency-Key` 形成「本地状态 + 远端幂等头」双保险；
  - 若是 `pending` / `failed`：不受自动次数上限限制、忽略 `next_retry_at` 立即重新处理（若已有未过期租约说明正在处理中，则不并发重复跑）；
  - 若是 `skipped`（other）：不投递。

**日志脱敏**：分发日志只打 `ref`、单条状态与脱敏错误，绝不打印 API Key、配对 Token 或完整租户列表。
同时本轮清理了服务启动横幅中原先打印 Token 明文与租户 ID 列表的两行（Token 在 Mac 菜单栏「配对」或工作台「设置」查看）。

### 10.5 控制台「业务联动」与设置入口

- 工作台 `/console` 顶栏新增「业务联动」页签（在「手机诊断」右侧）：
  - 顶部显示自动分流当前是否开启、四态计数（待处理/已投递/失败/跳过）与自动重试上限；
  - 支持按 `status`（`pending/sent/failed/skipped`）、`biz_type`、关键字（ref/标题/原文/失败原因）筛选；
  - 表格展示状态、重试次数、远端单号（`jobId` / `orderId` / `draftPlanId`）、判定原因与 `last_error`；
  - 「查看」展开完整原文与远端回执详情；「重试」仅对 `pending` / `failed` 显示，点击立即处理并刷新结果（结果持久化在库，不只写日志）。
- 工作台「设置 → 业务联动」分组：自动业务分流开关（`DH_AUTO_DISPATCH`）、自动重试上限、单次超时，以及工作台的基址 / API Key / 租户 ID，保存即热生效。
- 手动重试同样使用现有配对 Token 鉴权，日志与接口不回传 API Key 明文。

### 10.6 控制台分发接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/api/console/dispatch` | 查询分发记录与统计。Query：`status`、`biz_type`、`date`、`kw`、`limit`（≤500，默认 200）、`tenant`；头带 `Authorization: Bearer <DH_TOKEN>` 与 `X-Tenant`。返回 `{ok, auto_dispatch, max_retry, stats, items}` |
| `POST` | `/api/console/dispatch/retry` | 手动重试一条记录。JSON `{"ref": "<ref>"}`（可带 `tenant`）；返回 `{ok, status, ...}`；已投递返回 `duplicate=true` 且不发 HTTP；记录不存在 404 |

### 10.7 自动化验证（假工作台 / 假 LLM，零外部依赖）

- 单元测试：`server/tests/test_biz_dispatch.py` 自带 `http.server.ThreadingHTTPServer` 假工作台（绑 `127.0.0.1` 随机端口），
  覆盖产品单次投递与 `docType=product`、同 ref 重启/重试不重复、客户需求一次 `orders/intake` 且保存 `orderId/draftPlanId`、
  `other` 只记 `skipped`、LLM 不可用保持 `pending` 不丢原文、404 与离线失败指数退避及上限后手动恢复、
  开关关闭零写入、未处理临时稿不入队、`if final_pass` 钩子保护 AST 校验、手动接口兼容与可选幂等头、日志不含 Key/Token/完整租户列表。
- 既有自检 `server/tools/check_push_and_tts.py`（37 项手动推送 / Hermes 中转 / 降级 / TTS 隔离断言）继续通过。
  本轮把该自检脚本的固定端口（8777/8790/8791 等）改为动态空闲端口分配，避免与本机其它常驻服务占口冲突导致假失败。

运行方式：

```bash
# 1) 全部 Python 单测（含业务分流 9 组测试）
PYTHONPATH=server python3 -m unittest discover -s server/tests

# 2) 手动推送 / Hermes 中转 37 项自检（自带假 Hermes、假工作台、独立 DATA_DIR）
python3 server/tools/check_push_and_tts.py
```
