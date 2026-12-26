# 贡献指南

本项目开源、免费给伙伴们使用。欢迎提 Issue 与 PR。

## 先说清楚边界

- **许可证是 AGPL-3.0**。你可以自由使用、修改、商用，但**改完必须同样以 AGPL-3.0 开源**，
  通过网络提供服务（SaaS）也算分发。请先读 [`README.md`](README.md) 的「许可证」一节，
  那里写明了 **AGPL 拦不住什么** —— 它保证「改了就必须开源」，不是「别人不能拿它做生意」。
- **本仓库不提供训练脚本、训练数据或模型权重**。模型权重、训练数据与个人模型资产一律不入库，
  提 PR 时不要带进来。
- **不要提交任何真实隐私数据**：人名、手机号、邮箱、密钥、内网地址、本机绝对路径、个人音视频与模型。
  提交前请跑一遍脱敏自检（见下）。

## 提交前自检

```bash
# 1. 版本一致（7 处：VERSION / gradle / Info.plist / package.json / tauri.conf.json / Cargo.toml / SKILL.md）
bash tools/check-version.sh

# 2. 脱敏：以下几条都应返回空
git grep -nE '192\.168\.[0-9]+\.[0-9]+' -- .        # 内网 IP
git grep -nF '/Users/' -- .                         # 本机用户目录
git grep -nF '/Volumes/' -- .                       # 本机卷路径
git grep -nE 'sk-[A-Za-z0-9]{20,}|ghp_[A-Za-z0-9]{36}' -- .   # 密钥
git ls-files | grep -E '\.(jsonl|safetensors|gguf|db|glb|vrm)$'   # 训练数据/权重/个人模型（应为空）

# 3. 测试与构建
PYTHONPATH=server python3 -m unittest discover -s server/tests
cd app && ./gradlew :app:assembleRelease
cd ../macapp && swift build -c release
```

> ⚠️ `git grep` **不搜未跟踪文件**。新增文件请另外用 `grep -rn` 扫一遍，
> 否则脱敏自检会漏掉它。

## 分支与提交

- **只有一条主线 `main`**，不要推其它分支（避免维护困难）。
- 提交信息写清「改了什么 + 为什么」，尤其是**为什么** —— 踩过的坑比结论更有价值。
- 一个版本一次提交，别攒着。

## 改代码时的几条纪律

1. **先验证再断言**。`git grep` 不搜未跟踪文件、`py_compile` 查不出 `NameError`、
   编译通过不等于能跑 —— 每一类都真的踩过。
2. **文档与代码必须一致**。写「已实现」前先确认它真的实现了；做不到就写清没做与理由。
3. **别写不存在的版本号**。版本号由 `tools/bump-version.sh` 同步，文档里别写死。
4. **改 UI 先截图取证，改完再截图比对**。
