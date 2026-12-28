# symi-corpus（DSH 插件）

让 DeepSeek Harness 读到本机数字人 App 采集的语料。

## 装之前先做两件事

1. 数字人 App 里打开「设置 → Agent 接入」，复制 **API 密钥**
2. 确认 App 在跑：`curl http://127.0.0.1:8089/health`

## 安装

```sh
# 方式一：本地路径
dsh plugin --profile web add -w /path/to/dsh-plugin

# 方式二：打成本地包再装
cd dsh-plugin && npm pack
dsh plugin --profile web add -w ./symi-corpus-0.1.0.tgz
```

## 配置环境变量

DSH 启动前设：

```sh
export SYMI_CORPUS_BASE=http://127.0.0.1:8089
export SYMI_CORPUS_KEY=<App 设置页里复制的密钥>
```

## 用法

```
/symi.corpus today              今天的日报（原始稿 + 清洗稿 + 总结）
/symi.corpus 2026-12-01         指定日期
/symi.corpus search 米家 Mesh    关键词检索
/symi.corpus recent 20          最近 20 段
```

## ⚠️ 未验证的部分

`index.js` 里 `ctx.commands.register(...)` 的签名是**按 `dsh-plugin.json` 0.15 schema 推断的**，
还没在真机 DSH 上跑通。装之前请确认：

- `dsh-ecosystem-spec` 的 `docs/plugin-admission-and-development.md`（唯一整合入口）
- 或参考 `ds-harness-remote/packages/plugin/dist/index.js` 的真实调用方式

规范本身标注为 **Draft / Experimental**，DSH 升级可能破坏兼容。
